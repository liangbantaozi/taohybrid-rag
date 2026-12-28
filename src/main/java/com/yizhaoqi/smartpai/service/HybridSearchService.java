package com.yizhaoqi.smartpai.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.query_dsl.Operator;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch._types.query_dsl.TextQueryType;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.client.RerankClient;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.entity.SearchResult;
import com.yizhaoqi.smartpai.exception.CustomException;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.service.chunk.ContextualPrefixBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.stream.Collectors;

/**
 * 混合搜索服务，结合文本匹配和向量相似度搜索
 * 支持权限过滤，确保用户只能搜索其有权限访问的文档
 */
@Service
public class HybridSearchService {
    private static final int RRF_RANK_CONSTANT = 60;

    private static final Logger logger = LoggerFactory.getLogger(HybridSearchService.class);

    @Autowired
    private ElasticsearchClient esClient;

    @Autowired
    private EmbeddingClient embeddingClient;

    @Autowired
    private UserService userService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private OrgTagCacheService orgTagCacheService;

    @Autowired
    private FileUploadRepository fileUploadRepository;

    @Autowired(required = false)
    private RetrievalContextExpander retrievalContextExpander;

    @Autowired(required = false)
    private RetrievalCacheService retrievalCacheService;

    @Autowired(required = false)
    private QueryWeightAnalyzer queryWeightAnalyzer;

    @Autowired(required = false)
    private RerankClient rerankClient;

    @Autowired(required = false)
    private ContextualPrefixBuilder contextualPrefixBuilder;

    @Autowired(required = false)
    @Qualifier("ragIoExecutor")
    private ThreadPoolTaskExecutor ragIoExecutor;

    @Value("${elasticsearch.index-name:knowledge_base}")
    private String knowledgeIndexName;

    @Value("${rag.hybrid.dual-leg-rrf-enabled:true}")
    private boolean dualLegRrfEnabled = false;

    @Value("${rag.hybrid.candidate-multiplier:5}")
    private int candidateMultiplier = 5;

    @Value("${rag.hybrid.min-candidates:25}")
    private int minCandidates = 25;

    @Value("${rerank.candidate-window:25}")
    private int rerankCandidateWindow = 25;

    /**
     * 使用文本匹配和向量相似度进行混合搜索，支持权限过滤
     * 该方法确保用户只能搜索其有权限访问的文档（自己的文档、公开文档、所属组织的文档）
     *
     * @param query  查询字符串
     * @param userId 用户ID
     * @param topK   返回结果数量
     * @return 搜索结果列表
     */
    public List<SearchResult> searchWithPermission(String query, String userId, int topK) {
        if (dualLegRrfEnabled) {
            return executeParallelDynamicRrfSearch(query, userId, topK, true, true);
        }
        return executeSearchWithPermission(query, userId, topK, true);
    }

    /**
     * 生产级双路并行动态加权 RRF + Cross-Encoder 重排主链路。
     */
    public List<SearchResult> searchDynamicRrfRerankWithPermission(String query, String userId, int topK) {
        return executeParallelDynamicRrfSearch(query, userId, topK, true, true);
    }

    /**
     * 双路并行动态加权 RRF（关闭重排，用于消融评测或纯 RRF 场景）。
     */
    public List<SearchResult> searchDynamicRrfWithPermission(String query, String userId, int topK) {
        return executeParallelDynamicRrfSearch(query, userId, topK, true, false);
    }

