package com.yizhaoqi.smartpai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.entity.SearchResult;
import com.yizhaoqi.smartpai.service.chunk.ChunkingProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatHandlerReferenceMappingTest {

    @Mock
    private RedisTemplate<String, String> redisTemplate;

    @Mock
    private ChatGenerationStateService chatGenerationStateService;

    private ChatHandler chatHandler;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        chatHandler = new ChatHandler(
                redisTemplate,
                mock(HybridSearchService.class),
                mock(LlmProviderRouter.class),
                mock(RateLimitService.class),
                mock(ConversationService.class),
                chatGenerationStateService,
                mock(ChatSessionRegistry.class),
                mock(AgentToolRegistry.class),
                mock(GraphQueryIntentService.class),
                new ObjectMapper(),
                mock(ThreadPoolTaskExecutor.class)
        );
    }

    @Test
    void consecutiveSearchToolsAppendReferenceNumbers() {
        ChatHandler.ReferenceMergeResult searchMerge = chatHandler.mergeReferencesFromSearchTool(
                "gen-1",
                "query",
                "search_knowledge",
                toolResult("search_knowledge", List.of(
                        result("md5-a", 1, "a.txt", "HYBRID"),
                        result("md5-b", 2, "b.txt", "HYBRID")
                ))
        );
        ChatHandler.ReferenceMergeResult graphMerge = chatHandler.mergeReferencesFromSearchTool(
                "gen-1",
                "query",
                "graph_search_knowledge",
                toolResult("graph_search_knowledge", List.of(
                        result("md5-c", 3, "c.txt", "GRAPH"),
                        result("md5-d", 4, "d.txt", "GRAPH")
                ))
        );

        assertEquals(Map.of(1, 1, 2, 2), searchMerge.referenceNumberByToolIndex());
        assertEquals(Map.of(1, 3, 2, 4), graphMerge.referenceNumberByToolIndex());
        assertEquals("md5-a", chatHandler.getReferenceDetail("gen-1", 1).fileMd5());
        assertEquals("md5-b", chatHandler.getReferenceDetail("gen-1", 2).fileMd5());
        assertEquals("md5-c", chatHandler.getReferenceDetail("gen-1", 3).fileMd5());
        assertEquals("md5-d", chatHandler.getReferenceDetail("gen-1", 4).fileMd5());
        assertEquals("graph_search_knowledge", chatHandler.getReferenceDetail("gen-1", 4).sourceTool());
        assertEquals("Graph关系证据补充：\n\n[3] c.txt\n[4] d.txt",
                chatHandler.rewriteToolReferenceNumbers("Graph关系证据补充：\n\n[1] c.txt\n[2] d.txt",
                        graphMerge.referenceNumberByToolIndex()));
        verify(chatGenerationStateService, times(2)).updateReferenceMappings(eq("gen-1"), org.mockito.ArgumentMatchers.anyMap());
    }

    @Test
    void duplicateChunkKeepsFirstReferenceNumber() {
        chatHandler.mergeReferencesFromSearchTool(
                "gen-2",
                "query",
                "search_knowledge",
                toolResult("search_knowledge", List.of(
                        result("md5-a", 1, "a.txt", "HYBRID"),
                        result("md5-b", 2, "b.txt", "HYBRID")
                ))
        );

        ChatHandler.ReferenceMergeResult graphMerge = chatHandler.mergeReferencesFromSearchTool(
                "gen-2",
                "query",
                "graph_search_knowledge",
                toolResult("graph_search_knowledge", List.of(
                        result("md5-b", 2, "b.txt", "GRAPH"),
                        result("md5-c", 3, "c.txt", "GRAPH")
                ))
        );

        assertEquals(Map.of(1, 2, 2, 3), graphMerge.referenceNumberByToolIndex());
        assertEquals(1, graphMerge.appendedCount());
        assertEquals(1, graphMerge.duplicateCount());
        assertEquals(3, graphMerge.totalReferenceCount());
        assertEquals("md5-b", chatHandler.getReferenceDetail("gen-2", 2).fileMd5());
        assertEquals("HYBRID+GRAPH", chatHandler.getReferenceDetail("gen-2", 2).retrievalMode());
        assertEquals("search_knowledge+graph_search_knowledge", chatHandler.getReferenceDetail("gen-2", 2).sourceTool());
        assertEquals("md5-c", chatHandler.getReferenceDetail("gen-2", 3).fileMd5());
    }

    @Test
    void singleSearchToolStillStartsAtOne() {
        ChatHandler.ReferenceMergeResult merge = chatHandler.mergeReferencesFromSearchTool(
                "gen-3",
                "query",
                "search_knowledge",
                toolResult("search_knowledge", List.of(result("md5-a", 1, "a.txt", null)))
        );

        assertEquals(Map.of(1, 1), merge.referenceNumberByToolIndex());
        assertEquals(1, merge.appendedCount());
        assertEquals(0, merge.duplicateCount());
        assertEquals("md5-a", chatHandler.getReferenceDetail("gen-3", 1).fileMd5());
        assertEquals("HYBRID", chatHandler.getReferenceDetail("gen-3", 1).retrievalMode());
        assertEquals("search_knowledge", chatHandler.getReferenceDetail("gen-3", 1).sourceTool());
    }

    @Test
    void toolDecisionAuditRecordsGraphAfterSearchAndCost() {
        ChatHandler.ToolDecisionAudit audit = new ChatHandler.ToolDecisionAudit(true);

        audit.record("search_knowledge", true, 5, 120L, false, null);
        ChatHandler.ToolDecisionAudit.ToolCallMetric graphMetric =
                audit.record("graph_search_knowledge", true, 2, 38L, audit.hasSearchKnowledge(), null);

        assertEquals(2, audit.totalToolCalls());
        assertEquals(1, audit.searchKnowledgeCalls());
        assertEquals(true, audit.graphCalled());
        assertEquals(true, audit.graphSearchAfterSearch());
        assertEquals(2, audit.graphResultCount());
        assertEquals(38L, audit.graphElapsedMs());
        assertEquals(true, graphMetric.searchKnowledgeBeforeGraph());
    }

    @Test
    @SuppressWarnings("unchecked")
    void expandedParentTextDoesNotDriftChildReferenceMapping() {
        String childText1 = "核心子块1：第12页约定故障恢复SLA为15分钟。";
        String largeParentText1 = "父块前序章节：系统总体架构与冗余说明。".repeat(30)
                + childText1
                + "父块后续章节：附表与历史修订记录。".repeat(30);

        String childText2 = "核心子块2：第18页说明审计日志至少保留180天。";
        String largeParentText2 = "无关父块前文段落一。无关父块前文段落二。".repeat(25)
                + childText2
                + "无关父块后文段落三。".repeat(25);

        SearchResult expandedWithAnchor = new SearchResult(
                "md5-parent-1",
                14,
                largeParentText1,
                0.96,
                "1",
                "ORG",
                false,
                "sla-guide.pdf",
                12,
                "第12页约定故障恢复SLA为15分钟",
                "HYBRID",
                childText1,
                901L
        );
        SearchResult expandedWithoutAnchor = new SearchResult(
                "md5-parent-2",
                23,
                largeParentText2,
                0.89,
                "1",
                "ORG",
                false,
                "audit-policy.pdf",
                18,
                null,
                "TEXT_ONLY",
                childText2,
                902L
        );

        ChatHandler.ReferenceMergeResult merge = chatHandler.mergeReferencesFromSearchTool(
                "gen-expanded",
                "SLA与日志保留周期",
                "search_knowledge",
                toolResult("search_knowledge", List.of(expandedWithAnchor, expandedWithoutAnchor))
        );

        assertEquals(Map.of(1, 1, 2, 2), merge.referenceNumberByToolIndex());
        assertEquals(2, merge.totalReferenceCount());

        ChatHandler.ReferenceInfo ref1 = chatHandler.getReferenceDetail("gen-expanded", 1);
        assertNotNull(ref1);
        assertEquals("md5-parent-1", ref1.fileMd5());
        assertEquals("sla-guide.pdf", ref1.fileName());
        assertEquals(14, ref1.chunkId());
        assertEquals(12, ref1.pageNumber());
        assertEquals("第12页约定故障恢复SLA为15分钟", ref1.anchorText());
        assertEquals(childText1, ref1.matchedChunkText());
        assertEquals("第12页约定故障恢复SLA为15分钟", ref1.evidenceSnippet());
        assertFalse(ref1.matchedChunkText().contains("父块前序章节"));

        ChatHandler.ReferenceInfo ref2 = chatHandler.getReferenceDetail("gen-expanded", 2);
        assertNotNull(ref2);
        assertEquals("md5-parent-2", ref2.fileMd5());
        assertEquals("audit-policy.pdf", ref2.fileName());
        assertEquals(23, ref2.chunkId());
        assertEquals(18, ref2.pageNumber());
        assertEquals(null, ref2.anchorText());
        assertEquals(childText2, ref2.matchedChunkText());
        assertEquals(childText2, ref2.evidenceSnippet());
        assertFalse(ref2.matchedChunkText().contains("无关父块前文段落"));
        assertFalse(ref2.evidenceSnippet().contains("无关父块前文段落"));

        ArgumentCaptor<Map<String, Map<String, Object>>> captor = ArgumentCaptor.forClass(Map.class);
        verify(chatGenerationStateService).updateReferenceMappings(eq("gen-expanded"), captor.capture());
        Map<String, Object> serializedRef1 = captor.getValue().get("1");
        assertEquals("md5-parent-1", serializedRef1.get("fileMd5"));
        assertEquals(14, serializedRef1.get("chunkId"));
        assertEquals(12, serializedRef1.get("pageNumber"));
        assertEquals("第12页约定故障恢复SLA为15分钟", serializedRef1.get("anchorText"));
        assertEquals(childText1, serializedRef1.get("matchedChunkText"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void crossPageRangePropagatesToReferenceInfoSerializationAndLegacyDeserialization() {
        SearchResult crossPageHit = new SearchResult(
                "md5-cross-1",
                5,
                "第1页前文\n第3页核心结论\n第4页附注",
                0.95,
                "1",
                "ORG",
                false,
                "report.pdf",
                3,
                "第3页核心结论",
                "HYBRID",
                "第3页核心结论",
                501L,
                1,
                4
        );
        SearchResult singlePageHit = new SearchResult(
                "md5-single-1",
                2,
                "单页片段内容",
                0.82,
                "1",
                "ORG",
                false,
                "note.pdf",
                2,
                "单页片段",
                "HYBRID",
                "单页片段内容",
                null,
                null,
                null
        );

        chatHandler.mergeReferencesFromSearchTool(
                "gen-cross-page",
                "跨页上下文问题",
                "search_knowledge",
                toolResult("search_knowledge", List.of(crossPageHit, singlePageHit))
        );

        ChatHandler.ReferenceInfo ref1 = chatHandler.getReferenceDetail("gen-cross-page", 1);
        assertNotNull(ref1);
        assertEquals(3, ref1.pageNumber());
        assertEquals(1, ref1.pageStart());
        assertEquals(4, ref1.pageEnd());

        ChatHandler.ReferenceInfo ref2 = chatHandler.getReferenceDetail("gen-cross-page", 2);
        assertNotNull(ref2);
        assertEquals(2, ref2.pageNumber());
        assertNull(ref2.pageStart());
        assertNull(ref2.pageEnd());

        ArgumentCaptor<Map<String, Map<String, Object>>> captor = ArgumentCaptor.forClass(Map.class);
        verify(chatGenerationStateService).updateReferenceMappings(eq("gen-cross-page"), captor.capture());
        Map<String, Object> serialized1 = captor.getValue().get("1");
        assertEquals(3, serialized1.get("pageNumber"));
        assertEquals(1, serialized1.get("pageStart"));
        assertEquals(4, serialized1.get("pageEnd"));
        Map<String, Object> serialized2 = captor.getValue().get("2");
        assertEquals(2, serialized2.get("pageNumber"));
        assertNull(serialized2.get("pageStart"));
        assertNull(serialized2.get("pageEnd"));

        // 反序列化兼容：历史快照缺失 pageStart/pageEnd 字段时返回 null；新快照正常读取区间
        Map<String, Object> legacyItem = new HashMap<>();
        legacyItem.put("fileMd5", "md5-legacy");
        legacyItem.put("fileName", "legacy.pdf");
        legacyItem.put("pageNumber", 7);
        legacyItem.put("anchorText", "历史锚点");
        legacyItem.put("retrievalMode", "HYBRID");
        legacyItem.put("retrievalLabel", "混合召回（语义相关 + 关键词命中）");
        legacyItem.put("retrievalQuery", "历史问题");
        legacyItem.put("matchedChunkText", "历史匹配子块");
        legacyItem.put("evidenceSnippet", "历史锚点");
        legacyItem.put("score", 0.88);
        legacyItem.put("chunkId", 9);
        legacyItem.put("sourceTool", "search_knowledge");

        ChatGenerationStateService.GenerationSnapshot legacySnapshot = new ChatGenerationStateService.GenerationSnapshot(
                "gen-legacy-store",
                "1",
                "conv-1",
                "历史问题",
                ChatGenerationStateService.GenerationStatus.COMPLETED,
                "answer",
                "2026-01-01T00:00:00",
                "2026-01-01T00:00:01",
                null,
                Map.of("1", legacyItem)
        );
        when(chatGenerationStateService.getGeneration("gen-legacy-store")).thenReturn(Optional.of(legacySnapshot));

        ChatHandler.ReferenceInfo legacyDetail = chatHandler.getReferenceDetail("gen-legacy-store", 1);
        assertNotNull(legacyDetail);
        assertEquals("md5-legacy", legacyDetail.fileMd5());
        assertEquals(7, legacyDetail.pageNumber());
        assertNull(legacyDetail.pageStart());
        assertNull(legacyDetail.pageEnd());

        ChatGenerationStateService.GenerationSnapshot persistedNewSnapshot = new ChatGenerationStateService.GenerationSnapshot(
                "gen-new-store",
                "1",
                "conv-2",
                "跨页问题",
                ChatGenerationStateService.GenerationStatus.COMPLETED,
                "answer",
                "2026-01-01T00:00:00",
                "2026-01-01T00:00:01",
                null,
                captor.getValue()
        );
        when(chatGenerationStateService.getGeneration("gen-new-store")).thenReturn(Optional.of(persistedNewSnapshot));

        ChatHandler.ReferenceInfo restoredCross = chatHandler.getReferenceDetail("gen-new-store", 1);
        assertNotNull(restoredCross);
        assertEquals(3, restoredCross.pageNumber());
        assertEquals(1, restoredCross.pageStart());
        assertEquals(4, restoredCross.pageEnd());
    }

    @Test
    void duplicateReferenceMergeRetainsAndExpandsPageRange() {
        SearchResult round1 = new SearchResult(
                "md5-dup", 5, "第3页片段", 0.92,
                "1", "ORG", false, "manual.pdf", 3, "第3页锚点", "HYBRID", "第3页片段", 601L, 2, 4
        );
        SearchResult round2Expanded = new SearchResult(
                "md5-dup", 5, "第3页扩展片段", 0.90,
                "1", "ORG", false, "manual.pdf", 3, "第3页锚点", "GRAPH", "第3页片段", 601L, 1, 6
        );
        SearchResult round3NullRange = new SearchResult(
                "md5-dup", 5, "第3页无区间片段", 0.85,
                "1", "ORG", false, "manual.pdf", 3, "第3页锚点", "HYBRID", "第3页片段", 601L, null, null
        );
        SearchResult nullStartFirst = new SearchResult(
                "md5-null-first", 8, "先无区间", 0.80,
                "1", "ORG", false, "spec.pdf", 5, "锚点", "HYBRID", "先无区间", null, null, null
        );
        SearchResult rangeLater = new SearchResult(
                "md5-null-first", 8, "后补区间", 0.78,
                "1", "ORG", false, "spec.pdf", 5, "锚点", "HYBRID", "后补区间", null, 4, 7
        );

        chatHandler.mergeReferencesFromSearchTool(
                "gen-dup-range", "query", "search_knowledge",
                toolResult("search_knowledge", List.of(round1, nullStartFirst))
        );
        chatHandler.mergeReferencesFromSearchTool(
                "gen-dup-range", "query", "graph_search_knowledge",
                toolResult("graph_search_knowledge", List.of(round2Expanded, rangeLater))
        );
        chatHandler.mergeReferencesFromSearchTool(
                "gen-dup-range", "query", "search_knowledge",
                toolResult("search_knowledge", List.of(round3NullRange))
        );

        ChatHandler.ReferenceInfo merged1 = chatHandler.getReferenceDetail("gen-dup-range", 1);
        assertNotNull(merged1);
        assertEquals(3, merged1.pageNumber());
        assertEquals(1, merged1.pageStart(), "多轮重复引用合并应取 pageStart 最小值");
        assertEquals(6, merged1.pageEnd(), "多轮重复引用合并应取 pageEnd 最大值");
        assertEquals("HYBRID+GRAPH", merged1.retrievalMode());

        ChatHandler.ReferenceInfo merged2 = chatHandler.getReferenceDetail("gen-dup-range", 2);
        assertNotNull(merged2);
        assertEquals(5, merged2.pageNumber());
        assertEquals(4, merged2.pageStart(), "首轮为空后续补齐时应保留非空 pageStart");
        assertEquals(7, merged2.pageEnd(), "首轮为空后续补齐时应保留非空 pageEnd");
    }

    @Test
    void buildContextFormatsCrossPageLabelsAndEnforcesMinRetainLength() {
        ChunkingProperties properties = new ChunkingProperties();
        properties.setRetrievalContextMaxSnippetLength(200);
        properties.setRetrievalContextMaxTotalLength(250);
        properties.setRetrievalContextMinRetainLength(120);
        ReflectionTestUtils.setField(chatHandler, "chunkingProperties", properties);

        SearchResult crossPage = new SearchResult(
                "md5-ctx-1", 1, "甲".repeat(200), 0.95,
                "1", "ORG", false, "cross.pdf", 3, "甲", "HYBRID", "甲", 701L, 1, 4
        );
        SearchResult tailOverflow = new SearchResult(
                "md5-ctx-2", 2, "乙".repeat(180), 0.88,
                "1", "ORG", false, "tail.pdf", 5, "乙", "HYBRID", "乙", 702L, 5, 6
        );

        String contextWithTailDropped = chatHandler.buildContext(
                List.of(crossPage, tailOverflow), "gen-ctx-drop", "测试跨页与阈值"
        );
        assertTrue(contextWithTailDropped.contains("[1] (cross.pdf | 第3页，上下文覆盖第1-4页) "));
        assertFalse(contextWithTailDropped.contains("[2]"), "剩余预算 50 < 120 且需截断时应丢弃尾部碎片");
        assertNotNull(chatHandler.getReferenceDetail("gen-ctx-drop", 1));
        assertEquals(1, chatHandler.getReferenceDetail("gen-ctx-drop", 1).pageStart());
        assertEquals(4, chatHandler.getReferenceDetail("gen-ctx-drop", 1).pageEnd());
        assertNull(chatHandler.getReferenceDetail("gen-ctx-drop", 2));

        // 单页格式不变 + 仅区间非空展示 第Y-Z页 + 天然短块（<= remainingBudget）照常保留
        SearchResult singlePage = new SearchResult(
                "md5-ctx-3", 1, "丙".repeat(200), 0.94,
                "1", "ORG", false, "single.pdf", 5, "丙", "HYBRID", "丙", 703L, 5, 5
        );
        SearchResult naturalShortRangeOnly = new SearchResult(
                "md5-ctx-4", 2, "天然短块内容无需截断", 0.85,
                "1", "ORG", false, "range-only.pdf", null, "天然短块", "HYBRID", "天然短块内容无需截断", 704L, 2, 4
        );

        String contextWithShortRetained = chatHandler.buildContext(
                List.of(singlePage, naturalShortRangeOnly), "gen-ctx-short", "测试单页与天然短块"
        );
        assertTrue(contextWithShortRetained.contains("[1] (single.pdf | 第5页) "));
        assertFalse(contextWithShortRetained.contains("上下文覆盖第5-5页"));
        assertTrue(contextWithShortRetained.contains("[2] (range-only.pdf | 第2-4页) 天然短块内容无需截断"));

        // 总预算 < 120 时首条结果照常保留，不返回空上下文
        properties.setRetrievalContextMaxTotalLength(60);
        String firstRetainedContext = chatHandler.buildContext(
                List.of(crossPage), "gen-ctx-first", "测试首条保底"
        );
        assertTrue(firstRetainedContext.contains("[1] (cross.pdf | 第3页，上下文覆盖第1-4页) "));
    }

    private AgentToolRegistry.ToolExecutionResult toolResult(String toolName, List<SearchResult> results) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("query", "query");
        data.put("topK", results.size());
        data.put("results", results);
        return new AgentToolRegistry.ToolExecutionResult(toolName, true, "", data);
    }

    private SearchResult result(String fileMd5, Integer chunkId, String fileName, String retrievalMode) {
        return new SearchResult(
                fileMd5,
                chunkId,
                "text " + fileName,
                1.0,
                "1",
                "ORG",
                false,
                fileName,
                1,
                "anchor " + fileName,
                retrievalMode,
                "matched " + fileName
        );
    }
}
