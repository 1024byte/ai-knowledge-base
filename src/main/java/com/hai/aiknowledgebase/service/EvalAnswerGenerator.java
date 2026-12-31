package com.hai.aiknowledgebase.service;

import com.hai.aiknowledgebase.dto.eval.EvalAnswerSource;
import com.hai.aiknowledgebase.entity.TokenUsageLog;
import com.hai.aiknowledgebase.model.ChatModelProvider;
import com.hai.aiknowledgebase.model.ModelBizType;
import com.hai.aiknowledgebase.model.ModelProfile;
import com.hai.aiknowledgebase.model.ModelProviderType;
import com.hai.aiknowledgebase.retrieve.AutoMergeService;
import com.hai.aiknowledgebase.retrieve.AutoMergeService.PromptUnit;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.TokenCountEstimator;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 评测答案生成器：在检索结果基础上，复用生产链路的父块合并与 Prompt 模板，
 * 调用 LLM 生成答案，产物用于人工评分底稿与外部语义评测。
 *
 * <p>该组件仅用于评测链路，不影响生产问答。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EvalAnswerGenerator {

    private static final String DEFAULT_SYSTEM_PROMPT = """
            你是一个严格基于文档的问答助手。请根据下方【参考资料】回答【问题】。

            ## 核心规则
            1. **仅依据参考资料作答**：每一个结论、数据、事实都必须能在参考资料中找到原文依据
            2. **禁止使用外部知识**：不得引入参考资料中没有的专业知识、常识推断或主观判断
            3. **禁止编造**：参考资料未覆盖的内容一律不写，不要猜测或推理补充；也不要在答案里追加"文档未提及/文档未提供"之类的说明句，直接给出有依据的内容
            4. **必须内联标注引用编号**：参考资料中每个片段都有编号，格式为 [n]（如 [1]、[2]）。你在回答中引用某条事实时，必须在该事实所在句子的末尾标注对应编号，例如："公司年假为 10 天 [3]"。可同时引用多个片段，如 [1][2] 或 [1,2]。
            5. **只允许使用给定编号**：不得编造参考资料中不存在的编号；没有依据的内容不要标注编号。

            ## 回答格式
            - 优先使用分点列举，保持简洁
            - 涉及多模块对比时，按模块分别列出
            - 涉及推理分析时，先列原文事实，再列基于原文的推理（标注"基于原文推理"）
            - **只输出答案本身**：不要写"以下仅基于文档已有信息""文档未提及其他内容"这类免责、补充或元说明，答案以实质内容结束

            ## 排版格式（必须严格遵守 Markdown 语法）
            1. 列表项必须写成「- 内容」，短横线后必须有一个空格；列表块前后各留一个空行
            2. 命令、代码、配置、日志必须使用三反引号代码块包裹并标注语言（如 bash、json、java），不得写成普通行内文字
            3. 段落之间用空行分隔，不要用连续换行或空格拼接内容
            4. 不要输出 HTML 标签，不要用全角符号代替 Markdown 标记

            ## 特殊情况处理
            - 资料中完全没有相关信息 → 回复"根据提供的文档，没有找到相关信息"
            - 资料部分覆盖问题 → 只回答有依据的部分，不要补充"文档未提及xxx方面"
            """;

    private static final String DEFAULT_USER_PROMPT_TEMPLATE = """
            【参考资料】
            {{context}}

            【问题】{{question}}""";

    /** 标准答案草稿提示词：要点式、不加引用编号，避免与模型答案趋同 */
    private static final String DEFAULT_REFERENCE_SYSTEM_PROMPT = """
            你是评测数据集标注助手。请严格依据【证据片段】，为【问题】写出标准答案草稿。

            ## 规则
            1. 只使用证据片段中的事实，不得引入外部知识、常识推断或主观判断
            2. 输出 2~4 句要点式答案，直接回答问题，不解释推理过程
            3. 不要输出引用编号、标题、代码块或 Markdown 标记
            4. 证据片段信息不足时，只写能确认的部分，不要补全或猜测
            5. 保留原文的关键术语、数字与限定条件，避免同义替换导致语义漂移
            """;

    private static final String DEFAULT_REFERENCE_USER_TEMPLATE = """
            【证据片段】
            {{context}}

            【问题】{{question}}""";

    /** 标准答案草稿送入判官的上下文上限（字符），避免超长导致模型忽略证据 */
    private static final int REFERENCE_MAX_CHARS = 6000;

    private final AutoMergeService autoMergeService;
    private final ChatModelProvider chatModelProvider;
    private final PromptValueProvider promptValueProvider;
    private final ParamValueProvider paramValueProvider;
    private final TokenUsageRecorder tokenUsageRecorder;
    private final TokenCountEstimator tokenCountEstimator;

    /**
     * 基于检索片段生成答案。
     *
     * @param query    用户问题
     * @param segments 检索命中的原始子切片（按相关性降序）
     * @param kbId     所属知识库 ID，用于 token 流水按知识库下钻
     * @param refId    回溯标识，写入 token 流水的 ref_id
     * @return 模型答案与 [n] 编号映射；失败时抛出异常由调用方标记 Case 失败
     */
    public GeneratedAnswer generateAnswer(String query, List<TextSegment> segments, Long kbId, String refId) {
        if (query == null || query.isBlank() || segments == null || segments.isEmpty()) {
            return null;
        }
        try {
            // 1. 父块自动合并（与生产链路一致）
            List<PromptUnit> units = autoMergeService.merge(segments);

            // 2. 构建上下文（token 预算与条数上限从参数管理读取）
            int contextBudget = paramValueProvider.getInt("chat.maxContextTokens", 6000);
            int maxChunks = paramValueProvider.getInt("chat.maxContextChunks", 8);
            ContextResult contextResult = buildContextWithinBudget(units, contextBudget, maxChunks);

            // 3. 构建消息并调用 LLM
            String systemPrompt = promptValueProvider.getText("rag.system", DEFAULT_SYSTEM_PROMPT);
            String userPrompt = promptValueProvider.getAndRender("rag.user", DEFAULT_USER_PROMPT_TEMPLATE,
                    Map.of("context", contextResult.context(), "question", query));

            List<ChatMessage> messages = new ArrayList<>();
            messages.add(SystemMessage.from(systemPrompt));
            messages.add(UserMessage.from(userPrompt));

            ChatModel chatModel = chatModelProvider.chat();
            long start = System.currentTimeMillis();
            ChatResponse response = chatModel.chat(messages);
            long elapsed = System.currentTimeMillis() - start;
            String answer = response.aiMessage() == null ? null : response.aiMessage().text();

            recordUsage(response, systemPrompt + "\n" + userPrompt, answer, elapsed, kbId, refId,
                    ModelBizType.CHAT);
            log.info("评测答案生成完成: query={}, segments={}, contextSegments={}, answerLength={}, 耗时={}ms",
                    query, segments.size(), contextResult.usedUnits().size(),
                    answer == null ? 0 : answer.length(), elapsed);
            return new GeneratedAnswer(answer, buildSources(contextResult.usedUnits()));
        } catch (Exception e) {
            // 不吞异常：模型未配置 / 调用失败都必须让评测运行看到失败原因，而不是静默产出空答案
            log.warn("评测答案生成失败: query={}", query, e);
            throw new IllegalStateException("评测答案生成失败: " + e.getMessage(), e);
        }
    }

    /**
     * 复原答案里 [n] 与子切片的对应关系。
     *
     * <p>编号规则与 {@link #buildContextWithinBudget} 完全一致：按实际进入上下文的单元顺序，
     * 每个单元按其子切片数量占用连续编号。父块合并单元的首个子切片继承父块元数据，
     * 因此编号仍落在原始子切片上，与生产问答的引用口径一致。</p>
     */
    private List<EvalAnswerSource> buildSources(List<PromptUnit> usedUnits) {
        List<EvalAnswerSource> sources = new ArrayList<>();
        int index = 1;
        for (PromptUnit unit : usedUnits) {
            for (TextSegment segment : unit.children()) {
                sources.add(EvalAnswerSource.builder()
                        .index(index++)
                        .chunkId(readLong(segment, "chunk_id"))
                        .documentId(readLong(segment, "document_id"))
                        .source(segment.metadata().getString("source"))
                        .build());
            }
        }
        return sources;
    }

    /** 从 metadata 读取 Long 值，兼容 Long / String 两种存储形式，缺失返回 null */
    private Long readLong(TextSegment segment, String key) {
        Object value = segment == null || segment.metadata() == null
                ? null
                : segment.metadata().toMap().get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(value.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 基于证据切片生成标准答案草稿（供评测集 Case 编辑时一键填入）。
     *
     * <p>与答案生成的区别：不注入模型答案、不加引用编号、限定 2~4 句要点，
     * 降低"参考答案与模型答案同源"导致的指标虚高。</p>
     *
     * @param question 评测问题
     * @param segments 证据切片（按标注顺序）
     * @param kbId     知识库 ID，用于 token 流水下钻
     * @param refId    回溯标识
     * @return 草稿文本；失败返回 null
     */
    public String generateReferenceDraft(String question, List<TextSegment> segments, Long kbId, String refId) {
        if (question == null || question.isBlank() || segments == null || segments.isEmpty()) {
            return null;
        }
        try {
            String context = buildReferenceContext(segments);
            if (context.isBlank()) {
                return null;
            }
            String systemPrompt = promptValueProvider.getText("eval.reference.system",
                    DEFAULT_REFERENCE_SYSTEM_PROMPT);
            String userPrompt = promptValueProvider.getAndRender("eval.reference.user",
                    DEFAULT_REFERENCE_USER_TEMPLATE, Map.of("context", context, "question", question));

            List<ChatMessage> messages = new ArrayList<>();
            messages.add(SystemMessage.from(systemPrompt));
            messages.add(UserMessage.from(userPrompt));

            // 优先用独立的标注模型（EVAL），未配置时自动回退对话模型
            ChatModel chatModel = chatModelProvider.evalModel();
            long start = System.currentTimeMillis();
            ChatResponse response = chatModel.chat(messages);
            long elapsed = System.currentTimeMillis() - start;
            String draft = response.aiMessage() == null ? null : response.aiMessage().text();

            recordUsage(response, systemPrompt + "\n" + userPrompt, draft, elapsed, kbId, refId,
                    ModelBizType.EVAL);
            log.info("标准答案草稿生成完成: query={}, segments={}, length={}, 耗时={}ms",
                    question, segments.size(), draft == null ? 0 : draft.length(), elapsed);
            return draft;
        } catch (Exception e) {
            log.warn("标准答案草稿生成失败: query={}", question, e);
            return null;
        }
    }

    /** 按标注顺序拼接证据切片，超过字符上限即截断，避免模型忽略后半段证据。 */
    private String buildReferenceContext(List<TextSegment> segments) {
        StringBuilder builder = new StringBuilder();
        int index = 1;
        for (TextSegment segment : segments) {
            String text = segment == null ? null : segment.text();
            if (text == null || text.isBlank()) {
                continue;
            }
            String block = "[" + index + "] " + text.trim() + "\n\n";
            if (builder.length() + block.length() > REFERENCE_MAX_CHARS) {
                break;
            }
            builder.append(block);
            index++;
        }
        return builder.toString().trim();
    }

    /**
     * 记录一次答案生成调用的 token 消耗（系统看板 bizType=EVAL_GEN）。
     *
     * <p>与评测集自动生成共用同一业务类型，通过 {@code ref_id} 前缀区分
     * （答案生成为 {@code answer:run-{runId}}，Case 生成沿用原标识）。
     * 优先使用模型返回的真实 usage；缺失时按本地分词估算并标记 {@code isEstimated=true}。</p>
     *
     * @param bizType 实际使用的模型槽位：跑批答案固定 CHAT，标准答案草稿为 EVAL（未配置时回退 CHAT）
     */
    private void recordUsage(ChatResponse response, String prompt, String answer,
                             long latencyMs, Long kbId, String refId, ModelBizType bizType) {
        try {
            ModelProfile profile = bizType == ModelBizType.EVAL
                    ? chatModelProvider.evalProfile()
                    : chatModelProvider.currentProfile(bizType);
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
                completionTokens = answer == null ? 0 : tokenCountEstimator.estimateTokenCountInText(answer);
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

            log.info("Token 计量(EVAL_GEN/答案生成): prompt={}, completion={}, total={}, estimated={}",
                    promptTokens, completionTokens, totalTokens, estimated);
        } catch (Exception e) {
            log.warn("Token 计量失败(EVAL_GEN/答案生成): {}", e.getMessage());
        }
    }

    /**
     * 构建 Prompt 上下文：与生产链路保持一致的三明治重排、编号头、token 预算截断。
     *
     * @return 上下文文本与真实进入上下文的单元（顺序即引用编号顺序）
     */
    private ContextResult buildContextWithinBudget(List<PromptUnit> units, int maxTokens, int maxChunks) {
        if (units == null || units.isEmpty()) {
            return new ContextResult("", List.of());
        }
        StringBuilder contextBuilder = new StringBuilder();
        List<PromptUnit> usedUnits = new ArrayList<>();
        int usedTokens = 0;
        int nextIndex = 1;
        String separator = "\n\n";

        List<PromptUnit> pool = units;
        if (maxChunks > 0 && pool.size() > maxChunks) {
            pool = new ArrayList<>(pool.subList(0, maxChunks));
        }
        List<PromptUnit> ordered = sandwichOrder(pool);

        for (PromptUnit unit : ordered) {
            TextSegment promptSegment = unit.promptSegment();
            String text = promptSegment.text();
            int childCount = Math.max(1, unit.children().size());
            String blockHeader = buildBlockHeader(nextIndex, childCount, promptSegment);
            String candidate = blockHeader + text;
            int candidateTokens = estimateTokens(candidate);
            boolean firstBlock = contextBuilder.isEmpty();
            int separatorTokens = firstBlock ? 0 : estimateTokens(separator);

            if (usedTokens + candidateTokens + separatorTokens <= maxTokens) {
                if (!firstBlock) {
                    contextBuilder.append(separator);
                }
                contextBuilder.append(candidate);
                usedTokens += candidateTokens + separatorTokens;
                usedUnits.add(unit);
                nextIndex += childCount;
            } else {
                break;
            }
        }
        return new ContextResult(contextBuilder.toString(), usedUnits);
    }

    private List<PromptUnit> sandwichOrder(List<PromptUnit> units) {
        if (units.size() <= 2) {
            return new ArrayList<>(units);
        }
        List<PromptUnit> result = new ArrayList<>();
        for (int i = 0; i < units.size(); i += 2) {
            result.add(units.get(i));
        }
        int start = units.size() % 2 == 0 ? units.size() - 1 : units.size() - 2;
        for (int i = start; i >= 1; i -= 2) {
            result.add(units.get(i));
        }
        return result;
    }

    private String buildBlockHeader(int startIndex, int childCount, TextSegment promptSegment) {
        StringBuilder header = new StringBuilder();
        for (int i = 0; i < childCount; i++) {
            header.append('[').append(startIndex + i).append(']');
        }
        String source = promptSegment.metadata().getString("source");
        String label = (source == null || source.isBlank()) ? "未知来源" : source;
        return header.append(" 来源：").append(label).append('\n').toString();
    }

    private int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        // 与生产链路保持一致的简易估算：中文按 1.5 字符/token，英文按 4 字符/token
        int chinese = 0;
        for (char c : text.toCharArray()) {
            if (c >= 0x4e00 && c <= 0x9fff) {
                chinese++;
            }
        }
        int other = text.length() - chinese;
        return (int) Math.ceil(chinese / 1.5 + other / 4.0);
    }

    /**
     * 答案生成结果。
     *
     * @param text    模型答案正文（含 [n] 引用编号）
     * @param sources [n] → 子切片的映射，随答案一起落库供核对引用
     */
    public record GeneratedAnswer(String text, List<EvalAnswerSource> sources) {
    }

    /** 上下文构建结果：文本 + 实际进入上下文的单元（顺序即引用编号顺序）。 */
    private record ContextResult(String context, List<PromptUnit> usedUnits) {
    }
}