    private List<SearchResult> executeParallelDynamicRrfSearch(String query,
                                                               String userId,
                                                               int topK,
                                                               boolean expandContext,
                                                               boolean enableRerank) {
        int safeTopK = Math.max(1, topK);
        String userDbId = null;
        List<String> userEffectiveTags = null;
        try {
            userEffectiveTags = getUserEffectiveOrgTags(userId);
            userDbId = getUserDbId(userId);

            String cacheMode = enableRerank ? "DYNAMIC_RRF_RERANK" : "DYNAMIC_RRF";
            if (retrievalCacheService != null) {
                Optional<List<SearchResult>> cached = retrievalCacheService.getSearchResults(
                        query, userDbId, userEffectiveTags, safeTopK, expandContext, cacheMode);
                if (cached.isPresent()) {
                    logger.debug("命中权限隔离检索缓存: mode={}, userId={}, query={}", cacheMode, userId, query);
                    return cached.get();
                }
            }

            int candidateSize = Math.max(
                    Math.max(safeTopK * Math.max(2, candidateMultiplier), Math.max(safeTopK, minCandidates)),
                    enableRerank ? Math.max(safeTopK, rerankCandidateWindow) : safeTopK
            );
            Query accessFilter = buildAccessFilter(userDbId, userEffectiveTags);
            Executor ioPool = ragIoExecutor != null ? ragIoExecutor : ForkJoinPool.commonPool();

            final String finalUserId = userId;
            CompletableFuture<List<CandidateHit>> denseFuture = CompletableFuture.supplyAsync(
                    () -> searchVectorCandidatesWithFilter(query, finalUserId, accessFilter, candidateSize),
                    ioPool
            );
            CompletableFuture<List<CandidateHit>> bm25Future = CompletableFuture.supplyAsync(
                    () -> searchConTraBm25CandidatesWithFilter(query, accessFilter, candidateSize),
                    ioPool
            );

            CompletableFuture.allOf(denseFuture, bm25Future).join();
            List<CandidateHit> denseHits = denseFuture.join();
            List<CandidateHit> bm25Hits = bm25Future.join();

            if (denseHits.isEmpty() && bm25Hits.isEmpty()) {
                return Collections.emptyList();
            }

            QueryWeightAnalyzer analyzer = queryWeightAnalyzer != null ? queryWeightAnalyzer : new QueryWeightAnalyzer();
            QueryWeightAnalyzer.WeightProfile weightProfile = analyzer.analyze(query);

            List<CandidateHit> fusedCandidates = fuseCandidatesByWeightedRrf(denseHits, bm25Hits, weightProfile);
            int window = enableRerank
                    ? Math.min(fusedCandidates.size(), Math.max(safeTopK, rerankCandidateWindow))
                    : Math.min(fusedCandidates.size(), safeTopK);
            List<CandidateHit> topWindow = new ArrayList<>(fusedCandidates.subList(0, window));

            List<SearchResult> windowResults = topWindow.stream().map(CandidateHit::result).toList();
            attachFileNames(windowResults);

            List<SearchResult> selectedResults;
            if (enableRerank && rerankClient != null && rerankClient.isOperational() && topWindow.size() > 1) {
                ContextualPrefixBuilder prefixBuilder = contextualPrefixBuilder != null
                        ? contextualPrefixBuilder
                        : new ContextualPrefixBuilder();
                List<String> rerankDocs = topWindow.stream()
                        .map(hit -> resolveConTraTextForRerank(hit, prefixBuilder))
                        .toList();
                Optional<List<RerankClient.RerankScore>> reranked = rerankClient.rerank(query, rerankDocs, safeTopK);
                if (reranked.isPresent() && !reranked.get().isEmpty()) {
                    selectedResults = new ArrayList<>(reranked.get().size());
                    for (RerankClient.RerankScore item : reranked.get()) {
                        SearchResult candidate = topWindow.get(item.index()).result();
                        candidate.setScore(item.relevanceScore());
                        candidate.setRetrievalMode("HYBRID_RRF_RERANK");
                        selectedResults.add(candidate);
                    }
                } else {
                    selectedResults = windowResults.subList(0, Math.min(safeTopK, windowResults.size()));
                }
            } else {
                selectedResults = windowResults.subList(0, Math.min(safeTopK, windowResults.size()));
            }

            List<SearchResult> finalResults = expandContext
                    ? expandResultsIfAvailable(selectedResults, userDbId, userEffectiveTags)
                    : selectedResults;

            if (retrievalCacheService != null) {
                retrievalCacheService.putSearchResults(
                        query, userDbId, userEffectiveTags, safeTopK, expandContext, cacheMode, finalResults);
            }
            return finalResults;
        } catch (Exception e) {
            logger.error("并行双路动态 RRF 检索异常，回退权限文本检索: userId={}, query={}", userId, query, e);
            try {
                String fallbackUserDbId = userDbId != null ? userDbId : getUserDbId(userId);
                List<String> fallbackTags = userEffectiveTags != null ? userEffectiveTags : getUserEffectiveOrgTags(userId);
                List<SearchResult> fallbackResults = textOnlySearchWithPermission(query, fallbackUserDbId, fallbackTags, safeTopK);
                return expandContext
                        ? expandResultsIfAvailable(fallbackResults, fallbackUserDbId, fallbackTags)
                        : fallbackResults;
            } catch (Exception fallbackEx) {
                logger.error("后备文本检索亦失败", fallbackEx);
                return Collections.emptyList();
            }
        }
    }

    private Query buildAccessFilter(String userDbId, List<String> userEffectiveTags) {
        return Query.of(f -> f.bool(bf -> bf
                .should(s1 -> s1.term(t -> t.field("userId").value(userDbId)))
                .should(s2 -> s2.term(t -> t.field("public").value(true)))
                .should(s3 -> {
                    if (userEffectiveTags == null || userEffectiveTags.isEmpty()) {
                        return s3.matchNone(mn -> mn);
                    } else if (userEffectiveTags.size() == 1) {
                        return s3.term(t -> t.field("orgTag").value(userEffectiveTags.get(0)));
                    }
                    return s3.bool(inner -> {
                        userEffectiveTags.forEach(tag -> inner.should(sh -> sh.term(t -> t.field("orgTag").value(tag))));
                        return inner;
                    });
                })
        ));
    }

