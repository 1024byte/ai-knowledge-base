package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.hai.aiknowledgebase.common.Role;
import com.hai.aiknowledgebase.dto.eval.EvalBaselineRequest;
import com.hai.aiknowledgebase.dto.eval.EvalBaselineVO;
import com.hai.aiknowledgebase.dto.eval.EvalMetricsSummary;
import com.hai.aiknowledgebase.entity.EvalBaseline;
import com.hai.aiknowledgebase.entity.EvalDataset;
import com.hai.aiknowledgebase.entity.EvalRun;
import com.hai.aiknowledgebase.entity.User;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.mapper.EvalBaselineMapper;
import com.hai.aiknowledgebase.mapper.EvalDatasetMapper;
import com.hai.aiknowledgebase.mapper.EvalRunMapper;
import com.hai.aiknowledgebase.mapper.UserMapper;
import com.hai.aiknowledgebase.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 评测基线创建、查询、默认切换、归档与删除。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EvalBaselineService {

    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String STATUS_ARCHIVED = "ARCHIVED";

    private final EvalBaselineMapper baselineMapper;
    private final EvalRunMapper runMapper;
    private final EvalDatasetMapper datasetMapper;
    private final UserMapper userMapper;
    private final KbPermissionService kbPermissionService;

    /** 手动将一次成功运行设为基线。 */
    @Transactional
    public EvalBaselineVO create(Long runId, EvalBaselineRequest request) {
        EvalRun run = requireSuccessfulRun(runId);
        kbPermissionService.checkPermission(SecurityUtils.getCurrentUserId(), run.getKbId(), Role.EDITOR);

        EvalBaseline existing = findBaseline(run.getDatasetId(), runId);
        if (existing != null) {
            if (Boolean.TRUE.equals(request.getIsDefault())) {
                applyDefault(existing);
                existing = baselineMapper.selectById(existing.getId());
            }
            return toVO(existing, run, datasetName(run.getDatasetId()));
        }

        boolean makeDefault = Boolean.TRUE.equals(request.getIsDefault());
        if (makeDefault) {
            clearDefault(run.getDatasetId(), null);
        }

        EvalBaseline baseline = EvalBaseline.builder()
                .datasetId(run.getDatasetId())
                .runId(run.getId())
                .name(resolveName(request.getName(), run))
                .remark(trimToNull(request.getRemark()))
                .tags(normalizeTags(request.getTags()))
                .source("MANUAL")
                .status(STATUS_ACTIVE)
                .isDefault(makeDefault)
                .createdBy(SecurityUtils.getCurrentUserId())
                .createdByName(SecurityUtils.getCurrentUsername())
                .createdAt(LocalDateTime.now())
                .build();
        try {
            baselineMapper.insert(baseline);
        } catch (DuplicateKeyException e) {
            EvalBaseline concurrent = findBaseline(run.getDatasetId(), runId);
            if (concurrent != null) {
                return toVO(concurrent, run, datasetName(run.getDatasetId()));
            }
            throw new BusinessException(409, "默认基线切换冲突，请重试");
        }
        return toVO(baseline, run, datasetName(run.getDatasetId()));
    }

    /** 评测集基线列表，默认基线优先。 */
    public List<EvalBaselineVO> list(Long datasetId, String status) {
        EvalDataset dataset = requireDataset(datasetId);
        kbPermissionService.checkPermission(SecurityUtils.getCurrentUserId(), dataset.getKbId(), Role.VIEWER);

        LambdaQueryWrapper<EvalBaseline> wrapper = new LambdaQueryWrapper<EvalBaseline>()
                .eq(EvalBaseline::getDatasetId, datasetId)
                .orderByDesc(EvalBaseline::getIsDefault)
                .orderByDesc(EvalBaseline::getId);
        if (status != null && !status.isBlank()) {
            String normalized = status.trim().toUpperCase();
            if (!STATUS_ACTIVE.equals(normalized) && !STATUS_ARCHIVED.equals(normalized)) {
                throw new BusinessException(400, "status 仅支持 ACTIVE 或 ARCHIVED");
            }
            wrapper.eq(EvalBaseline::getStatus, normalized);
        }
        List<EvalBaseline> baselines = baselineMapper.selectList(wrapper);
        if (baselines.isEmpty()) {
            return List.of();
        }
        Set<Long> runIds = baselines.stream().map(EvalBaseline::getRunId).collect(Collectors.toSet());
        Map<Long, EvalRun> runs = runMapper.selectBatchIds(runIds).stream()
                .collect(Collectors.toMap(EvalRun::getId, Function.identity(), (a, b) -> a));
        return baselines.stream()
                .map(baseline -> toVO(baseline, runs.get(baseline.getRunId()), dataset.getName()))
                .collect(Collectors.toList());
    }

    /** 修改基线备注、标签或默认状态。 */
    @Transactional
    public EvalBaselineVO update(Long baselineId, EvalBaselineRequest request) {
        EvalBaseline baseline = requireBaseline(baselineId);
        kbPermissionService.checkPermission(SecurityUtils.getCurrentUserId(),
                requireDataset(baseline.getDatasetId()).getKbId(), Role.EDITOR);

        if (request.getName() != null && !request.getName().isBlank()) {
            baseline.setName(request.getName().trim());
        }
        String remark = request.getRemark() == null ? null : trimToNull(request.getRemark());
        if (request.getRemark() != null) {
            baseline.setRemark(remark);
        }
        if (request.getTags() != null) {
            baseline.setTags(normalizeTags(request.getTags()));
        }
        if (request.getIsDefault() != null) {
            if (request.getIsDefault()) {
                if (!STATUS_ACTIVE.equals(baseline.getStatus())) {
                    throw new BusinessException(400, "归档基线不可设为默认，请先恢复");
                }
                clearDefault(baseline.getDatasetId(), baseline.getId());
                baseline.setIsDefault(true);
            } else {
                baseline.setIsDefault(false);
            }
        }
        baselineMapper.updateById(baseline);
        if (request.getRemark() != null && remark == null) {
            // updateById 默认忽略 null 字段，备注清空需显式写入 NULL
            baselineMapper.update(null, new LambdaUpdateWrapper<EvalBaseline>()
                    .eq(EvalBaseline::getId, baseline.getId())
                    .set(EvalBaseline::getRemark, null));
        }
        EvalRun run = runMapper.selectById(baseline.getRunId());
        return toVO(baseline, run, datasetName(baseline.getDatasetId()));
    }

    /** 归档基线，归档后不再出现在默认基线候选中。 */
    @Transactional
    public void archive(Long baselineId) {
        EvalBaseline baseline = requireBaseline(baselineId);
        checkManagePermission(baseline);
        if (STATUS_ARCHIVED.equals(baseline.getStatus())) {
            return;
        }
        EvalBaseline update = new EvalBaseline();
        update.setId(baseline.getId());
        update.setStatus(STATUS_ARCHIVED);
        update.setIsDefault(false);
        update.setArchivedAt(LocalDateTime.now());
        baselineMapper.updateById(update);
    }

    /** 恢复归档基线，不自动设为默认。 */
    @Transactional
    public void restore(Long baselineId) {
        EvalBaseline baseline = requireBaseline(baselineId);
        checkManagePermission(baseline);
        if (STATUS_ACTIVE.equals(baseline.getStatus())) {
            return;
        }
        baselineMapper.update(null, new LambdaUpdateWrapper<EvalBaseline>()
                .eq(EvalBaseline::getId, baseline.getId())
                .set(EvalBaseline::getStatus, STATUS_ACTIVE)
                .set(EvalBaseline::getIsDefault, false)
                .set(EvalBaseline::getArchivedAt, null));
    }

    /** 仅允许删除已归档基线，避免历史对比报告悬空。 */
    @Transactional
    public void delete(Long baselineId) {
        EvalBaseline baseline = requireBaseline(baselineId);
        checkManagePermission(baseline);
        if (!STATUS_ARCHIVED.equals(baseline.getStatus())) {
            throw new BusinessException(400, "仅已归档基线可删除，请先归档");
        }
        Long userId = SecurityUtils.getCurrentUserId();
        if (!Objects.equals(baseline.getCreatedBy(), userId) && !isGlobalAdmin(userId)) {
            throw new BusinessException(403, "仅基线创建人或管理员可删除");
        }
        baselineMapper.deleteById(baselineId);
    }

    /** 查询评测集当前生效的默认基线。 */
    public EvalBaseline findDefault(Long datasetId) {
        if (datasetId == null) {
            return null;
        }
        return baselineMapper.selectOne(new LambdaQueryWrapper<EvalBaseline>()
                .eq(EvalBaseline::getDatasetId, datasetId)
                .eq(EvalBaseline::getStatus, STATUS_ACTIVE)
                .eq(EvalBaseline::getIsDefault, true)
                .last("LIMIT 1"));
    }

    public EvalBaseline requireBaseline(Long baselineId) {
        EvalBaseline baseline = baselineId == null ? null : baselineMapper.selectById(baselineId);
        if (baseline == null) {
            throw new BusinessException(400, "基线不存在");
        }
        return baseline;
    }

    private EvalRun requireSuccessfulRun(Long runId) {
        EvalRun run = runId == null ? null : runMapper.selectById(runId);
        if (run == null) {
            throw new BusinessException(400, "评测运行不存在");
        }
        if (!"SUCCESS".equals(run.getState()) || run.getMetricsSummary() == null) {
            throw new BusinessException(400, "仅成功运行可设为基线");
        }
        return run;
    }

    private EvalDataset requireDataset(Long datasetId) {
        EvalDataset dataset = datasetId == null ? null : datasetMapper.selectById(datasetId);
        if (dataset == null || (dataset.getIsDeleted() != null && dataset.getIsDeleted() == 1)) {
            throw new BusinessException(400, "评测集不存在");
        }
        return dataset;
    }

    private EvalBaseline findBaseline(Long datasetId, Long runId) {
        return baselineMapper.selectOne(new LambdaQueryWrapper<EvalBaseline>()
                .eq(EvalBaseline::getDatasetId, datasetId)
                .eq(EvalBaseline::getRunId, runId)
                .last("LIMIT 1"));
    }

    private void applyDefault(EvalBaseline baseline) {
        EvalBaseline current = baselineMapper.selectById(baseline.getId());
        if (current == null) {
            throw new BusinessException(400, "基线不存在");
        }
        if (!STATUS_ACTIVE.equals(current.getStatus())) {
            throw new BusinessException(400, "归档基线不可设为默认，请先恢复");
        }
        if (Boolean.TRUE.equals(current.getIsDefault())) {
            return;
        }
        clearDefault(current.getDatasetId(), current.getId());
        EvalBaseline update = new EvalBaseline();
        update.setId(current.getId());
        update.setIsDefault(true);
        baselineMapper.updateById(update);
    }

    private void clearDefault(Long datasetId, Long excludeId) {
        baselineMapper.update(null, new LambdaUpdateWrapper<EvalBaseline>()
                .eq(EvalBaseline::getDatasetId, datasetId)
                .eq(EvalBaseline::getStatus, STATUS_ACTIVE)
                .eq(EvalBaseline::getIsDefault, true)
                .ne(excludeId != null, EvalBaseline::getId, excludeId)
                .set(EvalBaseline::getIsDefault, false));
    }

    private void checkManagePermission(EvalBaseline baseline) {
        kbPermissionService.checkPermission(SecurityUtils.getCurrentUserId(),
                requireDataset(baseline.getDatasetId()).getKbId(), Role.EDITOR);
    }

    private boolean isGlobalAdmin(Long userId) {
        User user = userId == null ? null : userMapper.selectById(userId);
        return user != null && "ADMIN".equals(user.getRole());
    }

    private String datasetName(Long datasetId) {
        EvalDataset dataset = datasetId == null ? null : datasetMapper.selectById(datasetId);
        return dataset == null ? null : dataset.getName();
    }

    private String resolveName(String name, EvalRun run) {
        if (name != null && !name.isBlank()) {
            return name.trim();
        }
        // 运行名称默认是“评测集 + 日期”，同一天多次运行会重名，附加运行 ID 便于区分
        return run.getName() + " (#" + run.getId() + ") 基线";
    }

    private String trimToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private List<String> normalizeTags(List<String> tags) {
        if (tags == null || tags.isEmpty()) {
            return List.of();
        }
        return new ArrayList<>(tags.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(tag -> !tag.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new)));
    }

    private EvalBaselineVO toVO(EvalBaseline baseline, EvalRun run, String datasetName) {
        EvalMetricsSummary summary = run == null ? null : run.getMetricsSummary();
        return EvalBaselineVO.builder()
                .id(baseline.getId())
                .datasetId(baseline.getDatasetId())
                .datasetName(datasetName)
                .runId(baseline.getRunId())
                .runName(run == null ? null : run.getName())
                .versionLabel(run == null ? null : run.getVersionLabel())
                .name(baseline.getName())
                .remark(baseline.getRemark())
                .tags(baseline.getTags() == null ? List.of() : baseline.getTags())
                .source(baseline.getSource())
                .status(baseline.getStatus())
                .isDefault(Boolean.TRUE.equals(baseline.getIsDefault()))
                .createdBy(baseline.getCreatedByName())
                .createdAt(baseline.getCreatedAt())
                .hitRateAt5(summary == null ? null : mapValue(summary.getHitRate(), "5"))
                .mrr(summary == null ? null : summary.getMrr())
                .ndcgAt10(summary == null ? null : mapValue(summary.getNdcg(), "10"))
                .avgMs(summary == null ? null : summary.getAvgMs())
                .build();
    }

    private Double mapValue(Map<String, Double> map, String key) {
        return map == null ? null : map.get(key);
    }
}
