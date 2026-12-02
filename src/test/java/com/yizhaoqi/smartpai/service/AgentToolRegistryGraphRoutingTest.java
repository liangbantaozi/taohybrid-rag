package com.yizhaoqi.smartpai.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.yizhaoqi.smartpai.client.DeepSeekClient;
import com.yizhaoqi.smartpai.entity.SearchResult;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.service.chunk.ChunkingProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentToolRegistryGraphRoutingTest {

    private HybridSearchService hybridSearchService;
    private AgentToolRegistry registry;

    @BeforeEach
    void setUp() {
        hybridSearchService = mock(HybridSearchService.class);
        registry = new AgentToolRegistry(
                hybridSearchService,
                mock(GraphSearchService.class),
                mock(DeepSeekClient.class),
                mock(StringRedisTemplate.class),
                mock(ElasticsearchClient.class),
                mock(FileUploadRepository.class),
                "test-index"
        );
    }

    @Test
    void closedSwitchDoesNotExposeGraphTool() {
        List<AgentToolRegistry.AgentTool> tools = registry.getTools(false, intent(true));

        assertFalse(hasGraphTool(tools));
    }

    @Test
    void openSwitchWithRouteFalseDoesNotExposeGraphTool() {
        List<AgentToolRegistry.AgentTool> tools = registry.getTools(true, intent(false));

        assertFalse(hasGraphTool(tools));
    }

    @Test
    void openSwitchWithRouteTrueExposesGraphTool() {
        List<AgentToolRegistry.AgentTool> tools = registry.getTools(true, intent(true));

        assertTrue(hasGraphTool(tools));
    }

    @Test
    void searchKnowledgeOutputsExpandedContextAndPreservesReferenceFormat() {
        String expandedParentText = "父块背景介绍。\n命中子块核心规范：所有检索结果必须保留引用坐标。\n父块补充约束。";
        String matchedChildText = "命中子块核心规范：所有检索结果必须保留引用坐标。";
        SearchResult expandedHit = new SearchResult(
                "md5-1",
                2,
                expandedParentText,
                0.9512,
                "user-1",
                "org-a",
                false,
                "spec.pdf",
                4,
                "命中子块核心规范",
                "HYBRID",
                matchedChildText,
                100L
        );
        SearchResult blankTextFallbackHit = new SearchResult(
                "md5-2",
                5,
                "   ",
                0.8100,
                "user-1",
                "org-a",
                true,
                "fallback.md",
                null,
                "回退锚点",
                "TEXT_ONLY",
                "当textContent为空白时回退输出matchedChunkText",
                null
        );

        when(hybridSearchService.searchWithPermission("架构规范", "user-1", 5))
                .thenReturn(List.of(expandedHit, blankTextFallbackHit));

        AgentToolRegistry.ToolExecutionResult executionResult =
                registry.executeTool("search_knowledge", Map.of("query", "架构规范"), "user-1");

        assertTrue(executionResult.success());
        assertEquals("search_knowledge", executionResult.toolName());
        String content = executionResult.content();
        assertTrue(content.contains("[1] spec.pdf (fileMd5=md5-1, chunkId=2, page=4, score=0.9512)\n" + expandedParentText));
        assertTrue(content.contains("[2] fallback.md (fileMd5=md5-2, chunkId=5, score=0.8100)\n当textContent为空白时回退输出matchedChunkText"));
    }

    @Test
    void searchKnowledgeEnforcesPerSnippetAndTotalContextBudgets() {
        ChunkingProperties properties = new ChunkingProperties();
        properties.setRetrievalContextMaxSnippetLength(60);
        properties.setRetrievalContextMaxTotalLength(90);
        ReflectionTestUtils.setField(registry, "chunkingProperties", properties);

        String longText1 = "第一条父块扩展上下文：" + "甲".repeat(100);
        String longText2 = "第二条父块扩展上下文：" + "乙".repeat(80);
        String text3 = "第三条超出总上下文预算的片段不应被输出给大模型";

        SearchResult hit1 = new SearchResult(
                "md5-b1", 1, longText1, 0.96, "user-1", "org-a", false,
                "doc1.pdf", 1, "第一条", "HYBRID", "第一条子块", 101L);
        SearchResult hit2 = new SearchResult(
                "md5-b2", 3, longText2, 0.88, "user-1", "org-a", false,
                "doc2.pdf", 2, "第二条", "HYBRID", "第二条子块", 102L);
        SearchResult hit3 = new SearchResult(
                "md5-b3", 7, text3, 0.75, "user-1", "org-a", false,
                "doc3.pdf", 3, "第三条", "HYBRID", text3, 103L);

        when(hybridSearchService.searchWithPermission("预算控制", "user-1", 5))
                .thenReturn(List.of(hit1, hit2, hit3));

        AgentToolRegistry.ToolExecutionResult executionResult =
                registry.executeTool("search_knowledge", Map.of("query", "预算控制"), "user-1");

        assertTrue(executionResult.success());
        String content = executionResult.content();

        Pattern blockPattern = Pattern.compile("(?ms)^\\[(\\d+)] .*?\\(fileMd5=([^,]+), chunkId=(\\d+).*?\\)\\n(.*?)(?=\\n\\n\\[\\d+] |\\z)");
        Matcher matcher = blockPattern.matcher(content);

        int count = 0;
        int totalBodyLength = 0;
        while (matcher.find()) {
            count++;
            int refNum = Integer.parseInt(matcher.group(1));
            String body = matcher.group(4);
            assertEquals(count, refNum);
            assertTrue(body.length() <= 60, "单条上下文长度不得超过 60，实际=" + body.length());
            assertTrue(body.endsWith("..."), "超长上下文裁剪后应保留省略号");
            totalBodyLength += body.length();
        }

        assertEquals(2, count, "总上下文预算耗尽后应停止追加第 3 条");
        assertTrue(totalBodyLength <= 90, "总上下文长度不得超过 90，实际=" + totalBodyLength);
        assertTrue(content.contains("[1] doc1.pdf (fileMd5=md5-b1, chunkId=1"));
        assertTrue(content.contains("[2] doc2.pdf (fileMd5=md5-b2, chunkId=3"));
        assertFalse(content.contains("[3]"));
        assertFalse(content.contains(text3));
    }

    private boolean hasGraphTool(List<AgentToolRegistry.AgentTool> tools) {
        return tools.stream().anyMatch(tool -> "graph_search_knowledge".equals(tool.name()));
    }

    private GraphQueryIntent intent(boolean needsGraph) {
        return new GraphQueryIntent(
                needsGraph ? GraphQueryIntent.QueryType.RELATIONSHIP : GraphQueryIntent.QueryType.FACTUAL,
                needsGraph,
                0.8d,
                List.of(),
                "test",
                GraphQueryIntent.RouteSource.RULES,
                1L,
                false,
                0
        );
    }
}
