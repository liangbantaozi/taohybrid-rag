package com.yizhaoqi.smartpai.config;

import io.netty.channel.ChannelOption;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

@Configuration
public class WebClientConfig {

    private static final int MAX_BUFFER_BYTES = 16 * 1024 * 1024;
    private static final int MAX_CACHED_CLIENTS = 32;
    private static final AiWebClientPool SHARED_FALLBACK_POOL = new AiWebClientPool(
            buildConnectionProvider("ai-http-shared", 200, 500, 10),
            10_000
    );

    @Value("${embedding.api.url}")
    private String apiUrl;

    @Value("${embedding.api.key:}")
    private String apiKey;

    @Value("${ai.http.max-connections:200}")
    private int maxConnections;

    @Value("${ai.http.pending-acquire-max:500}")
    private int pendingAcquireMax;

    @Value("${ai.http.pending-acquire-timeout-seconds:10}")
    private int pendingAcquireTimeoutSeconds;

    @Value("${ai.http.connect-timeout-millis:10000}")
    private int connectTimeoutMillis;

    public static AiWebClientPool defaultSharedPool() {
        return SHARED_FALLBACK_POOL;
    }

    private static ConnectionProvider buildConnectionProvider(String name,
                                                              int maxConnections,
                                                              int pendingAcquireMax,
                                                              int pendingAcquireTimeoutSeconds) {
        return ConnectionProvider.builder(name)
                .maxConnections(Math.max(16, maxConnections))
                .pendingAcquireMaxCount(Math.max(32, pendingAcquireMax))
                .pendingAcquireTimeout(Duration.ofSeconds(Math.max(1, pendingAcquireTimeoutSeconds)))
                .maxIdleTime(Duration.ofSeconds(30))
                .maxLifeTime(Duration.ofMinutes(5))
                .evictInBackground(Duration.ofSeconds(60))
                .build();
    }

    @Bean(destroyMethod = "dispose")
    public ConnectionProvider aiHttpConnectionProvider() {
        return buildConnectionProvider("ai-http-pool", maxConnections, pendingAcquireMax, pendingAcquireTimeoutSeconds);
    }

    @Bean
    public AiWebClientPool aiWebClientPool(ConnectionProvider aiHttpConnectionProvider) {
        return new AiWebClientPool(aiHttpConnectionProvider, connectTimeoutMillis);
    }

    @Bean
    public WebClient embeddingWebClient(AiWebClientPool aiWebClientPool) {
        return aiWebClientPool.getClient(apiUrl, apiKey, Duration.ofSeconds(35));
    }

    /**
     * 共享 AI HTTP 客户端连接池，避免每次 Embedding / LLM / Rerank 请求重复创建底层 Netty 连接池。
     */
    public static class AiWebClientPool {
        private final ConnectionProvider connectionProvider;
        private final int connectTimeoutMillis;
        private final ExchangeStrategies exchangeStrategies;
        private final ConcurrentHashMap<ClientCacheKey, WebClient> clients = new ConcurrentHashMap<>();

        public AiWebClientPool(ConnectionProvider connectionProvider, int connectTimeoutMillis) {
            this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider must not be null");
            this.connectTimeoutMillis = Math.max(1_000, connectTimeoutMillis);
            this.exchangeStrategies = ExchangeStrategies.builder()
                    .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(MAX_BUFFER_BYTES))
                    .build();
        }

        public WebClient getClient(String baseUrl, String apiKey, Duration responseTimeout) {
            String normalizedUrl = baseUrl == null ? "" : baseUrl.trim();
            String normalizedKey = apiKey == null ? "" : apiKey.trim();
            long timeoutMs = responseTimeout == null ? 90_000L : Math.max(1_000L, responseTimeout.toMillis());
            String keyFingerprint = normalizedKey.isEmpty() ? "anon" : DigestUtils.sha256Hex(normalizedKey);
            ClientCacheKey cacheKey = new ClientCacheKey(normalizedUrl, keyFingerprint, timeoutMs);

            WebClient existing = clients.get(cacheKey);
            if (existing != null) {
                return existing;
            }
            if (clients.size() >= MAX_CACHED_CLIENTS) {
                clients.clear();
            }
            return clients.computeIfAbsent(cacheKey, ignored -> createWebClient(normalizedUrl, normalizedKey, timeoutMs));
        }

        public int cachedClientCount() {
            return clients.size();
        }

        private WebClient createWebClient(String baseUrl, String apiKey, long responseTimeoutMs) {
            HttpClient httpClient = HttpClient.create(connectionProvider)
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMillis)
                    .responseTimeout(Duration.ofMillis(responseTimeoutMs));

            WebClient.Builder builder = WebClient.builder()
                    .baseUrl(baseUrl)
                    .clientConnector(new ReactorClientHttpConnector(httpClient))
                    .exchangeStrategies(exchangeStrategies)
                    .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);

            if (!apiKey.isEmpty()) {
                builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey);
            }
            return builder.build();
        }

        private record ClientCacheKey(String baseUrl, String keyFingerprint, long responseTimeoutMs) {
        }
    }
}
