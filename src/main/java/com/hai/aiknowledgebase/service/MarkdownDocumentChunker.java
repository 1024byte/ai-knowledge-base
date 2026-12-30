package com.hai.aiknowledgebase.service;

import dev.langchain4j.model.TokenCountEstimator;
import lombok.extern.slf4j.Slf4j;

import com.hai.aiknowledgebase.common.TextTokenUtils;

import java.text.BreakIterator;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * <h2>Markdown 文档智能切片器</h2>
 *
 * <p>将 Markdown 文档按以下策略切分为语义完整的 Chunk：</p>
 * <ol>
 *   <li><b>层级感知</b>：解析 Markdown 标题（H1-H6），构建 Section 树，保留文档结构</li>
 *   <li><b>内容块识别</b>：区分代码块、表格、普通段落，代码块和表格不可拆分</li>
 *   <li><b>超长段落切分</b>：超长段落按句子边界聚合，统一受 token 上限约束</li>
 *   <li><b>Token 约束</b>：每个 Chunk 的 token 数控制在 [minTokens, maxTokens] 区间</li>
 *   <li><b>重叠策略</b>：相邻 Chunk 之间按固定 overlapTokens 添加尾部重叠，防止边界信息丢失</li>
 *   <li><b>上下文前缀</b>：每个 Chunk 携带层级路径（如 "第一章 > 1.1 概述"），增强检索可解释性</li>
 * </ol>
 *
 * <h3>重叠预留机制</h3>
 * <p>切片阶段使用 {@code effectiveMaxTokens = maxTokens - overlapTokens} 作为目标上限，
 * 为 {@link #applyOverlap} 预留空间。否则 chunk 贴近 maxTokens 时
 * {@code maxTokens - curr.tokenCount} 趋近 0，重叠会被压缩甚至跳过。</p>
 *
 * <h3>降级策略</h3>
 * 超长片段统一按句子边界聚合、受 token 上限约束，单句超限时按 token 硬切，保证服务不中断。
 */
@Slf4j
public class MarkdownDocumentChunker {

    // ======================== 预编译正则表达式 ========================

    /** 匹配 Markdown 标题行：{@code #} 到 {@code ######} 开头 */
    private static final Pattern HEADING_PATTERN = Pattern.compile(
            "^(#{1,6})\\s+(.+)$", Pattern.MULTILINE);

    /**
     * 匹配代码围栏行：最多 3 个空格缩进 + 3 个以上反引号或波浪号。
     *
     * <p>用于在解析标题时跳过代码块内部的行，避免把 shell / vim 输出中的
     * {@code # 注释} 误识别为 Markdown 标题。</p>
     */
    private static final Pattern CODE_FENCE_PATTERN = Pattern.compile(
            "^( {0,3})(`{3,}|~{3,})(.*)$");

    /** 匹配列表项起始行：{@code -}/{@code *}/{@code +} 或 {@code 1.}/{@code 1)}，允许最多 3 空格缩进 */
    private static final Pattern LIST_ITEM_PATTERN = Pattern.compile(
            "^ {0,3}(?:[-*+]|\\d{1,3}[.)])\\s+\\S.*$");

    /** 匹配 Markdown 表格：管道符 {@code |} 格式的三行结构（表头 + 分隔行 + 数据行） */
    private static final Pattern TABLE_PATTERN = Pattern.compile(
            "(^\\|.+)\\n(\\|?[-:| ]+)\\n((?:\\|.+\\n?)+)",
            Pattern.MULTILINE
    );

    /** 匹配 Markdown 代码块：{@code ```} 包裹的任意内容 */
    private static final Pattern CODE_BLOCK_PATTERN = Pattern.compile(
            "```[a-zA-Z0-9_]*\\s*[\\s\\S]*?```",
            Pattern.MULTILINE
    );

    /**
     * 匹配编号子标题模式，用于检测"同级别编号子标题"场景。
     */
    private static final Pattern NUMBERED_HEADING_PATTERN = Pattern.compile(
            "^(#{1,6})\\s+" +
                    "(" +
                    "\\d{1,3}[．、\\.）\\)]\\s?" +
                    "|" +
                    "[一二三四五六七八九十]{1,3}[、．\\.]\\s?" +
                    "|" +
                    "[（\\(]\\s*(\\d{1,3}|[一二三四五六七八九十]{1,3})\\s*[）\\)]\\s?" +
                    ")" +
                    ".+$",
            Pattern.MULTILINE
    );

    /** 上下文前缀标记，用于剥离前缀提取正文 */
    private static final String CONTEXT_PREFIX_MARKER = "**上下文**: ";

    /** 有意义的重叠最小 token 阈值，低于此值视为配置不合理 */
    private static final int MIN_MEANINGFUL_OVERLAP = 10;

    /** 硬切兜底的最小 token 上限，防止极端配置下切出空串或死循环 */
    private static final int MIN_HARD_SPLIT_TOKENS = 32;

    /** 硬切时向前回退寻找换行/标点的字符窗口 */
    private static final int HARD_SPLIT_LOOKBACK_CHARS = 120;

    /** 合并切片时接缝重叠的最小字符数，低于此长度视为巧合匹配 */
    private static final int MIN_SEAM_OVERLAP_CHARS = 16;

    // ======================== 配置参数 ========================

    /** 每个 Chunk 的最小 token 数，低于此值的 Chunk 会尝试与相邻 Chunk 合并 */
    private final int minTokens;

    /** 每个 Chunk 的最大 token 数（硬约束，仅重叠后仍不应超太多） */
    private final int maxTokens;

    /** 相邻 Chunk 之间的重叠 token 数（固定值），0 表示不重叠 */
    private final int overlapTokens;

    /**
     * 有效切分上限：{@code maxTokens - overlapTokens}。
     *
     * <p>切片阶段用此值作为目标上限，为后续 {@link #applyOverlap} 添加重叠预留空间。
     * 若仍按 maxTokens 切满，chunk 贴近上限后 {@code maxTokens - curr.tokenCount} 趋近 0，
     * 重叠会被压缩甚至跳过（日志中的 "已满/空间不足" 即此原因）。</p>
     *
     * <p>保底不小于 {@link #minTokens}；若配置不合理（overlap &ge; maxTokens），
     * 退化为 maxTokens 的一半。</p>
     */
    private final int effectiveMaxTokens;

    /**
     * 父块（Auto-Merging 合并单元）的 token 上限。
     *
     * <p>父块按 Markdown 标题层级划分（优先取语义完整的子树），
     * 超过该上限时按段落继续拆分，保证合并后拼入 Prompt 的上下文可控。</p>
     */
    private final int parentMaxTokens;

    /** Token 计数估算器 */
    private final TokenCountEstimator tokenEstimator;

    /**
     * 构造 Markdown 文档切片器。
     */
    public MarkdownDocumentChunker(int minTokens, int maxTokens, int overlapTokens,
                                   int parentMaxTokens, TokenCountEstimator tokenEstimator) {
        this.minTokens = minTokens;
        this.maxTokens = maxTokens;
        this.overlapTokens = overlapTokens;
        this.parentMaxTokens = Math.max(maxTokens, parentMaxTokens);
        this.tokenEstimator = tokenEstimator;

        // 预留重叠空间：切片目标上限 = maxTokens - overlapTokens
        int reserved = Math.max(0, overlapTokens);
        int candidate = maxTokens - reserved;
        if (candidate < minTokens) {
            candidate = Math.max(minTokens, maxTokens / 2);
        }
        this.effectiveMaxTokens = Math.min(candidate, maxTokens);
        log.info("切片器初始化: minTokens={}, maxTokens={}, overlapTokens={}, effectiveMaxTokens={}, parentMaxTokens={}",
                minTokens, maxTokens, overlapTokens, this.effectiveMaxTokens, this.parentMaxTokens);
    }

    // ======================== 主入口 ========================

    /**
     * <h3>对 Markdown 文档执行智能切片</h3>
     *
     * <p>先按标题层级把文档划分为语义父块（{@code parent_index}），再在每个父块内部切片，
     * 保证三件事：</p>
     * <ol>
     *   <li>重叠不会跨父块，避免把上一章节的尾巴拼到下一章节开头</li>
     *   <li>同一父块内的子切片共享同一个 {@code parent_index}，供 Auto-Merging 合并回父块</li>
     *   <li>父块文本不再冗余写入每个子切片，只在入库时按父块存储一次</li>
     * </ol>
     */
    public List<Chunk> chunk(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return List.of();
        }
        List<String> parentBlocks = splitIntoParentBlocks(markdown);
        List<Chunk> chunks = new ArrayList<>();
        for (int p = 0; p < parentBlocks.size(); p++) {
            List<Chunk> blockChunks = chunkBlock(parentBlocks.get(p));
            String parentIndex = String.valueOf(p);
            for (Chunk chunk : blockChunks) {
                chunk.metadata().put("parent_index", parentIndex);
            }
            chunks.addAll(blockChunks);
        }

        long hardSplitCount = chunks.stream().filter(Chunk::hardSplit).count();
        if (hardSplitCount > 0) {
            log.warn("切片完成: {} 个父块 → {} 个 chunk，其中 {} 个由硬切产生" +
                            "（原文缺少标点或空行过长，可能切断语义，建议检查文档结构）",
                    parentBlocks.size(), chunks.size(), hardSplitCount);
        } else {
            log.debug("切片完成: {} 个父块 → {} 个 chunk", parentBlocks.size(), chunks.size());
        }
        return chunks;
    }

    /**
     * 在单个父块内部执行切片：解析 → 迭代切分 → 合并小片段 → 添加重叠。
     *
     * <p>重叠只在父块内部生效，因此不会出现跨章节的上下文拼接。</p>
     */
    private List<Chunk> chunkBlock(String blockText) {
        List<Section> sections = parseSections(blockText);
        List<Chunk> rawChunks = iterativeChunk(sections, "");
        return applyOverlap(rawChunks);
    }

    // ======================== 父块划分 ========================

    /**
     * <h3>按语义边界把文档划分为父块</h3>
     *
     * <p>父块优先取「整棵子树都能装进 parentMaxTokens」的 Section；
     * 超长 Section 先把自己的正文单独成块，再把子标题下沉继续划分；
     * 叶子节点超长时按段落边界继续拆分，避免父块无限膨胀。</p>
     */
    private List<String> splitIntoParentBlocks(String markdown) {
        List<String> blocks = new ArrayList<>();
        List<Section> roots = parseSections(markdown);
        if (roots.isEmpty()) {
            blocks.add(markdown.strip());
            return blocks;
        }
        List<String> ancestorHeadings = new ArrayList<>();
        for (Section root : roots) {
            collectParentBlocks(root, ancestorHeadings, blocks);
        }
        if (blocks.isEmpty()) {
            blocks.add(markdown.strip());
        }
        return blocks;
    }

    private void collectParentBlocks(Section section, List<String> ancestorHeadings,
                                     List<String> out) {
        int totalTokens = section.totalTokenCount(tokenEstimator);
        if (totalTokens <= parentMaxTokens || section.children.isEmpty()) {
            addParentBlock(buildBlockText(ancestorHeadings, section.fullText()), out);
            return;
        }

        // 超长 Section：自身有实质正文时单独成块，避免正文只挂在父块上而丢失；
        // 只有标题/锚点、无实质正文的父节点不单独成块，标题通过 ancestorHeadings 传递给子节点，
        // 否则会产出只有标题的碎片（如 "## 当你提问时" 下直接跟子标题的场景）。
        if (hasMeaningfulBody(section.content)) {
            String ownText = (section.title.isEmpty() ? "" : section.title + "\n") + section.content;
            addParentBlock(buildBlockText(ancestorHeadings, ownText.strip()), out);
        }

        List<String> childAncestors = new ArrayList<>(ancestorHeadings);
        if (!section.title.isEmpty()) {
            childAncestors.add(section.title);
        }
        for (Section child : section.children) {
            collectParentBlocks(child, childAncestors, out);
        }
    }

    private String buildBlockText(List<String> ancestorHeadings, String body) {
        if (ancestorHeadings.isEmpty()) {
            return body == null ? "" : body.strip();
        }
        return String.join("\n", ancestorHeadings) + "\n\n" + (body == null ? "" : body.strip());
    }

    /**
     * 把候选父块加入结果；超过 parentMaxTokens 时按段落继续拆分，
     * 每个分段都保留父块的标题行，保证上下文路径不丢失。
     */
    private void addParentBlock(String block, List<String> out) {
        if (block == null || block.isBlank()) {
            return;
        }
        if (tokenEstimator.estimateTokenCountInText(block) <= parentMaxTokens) {
            out.add(block.strip());
            return;
        }

        String[] headerAndBody = splitLeadingHeadings(block);
        String header = headerAndBody[0];
        String body = headerAndBody[1];
        String prefix = header.isEmpty() ? "" : header + "\n\n";
        int headerTokens = header.isEmpty() ? 0
                : tokenEstimator.estimateTokenCountInText(prefix);
        int budget = Math.max(MIN_HARD_SPLIT_TOKENS, parentMaxTokens - headerTokens);

        StringBuilder current = new StringBuilder(prefix);
        int currentTokens = headerTokens;
        for (String paragraph : body.split("\n\\s*\\n")) {
            String para = paragraph.strip();
            if (para.isEmpty()) {
                continue;
            }
            int paraTokens = tokenEstimator.estimateTokenCountInText(para);
            if (paraTokens > budget) {
                if (current.length() > prefix.length()) {
                    out.add(current.toString().stripTrailing());
                }
                for (String piece : hardSplitByTokens(para, budget)) {
                    out.add((prefix + piece).stripTrailing());
                }
                current = new StringBuilder(prefix);
                currentTokens = headerTokens;
                continue;
            }
            if (currentTokens + paraTokens > parentMaxTokens && current.length() > prefix.length()) {
                out.add(current.toString().stripTrailing());
                current = new StringBuilder(prefix);
                currentTokens = headerTokens;
            }
            current.append(para).append("\n\n");
            currentTokens += paraTokens;
        }
        if (current.length() > prefix.length()) {
            out.add(current.toString().stripTrailing());
        }
    }

    /**
     * 拆出块首连续标题行与正文，用于超长父块分段时重复携带标题。
     *
     * @return [标题行（\n 连接，可能为空）, 正文]
     */
    private String[] splitLeadingHeadings(String block) {
        List<String> headings = new ArrayList<>();
        int position = 0;
        while (position < block.length()) {
            int lineEnd = block.indexOf('\n', position);
            String line = lineEnd < 0 ? block.substring(position) : block.substring(position, lineEnd);
            String trimmed = line.strip();
            if (trimmed.isEmpty()) {
                if (headings.isEmpty()) {
                    return new String[]{"", block.strip()};
                }
                position = lineEnd < 0 ? block.length() : lineEnd + 1;
                continue;
            }
            if (!trimmed.matches("^#{1,6}\\s+.*")) {
                break;
            }
            headings.add(trimmed);
            position = lineEnd < 0 ? block.length() : lineEnd + 1;
        }
        if (headings.isEmpty()) {
            return new String[]{"", block.strip()};
        }
        return new String[]{String.join("\n", headings), block.substring(position).strip()};
    }

    // ======================== 父块文本还原 ========================

    /**
     * <h3>还原父块文本</h3>
     *
     * <p>入库时父块只存一份，由子切片正文顺序拼接得到：相邻子切片之间存在重叠，
     * 拼接时剥离「上一块尾部 == 当前块开头」的重叠部分，避免父块内重复。</p>
     *
     * @param bodies 同一父块下按顺序排列的子切片正文（已剥离上下文前缀）
     * @return 父块文本
     */
    public static String joinParentBodies(List<String> bodies) {
        if (bodies == null || bodies.isEmpty()) {
            return "";
        }
        StringBuilder parentText = new StringBuilder();
        String prevBody = null;
        for (String body : bodies) {
            String current = body == null ? "" : body.strip();
            if (current.isEmpty()) {
                continue;
            }
            if (prevBody != null) {
                current = stripLeadingOverlap(prevBody, current);
                parentText.append("\n\n");
            }
            parentText.append(current);
            prevBody = body == null ? null : body.strip();
        }
        return parentText.toString();
    }

    /**
     * 剥离 {@code currBody} 开头与 {@code prevBody} 尾部重合的部分。
     */
    public static String stripLeadingOverlap(String prevBody, String currBody) {
        if (prevBody == null || prevBody.isEmpty() || currBody == null || currBody.isEmpty()) {
            return currBody == null ? "" : currBody;
        }
        String overlap = findOverlapSuffix(prevBody, currBody);
        if (overlap.isEmpty()) {
            return currBody;
        }
        return currBody.substring(overlap.length()).stripLeading();
    }

    private static String findOverlapSuffix(String text1, String text2) {
        if (text1 == null || text2 == null || text1.isEmpty() || text2.isEmpty()) {
            return "";
        }
        String[] paragraphs = text1.split("(?<=\\n\\n)");
        StringBuilder suffix = new StringBuilder();
        for (int i = paragraphs.length - 1; i >= 0; i--) {
            suffix.insert(0, paragraphs[i]);
            String candidate = suffix.toString().strip();
            if (candidate.isEmpty()) continue;
            if (text2.stripLeading().startsWith(candidate)) {
                return candidate;
            }
        }
        return "";
    }

    /**
     * <h3>裁掉两个切片正文之间的接缝重叠</h3>
     *
     * <p>合并切片时使用：先按段落匹配（{@link #stripLeadingOverlap}），未命中时
     * 退化为「上一块结尾 == 当前块开头」的最长字符匹配。重叠由
     * {@code extractTailByText} 按句子回退产生时可能从段落中间开始，
     * 只做段落匹配会漏掉。</p>
     *
     * @param prevBody 上一块正文（已剥离上下文前缀）
     * @param currBody 当前块正文（已剥离上下文前缀）
     * @return 去掉开头重叠后的当前块正文；完全重合时返回空串
     */
    public static String stripSeamOverlap(String prevBody, String currBody) {
        if (prevBody == null || prevBody.isEmpty() || currBody == null || currBody.isEmpty()) {
            return currBody == null ? "" : currBody;
        }
        String stripped = stripLeadingOverlap(prevBody, currBody);
        if (!stripped.equals(currBody)) {
            return stripped;
        }
        int max = Math.min(prevBody.length(), currBody.length());
        for (int len = max; len >= MIN_SEAM_OVERLAP_CHARS; len--) {
            if (prevBody.regionMatches(prevBody.length() - len, currBody, 0, len)) {
                return currBody.substring(len).stripLeading();
            }
        }
        return currBody;
    }

    // ======================== Section 数据结构 ========================

    static class Section {
        int level;
        String title;
        String content;
        List<Section> children = new ArrayList<>();

        Section(int level, String title, String content) {
            this.level = level;
            this.title = title;
            this.content = content;
        }

        String fullText() {
            StringBuilder sb = new StringBuilder();
            if (!title.isEmpty()) sb.append(title).append("\n");
            if (!content.isEmpty()) sb.append(content).append("\n");
            for (Section child : children) {
                sb.append(child.fullText()).append("\n");
            }
            return sb.toString().stripTrailing();
        }

        int ownTokenCount(TokenCountEstimator estimator) {
            int tokens = 0;
            if (!title.isEmpty()) tokens += estimator.estimateTokenCountInText(title);
            if (!content.isEmpty()) tokens += estimator.estimateTokenCountInText(content);
            return tokens;
        }

        int totalTokenCount(TokenCountEstimator estimator) {
            int tokens = ownTokenCount(estimator);
            for (Section child : children) {
                tokens += child.totalTokenCount(estimator);
            }
            return tokens;
        }
    }

    // ======================== Section 解析 ========================

    List<Section> parseSections(String markdown) {
        List<Section> sections = new ArrayList<>();
        List<HeadingInfo> headings = findHeadings(markdown);

        if (headings.isEmpty()) {
            sections.add(new Section(0, "", markdown.strip()));
            return sections;
        }

        int firstHeadingStart = headings.get(0).start;
        if (firstHeadingStart > 0) {
            String preamble = markdown.substring(0, firstHeadingStart).strip();
            if (!preamble.isEmpty()) {
                sections.add(new Section(0, "", preamble));
            }
        }

        for (int i = 0; i < headings.size(); i++) {
            HeadingInfo heading = headings.get(i);
            int contentStart = heading.end;
            int contentEnd = (i + 1 < headings.size())
                    ? headings.get(i + 1).start : markdown.length();
            String content = markdown.substring(contentStart, contentEnd).strip();
            sections.add(new Section(heading.level, heading.fullLine, content));
        }

        normalizeNumberedSiblingHeadings(sections);

        return buildSectionTree(sections);
    }

    private void normalizeNumberedSiblingHeadings(List<Section> sections) {
        if (sections.size() < 2) return;

        for (int i = 0; i < sections.size() - 1; i++) {
            Section current = sections.get(i);

            if (isNumberedHeading(current.title)) continue;
            if (!current.content.isBlank() && current.content.trim().length() > minTokens) continue;
            if (current.level == 0) continue;

            int j = i + 1;
            if (sections.get(j).level != current.level) continue;
            if (!isNumberedHeading(sections.get(j).title)) continue;

            int end = j;
            while (end < sections.size()
                    && sections.get(end).level == current.level
                    && isNumberedHeading(sections.get(end).title)) {
                end++;
            }

            int numberedCount = end - j;
            if (numberedCount < 2) continue;

            int newLevel = Math.min(current.level + 1, 6);
            log.debug("检测到同级别编号子标题模式: 父='{}' (L{}), 子标题数={}, 提升至 L{}",
                    current.title.replaceAll("^#+\\s+", ""),
                    current.level, numberedCount, newLevel);

            for (int k = j; k < end; k++) {
                Section child = sections.get(k);
                child.level = newLevel;
                child.title = "#".repeat(newLevel) + " " +
                        child.title.replaceFirst("^#+\\s+", "");
            }

            i = end - 1;
        }
    }

    private boolean isNumberedHeading(String headingText) {
        if (headingText == null || headingText.isBlank()) return false;
        if (!NUMBERED_HEADING_PATTERN.matcher(headingText).matches()) return false;

        String titlePart = headingText.replaceFirst("^#+\\s+", "");
        if (titlePart.matches("\\d{1,3}[．、\\.）\\)]\\s*\\d{1,3}[．、\\.].*")) {
            return false;
        }
        return true;
    }

    record HeadingInfo(int level, String fullLine, int start, int end) {}

    /**
     * 扫描 Markdown 中真实存在的标题行。
     *
     * <p>逐行扫描并跟踪代码围栏状态，围栏内部的内容一律不参与标题识别。
     * 这样 shell / vim / git 输出中以 {@code #} 开头的注释不会被当成 H1 标题，
     * 避免整段代码被拆成大量只有一行注释的碎片。</p>
     */
    private List<HeadingInfo> findHeadings(String markdown) {
        List<HeadingInfo> headings = new ArrayList<>();
        String openFence = null;
        int offset = 0;
        while (offset < markdown.length()) {
            int lineEnd = markdown.indexOf('\n', offset);
            int lineStop = lineEnd < 0 ? markdown.length() : lineEnd;
            int nextOffset = lineEnd < 0 ? markdown.length() : lineEnd + 1;

            String line = markdown.substring(offset, lineStop);
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }

            Matcher fenceMatcher = CODE_FENCE_PATTERN.matcher(line);
            if (fenceMatcher.matches()) {
                String marker = fenceMatcher.group(2);
                if (openFence == null) {
                    openFence = marker;
                } else if (marker.charAt(0) == openFence.charAt(0)
                        && marker.length() >= openFence.length()
                        && fenceMatcher.group(3).isBlank()) {
                    // 只有同字符、长度不短于起始围栏且无信息字符串的行才能闭合
                    openFence = null;
                }
                offset = nextOffset;
                continue;
            }
            if (openFence != null) {
                offset = nextOffset;
                continue;
            }

            Matcher headingMatcher = HEADING_PATTERN.matcher(line);
            if (headingMatcher.matches()) {
                headings.add(new HeadingInfo(
                        headingMatcher.group(1).length(),
                        headingMatcher.group(0),
                        offset + headingMatcher.start(),
                        offset + headingMatcher.end()));
            }
            offset = nextOffset;
        }
        return headings;
    }

    private List<Section> buildSectionTree(List<Section> flatSections) {
        List<Section> roots = new ArrayList<>();
        List<Section> stack = new ArrayList<>();

        for (Section section : flatSections) {
            while (!stack.isEmpty()
                    && stack.get(stack.size() - 1).level >= section.level) {
                stack.remove(stack.size() - 1);
            }

            if (stack.isEmpty()) {
                roots.add(section);
            } else {
                stack.get(stack.size() - 1).children.add(section);
            }
            stack.add(section);
        }
        return roots;
    }

    /**
     * 判断 Section 自身正文是否包含有意义的内容。
     *
     * <p>去掉 HTML 锚点/标签与首尾空白后仍有非空文本，才算有实质正文。
     * 只有标题、空行或纯 HTML 锚点（如 {@code <a id="..."></a>}）的父节点
     * 不应单独成块，否则会产出只有标题的碎片；这类父节点的标题应通过上下文前缀
     * 传递给子节点，而不是自己占一个切片。</p>
     */
    private static boolean hasMeaningfulBody(String content) {
        if (content == null || content.isBlank()) {
            return false;
        }
        String stripped = content.replaceAll("</?[a-zA-Z][^>]*>", "").strip();
        return !stripped.isEmpty();
    }

    // ======================== 迭代切片 ========================

    private List<Chunk> iterativeChunk(List<Section> sections, String contextPrefix) {
        record FrameMarker(String contextPrefix) {}

        Deque<Object> stack = new ArrayDeque<>();
        stack.push(new FrameMarker(contextPrefix));
        for (int i = sections.size() - 1; i >= 0; i--) {
            stack.push(sections.get(i));
        }

        Deque<List<Chunk>> chunkFrameStack = new ArrayDeque<>();
        Deque<String> prefixFrameStack = new ArrayDeque<>();
        chunkFrameStack.push(new ArrayList<>());
        prefixFrameStack.push(contextPrefix);

        while (!stack.isEmpty()) {
            Object item = stack.pop();

            if (item instanceof FrameMarker marker) {
                if (!prefixFrameStack.peek().equals(marker.contextPrefix)) {
                    log.warn("帧上下文不匹配，预期: {}, 实际: {}",
                            marker.contextPrefix, prefixFrameStack.peek());
                }
                List<Chunk> currentFrameChunks = chunkFrameStack.pop();
                prefixFrameStack.pop();
                List<Chunk> merged = mergeSmallChunks(currentFrameChunks);
                if (!chunkFrameStack.isEmpty()) {
                    chunkFrameStack.peek().addAll(merged);
                } else {
                    chunkFrameStack.push(merged);
                }
                continue;
            }

            Section section = (Section) item;
            int totalTokens = section.totalTokenCount(tokenEstimator);
            String currentPrefix = prefixFrameStack.peek();
            List<Chunk> currentFrameChunks = chunkFrameStack.peek();

            // 用 effectiveMaxTokens 而非 maxTokens，为重叠预留空间
            if (totalTokens <= effectiveMaxTokens) {
                String sectionPrefix = buildContextPrefix(currentPrefix, section);
                String text = section.fullText();
                if (!text.isBlank()) {
                    String wrapped = wrapWithContext(text, sectionPrefix);
                    currentFrameChunks.add(new Chunk(
                            wrapped,
                            tokenEstimator.estimateTokenCountInText(wrapped),
                            sectionPrefix));
                }

            } else if (!section.children.isEmpty()) {
                String sectionPrefix2 = buildContextPrefix(currentPrefix, section);
                // 只有自身有实质正文时才单独切片；无正文的父节点标题已通过 sectionPrefix2
                // 传递给子节点，不再为自身产出只有标题的空 chunk。
                if (hasMeaningfulBody(section.content)) {
                    Section ownSection = new Section(
                            section.level, section.title, section.content);
                    List<Chunk> ownChunks = splitLargeSection(
                            ownSection, sectionPrefix2);
                    currentFrameChunks.addAll(ownChunks);
                }
                stack.push(new FrameMarker(sectionPrefix2));
                for (int i = section.children.size() - 1; i >= 0; i--) {
                    stack.push(section.children.get(i));
                }
                chunkFrameStack.push(new ArrayList<>());
                prefixFrameStack.push(sectionPrefix2);

            } else {
                String sectionPrefix3 = buildContextPrefix(currentPrefix, section);
                currentFrameChunks.addAll(
                        splitLargeSection(section, sectionPrefix3));
            }
        }

        return chunkFrameStack.isEmpty() ? List.of() : chunkFrameStack.pop();
    }

    private String wrapWithContext(String text, String contextPrefix) {
        if (contextPrefix == null || contextPrefix.isEmpty()) {
            return text;
        }
        return CONTEXT_PREFIX_MARKER + contextPrefix + "\n\n" + text;
    }

    /**
     * 从带上下文前缀的 chunk 文本中剥离前缀，返回纯正文。
     */
    public static String stripContextPrefix(String text) {
        if (text == null) return "";
        if (text.startsWith(CONTEXT_PREFIX_MARKER)) {
            int newlineIdx = text.indexOf('\n');
            if (newlineIdx >= 0) {
                int bodyStart = newlineIdx + 1;
                while (bodyStart < text.length() && text.charAt(bodyStart) == '\n') {
                    bodyStart++;
                }
                return text.substring(bodyStart);
            }
        }
        return text;
    }

    // ======================== 拆分大 Section ========================

    private List<Chunk> splitLargeSection(Section section, String contextPrefix) {
        String header = section.title.isEmpty() ? "" : section.title + "\n";
        String content = section.content;

        List<ContentBlock> blocks = splitIntoBlocks(content);

        List<Chunk> chunks = new ArrayList<>();
        StringBuilder currentChunk = new StringBuilder(header);
        int currentTokens = tokenEstimator.estimateTokenCountInText(header);

        for (ContentBlock block : blocks) {
            int blockTokens = tokenEstimator.estimateTokenCountInText(block.text);

            if (blockTokens > effectiveMaxTokens && !block.isSplittable) {
                // 不可拆分超大块（如超大代码块）：单独输出，可能超过 maxTokens
                if (currentChunk.length() > header.length()) {
                    chunks.add(createChunk(currentChunk.toString().stripTrailing(),
                            contextPrefix));
                }
                int headerTokens = tokenEstimator.estimateTokenCountInText(header);
                int totalChunkTokens = headerTokens + blockTokens;
                if (totalChunkTokens > maxTokens) {
                    log.warn("不可拆分块 token 数 ({}) 超过 maxTokens ({})",
                            totalChunkTokens, maxTokens);
                }
                chunks.add(createChunk(header + block.text, contextPrefix));
                currentChunk = new StringBuilder(header);
                currentTokens = headerTokens;

            } else if (blockTokens > effectiveMaxTokens && block.isSplittable) {
                // 可拆分超大块：按句子边界切分。
                // 标题后只有很短引导句（preamble）时，不再把它 flush 成独立小碎片，
                // 而是并入超大块的第一个分片，避免「……所以：」这类引导句与后续列表分离。
                String preamble = currentChunk.length() > header.length()
                        ? currentChunk.substring(header.length()).strip() : "";
                if (!preamble.isEmpty()
                        && tokenEstimator.estimateTokenCountInText(preamble) < minTokens) {
                    chunks.addAll(splitLongParagraph(header, block.text,
                            contextPrefix, preamble));
                } else {
                    if (currentChunk.length() > header.length()) {
                        chunks.add(createChunk(currentChunk.toString().stripTrailing(),
                                contextPrefix));
                    }
                    chunks.addAll(splitLongParagraph(header, block.text, contextPrefix));
                }
                currentChunk = new StringBuilder(header);
                currentTokens = tokenEstimator.estimateTokenCountInText(header);

            } else if (currentTokens + blockTokens > effectiveMaxTokens) {
                // 加上当前块会超有效上限 → 先输出，再开新块
                chunks.add(createChunk(currentChunk.toString().stripTrailing(),
                        contextPrefix));
                currentChunk = new StringBuilder(header);
                currentChunk.append(block.text).append("\n");
                currentTokens = tokenEstimator.estimateTokenCountInText(header)
                        + blockTokens;

            } else {
                currentChunk.append(block.text).append("\n");
                currentTokens += blockTokens;
            }
        }

        if (currentChunk.length() > header.length()) {
            chunks.add(createChunk(currentChunk.toString().stripTrailing(),
                    contextPrefix));
        }
        return chunks;
    }

    /**
     * 创建 Chunk 对象。tokenCount 按最终文本（含上下文前缀）重新估算。
     */
    private Chunk createChunk(String rawText, String contextPrefix) {
        return createChunk(rawText, contextPrefix, false);
    }

    private Chunk createChunk(String rawText, String contextPrefix, boolean hardSplit) {
        String finalText = wrapWithContext(rawText, contextPrefix);
        int realTokens = tokenEstimator.estimateTokenCountInText(finalText);
        return new Chunk(finalText, realTokens, contextPrefix, null, hardSplit);
    }

    /**
     * 把按空行分出的段落进一步按列表项拆分成独立块。
     *
     * <p>连续无空行的列表在原文中只是一个「段落」，若整体交给 splitLongParagraph
     * 按句子切分，会把列表项从中间切断、丢失 {@code -} 符号。这里把每个列表项
     * （含缩进延续行）拆成独立块，让 splitLargeSection 按项聚合：项边界保持完整，
     * 只有单项自身超长时才退化为句子切分。</p>
     */
    private void addParagraphBlocks(String paragraph, List<ContentBlock> blocks) {
        StringBuilder plain = new StringBuilder();
        StringBuilder item = new StringBuilder();
        for (String line : paragraph.split("\n", -1)) {
            if (LIST_ITEM_PATTERN.matcher(line).matches()) {
                flushTextBlock(plain, blocks);
                flushTextBlock(item, blocks);
                item.append(line).append("\n");
            } else if (item.length() > 0
                    && (line.startsWith("  ") || line.startsWith("\t"))) {
                // 列表项的缩进延续行，归入当前项，保证项内容完整
                item.append(line).append("\n");
            } else if (line.isBlank()) {
                // 空行结束当前列表项；松散列表的每一项仍是独立块
                flushTextBlock(item, blocks);
            } else {
                flushTextBlock(item, blocks);
                plain.append(line).append("\n");
            }
        }
        flushTextBlock(item, blocks);
        flushTextBlock(plain, blocks);
    }

    private void flushTextBlock(StringBuilder buf, List<ContentBlock> blocks) {
        String text = buf.toString().strip();
        if (!text.isEmpty()) {
            blocks.add(new ContentBlock(text + "\n", true));
        }
        buf.setLength(0);
    }

    private List<ContentBlock> splitIntoBlocks(String content) {
        List<ContentBlock> blocks = new ArrayList<>();
        List<BlockSpan> spans = new ArrayList<>();

        Matcher codeMatcher = CODE_BLOCK_PATTERN.matcher(content);
        while (codeMatcher.find()) {
            spans.add(new BlockSpan(codeMatcher.start(), codeMatcher.end(),
                    content.substring(codeMatcher.start(), codeMatcher.end()),
                    false));
        }

        Matcher tableMatcher = TABLE_PATTERN.matcher(content);
        while (tableMatcher.find()) {
            boolean overlaps = spans.stream().anyMatch(s ->
                    s.start < tableMatcher.end() && s.end > tableMatcher.start());
            if (!overlaps) {
                spans.add(new BlockSpan(tableMatcher.start(), tableMatcher.end(),
                        tableMatcher.group(0),
                        false));
            }
        }

        spans.sort(Comparator.comparingInt(a -> a.start));

        int cursor = 0;
        for (BlockSpan span : spans) {
            if (span.start > cursor) {
                String paragraphText = content.substring(cursor, span.start).strip();
                if (!paragraphText.isEmpty()) {
                    String[] paragraphs = paragraphText.split("\\n\\s*\\n");
                    for (String para : paragraphs) {
                        String p = para.strip();
                        if (!p.isEmpty()) {
                            addParagraphBlocks(p, blocks);
                        }
                    }
                }
            }
            blocks.add(new ContentBlock(span.text + "\n", false));
            cursor = span.end;
        }

        if (cursor < content.length()) {
            String remaining = content.substring(cursor).strip();
            if (!remaining.isEmpty()) {
                String[] paragraphs = remaining.split("\\n\\s*\\n");
                for (String para : paragraphs) {
                    String p = para.strip();
                    if (!p.isEmpty()) {
                        addParagraphBlocks(p, blocks);
                    }
                }
            }
        }

        if (spans.isEmpty()) {
            blocks.clear();
            String[] paragraphs = content.split("\\n\\s*\\n");
            for (String para : paragraphs) {
                String p = para.strip();
                if (!p.isEmpty()) {
                    addParagraphBlocks(p, blocks);
                }
            }
        }
        return blocks;
    }

    // ======================== 超长段落切分 ========================

    private List<Chunk> splitLongParagraph(String header, String paragraph,
                                           String contextPrefix) {
        return splitLongParagraph(header, paragraph, contextPrefix, "");
    }

    /**
     * @param firstChunkPrefix 只拼入第一个分片的附加前缀（如标题后的短引导句），
     *                         后续分片仍只带 header，避免引导句在每片重复
     */
    private List<Chunk> splitLongParagraph(String header, String paragraph,
                                           String contextPrefix, String firstChunkPrefix) {
        List<Chunk> chunks = new ArrayList<>();

        BreakIterator iterator = BreakIterator.getSentenceInstance(Locale.ROOT);
        iterator.setText(paragraph);
        List<String> sentences = new ArrayList<>();
        int start = iterator.first();
        int end = iterator.next();
        while (end != BreakIterator.DONE) {
            String sentence = paragraph.substring(start, end).strip();
            if (!sentence.isEmpty()) sentences.add(sentence);
            start = end;
            end = iterator.next();
        }

        if (sentences.isEmpty()) {
            sentences.add(paragraph.strip());
        }
        if (sentences.isEmpty()) return chunks;

        return splitLongParagraphByToken(header, sentences, contextPrefix, firstChunkPrefix);
    }

    private List<Chunk> splitLongParagraphByToken(
            String header, List<String> sentences, String contextPrefix) {
        return splitLongParagraphByToken(header, sentences, contextPrefix, "");
    }

    private List<Chunk> splitLongParagraphByToken(
            String header, List<String> sentences, String contextPrefix,
            String firstChunkPrefix) {
        List<Chunk> chunks = new ArrayList<>();
        // 首片前缀可附加引导句；currentBase 跟踪当前片的前缀，用于判断「是否已有正文」
        String firstHeader = firstChunkPrefix.isEmpty() ? header
                : header + firstChunkPrefix + "\n\n";
        StringBuilder current = new StringBuilder(firstHeader);
        String currentBase = firstHeader;
        int currentTokens = tokenEstimator.estimateTokenCountInText(firstHeader);

        for (String sentence : sentences) {
            if (sentence.isBlank()) continue;
            int sTokens = tokenEstimator.estimateTokenCountInText(sentence);

            // 单句本身超过上限（无标点的目录、超长代码行等）：必须硬切，
            // 否则会原样输出一个远超上限的切片（曾出现 5521 token / 上限 435 的情况）
            if (sTokens > effectiveMaxTokens) {
                if (current.length() > currentBase.length()) {
                    chunks.add(createChunk(current.toString().stripTrailing(), contextPrefix));
                    current = new StringBuilder(header);
                    currentBase = header;
                    currentTokens = tokenEstimator.estimateTokenCountInText(header);
                }
                List<String> pieces = hardSplitByTokens(sentence, effectiveMaxTokens);
                log.warn("单句 token 数 ({}) 超过上限 ({})，已硬切为 {} 段；" +
                                "常见于缺少标点或空行的长文本（目录、代码行、表格）",
                        sTokens, effectiveMaxTokens, pieces.size());
                for (String piece : pieces) {
                    chunks.add(createChunk(header + piece, contextPrefix, true));
                }
                continue;
            }

            if (currentTokens + sTokens > effectiveMaxTokens
                    && current.length() > currentBase.length()) {
                chunks.add(createChunk(current.toString().stripTrailing(),
                        contextPrefix));
                current = new StringBuilder(header);
                currentBase = header;
                currentTokens = tokenEstimator.estimateTokenCountInText(header);
            }
            current.append(sentence);
            currentTokens += sTokens;
        }

        if (current.length() > currentBase.length()) {
            chunks.add(createChunk(current.toString().stripTrailing(),
                    contextPrefix));
        }
        return chunks;
    }

    /**
     * <h3>按 token 上限硬切文本</h3>
     *
     * <p>用二分法定位最长可容纳前缀，并在切点前的窗口内尽量回退到换行或标点处，
     * 避免把一行内容从中间截断。用于兜住单句本身超过 token 上限的超长片段。</p>
     *
     * @param text      待切文本
     * @param maxTokens 单段 token 上限
     * @return 每段 token 数均不超过上限的文本片段
     */
    private List<String> hardSplitByTokens(String text, int maxTokens) {
        List<String> parts = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return parts;
        }
        int limit = Math.max(maxTokens, MIN_HARD_SPLIT_TOKENS);
        int start = 0;
        while (start < text.length()) {
            int low = start + 1;
            int high = text.length();
            int best = start + 1;
            while (low <= high) {
                int mid = (low + high) >>> 1;
                if (tokenEstimator.estimateTokenCountInText(text.substring(start, mid)) <= limit) {
                    best = mid;
                    low = mid + 1;
                } else {
                    high = mid - 1;
                }
            }

            int cut = best;
            if (cut < text.length()) {
                int lookback = Math.max(start + 1, cut - HARD_SPLIT_LOOKBACK_CHARS);
                for (int i = cut; i > lookback; i--) {
                    char c = text.charAt(i - 1);
                    if (c == '\n' || c == '。' || c == '！' || c == '？'
                            || c == '.' || c == '；' || c == ';') {
                        cut = i;
                        break;
                    }
                }
            }

            String piece = text.substring(start, cut).strip();
            if (!piece.isEmpty()) {
                parts.add(piece);
            }
            start = cut;
        }
        return parts;
    }

    // ======================== 合并小 Chunk ========================

    /**
     * <h3>合并低于 minTokens 的小片段</h3>
     *
     * <p><b>修复要点</b>：合并时剥离各自 chunk 的 {@code **上下文**: } 前缀，
     * 只保留最终一个前缀，避免多个前缀叠加导致 token 超限和内容污染。</p>
     *
     * <p>合并判定不再依赖两个 tokenCount 相加，而是<b>合并后实际重算</b>，
     * 避免 BPE 边界效应和前缀叠加造成的估算偏差。</p>
     */
    private List<Chunk> mergeSmallChunks(List<Chunk> chunks) {
        if (chunks.size() <= 1) return chunks;

        List<Chunk> merged = new ArrayList<>();
        Chunk accumulator = null;

        for (Chunk chunk : chunks) {
            if (accumulator == null) {
                accumulator = chunk;
                continue;
            }

            // 基本条件：累加器过小 + 前缀兼容
            if (accumulator.tokenCount >= minTokens
                    || !isContextPrefixCompatible(accumulator.contextPrefix, chunk.contextPrefix)) {
                merged.add(accumulator);
                accumulator = chunk;
                continue;
            }

            // 剥离各自前缀，合并正文
            String combinedBody = accumulator.body() + "\n\n" + chunk.body();
            String mergedPrefix = chunk.contextPrefix.length() > accumulator.contextPrefix.length()
                    ? chunk.contextPrefix : accumulator.contextPrefix;
            String wrapped = wrapWithContext(combinedBody, mergedPrefix);
            int newTokens = tokenEstimator.estimateTokenCountInText(wrapped);

            // 合并后实际 token 超限 → 不合并
            if (newTokens > effectiveMaxTokens) {
                merged.add(accumulator);
                accumulator = chunk;
            } else {
                accumulator = new Chunk(wrapped, newTokens, mergedPrefix);
            }
        }

        if (accumulator != null) merged.add(accumulator);
        return merged;
    }

    private boolean isContextPrefixCompatible(String prefix1, String prefix2) {
        if (prefix1 == null || prefix2 == null) return false;
        if (prefix1.isEmpty() || prefix2.isEmpty()) return false;
        return prefix1.equals(prefix2)
                || prefix1.startsWith(prefix2)
                || prefix2.startsWith(prefix1);
    }

    // ======================== 重叠处理 ========================

    /**
     * <h3>在相邻 Chunk 之间添加重叠内容</h3>
     *
     * <p>由于切片阶段已使用 {@code effectiveMaxTokens = maxTokens - overlapTokens}，
     * 正常情况下每个 chunk 都留有约 {@code overlapTokens} 的空间，
     * {@code maxAllowedOverlap} 应约等于 overlapTokens。</p>
     *
     * <p>重叠只对同一小节内的相邻 Chunk 生效，并受两个重复约束限制：</p>
     * <ol>
     *   <li>{@code contextPrefix} 必须完全相同；跨小节（如「题目描述」→「解答思路」）
     *       拼进来的内容是另一节的正文，属于纯重复而非边界信息</li>
     *   <li>重叠最多占上一块正文的一半；上一块正文本身不超过预算时直接跳过，
     *       否则会把上一块整块复制到当前块开头</li>
     * </ol>
     */
    private List<Chunk> applyOverlap(List<Chunk> chunks) {
        if (chunks.size() <= 1 || overlapTokens <= 0) return chunks;

        List<Chunk> result = new ArrayList<>();
        result.add(chunks.get(0));

        for (int i = 1; i < chunks.size(); i++) {
            Chunk prev = chunks.get(i - 1);
            Chunk curr = chunks.get(i);

            // 跨小节不重叠：前缀不同说明两块来自不同标题，拼接只会造成内容重复
            if (!Objects.equals(prev.contextPrefix(), curr.contextPrefix())) {
                log.debug("[overlap] chunk#{} 与上一块不在同一小节 ('{}' vs '{}')，跳过重叠",
                        i, prev.contextPrefix(), curr.contextPrefix());
                result.add(curr);
                continue;
            }

            int desiredOverlap = overlapTokens;
            int maxAllowedOverlap = maxTokens - curr.tokenCount;
            if (maxAllowedOverlap <= 0) {
                log.info("[overlap] chunk#{} 已满 (tokens={}, max={})，跳过重叠。" +
                                "若频繁出现，说明存在不可拆分超大块",
                        i, curr.tokenCount, maxTokens);
                result.add(curr);
                continue;
            }
            int actualTarget = Math.min(desiredOverlap, maxAllowedOverlap);
            if (actualTarget < desiredOverlap) {
                log.warn("[overlap] chunk#{} 空间不足，期望重叠={}, 实际={} (currTokens={}, max={})",
                        i, desiredOverlap, actualTarget, curr.tokenCount, maxTokens);
            }

            String prevBody = prev.body();
            int prevBodyTokens = tokenEstimator.estimateTokenCountInText(prevBody);

            // 上一块正文不超过重叠预算：复制它等于整块重复，直接跳过
            if (prevBodyTokens <= actualTarget) {
                log.debug("[overlap] chunk#{} 上一块正文仅 {} tokens（预算 {}），" +
                        "整块复制会完全重复，跳过重叠", i, prevBodyTokens, actualTarget);
                result.add(curr);
                continue;
            }

            // 重叠最多占上一块正文的一半，避免大面积重复
            int cappedTarget = Math.min(actualTarget, prevBodyTokens / 2);
            if (cappedTarget < MIN_MEANINGFUL_OVERLAP) {
                log.debug("[overlap] chunk#{} 上一块正文 {} tokens 可重叠上限仅 {} tokens，" +
                        "低于有意义阈值，跳过重叠", i, prevBodyTokens, cappedTarget);
                result.add(curr);
                continue;
            }

            String overlapText = extractTailByText(prevBody, cappedTarget);

            // 当前片正文已以某标题行开头，而重叠文本又包含同一标题行时，
            // 截掉重叠中该标题行起的内容，避免同一片内标题重复出现
            String currBody = curr.body();
            String firstLine = currBody.stripLeading().split("\n", 2)[0].strip();
            if (!overlapText.isEmpty() && firstLine.matches("^#{1,6}\\s+.*$")) {
                int idx = overlapText.indexOf(firstLine);
                if (idx >= 0 && (idx == 0 || overlapText.charAt(idx - 1) == '\n')) {
                    overlapText = overlapText.substring(0, idx).strip();
                }
            }

            if (overlapText.isEmpty() && cappedTarget >= MIN_MEANINGFUL_OVERLAP) {
                log.warn("[overlap] chunk#{} 期望重叠={} tokens，但提取结果为空。" +
                        "prevBody 尾部可能全为空白或段落分隔符", i, cappedTarget);
            }

            if (!overlapText.isEmpty()) {
                // 重叠必须拼进正文内部：放在上下文前缀之前会让 body() 无法剥离前缀，
                // 进而导致父块/去重逻辑把 "**上下文**:" 残留当成正文（历史多前缀问题的根因）
                String newBody = overlapText + "\n\n" + currBody;
                String newText = wrapWithContext(newBody, curr.contextPrefix);
                int newTokens = tokenEstimator.estimateTokenCountInText(newText);
                log.debug("[overlap] chunk#{} 期望={}, 实际增加={} tokens",
                        i, cappedTarget, newTokens - curr.tokenCount);
                result.add(new Chunk(newText, newTokens, curr.contextPrefix,
                        curr.metadata(), curr.hardSplit()));
            } else {
                result.add(curr);
            }
        }
        return result;
    }

    /**
     * <h3>从文本尾部按段落提取指定 token 数量的内容</h3>
     */
    private String extractTailByText(String text, int targetTokens) {
        if (text == null || text.isEmpty() || targetTokens <= 0) return "";

        String[] paragraphs = text.split(
                "\\n\\s*\\n|\\n\\s*---\\s*\\n|\\n\\s*\\*\\*\\*\\s*\\n");

        StringBuilder tail = new StringBuilder();
        int tokens = 0;

        for (int i = paragraphs.length - 1; i >= 0; i--) {
            String para = paragraphs[i].strip();
            if (para.isEmpty()) continue;

            int paraTokens = tokenEstimator.estimateTokenCountInText(para);

            // 单段本身超预算：优先按句子边界回退，避免重叠起点落在句子中间
            if (paraTokens > targetTokens) {
                int remain = targetTokens - tokens;
                if (remain <= 0) break;
                String truncated = extractTailBySentences(para, remain);
                if (truncated.isEmpty()) {
                    // 截断后为空（全空白/分隔符），退化为按字符长度粗截
                    int fallbackLen = Math.min(para.length(), remain * 2);
                    String fallback = para.substring(para.length() - fallbackLen).strip();
                    if (!fallback.isEmpty()) {
                        truncated = fallback;
                    }
                }
                if (!truncated.isEmpty()) {
                    if (tail.length() == 0) {
                        tail.insert(0, truncated);
                    } else {
                        tail.insert(0, truncated + "\n\n");
                    }
                }
                break;
            }

            // 已有内容且再加会超过目标 → 停止
            if (tail.length() > 0 && tokens + paraTokens > targetTokens) break;

            if (tail.length() == 0) {
                tail.insert(0, para);
            } else {
                tail.insert(0, para + "\n\n");
            }
            tokens += paraTokens;
        }
        return tail.toString().strip();
    }

    /**
     * <h3>按句子边界从段尾提取重叠内容</h3>
     *
     * <p>重叠前缀必须整句开头：按 token 硬截断会让下一块以半句起始
     * （如"但是自卑就是这样，不行。"），语义重心偏移，且与完整正文块重复召回。
     * 这里从段尾逐句向前累加，预算不足即停止；只有单句本身超预算时才退化为 token 截断。</p>
     *
     * @param paragraph    超长段落
     * @param targetTokens 剩余可用的重叠 token 预算
     * @return 以完整句开头的重叠文本
     */
    private String extractTailBySentences(String paragraph, int targetTokens) {
        BreakIterator iterator = BreakIterator.getSentenceInstance(Locale.ROOT);
        iterator.setText(paragraph);
        List<String> sentences = new ArrayList<>();
        int start = iterator.first();
        int end = iterator.next();
        while (end != BreakIterator.DONE) {
            String sentence = paragraph.substring(start, end).strip();
            if (!sentence.isEmpty()) {
                sentences.add(sentence);
            }
            start = end;
            end = iterator.next();
        }
        if (sentences.isEmpty()) {
            return TextTokenUtils.truncateTailByTokens(paragraph, targetTokens, tokenEstimator);
        }

        StringBuilder tail = new StringBuilder();
        int tokens = 0;
        for (int i = sentences.size() - 1; i >= 0; i--) {
            String sentence = sentences.get(i);
            int sentenceTokens = tokenEstimator.estimateTokenCountInText(sentence);
            // 单句超预算：无句边界可用，只能按 token 截断（极少见）
            if (sentenceTokens > targetTokens) {
                if (tail.length() == 0) {
                    return TextTokenUtils.truncateTailByTokens(sentence, targetTokens, tokenEstimator);
                }
                break;
            }
            if (tokens + sentenceTokens > targetTokens) {
                break;
            }
            tail.insert(0, sentence);
            tokens += sentenceTokens;
        }
        return tail.toString().strip();
    }

    // ======================== 上下文前缀 ========================

    private String buildContextPrefix(String currentPrefix, Section section) {
        if (section.title.isEmpty()) return currentPrefix;
        String titleText = section.title.replaceFirst("^#+\\s+", "").strip();
        return currentPrefix.isEmpty()
                ? titleText
                : currentPrefix + " > " + titleText;
    }

    // ======================== 内部数据结构 ========================

    record BlockSpan(int start, int end, String text, boolean isSplittable) {}

    static class ContentBlock {
        final String text;
        final boolean isSplittable;

        ContentBlock(String text, boolean isSplittable) {
            this.text = text;
            this.isSplittable = isSplittable;
        }
    }

    /**
     * <h3>切片结果（Chunk）</h3>
     */
    public static class Chunk {
        private final String text;
        private final int tokenCount;
        private final String contextPrefix;
        private final Map<String, String> metadata;
        /** 是否由「单句超长硬切」产生，用于统计与告警 */
        private final boolean hardSplit;

        public Chunk(String text, int tokenCount, String contextPrefix) {
            this(text, tokenCount, contextPrefix, new HashMap<>(), false);
        }

        public Chunk(String text, int tokenCount, String contextPrefix, Map<String, String> metadata) {
            this(text, tokenCount, contextPrefix, metadata, false);
        }

        public Chunk(String text, int tokenCount, String contextPrefix,
                     Map<String, String> metadata, boolean hardSplit) {
            this.text = text;
            this.tokenCount = tokenCount;
            this.contextPrefix = contextPrefix;
            this.metadata = metadata != null ? metadata : new HashMap<>();
            this.hardSplit = hardSplit;
        }

        public String text() { return text; }
        public int tokenCount() { return tokenCount; }
        public String contextPrefix() { return contextPrefix; }
        public Map<String, String> metadata() { return metadata; }
        public boolean hardSplit() { return hardSplit; }

        /**
         * 返回不含上下文前缀的正文。
         */
        public String body() {
            return stripContextPrefix(text);
        }

        @Override
        public String toString() {
            return "Chunk{tokens=" + tokenCount +
                    ", prefix='" + contextPrefix + "'" +
                    ", text='" + text.substring(0, Math.min(80, text.length()))
                    + "...'}";
        }
    }
}