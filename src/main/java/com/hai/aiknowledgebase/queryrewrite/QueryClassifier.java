package com.hai.aiknowledgebase.queryrewrite;

import com.hai.aiknowledgebase.service.ParamValueProvider;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 查询文本特征检测器
 *
 * <p>Router、RewriteService 和 LlmQueryRewriter 都需要判断"这条查询是不是完整问句 / 短查询 /
 * 含指代词"，这些判定规则集中在一处，避免两边各自维护一份逻辑出现漂移。</p>
 *
 * <p>所有判定规则均通过 {@link ParamValueProvider} 支持热更新，取不到时回退到代码内置默认值。
 * 参数键命名：</p>
 * <ul>
 *   <li>{@code queryRewrite.router.pronounRegex} — 指代词正则</li>
 *   <li>{@code queryRewrite.router.shortQueryLen} — 短查询字数阈值（int）</li>
 *   <li>{@code queryRewrite.router.questionMarkers} — 问句标记词，逗号分隔</li>
 *   <li>{@code queryRewrite.router.comparisonMarkers} — 对比/辨析标记词，逗号分隔</li>
 * </ul>
 */
@Slf4j
@Component
public class QueryClassifier {

    // ==================== 代码内置默认值（参数管理未命中时的兜底） ====================

    /** 短查询阈值：少于此字数视为"可能不需要改写" */
    private static final int DEFAULT_SHORT_QUERY_LEN = 15;

    /** 问句触发词：命中任意一个说明这条查询是自洽问句，改写收益极低 */
    private static final String[] DEFAULT_QUESTION_MARKERS = {
            "哪些", "什么", "为什么", "如何", "怎样", "怎么",
            "是否", "多少", "请问", "有没有", "能不能", "可不可以",
            "还是", "以及", "分别", "啥"
    };

    /** 对比/辨析标记词：命中时即使是完整问句，仍交给 LLM 拆分 */
    private static final String[] DEFAULT_COMPARISON_MARKERS = {
            "对比", "区别", "不同", "差异", "还是"
    };

    /** 指代词正则：检测"它/这个/那个/上面/前面/这里/那里/这些/那些/该/其"等 */
    private static final String DEFAULT_PRONOUN_REGEX =
            "它(?:们)?|上面|前面|这里|那里|这些|那些|" +
            "该(?:文档|文件|系统|项目|功能|模块|方法|类|接口|服务|配置|组件)?|" +
            "其(?:中)?|这(?:个|些)?|那(?:个|些)?";

    // ==================== 依赖注入 ====================

    private final ParamValueProvider paramValueProvider;

    public QueryClassifier(ParamValueProvider paramValueProvider) {
        this.paramValueProvider = paramValueProvider;
    }

    // ==================== 规则读取（每次判定动态取，热更生效） ====================

    private int shortQueryLen() {
        return paramValueProvider.getInt("queryRewrite.router.shortQueryLen", DEFAULT_SHORT_QUERY_LEN);
    }

    private String[] questionMarkers() {
        String v = paramValueProvider.getString("queryRewrite.router.questionMarkers", null);
        if (v == null || v.isBlank()) {
            return DEFAULT_QUESTION_MARKERS;
        }
        return splitAndTrim(v);
    }

    private String[] comparisonMarkers() {
        String v = paramValueProvider.getString("queryRewrite.router.comparisonMarkers", null);
        if (v == null || v.isBlank()) {
            return DEFAULT_COMPARISON_MARKERS;
        }
        return splitAndTrim(v);
    }

    private Pattern pronounPattern() {
        String regex = paramValueProvider.getString("queryRewrite.router.pronounRegex", DEFAULT_PRONOUN_REGEX);
        try {
            return Pattern.compile(regex);
        } catch (Exception e) {
            log.warn("指代词正则配置无效，回退默认正则: {}", e.getMessage());
            return Pattern.compile(DEFAULT_PRONOUN_REGEX);
        }
    }

    private static String[] splitAndTrim(String raw) {
        return Arrays.stream(raw.split("[,，]"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toArray(String[]::new);
    }

    // ==================== 对外判定方法 ====================

    /**
     * 是否短查询（纯字数判定，不看语义）
     */
    public boolean isShortQuery(String query) {
        return query != null && query.length() < shortQueryLen();
    }

    /**
     * 是否含指代词（Router 用来判定 RESOLVE_ONLY）
     */
    public boolean containsPronouns(String query) {
        return query != null && pronounPattern().matcher(query).find();
    }

    /**
     * 是否已是自洽的完整问句
     *
     * <p>完整问句（尤其考题题干、带"哪些/如何"的长问句）改写收益低，
     * 小模型反而容易截断题干，因此直接使用原查询。</p>
     *
     * <p>例外：明确要求对比/辨析的查询仍交给 LLM 拆分（如"A 和 B 的区别"）。</p>
     */
    public boolean isSelfContainedQuestion(String query) {
        if (query == null || query.length() < 20) {
            return false;
        }
        // 明确要求对比/辨析的查询仍交给 LLM 拆分
        for (String marker : comparisonMarkers()) {
            if (query.contains(marker)) {
                return false;
            }
        }
        for (String marker : questionMarkers()) {
            if (query.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 是否完全不需要改写（Router 的 DIRECT 判定）
     *
     * <p>无历史 + 无指代 + (短查询 OR 完整问句) → DIRECT</p>
     *
     * @param query      纠错后的查询
     * @param hasHistory 是否有对话历史
     * @param hasPronoun 是否含指代词
     */
    public boolean noRewriteNeeded(String query, boolean hasHistory, boolean hasPronoun) {
        if (hasHistory || hasPronoun) {
            return false;
        }
        return isShortQuery(query) || isSelfContainedQuestion(query);
    }
}
