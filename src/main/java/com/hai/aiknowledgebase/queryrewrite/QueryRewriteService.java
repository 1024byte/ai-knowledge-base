package com.hai.aiknowledgebase.queryrewrite;

import com.hai.aiknowledgebase.annotation.Timed;
import com.hai.aiknowledgebase.config.ThresholdsConfig;
import com.hai.aiknowledgebase.dto.*;
import com.hai.aiknowledgebase.entity.TokenUsageLog;
import com.hai.aiknowledgebase.service.ParamValueProvider;
import com.hai.aiknowledgebase.service.PromptValueProvider;
import com.hai.aiknowledgebase.service.QueryRewriteConfigLoader;
import com.hai.aiknowledgebase.service.TokenUsageRecorder;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import com.hai.aiknowledgebase.model.ChatModelProvider;
import com.hai.aiknowledgebase.model.ModelBizType;
import com.hai.aiknowledgebase.model.ModelProfile;
import com.hai.aiknowledgebase.model.ModelProviderType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 查询改写服务（Query Rewrite Service）
 *
 * <h2>功能概述</h2>
 * 对用户输入的查询进行按需改写，输出改写后的查询文本、扩展关键词和排除关键词，
 * 供下游向量检索和 BM25 精确匹配使用。
 *
 * <h2>执行流程</h2>
 * <pre>
 * 输入查询
 *   ├─ 0. 全局开关检查（enabled = false 则直接返回原始查询）
 *   ├─ 1. 空值检查
 *   ├─ 2. 查询纠错（编辑距离匹配词典，纠正错别字）
 *   ├─ 3. 路由判定（Router 自动选择策略，请求方可强制覆盖）
 *   │   ├─ DIRECT       → 只纠错，直接返回
 *   │   ├─ RESOLVE_ONLY → 纠错 + 指代消解，消解完直接返回
 *   │   └─ SIMPLE_REWRITE → 纠错 + 消解 + LLM 改写 / L1 降级
 *   └─ 4. 按策略分支执行
 * </pre>
 *
 * <h2>依赖组件</h2>
 * <ul>
 *   <li>{@link QueryRewriteConfigLoader}：词典配置加载器（同义词、固定映射、停用词）</li>
 *   <li>{@link QueryCorrector}：查询纠错服务</li>
 *   <li>{@link QueryRouter}：按需改写路由分类器</li>
 *   <li>{@link LlmQueryRewriter}：LLM 改写器（可选注入，模型来源由配置中心决定）</li>
 *   <li>{@link L1RuleBasedTransformer}：L1 规则改写转换器</li>
 * </ul>
 *
 * @see QueryRewriteResult 改写结果 DTO
 * @see RewriteRequest 改写请求 DTO
 * @see QueryRewriteConfigLoader 词典配置
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QueryRewriteService{

    // ==================== 依赖注入 ====================

    /** 词典配置加载器：提供同义词词典、固定映射、停用词，支持定时热加载 */
    private final QueryRewriteConfigLoader configLoader;

    /** 查询纠错服务：基于编辑距离的拼写纠错 */
    private final QueryCorrector queryCorrector;

    /** 按需改写路由分类器：根据查询特征选择改写策略 */
    private final QueryRouter queryRouter;

    /** 查询特征分类器：统一维护所有改写判定规则（含指代词、问句等） */
    private final QueryClassifier classifier;

    /** 对话模型提供者：用于指代消解（支持运行时切换供应商） */
    private final ChatModelProvider chatModelProvider;

    // ==================== 配置属性 ====================

    private final ThresholdsConfig thresholdsConfig;

    /** 参数值读取器：查询改写开关支持参数管理热更 */
    private final ParamValueProvider paramValueProvider;

    /** Prompt 模板动态读取器：coref.* 支持页面热更 */
    private final PromptValueProvider promptValueProvider;

    /** Token 消耗计量（系统看板数据源） */
    private final TokenUsageRecorder tokenUsageRecorder;

    /** 全局改写开关兜底值（yml），运行时以参数管理 queryRewrite.enabled 优先 */
    @Value("${query-rewrite.enabled:false}")
    private boolean enabled;

    @Autowired(required = false)
    private LlmQueryRewriter llmQueryRewriter;

    private final L1RuleBasedTransformer l1RuleBasedTransformer;

    // ==================== 指代消解 Prompt 默认值（DB 未配置时兜底） ====================

    /** 指代消解系统提示词默认值 */
    private static final String DEFAULT_COREF_SYSTEM_PROMPT =
            "你是一个指代消解助手。只返回消解后的查询文本，不要任何解释。";

    /** 指代消解用户消息模板默认值（占位符 {{history}} / {{query}}） */
    private static final String DEFAULT_COREF_USER_TEMPLATE = """
            根据对话历史，将用户最新查询中的指代词（如"它"、"这个"、"那个"、"上面"、"该文档"等）替换为具体的事物名称。

            规则：
            1. 如果查询中没有指代词，原样返回。
            2. 如果查询中有指代词，根据对话上下文替换为明确的实体。
            3. 只替换指代词，不要改动查询的其他部分。
            4. 如果无法确定指代目标，原样返回查询。
            5. 只返回消解后的查询文本，不要任何解释、前缀或标点。

            对话历史：
            {{history}}
            最新用户查询：{{query}}
            消解后查询：""";


    // ==================== 主入口 ====================
    @Timed("查询改写")
    public QueryRewriteResult rewrite(RewriteRequest request){

        // Step 0: 全局开关检查（参数管理热更优先，yml 兜底）；forceEnable 可绕过总开关（仅调参场景）
        boolean rewriteEnabled = paramValueProvider.getBoolean("queryRewrite.enabled", enabled);
        if (!rewriteEnabled && !Boolean.TRUE.equals(request.getForceEnable())) {
            log.info("全局改写开关已关闭，直接返回原始查询: {}", request.getQuery());
            return buildNoneResult(request.getQuery());
        }
        if (!rewriteEnabled) {
            log.info("forceEnable 已开启，绕过全局改写开关执行改写: {}", request.getQuery());
        }

        String query = request.getQuery();
        List<CustomChatMessage> history = request.getTruncatedHistory();

        // Step 1: 空值检查
        if (query == null || query.isBlank()) {
            return QueryRewriteResult.builder()
                    .originalQuery("")
                    .rewrittenQuery("")
                    .retrievalQueries(List.of(""))
                    .expandKeywords(Collections.emptyList())
                    .excludeKeywords(Collections.emptyList())
                    .confidence(0.0)
                    .path(RewritePath.L1_RULE)
                    .effectiveRewrite(false)
                    .build();
        }
        String currentQuery = query.trim();

        // Step 2: L1 词典 + L2 拼音/编辑距离纠错
        currentQuery = queryCorrector.correct(currentQuery);
        log.debug("纠错后: {} → {}", query, currentQuery);

        // Step 3: 路由 — 由 Router 判断这条查询需要多少改写
        // 请求方显式传了 strategy 时优先尊重（评测/调参场景），否则 Router 自动判定
        RewriteStrategyEnum strategy = request.getStrategy() != null
                ? request.getStrategy()
                : queryRouter.route(currentQuery, history);
        log.debug("路由判定: strategy={}, query={}", strategy, currentQuery);

        // Step 4: 按策略分支执行
        if (strategy == RewriteStrategyEnum.DIRECT) {
            // DIRECT: 短查询 / 无歧义实体名 — 只纠错，不消解不改写
            log.debug("策略=DIRECT，跳过指代消解与 LLM 改写: {}", currentQuery);
            return noneResult(query, currentQuery, strategy);
        }

        if (strategy == RewriteStrategyEnum.RESOLVE_ONLY) {
            // RESOLVE_ONLY: 有历史 + 有指代词 — 纠错后做指代消解，消解完直接返回
            String resolved = null;
            if (history != null && !history.isEmpty() && classifier.containsPronouns(currentQuery)) {
                resolved = resolveCoreference(currentQuery, history);
            }
            String finalQuery = (resolved != null && !resolved.isBlank()) ? resolved : currentQuery;
            log.debug("策略=RESOLVE_ONLY，消解后直接返回: {} → {}", currentQuery, finalQuery);
            return noneResult(query, finalQuery, strategy);
        }

        // SIMPLE_REWRITE: 其余情况 — 纠错 + 可选消解 + LLM 改写
        // 先做指代消解（即使 Router 没标记 RESOLVE_ONLY，消解也很轻量且对多轮问答总是有益）
        if (history != null && !history.isEmpty() && classifier.containsPronouns(currentQuery)) {
            String resolved = resolveCoreference(currentQuery, history);
            if (resolved != null && !resolved.isBlank()) {
                currentQuery = resolved;
                log.debug("指代消解后: {}", currentQuery);
            }
        }

        if (llmQueryRewriter != null && llmQueryRewriter.isAvailable()) {
            List<String> historyTexts = extractHistoryTexts(history);
            QueryRewriteResult llmResult = llmQueryRewriter.rewrite(
                    currentQuery, historyTexts, Boolean.TRUE.equals(request.getBypassCache()));
            return enrichWithStrategy(llmResult, strategy, query);
        }

        // 降级 — 改写模型未配置或开关关闭时，走 L1 固定映射
        log.info("改写模型不可用，降级到 L1 固定映射");
        QueryRewriteResult l1Result = l1RuleBasedTransformer.applyRuleRewrite(currentQuery);
        return enrichWithStrategy(l1Result, strategy, query);
    }

    /**
     * 根据策略对改写结果进行后置处理
     *
     * <p>DIRECT 策略直接返回原始查询，其他策略保留改写结果并标记策略。</p>
     */
    private QueryRewriteResult enrichWithStrategy(QueryRewriteResult result, RewriteStrategyEnum strategy,
                                                  String originalQuery) {
        if (strategy == RewriteStrategyEnum.DIRECT) {
            return noneResult(originalQuery, result.getRewrittenQuery(), strategy);
        }
        List<String> subQueries = result.getSubQueries() == null ? Collections.emptyList() : result.getSubQueries();
        List<String> retrievalQueries = result.getRetrievalQueries();
        if (retrievalQueries == null || retrievalQueries.isEmpty()) {
            retrievalQueries = new ArrayList<>();
            retrievalQueries.add(result.getRewrittenQuery());
            retrievalQueries.addAll(subQueries);
        }
        boolean effectiveRewrite = result.isEffectiveRewrite()
                || !Objects.equals(originalQuery, result.getRewrittenQuery())
                || !subQueries.isEmpty();
        return QueryRewriteResult.builder()
                .originalQuery(originalQuery)
                .rewrittenQuery(result.getRewrittenQuery())
                .subQueries(subQueries)
                .retrievalQueries(retrievalQueries)
                .expandKeywords(result.getExpandKeywords())
                .excludeKeywords(result.getExcludeKeywords())
                .confidence(result.getConfidence())
                .path(result.getPath())
                .fallbackReason(result.getFallbackReason())
                .effectiveRewrite(effectiveRewrite)
                .strategy(strategy)
                .build();
    }

    private QueryRewriteResult noneResult(String originalQuery, String currentQuery, RewriteStrategyEnum strategy) {
        String safeCurrent = currentQuery == null ? "" : currentQuery;
        return QueryRewriteResult.builder()
                .originalQuery(originalQuery)
                .rewrittenQuery(safeCurrent)
                .subQueries(Collections.emptyList())
                .retrievalQueries(List.of(safeCurrent))
                .expandKeywords(Collections.emptyList())
                .excludeKeywords(Collections.emptyList())
                .confidence(1.0)
                .path(RewritePath.NONE)
                .strategy(strategy)
                .effectiveRewrite(!Objects.equals(originalQuery, safeCurrent))
                .build();
    }

    /**
     * 指代消解：调用 LLM 根据对话历史将指代词替换为具体实体
     * <p>前置条件：调用方已通过 {@link QueryClassifier#containsPronouns} 确认查询包含指代词。</p>
     *
     * @param query   包含指代词的查询
     * @param history 对话历史
     * @return 消解后的查询，失败时返回原始查询
     */
    private String resolveCoreference(String query, List<CustomChatMessage> history) {
        try {
            String resolved = resolveReferencesWithLLM(query, history);
            if (resolved != null && !resolved.isBlank() && !resolved.equals(query)) {
                return resolved.trim();
            }
        } catch (Exception e) {
            log.warn("LLM 指代消解失败，保持原始查询: {}", e.getMessage());
        }
        return query;
    }

    /**
     * 将对话历史转换为文本列表，供 LLM 改写器使用
     * <p>每条消息格式化为"角色：内容"，如"用户：什么是EmbeddingStore"</p>
     *
     * @param history 对话历史（可为 null 或空）
     * @return 格式化后的文本列表，空历史返回空列表
     */
    private List<String> extractHistoryTexts(List<CustomChatMessage> history) {
        if (history == null || history.isEmpty()) {
            return Collections.emptyList();
        }
        return history.stream()
                .map(msg -> {
                    String roleLabel = "assistant".equalsIgnoreCase(msg.getRole()) ? "助手" : "用户";
                    return roleLabel + "：" + msg.getContent();
                })
                .collect(Collectors.toList());
    }

    // ==================== 指代消解（Reference Resolution） ====================

    /**
     * 调用 LLM 进行指代消解
     *
     * <p>将对话历史拼接为纯文本格式，通过 System Prompt 约束 LLM 只返回消解后的查询，
     * 不附加任何解释。LLM 天然具备语义理解能力，能准确判断指代关系。</p>
     *
     * @param query   包含指代词的查询
     * @param history 对话历史
     * @return 消解后的查询文本
     */
    private String resolveReferencesWithLLM(String query, List<CustomChatMessage> history) {
        StringBuilder historyText = new StringBuilder();
        for (CustomChatMessage msg : history) {
            String roleLabel = "assistant".equalsIgnoreCase(msg.getRole()) ? "助手" : "用户";
            historyText.append(roleLabel).append("：").append(msg.getContent()).append("\n");
        }

        // Prompt 由 DB 的 coref.system / coref.user 模板驱动，支持页面热更；取不到时回退硬编码默认值
        String systemPrompt = promptValueProvider.getText("coref.system", DEFAULT_COREF_SYSTEM_PROMPT);
        String userPrompt = promptValueProvider.getAndRender("coref.user", DEFAULT_COREF_USER_TEMPLATE,
                Map.of("history", historyText.toString(),
                        "query", query == null ? "" : query));

        ChatResponse response = chatModelProvider.chat().chat(
                SystemMessage.from(systemPrompt),
                UserMessage.from(userPrompt)
        );
        recordCoreferenceUsage(response, userPrompt);
        return response.aiMessage() == null ? null : response.aiMessage().text();
    }

    /**
     * 记录指代消解的 token 消耗。
     *
     * <p>指代消解用的是 CHAT 模型（与生成回答同一份配置与账单），
     * 因此计入 {@code CHAT} 业务类型，避免看板漏掉这次隐性调用。</p>
     */
    private void recordCoreferenceUsage(ChatResponse response, String prompt) {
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
                promptTokens = prompt == null ? 0 : (int) Math.ceil(prompt.length() / 1.5);
                completionTokens = response == null || response.aiMessage() == null
                        ? 0 : (int) Math.ceil(response.aiMessage().text().length() / 1.5);
                totalTokens = promptTokens + completionTokens;
                estimated = true;
            }

            tokenUsageRecorder.record(TokenUsageLog.builder()
                    .bizType("CHAT")
                    .provider(profile == null ? "BOOTSTRAP" : profile.getProvider().name())
                    .modelName(response != null && response.modelName() != null
                            ? response.modelName() : (profile == null ? null : profile.getModelName()))
                    .isCloud(profile == null || profile.getProvider() != ModelProviderType.OLLAMA)
                    .isEstimated(estimated)
                    .promptTokens(promptTokens)
                    .completionTokens(completionTokens)
                    .totalTokens(totalTokens)
                    .success(true)
                    .refId("coreference")
                    .build());
        } catch (Exception e) {
            log.warn("Token 计量失败(指代消解): {}", e.getMessage());
        }
    }


    // ==================== 工具方法 ====================

    /**
     * 构建"无改写"结果
     *
     * <p>当改写被禁用或查询为空时调用。
     * 返回原始查询，置信度为 0.0，路径为 {@link RewritePath#NONE}。</p>
     *
     * @param query 原始查询（可为 null）
     * @return 空改写结果
     */
    private QueryRewriteResult buildNoneResult(String query) {
        String result = (query != null) ? query.trim() : "";
        return QueryRewriteResult.builder()
                .originalQuery(query)
                .rewrittenQuery(result)
                .retrievalQueries(List.of(result))
                .expandKeywords(Collections.emptyList())
                .excludeKeywords(Collections.emptyList())
                .confidence(0.0)
                .path(RewritePath.NONE)
                .effectiveRewrite(false)
                .build();
    }

}
