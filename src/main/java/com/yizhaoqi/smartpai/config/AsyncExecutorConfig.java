package com.yizhaoqi.smartpai.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;

@Configuration
public class AsyncExecutorConfig {

    @Bean(name = "chatMonitorExecutor")
    public ThreadPoolTaskExecutor chatMonitorExecutor(
            @Value("${chat.executor.orchestrator.core-size:16}") int coreSize,
            @Value("${chat.executor.orchestrator.max-size:64}") int maxSize,
            @Value("${chat.executor.orchestrator.queue-capacity:500}") int queueCapacity) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("chat-orchestrator-");
        executor.setCorePoolSize(Math.max(4, coreSize));
        executor.setMaxPoolSize(Math.max(coreSize, maxSize));
        executor.setQueueCapacity(Math.max(64, queueCapacity));
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setAwaitTerminationSeconds(15);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.initialize();
        return executor;
    }

    /**
     * 专供检索（ES 双路并行）、工具调用与对话落库的阻塞 I/O 隔离线程池，避免阻塞 Reactor Netty 事件线程。
     */
    @Bean(name = "ragIoExecutor")
    public ThreadPoolTaskExecutor ragIoExecutor(
            @Value("${chat.executor.rag-io.core-size:16}") int coreSize,
            @Value("${chat.executor.rag-io.max-size:64}") int maxSize,
            @Value("${chat.executor.rag-io.queue-capacity:500}") int queueCapacity) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("rag-io-");
        executor.setCorePoolSize(Math.max(8, coreSize));
        executor.setMaxPoolSize(Math.max(coreSize, maxSize));
        executor.setQueueCapacity(Math.max(64, queueCapacity));
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setAwaitTerminationSeconds(15);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.initialize();
        return executor;
    }

    /**
     * 非阻塞流式生成超时定时器，避免为等待超时而占用业务工作线程。
     */
    @Bean(name = "chatTimeoutScheduler", destroyMethod = "shutdown")
    public ScheduledExecutorService chatTimeoutScheduler() {
        return Executors.newScheduledThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "chat-timeout-scheduler");
            thread.setDaemon(true);
            return thread;
        });
    }
}
