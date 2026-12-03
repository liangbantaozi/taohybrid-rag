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
        assertEquals(120, defaults.getRetrievalContextMinRetainLength());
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
        chunkingProperties.setRetrievalContextMinRetainLength(20);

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

    @Test
    void dropsTailTruncatedSnippetWhenRemainingBudgetBelowMinRetainLength() {
        // 复现 H21：总预算 6000，前 4 条累计 5999 字符，剩余 1 字符 (< 120) 时丢弃第 5 条超预算条目
        chunkingProperties.setRetrievalContextMaxParentLength(2400);
        chunkingProperties.setRetrievalContextMaxSnippetLength(1800);
        chunkingProperties.setRetrievalContextMaxTotalLength(6000);
        chunkingProperties.setRetrievalContextMinRetainLength(120);

        String p1 = "甲".repeat(1500);
        String p2 = "乙".repeat(1500);
        String p3 = "丙".repeat(1500);
        String p4 = "丁".repeat(1499);
        String p5 = "戊".repeat(400);

        SearchResult hit1 = new SearchResult("md5-h1", 1, "甲".repeat(20), 0.99, "user-1", "org-a", false, "h.pdf", 1, "甲", "HYBRID", "甲".repeat(20), 901L);
        SearchResult hit2 = new SearchResult("md5-h2", 1, "乙".repeat(20), 0.95, "user-1", "org-a", false, "h.pdf", 2, "乙", "HYBRID", "乙".repeat(20), 902L);
        SearchResult hit3 = new SearchResult("md5-h3", 1, "丙".repeat(20), 0.91, "user-1", "org-a", false, "h.pdf", 3, "丙", "HYBRID", "丙".repeat(20), 903L);
        SearchResult hit4 = new SearchResult("md5-h4", 1, "丁".repeat(20), 0.87, "user-1", "org-a", false, "h.pdf", 4, "丁", "HYBRID", "丁".repeat(20), 904L);
        SearchResult hit5 = new SearchResult("md5-h5", 1, "戊".repeat(20), 0.83, "user-1", "org-a", false, "h.pdf", 5, "戊", "HYBRID", "戊".repeat(20), 905L);

        when(documentVectorRepository.findParentsByVectorIdIn(Set.of(901L, 902L, 903L, 904L, 905L)))
                .thenReturn(List.of(
                        parentDoc(901L, "md5-h1", p1, "user-1", "org-a", false),
                        parentDoc(902L, "md5-h2", p2, "user-1", "org-a", false),
                        parentDoc(903L, "md5-h3", p3, "user-1", "org-a", false),
                        parentDoc(904L, "md5-h4", p4, "user-1", "org-a", false),
                        parentDoc(905L, "md5-h5", p5, "user-1", "org-a", false)
                ));

        List<SearchResult> results = expander.expand(List.of(hit1, hit2, hit3, hit4, hit5), "user-1", List.of("org-a"));

        assertEquals(4, results.size(), "剩余预算 1 字符 (< 120) 时应丢弃第 5 条，避免产生 1 字符尾部碎片");
        int totalChars = results.stream().mapToInt(r -> r.getTextContent().length()).sum();
        assertEquals(5999, totalChars);
        assertTrue(results.stream().noneMatch(r -> "md5-h5".equals(r.getFileMd5())));
    }

    @Test
    void retainsTailSnippetWhenRemainingBudgetMeetsThresholdOrNaturalShortChunkOrFirstHit() {
        // 场景1：剩余预算 == 120 (>= 120) 时尾部条目正常裁剪保留，且保留命中子块
        chunkingProperties.setRetrievalContextMaxParentLength(2400);
        chunkingProperties.setRetrievalContextMaxSnippetLength(1800);
        chunkingProperties.setRetrievalContextMaxTotalLength(320);
        chunkingProperties.setRetrievalContextMinRetainLength(120);

        String p1 = "一".repeat(200);
        String matched2 = "【第二条关键命中句】";
        String p2 = "前文".repeat(60) + matched2 + "后文".repeat(60);

        SearchResult hit1 = new SearchResult("md5-t1", 1, "一".repeat(10), 0.95, "user-1", "org-a", false, "t1.pdf", 1, "一", "HYBRID", "一".repeat(10), 911L);
        SearchResult hit2 = new SearchResult("md5-t2", 1, matched2, 0.90, "user-1", "org-a", false, "t2.pdf", 2, matched2, "HYBRID", matched2, 912L);

        when(documentVectorRepository.findParentsByVectorIdIn(Set.of(911L, 912L)))
                .thenReturn(List.of(
                        parentDoc(911L, "md5-t1", p1, "user-1", "org-a", false),
                        parentDoc(912L, "md5-t2", p2, "user-1", "org-a", false)
                ));

        List<SearchResult> thresholdResults = expander.expand(List.of(hit1, hit2), "user-1", List.of("org-a"));
        assertEquals(2, thresholdResults.size());
        assertEquals(200, thresholdResults.get(0).getTextContent().length());
        assertTrue(thresholdResults.get(1).getTextContent().length() <= 120);
        assertTrue(thresholdResults.get(1).getTextContent().contains(matched2));

        // 场景2：剩余预算 50 (< 120)，但尾部条目为无需截断的天然短块（30 字符），应照常保留
        chunkingProperties.setRetrievalContextMaxTotalLength(250);
        String naturalShortParent = "天然短块内容无需截断。".repeat(3); // 33 chars <= 50
        SearchResult shortHit = new SearchResult("md5-t3", 1, naturalShortParent, 0.85, "user-1", "org-a", false, "t3.pdf", 3, "天然短块", "HYBRID", naturalShortParent, 913L);
        when(documentVectorRepository.findParentsByVectorIdIn(Set.of(911L, 913L)))
                .thenReturn(List.of(
                        parentDoc(911L, "md5-t1", p1, "user-1", "org-a", false),
                        parentDoc(913L, "md5-t3", naturalShortParent, "user-1", "org-a", false)
                ));

        List<SearchResult> shortChunkResults = expander.expand(List.of(hit1, shortHit), "user-1", List.of("org-a"));
        assertEquals(2, shortChunkResults.size());
        assertEquals(naturalShortParent, shortChunkResults.get(1).getTextContent());

        // 场景3：总预算 60 (< 120) 时，首条结果仍保留，不返回空列表
        chunkingProperties.setRetrievalContextMaxTotalLength(60);
        when(documentVectorRepository.findParentsByVectorIdIn(Set.of(912L)))
                .thenReturn(List.of(parentDoc(912L, "md5-t2", p2, "user-1", "org-a", false)));

        List<SearchResult> firstHitResults = expander.expand(List.of(hit2), "user-1", List.of("org-a"));
        assertEquals(1, firstHitResults.size());
        assertTrue(firstHitResults.get(0).getTextContent().length() <= 60);
        assertTrue(firstHitResults.get(0).getTextContent().contains(matched2));
    }

    @Test
    void aggregatesCrossPageParentPageRangeWhileAnchoringChildPageNumber() {
        String fileMd5 = "md5-cross-page-parent";
        String childText = "第3页命中子块：跨页父块聚合验证。";
        String parentText = "第1页前文。\n第2页衔接。\n" + childText + "\n第4页结尾总结。";

        SearchResult pdfHit = new SearchResult(
                fileMd5, 5, childText, 0.96,
                "user-1", "org-a", false,
                "report.pdf", 3, "第3页命中子块",
                "HYBRID", childText, 920L
        );
        SearchResult nonPdfHit = new SearchResult(
                "md5-non-pdf", 2, "普通Markdown文本块", 0.80,
                "user-1", "org-a", false,
                "readme.md", null, "普通Markdown",
                "BM25", "普通Markdown文本块", null
        );

        when(documentVectorRepository.findParentsByVectorIdIn(Set.of(920L)))
                .thenReturn(List.of(parentDoc(920L, fileMd5, parentText, "user-1", "org-a", false)));
        when(documentVectorRepository.findPageRangesByParentChunkIdIn(Set.of(920L)))
                .thenReturn(Collections.singletonList(new Object[]{920L, 1, 4}));
        when(documentVectorRepository.findSearchableChunksByFileMd5AndChunkIdBetweenOrderByChunkIdAsc("md5-non-pdf", 1, 3))
                .thenReturn(Collections.emptyList());

        List<SearchResult> results = expander.expand(List.of(pdfHit, nonPdfHit), "user-1", List.of("org-a"));

        assertEquals(2, results.size());
        SearchResult pdfExpanded = results.get(0);
        assertEquals(parentText, pdfExpanded.getTextContent());
        assertEquals(1, pdfExpanded.getPageStart());
        assertEquals(4, pdfExpanded.getPageEnd());
        assertEquals(3, pdfExpanded.getPageNumber(), "pageNumber 必须保持锚定命中子块页");
        assertEquals(5, pdfExpanded.getChunkId());
        assertEquals("第3页命中子块", pdfExpanded.getAnchorText());
        assertEquals(childText, pdfExpanded.getMatchedChunkText());

        SearchResult nonPdfExpanded = results.get(1);
        assertNull(nonPdfExpanded.getPageNumber());
        assertNull(nonPdfExpanded.getPageStart());
        assertNull(nonPdfExpanded.getPageEnd());
    }

    @Test
    void aggregatesCrossPageNeighborWindowPageRangeOnlyForCoveredChunks() {
        chunkingProperties.setRetrievalContextMaxParentLength(40);
        chunkingProperties.setRetrievalNeighborWindow(1);

        String fileMd5 = "md5-cross-page-neighbor";
        String chunk1Text = "第2页前邻近块内容。";
        String chunk2Text = "第3页命中核心块内容。";
        String chunk3Text = "第4页后邻近块内容。";

        SearchResult hit = new SearchResult(
                fileMd5, 2, chunk2Text, 0.91,
                "user-1", "org-a", false,
                "manual.pdf", 3, "第3页命中核心块",
                "HYBRID", chunk2Text, 930L
        );

        DocumentVector oversizedParent = parentDoc(930L, fileMd5, "超长父块触发邻近窗口回退。".repeat(10), "user-1", "org-a", false);
        DocumentVector c1 = childDoc(931L, fileMd5, 1, chunk1Text, 930L, "user-1", "org-a", false);
        c1.setPageNumber(2);
        DocumentVector c2 = childDoc(932L, fileMd5, 2, chunk2Text, 930L, "user-1", "org-a", false);
        c2.setPageNumber(3);
        DocumentVector c3 = childDoc(933L, fileMd5, 3, chunk3Text, 930L, "user-1", "org-a", false);
        c3.setPageNumber(4);

        when(documentVectorRepository.findParentsByVectorIdIn(Set.of(930L)))
                .thenReturn(List.of(oversizedParent));
        when(documentVectorRepository.findSearchableChunksByFileMd5AndChunkIdBetweenOrderByChunkIdAsc(fileMd5, 1, 3))
                .thenReturn(List.of(c1, c2, c3));

        List<SearchResult> results = expander.expand(List.of(hit), "user-1", List.of("org-a"));

        assertEquals(1, results.size());
        SearchResult expanded = results.get(0);
        assertEquals(chunk1Text + "\n" + chunk2Text + "\n" + chunk3Text, expanded.getTextContent());
        assertEquals(2, expanded.getPageStart());
        assertEquals(4, expanded.getPageEnd());
        assertEquals(3, expanded.getPageNumber());

        // 若因单条控长导致第4页后邻近块未被最终文本覆盖，则 pageEnd 不应包含未覆盖页
        DocumentVector longC3 = childDoc(934L, fileMd5, 3, "第4页超长后邻近块".repeat(20), 930L, "user-1", "org-a", false);
        longC3.setPageNumber(4);
        chunkingProperties.setRetrievalContextMaxSnippetLength(35);
        when(documentVectorRepository.findSearchableChunksByFileMd5AndChunkIdBetweenOrderByChunkIdAsc(fileMd5, 1, 3))
                .thenReturn(List.of(c1, c2, longC3));

        List<SearchResult> croppedResults = expander.expand(List.of(hit), "user-1", List.of("org-a"));
        assertEquals(1, croppedResults.size());
        SearchResult cropped = croppedResults.get(0);
        assertEquals(3, cropped.getPageNumber());
        assertEquals(3, cropped.getPageEnd(), "未被最终文本完整覆盖的第4页邻近块不应计入 pageEnd");
        assertTrue(cropped.getPageStart() <= 3 && cropped.getPageStart() >= 2);
    }

    @Test
    void degradesPageRangeToSingleHitPageWhenPageRangeQueryThrows() {
        String fileMd5 = "md5-page-range-error";
        String childText = "第6页命中子块：聚合异常时降级。";
        String parentText = "父块前文。\n" + childText + "\n父块后文。";

        SearchResult hit = new SearchResult(
                fileMd5, 8, childText, 0.94,
                "user-1", "org-a", false,
                "spec.pdf", 6, "第6页命中子块",
                "HYBRID", childText, 940L
        );

        when(documentVectorRepository.findParentsByVectorIdIn(Set.of(940L)))
                .thenReturn(List.of(parentDoc(940L, fileMd5, parentText, "user-1", "org-a", false)));
        when(documentVectorRepository.findPageRangesByParentChunkIdIn(Set.of(940L)))
                .thenThrow(new RuntimeException("Simulated page range query failure"));

        List<SearchResult> results = assertDoesNotThrow(() -> expander.expand(List.of(hit), "user-1", List.of("org-a")));

        assertEquals(1, results.size());
        SearchResult expanded = results.get(0);
        assertEquals(parentText, expanded.getTextContent(), "页码聚合异常不应阻断父块扩展主链路");
        assertEquals(6, expanded.getPageNumber());
        assertEquals(6, expanded.getPageStart());
        assertEquals(6, expanded.getPageEnd());
        assertEquals(childText, expanded.getMatchedChunkText());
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
