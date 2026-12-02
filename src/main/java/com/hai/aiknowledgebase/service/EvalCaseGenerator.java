package com.hai.aiknowledgebase.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hai.aiknowledgebase.entity.KnowledgeDocumentChunk;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.model.ChatModelProvider;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 基于文档片段自动生成评测 Case 的问答对生成器。
 *
 * <p>核心思路：拿一个 chunk 的文本喂给 CHAT 模型，让它反向问出
 * "这段内容能回答什么自然语言问题"，输出 JSON 数组以便解析。
 * 这是评测数据集的常见构造方式（Dify / RAGFlow 均有同类能力）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EvalCaseGenerator {

    private final ChatModelProvider chatModelProvider;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 基于一段片段文本生成若干条自然语言问题。
     *
     * @param chunk            片段
     * @param questionsPerChunk 期望生成的问题数（1~3）
     * @return 生成的问题列表；模型不可用或解析失败时返回空列表
     */
    public List<String> generateQuestions(KnowledgeDocumentChunk chunk, int questionsPerChunk) {
        if (chunk == null || chunk.getText() == null || chunk.getText().isBlank()) {
            return List.of();
        }
        int count = Math.max(1, Math.min(3, questionsPerChunk));

        String prompt = """
                基于下面这段知识内容，生成 %d 条用户可能会问的自然语言问题。
                要求：
                1. 问题必须可以被这段内容直接回答（不要生成上下文依赖问题，如"它是什么"）；
                2. 每条问题聚焦单一事实，不要包含多项提问；
                3. 用中文，语气模拟真实用户查询（口语化，不要太书面）；
                4. 以 JSON 数组输出，每个元素是问题字符串，不要输出其他解释。

                知识内容：
                %s
                """.formatted(count, chunk.getText());

        try {
            ChatResponse response = chatModelProvider.chat().chat(
                    SystemMessage.from("你是一个评测数据集生成助手。只输出 JSON 数组，不要任何解释。"),
                    UserMessage.from(prompt));

            if (response == null || response.aiMessage() == null) {
                log.warn("生成问答对时模型返回为空: chunkId={}", chunk.getId());
                return List.of();
            }
            String text = response.aiMessage().text();
            return parseQuestions(text, count);
        } catch (Exception e) {
            log.warn("生成问答对失败: chunkId={}, error={}", chunk.getId(), e.getMessage());
            return List.of();
        }
    }

    /** 尝试解析模型输出为 JSON 数组，解析失败则退化为单行分割。 */
    private List<String> parseQuestions(String raw, int expectedCount) {
        if (raw == null) return List.of();
        // 去掉可能的 ```json ... ``` 代码块包裹
        String cleaned = raw.strip();
        int start = cleaned.indexOf('[');
        int end = cleaned.lastIndexOf(']');
        if (start >= 0 && end > start) {
            cleaned = cleaned.substring(start, end + 1);
        }

        try {
            JsonNode root = objectMapper.readTree(cleaned);
            if (root.isArray()) {
                List<String> result = new ArrayList<>();
                for (JsonNode n : root) {
                    String q = n.asText(null);
                    if (q != null && !q.isBlank()) {
                        result.add(q.trim());
                    }
                }
                return result;
            }
        } catch (Exception ignored) {
            // 不是合法 JSON，继续下面的 fallback
        }

        // Fallback：按行分割，取非空行
        List<String> lines = new ArrayList<>();
        for (String line : raw.split("\n")) {
            String l = line.replaceAll("^\\d+[.、)\\]\\[\\-]\\s*", "").strip();
            if (!l.isBlank()) {
                lines.add(l);
            }
        }
        return lines.size() > expectedCount ? lines.subList(0, expectedCount) : lines;
    }
}
