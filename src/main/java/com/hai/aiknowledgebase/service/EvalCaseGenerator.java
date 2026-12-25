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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 基于文档片段自动生成评测 Case 的问答对生成器。
 *
 * <p>核心思路：拿一个 chunk 的文本喂给 CHAT 模型，让它反向问出
 * "这段内容能回答什么自然语言问题"，并同时给出标准答案。
 * 这是评测数据集的常见构造方式（Dify / RAGFlow 均有同类能力）。</p>
 *
 * <p>输出结构为对象数组而非字符串数组，原因是纯问题数组
 * 无法支撑语义评分（缺标准答案）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EvalCaseGenerator {

    /** 事实型 synthesizer 系统提示词默认值（DB 未配置 eval.gen.system 时兜底）。 */
    private static final String DEFAULT_FACT_SYSTEM_PROMPT = """
            你是一个评测数据集生成助手。
            输出要求（严格遵守）：
            1. 只输出一个 JSON 数组，元素是对象，形如：
            [{"question":"问题","answer":"标准答案"}]
            2. 每个对象必须且只能包含 question、answer 两个字段，值均为字符串，不要输出 type 等额外字段
            3. 只生成单点事实型问题（fact）；步骤流程、对比、多跳、否定型等题型由人工创建，不要生成
            4. answer 为 2~4 个要点，覆盖问题所需的全部关键事实（含关键数字与限定条件），不要扩写无关背景，不得补充外部知识
            5. 禁止输出 json 代码块标记，禁止任何解释、前后缀、标题
            6. 如果无法生成，输出空数组 []

            以下写法均不被接受：
            - ["问题1","问题2"]（字符串数组，缺少答案）
            - {"cases":[...]}（外层再包一层对象）
            - 用 json 代码块包裹数组
            """;

    /** 事实型 synthesizer 用户消息模板默认值（占位符 {{count}} / {{content}}） */
    private static final String DEFAULT_FACT_USER_TEMPLATE = """
            基于下面这段知识内容，生成 {{count}} 条用户可能会问的自然语言问题，并给出标准答案。

            出题要求：
            1. 问题必须能被这段内容直接回答，禁止使用"它/该/这个/上述"等依赖上下文的指代；
            2. 每条问题聚焦单一事实，不要包含多项提问；
            3. 用中文，模拟真实用户提问语气，口语化，不要照抄原文句式；
            4. 【严禁关键词复述】不得直接使用原文中的连续短语（尤其禁止出现与原文连续重合 8 个字以上的片段）、
               版本号或具体数字；请用同义改写、上位概念或"是什么/为什么/怎么做"的方式提问，
               把原文术语留给答案，而不是写进问题；
            5. answer 写 2~4 个要点，覆盖知识内容中回答该问题所需的全部关键事实（含数字与限定条件），不要扩写无关背景；
            6. 只生成单点事实型问题（fact），不要生成流程、对比、多跳或否定型题目。

            知识内容：
            {{content}}
            """;

    /** 问题草稿提示词：只要问题，不带答案，供用户在编辑框里二次加工 */
    private static final String DEFAULT_QUERY_SYSTEM_PROMPT = """
            你是评测数据集出题助手。请只依据【知识内容】反向生成 1 条用户可能会问的中文问题。

            ## 规则
            1. 问题必须能被知识内容直接回答
            2. 禁止使用"它/该/这个/上述"等依赖上下文的指代
            3. 聚焦单一事实，不要包含多项提问
            4. 【严禁关键词复述】不得直接使用原文中的连续短语（尤其禁止出现与原文连续重合 8 个字以上的片段）；
               请用同义改写、上位概念或"是什么/为什么/怎么做"的方式提问
            5. 只输出问题本身一行文本，不要输出答案、解释、编号、引号或 Markdown 标记
            6. 若知识内容不足以出题，输出空字符串
            """;

    private static final String DEFAULT_QUERY_USER_TEMPLATE = """
            知识内容：
            {{content}}
            """;

    /** 出题草稿送入模型的上下文上限（字符），避免超长导致模型忽略证据 */
    private static final int QUERY_DRAFT_MAX_CHARS = 6000;

    /** 自动生成的一条评测 Case：问题 + 标准答案 */
    public record GeneratedCase(String question, String answer) {
    }

    private final ChatModelProvider chatModelProvider;
    /** Prompt 模板动态读取器：eval.gen.* 支持页面热更 */
    private final PromptValueProvider promptValueProvider;
    /** Token 消耗计量（系统看板数据源） */
    private final TokenUsageRecorder tokenUsageRecorder;
    private final TokenCountEstimator tokenCountEstimator;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 按片段生成若干条事实型评测 Case。
     *
     * @param chunk         片段
     * @param casesPerChunk 期望生成的 Case 数（1~3）
     * @param kbId          所属知识库，用于看板按库统计
     * @param refId         回溯标识（此处为评测集 ID）
     * @return 生成的 Case 列表；模型不可用或解析失败时返回空列表
     */
    public List<GeneratedCase> generateCases(KnowledgeDocumentChunk chunk, int casesPerChunk,
                                             Long kbId, String refId) {
        if (chunk == null || chunk.getText() == null || chunk.getText().isBlank()) {
            return List.of();
        }
        int count = Math.max(1, Math.min(3, casesPerChunk));
        Map<String, String> vars = Map.of("count", String.valueOf(count), "content", chunk.getText());

        // eval.gen.* 已纳管：fact.* 覆写层已移除，直接读统一 key，避免出现界面上看不到的隐藏配置
        String systemPrompt = promptValueProvider.getText("eval.gen.system", DEFAULT_FACT_SYSTEM_PROMPT);
        String prompt = promptValueProvider.getAndRender("eval.gen.user", DEFAULT_FACT_USER_TEMPLATE, vars);

        try {
            long start = System.currentTimeMillis();
            ChatResponse response = chatModelProvider.chat().chat(
                    SystemMessage.from(systemPrompt),
                    UserMessage.from(prompt));
            long elapsed = System.currentTimeMillis() - start;

            if (response == null || response.aiMessage() == null) {
                log.warn("生成评测 Case 时模型返回为空: chunkId={}", chunk.getId());
                return List.of();
            }
            String text = response.aiMessage().text();
            recordUsage(response, systemPrompt + "\n" + prompt, text, elapsed, kbId, refId);
            // 缺答案的候选直接丢弃
            return parseCases(text, count).stream()
                    .filter(candidate -> candidate.answer() != null && !candidate.answer().isBlank())
                    .map(candidate -> new GeneratedCase(candidate.question(), candidate.answer()))
                    .toList();
        } catch (Exception e) {
            log.warn("生成评测 Case 失败: chunkId={}, error={}", chunk.getId(), e.getMessage());
            return List.of();
        }
    }

    /**
     * 依据证据切片反推一条评测问题草稿（供 Case 编辑时一键填入）。
     *
     * <p>与自动生成 Case 的区别：只要问题、不要答案，且在提示词里强制
     * "不复述原文连续短语"，避免问题里直接出现答案关键词导致检索过于容易。</p>
     *
     * @param content 证据切片拼接后的文本
     * @param kbId    所属知识库，用于看板按库统计
     * @param refId   回溯标识
     * @return 问题草稿；模型不可用、解析失败或内容不足时返回 null
     */
    public String generateQuestionDraft(String content, Long kbId, String refId) {
        if (content == null || content.isBlank()) {
            return null;
        }
        String trimmed = content.length() > QUERY_DRAFT_MAX_CHARS
                ? content.substring(0, QUERY_DRAFT_MAX_CHARS)
                : content;
        String systemPrompt = promptValueProvider.getText("eval.query.system", DEFAULT_QUERY_SYSTEM_PROMPT);
        String prompt = promptValueProvider.getAndRender("eval.query.user", DEFAULT_QUERY_USER_TEMPLATE,
                Map.of("content", trimmed));

        try {
            long start = System.currentTimeMillis();
            ChatResponse response = chatModelProvider.chat().chat(
                    SystemMessage.from(systemPrompt),
                    UserMessage.from(prompt));
            long elapsed = System.currentTimeMillis() - start;

            if (response == null || response.aiMessage() == null) {
                log.warn("反推评测问题失败：模型返回为空");
                return null;
            }
            String text = response.aiMessage().text();
            recordUsage(response, systemPrompt + "\n" + prompt, text, elapsed, kbId, refId);
            List<GeneratedCase> parsed = parseCases(text, 1);
            String question = parsed.isEmpty() ? null : parsed.get(0).question();
            log.info("评测问题草稿生成完成: question={}, 耗时={}ms", question, elapsed);
            return question;
        } catch (Exception e) {
            log.warn("反推评测问题失败: {}", e.getMessage());
            return null;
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

    /** 对象元素中可能承载标准答案的字段名 */
    private static final String[] ANSWER_FIELDS =
            {"answer", "reference", "referenceAnswer", "a"};

    /**
     * 解析模型输出为 Case 列表：优先 JSON 数组，失败则按行兜底。
     *
     * <p>Prompt 只是软约束，模型仍可能输出代码块包裹、字符串数组、单引号 JSON 或
     * Markdown 列表，因此这里做多层容错，避免"生成成功但 0 条"的静默失败。</p>
     */
    private List<GeneratedCase> parseCases(String raw, int expectedCount) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }

        // 1. 优先：提取配平的 JSON 数组并解析（平衡扫描不会被正文引用编号 [1] 干扰）
        String jsonArray = extractJsonArray(raw);
        if (jsonArray != null) {
            List<GeneratedCase> fromJson = parseJsonArrayOrNull(jsonArray);
            // 只要识别出合法 JSON 数组就直接采用（即使为空），不再走行兜底，
            // 避免把"以下是我生成的问题："这类解释文字误当成问题
            if (fromJson != null) {
                return limitAndDedup(fromJson, expectedCount);
            }
        }

        // 2. 兜底：按行分割，兼容 Markdown 有序/无序列表；此时没有标准答案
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
                        // 数组必然包含字符串/对象字面量；不含引号也不含冒号的 [1]、[2] 是正文引用编号，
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
     * 解析 JSON 数组为 Case 列表。
     *
     * @return 解析成功返回列表（可能为空）；不是合法 JSON 数组时返回 null
     */
    private List<GeneratedCase> parseJsonArrayOrNull(String json) {
        JsonNode root = tryParseArray(json);
        if (root == null) {
            // 单引号兼容：模型偶尔输出 ['a','b'] 这种非标准 JSON
            root = tryParseArray(json.replace('\'', '"'));
        }
        if (root == null) {
            return null;
        }
        List<GeneratedCase> result = new ArrayList<>();
        for (JsonNode node : root) {
            String q = extractQuestionText(node);
            if (q == null) {
                continue;
            }
            String answer = extractField(node, ANSWER_FIELDS);
            result.add(new GeneratedCase(q, answer));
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

    /** 从对象元素中取第一个非空文本字段；字符串元素直接返回 null。 */
    private String extractField(JsonNode node, String[] fields) {
        if (node == null || !node.isObject()) {
            return null;
        }
        for (String field : fields) {
            JsonNode v = node.get(field);
            if (v != null && v.isTextual() && !v.asText().isBlank()) {
                return v.asText().strip();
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
    private List<GeneratedCase> parseLines(String raw) {
        List<GeneratedCase> result = new ArrayList<>();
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
                result.add(new GeneratedCase(cleaned, null));
            }
        }
        return result;
    }

    /** 按问题文本去重（保持首次出现顺序）并截断到期望数量。 */
    private List<GeneratedCase> limitAndDedup(List<GeneratedCase> list, int expectedCount) {
        Map<String, GeneratedCase> unique = new LinkedHashMap<>();
        for (GeneratedCase item : list) {
            unique.putIfAbsent(item.question(), item);
        }
        List<GeneratedCase> values = new ArrayList<>(unique.values());
        return values.size() > expectedCount
                ? new ArrayList<>(values.subList(0, expectedCount))
                : values;
    }
}
