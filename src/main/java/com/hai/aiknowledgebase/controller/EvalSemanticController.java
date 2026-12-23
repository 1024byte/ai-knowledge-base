package com.hai.aiknowledgebase.controller;

import com.hai.aiknowledgebase.common.Result;
import com.hai.aiknowledgebase.dto.eval.EvalSemanticResultVO;
import com.hai.aiknowledgebase.service.EvalSemanticService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 评测语义评分接口（RAGAS 侧车）。
 *
 * <p>语义分数独立展示，不进入加权总分；
 * 接口只负责任务编排与结果读取，评分计算在 Python 侧车中完成。</p>
 */
@RestController
@RequestMapping("/api/evaluation")
@RequiredArgsConstructor
public class EvalSemanticController {

    private final EvalSemanticService semanticService;

    /** 触发语义评分，返回 taskId 供前端轮询。 */
    @PostMapping("/runs/{id}/semantic")
    public Result<Map<String, Object>> start(@PathVariable Long id) {
        return Result.success(semanticService.start(id));
    }

    /** 查询最近一次语义评分任务与结果。 */
    @GetMapping("/runs/{id}/semantic")
    public Result<EvalSemanticResultVO> result(@PathVariable Long id) {
        return Result.success(semanticService.result(id));
    }

    /** 取消语义评分任务，已落库的分数保留。 */
    @PostMapping("/semantic-tasks/{taskId}/cancel")
    public Result<Void> cancel(@PathVariable Long taskId) {
        semanticService.cancel(taskId);
        return Result.success();
    }
}
