package com.hai.aiknowledgebase.service;

import com.hai.aiknowledgebase.dto.eval.EvalSemanticScoreRequest;
import com.hai.aiknowledgebase.dto.eval.EvalSemanticScoreResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

/** 语义评分侧车 HTTP 客户端；侧车不可用时抛异常，由调用方转为任务失败。 */
@Slf4j
@Component
public class EvalSemanticClient {

    private static final int CONNECT_TIMEOUT_MS = 3000;

    /** 探活：未配置判官密钥或依赖缺失时返回 false。 */
    public boolean ping(String endpoint) {
        try {
            RestTemplate restTemplate = restTemplate(CONNECT_TIMEOUT_MS);
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> body = restTemplate.getForObject(join(endpoint, "health"),
                    java.util.Map.class);
            return body != null && Boolean.TRUE.equals(body.get("ready"));
        } catch (Exception e) {
            log.warn("语义评分服务不可达: endpoint={}, reason={}", endpoint, e.getMessage());
            return false;
        }
    }

    public EvalSemanticScoreResponse score(String endpoint, EvalSemanticScoreRequest request, int timeoutMs) {
        RestTemplate restTemplate = restTemplate(timeoutMs);
        EvalSemanticScoreResponse response = restTemplate.postForObject(
                join(endpoint, "score"), request, EvalSemanticScoreResponse.class);
        if (response == null) {
            throw new IllegalStateException("语义评分服务返回空响应");
        }
        return response;
    }

    private RestTemplate restTemplate(int readTimeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(CONNECT_TIMEOUT_MS);
        factory.setReadTimeout(Math.max(CONNECT_TIMEOUT_MS, readTimeoutMs));
        return new RestTemplate(factory);
    }

    private String join(String endpoint, String path) {
        String base = endpoint == null || endpoint.isBlank() ? "http://127.0.0.1:8100" : endpoint.trim();
        return base.endsWith("/") ? base + path : base + "/" + path;
    }
}
