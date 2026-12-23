package com.hai.aiknowledgebase.service;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 自动生成 Case 的质检器：识别"问题直接照抄原文关键词"的泄露风险。
 *
 * <p>背景：自动出题时，问题与证据切片同源，模型最省力的做法是复述原文短语。
 * 这类问题会被 BM25 用原词精确命中，导致检索指标虚高（尤其使混合检索对比
 * 纯向量时天然占优），是评测数据里最隐蔽的自欺。</p>
 *
 * <p>三条判定（任一命中即拒绝）：</p>
 * <ol>
 *   <li>问题与原文的最长公共子串 ≥ 12 个字符（去标点空白后比较）；</li>
 *   <li>问题复述了原文中的版本号或三位以上数字；</li>
 *   <li>问题足够长（≥14 字）且二元组重合率 ≥ 0.7。</li>
 * </ol>
 *
 * <p>阈值刻意偏宽松：宁可漏判少量，也不要误杀含产品名的正常提问。</p>
 */
public final class EvalCaseQualityChecker {

    private EvalCaseQualityChecker() {
    }

    /** 连续重合达到该长度即判定照抄（去标点后比较） */
    private static final int MAX_COMMON_LENGTH = 12;
    /** 二元组重合率阈值 */
    private static final double BIGRAM_RATIO = 0.7;
    /** 二元组规则仅在问题够长时启用，避免短问题误判 */
    private static final int BIGRAM_MIN_LENGTH = 14;
    /** 版本号（1.17.2）或三位以上数字，一旦在问题中复述极易被 BM25 命中 */
    private static final Pattern NUMBER_TOKEN = Pattern.compile("\\d+(?:\\.\\d+)+|\\d{3,}");

    /**
     * 质检结果。
     *
     * @param maxCommonLength 最长公共子串长度（去标点后）
     * @param bigramRatio     问题二元组在原文中的命中比例
     * @param numberCopied    是否复述了版本号/长数字
     * @param reason          拒绝原因；通过时为 null
     * @param rejected        是否拒绝
     */
    public record Result(int maxCommonLength, double bigramRatio, boolean numberCopied,
                         String reason, boolean rejected) {

        public static Result pass() {
            return new Result(0, 0, false, null, false);
        }
    }

    /**
     * 检查一条问题是否泄露了原文关键词。
     *
     * @param question 待检查的问题
     * @param content  出题所依据的切片原文
     */
    public static Result check(String question, String content) {
        if (question == null || question.isBlank() || content == null || content.isBlank()) {
            return Result.pass();
        }
        String q = normalize(question);
        String c = normalize(content);
        if (q.isEmpty() || c.isEmpty()) {
            return Result.pass();
        }

        int common = longestCommonLength(q, c);
        double ratio = bigramRatio(q, c);
        boolean numberCopied = copiedNumber(question, content);

        String reason = null;
        if (common >= MAX_COMMON_LENGTH) {
            reason = "与原文连续重合 " + common + " 字";
        } else if (numberCopied) {
            reason = "问题复述了原文中的版本号/数字";
        } else if (q.length() >= BIGRAM_MIN_LENGTH && ratio >= BIGRAM_RATIO) {
            reason = "关键词重合率 " + Math.round(ratio * 100) + "%";
        }
        return new Result(common, ratio, numberCopied, reason, reason != null);
    }

    /** 去掉标点与空白并转小写，避免"、，（）"等差异影响重合判定。 */
    private static String normalize(String text) {
        StringBuilder builder = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isLetterOrDigit(ch)) {
                builder.append(Character.toLowerCase(ch));
            }
        }
        return builder.toString();
    }

    /** 最长公共子串长度，滚动数组实现，空间 O(n)。 */
    private static int longestCommonLength(String a, String b) {
        int[] dp = new int[b.length() + 1];
        int best = 0;
        for (int i = 1; i <= a.length(); i++) {
            int diagonal = 0;
            char ca = a.charAt(i - 1);
            for (int j = 1; j <= b.length(); j++) {
                int previous = dp[j];
                if (ca == b.charAt(j - 1)) {
                    dp[j] = diagonal + 1;
                    if (dp[j] > best) {
                        best = dp[j];
                    }
                } else {
                    dp[j] = 0;
                }
                diagonal = previous;
            }
        }
        return best;
    }

    /** 问题二元组在原文中出现的比例，衡量"逐词复述"的程度。 */
    private static double bigramRatio(String q, String c) {
        if (q.length() < 2) {
            return 0;
        }
        Set<String> bigrams = new HashSet<>();
        for (int i = 0; i + 1 < q.length(); i++) {
            bigrams.add(q.substring(i, i + 2));
        }
        if (bigrams.isEmpty()) {
            return 0;
        }
        int hit = 0;
        for (String bigram : bigrams) {
            if (c.contains(bigram)) {
                hit++;
            }
        }
        return (double) hit / bigrams.size();
    }

    /** 问题是否复述了原文里出现的版本号或长数字。 */
    private static boolean copiedNumber(String question, String content) {
        Matcher matcher = NUMBER_TOKEN.matcher(question);
        while (matcher.find()) {
            if (content.contains(matcher.group())) {
                return true;
            }
        }
        return false;
    }
}

