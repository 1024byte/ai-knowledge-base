package com.hai.aiknowledgebase.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hai.aiknowledgebase.entity.KnowledgeDocumentParentChunk;
import org.apache.ibatis.annotations.Mapper;

/**
 * <h2>文档父块表 Mapper</h2>
 *
 * <p>父块由切片入库流程写入、随文档删除级联清理；
 * 检索侧在 Auto-Merging 时按 {@code parent_chunk_id} 批量读取父块全文。</p>
 */
@Mapper
public interface KnowledgeDocumentParentChunkMapper extends BaseMapper<KnowledgeDocumentParentChunk> {
}
