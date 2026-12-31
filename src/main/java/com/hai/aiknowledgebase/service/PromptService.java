package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.hai.aiknowledgebase.dto.PromptItemVO;
import com.hai.aiknowledgebase.dto.PromptVersionVO;
import com.hai.aiknowledgebase.entity.PromptHistory;
import com.hai.aiknowledgebase.entity.PromptTemplate;
import com.hai.aiknowledgebase.entity.PromptVersion;
import com.hai.aiknowledgebase.entity.User;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.mapper.PromptHistoryMapper;
import com.hai.aiknowledgebase.mapper.PromptTemplateMapper;
import com.hai.aiknowledgebase.mapper.PromptVersionMapper;
import com.hai.aiknowledgebase.mapper.UserMapper;
import com.hai.aiknowledgebase.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * <h2>Prompt 模板管理服务</h2>
 *
 * <p>实现 Prompt 模板「编辑草稿 → 版本化 → 审核应用 → 生产生效」的闭环：</p>
 * <ul>
 *   <li><b>resolve</b>：运行时读取某 key 的 APPLIED 版本 content，供 PromptValueProvider 消费</li>
 *   <li><b>save</b>：保存新版本（自动 version_no+1，DRAFT 状态）</li>
 *   <li><b>apply</b>：最新 DRAFT 置为 APPLIED，同时删除旧 APPLIED（唯一索引兜底并发安全）</li>
 *   <li><b>rollback</b>：删除非 is_default 版本，将 is_default 版本重新置为 APPLIED</li>
 *   <li><b>evictCache</b>：apply/rollback 后调用，失效 Caffeine 缓存</li>
 * </ul>
 *
 * <h3>设计对齐</h3>
 * <p>API 签名、缓存策略、事务边界完全对齐 {@link ParamService}，
 * 让维护者拥有一致的心智模型（DRAFT/APPLIED 状态机 + 30s TTL 缓存 + 变更后主动失效）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PromptService {

    public static final String STATE_DRAFT = "DRAFT";
    public static final String STATE_APPLIED = "APPLIED";

    public static final String ACTION_CREATE_VERSION = "CREATE_VERSION";
    public static final String ACTION_APPLY = "APPLY";
    public static final String ACTION_ROLLBACK = "ROLLBACK";

    /** 运行时解析缓存：30s TTL，apply/rollback 后主动失效 */
    private final Cache<String, String> resolvedCache = Caffeine.newBuilder()
            .maximumSize(100)
            .expireAfterWrite(30, TimeUnit.SECONDS)
            .build();

    /** 列表缓存（PromptItemVO 总览），同样 30s */
    private final Cache<String, List<PromptItemVO>> listCache = Caffeine.newBuilder()
            .maximumSize(10)
            .expireAfterWrite(30, TimeUnit.SECONDS)
            .build();

    private final PromptTemplateMapper templateMapper;
    private final PromptVersionMapper versionMapper;
    private final PromptHistoryMapper historyMapper;
    private final UserMapper userMapper;
    private final KbPermissionService kbPermissionService;

    // ==================== 运行时解析（供 PromptValueProvider 消费） ====================

    /**
     * <h3>解析某 key 的 APPLIED 版本 content</h3>
     *
     * @param promptKey Prompt 唯一键
     * @return APPLIED content；DB 未配置时返回 null（调用方兜底 Java 硬编码常量）
     */
    public String resolve(String promptKey) {
        String cached = resolvedCache.getIfPresent(promptKey);
        if (cached != null) {
            return cached;
        }
        String value = loadAppliedContent(promptKey);
        if (value != null) {
            resolvedCache.put(promptKey, value);
        }
        return value;
    }

    private String loadAppliedContent(String promptKey) {
        PromptTemplate tpl = templateMapper.selectOne(new LambdaQueryWrapper<PromptTemplate>()
                .eq(PromptTemplate::getPromptKey, promptKey));
        if (tpl == null) {
            return null;
        }
        PromptVersion applied = versionMapper.selectOne(new LambdaQueryWrapper<PromptVersion>()
                .eq(PromptVersion::getTemplateId, tpl.getId())
                .eq(PromptVersion::getState, STATE_APPLIED));
        return applied == null ? null : applied.getContent();
    }

    /**
     * <h3>解析某 key 的 APPLIED 版本号</h3>
     *
     * <p>用于需要落库追溯的场景（如语义评分任务记录覆写层版本）；
     * 走高频读取路径的内容请用 {@link #resolve}（带 30s 缓存）。</p>
     *
     * @param promptKey Prompt 唯一键
     * @return APPLIED 版本号；DB 未配置时返回 null
     */
    public Integer resolveVersionNo(String promptKey) {
        PromptTemplate tpl = templateMapper.selectOne(new LambdaQueryWrapper<PromptTemplate>()
                .eq(PromptTemplate::getPromptKey, promptKey));
        if (tpl == null) {
            return null;
        }
        PromptVersion applied = versionMapper.selectOne(new LambdaQueryWrapper<PromptVersion>()
                .eq(PromptVersion::getTemplateId, tpl.getId())
                .eq(PromptVersion::getState, STATE_APPLIED));
        return applied == null ? null : applied.getVersionNo();
    }

    /**
     * 变更后主动失效所有缓存（Prompt 总量小，整体清理开销可忽略）。
     */
    public void evictAfterChange() {
        resolvedCache.invalidateAll();
        listCache.invalidateAll();
    }

    // ==================== 查询 ====================

    /**
     * <h3>Prompt 模板总览</h3>
     *
     * @return 全部模板（按 sort_order），每个模板合并 APPLIED 版本号/内容预览/DRAFT 状态
     */
    public List<PromptItemVO> list() {
        List<PromptItemVO> cached = listCache.getIfPresent("all");
        if (cached != null) {
            return cached;
        }

        List<PromptTemplate> templates = templateMapper.selectList(
                new LambdaQueryWrapper<PromptTemplate>().orderByAsc(PromptTemplate::getSortOrder));
        List<PromptItemVO> items = new ArrayList<>();
        for (PromptTemplate tpl : templates) {
            items.add(buildItem(tpl));
        }
        listCache.put("all", items);
        return items;
    }

    private PromptItemVO buildItem(PromptTemplate tpl) {
        // APPLIED 版本
        PromptVersion applied = versionMapper.selectOne(new LambdaQueryWrapper<PromptVersion>()
                .eq(PromptVersion::getTemplateId, tpl.getId())
                .eq(PromptVersion::getState, STATE_APPLIED));

        // 最新 DRAFT 版本号
        PromptVersion latestDraft = versionMapper.selectOne(new LambdaQueryWrapper<PromptVersion>()
                .eq(PromptVersion::getTemplateId, tpl.getId())
                .eq(PromptVersion::getState, STATE_DRAFT)
                .orderByDesc(PromptVersion::getVersionNo)
                .last("LIMIT 1"));

        return PromptItemVO.builder()
                .templateId(tpl.getId())
                .promptKey(tpl.getPromptKey())
                .name(tpl.getName())
                .category(tpl.getCategory())
                .description(tpl.getDescription())
                .variables(tpl.getVariables())
                .sortOrder(tpl.getSortOrder())
                .appliedVersionNo(applied == null ? null : applied.getVersionNo())
                .appliedContentPreview(applied == null ? null : truncatePreview(applied.getContent()))
                .hasDraft(latestDraft != null)
                .latestDraftVersionNo(latestDraft == null ? null : latestDraft.getVersionNo())
                .appliedAt(applied == null ? null : applied.getCreatedAt())
                .build();
    }

    private String truncatePreview(String content) {
        if (content == null) {
            return null;
        }
        // 列表卡片里展示 160 字符够了，按行首截取语义更清晰
        String firstLine = content.lines().findFirst().orElse("");
        if (firstLine.length() > 100) {
            return firstLine.substring(0, 100) + "...";
        }
        if (content.length() > 160) {
            return content.substring(0, 160) + "...";
        }
        return content;
    }

    /**
     * <h3>查询某模板的全部版本历史</h3>
     *
     * @param templateKey Prompt 唯一键
     * @return 版本列表（按 version_no 倒序，最新在前）
     */
    public List<PromptVersionVO> listVersions(String templateKey) {
        PromptTemplate tpl = requireTemplate(templateKey);
        List<PromptVersion> versions = versionMapper.selectList(new LambdaQueryWrapper<PromptVersion>()
                .eq(PromptVersion::getTemplateId, tpl.getId())
                .orderByDesc(PromptVersion::getVersionNo));

        List<PromptVersionVO> result = new ArrayList<>();
        for (PromptVersion v : versions) {
            result.add(buildVersionVO(v));
        }
        return result;
    }

    private PromptVersionVO buildVersionVO(PromptVersion v) {
        String createdByName = usernameOf(v.getCreatedBy());
        return PromptVersionVO.builder()
                .versionId(v.getId())
                .versionNo(v.getVersionNo())
                .content(v.getContent())
                .changeSummary(v.getChangeSummary())
                .state(v.getState())
                .isDefault(v.getIsDefault())
                .createdByName(createdByName)
                .createdAt(v.getCreatedAt())
                .build();
    }

    /**
     * <h3>查询操作历史</h3>
     *
     * @param templateKey 可空；空则返回全部模板历史
     */
    public List<PromptHistory> history(String templateKey) {
        LambdaQueryWrapper<PromptHistory> wrapper = new LambdaQueryWrapper<PromptHistory>()
                .eq(templateKey != null && !templateKey.isBlank(), PromptHistory::getTemplateKey, templateKey)
                .orderByDesc(PromptHistory::getOperateTime);
        return historyMapper.selectList(wrapper);
    }

    // ==================== 保存版本 ====================

    /**
     * <h3>保存新版本（登录即可）</h3>
     *
     * <p>自动 version_no +1，state=DRAFT。不影响当前生产 APPLIED。</p>
     */
    @Transactional
    public PromptVersionVO save(String templateKey, String content, String changeSummary) {
        Long userId = requireLogin();
        PromptTemplate tpl = requireTemplate(templateKey);

        if (content == null || content.isBlank()) {
            throw new BusinessException(400, "Prompt 内容不能为空");
        }

        // 最新版本号 +1（无版本时 v=1）
        Integer nextVersion = nextVersionNo(tpl.getId());

        PromptVersion v = new PromptVersion();
        v.setTemplateId(tpl.getId());
        v.setVersionNo(nextVersion);
        v.setContent(content);
        v.setChangeSummary(changeSummary);
        v.setState(STATE_DRAFT);
        v.setIsDefault(false);
        v.setCreatedBy(userId);
        versionMapper.insert(v);

        writeHistory(templateKey, null, nextVersion, ACTION_CREATE_VERSION,
                changeSummary == null ? "保存新版本 v" + nextVersion : "v" + nextVersion + "：" + changeSummary, userId);

        log.info("保存 Prompt 新版本: {} v{} ({}字符)", templateKey, nextVersion, content.length());
        evictAfterChange();

        return buildVersionVO(v);
    }

    // ==================== 应用 ====================

    /**
     * <h3>应用最新 DRAFT 版本（管理员）</h3>
     *
     * <p>事务内：删除旧 APPLIED → 最新 DRAFT 置为 APPLIED → 写历史 → 失效缓存。</p>
     */
    @Transactional
    public void apply(String templateKey) {
        Long userId = requireAdmin();
        PromptTemplate tpl = requireTemplate(templateKey);

        // 找最新 DRAFT
        PromptVersion latestDraft = versionMapper.selectOne(new LambdaQueryWrapper<PromptVersion>()
                .eq(PromptVersion::getTemplateId, tpl.getId())
                .eq(PromptVersion::getState, STATE_DRAFT)
                .orderByDesc(PromptVersion::getVersionNo)
                .last("LIMIT 1"));
        if (latestDraft == null) {
            throw new BusinessException(400, "该模板无待应用的草稿版本");
        }

        // 删除旧 APPLIED
        PromptVersion oldApplied = versionMapper.selectOne(new LambdaQueryWrapper<PromptVersion>()
                .eq(PromptVersion::getTemplateId, tpl.getId())
                .eq(PromptVersion::getState, STATE_APPLIED));
        Integer oldVersionNo = oldApplied == null ? null : oldApplied.getVersionNo();
        if (oldApplied != null) {
            // 如果旧 APPLIED 是默认版本，不删除（保留 rollback 目标），改为 DRAFT
            if (Boolean.TRUE.equals(oldApplied.getIsDefault())) {
                oldApplied.setState(STATE_DRAFT);
                versionMapper.updateById(oldApplied);
            } else {
                versionMapper.deleteById(oldApplied.getId());
            }
        }

        // 最新 DRAFT → APPLIED
        latestDraft.setState(STATE_APPLIED);
        versionMapper.updateById(latestDraft);

        writeHistory(templateKey, oldVersionNo, latestDraft.getVersionNo(), ACTION_APPLY,
                "v" + latestDraft.getVersionNo() + " 应用为生产版本", userId);

        evictAfterChange();
        log.info("应用 Prompt: {} v{} → 生产", templateKey, latestDraft.getVersionNo());
    }

    // ==================== 回退 ====================

    /**
     * <h3>回退到默认版本（管理员）</h3>
     *
     * <p>删除全部非 is_default 版本，将 is_default 版本重新置为 APPLIED。
     * 适用于：改坏了，快速回滚到种子版本。</p>
     */
    @Transactional
    public void rollback(String templateKey) {
        Long userId = requireAdmin();
        PromptTemplate tpl = requireTemplate(templateKey);

        PromptVersion defaultVersion = versionMapper.selectOne(new LambdaQueryWrapper<PromptVersion>()
                .eq(PromptVersion::getTemplateId, tpl.getId())
                .eq(PromptVersion::getIsDefault, true)
                .last("LIMIT 1"));
        if (defaultVersion == null) {
            throw new BusinessException(400, "该模板无默认版本，无法回退");
        }

        Integer oldAppliedNo = versionMapper.selectOne(new LambdaQueryWrapper<PromptVersion>()
                .eq(PromptVersion::getTemplateId, tpl.getId())
                .eq(PromptVersion::getState, STATE_APPLIED))
                .getVersionNo();

        // 删除所有非默认版本
        versionMapper.delete(new LambdaQueryWrapper<PromptVersion>()
                .eq(PromptVersion::getTemplateId, tpl.getId())
                .ne(PromptVersion::getIsDefault, true));

        // 默认版本 → APPLIED
        defaultVersion.setState(STATE_APPLIED);
        versionMapper.updateById(defaultVersion);

        writeHistory(templateKey, oldAppliedNo, defaultVersion.getVersionNo(), ACTION_ROLLBACK,
                "回退到默认版本 v" + defaultVersion.getVersionNo(), userId);

        evictAfterChange();
        log.info("回退 Prompt: {} → 默认 v{}", templateKey, defaultVersion.getVersionNo());
    }

    // ==================== 内部工具 ====================

    private PromptTemplate requireTemplate(String templateKey) {
        PromptTemplate tpl = templateMapper.selectOne(new LambdaQueryWrapper<PromptTemplate>()
                .eq(PromptTemplate::getPromptKey, templateKey));
        if (tpl == null) {
            throw new BusinessException(400, "Prompt 模板不存在: " + templateKey);
        }
        return tpl;
    }

    private Integer nextVersionNo(Long templateId) {
        PromptVersion latest = versionMapper.selectOne(new LambdaQueryWrapper<PromptVersion>()
                .eq(PromptVersion::getTemplateId, templateId)
                .orderByDesc(PromptVersion::getVersionNo)
                .last("LIMIT 1"));
        return latest == null ? 1 : latest.getVersionNo() + 1;
    }

    private Long requireLogin() {
        Long userId = SecurityUtils.getCurrentUserId();
        if (userId == null) {
            throw new BusinessException(401, "未登录");
        }
        return userId;
    }

    private Long requireAdmin() {
        Long userId = requireLogin();
        if (!kbPermissionService.isGlobalAdmin(userId)) {
            throw new BusinessException(403, "无权限，需全局管理员");
        }
        return userId;
    }

    private void writeHistory(String templateKey, Integer fromVersion, Integer toVersion,
                              String action, String summary, Long userId) {
        PromptHistory h = new PromptHistory();
        h.setTemplateKey(templateKey);
        h.setFromVersion(fromVersion);
        h.setToVersion(toVersion);
        h.setAction(action);
        h.setSummary(summary);
        h.setOperatorId(userId);
        h.setOperatorName(usernameOf(userId));
        h.setOperateTime(LocalDateTime.now());
        historyMapper.insert(h);
    }

    private String usernameOf(Long userId) {
        if (userId == null) {
            return null;
        }
        User user = userMapper.selectById(userId);
        return user == null ? null : user.getUsername();
    }
}
