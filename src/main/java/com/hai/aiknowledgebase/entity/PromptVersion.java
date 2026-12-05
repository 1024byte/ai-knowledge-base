package com.hai.aiknowledgebase.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * <h2>Prompt 版本表实体</h2>
 *
 * <p>对应数据库表 {@code prompt_version}，存储每次保存的 Prompt 内容快照。</p>
 *
 * <h3>版本化规则</h3>
 * <ul>
 *   <li>每次前端「保存」 = 生成一个新的 DRAFT 版本（version_no 自动递增）</li>
 *   <li>每个 template 同时最多 1 个 APPLIED 版本（数据库唯一索引兜底）</li>
 *   <li>APPLY 时将最新 DRAFT 标记为 APPLIED，同时旧 APPLIED 变为 DRAFT 或被删除</li>
 *   <li>所有版本不可变（INSERT 后不再 UPDATE content）</li>
 * </ul>
 *
 * <h3>状态流转</h3>
 * <pre>
 * save    → 新行，state=DRAFT
 * apply   → 最新 DRAFT 置为 APPLIED，旧 APPLIED 行删除
 * rollback→ 删除全部非 is_default 版本，is_default 版本置为 APPLIED
 * </pre>
 */
@Data
@TableName("prompt_version")
public class PromptVersion {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long templateId;

    /** 每个 template 内自增的版本号（1, 2, 3...） */
    private Integer versionNo;

    /** Prompt 完整内容（TEXT，支持多行大文本） */
    private String content;

    /** 本次改动摘要，如 "调整引用编号规则" */
    private String changeSummary;

    /** 状态：DRAFT 草稿 / APPLIED 当前生产 */
    private String state;

    /** 是否为种子默认版本（rollback 恢复的目标） */
    private Boolean isDefault;

    private Long createdBy;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
