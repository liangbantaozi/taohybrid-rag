package com.yizhaoqi.smartpai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.config.RateLimitProperties;
import com.yizhaoqi.smartpai.config.WebClientConfig;
import com.yizhaoqi.smartpai.entity.SearchResult;
import com.yizhaoqi.smartpai.exception.RateLimitExceededException;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Stage1ConcurrencyFoundationTest {

    @Test
    void webClientPoolShouldReuseSameClientAndSeparateDifferentCredentials() {
        WebClientConfig.AiWebClientPool pool = WebClientConfig.defaultSharedPool();

        WebClient first = pool.getClient("https://dashscope.aliyuncs.com/compatible-mode/v1", "key-a", Duration.ofSeconds(35));
        WebClient second = pool.getClient("https://dashscope.aliyuncs.com/compatible-mode/v1", "key-a", Duration.ofSeconds(35));
        WebClient differentKey = pool.getClient("https://dashscope.aliyuncs.com/compatible-mode/v1", "key-b", Duration.ofSeconds(35));

        assertSame(first, second, "相同 baseUrl + apiKey + timeout 必须复用同一 WebClient 实例");
        assertNotSame(first, differentKey, "不同凭证必须隔离客户端实例");
    }

    @Test
    @SuppressWarnings("unchecked")
    void rateLimitServiceShouldUseAtomicLuaScriptAndThrowWithTtlWhenExceeded() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RateLimitProperties properties = new RateLimitProperties();
        properties.getLogin().setMax(2);
        properties.getLogin().setWindowSeconds(60);

        RateLimitConfigService configService = mock(RateLimitConfigService.class);
        UsageQuotaService quotaService = mock(UsageQuotaService.class);

        when(redisTemplate.execute(any(RedisScript.class), anyList(), anyString()))
                .thenReturn(List.of(1L, 60L))
                .thenReturn(List.of(2L, 59L))
                .thenReturn(List.of(3L, 42L));

        RateLimitService rateLimitService = new RateLimitService(redisTemplate, properties, configService, quotaService);

        rateLimitService.checkLoginByIp("10.0.0.1");
        rateLimitService.checkLoginByIp("10.0.0.1");

        RateLimitExceededException ex = assertThrows(
                RateLimitExceededException.class,
                () -> rateLimitService.checkLoginByIp("10.0.0.1")
        );
        assertEquals(42L, ex.getRetryAfterSeconds());
    }

    @Test
    @SuppressWarnings("unchecked")
    void retrievalCacheShouldCoalesceConcurrentVectorComputationsAndIsolatePermissions() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);

        Map<String, String> store = new ConcurrentHashMap<>();
        AtomicLong epochCounter = new AtomicLong(1L);

        when(valueOps.get(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            if ("rag:cache:epoch".equals(key)) {
                return String.valueOf(epochCounter.get());
            }
            return store.get(key);
        });
        doAnswer(inv -> {
            store.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOps).set(anyString(), anyString(), any(Duration.class));
        when(valueOps.increment("rag:cache:epoch")).thenAnswer(inv -> epochCounter.incrementAndGet());

        RetrievalCacheService cacheService = new RetrievalCacheService(
                redisTemplate,
                new ObjectMapper(),
                true,
                3600,
                300
        );

        AtomicInteger loaderCalls = new AtomicInteger(0);
        CountDownLatch startGate = new CountDownLatch(1);
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<List<Float>>> tasks = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    return cacheService.getOrComputeQueryVector("年假报销制度", "dashscope:text-embedding-v4:2048", () -> {
                        loaderCalls.incrementAndGet();
                        try {
                            Thread.sleep(40);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return List.of(0.12f, 0.34f, 0.56f);
                    });
                });
            }
            List<Future<List<Float>>> futures = new ArrayList<>();
            for (Callable<List<Float>> task : tasks) {
                futures.add(pool.submit(task));
            }
            startGate.countDown();
            for (Future<List<Float>> future : futures) {
                assertEquals(List.of(0.12f, 0.34f, 0.56f), future.get(5, TimeUnit.SECONDS));
            }
            assertEquals(1, loaderCalls.get(), "SingleFlight 应将并发相同 Query 向量计算合并为 1 次上游调用");
        } finally {
            pool.shutdownNow();
        }

        // 验证权限隔离与 Epoch 失效
        SearchResult financeDoc = new SearchResult("md5-fin", 1, "财务专属数据", 0.9, "1", "finance", false);
        cacheService.putSearchResults("预算标准", "1", List.of("finance", "default"), 5, true, "HYBRID", List.of(financeDoc));

        Optional<List<SearchResult>> sameUserHit = cacheService.getSearchResults(
                "预算标准", "1", List.of("default", "finance"), 5, true, "HYBRID");
        assertTrue(sameUserHit.isPresent(), "同用户同权限集合（即使标签顺序不同）应命中缓存");
        assertEquals("md5-fin", sameUserHit.get().get(0).getFileMd5());

        Optional<List<SearchResult>> otherOrgMiss = cacheService.getSearchResults(
                "预算标准", "2", List.of("default", "hr"), 5, true, "HYBRID");
        assertTrue(otherOrgMiss.isEmpty(), "不同用户或不同组织标签严禁命中他人权限缓存");

        String keyBeforeBump = cacheService.buildSearchCacheKey("预算标准", "1", List.of("finance"), 5, true, "HYBRID");
        cacheService.bumpKnowledgeEpoch();
        String keyAfterBump = cacheService.buildSearchCacheKey("预算标准", "1", List.of("finance"), 5, true, "HYBRID");
        assertNotEquals(keyBeforeBump, keyAfterBump);
        assertTrue(cacheService.getSearchResults("预算标准", "1", List.of("finance", "default"), 5, true, "HYBRID").isEmpty(),
                "文档变更递增 Epoch 后，旧检索结果缓存必须立即失效");
    }
}
