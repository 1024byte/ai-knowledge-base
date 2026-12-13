package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.hai.aiknowledgebase.entity.EvalGenerateTask;
import com.hai.aiknowledgebase.entity.EvalRun;
import com.hai.aiknowledgebase.mapper.EvalGenerateTaskMapper;
import com.hai.aiknowledgebase.mapper.EvalRunMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/** 服务重启后清理无法继续执行的残留运行与生成任务。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EvalRunRecovery implements ApplicationRunner {

    private final EvalRunMapper runMapper;
    private final EvalGenerateTaskMapper generateTaskMapper;

    @Override
    public void run(ApplicationArguments args) {
        int recovered = runMapper.update(null, new LambdaUpdateWrapper<EvalRun>()
                .in(EvalRun::getState, "PENDING", "RUNNING")
                .set(EvalRun::getState, "FAILED")
                .set(EvalRun::getErrorMessage, "服务重启，运行中断")
                .set(EvalRun::getFinishedAt, LocalDateTime.now()));
        if (recovered > 0) {
            log.warn("已将 {} 个残留评测运行标记为 FAILED（服务重启，运行中断）", recovered);
        }

        // 生成任务同样无法跨重启续跑，必须置为 FAILED，否则会永久占用「同评测集唯一活跃任务」约束
        int recoveredTasks = generateTaskMapper.update(null, new LambdaUpdateWrapper<EvalGenerateTask>()
                .in(EvalGenerateTask::getState, "PENDING", "RUNNING")
                .set(EvalGenerateTask::getState, "FAILED")
                .set(EvalGenerateTask::getErrorMessage, "服务重启，生成中断")
                .set(EvalGenerateTask::getFinishedAt, LocalDateTime.now()));
        if (recoveredTasks > 0) {
            log.warn("已将 {} 个残留 Case 生成任务标记为 FAILED（服务重启，生成中断）", recoveredTasks);
        }
    }
}
