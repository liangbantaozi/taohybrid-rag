package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.entity.SearchResult;
import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.service.chunk.ChunkingProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RetrievalContextExpanderTest {

    private DocumentVectorRepository documentVectorRepository;
    private ChunkingProperties chunkingProperties;
    private RetrievalContextExpander expander;

    @BeforeEach
    void setUp() {
        documentVectorRepository = mock(DocumentVectorRepository.class);
        chunkingProperties = new ChunkingProperties();
        expander = new RetrievalContextExpander(documentVectorRepository, chunkingProperties);
    }

    @Test
    void defaultChunkingPropertiesProvideSafePhase4Defaults() {
        ChunkingProperties defaults = new ChunkingProperties();
        assertEquals(2400, defaults.getRetrievalContextMaxParentLength());
        assertEquals(1800, defaults.getRetrievalContextMaxSnippetLength());
        assertEquals(6000, defaults.getRetrievalContextMaxTotalLength());
        assertEquals(1, defaults.getRetrievalNeighborWindow());
    }

    @Test
    void expandsChildToParentWhilePreservingAllCitationFields() {
        String fileMd5 = "md5-doc-1";
        String childText = "核心结论：混合检索先召回子块，再扩展父块上下文。";
        String parentText = "背景介绍：企业知识库文档较长。\n" + childText + "\n补充说明：引用定位依然指向原始子块与页码。";

        SearchResult hit = new SearchResult(
                fileMd5, 3, childText, 0.95,
                "user-1", "org-a", false,
                "architecture.pdf", 7, "核心结论：混合检索",
                "HYBRID", childText, 100L
        );
        DocumentVector parent = parentDoc(100L, fileMd5, parentText, "user-1", "org-a", false);

        when(documentVectorRepository.findParentsByVectorIdIn(Set.of(100L))).thenReturn(List.of(parent));

        List<SearchResult> results = expander.expand(List.of(hit), "user-1", List.of("org-a"));

        assertEquals(1, results.size());
        SearchResult expanded = results.get(0);
        assertEquals(parentText, expanded.getTextContent());
        assertEquals(childText, expanded.getMatchedChunkText());
        assertEquals(fileMd5, expanded.getFileMd5());
        assertEquals(3, expanded.getChunkId());
        assertEquals(7, expanded.getPageNumber());
        assertEquals("核心结论：混合检索", expanded.getAnchorText());
        assertEquals(0.95, expanded.getScore());
        assertEquals("user-1", expanded.getUserId());
        assertEquals("org-a", expanded.getOrgTag());
        assertEquals(Boolean.FALSE, expanded.getIsPublic());
        assertEquals("architecture.pdf", expanded.getFileName());
        assertEquals("HYBRID", expanded.getRetrievalMode());
        assertEquals(100L, expanded.getParentChunkId());
        verify(documentVectorRepository, never())
                .findSearchableChunksByFileMd5AndChunkIdBetweenOrderByChunkIdAsc(anyString(), anyInt(), anyInt());
    }

    @Test
    void fallsBackToNeighborWindowWhenParentExceedsMaxParentLengthAndDedupsCoveredHit() {
        chunkingProperties.setRetrievalContextMaxParentLength(50);
        chunkingProperties.setRetrievalNeighborWindow(1);

        String fileMd5 = "md5-oversized-parent";
        String oversizedParentText = "超长父块内容".repeat(20); // 120 chars > 50
        String chunk1Text = "第一段介绍系统架构。共享重叠句子。";
        String chunk2Text = "共享重叠句子。第二段说明命中核心逻辑。";
        String chunk3Text = "第三段给出验证结果与结论。";

        SearchResult hit1 = new SearchResult(
                fileMd5, 2, chunk2Text, 0.92,
                "user-1", "org-a", false,
                "guide.md", 2, "第二段说明",
                "HYBRID", chunk2Text, 200L
        );
        // 后续更低分命中 chunkId=3，已被 hit1 的 [1, 2, 3] 窗口完整覆盖，应跳过去重
        SearchResult hit2 = new SearchResult(
                fileMd5, 3, chunk3Text, 0.80,
                "user-1", "org-a", false,
                "guide.md", 2, "第三段给出",
                "HYBRID", chunk3Text, 200L
        );

        DocumentVector parent = parentDoc(200L, fileMd5, oversizedParentText, "user-1", "org-a", false);
        when(documentVectorRepository.findParentsByVectorIdIn(Set.of(200L))).thenReturn(List.of(parent));
        when(documentVectorRepository.findSearchableChunksByFileMd5AndChunkIdBetweenOrderByChunkIdAsc(fileMd5, 1, 3))
                .thenReturn(List.of(
                        childDoc(201L, fileMd5, 1, chunk1Text, 200L, "user-1", "org-a", false),
                        childDoc(202L, fileMd5, 2, chunk2Text, 200L, "user-1", "org-a", false),
                        childDoc(203L, fileMd5, 3, chunk3Text, 200L, "user-1", "org-a", false)
                ));

        List<SearchResult> results = expander.expand(List.of(hit1, hit2), "user-1", List.of("org-a"));

        assertEquals(1, results.size());
        SearchResult expanded = results.get(0);
        assertEquals("第一段介绍系统架构。共享重叠句子。第二段说明命中核心逻辑。\n第三段给出验证结果与结论。", expanded.getTextContent());
        assertEquals(chunk2Text, expanded.getMatchedChunkText());
        assertEquals(2, expanded.getChunkId());
        assertEquals(200L, expanded.getParentChunkId());
    }

    @Test
    void legacyHitWithoutParentChunkIdUsesNeighborWindowOrRetainsOriginalText() {
        String fileMd5WithNeighbors = "md5-legacy-neighbors";
        String fileMd5NoNeighbors = "md5-legacy-solo";

        SearchResult legacyWithNeighbors = new SearchResult(
                fileMd5WithNeighbors, 2, "历史子块2", 0.90,
                "user-1", "org-a", false,
                "legacy1.txt", 1, "历史子块2",
                "BM25", "历史子块2", null
        );
        SearchResult legacySolo = new SearchResult(
                fileMd5NoNeighbors, 5, "孤立历史子块", 0.70,
                "user-1", "org-a", false,
                "legacy2.txt", 3, "孤立历史子块",
                "BM25", "孤立历史子块", null
        );

        when(documentVectorRepository.findSearchableChunksByFileMd5AndChunkIdBetweenOrderByChunkIdAsc(
                fileMd5WithNeighbors, 1, 3))
                .thenReturn(List.of(
                        legacyDoc(301L, fileMd5WithNeighbors, 1, "历史子块1", "user-1", "org-a", false),
                        legacyDoc(302L, fileMd5WithNeighbors, 2, "历史子块2", "user-1", "org-a", false),
                        legacyDoc(303L, fileMd5WithNeighbors, 3, "历史子块3", "user-1", "org-a", false)
                ));
        when(documentVectorRepository.findSearchableChunksByFileMd5AndChunkIdBetweenOrderByChunkIdAsc(
                fileMd5NoNeighbors, 4, 6))
                .thenReturn(Collections.emptyList());

        List<SearchResult> results = expander.expand(
                List.of(legacyWithNeighbors, legacySolo), "user-1", List.of("org-a"));

        assertEquals(2, results.size());
        assertEquals("历史子块1\n历史子块2\n历史子块3", results.get(0).getTextContent());
        assertEquals("历史子块2", results.get(0).getMatchedChunkText());
        assertNull(results.get(0).getParentChunkId());

        assertEquals("孤立历史子块", results.get(1).getTextContent());
        assertEquals("孤立历史子块", results.get(1).getMatchedChunkText());
        verify(documentVectorRepository, never()).findParentsByVectorIdIn(anyCollection());
    }

    @Test
    void deduplicatesMultipleChildrenUnderSameParentKeepingHighestScoredHit() {
        String fileMd5 = "md5-same-parent";
        String parent1Text = "父块一完整上下文，包含子块A和子块B。";
        String parent2Text = "父块二独立上下文，应保留。";

        SearchResult topHit = new SearchResult(
                fileMd5, 2, "子块A", 0.96,
                "user-1", "org-a", false,
                "manual.pdf", 4, "子块A",
                "HYBRID", "子块A", 400L
        );
        SearchResult duplicateParentHit = new SearchResult(
                fileMd5, 3, "子块B", 0.88,
                "user-1", "org-a", false,
                "manual.pdf", 4, "子块B",
                "HYBRID", "子块B", 400L
        );
        SearchResult anotherParentHit = new SearchResult(
                fileMd5, 7, "子块C", 0.82,
                "user-1", "org-a", false,
                "manual.pdf", 9, "子块C",
                "HYBRID", "子块C", 401L
        );

        when(documentVectorRepository.findParentsByVectorIdIn(Set.of(400L, 401L))).thenReturn(List.of(
                parentDoc(400L, fileMd5, parent1Text, "user-1", "org-a", false),
                parentDoc(401L, fileMd5, parent2Text, "user-1", "org-a", false)
        ));

        List<SearchResult> results = expander.expand(
                List.of(topHit, duplicateParentHit, anotherParentHit), "user-1", List.of("org-a"));

        assertEquals(2, results.size());
        assertEquals(2, results.get(0).getChunkId());
        assertEquals(0.96, results.get(0).getScore());
        assertEquals(parent1Text, results.get(0).getTextContent());
        assertEquals("子块A", results.get(0).getMatchedChunkText());

        assertEquals(7, results.get(1).getChunkId());
        assertEquals(0.82, results.get(1).getScore());
        assertEquals(parent2Text, results.get(1).getTextContent());
    }

    @Test
    void enforcesPerSnippetCropAroundMatchedTextAndTotalContextBudget() {
        chunkingProperties.setRetrievalContextMaxParentLength(500);
        chunkingProperties.setRetrievalContextMaxSnippetLength(80);
        chunkingProperties.setRetrievalContextMaxTotalLength(110);

        String matchedCore = "【核心命中句：必须保留在裁剪窗口中央】";
        String longParent1 = "前文铺垫信息。".repeat(15) + matchedCore + "后文补充细节。".repeat(15);
        String parent2 = "第二条命中的父块前文。第二条核心结论。第二条命中的父块后文内容非常长用于触发剩余预算截断。";
        String parent3 = "第三条低分命中在预算耗尽后不应被追加。";

        SearchResult hit1 = new SearchResult(
                "md5-b1", 1, matchedCore, 0.99,
                "user-1", "org-a", false, "b1.pdf", 1, "核心命中句", "HYBRID", matchedCore, 501L);
        SearchResult hit2 = new SearchResult(
                "md5-b2", 1, "第二条核心结论。", 0.85,
                "user-1", "org-a", false, "b2.pdf", 2, "第二条核心结论", "HYBRID", "第二条核心结论。", 502L);
        SearchResult hit3 = new SearchResult(
                "md5-b3", 1, "第三条低分命中", 0.50,
                "user-1", "org-a", false, "b3.pdf", 3, "第三条低分命中", "HYBRID", "第三条低分命中", 503L);

        when(documentVectorRepository.findParentsByVectorIdIn(Set.of(501L, 502L, 503L))).thenReturn(List.of(
                parentDoc(501L, "md5-b1", longParent1, "user-1", "org-a", false),
                parentDoc(502L, "md5-b2", parent2, "user-1", "org-a", false),
                parentDoc(503L, "md5-b3", parent3, "user-1", "org-a", false)
        ));

        List<SearchResult> results = expander.expand(List.of(hit1, hit2, hit3), "user-1", List.of("org-a"));

        assertEquals(2, results.size());

        SearchResult r1 = results.get(0);
        assertTrue(r1.getTextContent().length() <= 80, "单条上下文长度不得超过 maxSnippetLength");
        assertTrue(r1.getTextContent().contains(matchedCore), "裁剪后应保留命中核心片段");
        assertEquals(matchedCore, r1.getMatchedChunkText());

        SearchResult r2 = results.get(1);
        assertFalse(r2.getTextContent().isEmpty(), "预算内截断不应产生空上下文");
        assertTrue(r2.getTextContent().contains("第二条核心结论。"), "剩余预算足够时应优先保留第二条命中句");

        int totalChars = results.stream().mapToInt(r -> r.getTextContent().length()).sum();
        assertTrue(totalChars <= 110, "总上下文字符数不得超过 maxTotalLength，实际=" + totalChars);
    }

    @Test
    void blocksUnauthorizedPrivateAndOrgTagParentsAndNeighbors() {
        String fileMd5 = "md5-shared-content";
        String childText = "当前用户可见的已获权子块文本";

        // 场景1：不同用户的私有父块 + 同 md5 跨 owner 邻近块 + 无权限 orgTag 邻近块
        SearchResult privateHit = new SearchResult(
                fileMd5, 2, childText, 0.93,
                "user-owner", "org-allowed", false,
                "secret.pdf", 1, "已获权子块",
                "HYBRID", childText, 600L
        );

        // 父块属于其他用户私有文档（禁止拼入）
        DocumentVector otherUserPrivateParent = parentDoc(600L, fileMd5, "他人绝密父块内容", "other-user", "org-secret", false);
        // 邻近块包含：他人私有块、同 owner 但无权限 orgTag（且当前查询用户不是 owner 时禁止），以及跨 owner 公开块（hit 有 userId，禁止跨 owner 污染）
        DocumentVector otherUserNeighbor = childDoc(601L, fileMd5, 1, "他人私有邻近块", 600L, "other-user", "org-secret", false);
        DocumentVector otherOwnerPublicNeighbor = childDoc(602L, fileMd5, 3, "跨owner同md5块", 600L, "other-user", "org-public", true);

        when(documentVectorRepository.findParentsByVectorIdIn(Set.of(600L)))
                .thenReturn(List.of(otherUserPrivateParent));
        when(documentVectorRepository.findSearchableChunksByFileMd5AndChunkIdBetweenOrderByChunkIdAsc(fileMd5, 1, 3))
                .thenReturn(List.of(otherUserNeighbor, otherOwnerPublicNeighbor));

        List<SearchResult> ownerResults = expander.expand(List.of(privateHit), "user-owner", List.of("org-allowed"));
        assertEquals(1, ownerResults.size());
        assertEquals(childText, ownerResults.get(0).getTextContent());
        assertFalse(ownerResults.get(0).getTextContent().contains("他人绝密父块内容"));
        assertFalse(ownerResults.get(0).getTextContent().contains("他人私有邻近块"));
        assertFalse(ownerResults.get(0).getTextContent().contains("跨owner同md5块"));

        // 场景2：当前用户既非 owner 也无该 orgTag 权限且非公开，同 owner 的无权限 orgTag 父块/邻近块也不能拼入
        String orgMd5 = "md5-org-only";
        String orgChildText = "组织文档命中子块";
        SearchResult orgHit = new SearchResult(
                orgMd5, 2, orgChildText, 0.91,
                "doc-author", "org-restricted", false,
                "org.pdf", 2, "组织文档",
                "HYBRID", orgChildText, 610L
        );
        DocumentVector restrictedParent = parentDoc(610L, orgMd5, "受限组织父块正文", "doc-author", "org-restricted", false);
        DocumentVector restrictedNeighbor = childDoc(611L, orgMd5, 1, "受限组织邻近块", 610L, "doc-author", "org-restricted", false);

        when(documentVectorRepository.findParentsByVectorIdIn(Set.of(610L)))
                .thenReturn(List.of(restrictedParent));
        when(documentVectorRepository.findSearchableChunksByFileMd5AndChunkIdBetweenOrderByChunkIdAsc(orgMd5, 1, 3))
                .thenReturn(List.of(restrictedNeighbor));

        List<SearchResult> unauthorizedOrgResults = expander.expand(List.of(orgHit), "viewer-user", List.of("org-other"));
        assertEquals(1, unauthorizedOrgResults.size());
        assertEquals(orgChildText, unauthorizedOrgResults.get(0).getTextContent());
        assertFalse(unauthorizedOrgResults.get(0).getTextContent().contains("受限组织父块正文"));
        assertFalse(unauthorizedOrgResults.get(0).getTextContent().contains("受限组织邻近块"));

        // 当 viewer-user 具备 org-restricted 权限时，允许扩展到该父块
        List<SearchResult> authorizedOrgResults = expander.expand(List.of(orgHit), "viewer-user", List.of("org-restricted"));
        assertEquals(1, authorizedOrgResults.size());
        assertEquals("受限组织父块正文", authorizedOrgResults.get(0).getTextContent());
        assertEquals(orgChildText, authorizedOrgResults.get(0).getMatchedChunkText());
    }

    @Test
    void degradesGracefullyWhenRepositoryThrowsExceptions() {
        String fileMd5 = "md5-db-error";
        String childText = "数据库异常时应安全返回原始命中子块。";
        SearchResult hit = new SearchResult(
                fileMd5, 4, childText, 0.89,
                "user-1", "org-a", true,
                "fault.pdf", 5, "数据库异常时",
                "VECTOR", childText, 700L
        );

        when(documentVectorRepository.findParentsByVectorIdIn(anyCollection()))
                .thenThrow(new RuntimeException("Simulated parent query failure"));
        when(documentVectorRepository.findSearchableChunksByFileMd5AndChunkIdBetweenOrderByChunkIdAsc(
                eq(fileMd5), anyInt(), anyInt()))
                .thenThrow(new RuntimeException("Simulated neighbor query failure"));

        List<SearchResult> results = assertDoesNotThrow(() -> expander.expand(List.of(hit), "user-1", null));

        assertEquals(1, results.size());
        SearchResult degraded = results.get(0);
        assertEquals(childText, degraded.getTextContent());
        assertEquals(childText, degraded.getMatchedChunkText());
        assertEquals(fileMd5, degraded.getFileMd5());
        assertEquals(4, degraded.getChunkId());
        assertEquals(5, degraded.getPageNumber());
        assertEquals("数据库异常时", degraded.getAnchorText());
        assertEquals(700L, degraded.getParentChunkId());
    }

    @Test
    void returnsEmptyListForNullOrEmptyHits() {
        assertTrue(expander.expand(null, "user-1", List.of("org-a")).isEmpty());
        assertTrue(expander.expand(Collections.emptyList(), "user-1", null).isEmpty());
    }

    private DocumentVector parentDoc(Long vectorId, String fileMd5, String text,
                                     String userId, String orgTag, boolean isPublic) {
        DocumentVector doc = new DocumentVector();
        doc.setVectorId(vectorId);
        doc.setFileMd5(fileMd5);
        doc.setChunkId(-1);
        doc.setChunkType(DocumentVector.PARENT);
        doc.setTextContent(text);
        doc.setUserId(userId);
        doc.setOrgTag(orgTag);
        doc.setPublic(isPublic);
        return doc;
    }

    private DocumentVector childDoc(Long vectorId, String fileMd5, int chunkId, String text,
                                    Long parentChunkId, String userId, String orgTag, boolean isPublic) {
        DocumentVector doc = new DocumentVector();
        doc.setVectorId(vectorId);
        doc.setFileMd5(fileMd5);
        doc.setChunkId(chunkId);
        doc.setChunkType(DocumentVector.CHILD);
        doc.setParentChunkId(parentChunkId);
        doc.setTextContent(text);
        doc.setUserId(userId);
        doc.setOrgTag(orgTag);
        doc.setPublic(isPublic);
        return doc;
    }

    private DocumentVector legacyDoc(Long vectorId, String fileMd5, int chunkId, String text,
                                     String userId, String orgTag, boolean isPublic) {
        DocumentVector doc = new DocumentVector();
        doc.setVectorId(vectorId);
        doc.setFileMd5(fileMd5);
        doc.setChunkId(chunkId);
        doc.setChunkType(null);
        doc.setParentChunkId(null);
        doc.setTextContent(text);
        doc.setUserId(userId);
        doc.setOrgTag(orgTag);
        doc.setPublic(isPublic);
        return doc;
    }
}
