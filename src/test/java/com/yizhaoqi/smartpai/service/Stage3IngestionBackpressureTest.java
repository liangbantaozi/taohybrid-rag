package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.config.KafkaConfig;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.service.chunk.ChunkingProperties;
import com.yizhaoqi.smartpai.service.chunk.DocumentChunker;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Stage3IngestionBackpressureTest {

    @Test
    void kafkaConfigRoutesSmallTextAndOfficeToFastLaneAndHeavyPdfOrImageToSlowLane() {
        KafkaConfig config = new KafkaConfig();
        ReflectionTestUtils.setField(config, "fileProcessingTopic", "legacy-topic");
        ReflectionTestUtils.setField(config, "fastFileProcessingTopic", "fast-topic");
        ReflectionTestUtils.setField(config, "slowFileProcessingTopic", "slow-topic");
        ReflectionTestUtils.setField(config, "slowLaneThresholdBytes", 5L * 1024 * 1024);
        ReflectionTestUtils.setField(config, "pdfSlowLaneThresholdBytes", 1024L * 1024);

        assertEquals("fast-topic", config.resolveProcessingTopic("handbook.md", 32_000L));
        assertEquals("fast-topic", config.resolveProcessingTopic("policy.docx", 512_000L));
        assertEquals("fast-topic", config.resolveProcessingTopic("quick-note.pdf", 256_000L));

        assertEquals("slow-topic", config.resolveProcessingTopic("annual-report.pdf", 2L * 1024 * 1024));
        assertEquals("slow-topic", config.resolveProcessingTopic("scan.png", 120_000L));
        assertEquals("slow-topic", config.resolveProcessingTopic("huge-log.txt", 8L * 1024 * 1024));
    }

    @Test
    void parseServiceEnforcesSemaphoreBackpressureAndReleasesPermitsCleanly() throws Exception {
        ChunkingProperties props = new ChunkingProperties();
        ParseService parseService = new ParseService(new DocumentChunker(props));
        DocumentVectorRepository repo = mock(DocumentVectorRepository.class);
        EntityManager em = mock(EntityManager.class);
        UsageQuotaService quotaService = mock(UsageQuotaService.class);

        when(repo.existsByFileMd5AndUserIdNot(anyString(), anyString())).thenReturn(false);
        when(repo.save(any())).thenAnswer(inv -> {
            var vec = (com.yizhaoqi.smartpai.model.DocumentVector) inv.getArgument(0);
            vec.setVectorId(1L);
            return vec;
        });

        ReflectionTestUtils.setField(parseService, "documentVectorRepository", repo);
        ReflectionTestUtils.setField(parseService, "entityManager", em);
        ReflectionTestUtils.setField(parseService, "usageQuotaService", quotaService);
        ReflectionTestUtils.setField(parseService, "bufferSize", 4096);
        ReflectionTestUtils.setField(parseService, "maxMemoryThreshold", 0.99);
        ReflectionTestUtils.setField(parseService, "maxConcurrentParses", 1);
        ReflectionTestUtils.setField(parseService, "acquireTimeoutSeconds", 1L);

        CountDownLatch holderEntered = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);

        InputStream blockingStream = new InputStream() {
            private boolean waited = false;
            private final ByteArrayInputStream delegate = new ByteArrayInputStream(
                    "# 标题\n\n这是一段用于验证并发信号量背压保护的测试正文内容，长度超过最小切块阈值。".repeat(4)
                            .getBytes(StandardCharsets.UTF_8));

            @Override
            public int read() throws IOException {
                awaitOnce();
                return delegate.read();
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                awaitOnce();
                return delegate.read(b, off, len);
            }

            private void awaitOnce() {
                if (!waited) {
                    waited = true;
                    holderEntered.countDown();
                    try {
                        releaseHolder.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        };

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> firstTask = executor.submit(() -> {
                try {
                    parseService.parseAndSave("md5-first", blockingStream, "1", "default", true, "doc1.md");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            assertTrue(holderEntered.await(2, TimeUnit.SECONDS));

            // 第二个并发任务在许可耗尽且超时的情况下应触发平滑背压异常，供 Kafka 退避重试
            RuntimeException backpressureEx = assertThrows(RuntimeException.class, () ->
                    parseService.parseAndSave(
                            "md5-second",
                            new ByteArrayInputStream("测试正文".getBytes(StandardCharsets.UTF_8)),
                            "1", "default", true, "doc2.txt"
                    ));
            assertTrue(backpressureEx.getMessage().contains("背压保护"));

            // 释放第一个任务后，信号量许可正常归还，后续任务立刻成功执行
            releaseHolder.countDown();
            firstTask.get(3, TimeUnit.SECONDS);

            parseService.parseAndSave(
                    "md5-third",
                    new ByteArrayInputStream(("# 恢复正常\n\n" + "正常入库内容验证。".repeat(15)).getBytes(StandardCharsets.UTF_8)),
                    "1", "default", true, "doc3.md"
            );
        } finally {
            releaseHolder.countDown();
            executor.shutdownNow();
        }
    }
}
