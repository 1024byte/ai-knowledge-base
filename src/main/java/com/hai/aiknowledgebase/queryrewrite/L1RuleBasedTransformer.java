package com.hai.aiknowledgebase.queryrewrite;

import com.hai.aiknowledgebase.dto.QueryRewriteResult;
import com.hai.aiknowledgebase.dto.RewritePath;
import com.hai.aiknowledgebase.queryrewrite.word.Candidate;
import com.hai.aiknowledgebase.queryrewrite.word.Interval;
import com.hai.aiknowledgebase.queryrewrite.word.Replacement;
import com.hai.aiknowledgebase.service.ChineseTokenizerService;
import com.hai.aiknowledgebase.service.QueryRewriteConfigLoader;
import com.hai.aiknowledgebase.service.QueryRewriteConfigLoader.MappingRule;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * L1 层改写服务（规则改写）
 *
 * <h3>处理流程</h3>
 * <ol>
 *   <li><b>归一化规则</b>：命中后把原词替换为标准词（如 讲稿 → 讲义）</li>
 *   <li><b>追加规则</b>：命中后在原词后追加限定串（如 API → API 接口），已追加过则跳过</li>
 *   <li><b>排除关键词提取</b>：正则匹配"不包含/除了/不要"等模式</li>
 *   <li><b>置信度计算</b>：取实际生效规则的最高置信度；无命中 → 0.50</li>
 * </ol>
 *
 * <h3>匹配规则</h3>
 * <ul>
 *   <li>英文/数字 key：按词边界匹配，且大小写不敏感，避免 API 命中 OpenAPI</li>
 *   <li>中文 key：要求与分词结果中的完整 token 一致</li>
 *   <li>同一区间只允许一条规则生效，key 长者优先</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class L1RuleBasedTransformer {

    /** 仅由英文字母、数字、下划线组成的 key 走词边界匹配 */
    private static final Pattern ASCII_KEY = Pattern.compile("[A-Za-z0-9_]+");

    private final QueryRewriteConfigLoader configLoader;
    private final KeywordsUtils keywordsUtils;
    private final ChineseTokenizerService tokenizerService;

    /**
     * L1 规则改写：固定映射替换/追加 + 排除关键词提取
     *
     * @param query 原始查询文本（已 trim）
     * @return L1 改写结果
     */
    public QueryRewriteResult applyRuleRewrite(String query) {
        List<Candidate> candidates = buildCandidates();

        List<Replacement> replacements = new ArrayList<>();
        List<Interval> occupiedIntervals = new ArrayList<>();
        double confidence = 0.0;
        Set<String> chineseTokens = null;

        // ========== 1. 匹配 + 区间占用检测 ==========

        for (Candidate candidate : candidates) {
            String key = candidate.key;
            boolean asciiKey = isAsciiKey(key);

            if (!asciiKey) {
                // 中文 key 必须与分词后的完整 token 一致，避免"讲稿集"被部分替换
                if (!query.contains(key)) continue;
                if (chineseTokens == null) {
                    chineseTokens = new HashSet<>(tokenizerService.tokenize(query, false));
                }
                if (!chineseTokens.contains(key)) continue;
            }

            int index = findMatch(query, key, asciiKey, 0);
            while (index >= 0) {
                int end = index + key.length();

                if (!isOverlapping(occupiedIntervals, index, end)) {
                    String replacement;
                    if (candidate.expand) {
                        // 已经追加过则跳过，避免"专升本 3500词"再次被追加
                        if (alreadyExpanded(query, end, candidate.replacement)) break;
                        replacement = query.substring(index, end) + candidate.replacement;
                    } else {
                        replacement = candidate.replacement;
                    }
                    occupiedIntervals.add(new Interval(index, end));
                    replacements.add(new Replacement(index, end, replacement));
                    confidence = Math.max(confidence, candidate.confidence);
                    break;
                }
                index = findMatch(query, key, asciiKey, index + 1);
            }
        }

        // ========== 2. 执行替换（从后往前，避免下标错位） ==========

        replacements.sort((a, b) -> Integer.compare(b.start, a.start));

        StringBuilder resultBuilder = new StringBuilder(query);
        for (Replacement r : replacements) {
            resultBuilder.replace(r.start, r.end, r.replacement);
        }
        String result = resultBuilder.toString();

        // ========== 3. 排除关键词提取 ==========

        List<String> excludeKeywords = keywordsUtils.extractExcludeKeywords(query);

        return QueryRewriteResult.builder()
                .rewrittenQuery(result)
                .expandKeywords(Collections.emptyList())
                .excludeKeywords(excludeKeywords)
                .confidence(confidence > 0.0 ? confidence : 0.50)
                .path(RewritePath.L1_RULE)
                .build();
    }

    /** 合并归一化与追加规则，按 key 长度降序，保证长词优先。 */
    private List<Candidate> buildCandidates() {
        List<Candidate> candidates = new ArrayList<>();
        for (MappingRule rule : configLoader.getNormalizeRules()) {
            candidates.add(new Candidate(rule.from(), rule.to(), false, rule.confidence()));
        }
        for (MappingRule rule : configLoader.getExpandRules()) {
            candidates.add(new Candidate(rule.from(), rule.to(), true, rule.confidence()));
        }
        candidates.sort((a, b) -> Integer.compare(b.key.length(), a.key.length()));
        return candidates;
    }

    private boolean isAsciiKey(String key) {
        return ASCII_KEY.matcher(key).matches();
    }

    /**
     * 查找 key 在 query 中的匹配位置。
     *
     * <p>英文/数字 key 使用词边界正则并忽略大小写；中文 key 使用普通子串查找，
     * 调用方已通过分词保证整词匹配。</p>
     */
    private int findMatch(String query, String key, boolean asciiKey, int from) {
        if (!asciiKey) {
            return query.indexOf(key, from);
        }
        Pattern pattern = Pattern.compile(
                "(?<![A-Za-z0-9_])" + Pattern.quote(key) + "(?![A-Za-z0-9_])",
                Pattern.CASE_INSENSITIVE);
        Matcher matcher = pattern.matcher(query);
        return matcher.find(from) ? matcher.start() : -1;
    }

    /** 判断 end 之后的文本是否已经以追加串开头（忽略空白差异），用于保证追加规则幂等。 */
    private boolean alreadyExpanded(String query, int end, String append) {
        String rest = query.substring(end).replaceFirst("^\\s+", "");
        return rest.startsWith(append.trim());
    }

    /**
     * 检查区间是否与任何已占用区间重叠
     *
     * <p>两个区间 [start1, end1) 和 [start2, end2) 不重叠的条件是：
     * end1 ≤ start2 或 start1 ≥ end2。取反即为重叠条件。</p>
     *
     * @param intervals 已占用区间列表
     * @param start     待检查的起始位置（含）
     * @param end       待检查的结束位置（不含）
     * @return true 表示与至少一个已占用区间重叠
     */
    private boolean isOverlapping(List<Interval> intervals, int start, int end) {
        for (Interval interval : intervals) {
            if (!(end <= interval.start || start >= interval.end)) {
                return true;
            }
        }
        return false;
    }
}
