package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.entity.SearchResult;
import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.service.chunk.ChunkingProperties;
import com.yizhaoqi.smartpai.service.chunk.ContextualPrefixBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * 检索侧上下文扩展器：
 * 命中 child 后优先按 parentChunkId 扩展父块，超长或缺失时回退邻近窗口，
 * 同时执行权限复核、同父块/窗口覆盖去重、单条与总长预算控长，并保持 child 引用定位字段不变。
 */
@Service
public class RetrievalContextExpander {

    private static final Logger logger = LoggerFactory.getLogger(RetrievalContextExpander.class);
    private static final int MIN_OVERLAP_LENGTH = 4;
    private static final int CORE_PROBE_LENGTH = 24;

    private final DocumentVectorRepository documentVectorRepository;
    private final ChunkingProperties chunkingProperties;

    @Autowired
    public RetrievalContextExpander(DocumentVectorRepository documentVectorRepository,
                                    ChunkingProperties chunkingProperties) {
        this.documentVectorRepository = documentVectorRepository;
        this.chunkingProperties = chunkingProperties != null ? chunkingProperties : new ChunkingProperties();
    }

    public List<SearchResult> expand(List<SearchResult> hits,
                                     String userDbId,
                                     Collection<String> effectiveOrgTags) {
        if (hits == null || hits.isEmpty()) {
            return Collections.emptyList();
        }

        Set<String> orgTagSet = normalizeOrgTags(effectiveOrgTags);
        Set<Long> parentIds = collectParentIds(hits);
        Map<Long, DocumentVector> parentById = loadParentsSafely(parentIds);
        Map<Long, PageRange> parentPageRanges = parentById.isEmpty()
                ? Collections.emptyMap()
                : loadParentPageRangesSafely(parentById.keySet());

        int maxParentLength = chunkingProperties.getRetrievalContextMaxParentLength();
        int maxSnippetLength = chunkingProperties.getRetrievalContextMaxSnippetLength();
        int maxTotalLength = chunkingProperties.getRetrievalContextMaxTotalLength();
        int minRetainLength = Math.max(0, chunkingProperties.getRetrievalContextMinRetainLength());

        List<SearchResult> expandedResults = new ArrayList<>(hits.size());
        Set<ParentKey> adoptedParents = new HashSet<>();
        Set<ChunkKey> coveredChunkKeys = new HashSet<>();
        int usedTotalLength = 0;

        for (SearchResult hit : hits) {
            if (hit == null) {
                continue;
            }
            if (maxTotalLength > 0 && usedTotalLength >= maxTotalLength) {
                break;
            }

            String originalChildText = resolveOriginalChildText(hit);
            ChunkKey hitChunkKey = buildChunkKey(hit);
            ParentKey adoptedParentKey = null;
            Map<Integer, NeighborChunk> mergedWindowChunks = Collections.emptyMap();
            String candidateText = null;

            DocumentVector parent = (hit.getParentChunkId() != null)
                    ? parentById.get(hit.getParentChunkId())
                    : null;
            if (isEligibleParent(parent, hit, userDbId, orgTagSet, maxParentLength)) {
                ParentKey parentKey = new ParentKey(hit.getFileMd5(), hit.getParentChunkId());
                if (adoptedParents.contains(parentKey)) {
                    continue;
                }
                adoptedParentKey = parentKey;
                candidateText = parent.getTextContent().trim();
            } else {
                if (hitChunkKey != null && coveredChunkKeys.contains(hitChunkKey)) {
                    continue;
                }
                NeighborExpansion neighborExpansion = expandWithNeighbors(hit, originalChildText, userDbId, orgTagSet);
                candidateText = neighborExpansion.mergedText;
                mergedWindowChunks = neighborExpansion.includedChunks;
            }

            if (candidateText == null) {
                candidateText = originalChildText;
            }

            String finalText = candidateText;
            if (maxSnippetLength > 0 && finalText.length() > maxSnippetLength) {
                finalText = cropAroundMatchedText(finalText, originalChildText, maxSnippetLength);
            }

            if (maxTotalLength > 0) {
                int remainingBudget = maxTotalLength - usedTotalLength;
                if (remainingBudget <= 0) {
                    break;
                }
                if (finalText.length() > remainingBudget) {
                    if (!expandedResults.isEmpty() && minRetainLength > 0 && remainingBudget < minRetainLength) {
                        break;
                    }
                    finalText = cropAroundMatchedText(finalText, originalChildText, remainingBudget);
                    String trimmedOriginal = trimToNull(originalChildText);
                    if (trimmedOriginal != null
                            && trimmedOriginal.length() <= remainingBudget
                            && !isTextCovered(finalText, trimmedOriginal)) {
                        finalText = trimmedOriginal;
                    }
                    if (finalText.isEmpty() && !candidateText.isEmpty()) {
                        finalText = candidateText.substring(0, Math.min(remainingBudget, candidateText.length()));
                    }
                }
            }

            Integer pageStart = null;
            Integer pageEnd = null;
            if (adoptedParentKey != null) {
                adoptedParents.add(adoptedParentKey);
                if (hitChunkKey != null && isTextCovered(finalText, originalChildText)) {
                    coveredChunkKeys.add(hitChunkKey);
                }
                PageRange pageRange = mergePageRange(parentPageRanges.get(hit.getParentChunkId()), hit.getPageNumber());
                if (pageRange != null) {
                    pageStart = pageRange.start();
                    pageEnd = pageRange.end();
                }
            } else if (!mergedWindowChunks.isEmpty() && hit.getFileMd5() != null) {
                String ownerKey = normalizeOwnerKey(hit.getUserId());
                Integer minPage = hit.getPageNumber();
                Integer maxPage = hit.getPageNumber();
                for (Map.Entry<Integer, NeighborChunk> entry : mergedWindowChunks.entrySet()) {
                    NeighborChunk chunk = entry.getValue();
                    if (entry.getKey() != null && chunk != null && isTextCovered(finalText, chunk.text())) {
                        coveredChunkKeys.add(new ChunkKey(hit.getFileMd5(), ownerKey, entry.getKey()));
                        if (chunk.pageNumber() != null) {
                            minPage = (minPage == null) ? chunk.pageNumber() : Math.min(minPage, chunk.pageNumber());
                            maxPage = (maxPage == null) ? chunk.pageNumber() : Math.max(maxPage, chunk.pageNumber());
                        }
                    }
                }
                pageStart = minPage;
                pageEnd = maxPage;
            } else {
                if (hitChunkKey != null && isTextCovered(finalText, originalChildText)) {
                    coveredChunkKeys.add(hitChunkKey);
                }
                pageStart = hit.getPageNumber();
                pageEnd = hit.getPageNumber();
            }

            usedTotalLength += finalText.length();
            expandedResults.add(copyWithExpandedText(hit, originalChildText, finalText, pageStart, pageEnd));
        }

        return expandedResults;
    }

