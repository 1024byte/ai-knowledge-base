package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hai.aiknowledgebase.annotation.Timed;
import com.hai.aiknowledgebase.common.Role;
import com.hai.aiknowledgebase.dto.*;
import com.hai.aiknowledgebase.retrieve.RankedResult;
import com.hai.aiknowledgebase.retrieve.RetrievalCoordinator;
import com.hai.aiknowledgebase.retrieve.AutoMergeService;
import com.hai.aiknowledgebase.retrieve.AutoMergeService.PromptUnit;
import com.hai.aiknowledgebase.retrieve.QueryInstruction;
import com.hai.aiknowledgebase.retrieve.RefusalDecider;
import com.hai.aiknowledgebase.entity.ChatHistory;
import com.hai.aiknowledgebase.entity.TokenUsageLog;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.mapper.ChatHistoryMapper;
import com.hai.aiknowledgebase.queryrewrite.QueryRewriteService;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.internal.Json;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.TokenCountEstimator;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.embedding.EmbeddingModel;
import com.hai.aiknowledgebase.model.ChatModelProvider;
import com.hai.aiknowledgebase.model.ModelBizType;
import com.hai.aiknowledgebase.model.ModelProfile;
import com.hai.aiknowledgebase.model.ModelProviderType;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;



@Slf4j
@Service
public class ChatService {

    private final ChatModelProvider chatModelProvider;
    private final EmbeddingStore<TextSegment> embeddingStore;
    private final EmbeddingModel embeddingModel;
    private final ChatHistoryMapper chatHistoryMapper;
    private final Cache<String, ChatMemory> chatMemoryCache = Caffeine.newBuilder()
            .maximumSize(500)
            .expireAfterAccess(30, TimeUnit.MINUTES)
            .removalListener((String key, ChatMemory value, RemovalCause cause) ->
                    log.debug("ChatMemory 缓存过期: sessionId={}, cause={}", key, cause))
            .build();

    private final ChatMemoryStore chatMemoryStore;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private final RetrievalCoordinator retrievalCoordinator;
    private final QueryRewriteService queryRewriteService;
    private final TokenCountEstimator tokenCountEstimator;
    private final ThreadPoolTaskExecutor chatTaskExecutor;
    private final KbPermissionService kbPermissionService;
    /** 参数值读取器，按作用域动态读取检索调优参数（retrieval.topK 等） */
    private final ParamValueProvider paramValueProvider;
    /** Prompt 模板动态读取器（rag.system / rag.user 等，DB APPLIED 版本 > Java 硬编码 fallback） */
    private final PromptValueProvider promptValueProvider;
    /** Token 消耗计量（系统看板数据源） */
    private final TokenUsageRecorder tokenUsageRecorder;
    /** 父块自动合并：仅影响 Prompt 上下文，引用与评测仍用原始子切片 */
    private final AutoMergeService autoMergeService;
    /** 系统级无答案拒答判定（证据不足时不调用 LLM，直接返回拒答文案） */
    private final RefusalDecider refusalDecider;

    /** Prompt 管理未配置 rag.refusal 时的兜底拒答文案 */
    private static final String DEFAULT_REFUSAL_TEXT = "根据提供的文档，没有找到相关信息。";

    @Value("${chat.prompt.max-context-tokens:2500}")
    private int maxContextTokens;

    /** 拼入 Prompt 的片段条数硬上限（与 token 预算取较小者），默认 8；0 表示不限制条数，仅由 token 预算兜底 */
    @Value("${chat.prompt.max-context-chunks:8}")
    private int maxContextChunks;

    @Value("${chat.prompt.max-history-tokens:1000}")
    private int maxHistoryTokens;

    @Value("${chat.prompt.max-assistant-history-chars:150}")
    private int maxAssistantHistoryChars;

    @Value("${chat.retrieval.top-k:8}")
    private int topK;

    /**
     * 传给检索层的 minScore 哨兵值：≤0 表示不指定，由检索层回退到服务端参数管理默认值
     * （retrieval.vectorMinScore）。前端不再暴露该参数。
     */
    private static final double SERVER_DEFAULT_MIN_SCORE = -1;

    /** 落库时片段正文快照的最大字符数，控制 chat_history.source_info 行体积；完整正文按 chunkId 回查 */
    private static final int SOURCE_CONTENT_SNAPSHOT_LIMIT = 500;

    private static final String SYSTEM_PROMPT = """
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

            示例：
            - 适用场景：说明文字 [1]
            - 命令一：`git show`

            ```bash
            git log -n1 -p
            ```

            ## 特殊情况处理
            - 资料中完全没有相关信息 → 回复"根据提供的文档，没有找到相关信息"
            - 资料部分覆盖问题 → 只回答有依据的部分，不要补充"文档未提及xxx方面"
            """;

    public ChatService(ChatModelProvider chatModelProvider,
                       EmbeddingStore<TextSegment> embeddingStore,
                       EmbeddingModel embeddingModel,
                       ChatHistoryMapper chatHistoryMapper,
                       ChatMemoryStore chatMemoryStore,
                       RetrievalCoordinator retrievalCoordinator,
                       QueryRewriteService queryRewriteService,
                       TokenCountEstimator tokenCountEstimator,
                       @Qualifier("chatTaskExecutor") ThreadPoolTaskExecutor chatTaskExecutor,
                       KbPermissionService kbPermissionService,
                       ParamValueProvider paramValueProvider,
                       PromptValueProvider promptValueProvider,
                       TokenUsageRecorder tokenUsageRecorder,
                       AutoMergeService autoMergeService,
                       RefusalDecider refusalDecider) {
        this.chatModelProvider = chatModelProvider;
        this.embeddingStore = embeddingStore;
        this.embeddingModel = embeddingModel;
        this.chatHistoryMapper = chatHistoryMapper;
        this.chatMemoryStore = chatMemoryStore;
        this.retrievalCoordinator = retrievalCoordinator;
        this.queryRewriteService = queryRewriteService;
        this.tokenCountEstimator = tokenCountEstimator;
        this.chatTaskExecutor = chatTaskExecutor;
        this.kbPermissionService = kbPermissionService;
        this.paramValueProvider = paramValueProvider;
        this.promptValueProvider = promptValueProvider;
        this.tokenUsageRecorder = tokenUsageRecorder;
        this.autoMergeService = autoMergeService;
        this.refusalDecider = refusalDecider;
    }


    // 获取或创建会话的 ChatMemory（Caffeine 自动管理过期和淘汰）
    private ChatMemory getChatMemory(String sessionId) {
        return chatMemoryCache.get(sessionId, id ->
                MessageWindowChatMemory.builder()
                        .id(id)
                        .maxMessages(20)
                        .chatMemoryStore(chatMemoryStore)
                        .build()
        );
    }

    /**
     * 从 ChatMemory 中提取截断后的对话历史（最近 2 轮）
     *
     * <p>截断规则：
     * <ul>
     *   <li>仅取最近 4 条消息（2 轮对话 = 2 user + 2 assistant）</li>
     *   <li>assistant 消息截断至 200 字，避免过长 Prompt 影响 L3 改写效率</li>
     *   <li>user 消息保留完整内容</li>
     * </ul>
     *
     * <p>如果 ChatMemory 为空或无历史消息，返回空列表。</p>
     *
     * @param chatMemory 当前会话的 ChatMemory 实例
     * @return 截断后的对话历史列表（最近 2 轮，最多 4 条）
     */
    private List<CustomChatMessage> extractTruncatedHistory(ChatMemory chatMemory) {
        if (chatMemory == null) {
            return Collections.emptyList();
        }
        List<ChatMessage> allMessages = chatMemory.messages();
        if (allMessages == null || allMessages.isEmpty()) {
            return Collections.emptyList();
        }

        // 取最近 4 条消息（2 轮对话）
        int start = Math.max(0, allMessages.size() - 4);
        List<CustomChatMessage> result = new ArrayList<>();
        for (int i = start; i < allMessages.size(); i++) {
            ChatMessage msg = allMessages.get(i);
            String role;
            String content;
            if (msg instanceof AiMessage) {
                role = "assistant";
                content = ((AiMessage) msg).text();
            } else if (msg instanceof UserMessage) {
                role = "user";
                content = ((UserMessage) msg).singleText();
            } else {
                role = "system";
                content = ((SystemMessage) msg).text();
            }

            if (msg instanceof AiMessage && content != null && content.length() > maxAssistantHistoryChars) {
                content = content.substring(0, maxAssistantHistoryChars);
            }

            result.add(CustomChatMessage.builder()
                    .role(role)
                    .content(content != null ? content : "")
                    .build());
        }
        return result;
    }

