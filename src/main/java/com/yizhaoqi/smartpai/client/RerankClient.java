package com.yizhaoqi.smartpai.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.config.WebClientConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Cross-Encoder 交叉编码器精排客户端：
 * 1. 默认无缝对接阿里云百炼 DashScope gte-rerank-v2（可直接复用 EMBEDDING_API_KEY）；
 * 2. 同时支持标准 /rerank 协议（本地开源 bge-reranker-v2-m3、Qwen3-Reranker、TEI、vLLM、Cohere、Jina）；
 * 3. 内置严格毫秒级超时与无感自动降级，任何配置缺失或上游抖动立即返回 Optional.empty() 回退动态 RRF。
 */
@Component
public class RerankClient {

    private static final Logger logger = LoggerFactory.getLogger(RerankClient.class);

    private final ObjectMapper objectMapper;
    private final WebClientConfig.AiWebClientPool webClientPool;
    private final boolean enabled;
    private final String apiStyle;
    private final String apiUrl;
    private final String apiKey;
    private final String model;
    private final long timeoutMillis;

    @Autowired
    public RerankClient(
            ObjectMapper objectMapper,
            @Autowired(required = false) WebClientConfig.AiWebClientPool webClientPool,
            @Value("${rerank.enabled:true}") boolean enabled,
            @Value("${rerank.api-style:auto}") String apiStyle,
            @Value("${rerank.url:https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank}") String apiUrl,
            @Value("${rerank.key:${embedding.api.key:}}") String apiKey,
            @Value("${rerank.model:gte-rerank-v2}") String model,
            @Value("${rerank.timeout-millis:1800}") long timeoutMillis) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.webClientPool = webClientPool != null ? webClientPool : WebClientConfig.defaultSharedPool();
        this.enabled = enabled;
        this.apiStyle = apiStyle == null ? "auto" : apiStyle.trim().toLowerCase(Locale.ROOT);
        this.apiUrl = apiUrl == null ? "" : apiUrl.trim();
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = (model == null || model.isBlank()) ? "gte-rerank-v2" : model.trim();
        this.timeoutMillis = Math.max(200L, timeoutMillis);
    }

    public boolean isOperational() {
        if (!enabled || apiUrl.isEmpty()) {
            return false;
        }
        if (requiresCloudApiKey() && apiKey.isEmpty()) {
            return false;
        }
        return true;
    }

    /**
     * 对候选文本列表执行 Cross-Encoder 精排。
     *
     * @param query     用户原始查询
     * @param documents 带可读上下文前缀（ConTra）的候选文本列表
     * @param topN      截取前 N 条
     * @return 按相关性得分降序排列的精排项；若未启用或超时/异常，返回 Optional.empty() 触发无感降级
     */
    public Optional<List<RerankScore>> rerank(String query, List<String> documents, int topN) {
        if (!isOperational() || query == null || query.isBlank() || documents == null || documents.isEmpty()) {
            return Optional.empty();
        }
        int effectiveTopN = Math.max(1, Math.min(topN, documents.size()));
        boolean useDashScopeNative = isDashScopeNativeEndpoint();

        Map<String, Object> requestBody = buildRequestBody(query, documents, effectiveTopN, useDashScopeNative);
        Duration timeout = Duration.ofMillis(timeoutMillis);

        try {
            WebClient client = webClientPool.getClient(apiUrl, apiKey, timeout.plusMillis(300));
            String responseJson = client.post()
                    .bodyValue(requestBody)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block(timeout);

            if (responseJson == null || responseJson.isBlank()) {
                return Optional.empty();
            }
            List<RerankScore> parsed = parseResponse(responseJson, documents.size());
            if (parsed.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(parsed.size() > effectiveTopN ? parsed.subList(0, effectiveTopN) : parsed);
        } catch (Exception e) {
            logger.warn("Cross-Encoder 重排调用超时或异常，已无感降级为动态加权 RRF 结果: model={}, error={}",
                    model, e.getMessage());
            return Optional.empty();
        }
    }

    public Map<String, Object> buildRequestBody(String query, List<String> documents, int topN, boolean dashScopeNative) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("model", model);
        if (dashScopeNative) {
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("query", query);
            input.put("documents", documents);
            root.put("input", input);

            Map<String, Object> parameters = new LinkedHashMap<>();
            parameters.put("top_n", topN);
            parameters.put("return_documents", false);
            root.put("parameters", parameters);
        } else {
            root.put("query", query);
            root.put("documents", documents);
            root.put("top_n", topN);
            root.put("return_documents", false);
        }
        return root;
    }

    public List<RerankScore> parseResponse(String responseJson, int candidateCount) throws Exception {
        JsonNode root = objectMapper.readTree(responseJson);
        JsonNode resultsNode = root.path("output").path("results");
        if (!resultsNode.isArray()) {
            resultsNode = root.path("results");
        }
        if (!resultsNode.isArray()) {
            resultsNode = root.path("data");
        }
        if (!resultsNode.isArray()) {
            return List.of();
        }

        List<RerankScore> scores = new ArrayList<>();
        for (JsonNode item : resultsNode) {
            int idx = item.path("index").asInt(-1);
            if (idx < 0 || idx >= candidateCount) {
                continue;
            }
            double score = item.has("relevance_score")
                    ? item.path("relevance_score").asDouble(0.0d)
                    : item.path("score").asDouble(0.0d);
            scores.add(new RerankScore(idx, score));
        }
        scores.sort(Comparator.comparingDouble(RerankScore::relevanceScore).reversed());
        return scores;
    }

    private boolean isDashScopeNativeEndpoint() {
        if ("dashscope".equals(apiStyle)) {
            return true;
        }
        if ("standard".equals(apiStyle) || "cohere".equals(apiStyle) || "openai".equals(apiStyle)) {
            return false;
        }
        return apiUrl.contains("dashscope.aliyuncs.com") && apiUrl.contains("text-rerank");
    }

    private boolean requiresCloudApiKey() {
        return apiUrl.contains("dashscope.aliyuncs.com")
                || apiUrl.contains("api.cohere.")
                || apiUrl.contains("api.jina.ai");
    }

    public record RerankScore(int index, double relevanceScore) {
    }
}
