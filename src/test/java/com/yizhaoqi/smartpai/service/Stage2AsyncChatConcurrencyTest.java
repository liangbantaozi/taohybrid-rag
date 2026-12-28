package com.yizhaoqi.smartpai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.entity.SearchResult;
import com.yizhaoqi.smartpai.handler.ChatWebSocketHandler;
import com.yizhaoqi.smartpai.utils.JwtUtils;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import reactor.core.Disposables;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Stage2AsyncChatConcurrencyTest {

    @Test
    @SuppressWarnings("unchecked")
    void thirtyTwoConcurrentMultiRoundUsersCompleteWithoutThreadStarvationOnTinyTwoThreadPool() throws Exception {
        // 故意使用仅 2 线程的极小池验证：如果是旧版阻塞等待，32 用户 * 2 轮 * 220ms 至少耗时 7000ms+；
        // 非阻塞异步状态机在 LLM 等待期间 0 线程占用，应在 2.5s 内全部并发完成！
        ThreadPoolTaskExecutor tinyOrchestrator = buildPool("tiny-orch-", 2, 2, 100);
        ThreadPoolTaskExecutor tinyRagIo = buildPool("tiny-io-", 2, 2, 100);
        ScheduledExecutorService llmSimulator = Executors.newScheduledThreadPool(4);
        ScheduledExecutorService timeoutScheduler = Executors.newSingleThreadScheduledExecutor();

        try {
            RedisTemplate<String, String> redisTemplate = mock(RedisTemplate.class);
            ValueOperations<String, String> valueOps = mock(ValueOperations.class);
            HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
            when(redisTemplate.opsForValue()).thenReturn(valueOps);
            when(redisTemplate.opsForHash()).thenReturn(hashOps);
            when(valueOps.get(anyString())).thenReturn(null);
            when(hashOps.entries(anyString())).thenReturn(Collections.emptyMap());

            ChatGenerationStateService stateService = mock(ChatGenerationStateService.class);
            when(stateService.createGeneration(anyString(), anyString(), anyString())).thenAnswer(inv ->
                    new ChatGenerationStateService.GenerationSnapshot(
                            "gen-" + UUID.randomUUID(),
                            inv.getArgument(0),
                            inv.getArgument(1),
                            inv.getArgument(2),
                            ChatGenerationStateService.GenerationStatus.STREAMING,
                            "",
                            "2026-12-13T00:00:00",
                            "2026-12-13T00:00:00",
                            null,
                            Map.of()
                    ));

            ObjectMapper objectMapper = new ObjectMapper();
            ChatSessionRegistry sessionRegistry = new ChatSessionRegistry(objectMapper);

            AgentToolRegistry toolRegistry = mock(AgentToolRegistry.class);
            when(toolRegistry.getTools(anyBoolean(), any())).thenReturn(List.of());
            when(toolRegistry.executeTool(anyString(), anyMap(), anyString(), any())).thenAnswer(inv -> {
                SearchResult hit = new SearchResult("md5-1", 1, "差旅报销标准为500元", 0.95, "1", "default", true, "policy.pdf", 3, "500元");
                return new AgentToolRegistry.ToolExecutionResult(
                        "search_knowledge",
                        true,
                        "[1] policy.pdf: 差旅报销标准为500元",
                        Map.of("results", List.of(hit), "resultCount", 1)
                );
            });

            LlmProviderRouter router = mock(LlmProviderRouter.class);
            when(router.buildReActMessages(anyString(), anyString(), anyList(), anyString(), anyBoolean(), any()))
                    .thenAnswer(inv -> new ArrayList<>(List.of(Map.of("role", "user", "content", inv.getArgument(0)))));

            when(router.streamReActTurn(anyString(), anyList(), anyList(), anyInt(), any(), any(), any()))
                    .thenAnswer(inv -> {
                        List<Map<String, Object>> messages = inv.getArgument(1);
                        Consumer<String> onChunk = inv.getArgument(4);
                        Consumer<LlmProviderRouter.ReActTurn> onComplete = inv.getArgument(6);
                        boolean hasToolOutput = messages.stream().anyMatch(m -> "tool".equals(m.get("role")));

                        var disposable = Disposables.single();
                        llmSimulator.schedule(() -> {
                            if (disposable.isDisposed()) {
                                return;
                            }
                            if (!hasToolOutput) {
                                LlmProviderRouter.ToolCallDecision call = new LlmProviderRouter.ToolCallDecision(
                                        "call_1", "search_knowledge", Map.of("query", "差旅标准", "topK", 5));
                                onComplete.accept(new LlmProviderRouter.ReActTurn(
                                        "",
                                        List.of(call),
                                        Map.of("role", "assistant", "tool_calls", List.of()),
                                        "tool_calls",
                                        100,
                                        20
                                ));
                            } else {
                                onChunk.accept("根据制度规定，住宿上限为500元 (来源#1: policy.pdf | 第3页)。");
                                onComplete.accept(new LlmProviderRouter.ReActTurn(
                                        "根据制度规定，住宿上限为500元 (来源#1: policy.pdf | 第3页)。",
                                        List.of(),
                                        Map.of("role", "assistant", "content", "根据制度规定，住宿上限为500元。"),
                                        "stop",
                                        180,
                                        35
                                ));
                            }
                        }, 220, TimeUnit.MILLISECONDS);
                        return new LlmProviderRouter.StreamHandle(disposable, () -> {});
                    });

            ChatHandler chatHandler = new ChatHandler(
                    redisTemplate,
                    mock(HybridSearchService.class),
                    router,
                    mock(RateLimitService.class),
                    mock(ConversationService.class),
                    stateService,
                    sessionRegistry,
                    toolRegistry,
                    mock(GraphQueryIntentService.class),
                    objectMapper,
                    tinyOrchestrator,
                    tinyRagIo,
                    timeoutScheduler
            );

            int concurrentUsers = 32;
            CountDownLatch finishedLatch = new CountDownLatch(concurrentUsers);
            AtomicInteger finishedSuccessCount = new AtomicInteger(0);

            long startedAt = System.nanoTime();
            for (int i = 1; i <= concurrentUsers; i++) {
                String userId = String.valueOf(i);
                WebSocketSession ws = mock(WebSocketSession.class);
                when(ws.getId()).thenReturn("ws-user-" + userId);
                when(ws.isOpen()).thenReturn(true);
                doAnswer(msgInv -> {
                    TextMessage textMsg = msgInv.getArgument(0);
                    if (textMsg.getPayload().contains("\"type\":\"completion\"")
                            && textMsg.getPayload().contains("\"status\":\"finished\"")) {
                        finishedSuccessCount.incrementAndGet();
                        finishedLatch.countDown();
                    }
                    return null;
                }).when(ws).sendMessage(any(TextMessage.class));

                sessionRegistry.registerSession(userId, ws);
                chatHandler.processMessage(userId, "出差住宿标准是多少？", false, ws);
            }

            assertTrue(finishedLatch.await(3, TimeUnit.SECONDS),
                    "32 个并发多轮 ReAct 会话在 2 核线程池下必须在 3 秒内非阻塞全部完成");
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            assertEquals(concurrentUsers, finishedSuccessCount.get());
            assertTrue(elapsedMs < 3000L, "实际并发总耗时应远低于串行排队的 7000ms，当前耗时=" + elapsedMs + "ms");
        } finally {
            tinyOrchestrator.shutdown();
            tinyRagIo.shutdown();
            llmSimulator.shutdownNow();
            timeoutScheduler.shutdownNow();
        }
    }

    @Test
    void multiTabWebSocketRegistryIsolatesTabRoutingAndSupportsFallback() throws Exception {
        ChatSessionRegistry registry = new ChatSessionRegistry(new ObjectMapper());

        List<String> tabAMessages = Collections.synchronizedList(new ArrayList<>());
        List<String> tabBMessages = Collections.synchronizedList(new ArrayList<>());

        WebSocketSession tabA = mockOpenSession("tab-a", tabAMessages);
        WebSocketSession tabB = mockOpenSession("tab-b", tabBMessages);

        registry.registerSession("100", tabA);
        registry.registerSession("100", tabB);
        assertEquals(2, registry.getActiveSessionCount("100"), "同一用户开两个标签页不得互相覆盖连接");

        registry.bindGenerationSession("gen-from-a", tabA);
        registry.bindGenerationSession("gen-from-b", tabB);

        registry.sendJsonToUser("100", Map.of("type", "chunk", "generationId", "gen-from-a", "chunk", "A专属流"));
        registry.sendJsonToUser("100", Map.of("type", "chunk", "generationId", "gen-from-b", "chunk", "B专属流"));

        assertEquals(1, tabAMessages.size());
        assertTrue(tabAMessages.get(0).contains("A专属流"));
        assertEquals(1, tabBMessages.size());
        assertTrue(tabBMessages.get(0).contains("B专属流"));

        // 当源标签页 tabA 意外断开时，后续完成通知应自动回退投递给仍在线的 tabB
        when(tabA.isOpen()).thenReturn(false);
        registry.sendJsonToUser("100", Map.of("type", "completion", "generationId", "gen-from-a", "status", "finished"));
        assertEquals(2, tabBMessages.size());
        assertTrue(tabBMessages.get(1).contains("gen-from-a"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void statelessStopTokenAndCrossNodePubSubStopCancelUpstreamStream() {
        ChatHandler handler = mock(ChatHandler.class);
        JwtUtils jwtUtils = mock(JwtUtils.class);
        ChatSessionRegistry registry = new ChatSessionRegistry(new ObjectMapper());

        // 模拟集群节点 A 与节点 B 各自独立启动，但共享同一 jwt.secret-key
        ChatWebSocketHandler nodeA = new ChatWebSocketHandler(handler, jwtUtils, registry, "shared-cluster-secret-key-2026");
        ChatWebSocketHandler nodeB = new ChatWebSocketHandler(handler, jwtUtils, registry, "shared-cluster-secret-key-2026");

        String tokenIssuedByNodeB = nodeB.issueStopCmdToken("88");
        assertTrue(nodeA.isValidStopCommandToken("88", tokenIssuedByNodeB), "节点 B 签发的停止令牌必须在节点 A 验签通过");
        assertFalse(nodeA.isValidStopCommandToken("99", tokenIssuedByNodeB), "跨用户伪造停止令牌必须拒绝");

        // 验证跨节点 Redis Pub/Sub 停止广播可中断本地持有活跃流的 ChatHandler
        RedisTemplate<String, String> redisTemplate = mock(RedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);

        ChatGenerationStateService stateService = mock(ChatGenerationStateService.class);
        when(stateService.createGeneration(anyString(), anyString(), anyString())).thenReturn(
                new ChatGenerationStateService.GenerationSnapshot(
                        "gen-cluster-1", "88", "conv-88", "长耗时问题",
                        ChatGenerationStateService.GenerationStatus.STREAMING, "",
                        "2026-12-13T00:00:00", "2026-12-13T00:00:00", null, Map.of()));

        CountDownLatch streamCancelledLatch = new CountDownLatch(1);
        CountDownLatch streamStarted = new CountDownLatch(1);
        LlmProviderRouter router = mock(LlmProviderRouter.class);
        when(router.buildReActMessages(anyString(), anyString(), anyList(), anyString(), anyBoolean(), any()))
                .thenReturn(new ArrayList<>());
        when(router.streamReActTurn(anyString(), anyList(), anyList(), anyInt(), any(), any(), any()))
                .thenAnswer(inv -> {
                    streamStarted.countDown();
                    return new LlmProviderRouter.StreamHandle(Disposables.single(), streamCancelledLatch::countDown);
                });

        ThreadPoolTaskExecutor pool = buildPool("stop-test-", 2, 2, 20);
        try {
            ChatHandler realNodeAHandler = new ChatHandler(
                    redisTemplate,
                    mock(HybridSearchService.class),
                    router,
                    mock(RateLimitService.class),
                    mock(ConversationService.class),
                    stateService,
                    registry,
                    mock(AgentToolRegistry.class),
                    mock(GraphQueryIntentService.class),
                    new ObjectMapper(),
                    pool
            );

            WebSocketSession ws = mock(WebSocketSession.class);
            when(ws.getId()).thenReturn("ws-88");
            when(ws.isOpen()).thenReturn(true);
            registry.registerSession("88", ws);

            realNodeAHandler.processMessage("88", "长耗时问题", false, ws);
            assertTrue(streamStarted.await(2, TimeUnit.SECONDS));

            // 模拟节点 B 发来的 Redis Pub/Sub 停止信号到达节点 A
            realNodeAHandler.handleRemoteStopSignal("88:gen-cluster-1");
            assertTrue(streamCancelledLatch.await(2, TimeUnit.SECONDS),
                    "收到跨节点 Redis Pub/Sub 停止广播后必须立即中断上游 LLM 流");

            // 验证本地调用 stopResponse 会向 Redis 频道发布广播
            realNodeAHandler.stopResponse("88", "gen-cluster-2");
            verify(redisTemplate).convertAndSend(ChatHandler.STOP_PUBSUB_CHANNEL, "88:gen-cluster-2");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } finally {
            pool.shutdown();
        }
    }

    private WebSocketSession mockOpenSession(String id, List<String> sink) throws Exception {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(id);
        when(session.isOpen()).thenReturn(true);
        doAnswer(inv -> {
            TextMessage msg = inv.getArgument(0);
            sink.add(msg.getPayload());
            return null;
        }).when(session).sendMessage(any(TextMessage.class));
        return session;
    }

    private ThreadPoolTaskExecutor buildPool(String prefix, int core, int max, int queue) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix(prefix);
        executor.setCorePoolSize(core);
        executor.setMaxPoolSize(max);
        executor.setQueueCapacity(queue);
        executor.initialize();
        return executor;
    }
}
