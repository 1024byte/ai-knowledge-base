package com.hai.aiknowledgebase.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hai.aiknowledgebase.entity.TokenUsageLog;
import com.hai.aiknowledgebase.service.ParamValueProvider;
import com.hai.aiknowledgebase.service.TokenUsageRecorder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 阿里云 DashScope 原生 Rerank 客户端。
 *
 * <p>调用 {@code text-rerank} 接口（默认模型 {@code gte-rerank-v2}）。
 * 失败时抛出异常，由 {@link RerankProvider} 决定是否回退本地 ONNX。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DashScopeReranker {

    private static final String DEFAULT_ENDPOINT =
            "https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank";
    private static final String DEFAULT_MODEL = "gte-rerank-v2";
    private static final int DEFAULT_TIMEOUT_MS = 15000;
    private static final int DEFAULT_DOC_MAX_CHARS = 256;
    /** OpenAI 风格多模态重排接口（/rerank/multimodal）的单请求文档上限 */
    private static final int MULTIMODAL_MAX_DOCS = 25;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final ParamValueProvider paramValueProvider;
    private final TokenUsageRecorder tokenUsageRecorder;

    /**
     * 调用云端精排。
     *
     * @param profile 运行时配置（需含 apiKey / baseUrl / modelName）
     * @param query   查询
     * @param docs    候选文档
     * @return 按分数降序的结果
     */
    public List<RerankResult> rerank(ModelProfile profile, String query, List<String> docs) throws Exception {
        if (!profile.hasApiKey()) {
            throw new IllegalStateException("DashScope Rerank 未配置 API Key");
        }
        if (docs == null || docs.isEmpty()) {
            return List.of();
        }
        String endpoint = resolveEndpoint(profile.getBaseUrl());
        String model = isBlank(profile.getModelName()) ? DEFAULT_MODEL : profile.getModelName();
        boolean openAiStyle = isOpenAiStyle(endpoint);

        // 云端精排按 token 计费，送入前按 rerank.docMaxChars 截断单条文本（与本地 ONNX 口径一致）
        int docMaxChars = paramValueProvider.getInt("rerank.docMaxChars", DEFAULT_DOC_MAX_CHARS);
        int payloadSize = openAiStyle ? Math.min(docs.size(), MULTIMODAL_MAX_DOCS) : docs.size();
        if (payloadSize < docs.size()) {
            log.warn("多模态重排接口单请求上限 {} 条，已截断: {} -> {}",
                    MULTIMODAL_MAX_DOCS, docs.size(), payloadSize);
        }
        List<String> payloadDocs = new ArrayList<>(payloadSize);
        for (int i = 0; i < payloadSize; i++) {
            payloadDocs.add(truncate(docs.get(i), docMaxChars));
        }

        Map<String, Object> body;
        if (!openAiStyle) {
            body = buildNativeBody(model, query, payloadDocs);
        } else if (isMultimodalEndpoint(endpoint)) {
            body = buildOpenAiStyleBody(model, query, payloadDocs);
        } else {
            // moark /v1/rerank 等句子重排接口：query 为字符串、documents 为字符串数组
            body = buildCohereStyleBody(model, query, payloadDocs);
        }

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofMillis(profile.getTimeoutMs() != null && profile.getTimeoutMs() > 0
                        ? profile.getTimeoutMs() : DEFAULT_TIMEOUT_MS))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + profile.getApiKey())
                .POST(HttpRequest.BodyPublishers.ofString(
                        objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();

        long start = System.currentTimeMillis();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        long cost = System.currentTimeMillis() - start;

        if (response.statusCode() != 200) {
            String apiKey = profile.getApiKey();
            log.warn("DashScope Rerank 调用失败: status={}, endpoint={}, model={}, key(len={}, hasQuote={}, hasWhitespace={}), docs={}, body={}",
                    response.statusCode(), endpoint, model,
                    apiKey == null ? 0 : apiKey.length(),
                    apiKey != null && apiKey.indexOf('"') >= 0,
                    apiKey != null && !apiKey.equals(apiKey.trim()),
                    docs.size(), abbreviate(response.body()));
            throw new IllegalStateException("DashScope Rerank 调用失败: HTTP " + response.statusCode()
                    + ", body=" + abbreviate(response.body()));
        }
        JsonNode root = objectMapper.readTree(response.body());
        int totalTokens = root.path("usage").path("total_tokens").asInt(-1);
        log.info("云端 Rerank 完成: style={}, model={}, docs={}, docMaxChars={}, totalTokens={}, cost={}ms",
                openAiStyle ? "openai" : "dashscope", model, payloadDocs.size(), docMaxChars, totalTokens, cost);
        recordUsage(profile, model, payloadDocs, totalTokens, cost);
        return openAiStyle ? parseOpenAiStyle(root, docs, payloadDocs.size()) : parseResults(root, docs);
    }

    /** DashScope 原生 text-rerank 请求体。 */
    private Map<String, Object> buildNativeBody(String model, String query, List<String> payloadDocs) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("query", query);
        input.put("documents", payloadDocs);
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("return_documents", false);
        parameters.put("top_n", payloadDocs.size());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("input", input);
        body.put("parameters", parameters);
        return body;
    }

    /**
     * OpenAI 风格重排请求体：{@code query} 与 {@code documents} 均为对象结构，
     * {@code return_documents} 位于顶层，且没有 {@code parameters} / {@code top_n}。
     */
    private Map<String, Object> buildOpenAiStyleBody(String model, String query, List<String> payloadDocs) {
        Map<String, Object> queryPayload = new LinkedHashMap<>();
        queryPayload.put("text", query == null ? "" : query);
        List<Map<String, Object>> documentsPayload = new ArrayList<>(payloadDocs.size());
        for (String doc : payloadDocs) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("text", doc == null ? "" : doc);
            documentsPayload.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("query", queryPayload);
        body.put("documents", documentsPayload);
        body.put("return_documents", false);
        return body;
    }

    /**
     * Cohere / 句子重排风格请求体（如 moark {@code /v1/rerank}）：
     * {@code query} 为纯字符串、{@code documents} 为字符串数组，{@code top_n} 位于顶层。
     */
    private Map<String, Object> buildCohereStyleBody(String model, String query, List<String> payloadDocs) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("query", query == null ? "" : query);
        body.put("documents", payloadDocs);
        body.put("top_n", payloadDocs.size());
        return body;
    }

    /** 是否为多模态重排接口（/rerank/multimodal）：其 query/documents 需包装为 {text} 对象。 */
    private boolean isMultimodalEndpoint(String endpoint) {
        return endpoint.contains("multimodal");
    }

    /**
     * 记录精排 token 消耗。
     *
     * <p>阿里云正常返回 {@code usage.total_tokens}；若缺失则按字符数估算（约 1.5 token/汉字），
     * 并标记 {@code isEstimated=true}，避免看板把估算值当成账单值。</p>
     */
    private void recordUsage(ModelProfile profile, String model, List<String> payloadDocs,
                             int totalTokens, long cost) {
        int tokens = totalTokens;
        boolean estimated = false;
        if (tokens < 0) {
            int chars = payloadDocs.stream().mapToInt(d -> d == null ? 0 : d.length()).sum();
            tokens = (int) Math.ceil(chars / 1.5);
            estimated = true;
        }
        tokenUsageRecorder.record(TokenUsageLog.builder()
                .bizType("RERANK")
                .provider(profile.getProvider() == null ? "DASHSCOPE" : profile.getProvider().name())
                .modelName(model)
                .isCloud(true)
                .isEstimated(estimated)
                .promptTokens(tokens)
                .completionTokens(0)
                .totalTokens(tokens)
                .latencyMs(cost)
                .success(true)
                .build());
    }

    private List<RerankResult> parseResults(JsonNode root, List<String> docs) {
        JsonNode results = root.path("output").path("results");
        List<RerankResult> reranked = new ArrayList<>();
        for (JsonNode node : results) {
            int index = node.path("index").asInt(-1);
            if (index < 0 || index >= docs.size()) {
                continue;
            }
            double score = node.path("relevance_score").asDouble(0.0);
            reranked.add(new RerankResult(index, docs.get(index), score));
        }
        reranked.sort(Comparator.comparingDouble(RerankResult::getScore).reversed());
        return reranked;
    }

    /**
     * 解析 OpenAI 风格重排响应：根级数组 {@code [{index, document, score}]}。
     *
     * <p>部分实现的 {@code index} 从 1 开始（接口示例中单条文档返回 index=1）。
     * 0 基的合法上限是 {@code sentCount-1}，因此一旦出现等于 {@code sentCount} 的 index
     * 即判定为 1 基并整体左移，避免所有候选错位一位导致精排排序整体失效。</p>
     */
    private List<RerankResult> parseOpenAiStyle(JsonNode root, List<String> docs, int sentCount) {
        JsonNode results = root.isArray() ? root : root.path("results");
        int offset = detectIndexBase(results, sentCount);
        List<RerankResult> reranked = new ArrayList<>();
        for (JsonNode node : results) {
            int index = node.path("index").asInt(-1) - offset;
            if (index < 0 || index >= docs.size()) {
                continue;
            }
            double score = node.has("score")
                    ? node.path("score").asDouble(0.0)
                    : node.path("relevance_score").asDouble(0.0);
            reranked.add(new RerankResult(index, docs.get(index), score));
        }
        reranked.sort(Comparator.comparingDouble(RerankResult::getScore).reversed());
        return reranked;
    }

    /** 探测响应 index 的起始基准：出现等于发送条数的 index 说明是 1 基，需要整体减 1。 */
    private int detectIndexBase(JsonNode results, int sentCount) {
        if (sentCount <= 0) {
            return 0;
        }
        for (JsonNode node : results) {
            if (node.path("index").asInt(-1) >= sentCount) {
                return 1;
            }
        }
        return 0;
    }

    private String resolveEndpoint(String baseUrl) {
        if (isBlank(baseUrl)) {
            return DEFAULT_ENDPOINT;
        }
        String url = baseUrl.trim();
        // baseUrl 已是完整重排路径（原生 /services/rerank 或 OpenAI 风格 /rerank/xxx）时直接使用，
        // 否则会拼成 .../rerank/multimodal/api/v1/services/rerank/... 这种必然 404 的地址
        if (url.contains("/services/rerank") || isOpenAiStyle(url)) {
            return url;
        }
        return url.endsWith("/") ? url + "api/v1/services/rerank/text-rerank/text-rerank"
                : url + "/api/v1/services/rerank/text-rerank/text-rerank";
    }

    /** 是否为 OpenAI 风格独立重排接口（如 /v1/rerank/multimodal），区别于 DashScope 原生 text-rerank 路径。 */
    private boolean isOpenAiStyle(String endpoint) {
        return endpoint.contains("/rerank") && !endpoint.contains("/services/rerank");
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= 300 ? text : text.substring(0, 300) + "...";
    }

    private static boolean isBlank(String v) {
        return v == null || v.isBlank();
    }

    /** 按字符数截断单条文档；maxChars ≤ 0 表示不截断。 */
    private static String truncate(String text, int maxChars) {
        if (text == null || maxChars <= 0 || text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars);
    }
}
