package com.hai.aiknowledgebase.config;

/**
 * 文档切片常量。
 *
 * <p>原按内容类型（技术 / 法律 / 表格 / 试题）的切分预设已随内容分类路由下线，
 * 切片参数统一由知识库配置和参数管理中的 {@code chunk.*} 参数决定。</p>
 */
public final class ChunkingConfig {

    /** 父上下文窗口大小：每个 chunk 的 parent_text 包含自身 + 前后各 PARENT_WINDOW 个 chunk */
    public static final int PARENT_WINDOW = 2;

    private ChunkingConfig() {
    }
}