    /**
     * RAG 问答核心方法：检索 → 增强 → 生成
     *
     * <h3>处理流程（8 步）</h3>
     * <ol start="0">
     *   <li><b>查询改写</b>：指代消解 + 同义词扩展 + 固定映射 + 意图识别，生成改写查询 + 扩展/排除关键词</li>
     *   <li><b>混合检索</b>：调用 {@link RetrievalCoordinator#retrieveSegments} 进行向量+BM25双路检索</li>
     *   <li><b>构建上下文</b>：将检索到的文档片段拼接为 LLM 上下文（以 "---" 分隔）</li>
     *   <li><b>构建 Prompt</b>：将上下文和用户问题组装为完整提示词</li>
     *   <li><b>构建消息列表</b>：System提示词 + 历史消息 + 当前用户Prompt → LLM 输入</li>
     *   <li><b>调用 LLM</b>：发送消息列表，获取 AI 回答</li>
     *   <li><b>提取来源</b>：从检索片段的 metadata 中提取 source 字段，去重后作为引用来源</li>
     *   <li><b>原子写入</b>：DB（user + assistant 消息）+ ChatMemory 同步保存，失败时回滚</li>
     * </ol>
     *
     * <h3>多轮对话支持</h3>
     * 通过 {@code sessionId} 关联同一会话的多轮对话。ChatMemory 缓存最近 20 条消息，
     * 30 分钟无访问自动过期。首次对话时从 DB 加载历史消息初始化 ChatMemory。
     *
     * <h3>查询改写（含指代消解）</h3>
     * 在检索前对用户原始问题进行改写，包括：
     * <ul>
     *   <li><b>指代消解</b>：从最近 2 轮对话历史中提取实体，将"它/这个/上面"等指代词替换为具体实体</li>
     *   <li>同义词扩展（如 "年假" → 同时检索 "年假"、"带薪休假"）</li>
     *   <li>固定映射（如 "API" → "API 接口"）</li>
     *   <li>意图识别（规则引擎 + LLM 兜底，区分定义/操作/对比/事实类问题）</li>
     * </ul>
     *
     * @param sessionId 会话 ID，由前端生成（如 "user-001"），用于关联多轮对话历史
     * @param question  用户原始问题，不可为空
     * @param userId    当前用户 ID（可为 null，表示匿名模式）
     * @param kbId      知识库 ID（可为 null，表示在当前用户可见知识库范围内检索）
     * @return 包含 AI 回答、来源引用和会话 ID 的响应对象
     */
    @Timed("RAG 全流程")
    public HaiChatResponse chat(String sessionId, String question, Long userId, Long kbId) {
        long startTime = System.currentTimeMillis();

        // 知识库隔离：指定 kbId 时校验权限；未指定时回退到当前用户可见的知识库范围
        Set<Long> kbIds = resolveSearchScope(userId, kbId);
        // 检索参数统一由服务端参数管理控制（retrieval.topK / retrieval.vectorMinScore），不暴露给前端
        int effectiveTopK = paramValueProvider.getInt("retrieval.topK", this.topK);
        // Prompt Token 预算同样由参数管理动态下发，未配置时回退 yml
        int contextBudget = paramValueProvider.getInt("chat.maxContextTokens", maxContextTokens);
        int historyBudget = paramValueProvider.getInt("chat.maxHistoryTokens", maxHistoryTokens);
        // 片段条数硬上限：先按相关性截取 top N，再由 token 预算精修；0 表示不限制条数
        int maxChunks = paramValueProvider.getInt("chat.maxContextChunks", maxContextChunks);

        // 步骤0：查询改写（含指代消解，使用对话历史）
        // 0.1 获取当前会话的 ChatMemory，提取最近 2 轮对话历史
        ChatMemory chatMemory = getChatMemory(sessionId);
        List<CustomChatMessage> truncatedHistory = extractTruncatedHistory(chatMemory);

        // 0.2 构建改写请求（携带对话历史，用于指代消解和按需路由）
        RewriteRequest rewriteRequest = RewriteRequest.builder()
                .query(question)
                .truncatedHistory(truncatedHistory)
                .strategy(rewriteStrategyOverride())//默认策略为 SIMPLE_REWRITE
                .build();
        QueryRewriteResult rewriteResult = queryRewriteService.rewrite(rewriteRequest);

        String searchQuery = rewriteResult.getRewrittenQuery();//意图词
        List<String> expandKeywords = rewriteResult.getExpandKeywords();//扩展关键词
        List<String> subQueries = rewriteResult.getSubQueries(); //任务分解子查询
        log.info("查询改写 | 原始: {} | 改写: {} | 扩展词: {} | 子查询: {} | 置信度: {} | 路径: {} | 策略: {}",
                question, searchQuery, expandKeywords,
                subQueries != null ? subQueries.size() : 0,
                String.format("%.2f", rewriteResult.getConfidence()), rewriteResult.getPath(),
                rewriteResult.getStrategy());

        // 步骤1：混合检索（支持多子查询分别检索 + 合并去重）
        List<RankedResult> rankedResults;
        boolean multiQueryEnabled = paramValueProvider.getBoolean("queryRewrite.multiQueryEnabled", true);
        if (multiQueryEnabled && subQueries != null && !subQueries.isEmpty()) {
            rankedResults = multiQueryRetrieve(searchQuery, subQueries, effectiveTopK, SERVER_DEFAULT_MIN_SCORE, expandKeywords, kbIds);
            log.info("多子查询检索: {} 个子查询, 合并后 {} 个片段", subQueries.size(), rankedResults.size());
        } else {
            if (subQueries != null && !subQueries.isEmpty() && !multiQueryEnabled) {
                log.info("多子查询检索已禁用，回退单查询: {} 个子查询被忽略", subQueries.size());
            }
            rankedResults = retrievalCoordinator.retrieveSegments(searchQuery, effectiveTopK, SERVER_DEFAULT_MIN_SCORE, expandKeywords, kbIds);
            log.info("检索到 {} 个相关文档片段", rankedResults.size());
        }
        List<TextSegment> segments = rankedResults.stream()
                .map(RankedResult::getSegment)
                .collect(Collectors.toList());
        // 片段引用 → 检索分数映射（用于 SourceSegment.score，score 不在 metadata 中）
        Map<TextSegment, Double> scoreMap = buildScoreMap(rankedResults);

        // 步骤1.5：系统级拒答判定（参数 retrieval.refusalEnabled 默认关闭，关闭时行为与原先一致）
        RefusalDecider.Decision refusal = refusalDecider.decide(false, rankedResults.size(),
                topRerankScore(rankedResults), topVectorScore(rankedResults));
        if (refusal.refused()) {
            String answer = refusalText();
            String refusalMessageId = UUID.randomUUID().toString();
            log.info("系统级拒答：reason={}, 命中片段={}", refusal.reason(), rankedResults.size());
            saveMessageWithMemory(sessionId, refusalMessageId, question, buildPrompt("", question),
                    answer, List.of(), chatMemory, userId, kbId);
            return HaiChatResponse.builder()
                    .sessionId(sessionId)
                    .messageId(refusalMessageId)
                    .answer(answer)
                    .sources(List.of())
                    .sourceSegments(List.of())
                    .build();
        }

        // 步骤2：构建上下文（父块自动合并 + 条数上限 top N + Token 预算三重约束）
        List<PromptUnit> promptUnits = autoMergeService.merge(segments);
        ContextBuildResult contextResult = buildContextWithinBudget(promptUnits, contextBudget, maxChunks);
        String context = contextResult.context();
        log.info("上下文构建: {}/{} 个片段进入上下文(条数上限 {}), {}/{} token 预算",
                contextResult.usedSegments(), segments.size(), maxChunks,
                contextResult.usedTokens(), contextBudget);

        // 生成本轮消息 ID（用于消息落库与前端引用定位）
        String messageId = UUID.randomUUID().toString();
        List<SourceSegment> allSourceSegments = buildSourceSegments(contextResult.usedUnits(), scoreMap);

        // 步骤3：构建用户 Prompt（精简模板：参考资料 + 问题）
        String userPrompt = buildPrompt(context, question);

        // 步骤4：构建完整消息列表（System提示词 + Token 预算内历史消息 + 当前用户Prompt）
        List<ChatMessage> historyMessages = truncateHistoryByTokenBudget(
                chatMemory.messages(), historyBudget);
        List<ChatMessage> allMessages = new ArrayList<>();
        String systemPrompt = promptValueProvider.getText("rag.system", SYSTEM_PROMPT);
        allMessages.add(SystemMessage.from(systemPrompt));
        allMessages.addAll(historyMessages);
        allMessages.add(UserMessage.from(userPrompt));

        int totalTokens = estimateMessagesTokenCount(allMessages);
        log.info("LLM 输入: 历史消息={}, 上下文={}/{}, 总估算 token={}",
                historyMessages.size(), contextResult.usedTokens(), contextBudget, totalTokens);
        // 步骤5：调用 LLM 生成回答
        String answer = callLLM(allMessages, sessionId, userId, kbId);

        // 步骤6：方案D —— 提取回答中实际引用的 [n] 编号，只保留被真正引用的来源片段
        Set<Integer> cited = extractCitedIndexes(answer);
        List<SourceSegment> filteredSegments = filterByCitations(allSourceSegments, cited);
        log.info("引用过滤: 回答标注编号={}, 命中片段 {}/{}", cited, filteredSegments.size(), allSourceSegments.size());
        // 步骤7：原子写入 DB + ChatMemory（失败时回滚 DB 中的 user 消息）
        // 直接落库结构化引用片段，历史消息可离线回看编号、正文快照与预览链接
        saveMessageWithMemory(sessionId, messageId, question, userPrompt, answer, filteredSegments, chatMemory, userId, kbId);

        long processingTime = System.currentTimeMillis() - startTime;
        log.info("回答生成完成，耗时 {} ms", processingTime);

        return HaiChatResponse.builder()
                .sessionId(sessionId)
                .messageId(messageId)
                .answer(answer)
                .sources(filteredSegments.stream()
                        .map(SourceSegment::getSource)
                        .filter(Objects::nonNull)
                        .distinct()
                        .collect(Collectors.toList()))
                .sourceSegments(filteredSegments)
                .build();
    }