    private Set<String> normalizeOrgTags(Collection<String> effectiveOrgTags) {
        if (effectiveOrgTags == null || effectiveOrgTags.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> tags = new HashSet<>();
        for (String tag : effectiveOrgTags) {
            if (tag != null && !tag.isBlank()) {
                tags.add(tag);
            }
        }
        return tags;
    }

    private Set<Long> collectParentIds(List<SearchResult> hits) {
        Set<Long> parentIds = new LinkedHashSet<>();
        for (SearchResult hit : hits) {
            if (hit != null && hit.getParentChunkId() != null && hit.getFileMd5() != null) {
                parentIds.add(hit.getParentChunkId());
            }
        }
        return parentIds;
    }

    private Map<Long, DocumentVector> loadParentsSafely(Set<Long> parentIds) {
        if (parentIds.isEmpty() || documentVectorRepository == null) {
            return Collections.emptyMap();
        }
        try {
            List<DocumentVector> parents = documentVectorRepository.findParentsByVectorIdIn(parentIds);
            if (parents == null || parents.isEmpty()) {
                return Collections.emptyMap();
            }
            Map<Long, DocumentVector> map = new HashMap<>(parents.size());
            for (DocumentVector parent : parents) {
                if (parent != null && parent.getVectorId() != null) {
                    map.putIfAbsent(parent.getVectorId(), parent);
                }
            }
            return map;
        } catch (RuntimeException e) {
            logger.warn("批量查询父块失败，已降级为邻近窗口或原始子块上下文，parentCount={}", parentIds.size(), e);
            return Collections.emptyMap();
        }
    }

    private Map<Long, PageRange> loadParentPageRangesSafely(Set<Long> parentIds) {
        if (parentIds == null || parentIds.isEmpty() || documentVectorRepository == null) {
            return Collections.emptyMap();
        }
        try {
            List<Object[]> rows = documentVectorRepository.findPageRangesByParentChunkIdIn(parentIds);
            if (rows == null || rows.isEmpty()) {
                return Collections.emptyMap();
            }
            Map<Long, PageRange> ranges = new HashMap<>(rows.size());
            for (Object[] row : rows) {
                if (row == null || row.length < 3 || row[0] == null || row[1] == null || row[2] == null) {
                    continue;
                }
                Long parentId = toLong(row[0]);
                Integer minPage = toInteger(row[1]);
                Integer maxPage = toInteger(row[2]);
                if (parentId != null && minPage != null && maxPage != null) {
                    ranges.put(parentId, new PageRange(Math.min(minPage, maxPage), Math.max(minPage, maxPage)));
                }
            }
            return ranges;
        } catch (RuntimeException e) {
            logger.warn("批量查询父块页码区间失败，已降级为命中子块单页码，parentCount={}", parentIds.size(), e);
            return Collections.emptyMap();
        }
    }

    private PageRange mergePageRange(PageRange parentRange, Integer hitPageNumber) {
        if (parentRange == null) {
            return hitPageNumber != null ? new PageRange(hitPageNumber, hitPageNumber) : null;
        }
        if (hitPageNumber == null) {
            return parentRange;
        }
        return new PageRange(
                Math.min(parentRange.start(), hitPageNumber),
                Math.max(parentRange.end(), hitPageNumber)
        );
    }

    private Long toLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return null;
    }

