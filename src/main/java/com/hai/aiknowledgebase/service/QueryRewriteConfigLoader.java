package com.hai.aiknowledgebase.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hai.aiknowledgebase.queryrewrite.QueryRewriteService;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 查询改写配置加载器
 *
 * <h2>职责</h2>
 * 从 classpath 下的 JSON 文件中加载三类配置数据，并提供线程安全的读取接口：
 * <ul>
 *   <li><b>同义词词典</b>（synonyms.json）：key → 同义词列表，
 *       用于 L1/L2 查询扩展，丰富搜索关键词</li>
 *   <li><b>固定映射</b>（fixed-mapping.json）：分两类规则 ——
 *       {@code normalize}（原始词 → 标准词，替换）与 {@code expand}（原始词 → 追加串）</li>
 *   <li><b>停用词表</b>（stopwords.json）：中英文停用词，
 *       用于 L2 分词后过滤无意义词汇</li>
 * </ul>
 *
 * <h2>架构设计</h2>
 * <h3>Copy-on-Write 并发模型</h3>
 * 使用 {@link AtomicReference} 持有配置数据，加载时整体替换引用，
 * 读取时无需加锁，实现无锁线程安全：
 * <pre>{@code
 * synonymDict.set(newDict);  // 写入：原子替换整个 Map
 * synonymDict.get();         // 读取：获取快照引用
 * }</pre>
 *
 * <h3>三层容错机制</h3>
 * <ol>
 *   <li><b>文件正常</b>：加载 JSON 文件内容</li>
 *   <li><b>文件缺失/损坏 + 首次启动</b>：使用硬编码兜底数据，保证服务不中断</li>
 *   <li><b>文件缺失/损坏 + 热加载</b>：保留内存中的旧数据，记录 ERROR 日志</li>
 * </ol>
 *
 * <h3>热加载机制</h3>
 * 通过 {@link Scheduled} 每 5 分钟检查各配置文件的最后修改时间（mtime），
 * 仅在文件发生变化时才重新加载。支持通过 {@link #reload()} 手动触发。
 *
 * <h2>配置路径</h2>
 * 通过 Spring 的 {@code @Value} 注入，默认值如下：
 * <ul>
 *   <li>同义词：{@code query-rewrite/synonyms.json}</li>
 *   <li>固定映射：{@code query-rewrite/fixed-mapping.json}</li>
 *   <li>停用词：{@code query-rewrite/stopwords.json}</li>
 * </ul>
 *
 * <h2>已知限制</h2>
 * <ul>
 *   <li>配置文件在 JAR 包内时，无法获取文件修改时间（mtime=0），热加载不会触发</li>
 *   <li>生产环境建议将配置文件放在 JAR 外部目录，以支持热加载</li>
 *   <li>兜底数据是硬编码的，与 JSON 文件变更需同步维护</li>
 * </ul>
 *
 * @see QueryRewriteService 查询改写服务（本类的消费者）
 */
@Slf4j
@Component
public class QueryRewriteConfigLoader {

    /**
     * 固定映射规则。
     *
     * @param from       原始词，用于匹配
     * @param to         {@code expand=false} 时为替换目标词；{@code expand=true} 时为追加串
     * @param expand     true 表示命中后追加，false 表示命中后替换
     * @param confidence 命中后的置信度（0.0~1.0）
     */
    public record MappingRule(String from, String to, boolean expand, double confidence) {
    }

    @Value("${query-rewrite.config.synonyms-path:query-rewrite/synonyms.json}")
    private String synonymsPath;

    @Value("${query-rewrite.config.fixed-mapping-path:query-rewrite/fixed-mapping.json}")
    private String fixedMappingPath;

    @Value("${query-rewrite.config.stopwords-path:query-rewrite/stopwords.json}")
    private String stopwordsPath;

    private final ObjectMapper objectMapper = new ObjectMapper();

    // 线程安全的引用（Copy-on-Write 模式）
    private final AtomicReference<Map<String, List<String>>> synonymDict = new AtomicReference<>(new HashMap<>());
    private final AtomicReference<List<MappingRule>> normalizeRules = new AtomicReference<>(List.of());
    private final AtomicReference<List<MappingRule>> expandRules = new AtomicReference<>(List.of());
    private final AtomicReference<Set<String>> stopWords = new AtomicReference<>(new HashSet<>());

    // 记录各配置文件最后修改时间，用于增量判断
    private volatile long lastSynonymModify = 0;
    private volatile long lastFixedMappingModify = 0;
    private volatile long lastStopwordsModify = 0;

    // ==================== 公共读接口 ====================

    /**
     * 获取同义词词典
     *
     * <p>返回当前加载的同义词数据快照，key 为基准词，value 为同义词列表。
     * 返回的 Map 不可修改，但内部 List 仍可修改（调用方不应修改）。</p>
     *
     * <h3>示例</h3>
     * <pre>{@code
     * {"换工作": ["职业转换", "跳槽", "转行"], "薪资": ["工资", "薪酬", "收入"]}
     * }</pre>
     *
     * @return 不可修改的同义词词典视图，永不返回 null
     */
    public Map<String, List<String>> getSynonymDict() {
        return Collections.unmodifiableMap(synonymDict.get());
    }

    /**
     * 获取"归一化"规则（命中后替换为目标词）
     *
     * <h3>示例</h3>
     * <pre>{@code
     * [ MappingRule(from="讲稿", to="讲义", expand=false, confidence=0.95) ]
     * }</pre>
     *
     * @return 不可修改的规则快照，永不返回 null
     */
    public List<MappingRule> getNormalizeRules() {
        return List.copyOf(normalizeRules.get());
    }

    /**
     * 获取"追加"规则（命中后在原词后追加，不替换原词）
     *
     * <h3>示例</h3>
     * <pre>{@code
     * [ MappingRule(from="API", to=" 接口", expand=true, confidence=0.90) ]
     * }</pre>
     *
     * @return 不可修改的规则快照，永不返回 null
     */
    public List<MappingRule> getExpandRules() {
        return List.copyOf(expandRules.get());
    }

    /**
     * 获取停用词表
     *
     * <p>返回当前加载的停用词集合快照，包含中英文停用词。
     * 英文停用词已统一转为小写。返回的 Set 不可修改。</p>
     *
     * @return 不可修改的停用词集合视图，永不返回 null
     */
    public Set<String> getStopWords() {
        return Collections.unmodifiableSet(stopWords.get());
    }

    /**
     * 获取所有词典 key（合并同义词词典 key/value + 固定映射 key）
     *
     * <p>供纠错模块使用，返回所有已知的合法词汇。纠错时如果 token 不在该集合中，
     * 则判定为疑似错别字并尝试纠正。</p>
     *
     * @return 所有词典 key 的集合（不可修改），永不返回 null
     */
    public Set<String> getAllDictionaryKeys() {
        Set<String> keys = new java.util.LinkedHashSet<>();
        Map<String, java.util.List<String>> synDict = synonymDict.get();
        if (synDict != null) {
            keys.addAll(synDict.keySet());
            for (java.util.List<String> values : synDict.values()) {
                if (values != null) {
                    keys.addAll(values);
                }
            }
        }
        // 归一化规则：from 与 to 都是合法词，避免正确术语被纠错层误判
        for (MappingRule rule : normalizeRules.get()) {
            keys.add(rule.from());
            keys.add(rule.to());
        }
        // 追加规则：from 是用户常用词，属合法词；追加串不是独立词，不加入
        for (MappingRule rule : expandRules.get()) {
            keys.add(rule.from());
        }
        return Collections.unmodifiableSet(keys);
    }

    /**
     * 判断指定词是否为停用词
     *
     * <p>对输入做 trim 和 toLowerCase 处理后进行精确匹配。
     * 大小写不敏感（英文停用词在加载时已转为小写）。</p>
     *
     * @param word 待检查的词
     * @return true 表示该词是停用词，null 或空字符串返回 false
     */
    public boolean isStopWord(String word) {
        if (word == null || word.isEmpty()) return false;
        return stopWords.get().contains(word.trim().toLowerCase());
    }

    // ==================== 初始化 & 定时刷新 ====================

    /**
     * Bean 初始化钩子，在依赖注入完成后自动调用
     *
     * <p>Spring 容器启动时执行，加载全部三类配置文件。
     * 若文件缺失或损坏，自动使用硬编码兜底数据，确保服务正常启动。</p>
     */
    @PostConstruct
    public void init() {
        log.info("初始化 QueryRewriteConfigLoader...");
        loadAll();
    }

    /**
     * 定时刷新任务：每 5 分钟检查文件修改时间并增量加载
     *
     * <h3>执行逻辑</h3>
     * <ol>
     *   <li>获取各配置文件的当前 mtime（修改时间戳）</li>
     *   <li>与上次加载时记录的 mtime 比较</li>
     *   <li>仅当 mtime 发生变化时，才调用对应的 load 方法</li>
     *   <li>若有任一文件被重新加载，输出汇总日志</li>
     * </ol>
     *
     * <h3>Cron 表达式</h3>
     * {@code 0 *{@literal /}5 * * * ?} —— 每 5 分钟整点触发（0, 5, 10, 15...）
     *
     * <h3>注意事项</h3>
     * <ul>
     *   <li>配置文件在 JAR 包内时 mtime 为 0，不会触发重新加载</li>
     *   <li>文件被删除后 mtime 为 0，不会触发重新加载（保留旧数据）</li>
     * </ul>
     */
    @Scheduled(cron = "0 */5 * * * ?")
    public void scheduledReload() {
        boolean anyLoaded = false;

        if (getFileModifyTime(synonymsPath) > lastSynonymModify) {
            anyLoaded |= loadSynonyms();
        }
        if (getFileModifyTime(fixedMappingPath) > lastFixedMappingModify) {
            anyLoaded |= loadFixedMapping();
        }
        if (getFileModifyTime(stopwordsPath) > lastStopwordsModify) {
            anyLoaded |= loadStopwords();
        }

        if (anyLoaded) {
            log.info("配置文件热加载完成（部分或全部）。当前状态：同义词[{}组]，固定映射[{}条]，停用词[{}个]",
                    synonymDict.get().size(), totalRuleCount(), stopWords.get().size());
        }
    }

    /**
     * 手动触发全量热加载
     *
     * <p>供管理端 API 调用，强制重新加载全部三类配置文件。
     * 与定时刷新不同，此方法忽略 mtime 检查，无条件执行加载。</p>
     */
    public void reload() {
        log.info("手动触发热加载...");
        loadAll();
    }

    // ==================== 私有加载逻辑（统一返回 boolean） ====================

    /**
     * 全量加载所有配置文件
     *
     * <p>依次加载同义词、固定映射、停用词，不检查返回值。
     * 各子方法内部已处理容错逻辑（文件缺失、JSON 损坏等）。</p>
     */
    private void loadAll() {
        loadSynonyms();
        loadFixedMapping();
        loadStopwords();
    }

    /**
     * 加载同义词配置
     *
     * <h3>三种场景</h3>
     * <table border="1">
     *   <tr><th>场景</th><th>条件</th><th>行为</th><th>返回值</th></tr>
     *   <tr><td>正常加载</td><td>文件存在且 JSON 合法</td><td>更新 synonymDict 和 mtime</td><td>true</td></tr>
     *   <tr><td>首次启动+文件缺失</td><td>synonymDict 为空</td><td>使用硬编码兜底</td><td>true</td></tr>
     *   <tr><td>热加载+文件缺失</td><td>synonymDict 非空</td><td>保留旧数据，记录 ERROR</td><td>false</td></tr>
     *   <tr><td>首次启动+JSON 损坏</td><td>synonymDict 为空</td><td>使用硬编码兜底</td><td>true</td></tr>
     *   <tr><td>热加载+JSON 损坏</td><td>synonymDict 非空</td><td>保留旧数据，记录 ERROR</td><td>false</td></tr>
     * </table>
     *
     * @return true 表示新数据已生效（含兜底），false 表示保留旧数据
     */
    private boolean loadSynonyms() {
        try {
            Map<String, List<String>> newDict = loadSynonymsFromFile(synonymsPath);

            // ✅ 情况一：文件读取成功（可能为空，也可能是真实数据）
            if (newDict != null) {
                synonymDict.set(newDict);
                lastSynonymModify = getFileModifyTime(synonymsPath);
                log.info("同义词配置加载成功，当前共 {} 组", newDict.size());
                return true;  // ✅ 修复：加载成功返回 true
            }

            // ❌ 情况二：文件不存在（返回了 null）
            if (synonymDict.get().isEmpty()) {
                // 首次启动，文件缺失，启用硬编码兜底
                synonymDict.set(getFallbackSynonyms());
                log.warn("同义词文件缺失，首次启动使用硬编码兜底数据，共 {} 组", synonymDict.get().size());
                return true;  // 虽然用了兜底，但服务正常启动，算“成功”
            } else {
                // 热加载时文件突然丢失，保留旧数据
                log.error("同义词文件突然消失！保留当前内存中的 {} 组旧数据，请尽快恢复文件", synonymDict.get().size());
                return false;  // 加载失败，因为文件没了
            }

        } catch (Exception e) {
            // ⚠️ 情况三：JSON解析失败
            log.error("同义词文件解析失败（JSON格式错误），保留当前内存数据不动", e);
            if (synonymDict.get().isEmpty()) {
                // 首次启动且文件坏了，用兜底
                synonymDict.set(getFallbackSynonyms());
                log.warn("首次启动且文件解析失败，使用硬编码兜底");
                return true;
            }
            return false;  // 热加载时解析失败，保留旧数据
        }
    }

    /**
     * 加载固定映射配置
     *
     * <h3>处理逻辑</h3>
     * 与 {@link #loadSynonyms()} 采用相同的三层容错策略。
     * 解析后分别更新 {@code normalizeRules} 与 {@code expandRules} 两个规则列表。
     *
     * @return true 表示新数据已生效（含兜底），false 表示保留旧数据
     */
    private boolean loadFixedMapping() {
        try {
            FixedMappingResult result = loadFixedMappingFromFile(fixedMappingPath);

            // ✅ 情况一：文件读取成功
            if (result != null) {
                normalizeRules.set(result.normalize);
                expandRules.set(result.expand);
                lastFixedMappingModify = getFileModifyTime(fixedMappingPath);
                log.info("固定映射加载成功，替换规则 {} 条，追加规则 {} 条",
                        result.normalize.size(), result.expand.size());
                return true;
            }

            // ❌ 情况二：文件不存在
            if (isEmptyRules()) {
                applyFallbackRules();
                log.warn("固定映射文件缺失，首次启动使用硬编码兜底");
                return true;
            } else {
                log.error("固定映射文件突然消失！保留当前内存中的 {} 条旧数据", totalRuleCount());
                return false;
            }

        } catch (Exception e) {
            log.error("固定映射解析失败（JSON格式错误），保留当前内存数据", e);
            if (isEmptyRules()) {
                applyFallbackRules();
                log.warn("首次启动且文件解析失败，使用硬编码兜底");
                return true;
            }
            return false;
        }
    }

    /**
     * 加载停用词配置
     *
     * <h3>处理逻辑</h3>
     * 与 {@link #loadSynonyms()} 采用相同的三层容错策略。
     * <b>注意：</b>空 Set 与 null 语义不同——空 Set 表示运维有意清空所有停用词，
     * null 表示文件不存在。
     *
     * @return true 表示新数据已生效（含兜底），false 表示保留旧数据
     */
    private boolean loadStopwords() {
        try {
            Set<String> newStopWords = loadStopwordsFromFile(stopwordsPath);

            // ✅ 情况一：文件读取成功（注意：null 代表文件缺失，空Set代表运维想清空）
            if (newStopWords != null) {
                stopWords.set(newStopWords);
                lastStopwordsModify = getFileModifyTime(stopwordsPath);
                log.info("停用词加载成功，共 {} 个", newStopWords.size());
                return true;  // ✅ 修复：增加返回
            }

            // ❌ 情况二：文件不存在
            if (stopWords.get().isEmpty()) {
                stopWords.set(getFallbackStopWords());
                log.warn("停用词文件缺失，首次启动使用硬编码兜底，共 {} 个", stopWords.get().size());
                return true;
            } else {
                log.error("停用词文件突然消失！保留当前内存中的 {} 个旧数据", stopWords.get().size());
                return false;
            }

        } catch (Exception e) {
            log.error("停用词解析失败（JSON格式错误），保留当前内存数据", e);
            if (stopWords.get().isEmpty()) {
                stopWords.set(getFallbackStopWords());
                log.warn("首次启动且文件解析失败，使用硬编码兜底");
                return true;
            }
            return false;
        }
    }

    // ==================== 文件解析核心（底层只搬运，不决策） ====================

    /**
     * 从 classpath 加载同义词
     *
     * <h3>JSON 结构</h3>
     * <pre>{@code
     * {
     *   "entries": [
     *     { "enabled": true, "key": "换工作", "synonyms": ["职业转换", "跳槽", "转行"] },
     *     { "enabled": false, "key": "disabled_example", "synonyms": ["xxx"] }
     *   ]
     * }
     * }</pre>
     *
     * <h3>字段说明</h3>
     * <ul>
     *   <li><b>enabled</b>：是否启用该组同义词，默认 true。设为 false 可临时禁用而不删除配置</li>
     *   <li><b>key</b>：基准词，查询中匹配此词时触发同义词扩展</li>
     *   <li><b>synonyms</b>：同义词数组，命中 key 时追加到扩展关键词中</li>
     * </ul>
     *
     * <h3>设计原则</h3>
     * 本方法只负责"搬运"——将 JSON 解析为 Map，不包含任何决策逻辑
     * （如文件缺失时是否使用兜底）。决策责任由上层 {@link #loadSynonyms()} 承担。
     *
     * @param classpath classpath 下的文件路径
     * @return 解析成功返回 Map（可能为空），文件不存在返回 null，解析失败抛出异常
     * @throws Exception JSON 解析失败时抛出
     */
    private Map<String, List<String>> loadSynonymsFromFile(String classpath) throws Exception {
        try (InputStream is = getClass().getClassLoader().getResourceAsStream(classpath)) {
            if (is == null) {
                log.error("同义词文件不存在: {}", classpath);
                return null;  // ✅ 文件缺失返回 null
            }

            JsonNode root = objectMapper.readTree(is);
            JsonNode entries = root.get("entries");
            Map<String, List<String>> dict = new HashMap<>();
            if (entries != null && entries.isArray()) {
                for (JsonNode entry : entries) {
                    boolean enabled = entry.has("enabled") ? entry.get("enabled").asBoolean() : true;
                    if (!enabled) continue;
                    String key = entry.get("key").asText();
                    List<String> synonyms = new ArrayList<>();
                    entry.get("synonyms").forEach(node -> synonyms.add(node.asText()));
                    dict.put(key, synonyms);
                }
            }
            // ✅ 不管是否为空，都返回 dict（不在这里返回 fallback）
            return dict;
        }
    }

    /**
     * 从 classpath 加载固定映射
     *
     * <h3>JSON 结构</h3>
     * <pre>{@code
     * {
     *   "normalize": [
     *     { "enabled": true, "from": "讲稿", "to": "讲义", "confidence": 0.95 }
     *   ],
     *   "expand": [
     *     { "enabled": true, "from": "API", "append": " 接口", "confidence": 0.90 }
     *   ]
     * }
     * }</pre>
     *
     * <h3>字段说明</h3>
     * <ul>
     *   <li><b>normalize</b>：命中后把 from 替换为 to，用于术语对齐</li>
     *   <li><b>expand</b>：命中后在 from 之后追加 append，保留原词，用于补全限定词</li>
     *   <li><b>enabled</b>：是否启用该条规则，默认 true</li>
     *   <li><b>confidence</b>：置信度，默认 0.95</li>
     * </ul>
     *
     * @param classpath classpath 下的文件路径
     * @return 解析成功返回 FixedMappingResult（列表可能为空），文件不存在返回 null，解析失败抛出异常
     */
    private FixedMappingResult loadFixedMappingFromFile(String classpath) throws Exception {
        try (InputStream is = getClass().getClassLoader().getResourceAsStream(classpath)) {
            if (is == null) {
                log.error("固定映射文件不存在: {}", classpath);
                return null;
            }

            JsonNode root = objectMapper.readTree(is);
            if (root.get("normalize") == null && root.get("expand") == null && root.get("entries") != null) {
                log.warn("固定映射配置仍为旧版 entries 结构，已不再生效，请迁移为 normalize / expand");
            }
            List<MappingRule> normalize = parseRules(root.get("normalize"), false);
            List<MappingRule> expand = parseRules(root.get("expand"), true);
            return new FixedMappingResult(normalize, expand);
        }
    }

    /** 解析 normalize / expand 规则数组，跳过 enabled=false 与缺少必填字段的条目。 */
    private List<MappingRule> parseRules(JsonNode array, boolean expand) {
        List<MappingRule> rules = new ArrayList<>();
        if (array == null || !array.isArray()) {
            return rules;
        }
        for (JsonNode entry : array) {
            boolean enabled = !entry.has("enabled") || entry.get("enabled").asBoolean();
            if (!enabled) continue;

            String from = entry.path("from").asText("").trim();
            String to = expand ? entry.path("append").asText("") : entry.path("to").asText("");
            if (from.isEmpty() || to.isBlank()) {
                log.warn("固定映射条目缺少 from 或 {}，已跳过: {}", expand ? "append" : "to", entry);
                continue;
            }
            double conf = entry.has("confidence") ? entry.get("confidence").asDouble() : 0.95;
            rules.add(new MappingRule(from, to, expand, conf));
        }
        return rules;
    }

    /**
     * 从 classpath 加载停用词
     *
     * <h3>JSON 结构</h3>
     * <pre>{@code
     * {
     *   "zh": ["的", "了", "是", "在"],
     *   "en": ["the", "a", "an", "is"]
     * }
     * }</pre>
     *
     * <h3>字段说明</h3>
     * <ul>
     *   <li><b>zh</b>：中文停用词列表</li>
     *   <li><b>en</b>：英文停用词列表（加载时自动转为小写）</li>
     * </ul>
     * 中英文停用词合并到同一个 Set 中，英文词统一小写以支持大小写不敏感匹配。
     *
     * @param classpath classpath 下的文件路径
     * @return 解析成功返回 Set（可能为空），文件不存在返回 null，解析失败抛出异常
     */
    private Set<String> loadStopwordsFromFile(String classpath) throws Exception {
        try (InputStream is = getClass().getClassLoader().getResourceAsStream(classpath)) {
            if (is == null) {
                log.error("停用词文件不存在: {}", classpath);
                return null;
            }

            JsonNode root = objectMapper.readTree(is);
            Set<String> stopWordsSet = new HashSet<>();
            if (root.has("zh")) {
                root.get("zh").forEach(node -> stopWordsSet.add(node.asText()));
            }
            if (root.has("en")) {
                root.get("en").forEach(node -> stopWordsSet.add(node.asText().toLowerCase()));
            }
            return stopWordsSet;
        }
    }

    // ==================== 兜底硬编码（保证服务不中断） ====================

    /**
     * 同义词兜底数据
     *
     * <p>当 synonyms.json 文件缺失或解析失败且内存中无旧数据时使用。
     * 包含最基础的同义词组，确保查询扩展功能不中断。</p>
     *
     * <h3>维护提醒</h3>
     * 兜底数据应与 JSON 文件内容保持同步。若 JSON 文件新增了重要的同义词组，
     * 建议同步更新此方法，确保文件缺失时服务质量不降级过多。
     *
     * @return 兜底同义词词典
     */
    private Map<String, List<String>> getFallbackSynonyms() {
        Map<String, List<String>> fallback = new HashMap<>();
        fallback.put("换工作", Arrays.asList("职业转换", "跳槽", "转行"));
        fallback.put("薪资", Arrays.asList("工资", "薪酬", "收入"));
        fallback.put("配置", Arrays.asList("设置", "参数"));
        return fallback;
    }

    /**
     * 固定映射兜底数据
     *
     * <p>当 fixed-mapping.json 文件缺失或解析失败且内存中无旧数据时使用。
     * 与 JSON 中的 normalize / expand 两段保持一一对应。</p>
     */
    private void applyFallbackRules() {
        normalizeRules.set(List.of(
                new MappingRule("讲稿", "讲义", false, 0.95)));
        expandRules.set(List.of(
                new MappingRule("专升本", " 3500词", true, 0.95),
                new MappingRule("API", " 接口", true, 0.90)));
    }

    /** 是否尚未加载到任何固定映射规则（用于区分“首次启动”与“热加载失败”）。 */
    private boolean isEmptyRules() {
        return normalizeRules.get().isEmpty() && expandRules.get().isEmpty();
    }

    /** 当前生效的固定映射规则总数，仅用于日志。 */
    private int totalRuleCount() {
        return normalizeRules.get().size() + expandRules.get().size();
    }

    /**
     * 停用词兜底数据
     *
     * <p>当 stopwords.json 文件缺失或解析失败且内存中无旧数据时使用。
     * 包含最基础的中英文停用词，确保分词过滤功能不中断。</p>
     *
     * @return 兜底停用词集合
     */
    private Set<String> getFallbackStopWords() {
        return new HashSet<>(Arrays.asList("的", "了", "在", "是", "我", "有", "和", "就",
                "the", "a", "an", "is", "are", "was", "were"));
    }

    // ==================== 工具方法 ====================

    /**
     * 获取 classpath 文件的最后修改时间
     *
     * <h3>工作原理</h3>
     * 通过 {@link ClassLoader#getResource(String)} 获取文件 URL，判断协议类型：
     * <ul>
     *   <li><b>file:// 协议</b>：文件在文件系统上，可读取 {@link Files#getLastModifiedTime(Path)}</li>
     *   <li><b>jar:// 协议</b>：文件在 JAR 包内，无法获取修改时间，返回 0</li>
     * </ul>
     *
     * <h3>返回值含义</h3>
     * <ul>
     *   <li>返回 &gt; 0：文件在文件系统上，返回值为 Unix 毫秒时间戳</li>
     *   <li>返回 0：文件在 JAR 包内或文件不存在，无法检测修改</li>
     * </ul>
     * 返回 0 时，{@link #scheduledReload()} 中的 mtime 比较（{@code > lastXxxModify}）不会触发，
     * 因此 JAR 包内的配置文件不支持热加载。
     *
     * <h3>生产环境建议</h3>
     * 将配置文件放在 JAR 外部目录（如 {@code /etc/app/query-rewrite/}），
     * 通过 Spring 的 {@code spring.config.additional-location} 或修改 classpath 使其被加载。
     *
     * @param classpath classpath 下的文件路径
     * @return 文件修改时间的毫秒时间戳，无法获取时返回 0
     */
    private long getFileModifyTime(String classpath) {
        try {
            java.net.URL url = getClass().getClassLoader().getResource(classpath);
            if (url != null && "file".equals(url.getProtocol())) {
                Path path = Paths.get(url.toURI());
                return Files.getLastModifiedTime(path).toMillis();
            }
        } catch (Exception e) {
            // 忽略，文件不在文件系统（如在jar包中），返回0表示无法检测
        }
        return 0;
    }

    /**
     * 固定映射加载结果
     *
     * <p>封装一次文件解析产生的两类规则，避免通过多个返回值或输出参数传递。</p>
     *
     * <h3>字段</h3>
     * <ul>
     *   <li><b>normalize</b>：替换类规则（from → to）</li>
     *   <li><b>expand</b>：追加类规则（from → append）</li>
     * </ul>
     * 两个列表分别对应 JSON 的 normalize 与 expand 段。
     */
    private static class FixedMappingResult {
        final List<MappingRule> normalize;
        final List<MappingRule> expand;

        FixedMappingResult(List<MappingRule> normalize, List<MappingRule> expand) {
            this.normalize = normalize;
            this.expand = expand;
        }
    }
}