    /**
     * RAG 流式问答核心方法
     *
     * <p>前置阶段（查询改写、检索、上下文构建）在异步线程执行，
     * LLM 生成阶段通过 {@link SseEmitter} 逐 token 实时推送给客户端。</p>
     *
     * @param sessionId 会话 ID
     * @param question  用户原始问题
     * @param userId    当前用户 ID（可为 null）
     * @param kbId      知识库 ID（可为 null，表示在当前用户可见知识库范围内检索）
     * @return SseEmitter 流式响应对象
     */
    public SseEmitter chatStream(String sessionId, String question, Long userId, Long kbId) {
        SseEmitter emitter = new SseEmitter(120_000L);
        String messageId = UUID.randomUUID().toString();

        // 知识库隔离：指定 kbId 时校验权限；未指定时回退到当前用户可见的知识库范围
        Set<Long> kbIds = resolveSearchScope(userId, kbId);
        // 检索参数统一由服务端参数管理控制（retrieval.topK / retrieval.vectorMinScore），不暴露给前端
        int effectiveTopK = paramValueProvider.getInt("retrieval.topK", this.topK);
        // Prompt Token 预算同样由参数管理动态下发，未配置时回退 yml
        int contextBudget = paramValueProvider.getInt("chat.maxContextTokens", maxContextTokens);
        int historyBudget = paramValueProvider.getInt("chat.maxHistoryTokens", maxHistoryTokens);
        // 片段条数硬上限：先按相关性截取 top N，再由 token 预算精修；0 表示不限制条数
        int maxChunks = paramValueProvider.getInt("chat.maxContextChunks", maxContextChunks);

        chatTaskExecutor.execute(() -> {
            try {
                // ===== 步骤0-4：RAG 前置阶段 =====
                ChatMemory chatMemory = getChatMemory(sessionId);
                List<CustomChatMessage> truncatedHistory = extractTruncatedHistory(chatMemory);

                RewriteRequest rewriteRequest = RewriteRequest.builder()
                        .query(question)
                        .truncatedHistory(truncatedHistory)
                        .strategy(rewriteStrategyOverride())
                        .build();
                QueryRewriteResult rewriteResult = queryRewriteService.rewrite(rewriteRequest);

                String searchQuery = rewriteResult.getRewrittenQuery();
                List<String> expandKeywords = rewriteResult.getExpandKeywords();
                List<String> subQueries = rewriteResult.getSubQueries();
                log.info("查询改写(stream) | 原始: {} | 改写: {} | 扩展词: {} | 子查询: {}",
                        question, searchQuery, expandKeywords,
                        subQueries != null ? subQueries.size() : 0);

                List<RankedResult> rankedResults;
                boolean multiQueryEnabled = paramValueProvider.getBoolean("queryRewrite.multiQueryEnabled", true);
                if (multiQueryEnabled && subQueries != null && !subQueries.isEmpty()) {
                    rankedResults = multiQueryRetrieve(searchQuery, subQueries, effectiveTopK, SERVER_DEFAULT_MIN_SCORE, expandKeywords, kbIds);
                    log.info("多子查询检索(stream): {} 个子查询, 合并后 {} 个片段", subQueries.size(), rankedResults.size());
                } else {
                    if (subQueries != null && !subQueries.isEmpty() && !multiQueryEnabled) {
                        log.info("多子查询检索已禁用(stream)，回退单查询: {} 个子查询被忽略", subQueries.size());
                    }
                    rankedResults = retrievalCoordinator.retrieveSegments(searchQuery, effectiveTopK, SERVER_DEFAULT_MIN_SCORE, expandKeywords, kbIds);
                    log.info("检索到(stream) {} 个相关文档片段", rankedResults.size());
                }

                List<TextSegment> segments = rankedResults.stream()
                        .map(RankedResult::getSegment)
                        .collect(Collectors.toList());
                // 片段引用 → 检索分数映射（用于 SourceSegment.score，score 不在 metadata 中）
                final Map<TextSegment, Double> scoreMap = buildScoreMap(rankedResults);

                // 系统级拒答：证据不足时不调用 LLM，按正常 SSE 事件序列返回拒答文案
                RefusalDecider.Decision refusal = refusalDecider.decide(false, rankedResults.size(),
                        topRerankScore(rankedResults), topVectorScore(rankedResults));
                if (refusal.refused()) {
                    String answer = refusalText();
                    emitter.send(SseEmitter.event()
                            .name("start")
                            .data("{\"sessionId\":\"" + sessionId + "\",\"messageId\":\"" + messageId + "\"}"));
                    sendSourcesEvent(emitter, List.of(), "sources");
                    emitter.send(SseEmitter.event()
                            .name("token")
                            .data(Json.toJson(Map.of("t", answer))));
                    emitter.send(SseEmitter.event()
                            .name("done")
                            .data("{\"sessionId\":\"" + sessionId + "\"}"));
                    saveMessageWithMemory(sessionId, messageId, question, buildPrompt("", question),
                            answer, List.of(), chatMemory, userId, kbId);
                    log.info("系统级拒答(stream)：reason={}, 命中片段={}", refusal.reason(), rankedResults.size());
                    emitter.complete();
                    return;
                }

                ContextBuildResult contextResult = buildContextWithinBudget(
                        autoMergeService.merge(segments), contextBudget, maxChunks);
                String context = contextResult.context();
                log.info("上下文构建(stream): {}/{} 个片段进入上下文(条数上限 {}), {}/{} token 预算",
                        contextResult.usedSegments(), segments.size(), maxChunks,
                        contextResult.usedTokens(), contextBudget);

                // 命中片段带引用编号，与 context 中 [n] 一一对应；
                // 流式回答完成后按实际引用编号过滤后再推送（方案D）
                final List<SourceSegment> allSourceSegments = buildSourceSegments(
                        contextResult.usedUnits(), scoreMap);

                String userPrompt = buildPrompt(context, question);

                List<ChatMessage> historyMessages = truncateHistoryByTokenBudget(
                        chatMemory.messages(), historyBudget);
                List<ChatMessage> allMessages = new ArrayList<>();
                String systemPrompt = promptValueProvider.getText("rag.system", SYSTEM_PROMPT);
                allMessages.add(SystemMessage.from(systemPrompt));
                allMessages.addAll(historyMessages);
                allMessages.add(UserMessage.from(userPrompt));

                int totalTokens = estimateMessagesTokenCount(allMessages);
                log.info("LLM 流式输入: 历史消息={}, 上下文={}/{}, 总估算 token={}",
                        historyMessages.size(), contextResult.usedTokens(), contextBudget, totalTokens);

                // ===== 发送 start 事件（携带 messageId 供前端查询来源片段） =====
                emitter.send(SseEmitter.event()
                        .name("start")
                        .data("{\"sessionId\":\"" + sessionId + "\",\"messageId\":\"" + messageId + "\"}"));

                // 方案C：主动推送全量来源片段，前端可即时展示引用侧栏（无需等待回答完成）
                sendSourcesEvent(emitter, allSourceSegments, "sources");

                // ===== 步骤5：流式 LLM 生成 =====
                StringBuilder fullAnswer = new StringBuilder();
                long startTime = System.currentTimeMillis();
                log.info("LLM 流式调用开始");

                chatModelProvider.streaming().chat(allMessages, new StreamingChatResponseHandler() {
                    @Override
                    public void onPartialResponse(String token) {
//                        log.info("SSE token -> {}", token);
                        fullAnswer.append(token);
                        try {
                            // token 以 JSON 包装后推送：SSE 的 data 行会剥离开头的空格、
                            // 且裸换行会破坏事件分帧，直接发原文会导致空格/换行丢失
                            emitter.send(SseEmitter.event()
                                    .name("token")
                                    .data(Json.toJson(Map.of("t", token))));
                        } catch (IOException e) {
                            log.warn("SSE 推送 token 失败, 客户端可能已断开: sessionId={}", sessionId);
                            throw new RuntimeException("SSE send failed", e);
                        }
                    }

                    @Override
                    public void onCompleteResponse(ChatResponse response) {
                        try {
                            long elapsed = System.currentTimeMillis() - startTime;
                            String answerText = fullAnswer.toString();
                            log.info("LLM 流式生成完成，耗时 {} ms, 总字符数 {}", elapsed, answerText.length());
                            recordChatUsage(response, allMessages, answerText, elapsed, sessionId, userId, kbId);

                            // 方案D：提取回答中实际引用的 [n] 编号，只保留被真正引用的来源片段
                            Set<Integer> cited = extractCitedIndexes(answerText);
                            List<SourceSegment> filteredSegments = filterByCitations(allSourceSegments, cited);
                            log.info("引用过滤(stream): 回答标注编号={}, 命中片段 {}/{}",
                                    cited, filteredSegments.size(), allSourceSegments.size());
                            // 方案C：推送过滤后的精确来源片段，覆盖前端此前展示的全量列表
                            sendSourcesEvent(emitter, filteredSegments, "sources");

                            emitter.send(SseEmitter.event()
                                    .name("done")
                                    .data("{\"sessionId\":\"" + sessionId + "\"}"));

                            CompletableFuture.runAsync(() -> {
                                try {
                                    saveMessageWithMemory(sessionId, messageId, question, userPrompt,
                                            answerText, filteredSegments, chatMemory, userId, kbId);
                                } catch (Exception e) {
                                    log.error("流式回答消息保存失败: sessionId={}", sessionId, e);
                                }
                            }, chatTaskExecutor);

                            emitter.complete();
                        } catch (IOException e) {
                            log.warn("SSE 发送 done 事件失败: sessionId={}", sessionId);
                            emitter.complete();
                        }
                    }

                    @Override
                    public void onError(Throwable error) {
                        try {
                            log.error("LLM 流式生成异常: sessionId={}", sessionId, error);
                            emitter.send(SseEmitter.event()
                                    .name("error")
                                    .data("{\"error\":\"服务器内部错误\"}"));
                        } catch (IOException ignored) {
                            // 客户端已断开，忽略
                        } finally {
                            // 业务 error 事件已推送，前端据此降级旧接口，正常收尾即可。
                            // completeWithError 会触发容器 error dispatch，再次经过 Security 鉴权，
                            // 导致 AccessDeniedException 与 ERR_INCOMPLETE_CHUNKED_ENCODING
                            emitter.complete();
                        }
                    }
                });

            } catch (Exception e) {
                log.error("流式问答前置阶段异常: sessionId={}", sessionId, e);
                try {
                    emitter.send(SseEmitter.event()
                            .name("error")
                            .data("{\"error\":\"服务器内部错误\"}"));
                } catch (IOException ignored) {
                }
                emitter.complete();
            }
        });

        return emitter;
    }

