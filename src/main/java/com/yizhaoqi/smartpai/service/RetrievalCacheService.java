package com.yizhaoqi.smartpai.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.entity.SearchResult;
import org.apache.commons.codec.digest.DigestUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

/**
 * 权限隔离型检索缓存与 Query 向量缓存（带 SingleFlight 并发防击穿合并）：
 * 1. Query -> Vector 仅与模型版本及查询词绑定，可跨用户安全复用并合并并发重复请求；
 * 2. 检索结果缓存强制绑定 (epoch + userDbId + sortedEffectiveOrgTags + mode + topK + expandContext)，杜绝跨权限串数据；
 * 3. 文档入库、删除或重建索引时通过 O(1) 递增 epoch 秒级全局失效旧检索结果，避免使用高危 KEYS/SCAN。
 */
@Service
public class RetrievalCacheService {

    private static final Logger logger = LoggerFactory.getLogger(RetrievalCacheService.class);
    private static final String EPOCH_KEY = "rag:cache:epoch";
    private static final String QUERY_VEC_PREFIX = "rag:cache:qvec:";
    private static final String SEARCH_RESULT_PREFIX = "rag:cache:search:";

    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;
    private final boolean cacheEnabled;
    private final Duration queryVectorTtl;
    private final Duration searchResultTtl;

    private final ConcurrentHashMap<String, CompletableFuture<List<Float>>> inflightVectors = new ConcurrentHashMap<>();

