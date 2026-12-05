package com.hai.aiknowledgebase.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hai.aiknowledgebase.entity.KnowledgeDocumentChunk;
import com.hai.aiknowledgebase.entity.TokenUsageLog;
import com.hai.aiknowledgebase.model.ChatModelProvider;
import com.hai.aiknowledgebase.model.ModelBizType;
import com.hai.aiknowledgebase.model.ModelProfile;
import com.hai.aiknowledgebase.model.ModelProviderType;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.TokenCountEstimator;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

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

    /**
     * 评测生成系统提示词默认值（DB 未配置 eval.gen.system 时兜底）。
     *
     * <p>相比最初的"只输出 JSON 数组，不要任何解释"，这里显式给出 schema 与反例：
     * 模型在无 schema、无示例时容易输出对象数组 {@code [{"question":"..."}]}
     * 或被 ```json 代码块包裹，仅靠一句"不要解释"约束不住。</p>
     */
    private static final String DEFAULT_SYSTEM_PROMPT = """
            你是一个评测数据集生成助手。
            输出要求（严格遵守）：
            1. 只输出一个 JSON 字符串数组，形如 ["问题1","问题2","问题3"]
            2. 数组的每个元素必须是字符串，禁止输出对象
            3. 禁止输出 json 代码块标记，禁止任何解释、前后缀、标题
            4. 如果无法生成，输出空数组 []

            以下写法均不被接受：
            - {"questions": ["..."]}
            - [{"question": "..."}]
            - 用 json 代码块包裹数组
            """;

    /** 评测生成用户消息模板默认值（占位符 {{count}} / {{content}}） */
    private static final String DEFAULT_USER_TEMPLATE = """
            基于下面这段知识内容，生成 {{count}} 条用户可能会问的自然语言问题。
            要求：
            1. 问题必须可以被这段内容直接回答（不要生成上下文依赖问题，如"它是什么"）；
            2. 每条问题聚焦单一事实，不要包含多项提问；
            3. 用中文，语气模拟真实用户查询（口语化，不要太书面）；
            4. 以 JSON 数组输出，每个元素是问题字符串，不要输出其他解释。

            知识内容：
            {{content}}
            """;

    private final ChatModelProvider chatModelProvider;
    /** Prompt 模板动态读取器：eval.gen.* 支持页面热更 */
    private final PromptValueProvider promptValueProvider;
    /** Token 消耗计量（系统看板数据源） */
    private final TokenUsageRecorder tokenUsageRecorder;
    private final TokenCountEstimator tokenCountEstimator;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 基于一段片段文本生成若干条自然语言问题。
     *
     * @param chunk            片段
     * @param questionsPerChunk 期望生成的问题数（1~3）
     * @param kbId             所属知识库，用于看板按库统计
     * @param refId            回溯标识（此处为评测集 ID）
     * @return 生成的问题列表；模型不可用或解析失败时返回空列表
     */
    public List<String> generateQuestions(KnowledgeDocumentChunk chunk, int questionsPerChunk,
                                          Long kbId, String refId) {
        if (chunk == null || chunk.getText() == null || chunk.getText().isBlank()) {
            return List.of();
        }
        int count = Math.max(1, Math.min(3, questionsPerChunk));

        String systemPrompt = promptValueProvider.getText("eval.gen.system", DEFAULT_SYSTEM_PROMPT);
        String prompt = promptValueProvider.getAndRender("eval.gen.user", DEFAULT_USER_TEMPLATE,
                Map.of("count", String.valueOf(count),
                        "content", chunk.getText()));

        try {
            long start = System.currentTimeMillis();
            ChatResponse response = chatModelProvider.chat().chat(
                    SystemMessage.from(systemPrompt),
                    UserMessage.from(prompt));
            long elapsed = System.currentTimeMillis() - start;

            if (response == null || response.aiMessage() == null) {
                log.warn("生成问答对时模型返回为空: chunkId={}", chunk.getId());
                return List.of();
            }
            String text = response.aiMessage().text();
            recordUsage(response, systemPrompt + "\n" + prompt, text, elapsed, kbId, refId);
            return parseQuestions(text, count);
        } catch (Exception e) {
            log.warn("生成问答对失败: chunkId={}, error={}", chunk.getId(), e.getMessage());
            return List.of();
        }
    }

    /**
     * 记录一次 case 生成调用的 token 消耗（系统看板 bizType=EVAL_GEN）。
     *
     * <p>优先使用模型返回的真实 usage；缺失时按本地分词估算并标记 {@code isEstimated=true}。</p>
     */
    private void recordUsage(ChatResponse response, String prompt, String answer,
                             long latencyMs, Long kbId, String refId) {
        try {
            ModelProfile profile = chatModelProvider.currentProfile(ModelBizType.CHAT);
            TokenUsage usage = response == null ? null : response.tokenUsage();

            int promptTokens;
            int completionTokens;
            int totalTokens;
            boolean estimated;
            if (usage != null && usage.totalTokenCount() != null) {
                promptTokens = usage.inputTokenCount() == null ? 0 : usage.inputTokenCount();
                completionTokens = usage.outputTokenCount() == null ? 0 : usage.outputTokenCount();
                totalTokens = usage.totalTokenCount();
                estimated = false;
            } else {
                promptTokens = tokenCountEstimator.estimateTokenCountInText(prompt);
                completionTokens = tokenCountEstimator.estimateTokenCountInText(answer);
                totalTokens = promptTokens + completionTokens;
                estimated = true;
            }

            String modelName = (response != null && response.modelName() != null)
                    ? response.modelName()
                    : (profile == null ? null : profile.getModelName());

            tokenUsageRecorder.record(TokenUsageLog.builder()
                    .bizType("EVAL_GEN")
                    .provider(profile == null ? "BOOTSTRAP" : profile.getProvider().name())
                    .modelName(modelName)
                    .isCloud(profile == null || profile.getProvider() != ModelProviderType.OLLAMA)
                    .isEstimated(estimated)
                    .promptTokens(promptTokens)
                    .completionTokens(completionTokens)
                    .totalTokens(totalTokens)
                    .latencyMs(latencyMs)
                    .success(true)
                    .refId(refId)
                    .kbId(kbId)
                    .build());

            log.info("Token 计量(EVAL_GEN): prompt={}, completion={}, total={}, estimated={}",
                    promptTokens, completionTokens, totalTokens, estimated);
        } catch (Exception e) {
            log.warn("Token 计量失败(EVAL_GEN): {}", e.getMessage());
        }
    }

    /** 对象元素中可能承载问题文本的字段名（不同模型习惯不同） */
    private static final String[] QUESTION_FIELDS =
            {"question", "q", "text", "content", "query", "title"};

    /**
     * 解析模型输出为问题列表：优先 JSON 数组，失败则按行兜底。
     *
     * <p>Prompt 只是软约束，模型仍可能输出代码块包裹、对象数组、单引号 JSON 或
     * Markdown 列表，因此这里做多层容错，避免"生成成功但 0 条"的静默失败。</p>
     */
    private List<String> parseQuestions(String raw, int expectedCount) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }

        // 1. 优先：提取配平的 JSON 数组并解析（平衡扫描不会正文引用编号 [1] 干扰）
        String jsonArray = extractJsonArray(raw);
        if (jsonArray != null) {
            List<String> fromJson = parseJsonArrayOrNull(jsonArray);
            // 只要识别出合法 JSON 数组就直接采用（即使为空），不再走行兜底，
            // 避免把"以下是我生成的问题："这类解释文字误当成问题
            if (fromJson != null) {
                return limitAndDedup(fromJson, expectedCount);
            }
        }

        // 2. 兜底：按行分割，兼容 Markdown 有序/无序列表
        return limitAndDedup(parseLines(raw), expectedCount);
    }

    /**
     * 从任意文本中提取第一个"配平"的 JSON 数组子串。
     *
     * <p>相比 {@code indexOf('[') + lastIndexOf(']')}，逐字符平衡扫描能避免被
     * 正文中的引用编号（如 [1]、[2]）干扰导致截取错位。字符串内的括号不计入深度。</p>
     *
     * @return 数组子串；未找到配平数组时返回 null
     */
    private String extractJsonArray(String raw) {
        int searchFrom = 0;
        while (true) {
            int start = raw.indexOf('[', searchFrom);
            if (start < 0) {
                return null;
            }
            int depth = 0;
            boolean inString = false;
            char quote = 0;
            boolean escaped = false;
            for (int i = start; i < raw.length(); i++) {
                char c = raw.charAt(i);
                if (escaped) {
                    escaped = false;
                    continue;
                }
                if (c == '\\') {
                    escaped = true;
                    continue;
                }
                if (inString) {
                    if (c == quote) {
                        inString = false;
                    }
                    continue;
                }
                if (c == '"' || c == '\'') {
                    inString = true;
                    quote = c;
                } else if (c == '[') {
                    depth++;
                } else if (c == ']') {
                    depth--;
                    if (depth == 0) {
                        String candidate = raw.substring(start, i + 1);
                        // 问题数组必然包含字符串引号；不含引号的 [1]、[2] 之类是正文引用编号，
                        // 跳过并继续寻找下一个 '['，避免误截断
                        if (candidate.indexOf('"') >= 0 || candidate.indexOf('\'') >= 0) {
                            return candidate;
                        }
                        break;
                    }
                }
            }
            // 本段未配平，从下一个 '[' 重新尝试
            searchFrom = start + 1;
        }
    }

    /**
     * 解析 JSON 数组为问题列表。
     *
     * @return 解析成功返回列表（可能为空）；不是合法 JSON 数组时返回 null
     */
    private List<String> parseJsonArrayOrNull(String json) {
        JsonNode root = tryParseArray(json);
        if (root == null) {
            // 单引号兼容：模型偶尔输出 ['a','b'] 这种非标准 JSON
            root = tryParseArray(json.replace('\'', '"'));
        }
        if (root == null) {
            return null;
        }
        List<String> result = new ArrayList<>();
        for (JsonNode node : root) {
            String q = extractQuestionText(node);
            if (q != null) {
                result.add(q);
            }
        }
        return result;
    }

    private JsonNode tryParseArray(String text) {
        try {
            JsonNode node = objectMapper.readTree(text);
            return node != null && node.isArray() ? node : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 从数组元素中提取问题文本，兼容两种常见输出：
     * 字符串元素 {@code "问题"}、对象元素 {@code {"question":"问题"}}。
     *
     * @return 有效问题文本；元素不含有效问题时返回 null
     */
    private String extractQuestionText(JsonNode node) {
        if (node == null) {
            return null;
        }
        if (node.isTextual()) {
            String q = node.asText().strip();
            return isValidQuestion(q) ? q : null;
        }
        if (node.isObject()) {
            for (String field : QUESTION_FIELDS) {
                JsonNode v = node.get(field);
                if (v != null && v.isTextual()) {
                    String q = v.asText().strip();
                    if (isValidQuestion(q)) {
                        return q;
                    }
                }
            }
        }
        return null;
    }

    /**
     * 问题有效性校验。
     *
     * <p>只拦截明显的脏数据：空串、超短碎片、超长段落（模型改口成"回答"而非"问题"的
     * 典型特征）、含换行的多行文本。不做严格问句判定 —— 陈述式问题在评测集里同样合法。</p>
     */
    private boolean isValidQuestion(String q) {
        if (q == null) {
            return false;
        }
        String t = q.strip();
        return t.length() >= 4 && t.length() <= 200 && t.indexOf('\n') < 0;
    }

    /** 按行兜底解析：兼容 Markdown 有序/无序列表，逐行做有效性校验。 */
    private List<String> parseLines(String raw) {
        List<String> result = new ArrayList<>();
        for (String line : raw.split("\n")) {
            String cleaned = line.strip()
                    // 去掉有序列表前缀：1. / 1、 / 1) / 1]
                    .replaceAll("^\\d+[.、)\\]\\s]+", "")
                    // 去掉无序列表前缀：- / * / •
                    .replaceAll("^[-*•]\\s+", "")
                    .strip();
            // 去掉包裹的引号
            cleaned = cleaned.replaceAll("^[\"']+|[\"']+$", "").strip();
            // 排除 JSON 残留碎片（以 [ 或 ] 开头的行，除非本身是问句）
            if ((cleaned.startsWith("[") || cleaned.startsWith("]")) && !cleaned.contains("？")) {
                continue;
            }
            if (isValidQuestion(cleaned)) {
                result.add(cleaned);
            }
        }
        return result;
    }

    /** 去重（保持首次出现顺序）并截断到期望数量。 */
    private List<String> limitAndDedup(List<String> list, int expectedCount) {
        List<String> unique = new ArrayList<>(new java.util.LinkedHashSet<>(list));
        return unique.size() > expectedCount
                ? new ArrayList<>(unique.subList(0, expectedCount))
                : unique;
    }
}