    private List<CandidateHit> searchVectorCandidatesWithFilter(String query,
                                                                String userId,
                                                                Query accessFilter,
                                                                int candidateSize) {
        try {
            List<Float> queryVector = embedToVectorList(query, userId);
            if (queryVector == null || queryVector.isEmpty()) {
                return Collections.emptyList();
            }
            int numCandidates = Math.max(candidateSize * 4, 100);
            SearchResponse<EsDocument> response = esClient.search(s -> s
                    .index(knowledgeIndexName)
                    .knn(kn -> kn
                            .field("vector")
                            .queryVector(queryVector)
                            .k(candidateSize)
                            .numCandidates(numCandidates)
                            .filter(accessFilter)
                    )
                    .size(candidateSize), EsDocument.class);

            return response.hits().hits().stream()
                    .filter(hit -> hit.source() != null)
                    .map(hit -> toCandidateHit(hit.source(), hit.score(), "VECTOR"))
                    .toList();
        } catch (Exception e) {
            logger.warn("并行向量召回路异常，自动由 BM25 路兜底: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<CandidateHit> searchConTraBm25CandidatesWithFilter(String query,
                                                                    Query accessFilter,
                                                                    int candidateSize) {
        try {
            SearchResponse<EsDocument> response = esClient.search(s -> s
                    .index(knowledgeIndexName)
                    .query(q -> q.bool(b -> b
                            .must(m -> m.multiMatch(mm -> mm
                                    .query(query)
                                    .fields("contextualText^1.2", "textContent^1.0")
                                    .type(TextQueryType.BestFields)
                            ))
                            .filter(accessFilter)
                    ))
                    .size(candidateSize), EsDocument.class);

            return response.hits().hits().stream()
                    .filter(hit -> hit.source() != null)
                    .map(hit -> toCandidateHit(hit.source(), hit.score(), "TEXT_ONLY"))
                    .toList();
        } catch (Exception e) {
            logger.warn("并行 BM25 召回路异常，自动由向量路兜底: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    private CandidateHit toCandidateHit(EsDocument doc, Double score, String mode) {
        SearchResult sr = new SearchResult(
                doc.getFileMd5(),
                doc.getChunkId(),
                doc.getTextContent(),
                score,
                doc.getUserId(),
                doc.getOrgTag(),
                doc.isPublic(),
                null,
                doc.getPageNumber(),
                doc.getAnchorText(),
                mode,
                doc.getTextContent(),
                doc.getParentChunkId()
        );
        return new CandidateHit(sr, doc.getContextualText(), doc.getSectionPath());
    }

    List<CandidateHit> fuseCandidatesByWeightedRrf(List<CandidateHit> denseHits,
                                                   List<CandidateHit> bm25Hits,
                                                   QueryWeightAnalyzer.WeightProfile profile) {
        Map<String, CandidateHit> candidates = new LinkedHashMap<>();
        Map<String, Double> scores = new LinkedHashMap<>();
        double denseW = profile != null ? profile.denseWeight() : 0.5d;
        double bm25W = profile != null ? profile.bm25Weight() : 0.5d;

        addWeightedRrfScores(candidates, scores, denseHits, denseW);
        addWeightedRrfScores(candidates, scores, bm25Hits, bm25W);

        return candidates.entrySet().stream()
                .map(entry -> {
                    CandidateHit hit = entry.getValue();
                    hit.result().setScore(scores.get(entry.getKey()));
                    hit.result().setRetrievalMode("HYBRID_DYNAMIC_RRF");
                    return hit;
                })
                .sorted((left, right) -> Double.compare(right.result().getScore(), left.result().getScore()))
                .toList();
    }

    private void addWeightedRrfScores(Map<String, CandidateHit> candidates,
                                      Map<String, Double> scores,
                                      List<CandidateHit> hits,
                                      double weight) {
        if (hits == null || hits.isEmpty() || weight <= 0d) {
            return;
        }
        for (int index = 0; index < hits.size(); index++) {
            CandidateHit hit = hits.get(index);
            if (hit == null || hit.result() == null || hit.result().getFileMd5() == null) {
                continue;
            }
            String key = hit.result().getFileMd5() + ":" + hit.result().getChunkId();
            candidates.putIfAbsent(key, hit);
            scores.merge(key, weight / (RRF_RANK_CONSTANT + index + 1), Double::sum);
        }
    }

    private String resolveConTraTextForRerank(CandidateHit hit, ContextualPrefixBuilder prefixBuilder) {
        if (hit.contextualText() != null && !hit.contextualText().isBlank()) {
            return hit.contextualText();
        }
        SearchResult r = hit.result();
        String raw = r.getMatchedChunkText() != null ? r.getMatchedChunkText() : r.getTextContent();
        return prefixBuilder.buildContextualText(
                r.getFileName(),
                hit.sectionPath(),
                null,
                r.getPageNumber(),
                raw
        );
    }

    record CandidateHit(SearchResult result, String contextualText, String sectionPath) {
    }

    private List<SearchResult> executeSearchWithPermission(String query, String userId, int topK, boolean expandContext) {
        logger.debug("开始带权限搜索，查询: {}, 用户ID: {}", query, userId);

        String userDbId = null;
        List<String> userEffectiveTags = null;
        try {
            // 获取用户有效的组织标签（包含层级关系）
            userEffectiveTags = getUserEffectiveOrgTags(userId);
            logger.debug("用户 {} 的有效组织标签: {}", userId, userEffectiveTags);

            // 获取用户的数据库ID用于权限过滤
            userDbId = getUserDbId(userId);
            logger.debug("用户 {} 的数据库ID: {}", userId, userDbId);

            // 生成查询向量
            final List<Float> queryVector = embedToVectorList(query, userId);

            // 如果向量生成失败，仅使用文本匹配
            if (queryVector == null) {
                logger.warn("向量生成失败，仅使用文本匹配进行搜索");
                List<SearchResult> fallbackResults = textOnlySearchWithPermission(query, userDbId, userEffectiveTags, topK);
                return expandContext
                        ? expandResultsIfAvailable(fallbackResults, userDbId, userEffectiveTags)
                        : fallbackResults;
            }

            logger.debug("向量生成成功，开始执行混合搜索 KNN");

            final String finalUserDbId = userDbId;
            final List<String> finalUserEffectiveTags = userEffectiveTags;
            Query accessFilter = Query.of(f -> f.bool(bf -> bf
                    // 条件1: 用户可访问自己的文档
                    .should(s1 -> s1.term(t -> t.field("userId").value(finalUserDbId)))
                    // 条件2: 公开文档
                    .should(s2 -> s2.term(t -> t.field("public").value(true)))
                    // 条件3: 组织标签
                    .should(s3 -> {
                        if (finalUserEffectiveTags.isEmpty()) {
                            return s3.matchNone(mn -> mn);
                        } else if (finalUserEffectiveTags.size() == 1) {
                            return s3.term(t -> t.field("orgTag").value(finalUserEffectiveTags.get(0)));
                        } else {
                            return s3.bool(inner -> {
                                finalUserEffectiveTags.forEach(tag -> inner.should(sh2 -> sh2.term(t -> t.field("orgTag").value(tag))));
                                return inner;
                            });
                        }
                    })
            ));

            SearchResponse<EsDocument> response = esClient.search(s -> {
                        s.index(knowledgeIndexName);
                        // KNN 召回
                        int recallK = topK * 30; // KNN 召回窗口
                        s.knn(kn -> kn
                                .field("vector")
                                .queryVector(queryVector)
                                .k(recallK)
                                .numCandidates(recallK)
                                .filter(accessFilter)
                        );
                        // 必须命中关键词 + 权限过滤
                        s.query(q -> q.bool(b -> b
                                .must(mst -> mst.match(m -> m.field("textContent").query(query)))
                                .filter(accessFilter)
                        ));

                        // 第二阶段 BM25 rescore
                        s.rescore(r -> r
                                .windowSize(recallK)
                                .query(rq -> rq
                                        .queryWeight(0.2d)               // 保留部分 KNN 分
                                        .rescoreQueryWeight(1.0d)        // BM25 主导
                                        .query(rqq -> rqq.match(m -> m
                                                .field("textContent")
                                                .query(query)
                                                .operator(Operator.And)
                                        ))
                                )
                        );
                        s.size(topK);
                        return s;
                    }, EsDocument.class);

            logger.debug("Elasticsearch查询执行完成，命中数量: {}, 最大分数: {}", 
                response.hits().total().value(), response.hits().maxScore());

            List<SearchResult> results = response.hits().hits().stream()
                    .map(hit -> {
                        assert hit.source() != null;
                        logger.debug("搜索结果 - 文件: {}, 块: {}, 分数: {}, 内容: {}", 
                            hit.source().getFileMd5(), hit.source().getChunkId(), hit.score(), 
                            hit.source().getTextContent().substring(0, Math.min(50, hit.source().getTextContent().length())));
                        return new SearchResult(
                                hit.source().getFileMd5(),
                                hit.source().getChunkId(),
                                hit.source().getTextContent(),
                                hit.score(),
                                hit.source().getUserId(),
                                hit.source().getOrgTag(),
                                hit.source().isPublic(),
                                null,
                                hit.source().getPageNumber(),
                                hit.source().getAnchorText(),
                                "HYBRID",
                                hit.source().getTextContent(),
                                hit.source().getParentChunkId()
                        );
                    })
                    .toList();

            logger.debug("返回搜索结果数量: {}", results.size());
            attachFileNames(results);
            return expandContext
                    ? expandResultsIfAvailable(results, userDbId, userEffectiveTags)
                    : results;
        } catch (Exception e) {
            logger.error("带权限的搜索失败", e);
            // 发生异常时尝试使用纯文本搜索作为后备方案
            try {
                logger.info("尝试使用纯文本搜索作为后备方案");
                String fallbackUserDbId = userDbId != null ? userDbId : getUserDbId(userId);
                List<String> fallbackTags = userEffectiveTags != null ? userEffectiveTags : getUserEffectiveOrgTags(userId);
                List<SearchResult> fallbackResults = textOnlySearchWithPermission(query, fallbackUserDbId, fallbackTags, topK);
                return expandContext
                        ? expandResultsIfAvailable(fallbackResults, fallbackUserDbId, fallbackTags)
                        : fallbackResults;
            } catch (Exception fallbackError) {
                logger.error("后备搜索也失败", fallbackError);
                return Collections.emptyList();
            }
        }
    }

    /** Executes the permission-aware BM25 baseline used by retrieval evaluation. */
    public List<SearchResult> searchBm25WithPermission(String query, String userId, int topK) {
        List<String> userEffectiveTags = getUserEffectiveOrgTags(userId);
        return textOnlySearchWithPermission(query, getUserDbId(userId), userEffectiveTags, topK);
    }

    /** Executes a pure KNN baseline with the same document permissions as hybrid search. */
    public List<SearchResult> searchVectorWithPermission(String query, String userId, int topK) {
        try {
            List<String> userEffectiveTags = getUserEffectiveOrgTags(userId);
            String userDbId = getUserDbId(userId);
            List<Float> queryVector = embedToVectorList(query, userId);
            if (queryVector == null) {
                logger.warn("向量生成失败，VECTOR 基线返回空结果");
                return Collections.emptyList();
            }

            SearchResponse<EsDocument> response = esClient.search(s -> s
                    .index(knowledgeIndexName)
                    .knn(kn -> kn
                            .field("vector")
                            .queryVector(queryVector)
                            .k(topK)
                            .numCandidates(Math.max(topK * 30, 100))
                            .filter(f -> f.bool(bf -> bf
                                    .should(s1 -> s1.term(t -> t.field("userId").value(userDbId)))
                                    .should(s2 -> s2.term(t -> t.field("public").value(true)))
                                    .should(s3 -> {
                                        if (userEffectiveTags.isEmpty()) {
                                            return s3.matchNone(mn -> mn);
                                        } else if (userEffectiveTags.size() == 1) {
                                            return s3.term(t -> t.field("orgTag").value(userEffectiveTags.get(0)));
                                        }
                                        return s3.bool(inner -> {
                                            userEffectiveTags.forEach(tag -> inner.should(sh -> sh.term(t -> t.field("orgTag").value(tag))));
                                            return inner;
                                        });
                                    })
                            ))
                    )
                    .size(topK), EsDocument.class);

            List<SearchResult> results = response.hits().hits().stream()
                    .map(hit -> {
                        assert hit.source() != null;
                        return new SearchResult(
                                hit.source().getFileMd5(), hit.source().getChunkId(), hit.source().getTextContent(), hit.score(),
                                hit.source().getUserId(), hit.source().getOrgTag(), hit.source().isPublic(), null,
                                hit.source().getPageNumber(), hit.source().getAnchorText(), "VECTOR", hit.source().getTextContent(),
                                hit.source().getParentChunkId());
                    })
                    .toList();
            attachFileNames(results);
            return results;
        } catch (Exception e) {
            logger.error("纯向量搜索失败", e);
            return Collections.emptyList();
        }
    }

    /** Returns the best chunk per source file for document-level retrieval evaluation. */
    public List<SearchResult> searchDistinctFilesWithPermission(String query, String userId, int topK) {
        if (dualLegRrfEnabled) {
            return distinctByFileMd5(executeParallelDynamicRrfSearch(query, userId, evaluationCandidateSize(topK), false, true), topK);
        }
        return distinctByFileMd5(executeSearchWithPermission(query, userId, evaluationCandidateSize(topK), false), topK);
    }

    /** Legacy single-request rescore hybrid baseline for side-by-side ablation evaluation. */
    public List<SearchResult> searchLegacyHybridDistinctFilesWithPermission(String query, String userId, int topK) {
        return distinctByFileMd5(executeSearchWithPermission(query, userId, evaluationCandidateSize(topK), false), topK);
    }

    /** Parallel dual-leg dynamic weighted RRF without Cross-Encoder reranking. */
    public List<SearchResult> searchDynamicRrfDistinctFilesWithPermission(String query, String userId, int topK) {
        return distinctByFileMd5(executeParallelDynamicRrfSearch(query, userId, evaluationCandidateSize(topK), false, false), topK);
    }

    /** Parallel dual-leg dynamic weighted RRF + Cross-Encoder reranking. */
    public List<SearchResult> searchDynamicRrfRerankDistinctFilesWithPermission(String query, String userId, int topK) {
        return distinctByFileMd5(executeParallelDynamicRrfSearch(query, userId, evaluationCandidateSize(topK), false, true), topK);
    }

    /** Returns the best BM25 chunk per source file for document-level retrieval evaluation. */
    public List<SearchResult> searchBm25DistinctFilesWithPermission(String query, String userId, int topK) {
        return distinctByFileMd5(searchBm25WithPermission(query, userId, evaluationCandidateSize(topK)), topK);
    }

    /** Returns the best pure-vector chunk per source file for document-level retrieval evaluation. */
    public List<SearchResult> searchVectorDistinctFilesWithPermission(String query, String userId, int topK) {
        return distinctByFileMd5(searchVectorWithPermission(query, userId, evaluationCandidateSize(topK)), topK);
    }

    /**
     * Evaluation-only RRF experiment. Dense and BM25 each contribute independent candidates;
     * no keyword match is required for a dense candidate to remain eligible.
     */
    public List<SearchResult> searchRrfDistinctFilesWithPermission(String query, String userId, int topK) {
        int candidateSize = evaluationCandidateSize(topK);
        List<SearchResult> denseResults = searchVectorWithPermission(query, userId, candidateSize);
        List<SearchResult> bm25Results = searchBm25WithPermission(query, userId, candidateSize);
        return distinctByFileMd5(fuseByRrf(denseResults, bm25Results), topK);
    }

    private List<SearchResult> fuseByRrf(List<SearchResult> denseResults, List<SearchResult> bm25Results) {
        Map<String, SearchResult> candidates = new LinkedHashMap<>();
        Map<String, Double> scores = new LinkedHashMap<>();
        addRrfScores(candidates, scores, denseResults);
        addRrfScores(candidates, scores, bm25Results);

        return candidates.entrySet().stream()
                .map(entry -> {
                    SearchResult result = entry.getValue();
                    result.setScore(scores.get(entry.getKey()));
                    result.setRetrievalMode("HYBRID_RRF");
                    return result;
                })
                .sorted((left, right) -> Double.compare(right.getScore(), left.getScore()))
                .toList();
    }

    private void addRrfScores(Map<String, SearchResult> candidates, Map<String, Double> scores, List<SearchResult> results) {
        for (int index = 0; index < results.size(); index++) {
            SearchResult result = results.get(index);
            String key = result.getFileMd5() + ":" + result.getChunkId();
            candidates.putIfAbsent(key, result);
            scores.merge(key, 1d / (RRF_RANK_CONSTANT + index + 1), Double::sum);
        }
    }

    /**
     * 仅使用文本匹配的带权限搜索方法
     */
    private List<SearchResult> textOnlySearchWithPermission(String query, String userDbId, List<String> userEffectiveTags, int topK) {
        try {
            logger.debug("开始执行纯文本搜索，用户数据库ID: {}, 标签: {}", userDbId, userEffectiveTags);

            SearchResponse<EsDocument> response = esClient.search(s -> s
                    .index(knowledgeIndexName)
                    .query(q -> q
                            .bool(b -> b
                                    // 匹配内容相关性
                                    .must(m -> m
                                            .match(ma -> ma
                                                    .field("textContent")
                                                    .query(query)
                                            )
                                    )
                                    // 权限过滤
                                    .filter(f -> f
                                            .bool(bf -> bf
                                                    // 条件1: 用户可以访问自己的文档
                                                    .should(s1 -> s1
                                                            .term(t -> t
                                                                    .field("userId")
                                                                    .value(userDbId)
                                                            )
                                                    )
                                                    // 条件2: 用户可以访问公开的文档
                                                    .should(s2 -> s2
                                                            .term(t -> t
                                                                    .field("public")
                                                                    .value(true)
                                                            )
                                                    )
                                                    // 条件3: 用户可以访问其所属组织的文档（包含层级关系）
                                                    .should(s3 -> {
                                                        if (userEffectiveTags.isEmpty()) {
                                                            return s3.matchNone(mn -> mn);
                                                        } else if (userEffectiveTags.size() == 1) {
                                                            // 单个标签使用 term 查询
                                                            return s3.term(t -> t
                                                                    .field("orgTag")
                                                                    .value(userEffectiveTags.get(0))
                                                            );
                                                        } else {
                                                            // 多个标签使用 bool should 组合多个 term 查询
                                                            return s3.bool(innerBool -> {
                                                                userEffectiveTags.forEach(tag ->
                                                                        innerBool.should(sh -> sh.term(t -> t
                                                                                .field("orgTag")
                                                                                .value(tag)
                                                                        ))
                                                                );
                                                                return innerBool;
                                                            });
                                                        }
                                                    })
                                            )
                                    )
                            )
                    )
                    .minScore(0.3d)
                    .size(topK),
                    EsDocument.class
            );

            logger.debug("纯文本查询执行完成，命中数量: {}, 最大分数: {}", 
                response.hits().total().value(), response.hits().maxScore());

            List<SearchResult> results = response.hits().hits().stream()
                    .map(hit -> {
                        assert hit.source() != null;
                        logger.debug("纯文本搜索结果 - 文件: {}, 块: {}, 分数: {}, 内容: {}", 
                            hit.source().getFileMd5(), hit.source().getChunkId(), hit.score(), 
                            hit.source().getTextContent().substring(0, Math.min(50, hit.source().getTextContent().length())));
                        return new SearchResult(
                                hit.source().getFileMd5(),
                                hit.source().getChunkId(),
                                hit.source().getTextContent(),
                                hit.score(),
                                hit.source().getUserId(),
                                hit.source().getOrgTag(),
                                hit.source().isPublic(),
                                null,
                                hit.source().getPageNumber(),
                                hit.source().getAnchorText(),
                                "TEXT_ONLY",
                                hit.source().getTextContent(),
                                hit.source().getParentChunkId()
                        );
                    })
                    .toList();

            logger.debug("返回纯文本搜索结果数量: {}", results.size());
            attachFileNames(results);
            return results;
        } catch (Exception e) {
            logger.error("纯文本搜索失败", e);
            return new ArrayList<>();
        }
    }

    /**
     * 原始搜索方法，不包含权限过滤，保留向后兼容性
     */
    public List<SearchResult> search(String query, int topK) {
        try {
            logger.debug("开始混合检索，查询: {}, topK: {}", query, topK);
            logger.warn("使用了没有权限过滤的搜索方法，建议使用 searchWithPermission 方法");

            // 生成查询向量
            final List<Float> queryVector = embedToVectorList(query, "system");
            
            // 如果向量生成失败，仅使用文本匹配
            if (queryVector == null) {
                logger.warn("向量生成失败，仅使用文本匹配进行搜索");
                return textOnlySearch(query, topK);
            }

            SearchResponse<EsDocument> response = esClient.search(s -> {
                        s.index(knowledgeIndexName);
                        int recallK = topK * 30;
                        s.knn(kn -> kn
                                .field("vector")
                                .queryVector(queryVector)
                                .k(recallK)
                                .numCandidates(recallK)
                        );

                        // 过滤仅保留包含关键词的文本
                        s.query(q -> q.match(m -> m.field("textContent").query(query)));

                        // rescore BM25
                        s.rescore(r -> r
                                .windowSize(recallK)
                                .query(rq -> rq
                                        .queryWeight(0.2d)
                                        .rescoreQueryWeight(1.0d)
                                        .query(rqq -> rqq.match(m -> m
                                                .field("textContent")
                                                .query(query)
                                                .operator(Operator.And)
                                        ))
                                )
                        );
                        s.size(topK);
                        return s;
                    }, EsDocument.class);

            return response.hits().hits().stream()
                    .map(hit -> {
                        assert hit.source() != null;
                        return new SearchResult(
                                hit.source().getFileMd5(),
                                hit.source().getChunkId(),
                                hit.source().getTextContent(),
                                hit.score(),
                                null,
                                null,
                                false,
                                null,
                                hit.source().getPageNumber(),
                                hit.source().getAnchorText(),
                                "HYBRID",
                                hit.source().getTextContent(),
                                hit.source().getParentChunkId()
                        );
                    })
                    .toList();
        } catch (Exception e) {
            logger.error("搜索失败", e);
            // 发生异常时尝试使用纯文本搜索作为后备方案
            try {
                logger.info("尝试使用纯文本搜索作为后备方案");
                return textOnlySearch(query, topK);
            } catch (Exception fallbackError) {
                logger.error("后备搜索也失败", fallbackError);
                throw new RuntimeException("搜索完全失败", fallbackError);
            }
        }
    }

    /**
     * 仅使用文本匹配的搜索方法
     */
    private List<SearchResult> textOnlySearch(String query, int topK) throws Exception {
        SearchResponse<EsDocument> response = esClient.search(s -> s
                .index(knowledgeIndexName)
                .query(q -> q
                        .match(m -> m
                                .field("textContent")
                                .query(query)
                        )
                )
                .size(topK),
                EsDocument.class
        );

        return response.hits().hits().stream()
                .map(hit -> {
                    assert hit.source() != null;
                    return new SearchResult(
                            hit.source().getFileMd5(),
                            hit.source().getChunkId(),
                            hit.source().getTextContent(),
                            hit.score(),
                            null,
                            null,
                            false,
                            null,
                            hit.source().getPageNumber(),
                            hit.source().getAnchorText(),
                            "TEXT_ONLY",
                            hit.source().getTextContent(),
                            hit.source().getParentChunkId()
                    );
                })
                .toList();
    }

    /**
     * 生成查询向量，支持 SingleFlight 并发去重与 Redis Query 向量缓存，失败时返回 null
     */
    private List<Float> embedToVectorList(String text, String requesterId) {
        try {
            if (retrievalCacheService != null) {
                String modelVer = safeCurrentModelVersion();
                return retrievalCacheService.getOrComputeQueryVector(
                        text,
                        modelVer,
                        () -> computeRawQueryVector(text, requesterId)
                );
            }
            return computeRawQueryVector(text, requesterId);
        } catch (Exception e) {
            logger.error("生成向量失败", e);
            return null;
        }
    }

    private List<Float> computeRawQueryVector(String text, String requesterId) {
        List<float[]> vecs = embeddingClient.embed(List.of(text), requesterId, EmbeddingClient.UsageType.QUERY);
        if (vecs == null || vecs.isEmpty()) {
            logger.warn("生成的向量为空");
            return null;
        }
        float[] raw = vecs.get(0);
        List<Float> list = new ArrayList<>(raw.length);
        for (float v : raw) {
            list.add(v);
        }
        return list;
    }

    private String safeCurrentModelVersion() {
        try {
            String ver = embeddingClient.currentModelVersion();
            return (ver == null || ver.isBlank()) ? "default" : ver;
        } catch (Exception ignored) {
            return "default";
        }
    }
    
    /**
     * 获取用户的有效组织标签（包含层级关系）
     */
    private List<String> getUserEffectiveOrgTags(String userId) {
        logger.debug("获取用户有效组织标签，用户ID: {}", userId);
        try {
            // 获取用户名
            User user;
            try {
                Long userIdLong = Long.parseLong(userId);
                logger.debug("解析用户ID为Long: {}", userIdLong);
                user = userRepository.findById(userIdLong)
                    .orElseThrow(() -> new CustomException("User not found with ID: " + userId, HttpStatus.NOT_FOUND));
                logger.debug("通过ID找到用户: {}", user.getUsername());
            } catch (NumberFormatException e) {
                // 如果userId不是数字格式，则假设它就是username
                logger.debug("用户ID不是数字格式，作为用户名查找: {}", userId);
                user = userRepository.findByUsername(userId)
                    .orElseThrow(() -> new CustomException("User not found: " + userId, HttpStatus.NOT_FOUND));
                logger.debug("通过用户名找到用户: {}", user.getUsername());
            }
            
            // 通过orgTagCacheService获取用户的有效标签集合
            List<String> effectiveTags = orgTagCacheService.getUserEffectiveOrgTags(user.getUsername());
            logger.debug("用户 {} 的有效组织标签: {}", user.getUsername(), effectiveTags);
            return effectiveTags;
        } catch (Exception e) {
            logger.error("获取用户有效组织标签失败: {}", e.getMessage(), e);
            return Collections.emptyList(); // 返回空列表作为默认值
        }
    }

    /**
     * 获取用户的数据库ID用于权限过滤
     */
    private String getUserDbId(String userId) {
        logger.debug("获取用户数据库ID，用户ID: {}", userId);
        try {
            // 获取用户名
            User user;
            try {
                Long userIdLong = Long.parseLong(userId);
                logger.debug("解析用户ID为Long: {}", userIdLong);
                user = userRepository.findById(userIdLong)
                    .orElseThrow(() -> new CustomException("User not found with ID: " + userId, HttpStatus.NOT_FOUND));
                logger.debug("通过ID找到用户: {}", user.getUsername());
                return userIdLong.toString(); // 如果输入已经是数字ID，直接返回
            } catch (NumberFormatException e) {
                // 如果userId不是数字格式，则假设它就是username
                logger.debug("用户ID不是数字格式，作为用户名查找: {}", userId);
                user = userRepository.findByUsername(userId)
                    .orElseThrow(() -> new CustomException("User not found: " + userId, HttpStatus.NOT_FOUND));
                logger.debug("通过用户名找到用户: {}, ID: {}", user.getUsername(), user.getId());
                return user.getId().toString(); // 返回用户的数据库ID
            }
        } catch (Exception e) {
            logger.error("获取用户数据库ID失败: {}", e.getMessage(), e);
            throw new RuntimeException("获取用户数据库ID失败", e);
        }
    }

    private List<SearchResult> expandResultsIfAvailable(List<SearchResult> results,
                                                        String userDbId,
                                                        List<String> userEffectiveTags) {
        if (retrievalContextExpander == null || results == null || results.isEmpty()) {
            return results;
        }
        return retrievalContextExpander.expand(results, userDbId, userEffectiveTags);
    }

    private void attachFileNames(List<SearchResult> results) {
        if (results == null || results.isEmpty()) {
            return;
        }
        try {
            // 收集所有唯一的 fileMd5
            Set<String> md5Set = results.stream()
                    .map(SearchResult::getFileMd5)
                    .collect(Collectors.toSet());
            List<FileUpload> uploads = fileUploadRepository.findByFileMd5In(new java.util.ArrayList<>(md5Set));
            Map<String, String> md5ToName = uploads.stream()
                    .collect(Collectors.toMap(FileUpload::getFileMd5, FileUpload::getFileName, (existing, replacement) -> existing));
            // 填充文件名
            results.forEach(r -> r.setFileName(md5ToName.get(r.getFileMd5())));
        } catch (Exception e) {
            logger.error("补充文件名失败", e);
        }
    }

    private int evaluationCandidateSize(int topK) {
        return Math.max(topK, Math.min(topK * 10, 100));
    }

    private List<SearchResult> distinctByFileMd5(List<SearchResult> results, int topK) {
        if (results == null || results.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, SearchResult> bestByFile = new LinkedHashMap<>();
        for (SearchResult result : results) {
            if (result.getFileMd5() == null) {
                continue;
            }
            bestByFile.putIfAbsent(result.getFileMd5(), result);
            if (bestByFile.size() >= topK) {
                break;
            }
        }
        return new ArrayList<>(bestByFile.values());
    }
}