    // ==================== 消息保存（使用 MyBatis-Plus） ====================

    private void saveMessage(String sessionId, String role, String content) {
        saveMessage(sessionId, null, role, content, null, null, null);
    }

    private void saveMessage(String sessionId, String role, String content, List<SourceSegment> sources) {
        saveMessage(sessionId, null, role, content, sources, null, null);
    }

    private void saveMessage(String sessionId, String messageId, String role, String content, List<SourceSegment> sources, Long userId, Long kbId) {
        ChatHistory record = new ChatHistory();
        record.setSessionId(sessionId);
        record.setMessageId(messageId);
        record.setRole(role);
        record.setContent(content);
        record.setSourceInfo(serializeSourceSegments(sources));
        record.setKbId(kbId);
        if (userId != null) {
            record.setUserId(userId.toString());
        }
        chatHistoryMapper.insert(record);
    }

    /**
     * <h3>原子写入：DB + ChatMemory 同步保存</h3>
     *
     * <p>将 DB 写入（user + assistant 两条消息）和 ChatMemory 写入（UserMessage + AiMessage）
     * 包装在同一事务中。如果 DB 写入成功但 ChatMemory 写入失败，回滚 DB 中已写入的消息，
     * 避免 ChatMemory 下次从 DB 重建时出现单边消息（只有 user 没有 assistant）。</p>
     *
     * <h4>回滚策略</h4>
     * <ul>
     *   <li>DB 写入 user 消息成功 → 写入 ChatMemory → 失败 → 回滚 DB 中 user 消息</li>
     *   <li>DB 写入 user 消息成功 → ChatMemory 写入成功 → DB 写入 assistant 失败 → 回滚全部</li>
     * </ul>
     *
     * <p>注：这不是严格的 ACID 事务（跨 DB 和内存），但通过回滚 DB 记录保证了最终一致性。</p>
     */
    private void saveMessageWithMemory(String sessionId, String messageId, String question, String userPrompt,
                                        String answer, List<SourceSegment> sources, ChatMemory chatMemory,
                                        Long userId, Long kbId) {
        saveMessage(sessionId, messageId, "user", question, null, userId, kbId);
        try {
            chatMemory.add(UserMessage.from(userPrompt));
            chatMemory.add(AiMessage.from(answer));

            saveMessage(sessionId, messageId, "assistant", answer, sources, userId, kbId);
        } catch (Exception e) {
            log.warn("记忆写入失败，回滚 DB 中的 user 消息: sessionId={}", sessionId, e);
            try {
                LambdaQueryWrapper<ChatHistory> wrapper = new LambdaQueryWrapper<>();
                wrapper.eq(ChatHistory::getSessionId, sessionId)
                        .eq(ChatHistory::getRole, "user")
                        .orderByDesc(ChatHistory::getCreateTime)
                        .last("LIMIT 1");
                ChatHistory latest = chatHistoryMapper.selectOne(wrapper);
                if (latest != null) {
                    chatHistoryMapper.deleteById(latest.getId());
                }
            } catch (Exception rollbackEx) {
                log.error("回滚失败，DB 中可能存在孤立 user 消息: sessionId={}", sessionId, rollbackEx);
            }
            throw new RuntimeException("记忆写入失败", e);
        }
    }


    // ==================== 命中片段缓存与查询 ====================

    /** 匹配回答中的引用编号块，如 [1]、[1,2]、[1，2]、[1 2] */
    private static final Pattern CITATION_BLOCK = Pattern.compile("\\[([\\d,，\\s]+)\\]");

    /** 文档预览接口相对路径模板，占位符为 document_id */
    private static final String DOCUMENT_PREVIEW_PATH = "/api/documents/%d/content";

