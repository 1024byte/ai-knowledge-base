package com.hai.aiknowledgebase.service;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * <h2>Prompt 值读取器（运行时统一入口）</h2>
 *
 * <p>与 {@link ParamValueProvider} 平行存在：
 * ParamValueProvider 读检索调优参数，PromptValueProvider 读 Prompt 模板。
 * 调用方式完全一致 —— 都是 {@code provider.getText(key, fallback)}。</p>
 *
 * <h3>解析顺序</h3>
 * <ol>
 *   <li>ParamOverrideScope 快照（评测 Case 执行期间冻结，保证一次评测运行内参数不变）</li>
 *   <li>DB 中 APPLIED 版本 content（PromptService.resolve() 内部有 30s Caffeine）</li>
 *   <li>fallback（Java 硬编码常量，bootstrap 安全兜底）</li>
 * </ol>
 *
 * <h3>启动时打印生效来源</h3>
 * <p>@PostConstruct 中对已知 prompt key 打印一个表，让运维一眼看到
 * 「当前生效的 prompt 来自 DB 还是 Java 常量」。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PromptValueProvider {

    private final PromptService promptService;

    /** DB 读取失败日志限流标记：首个失败打印 error，后续静默，直到读取恢复 */
    private final java.util.concurrent.atomic.AtomicBoolean resolveErrorLogged =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * 获取指定 key 的生效 Prompt 内容。
     *
     * @param key      Prompt 唯一键，如 "rag.system"
     * @param fallback Java 硬编码兜底（DB 未配置时返回）
     * @return 生效内容
     */
    public String getText(String key, String fallback) {
        // 1. 评测快照优先（ParamOverrideScope 复用同一个快照机制）
        String overridden = ParamOverrideScope.get(key);
        if (overridden != null) {
            return overridden;
        }
        // 2. DB APPLIED 版本（内部 30s Caffeine 缓存）
        //    表未初始化 / DB 暂时不可用时降级为 Java 兜底，绝不打断问答主链路
        try {
            String dbValue = promptService.resolve(key);
            if (dbValue != null) {
                resolveErrorLogged.set(false);
                return dbValue;
            }
        } catch (Exception e) {
            // 高频调用下限流：同一批故障只打印一次，避免刷屏
            if (resolveErrorLogged.compareAndSet(false, true)) {
                log.error("[PROMPT] 读取 {} 失败，已降级为 Java 硬编码兜底（同类错误不再重复打印）: {}",
                        key, e.getMessage());
            }
        }
        // 3. Java 硬编码兜底
        return fallback;
    }

    /**
     * 快捷重载：全局作用域（Prompt 当前仅支持 GLOBAL，与 ParamService 对齐）。
     */
    public String get(String key, String fallback) {
        return getText(key, fallback);
    }

    /**
     * <h3>渲染 {@code {{var}}} 占位符</h3>
     *
     * <p>采用字面替换而非 {@link String#format}，原因：
     * 模板由用户在页面上自由编辑，若内容含 {@code %}（如"100%覆盖"），
     * {@code String.format} 会抛 {@code UnknownFormatConversionException} 直接打断问答链路。
     * 字面替换则完全安全。</p>
     *
     * @param template 模板文本（null 时返回 null）
     * @param vars     占位符名 → 值；缺失的值按空串处理，避免残留 {@code {{xxx}}}
     */
    public String render(String template, Map<String, String> vars) {
        if (template == null) {
            return null;
        }
        String result = template;
        if (vars != null) {
            for (Map.Entry<String, String> e : vars.entrySet()) {
                String value = e.getValue() == null ? "" : e.getValue();
                result = result.replace("{{" + e.getKey() + "}}", value);
            }
        }
        return result;
    }

    /**
     * 读取并渲染一步到位：{@code getAndRender(key, fallback, vars)}。
     */
    public String getAndRender(String key, String fallback, Map<String, String> vars) {
        return render(getText(key, fallback), vars);
    }

    /**
     * <h3>启动时打印生效来源</h3>
     *
     * <p>让运维一眼看到每个已知 key 当前走的是 DB 还是 Java 常量。
     * 只打印 key 是否配置、内容长度 —— 不打印完整内容避免污染日志。</p>
     *
     * <p><b>必须吞掉所有异常</b>：建表脚本可能尚未执行、DB 暂时不可用，
     * 此时若让异常抛到容器会导致整个应用启动失败。启动探测失败只应降级为
     * "走 Java 硬编码兜底"，不能影响可用性。</p>
     */
    @PostConstruct
    public void logStartupStatus() {
        for (String key : new String[]{
                "rag.system", "rag.user", "rag.refusal",
                "rewrite.system",
                "eval.gen.system", "eval.gen.user",
                "eval.reference.system", "eval.reference.user",
                "eval.query.system", "eval.query.user",
                "eval.query.rule.process", "eval.query.rule.comparison",
                "eval.query.rule.multi-hop", "eval.query.rule.negative-statement",
                "eval.judge.overlay",
                "eval.judge.faithfulness.overlay",
                "eval.judge.answer_relevancy.overlay",
                "eval.judge.factual_correctness.overlay",
                "eval.judge.context_precision.overlay",
                "eval.judge.context_recall.overlay",
                "coref.system", "coref.user"}) {
            try {
                String dbValue = promptService.resolve(key);
                if (dbValue != null) {
                    log.info("[PROMPT] {} → DB APPLIED ({}字符)", key, dbValue.length());
                } else {
                    log.warn("[PROMPT] {} → JAVA FALLBACK（DB 未配置 APPLIED 版本，运行时走硬编码常量）", key);
                }
            } catch (Exception e) {
                log.warn("[PROMPT] {} → 启动探测失败（请确认已执行 sql/prompt_template.sql）: {}", key, e.getMessage());
            }
        }
    }
}
