package com.yizhaoqi.smartpai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.entity.SearchResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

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