    /**
     * 将实际进入上下文的 Prompt 单元转换为带引用编号的 SourceSegment 列表。
     *
     * <p>编号 = 子切片在上下文中的出现顺序 + 1，与 {@link #buildContextWithinBudget}
     * 生成的 context 中 [n] 一一对应。父块合并单元按子切片数量占用多个连续编号，
     * 引用仍精确落到原始子切片。</p>
     *
     * <p>不去重：即使两段文本相同，在上下文中也是不同编号，需保留独立映射供前端按编号定位原文。</p>
     *
     * @param usedUnits 实际进入上下文的 Prompt 单元（顺序即编号顺序）
     * @param scoreMap  片段引用 → 检索分数（来自 RankedResult，按引用身份匹配）；可为 null
     */
    private List<SourceSegment> buildSourceSegments(List<PromptUnit> usedUnits,
                                                    Map<TextSegment, Double> scoreMap) {
        List<SourceSegment> list = new ArrayList<>();
        int idx = 1;
        for (PromptUnit unit : usedUnits) {
            for (TextSegment seg : unit.children()) {
                String text = seg.text();
                Double score = scoreMap != null ? scoreMap.get(seg) : null;
                Long docId = readDocId(seg);
                list.add(SourceSegment.builder()
                        .index(idx++)
                        .content(text)
                        .source(seg.metadata().getString("source"))
                        .score(score != null ? score : 0.0)
                        .docId(docId)
                        .chunkIndex(readChunkIndex(seg))
                        .category(seg.metadata().getString("category"))
                        .previewUrl(docId != null ? String.format(DOCUMENT_PREVIEW_PATH, docId) : null)
                        .build());
            }
        }
        return list;
    }

    /** top1 精排 logits，未精排时返回 null */
    private Double topRerankScore(List<RankedResult> rankedResults) {
        if (rankedResults == null || rankedResults.isEmpty()) {
            return null;
        }
        return rankedResults.get(0).getRerankScore();
    }

    /** top1 向量余弦相似度，top1 非向量命中时返回 null */
    private Double topVectorScore(List<RankedResult> rankedResults) {
        if (rankedResults == null || rankedResults.isEmpty()) {
            return null;
        }
        return rankedResults.get(0).getVectorScore();
    }

    /** 拒答文案：优先取 Prompt 管理中的 rag.refusal，未配置时使用兜底文案 */
    private String refusalText() {
        String text = promptValueProvider.getText("rag.refusal", DEFAULT_REFUSAL_TEXT);
        return text == null || text.isBlank() ? DEFAULT_REFUSAL_TEXT : text;
    }

    /** 构建片段引用 → 检索分数的映射（IdentityHashMap，按对象引用匹配，避免文本相同导致覆盖） */
    private Map<TextSegment, Double> buildScoreMap(List<RankedResult> rankedResults) {
        Map<TextSegment, Double> map = new IdentityHashMap<>();
        if (rankedResults != null) {
            for (RankedResult r : rankedResults) {
                if (r != null && r.getSegment() != null) {
                    map.put(r.getSegment(), r.getScore());
                }
            }
        }
        return map;
    }

