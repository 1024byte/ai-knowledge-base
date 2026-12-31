package com.hai.aiknowledgebase.annotation;

import lombok.Getter;

/**
 * <h2>知识库资源类型</h2>
 *
 * <p>用于 {@link RequireKbRole} 声明「方法参数里的 ID 指向哪种资源」，
 * 由切面据此把资源 ID 反查成所属知识库 ID。</p>
 */
@Getter
public enum KbResource {

    /** 参数本身即知识库 ID（默认参数名 kbId） */
    KB("kbId"),

    /** 文档 ID，通过 knowledge_document.kb_id 反查 */
    DOCUMENT("id"),

    /** 切片 ID，通过 knowledge_document_chunk.document_id 反查 */
    CHUNK("chunkId"),

    /** 评测集 ID，通过 eval_dataset.kb_id 反查 */
    DATASET("id"),

    /** 评测运行 ID，通过 eval_run.kb_id 反查 */
    RUN("id");

    /** 注解未显式指定 idParam 时使用的默认参数名 */
    private final String defaultIdParam;

    KbResource(String defaultIdParam) {
        this.defaultIdParam = defaultIdParam;
    }
}
