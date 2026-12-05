package com.hai.aiknowledgebase.queryrewrite;

import com.hai.aiknowledgebase.dto.CustomChatMessage;
import com.hai.aiknowledgebase.dto.RewriteStrategyEnum;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 按需改写路由分类器
 *
 * <p>根据查询特征判定应执行的改写策略。目标：让改写只在该用的时候用，
 * 避免对简单短查询、无歧义实体名等场景做无意义的 LLM 调用。</p>
 *
 * <h3>三条路径</h3>
 * <ul>
 *   <li>{@link RewriteStrategyEnum#DIRECT} — 跳过改写：无历史 + 无指代 + (短查询 OR 完整问句)。
 *       这类查询改写收益极低，小模型反而容易截断题干或过度展开。</li>
 *   <li>{@link RewriteStrategyEnum#RESOLVE_ONLY} — 纠错 + 指代消解：有历史 + 含指代词。
 *       指代消解本身就是刚需，但消解后直接检索，不再调 LLM 改写。</li>
 *   <li>{@link RewriteStrategyEnum#SIMPLE_REWRITE} — 纠错 + 消解（可选）+ LLM 改写。
 *       其余所有情况。</li>
 * </ul>
 *
 * <p>所有特征判定（指代词、短查询、完整问句、对比标记词）统一委托给
 * {@link QueryClassifier}，避免 Router、RewriteService、LlmQueryRewriter 各自维护一份规则。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class QueryRouter {

    private final QueryClassifier classifier;

    /**
     * 路由策略选择
     *
     * @param query   纠错后的查询
     * @param history 对话历史（可为空）
     * @return 应执行的改写策略
     */
    public RewriteStrategyEnum route(String query, List<CustomChatMessage> history) {
        boolean hasHistory = history != null && !history.isEmpty();
        boolean hasPronoun = classifier.containsPronouns(query);

        // 第一优先级：有历史且有指代词 → 只消解
        if (hasHistory && hasPronoun) {
            return RewriteStrategyEnum.RESOLVE_ONLY;
        }

        // 第二优先级：完全不需要改写 → DIRECT
        if (classifier.noRewriteNeeded(query, hasHistory, hasPronoun)) {
            return RewriteStrategyEnum.DIRECT;
        }

        // 其余情况：默认走完整改写
        return RewriteStrategyEnum.SIMPLE_REWRITE;
    }
}