    /** 从 metadata 读取 document_id，兼容 Long / String 两种存储形式，缺失返回 null */
    private Long readDocId(TextSegment seg) {
        Object v = seg.metadata().toMap().get("document_id");
        if (v == null) {
            return null;
        }
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        try {
            return Long.parseLong(v.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 从 metadata 读取 chunk_index，缺失返回 null */
    private Integer readChunkIndex(TextSegment seg) {
        Object v = seg.metadata().toMap().get("chunk_index");
        if (v == null) {
            return null;
        }
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            return Integer.parseInt(v.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 从 LLM 回答正文中提取所有被引用的编号 [n]。
     * 兼容 [1]、[1][2]、[1,2]、[1，2] 等写法。
     */
    private Set<Integer> extractCitedIndexes(String answer) {
        Set<Integer> set = new LinkedHashSet<>();
        if (answer == null || answer.isEmpty()) {
            return set;
        }
        Matcher m = CITATION_BLOCK.matcher(answer);
        while (m.find()) {
            for (String token : m.group(1).split("[,，\\s]+")) {
                if (token.isEmpty()) {
                    continue;
                }
                try {
                    set.add(Integer.parseInt(token.trim()));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return set;
    }

    /**
     * 方案D：按回答中实际引用的编号过滤来源片段，只展示真正被回答引用的 chunk。
     *
     * <p>兜底策略：若回答未标注任何编号（模型未遵循约束），则不过滤，返回全部片段，
     * 避免引用整体丢失，此时降级为"展示全部检索命中"的旧行为。</p>
     *
     * <p>幻觉兜底：若回答标注的编号全部不在片段范围内（模型编造编号），过滤结果为空，
     * 同样降级返回全部候选片段，避免右侧参考来源整块空白。</p>
     */
    private List<SourceSegment> filterByCitations(List<SourceSegment> all, Set<Integer> citedIndexes) {
        if (citedIndexes == null || citedIndexes.isEmpty()) {
            return all;
        }
        List<SourceSegment> filtered = all.stream()
                .filter(s -> s.getIndex() != null && citedIndexes.contains(s.getIndex()))
                .collect(Collectors.toList());
        return filtered.isEmpty() ? all : filtered;
    }

    /**
     * 获取指定消息的命中知识片段
     *
     * @param messageId 由 chatStream 生成的每轮问答唯一标识
     * @param userId    当前登录用户 ID，用于消息归属校验
     * @return 命中片段列表，未命中时返回空列表
     */
    public List<SourceSegment> getSources(String messageId, Long userId) {
        requireLogin(userId);
        if (messageId == null || messageId.isBlank()) {
            return Collections.emptyList();
        }
        LambdaQueryWrapper<ChatHistory> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(ChatHistory::getMessageId, messageId)
                .eq(ChatHistory::getRole, "assistant")
                .last("LIMIT 1");
        ChatHistory record = chatHistoryMapper.selectOne(wrapper);
        if (record == null) {
            return Collections.emptyList();
        }
        // 消息归属校验：防止凭 messageId 读取他人会话的引用片段
        if (record.getUserId() == null || !userId.toString().equals(record.getUserId())) {
            throw new BusinessException(403, "无权访问该消息");
        }
        return getSegmentsFromChat(record);
    }

    /**
     * 方案C：通过 SSE 主动推送来源片段给前端，避免前端再发一次 /sources 请求。
     *
     * @param emitter  SSE 发射器
     * @param segments 来源片段列表（序列化为 JSON 数组）
     * @param name     事件名（首次推全量用 "sources"，过滤后再推一次覆盖前端展示）
     */
    private void sendSourcesEvent(SseEmitter emitter, List<SourceSegment> segments, String name) {
        try {
            emitter.send(SseEmitter.event().name(name).data(Json.toJson(segments)));
        } catch (IOException e) {
            log.warn("SSE 推送 {} 事件失败, 客户端可能已断开", name, e);
        }
    }


    // ==================== 会话历史查询（使用 MyBatis-Plus） ====================

    /**
     * 获取某个会话的历史消息（S7：含归属校验 + kbId 可见性过滤）
     *
     * @param sessionId 会话 ID
     * @param userId    当前登录用户 ID
     */
    public List<ChatMessageDTO> getHistory(String sessionId, Long userId) {
        requireLogin(userId);

        LambdaQueryWrapper<ChatHistory> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(ChatHistory::getSessionId, sessionId)
                .orderByAsc(ChatHistory::getCreateTime);

        List<ChatHistory> list = chatHistoryMapper.selectList(wrapper);

        // 会话归属校验（无消息 404 / 跨用户或无主 403）
        checkSessionOwnership(list, userId);

        // 按知识库可见性过滤（kbId 为 null 的历史数据保留）
        Set<Long> visibleKbIds = new HashSet<>(kbPermissionService.getVisibleKbIds(userId));

        return list.stream()
                .filter(record -> record.getKbId() == null || visibleKbIds.contains(record.getKbId()))
                .map(record -> {
                    ChatMessageDTO dto = new ChatMessageDTO();
                    dto.setRole(record.getRole());
                    dto.setContent(record.getContent());
                    dto.setCreateTime(record.getCreateTime());
                    // 旧字段：仅文件名，保留兼容
                    dto.setSources(getStringListFromChat(record));
                    // 新字段：结构化引用片段（编号/正文快照/预览链接），历史消息可直接渲染角标
                    dto.setSourceSegments(getSegmentsFromChat(record));
                    return dto;
                })
                .collect(Collectors.toList());
    }

    /**
     * 将结构化引用片段序列化为 {@code source_info} 存储内容。
     *
     * <p>正文快照按 {@link #SOURCE_CONTENT_SNAPSHOT_LIMIT} 截断，避免长片段导致行膨胀；
     * 完整正文可在需要时按 {@code chunkId}/{@code docId} 回查。</p>
     */
    private static String serializeSourceSegments(List<SourceSegment> segments) {
        if (segments == null || segments.isEmpty()) {
            return null;
        }
        List<SourceSegment> snapshot = segments.stream()
                .map(s -> SourceSegment.builder()
                        .index(s.getIndex())
                        .content(truncate(s.getContent(), SOURCE_CONTENT_SNAPSHOT_LIMIT))
                        .source(s.getSource())
                        .score(s.getScore())
                        .docId(s.getDocId())
                        .chunkIndex(s.getChunkIndex())
                        .category(s.getCategory())
                        .previewUrl(s.getPreviewUrl())
                        .build())
                .collect(Collectors.toList());
        return Json.toJson(snapshot);
    }

    /**
     * 从 {@code source_info} 解析结构化引用片段，兼容历史旧数据。
     *
     * <p>新格式为 {@code SourceSegment[]} JSON 数组；旧格式为文件名数组
     * {@code ["a.pdf"]}，解析失败时降级为仅含 {@code source} 的片段。</p>
     */
    public static List<SourceSegment> getSegmentsFromChat(ChatHistory chatHistory) {
        if (chatHistory == null) {
            return Collections.emptyList();
        }
        String json = chatHistory.getSourceInfo();
        if (json == null || json.isBlank()) {
            return Collections.emptyList();
        }
        try {
            List<SourceSegment> segments = OBJECT_MAPPER.readValue(json, new TypeReference<List<SourceSegment>>() {});
            return segments != null ? segments : Collections.emptyList();
        } catch (Exception e) {
            // 兼容旧数据：仅文件名数组
            try {
                List<String> names = OBJECT_MAPPER.readValue(json, new TypeReference<List<String>>() {});
                return names.stream()
                        .map(name -> SourceSegment.builder().source(name).build())
                        .collect(Collectors.toList());
            } catch (Exception ignored) {
                return Collections.emptyList();
            }
        }
    }

    private static String truncate(String text, int limit) {
        if (text == null || text.length() <= limit) {
            return text;
        }
        return text.substring(0, limit);
    }
    public static List<String> getStringListFromChat(ChatHistory chatHistory) {
        if (chatHistory == null) {
            return Collections.emptyList();
        }
        String json = chatHistory.getSourceInfo();
        if (json == null || json.isBlank()) {
            return Collections.emptyList();
        }
        try {
            return OBJECT_MAPPER.readValue(json, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            // 解析出错返回空集合，避免业务报错
            return Collections.emptyList();
        }
    }
    /**
     * 获取当前用户的所有会话列表（S7：要求登录，并按知识库可见性过滤）
     *
     * @param userId 当前登录用户 ID
     */
    public List<ChatSessionDTO> getSessions(Long userId) {
        requireLogin(userId);

        List<Map<String, Object>> rows = chatHistoryMapper.selectSessionList(userId.toString());

        Set<Long> visibleKbIds = new HashSet<>(kbPermissionService.getVisibleKbIds(userId));

        return rows.stream()
                .filter(row -> {
                    Object kbIdObj = row.get("kb_id");
                    if (kbIdObj == null) {
                        return true; // 历史数据（无 kb_id）保留
                    }
                    Long kbId = ((Number) kbIdObj).longValue();
                    return visibleKbIds.contains(kbId);
                })
                .map(row -> {
                    String sessionId = String.valueOf(row.get("session_id"));
                    String lastContent = row.get("last_content") != null
                            ? String.valueOf(row.get("last_content"))
                            : null;
                    // 摘要需剥离回答正文中的引用编号（[1]、[1,2]、[1，2]），避免列表预览残缺
                    String cleaned = lastContent != null
                            ? lastContent.replaceAll("\\[(\\d+(?:\\s*[,，]\\s*\\d+)*)\\]", "")
                            : null;
                    String preview = cleaned != null && cleaned.length() > 20
                            ? cleaned.substring(0, 20) + "..."
                            : cleaned;

                    Object lastActive = row.get("last_active");
                    java.time.LocalDateTime lastActiveTime = lastActive != null
                            ? ((java.sql.Timestamp) lastActive).toLocalDateTime()
                            : null;

                    Object kbIdObj = row.get("kb_id");
                    Long kbId = kbIdObj != null ? ((Number) kbIdObj).longValue() : null;

                    return new ChatSessionDTO(
                            sessionId,
                            (preview != null && !preview.isBlank()) ? preview : "空会话",
                            lastActiveTime,
                            kbId
                    );
                })
                .collect(Collectors.toList());
    }

    /**
     * 删除某个会话及其所有消息（S7：新增归属校验）
     *
     * @param sessionId 会话 ID
     * @param userId    当前登录用户 ID
     */
    public void deleteSession(String sessionId, Long userId) {
        requireLogin(userId);

        LambdaQueryWrapper<ChatHistory> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(ChatHistory::getSessionId, sessionId);
        List<ChatHistory> list = chatHistoryMapper.selectList(wrapper);

        checkSessionOwnership(list, userId);

        // 使用 MyBatis-Plus 删除
        chatHistoryMapper.delete(wrapper);

        // 清除内存中的 ChatMemory
        chatMemoryCache.invalidate(sessionId);
        // 清除 ChatMemoryStore 中的记录
        chatMemoryStore.deleteMessages(sessionId);

        log.info("已删除会话: {}", sessionId);
    }

    /**
     * 删除当前登录用户的所有历史会话（S7：强制删除自己的会话，忽略前端 userId 参数）
     *
     * @param userId 当前登录用户 ID
     */
    public void deleteAllSessions(Long userId) {
        requireLogin(userId);
        String uid = userId.toString();

        // 按用户删除：先查该用户的所有 sessionId，再逐条清理
        LambdaQueryWrapper<ChatHistory> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.select(ChatHistory::getSessionId)
                .eq(ChatHistory::getUserId, uid)
                .groupBy(ChatHistory::getSessionId);
        List<String> sessionIds = chatHistoryMapper.selectList(queryWrapper).stream()
                .map(ChatHistory::getSessionId)
                .distinct()
                .collect(Collectors.toList());

        // 删除数据库记录
        LambdaQueryWrapper<ChatHistory> deleteWrapper = new LambdaQueryWrapper<>();
        deleteWrapper.eq(ChatHistory::getUserId, uid);
        chatHistoryMapper.delete(deleteWrapper);

        // 清除缓存
        for (String sessionId : sessionIds) {
            chatMemoryCache.invalidate(sessionId);
            chatMemoryStore.deleteMessages(sessionId);
        }

        log.info("已删除用户 {} 的历史会话，共 {} 个会话", uid, sessionIds.size());
    }

    /**
     * 登录校验：未登录时抛出 401。
     */
    private void requireLogin(Long userId) {
        if (userId == null) {
            throw new BusinessException(401, "未登录");
        }
    }

    /**
     * 会话归属校验（S7）：
     * <ul>
     *   <li>无任何消息 → 404 会话不存在</li>
     *   <li>存在属于其他用户的消息，或全部消息无主（匿名）→ 403 无权访问该会话</li>
     * </ul>
     */
    private void checkSessionOwnership(List<ChatHistory> list, Long userId) {
        if (list.isEmpty()) {
            throw new BusinessException(404, "会话不存在");
        }
        String currentUserId = userId.toString();
        boolean hasOwner = false;
        for (ChatHistory record : list) {
            if (record.getUserId() != null) {
                hasOwner = true;
                if (!currentUserId.equals(record.getUserId())) {
                    throw new BusinessException(403, "无权访问该会话");
                }
            }
        }
        if (!hasOwner) {
            throw new BusinessException(403, "无权访问该会话");
        }
    }

    // ==================== 搜索接口（不变） ====================
    public List<SearchResult> search(String query, int topK) {
        log.info("搜索查询: {}", query);
        // 与检索链保持同一查询口径：BGE 系列 query 侧需要拼接检索指令
        Response<Embedding> queryEmbeddingResponse = embeddingModel.embed(
                QueryInstruction.apply(paramValueProvider, query));
        Embedding queryEmbedding = queryEmbeddingResponse.content();

        EmbeddingSearchRequest searchRequest = EmbeddingSearchRequest.builder()
                .queryEmbedding(queryEmbedding)
                .maxResults(topK)
                .build();

        EmbeddingSearchResult<TextSegment> searchResult = embeddingStore.search(searchRequest);

        return searchResult.matches().stream()
                .map(match -> {
                    Object source = match.embedded().metadata().getString("source");
                    return new SearchResult(
                            match.embedded().text(),
                            match.score(),
                            source != null ? source.toString() : "未知来源"
                    );
                })
                .collect(Collectors.toList());
    }

    // ==================== 辅助方法 ====================

    /**
     * LLM 调用包装（手动计时，Spring AOP 不支持 private 方法拦截）
     */
    private String callLLM(List<ChatMessage> messages, String sessionId, Long userId, Long kbId) {
        long start = System.currentTimeMillis();
        log.info("LLM 调用 | 发送内容: {}", messages);
        ChatResponse response = chatModelProvider.chat().chat(messages);

        long elapsed = System.currentTimeMillis() - start;
        log.info("[Timed] LLM 生成 | 耗时: {}ms", elapsed);
        String answer = response.aiMessage() == null ? null : response.aiMessage().text();
        recordChatUsage(response, messages, answer, elapsed, sessionId, userId, kbId);
        return answer;
    }

    /**
     * 记录一次对话调用的 token 消耗。
     *
     * <p>优先使用模型返回的真实 usage；缺失（如供应商未回传）时按本地估算兜底，
     * 并标记 {@code isEstimated=true}，避免看板把估算值当作账单值。</p>
     */
    private void recordChatUsage(ChatResponse response, List<ChatMessage> messages, String answer,
                                 long latencyMs, String sessionId, Long userId, Long kbId) {
        try {
            ModelProfile profile = chatModelProvider.currentProfile(ModelBizType.CHAT);
            TokenUsage usage = response == null ? null : response.tokenUsage();

            int prompt;
            int completion;
            int total;
            boolean estimated;
            if (usage != null && usage.totalTokenCount() != null) {
                prompt = usage.inputTokenCount() == null ? 0 : usage.inputTokenCount();
                completion = usage.outputTokenCount() == null ? 0 : usage.outputTokenCount();
                total = usage.totalTokenCount();
                estimated = false;
            } else {
                prompt = estimateMessagesTokenCount(messages);
                completion = answer == null ? 0 : tokenCountEstimator.estimateTokenCountInText(answer);
                total = prompt + completion;
                estimated = true;
            }

            String modelName = (response != null && response.modelName() != null)
                    ? response.modelName()
                    : (profile == null ? null : profile.getModelName());

            tokenUsageRecorder.record(TokenUsageLog.builder()
                    .bizType("CHAT")
                    .provider(profile == null ? "BOOTSTRAP" : profile.getProvider().name())
                    .modelName(modelName)
                    .isCloud(profile == null || profile.getProvider() != ModelProviderType.OLLAMA)
                    .isEstimated(estimated)
                    .promptTokens(prompt)
                    .completionTokens(completion)
                    .totalTokens(total)
                    .latencyMs(latencyMs)
                    .success(true)
                    .refId(sessionId)
                    .kbId(kbId)
                    .userId(userId == null ? null : userId.toString())
                    .build());

            log.info("Token 计量(CHAT): prompt={}, completion={}, total={}, estimated={}",
                    prompt, completion, total, estimated);
        } catch (Exception e) {
            log.warn("Token 计量失败(CHAT): {}", e.getMessage());
        }
    }

    private static final String DEFAULT_USER_PROMPT_TEMPLATE = """
            【参考资料】
            {{context}}

            【问题】{{question}}""";

    private String buildPrompt(String context, String question) {
        // 从 DB APPLIED 版本读取 rag.user 模板，取不到时回退硬编码 DEFAULT_USER_PROMPT_TEMPLATE。
        // 使用 {{var}} 字面替换而非 String.format，避免模板含 % 时抛格式异常。
        return promptValueProvider.getAndRender("rag.user", DEFAULT_USER_PROMPT_TEMPLATE,
                Map.of("context", context == null ? "" : context,
                        "question", question == null ? "" : question));
    }

    // ==================== Token 预算控制方法 ====================

    /**
     * "三明治"布局重排：最相关片段放首尾，一般片段放中间
     * <p>输入已按分数降序排列，输出为 [0, 2, 4, ..., 5, 3, 1] 的交叉排列：
     * 偶数索引（0,2,4...）放前面，奇数索引倒序（...,3,1）放后面，
     * 确保最相关的两个片段占据首尾高关注位置，缓解 LLM "lost in the middle" 问题。</p>
     */
    private List<PromptUnit> sandwichOrder(List<PromptUnit> units) {
        if (units.size() <= 2) return new ArrayList<>(units);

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

    /**
     * 生产链路改写策略覆盖：默认交给 QueryRouter 自动判定；关闭自动路由时回退为强制 SIMPLE_REWRITE。
     */
    private RewriteStrategyEnum rewriteStrategyOverride() {
        boolean autoRoute = paramValueProvider.getBoolean("queryRewrite.router.autoRouteEnabled", true);
        return autoRoute ? null : RewriteStrategyEnum.SIMPLE_REWRITE;
    }

    /**
     * 多子查询检索：委托检索协调器完成「各子查询混合检索 → 合并去重 → 统一精排」
     *
     * <p>每个子查询分配 topK/subQueries.size() 个召回配额，合并后按片段文本去重，
     * 只执行一次 Rerank 精排与后处理，避免重复精排放大延迟。
     * 回滚开关为参数管理 retrieval.multiQuerySingleRerank。</p>
     */
    private List<RankedResult> multiQueryRetrieve(
            String rerankQuery, List<String> subQueries, int totalTopK, double minScore,
            List<String> expandKeywords, Set<Long> kbIds) {
        return retrievalCoordinator.retrieveSegmentsMultiQuery(
                rerankQuery, subQueries, totalTopK, minScore, expandKeywords, kbIds);
    }

    /**
     * 解析本轮问答的检索范围（知识库隔离兜底）。
     *
     * <p>显式传入 kbId 时校验当前用户是否有 VIEWER 权限，通过后仅在该知识库内检索；
     * 未传入 kbId 时回退到当前用户可见的知识库集合（成员/创建者/公开），
     * 避免越权检索到无权访问的知识库。</p>
     *
     * @param userId 当前用户 ID（可为 null）
     * @param kbId   前端显式传入的知识库 ID（可为 null）
     * @return 允许检索的知识库 ID 集合；无任何可见知识库时返回空集合
     */
    private Set<Long> resolveSearchScope(Long userId, Long kbId) {
        if (kbId != null) {
            kbPermissionService.checkPermission(userId, kbId, Role.VIEWER);
            return Set.of(kbId);
        }
        return new HashSet<>(kbPermissionService.getVisibleKbIds(userId));
    }

    private ContextBuildResult buildContextWithinBudget(List<PromptUnit> units, int maxTokens, int maxChunks) {
        if (units == null || units.isEmpty()) {
            return new ContextBuildResult("", 0, 0, List.of());
        }

        StringBuilder contextBuilder = new StringBuilder();
        List<PromptUnit> usedList = new ArrayList<>();
        int usedTokens = 0;
        int usedSegments = 0;
        String separator = "\n\n";
        int separatorTokens = tokenCountEstimator.estimateTokenCountInText(separator);

        // 条数硬上限：units 已按相关性降序，先截取 top maxChunks 再做三明治重排；
        // 取 top N 由条数决定，token 预算在此基础上做二次精修。maxChunks<=0 表示不限制条数。
        List<PromptUnit> pool = units;
        if (maxChunks > 0 && pool.size() > maxChunks) {
            pool = new ArrayList<>(pool.subList(0, maxChunks));
        }
        List<PromptUnit> ordered = sandwichOrder(pool);
        int nextIndex = 1; // 分配给下一个子切片的引用编号 [n]
        for (PromptUnit unit : ordered) {
            TextSegment promptSegment = unit.promptSegment();
            String text = promptSegment.text();
            int childCount = Math.max(1, unit.children().size());
            String blockHeader = buildBlockHeader(nextIndex, childCount, promptSegment);
            String candidate = blockHeader + text;
            int candidateTokens = tokenCountEstimator.estimateTokenCountInText(candidate);
            boolean firstBlock = usedList.isEmpty();
            int totalAddTokens = candidateTokens + (firstBlock ? 0 : separatorTokens);

            if (usedTokens + totalAddTokens <= maxTokens) {
                if (!firstBlock) {
                    contextBuilder.append(separator);
                }
                contextBuilder.append(candidate);
                usedTokens += totalAddTokens;
                usedList.add(unit);
                nextIndex += childCount;
                usedSegments += childCount;
            } else {
                int remainingTokens = maxTokens - usedTokens - (firstBlock ? 0 : separatorTokens);
                int headerTokens = tokenCountEstimator.estimateTokenCountInText(blockHeader);
                // 剩余预算需足以放下编号头 + 至少 50 token 的正文才值得截断塞入
                if (remainingTokens > headerTokens + 50) {
                    if (!firstBlock) {
                        contextBuilder.append(separator);
                    }
                    String truncated = truncateByTokenBudget(text, remainingTokens - headerTokens);
                    contextBuilder.append(blockHeader).append(truncated);
                    usedTokens += tokenCountEstimator.estimateTokenCountInText(blockHeader + truncated)
                            + (firstBlock ? 0 : separatorTokens);
                    usedList.add(unit);
                    nextIndex += childCount;
                    usedSegments += childCount;
                }
                break;
            }
        }

        return new ContextBuildResult(contextBuilder.toString(), usedSegments, usedTokens, usedList);
    }

    /**
     * 构建上下文档编号头。
     *
     * <p>父块合并后一个块对应多个子切片，编号头按子切片数量生成（如 {@code [3][4]}），
     * 保证回答里的 [n] 与来源列表的编号 1:1 对应，引用仍可精确定位到原始子切片。</p>
     */
    private String buildBlockHeader(int startIndex, int childCount, TextSegment promptSegment) {
        StringBuilder header = new StringBuilder();
        for (int i = 0; i < childCount; i++) {
            header.append('[').append(startIndex + i).append(']');
        }
        return header.append(" 来源：").append(sourceLabelOf(promptSegment)).append('\n').toString();
    }

    /**
     * 取片段在提示词中展示的来源标签（优先 metadata.source，兜底"未知来源"）
     */
    private String sourceLabelOf(TextSegment seg) {
        String source = seg.metadata().getString("source");
        return (source == null || source.isBlank()) ? "未知来源" : source;
    }

    /**
     * <h3>按 Token 预算截断文本</h3>
     *
     * <p>从文本中逐字符累加，直到 token 数接近预算上限。
     * 截断位置优先选择句子边界（句号、问号、感叹号、换行符），
     * 避免在词语中间截断导致语义不完整。</p>
     *
     * @param text      原始文本
     * @param maxTokens token 预算上限
     * @return 截断后的文本
     */
    private String truncateByTokenBudget(String text, int maxTokens) {
        if (text == null || text.isEmpty() || maxTokens <= 0) {
            return "";
        }

        // 0. 快速检查整体是否满足
        int totalTokens = tokenCountEstimator.estimateTokenCountInText(text);
        if (totalTokens <= maxTokens) {
            return text;
        }

        // 1. 尝试按段落截断（优先）
        List<Integer> paragraphBoundaries = findParagraphBoundaries(text);
        if (!paragraphBoundaries.isEmpty()) {
            String result = truncateAtBoundaries(text, paragraphBoundaries, maxTokens);
            if (result != null) {
                return result; // 成功按段落截断
            }
            // 如果段落边界全部超出预算，继续尝试句子级
        }

        // 2. 尝试按句子截断（次优）
        List<Integer> sentenceBoundaries = findSentenceBoundaries(text);
        if (!sentenceBoundaries.isEmpty()) {
            String result = truncateAtBoundaries(text, sentenceBoundaries, maxTokens);
            if (result != null) {
                return result; // 成功按句子截断
            }
            // 如果句子边界也全部超出，回退到字符截断
        }

        // 3. 最终回退：按字符二分截断
        return binarySearchTruncate(text, maxTokens);
    }

    /**
     * 寻找段落边界（连续两个换行符的结束位置）
     * 支持 \n\n 和 \r\n\r\n
     */
    private List<Integer> findParagraphBoundaries(String text) {
        List<Integer> boundaries = new ArrayList<>();
        int len = text.length();
        int i = 0;
        while (i < len) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r') {
                // 检查是否有连续两个换行符
                if (i + 1 < len) {
                    char next = text.charAt(i + 1);
                    if ((c == '\n' && next == '\n') || (c == '\r' && next == '\n' && i + 2 < len && text.charAt(i + 2) == '\n')) {
                        // 找到段落结束位置（即第二个换行符的索引）
                        int endIdx;
                        if (c == '\r') {
                            // \r\n\r\n 模式，结束在第三个 \n 的索引? 实际是两个换行符，我们取第二个 \n 的位置
                            endIdx = i + 3; // \r\n\r\n 的最后一个字符索引
                        } else {
                            endIdx = i + 1; // \n\n 的第二个 \n
                        }
                        boundaries.add(endIdx);
                        // 跳过这段，避免重复
                        i = endIdx + 1;
                        continue;
                    }
                }
            }
            i++;
        }
        return boundaries;
    }

    /**
     * 寻找句子边界（中英文标点 + 换行符）
     */
    private List<Integer> findSentenceBoundaries(String text) {
        List<Integer> boundaries = new ArrayList<>();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '。' || c == '？' || c == '！' || c == '.' || c == '?' || c == '!'
                    || c == '\n' || c == '；' || c == ';') {
                boundaries.add(i);
            }
        }
        return boundaries;
    }

    /**
     * 在候选边界列表中，用二分查找找 ≤ maxTokens 的最大边界，返回截断后的子串
     * 如果找不到任何边界 ≤ maxTokens，返回 null
     */
    private String truncateAtBoundaries(String text, List<Integer> boundaries, int maxTokens) {
        int low = 0, high = boundaries.size() - 1;
        int bestIdx = -1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            int pos = boundaries.get(mid);
            // 截断到 pos+1（包含标点/换行符）
            String candidate = text.substring(0, pos + 1);
            int tokenCount = tokenCountEstimator.estimateTokenCountInText(candidate);
            if (tokenCount <= maxTokens) {
                bestIdx = mid;
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        if (bestIdx != -1) {
            return text.substring(0, boundaries.get(bestIdx) + 1);
        }
        return null; // 没有合适的边界
    }

    /**
     * 最终回退：按字符二分截断（保证不切断字符）
     */
    private String binarySearchTruncate(String text, int maxTokens) {
        int low = 0, high = text.length();
        int bestLen = 0;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            String sub = text.substring(0, mid);
            int tokenCount = tokenCountEstimator.estimateTokenCountInText(sub);
            if (tokenCount <= maxTokens) {
                bestLen = mid;
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        return text.substring(0, bestLen);
    }

    /**
     * <h3>按 Token 预算截断历史消息</h3>
     *
     * <p>从历史消息列表尾部向前遍历，累加 token 不超过预算。
     * 超出预算时停止，只保留最近的高质量历史消息。
     * assistant 消息在截断前先压缩到 {@code maxAssistantHistoryChars} 字符。</p>
     *
     * @param messages  完整的历史消息列表
     * @param maxTokens token 预算上限
     * @return 截断后的历史消息列表
     */
    private List<ChatMessage> truncateHistoryByTokenBudget(List<ChatMessage> messages, int maxTokens) {
        if (messages == null || messages.isEmpty()) {
            return Collections.emptyList();
        }

        List<ChatMessage> result = new ArrayList<>();
        int usedTokens = 0;
        // 历史回答截断字符数支持参数管理动态调节，未配置时回退 yml
        int assistantCharLimit = paramValueProvider.getInt("chat.maxAssistantHistoryChars", maxAssistantHistoryChars);

        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessage msg = messages.get(i);
            String content = extractMessageText(msg);

            if (msg instanceof AiMessage && content != null && content.length() > assistantCharLimit) {
                content = content.substring(0, assistantCharLimit);
                msg = AiMessage.from(content);
            }

            int msgTokens = tokenCountEstimator.estimateTokenCountInText(content != null ? content : "");
            if (usedTokens + msgTokens > maxTokens) {
                break;
            }
            usedTokens += msgTokens;
            result.add(0, msg);
        }

        return result;
    }

    /**
     * 提取 ChatMessage 的文本内容
     */
    private String extractMessageText(ChatMessage msg) {
        if (msg instanceof AiMessage) {
            return ((AiMessage) msg).text();
        } else if (msg instanceof UserMessage) {
            return ((UserMessage) msg).singleText();
        } else if (msg instanceof SystemMessage) {
            return ((SystemMessage) msg).text();
        }
        return "";
    }

    /**
     * 估算消息列表的总 token 数
     */
    private int estimateMessagesTokenCount(List<ChatMessage> messages) {
        int total = 0;
        for (ChatMessage msg : messages) {
            total += tokenCountEstimator.estimateTokenCountInText(extractMessageText(msg));
        }
        return total;
    }

    /**
     * 上下文构建结果
     *
     * @param context         已带 [n] 编号与来源标注的上下文文本
     * @param usedSegments    实际进入上下文的子切片数量（父块单元按其子切片数计数）
     * @param usedTokens      上下文消耗的 token 数
     * @param usedUnits       实际进入上下文的 Prompt 单元，顺序与 context 中的 [n] 编号一一对应
     */
    private record ContextBuildResult(String context, int usedSegments, int usedTokens,
                                      List<PromptUnit> usedUnits) {
    }
}