    @Autowired
    public RetrievalCacheService(StringRedisTemplate stringRedisTemplate,
                                 ObjectMapper objectMapper,
                                 @Value("${rag.cache.enabled:true}") boolean cacheEnabled,
                                 @Value("${rag.cache.query-vector-ttl-seconds:3600}") long queryVectorTtlSeconds,
                                 @Value("${rag.cache.search-result-ttl-seconds:300}") long searchResultTtlSeconds) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.cacheEnabled = cacheEnabled;
        this.queryVectorTtl = Duration.ofSeconds(Math.max(10L, queryVectorTtlSeconds));
        this.searchResultTtl = Duration.ofSeconds(Math.max(10L, searchResultTtlSeconds));
    }

    public List<Float> getOrComputeQueryVector(String query,
                                               String modelVersion,
                                               Supplier<List<Float>> loader) {
        Objects.requireNonNull(loader, "loader must not be null");
        String normalizedQuery = normalizeQuery(query);
        if (!cacheEnabled || normalizedQuery.isEmpty()) {
            return loader.get();
        }

        String safeModel = modelVersion == null ? "default" : modelVersion.trim();
        String cacheKey = QUERY_VEC_PREFIX + DigestUtils.sha256Hex(safeModel + "|" + normalizedQuery);

        Optional<List<Float>> cached = readCachedVector(cacheKey);
        if (cached.isPresent()) {
            return cached.get();
        }

        CompletableFuture<List<Float>> created = new CompletableFuture<>();
        CompletableFuture<List<Float>> existing = inflightVectors.putIfAbsent(cacheKey, created);
        if (existing != null) {
            try {
                return existing.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return loader.get();
            } catch (ExecutionException e) {
                return loader.get();
            }
        }

        try {
            List<Float> computed = loader.get();
            if (computed != null && !computed.isEmpty()) {
                List<Float> immutable = Collections.unmodifiableList(new ArrayList<>(computed));
                writeCachedVector(cacheKey, immutable);
                created.complete(immutable);
                return immutable;
            }
            created.complete(computed);
            return computed;
        } catch (RuntimeException ex) {
            created.completeExceptionally(ex);
            throw ex;
        } finally {
            inflightVectors.remove(cacheKey, created);
        }
    }

    public Optional<List<SearchResult>> getSearchResults(String query,
                                                         String userDbId,
                                                         Collection<String> effectiveOrgTags,
                                                         int topK,
                                                         boolean expandContext,
                                                         String mode) {
        if (!cacheEnabled || stringRedisTemplate == null) {
            return Optional.empty();
        }
        String normalizedQuery = normalizeQuery(query);
        if (normalizedQuery.isEmpty()) {
            return Optional.empty();
        }

        String key = buildSearchCacheKey(normalizedQuery, userDbId, effectiveOrgTags, topK, expandContext, mode);
        try {
            String raw = stringRedisTemplate.opsForValue().get(key);
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            List<CachedSearchHit> hits = objectMapper.readValue(raw, new TypeReference<List<CachedSearchHit>>() {
            });
            if (hits == null) {
                return Optional.of(List.of());
            }
            return Optional.of(hits.stream().map(CachedSearchHit::toSearchResult).toList());
        } catch (Exception e) {
            logger.debug("读取检索缓存失败，回退实时检索: {}", e.getMessage());
            return Optional.empty();
        }
    }

    public void putSearchResults(String query,
                                 String userDbId,
                                 Collection<String> effectiveOrgTags,
                                 int topK,
                                 boolean expandContext,
                                 String mode,
                                 List<SearchResult> results) {
        if (!cacheEnabled || stringRedisTemplate == null || results == null) {
            return;
        }
        String normalizedQuery = normalizeQuery(query);
        if (normalizedQuery.isEmpty()) {
            return;
        }

        String key = buildSearchCacheKey(normalizedQuery, userDbId, effectiveOrgTags, topK, expandContext, mode);
        try {
            List<CachedSearchHit> payload = results.stream()
                    .filter(Objects::nonNull)
                    .map(CachedSearchHit::from)
                    .toList();
            String json = objectMapper.writeValueAsString(payload);
            stringRedisTemplate.opsForValue().set(key, json, searchResultTtl);
        } catch (Exception e) {
            logger.debug("写入检索缓存失败，忽略: {}", e.getMessage());
        }
    }

    /**
     * 文档新增、重建或删除时调用，O(1) 递增缓存代数使旧检索缓存自然淘汰。
     */
    public void bumpKnowledgeEpoch() {
        if (stringRedisTemplate == null) {
            return;
        }
        try {
            stringRedisTemplate.opsForValue().increment(EPOCH_KEY);
        } catch (Exception e) {
            logger.debug("递增检索缓存版本号失败: {}", e.getMessage());
        }
    }

    String buildSearchCacheKey(String normalizedQuery,
                               String userDbId,
                               Collection<String> effectiveOrgTags,
                               int topK,
                               boolean expandContext,
                               String mode) {
        String epoch = currentEpoch();
        List<String> sortedTags = effectiveOrgTags == null
                ? List.of()
                : effectiveOrgTags.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .sorted()
                .toList();
        String scopeDescriptor = "u=" + (userDbId == null ? "" : userDbId.trim())
                + "|orgs=" + String.join(",", sortedTags)
                + "|k=" + topK
                + "|exp=" + expandContext
                + "|m=" + (mode == null ? "HYBRID" : mode);
        String scopeHash = DigestUtils.sha256Hex(scopeDescriptor);
        String queryHash = DigestUtils.sha256Hex(normalizedQuery);
        return SEARCH_RESULT_PREFIX + "v" + epoch + ":" + scopeHash + ":" + queryHash;
    }

    private String currentEpoch() {
        if (stringRedisTemplate == null) {
            return "1";
        }
        try {
            String val = stringRedisTemplate.opsForValue().get(EPOCH_KEY);
            return (val == null || val.isBlank()) ? "1" : val.trim();
        } catch (Exception e) {
            return "1";
        }
    }

    private Optional<List<Float>> readCachedVector(String key) {
        if (stringRedisTemplate == null) {
            return Optional.empty();
        }
        try {
            String raw = stringRedisTemplate.opsForValue().get(key);
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            float[] arr = objectMapper.readValue(raw, float[].class);
            if (arr == null || arr.length == 0) {
                return Optional.empty();
            }
            List<Float> list = new ArrayList<>(arr.length);
            for (float v : arr) {
                list.add(v);
            }
            return Optional.of(Collections.unmodifiableList(list));
        } catch (Exception e) {
            logger.debug("读取 Query 向量缓存失败: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private void writeCachedVector(String key, List<Float> vector) {
        if (stringRedisTemplate == null || vector == null || vector.isEmpty()) {
            return;
        }
        try {
            float[] arr = new float[vector.size()];
            for (int i = 0; i < vector.size(); i++) {
                arr[i] = vector.get(i);
            }
            stringRedisTemplate.opsForValue().set(key, objectMapper.writeValueAsString(arr), queryVectorTtl);
        } catch (Exception e) {
            logger.debug("写入 Query 向量缓存失败: {}", e.getMessage());
        }
    }

    private String normalizeQuery(String query) {
        if (query == null) {
            return "";
        }
        return query.trim().replaceAll("\\s+", " ");
    }

    private record CachedSearchHit(
            String fileMd5,
            Integer chunkId,
            String textContent,
            Double score,
            String fileName,
            String userId,
            String orgTag,
            Boolean isPublic,
            Integer pageNumber,
            String anchorText,
            String retrievalMode,
            String matchedChunkText,
            Long parentChunkId,
            Integer pageStart,
            Integer pageEnd
    ) {
        static CachedSearchHit from(SearchResult r) {
            return new CachedSearchHit(
                    r.getFileMd5(),
                    r.getChunkId(),
                    r.getTextContent(),
                    r.getScore(),
                    r.getFileName(),
                    r.getUserId(),
                    r.getOrgTag(),
                    r.getIsPublic(),
                    r.getPageNumber(),
                    r.getAnchorText(),
                    r.getRetrievalMode(),
                    r.getMatchedChunkText(),
                    r.getParentChunkId(),
                    r.getPageStart(),
                    r.getPageEnd()
            );
        }

        SearchResult toSearchResult() {
            SearchResult result = new SearchResult(
                    fileMd5,
                    chunkId,
                    textContent,
                    score,
                    userId,
                    orgTag,
                    Boolean.TRUE.equals(isPublic),
                    fileName,
                    pageNumber,
                    anchorText,
                    retrievalMode,
                    matchedChunkText,
                    parentChunkId,
                    pageStart,
                    pageEnd
            );
            result.setIsPublic(isPublic);
            return result;
        }
    }
}