    private Integer toInteger(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        return null;
    }

    private boolean isEligibleParent(DocumentVector parent,
                                     SearchResult hit,
                                     String userDbId,
                                     Set<String> orgTagSet,
                                     int maxParentLength) {
        if (parent == null || maxParentLength <= 0) {
            return false;
        }
        if (!DocumentVector.PARENT.equals(parent.getChunkType())) {
            return false;
        }
        if (!isAuthorizedForHit(parent, hit, userDbId, orgTagSet)) {
            return false;
        }
        String parentText = trimToNull(parent.getTextContent());
        return parentText != null && parentText.length() <= maxParentLength;
    }

    private NeighborExpansion expandWithNeighbors(SearchResult hit,
                                                  String originalChildText,
                                                  String userDbId,
                                                  Set<String> orgTagSet) {
        int window = Math.max(0, chunkingProperties.getRetrievalNeighborWindow());
        if (window == 0 || documentVectorRepository == null
                || hit.getFileMd5() == null || hit.getChunkId() == null) {
            return fallbackSingleChunk(hit.getChunkId(), originalChildText, hit.getPageNumber());
        }

        int startChunkId = hit.getChunkId() - window;
        int endChunkId = hit.getChunkId() + window;

        List<DocumentVector> rawNeighbors;
        try {
            rawNeighbors = documentVectorRepository.findSearchableChunksByFileMd5AndChunkIdBetweenOrderByChunkIdAsc(
                    hit.getFileMd5(), startChunkId, endChunkId);
        } catch (RuntimeException e) {
            logger.warn("查询邻近子块失败，已降级为原始子块上下文，fileMd5={}, chunkId={}",
                    hit.getFileMd5(), hit.getChunkId(), e);
            return fallbackSingleChunk(hit.getChunkId(), originalChildText, hit.getPageNumber());
        }

        if (rawNeighbors == null || rawNeighbors.isEmpty()) {
            return fallbackSingleChunk(hit.getChunkId(), originalChildText, hit.getPageNumber());
        }

        TreeMap<Integer, NeighborChunk> orderedAuthorizedChunks = new TreeMap<>();
        for (DocumentVector candidate : rawNeighbors) {
            if (!isAuthorizedForHit(candidate, hit, userDbId, orgTagSet)) {
                continue;
            }
            if (candidate.getChunkId() == null) {
                continue;
            }
            String text = trimToNull(candidate.getTextContent());
            if (text != null) {
                orderedAuthorizedChunks.putIfAbsent(
                        candidate.getChunkId(),
                        new NeighborChunk(text, candidate.getPageNumber())
                );
            }
        }

        if (orderedAuthorizedChunks.isEmpty()) {
            return fallbackSingleChunk(hit.getChunkId(), originalChildText, hit.getPageNumber());
        }

        String trimmedOriginal = trimToNull(originalChildText);
        if (trimmedOriginal != null) {
            orderedAuthorizedChunks.putIfAbsent(
                    hit.getChunkId(),
                    new NeighborChunk(trimmedOriginal, hit.getPageNumber())
            );
        }

        if (orderedAuthorizedChunks.size() == 1 && orderedAuthorizedChunks.containsKey(hit.getChunkId())) {
            return fallbackSingleChunk(hit.getChunkId(), originalChildText, hit.getPageNumber());
        }

        List<String> orderedTexts = new ArrayList<>(orderedAuthorizedChunks.size());
        for (NeighborChunk chunk : orderedAuthorizedChunks.values()) {
            orderedTexts.add(chunk.text());
        }
        String merged = mergeOrderedChunks(orderedTexts);
        return new NeighborExpansion(merged, new LinkedHashMap<>(orderedAuthorizedChunks));
    }

