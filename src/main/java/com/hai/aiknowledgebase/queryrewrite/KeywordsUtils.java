package com.hai.aiknowledgebase.queryrewrite;

import com.hai.aiknowledgebase.service.ChineseTokenizerService;
import com.hai.aiknowledgebase.service.QueryRewriteConfigLoader;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class KeywordsUtils {



    /** 词典配置加载器：提供同义词词典、固定映射、停用词，支持定时热加载 */
    private final QueryRewriteConfigLoader configLoader;

    /** 标点符号正则：用于清理查询文本中的中英文标点符号 */
    private static final Pattern PUNCTUATION_PATTERN = Pattern.compile("[，,、。.！!？?；;：:\"\u201C\u201D\"\"()（）]");

    // ==================== 关键词提取 ====================

    /**
     * 简单关键词提取：基于标点符号分割
     *
     * <p>先将标点符号替换为空格，按空白字符分割，过滤单字和停用词，
     * 取前 5 个作为关键词。</p>
     *
     * <p>注意：此方法为简化版关键词提取，仅用于 L1 规则改写阶段。
     * L2 阶段使用 {@link ChineseTokenizerService#extractKeywords(String, int)} 获取更精确的结果。</p>
     *
     * @param text 待提取的文本
     * @return 最多 5 个关键词
     */
    public List<String> extractSimpleKeywords(String text) {
        String cleaned = PUNCTUATION_PATTERN.matcher(text).replaceAll(" ");
        String[] parts = cleaned.split("\\s+");
        List<String> result = new ArrayList<>();
        for (String p : parts) {
            p = p.trim();
            if (p.length() >= 2 && !configLoader.isStopWord(p)) {
                result.add(p);
            }
        }
        return result.stream().limit(5).toList();
    }

}
