package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.hai.aiknowledgebase.common.Role;
import com.hai.aiknowledgebase.common.SplitStrategy;
import com.hai.aiknowledgebase.dto.ChunkingParams;
import com.hai.aiknowledgebase.dto.KnowledgeBaseOptionVO;
import com.hai.aiknowledgebase.dto.KnowledgeBaseRequest;
import com.hai.aiknowledgebase.dto.KnowledgeBaseVO;
import com.hai.aiknowledgebase.entity.ChatHistory;
import com.hai.aiknowledgebase.entity.KbMember;
import com.hai.aiknowledgebase.entity.KnowledgeBase;
import com.hai.aiknowledgebase.entity.KnowledgeBaseConfig;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.mapper.ChatHistoryMapper;
import com.hai.aiknowledgebase.mapper.KbMemberMapper;
import com.hai.aiknowledgebase.mapper.KnowledgeBaseConfigMapper;
import com.hai.aiknowledgebase.mapper.KnowledgeBaseMapper;
import com.hai.aiknowledgebase.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * <h2>知识库管理服务</h2>
 *
 * <p>负责知识库的全生命周期管理，包括创建、查询、更新、删除以及状态切换。</p>
 *
 * <h3>表关系</h3>
 * <p>{@code knowledge_base} 与 {@code knowledge_base_config} 是一对一关系，
 * 创建和更新时需在同一个事务中操作两张表。</p>
 *
 * <h3>删除语义</h3>
 * <p>删除为物理删除：知识库及其文档、切片、父块、向量、会话、成员、评测数据、
 * 高级配置在同一事务内全部清理，删除后不可恢复。因此不需要 {@code is_deleted}
 * 之类的软删标记，也不存在「已删除记录仍需过滤」的查询负担。</p>
 *
 * <h3>名称唯一性</h3>
 * <p>数据库层面通过唯一索引 {@code uk_kb_name} 确保知识库名称全局唯一
 * （物理删除后可直接复用名称，无需部分索引）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeBaseService {

    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KnowledgeBaseConfigMapper knowledgeBaseConfigMapper;
    private final KbMemberMapper kbMemberMapper;
    private final KbPermissionService kbPermissionService;
    private final ChatHistoryMapper chatHistoryMapper;
    private final EvalDatasetService evalDatasetService;

    /** 文档级联清理服务（@Lazy 打破与 KnowledgeDocumentService 的循环依赖） */
    @Lazy
    @Autowired
    private KnowledgeDocumentService knowledgeDocumentService;

    // ======================== 创建 ========================

    /**
     * <h3>创建知识库</h3>
     *
     * <p>在同一事务中创建 {@code knowledge_base} 和 {@code knowledge_base_config} 两条记录。</p>
     *
     * <h4>默认值</h4>
     * <table>
     *   <tr><th>参数</th><th>未传时的默认值</th></tr>
     *   <tr><td>splitStrategy</td><td>AUTO</td></tr>
     *   <tr><td>status</td><td>1（启用）</td></tr>
     * </table>
     *
     * @param request 知识库创建请求（含基本信息和高级配置）
     * @return 创建的知识库详情
     * @throws BusinessException 名称已存在时抛出
     */
    @Transactional
    public KnowledgeBaseVO create(KnowledgeBaseRequest request) {
        log.info("创建知识库: name={}", request.getName());

        Long userId = SecurityUtils.getCurrentUserId();
        if (userId == null) {
            throw new BusinessException(401, "未登录");
        }
        // 创建知识库会直接获得 OWNER，属于系统级授权，避免只读用户自行提权
        kbPermissionService.requireGlobalAdmin(userId);

        boolean inheritChunking = Boolean.TRUE.equals(request.getInheritChunking())
                || (request.getChunkLength() == null && request.getOverlapLength() == null);
        if (!inheritChunking) {
            if (request.getChunkLength() == null || request.getOverlapLength() == null) {
                throw new BusinessException(400, "未选择继承全局时，切片长度与重叠长度不能为空");
            }
            validateChunkingParams(request.getChunkLength(), request.getOverlapLength());
        }

        KnowledgeBase kb = new KnowledgeBase();
        kb.setName(request.getName());
        kb.setDescription(request.getDescription());
        kb.setChunkLength(inheritChunking ? null : request.getChunkLength());
        kb.setOverlapLength(inheritChunking ? null : request.getOverlapLength());
        kb.setStatus(1);
        kb.setCreatedBy(userId);
        kb.setUpdatedAt(LocalDateTime.now());
        kb.setCreatedAt(LocalDateTime.now());

        try {
            knowledgeBaseMapper.insert(kb);
        } catch (Exception e) {
            log.error("创建知识库失败，名称可能重复: {}", request.getName(), e);
            throw new BusinessException(400, "知识库名称已存在");
        }

        KnowledgeBaseConfig config = new KnowledgeBaseConfig();
        config.setKbId(kb.getId());
        String splitStrategy = request.getSplitStrategy() != null ? request.getSplitStrategy() : SplitStrategy.AUTO.name();
        validateSplitStrategy(splitStrategy);
        config.setSplitStrategy(splitStrategy);
        config.setUpdatedAt(LocalDateTime.now());
        config.setCreatedAt(LocalDateTime.now());
        knowledgeBaseConfigMapper.insert(config);

        KbMember owner = new KbMember();
        owner.setKbId(kb.getId());
        owner.setUserId(userId);
        owner.setRole(Role.OWNER.getCode());
        owner.setCreatedBy(userId);
        owner.setCreatedAt(LocalDateTime.now());
        owner.setUpdatedAt(LocalDateTime.now());
        kbMemberMapper.insert(owner);

        log.info("知识库创建成功: id={}, name={}", kb.getId(), kb.getName());
        return getById(kb.getId());
    }

    // ======================== 更新 ========================

    /**
     * <h3>更新知识库（基本信息 + 高级配置）</h3>
     *
     * <p>在同一事务中更新两张表。只更新请求中非 null 的字段，null 字段保持原值不变。</p>
     *
     * @param id      知识库 ID
     * @param request 更新请求（非 null 字段会被更新）
     * @return 更新后的知识库详情
     * @throws BusinessException 知识库不存在或已删除时抛出
     */
    @Transactional
    public KnowledgeBaseVO update(Long id, KnowledgeBaseRequest request) {
        log.info("更新知识库: id={}", id);

        KnowledgeBase kb = knowledgeBaseMapper.selectById(id);
        if (kb == null) {
            throw new BusinessException(404, "知识库不存在");
        }
        kbPermissionService.checkPermission(SecurityUtils.getCurrentUserId(), id, Role.ADMIN);

        if (request.getName() != null) kb.setName(request.getName());
        if (request.getDescription() != null) kb.setDescription(request.getDescription());

        boolean inheritChunking = Boolean.TRUE.equals(request.getInheritChunking());
        if (inheritChunking) {
            // updateById 会忽略 null，需用 UpdateWrapper 显式置空
            LambdaUpdateWrapper<KnowledgeBase> chunkWrapper = new LambdaUpdateWrapper<>();
            chunkWrapper.eq(KnowledgeBase::getId, id)
                    .set(KnowledgeBase::getChunkLength, null)
                    .set(KnowledgeBase::getOverlapLength, null);
            knowledgeBaseMapper.update(null, chunkWrapper);
            kb.setChunkLength(null);
            kb.setOverlapLength(null);
        } else if (request.getChunkLength() != null || request.getOverlapLength() != null) {
            Integer effectiveChunkLength = request.getChunkLength() != null
                    ? request.getChunkLength() : kb.getChunkLength();
            Integer effectiveOverlapLength = request.getOverlapLength() != null
                    ? request.getOverlapLength() : kb.getOverlapLength();
            validateChunkingParams(effectiveChunkLength, effectiveOverlapLength);
            if (request.getChunkLength() != null) kb.setChunkLength(request.getChunkLength());
            if (request.getOverlapLength() != null) kb.setOverlapLength(request.getOverlapLength());
        }

        try {
            knowledgeBaseMapper.updateById(kb);
        } catch (Exception e) {
            log.error("更新知识库失败，名称可能重复: {}", request.getName(), e);
            throw new BusinessException(400, "知识库名称已存在");
        }

        KnowledgeBaseConfig config = knowledgeBaseConfigMapper.selectById(id);
        if (config != null) {
            if (request.getSplitStrategy() != null) {
                validateSplitStrategy(request.getSplitStrategy());
                config.setSplitStrategy(request.getSplitStrategy());
            }
            knowledgeBaseConfigMapper.updateById(config);
        }

        log.info("知识库更新成功: id={}", id);
        return getById(id);
    }

    // ======================== 查询 ========================

    /**
     * <h3>根据名称查询知识库</h3>
     *
     * <p>用于文件上传场景，前端通过知识库名称关联文件。</p>
     *
     * @param name 知识库名称
     * @return 知识库实体（null 表示不存在）
     */
    public KnowledgeBase getByName(String name) {
        LambdaQueryWrapper<KnowledgeBase> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(KnowledgeBase::getName, name).last("LIMIT 1");
        return knowledgeBaseMapper.selectOne(wrapper);
    }

    /**
     * <h3>根据 ID 获取知识库实体</h3>
     *
     * <p>直接返回 {@link KnowledgeBase} 实体，供内部服务调用（非 VO 场景）。
     * 不存在的知识库返回 {@code null}。</p>
     *
     * @param id 知识库 ID
     * @return 知识库实体，不存在时返回 {@code null}
     */
    public KnowledgeBase findById(Long id) {
        return knowledgeBaseMapper.selectById(id);
    }

    /**
     * <h3>获取知识库切片参数</h3>
     *
     * <p>聚合切片流程所需的全部知识库级参数：切片策略（{@code knowledge_base_config} 表）、
     * 切片长度与重叠长度（{@code knowledge_base} 表）。未配置或未知策略统一回退 {@code AUTO}，
     * 保证历史数据（可能残留非枚举值）不会导致切片失败。</p>
     *
     * @param kbId 知识库 ID
     * @return 切片参数（splitStrategy / chunkLength / overlapLength）
     */
    public ChunkingParams getChunkingParams(Long kbId) {
        KnowledgeBaseConfig config = knowledgeBaseConfigMapper.selectById(kbId);
        String splitStrategy = (config != null) ? config.getSplitStrategy() : null;
        KnowledgeBase kb = knowledgeBaseMapper.selectById(kbId);
        Integer chunkLength = (kb != null) ? kb.getChunkLength() : null;
        Integer overlapLength = (kb != null) ? kb.getOverlapLength() : null;
        return new ChunkingParams(SplitStrategy.from(splitStrategy).name(), chunkLength, overlapLength);
    }

    /**
     * <h3>校验切片策略合法性</h3>
     *
     * @param splitStrategy 待校验的切片策略存储值
     * @throws BusinessException 非法值时抛出
     */
    private void validateSplitStrategy(String splitStrategy) {
        if (!SplitStrategy.isValid(splitStrategy)) {
            throw new BusinessException(400, "无效的切片策略: " + splitStrategy
                    + "，可选值: AUTO / RECURSIVE / SENTENCE / PARAGRAPH / LINE");
        }
    }

    /**
     * <h3>校验知识库级切片参数</h3>
     *
     * <p>仅校验显式设置的值；null 表示继承全局，跳过对应校验。</p>
     *
     * @param chunkLength   切片长度（可空）
     * @param overlapLength 重叠长度（可空）
     * @throws BusinessException 超出范围或重叠不小于切片长度时抛出
     */
    private void validateChunkingParams(Integer chunkLength, Integer overlapLength) {
        if (chunkLength != null && (chunkLength < 100 || chunkLength > 2000)) {
            throw new BusinessException(400, "切片长度需在 100 ~ 2000 之间");
        }
        if (overlapLength != null && (overlapLength < 0 || overlapLength > 500)) {
            throw new BusinessException(400, "重叠长度需在 0 ~ 500 之间");
        }
        if (chunkLength != null && overlapLength != null && overlapLength >= chunkLength) {
            throw new BusinessException(400, "重叠长度必须小于切片长度");
        }
    }

    /**
     * <h3>根据 ID 获取知识库详情</h3>
     *
     * <p>合并 {@code knowledge_base} 与 {@code knowledge_base_config} 两张表的数据。</p>
     *
     * @param id 知识库 ID
     * @return 知识库详情 VO（含高级配置）
     * @throws BusinessException 知识库不存在或已删除时抛出
     */
    public KnowledgeBaseVO getById(Long id) {
        KnowledgeBase kb = knowledgeBaseMapper.selectById(id);
        if (kb == null) {
            throw new BusinessException(404, "知识库不存在");
        }
        Role myRole = kbPermissionService.getRole(SecurityUtils.getCurrentUserId(), id);
        if (myRole == null) {
            throw new BusinessException(403, "无权限访问该知识库");
        }

        KnowledgeBaseConfig config = knowledgeBaseConfigMapper.selectById(id);

        KnowledgeBaseVO vo = new KnowledgeBaseVO();
        vo.setId(kb.getId());
        vo.setName(kb.getName());
        vo.setDescription(kb.getDescription());
        vo.setChunkLength(kb.getChunkLength());
        vo.setOverlapLength(kb.getOverlapLength());
        vo.setStatus(kb.getStatus());
        vo.setCreatedAt(kb.getCreatedAt());
        vo.setUpdatedAt(kb.getUpdatedAt());
        vo.setMyRole(myRole.getCode());

        if (config != null) {
            vo.setSplitStrategy(config.getSplitStrategy());
        }

        return vo;
    }

    /**
     * <h3>获取所有知识库列表（不含高级配置）</h3>
     *
     * <p>按更新时间降序排列，自动过滤已删除记录。</p>
     *
     * @return 知识库详情列表
     */
    public List<KnowledgeBaseVO> listAll() {
        Long userId = SecurityUtils.getCurrentUserId();
        List<Long> visibleKbIds = kbPermissionService.getVisibleKbIds(userId);
        if (visibleKbIds.isEmpty()) {
            return List.of();
        }

        LambdaQueryWrapper<KnowledgeBase> wrapper = new LambdaQueryWrapper<>();
        wrapper.in(KnowledgeBase::getId, visibleKbIds)
                .orderByDesc(KnowledgeBase::getUpdatedAt);
        List<KnowledgeBase> kbList = knowledgeBaseMapper.selectList(wrapper);

        // 当前用户在各库的角色与各库配置都按批查询，避免列表页 N+1
        Map<Long, Role> roleMap = kbPermissionService.getRoles(userId, visibleKbIds);
        Map<Long, KnowledgeBaseConfig> configMap = knowledgeBaseConfigMapper.selectList(
                        new LambdaQueryWrapper<KnowledgeBaseConfig>()
                                .in(KnowledgeBaseConfig::getKbId, visibleKbIds))
                .stream()
                .collect(Collectors.toMap(KnowledgeBaseConfig::getKbId, config -> config, (first, second) -> first));

        return kbList.stream().map(kb -> {
            KnowledgeBaseConfig config = configMap.get(kb.getId());

            KnowledgeBaseVO vo = new KnowledgeBaseVO();
            vo.setId(kb.getId());
            vo.setName(kb.getName());
            vo.setDescription(kb.getDescription());
            vo.setChunkLength(kb.getChunkLength());
            vo.setOverlapLength(kb.getOverlapLength());
            vo.setStatus(kb.getStatus());
            vo.setCreatedAt(kb.getCreatedAt());
            vo.setUpdatedAt(kb.getUpdatedAt());

            Role myRole = roleMap.get(kb.getId());
            vo.setMyRole(myRole == null ? null : myRole.getCode());

            if (config != null) {
                vo.setSplitStrategy(config.getSplitStrategy());
            }

            return vo;
        }).collect(Collectors.toList());
    }

    /**
     * <h3>获取可用于问答范围选择的知识库</h3>
     *
     * <p>仅返回当前用户有权限访问且状态为启用（status=1）的知识库，
     * 供智能问答的范围筛选下拉使用，避免暴露无权访问或已停用的知识库。</p>
     *
     * @return 知识库选项列表（按更新时间降序）
     */
    public List<KnowledgeBaseOptionVO> listSelectable() {
        Long userId = SecurityUtils.getCurrentUserId();
        List<Long> visibleKbIds = kbPermissionService.getVisibleKbIds(userId);
        if (visibleKbIds.isEmpty()) {
            return List.of();
        }

        LambdaQueryWrapper<KnowledgeBase> wrapper = new LambdaQueryWrapper<>();
        wrapper.in(KnowledgeBase::getId, visibleKbIds)
                .eq(KnowledgeBase::getStatus, 1)
                .orderByDesc(KnowledgeBase::getUpdatedAt);

        return knowledgeBaseMapper.selectList(wrapper).stream()
                .map(kb -> new KnowledgeBaseOptionVO(kb.getId(), kb.getName()))
                .collect(Collectors.toList());
    }

    // ======================== 删除 ========================

    /**
     * <h3>物理删除知识库（级联清理全部关联数据）</h3>
     *
     * <p>在同一个事务中级联清理以下关联数据（失败整体回滚）：</p>
     * <ol>
     *   <li>文档及派生资源（切片、父块、向量、BM25 索引、文件、哈希）—— 全部物理删除</li>
     *   <li>会话历史（{@code chat_history}）—— 物理删除</li>
     *   <li>成员关系（{@code kb_members}）—— 物理删除</li>
     *   <li>评测数据（评测集、Case、运行记录、基线、生成任务）—— 物理删除</li>
     *   <li>知识库高级配置（{@code knowledge_base_config}）—— 物理删除</li>
     * </ol>
     * <p>删除后数据不可恢复，主记录最后删除，避免中途失败留下「知识库还在但数据已空」的状态。</p>
     *
     * @param id 知识库 ID
     * @throws BusinessException 知识库不存在时抛出
     */
    @Transactional
    public void delete(Long id) {
        log.info("删除知识库: id={}", id);

        KnowledgeBase kb = knowledgeBaseMapper.selectById(id);
        if (kb == null) {
            throw new BusinessException(404, "知识库不存在");
        }
        kbPermissionService.checkPermission(SecurityUtils.getCurrentUserId(), id, Role.OWNER);

        // 1. 级联清理文档及派生资源（复用 KnowledgeDocumentService.deleteByKbId）
        knowledgeDocumentService.deleteByKbId(id);

        // 2. 清理该知识库下的会话历史（chat_history 物理删除）
        int chatDeleted = chatHistoryMapper.delete(
                new LambdaQueryWrapper<ChatHistory>().eq(ChatHistory::getKbId, id));
        log.info("级联删除会话历史: kbId={}, count={}", id, chatDeleted);

        // 3. 清理成员关系（kb_members 物理删除）
        int memberDeleted = kbMemberMapper.delete(
                new LambdaQueryWrapper<KbMember>().eq(KbMember::getKbId, id));
        log.info("级联删除成员关系: kbId={}, count={}", id, memberDeleted);

        // 4. 清理该知识库下的评测数据（评测集 / Case / 运行 / 基线 / 生成任务）
        evalDatasetService.purgeByKbId(id);

        // 5. 清理知识库高级配置
        knowledgeBaseConfigMapper.delete(
                new LambdaQueryWrapper<KnowledgeBaseConfig>().eq(KnowledgeBaseConfig::getKbId, id));

        // 6. 最后物理删除主表
        knowledgeBaseMapper.deleteById(id);
        log.info("知识库已删除: id={}, name={}", id, kb.getName());
    }

    // ======================== 状态切换 ========================

    /**
     * <h3>启用/禁用知识库</h3>
     *
     * @param id     知识库 ID
     * @param status 目标状态：0-禁用，1-启用
     * @throws BusinessException 知识库不存在或已删除时抛出
     */
    public void updateStatus(Long id, Integer status) {
        log.info("切换知识库状态: id={}, status={}", id, status);

        if (status != 0 && status != 1) {
            throw new BusinessException(400, "状态值无效，仅支持 0（禁用）或 1（启用）");
        }

        KnowledgeBase kb = knowledgeBaseMapper.selectById(id);
        if (kb == null) {
            throw new BusinessException(404, "知识库不存在");
        }
        kbPermissionService.checkPermission(SecurityUtils.getCurrentUserId(), id, Role.ADMIN);

        kb.setStatus(status);
        knowledgeBaseMapper.updateById(kb);

        log.info("知识库状态已切换: id={}, name={}, status={}", id, kb.getName(), status);
    }
}