    private NeighborExpansion fallbackSingleChunk(Integer chunkId, String originalChildText, Integer pageNumber) {
        String text = originalChildText != null ? originalChildText : "";
        if (chunkId == null) {
            return new NeighborExpansion(text, Collections.emptyMap());
        }
        Map<Integer, NeighborChunk> single = new LinkedHashMap<>(1);
        single.put(chunkId, new NeighborChunk(text, pageNumber));
        return new NeighborExpansion(text, single);
    }

    private boolean isAuthorizedForHit(DocumentVector doc,
                                       SearchResult hit,
                                       String userDbId,
                                       Set<String> orgTagSet) {
        if (doc == null || hit == null || hit.getFileMd5() == null) {
            return false;
        }
        if (!hit.getFileMd5().equals(doc.getFileMd5())) {
            return false;
        }
        if (hit.getUserId() != null && !hit.getUserId().isBlank()
                && !hit.getUserId().equals(doc.getUserId())) {
            return false;
        }
        boolean isPublic = Boolean.TRUE.equals(doc.isPublic());
        boolean isOwner = userDbId != null && userDbId.equals(doc.getUserId());
        boolean isOrgAllowed = doc.getOrgTag() != null && !doc.getOrgTag().isBlank()
                && orgTagSet.contains(doc.getOrgTag());
        return isPublic || isOwner || isOrgAllowed;
    }

    private String mergeOrderedChunks(Collection<String> chunks) {
        StringBuilder merged = new StringBuilder();
        for (String chunk : chunks) {
            if (chunk == null || chunk.isBlank()) {
                continue;
            }
            String normalized = chunk.trim();
            if (merged.isEmpty()) {
                merged.append(normalized);
                continue;
            }
            String current = merged.toString();
            if (current.endsWith(normalized)) {
                continue;
            }
            int overlap = findSuffixPrefixOverlap(current, normalized);
            if (overlap >= MIN_OVERLAP_LENGTH) {
                merged.append(normalized.substring(overlap));
            } else {
                merged.append('\n').append(normalized);
            }
        }
        return merged.toString();
    }

    private int findSuffixPrefixOverlap(String left, String right) {
        int maxOverlap = Math.min(left.length(), right.length());
        for (int len = maxOverlap; len >= MIN_OVERLAP_LENGTH; len--) {
            if (left.regionMatches(left.length() - len, right, 0, len)) {
                return len;
            }
        }
        return 0;
    }

