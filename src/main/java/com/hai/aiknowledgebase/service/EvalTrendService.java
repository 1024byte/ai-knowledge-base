package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hai.aiknowledgebase.common.Role;
import com.hai.aiknowledgebase.dto.eval.EvalTrendPointVO;
import com.hai.aiknowledgebase.dto.eval.EvalTrendVO;
import com.hai.aiknowledgebase.entity.EvalBaseline;
import com.hai.aiknowledgebase.entity.EvalDataset;
import com.hai.aiknowledgebase.entity.EvalRun;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.mapper.EvalBaselineMapper;
import com.hai.aiknowledgebase.mapper.EvalDatasetMapper;
import com.hai.aiknowledgebase.mapper.EvalRunMapper;
import com.hai.aiknowledgebase.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** 评测指标趋势查询。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EvalTrendService {

    private static final List<String> DEFAULT_METRICS = List.of("hitRate@5", "mrr", "ndcg@10");

    private final EvalRunMapper runMapper;
    private final EvalBaselineMapper baselineMapper;
    private final EvalDatasetMapper datasetMapper;
    private final KbPermissionService kbPermissionService;

    public EvalTrendVO trend(Long datasetId, Integer limit, String metrics, String configHash) {
        EvalDataset dataset = datasetId == null ? null : datasetMapper.selectById(datasetId);
        if (dataset == null || (dataset.getIsDeleted() != null && dataset.getIsDeleted() == 1)) {
            throw new BusinessException(400, "评测集不存在");
        }
        kbPermissionService.checkPermission(SecurityUtils.getCurrentUserId(), dataset.getKbId(), Role.VIEWER);

        int size = limit == null ? 20 : limit;
        if (size < 1 || size > 100) {
            throw new BusinessException(400, "limit 必须在 1~100 之间");
        }
        List<String> keys = parseMetrics(metrics);

        LambdaQueryWrapper<EvalRun> wrapper = new LambdaQueryWrapper<EvalRun>()
                .select(EvalRun::getId, EvalRun::getName, EvalRun::getVersionLabel, EvalRun::getIsRelease,
                        EvalRun::getFinishedAt, EvalRun::getMetricsSummary)
                .eq(EvalRun::getDatasetId, datasetId)
                .eq(EvalRun::getState, "SUCCESS")
                .isNotNull(EvalRun::getMetricsSummary)
                .orderByDesc(EvalRun::getFinishedAt)
                .orderByDesc(EvalRun::getId)
                .last("LIMIT " + size);
        if (configHash != null && !configHash.isBlank()) {
            wrapper.eq(EvalRun::getConfigHash, configHash.trim());
        }
        List<EvalRun> runs = runMapper.selectList(wrapper);
        Collections.reverse(runs);

        // 趋势图必须同口径：以最新运行为基准，剔除缺少该口径数据的历史点，
        // 否则内容级指标会把没有 content_* 字段的老运行画成 0，形成假跌
        EvalMetricRegistry.Level trendLevel = runs.isEmpty() ? EvalMetricRegistry.Level.DOCUMENT
                : EvalMetricRegistry.levelOf(runs.get(runs.size() - 1).getMetricsSummary());
        int filteredRuns = 0;
        if (trendLevel != EvalMetricRegistry.Level.DOCUMENT) {
            List<EvalRun> sameLevel = new ArrayList<>(runs.size());
            for (EvalRun run : runs) {
                if (EvalMetricRegistry.levelOf(run.getMetricsSummary()) == trendLevel) {
                    sameLevel.add(run);
                } else {
                    filteredRuns++;
                }
            }
            runs = sameLevel;
        }

        EvalBaseline defaultBaseline = baselineMapper.selectOne(new LambdaQueryWrapper<EvalBaseline>()
                .eq(EvalBaseline::getDatasetId, datasetId)
                .eq(EvalBaseline::getStatus, "ACTIVE")
                .eq(EvalBaseline::getIsDefault, true)
                .last("LIMIT 1"));
        Long baselineRunId = defaultBaseline == null ? null : defaultBaseline.getRunId();

        List<EvalTrendPointVO> points = new ArrayList<>();
        for (EvalRun run : runs) {
            points.add(EvalTrendPointVO.builder()
                    .runId(run.getId())
                    .name(run.getName())
                    .versionLabel(run.getVersionLabel())
                    .isRelease(Boolean.TRUE.equals(run.getIsRelease()))
                    .isBaseline(baselineRunId != null && baselineRunId.equals(run.getId()))
                    .finishedAt(run.getFinishedAt())
                    .metricLevel(EvalMetricRegistry.levelOf(run.getMetricsSummary()).name())
                    .metrics(EvalMetricRegistry.extract(run.getMetricsSummary(), keys))
                    .build());
        }

        return EvalTrendVO.builder()
                .datasetId(datasetId)
                .baselineRunId(baselineRunId)
                .configHash(configHash == null || configHash.isBlank() ? null : configHash.trim())
                .metricLevel(trendLevel.name())
                .filteredRuns(filteredRuns)
                .points(points)
                .summary(buildSummary(points, keys))
                .build();
    }

    private List<String> parseMetrics(String metrics) {
        if (metrics == null || metrics.isBlank()) {
            return DEFAULT_METRICS;
        }
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        for (String part : metrics.split(",")) {
            String key = part.trim();
            if (key.isEmpty()) {
                continue;
            }
            try {
                EvalMetricRegistry.require(key);
            } catch (IllegalArgumentException e) {
                throw new BusinessException(400, "不支持的指标键：" + key);
            }
            keys.add(key);
        }
        if (keys.isEmpty()) {
            return DEFAULT_METRICS;
        }
        return new ArrayList<>(keys);
    }

    private Map<String, EvalTrendVO.Summary> buildSummary(List<EvalTrendPointVO> points, List<String> keys) {
        Map<String, EvalTrendVO.Summary> summary = new LinkedHashMap<>();
        for (String key : keys) {
            Double first = null;
            Double latest = null;
            for (EvalTrendPointVO point : points) {
                Double value = point.getMetrics().get(key);
                if (value == null) {
                    continue;
                }
                if (first == null) {
                    first = value;
                }
                latest = value;
            }
            Double delta = first == null || latest == null ? null : latest - first;
            summary.put(key, EvalTrendVO.Summary.builder()
                    .first(first)
                    .latest(latest)
                    .delta(delta)
                    .trend(direction(key, delta))
                    .build());
        }
        return summary;
    }

    private String direction(String key, Double delta) {
        if (delta == null) {
            return "UNKNOWN";
        }
        double epsilon = key.endsWith("Ms") ? 1.0 : 0.0001;
        if (Math.abs(delta) < epsilon) {
            return "FLAT";
        }
        return delta > 0 ? "UP" : "DOWN";
    }
}
