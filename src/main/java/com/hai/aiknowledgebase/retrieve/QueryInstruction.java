package com.hai.aiknowledgebase.retrieve;

import com.hai.aiknowledgebase.service.ParamValueProvider;

/**
 * 查询侧 embedding 文本构造。
 *
 * <p>BGE 系列（含 bge-base-zh-v1.5）的检索用法是非对称的：query 侧需要拼接检索指令，
 * 文档侧不拼接。此处只在查询侧加前缀，因此存量文档向量无需重建。</p>
 */
public final class QueryInstruction {

    /** 参数键：置空表示关闭前缀，回到 query 原样编码 */
    public static final String PARAM_KEY = "retrieval.queryInstruction";

    /** BGE 官方中文检索指令（代码兜底，与 param_metadata 默认值保持一致） */
    public static final String BGE_RETRIEVAL = "为这个句子生成表示以用于检索相关文章：";

    private QueryInstruction() {
    }

    /**
     * 拼接查询侧指令前缀。
     *
     * @return 带指令的查询文本；参数置空时原样返回
     */
    public static String apply(ParamValueProvider provider, String query) {
        if (query == null || query.isBlank()) {
            return query;
        }
        String instruction = provider.getString(PARAM_KEY, BGE_RETRIEVAL);
        if (instruction == null || instruction.isBlank()) {
            return query;
        }
        return instruction + query;
    }
}