    private String cropAroundMatchedText(String context, String matchedText, int maxLength) {
        if (context == null) {
            return "";
        }
        if (maxLength <= 0 || context.length() <= maxLength) {
            return context;
        }

        MatchSpan span = locateMatchedSpan(context, matchedText);
        int start;
        int end;
        if (span != null) {
            if (span.length >= maxLength) {
                start = span.start;
                end = Math.min(context.length(), start + maxLength);
            } else {
                int remaining = maxLength - span.length;
                int before = remaining / 2;
                int after = remaining - before;
                start = span.start - before;
                end = span.start + span.length + after;
                if (start < 0) {
                    end = Math.min(context.length(), end - start);
                    start = 0;
                }
                if (end > context.length()) {
                    start = Math.max(0, start - (end - context.length()));
                    end = context.length();
                }
            }
            if (start > 0 && start < span.start && Character.isLowSurrogate(context.charAt(start))) {
                start++;
            }
            if (end < context.length() && end > span.start + span.length
                    && Character.isHighSurrogate(context.charAt(end - 1))) {
                end--;
            }
        } else {
            start = 0;
            end = Math.min(context.length(), maxLength);
            if (end > 1 && end < context.length() && Character.isHighSurrogate(context.charAt(end - 1))) {
                end--;
            }
        }

        String rawSlice = context.substring(start, end);
        String trimmedSlice = rawSlice.trim();
        return trimmedSlice.isEmpty() ? rawSlice : trimmedSlice;
    }

    private MatchSpan locateMatchedSpan(String context, String matchedText) {
        if (matchedText == null || matchedText.isBlank()) {
            return null;
        }
        int idx = context.indexOf(matchedText);
        if (idx >= 0) {
            return new MatchSpan(idx, matchedText.length());
        }
        String trimmed = matchedText.trim();
        idx = context.indexOf(trimmed);
        if (idx >= 0) {
            return new MatchSpan(idx, trimmed.length());
        }
        if (trimmed.length() > CORE_PROBE_LENGTH) {
            int midStart = (trimmed.length() - CORE_PROBE_LENGTH) / 2;
            String probe = trimmed.substring(midStart, midStart + CORE_PROBE_LENGTH);
            idx = context.indexOf(probe);
            if (idx >= 0) {
                return new MatchSpan(idx, probe.length());
            }
        }
        return null;
    }

    private boolean isTextCovered(String containerText, String chunkText) {
        if (chunkText == null || chunkText.isBlank()) {
            return true;
        }
        if (containerText == null || containerText.isEmpty()) {
            return false;
        }
        return containerText.contains(chunkText.trim());
    }

    private String resolveOriginalChildText(SearchResult hit) {
        String raw = hit.getMatchedChunkText() != null
                ? hit.getMatchedChunkText()
                : (hit.getTextContent() != null ? hit.getTextContent() : "");
        return ContextualPrefixBuilder.stripPrefix(raw);
    }

    private String trimToNull(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private ChunkKey buildChunkKey(SearchResult hit) {
        if (hit.getFileMd5() == null || hit.getChunkId() == null) {
            return null;
        }
        return new ChunkKey(hit.getFileMd5(), normalizeOwnerKey(hit.getUserId()), hit.getChunkId());
    }

    private String normalizeOwnerKey(String userId) {
        return (userId == null || userId.isBlank()) ? "" : userId;
    }

    private SearchResult copyWithExpandedText(SearchResult hit,
                                              String originalChildText,
                                              String expandedText,
                                              Integer pageStart,
                                              Integer pageEnd) {
        SearchResult copy = new SearchResult(
                hit.getFileMd5(),
                hit.getChunkId(),
                expandedText,
                hit.getScore(),
                hit.getUserId(),
                hit.getOrgTag(),
                Boolean.TRUE.equals(hit.getIsPublic()),
                hit.getFileName(),
                hit.getPageNumber(),
                hit.getAnchorText(),
                hit.getRetrievalMode(),
                originalChildText,
                hit.getParentChunkId(),
                pageStart,
                pageEnd
        );
        copy.setIsPublic(hit.getIsPublic());
        return copy;
    }

    private record ParentKey(String fileMd5, Long parentChunkId) {
    }

    private record ChunkKey(String fileMd5, String ownerKey, Integer chunkId) {
    }

    private record MatchSpan(int start, int length) {
    }

    private record PageRange(int start, int end) {
    }

    private record NeighborChunk(String text, Integer pageNumber) {
    }

    private record NeighborExpansion(String mergedText, Map<Integer, NeighborChunk> includedChunks) {
        NeighborExpansion {
            mergedText = Objects.requireNonNullElse(mergedText, "");
            includedChunks = includedChunks != null ? includedChunks : Collections.emptyMap();
        }
    }
}
