package com.hai.aiknowledgebase.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

@Configuration
public class AsyncConfig {

    /**
     * 流式问答专用线程池
     * - 核心线程 3：应对日常并发问答
     * - 最大线程 5：应对突发峰值
     * - 队列 50：排队等待，超过则拒绝（快速失败优于无限等待）
     * - 拒绝策略：CallerRunsPolicy（降级到调用线程执行，保证不丢任务）
     */
    @Bean(name = "chatTaskExecutor")
    public ThreadPoolTaskExecutor chatTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(3);
        executor.setMaxPoolSize(5);
        executor.setQueueCapacity(50);
        executor.setThreadNamePrefix("Chat-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }

    /**
     * 检索扇出专用虚拟线程执行器
     * - 子查询检索、向量/BM25 分路均为阻塞 IO，虚拟线程不占用平台线程池
     * - 避免与 chatTaskExecutor（核心 3）争用导致排队
     */
    @Bean(name = "retrievalVirtualExecutor", destroyMethod = "close")
    public java.util.concurrent.ExecutorService retrievalVirtualExecutor() {
        return java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
    }

    /**
     * 查询改写专用线程池
     * - 核心线程 2：改写耗时短（秒级），不需要太多线程
     * - 最大线程 3：应对少量并发
     * - 队列 30
     */
    @Bean(name = "rewriteTaskExecutor")
    public ThreadPoolTaskExecutor rewriteTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(3);
        executor.setQueueCapacity(30);
        executor.setThreadNamePrefix("Rewrite-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.initialize();
        return executor;
    }

    /**
     * 文档向量化专用线程池
     * - 核心线程 1：向量化是重 IO/CPU 任务，串行执行避免资源争抢
     * - 最大线程 2：允许两个文档并行处理
     * - 队列 20：文档上传不会太频繁
     */
    @Bean(name = "vectorizationTaskExecutor")
    public ThreadPoolTaskExecutor vectorizationTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(20);
        executor.setThreadNamePrefix("Vector-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(60);
        executor.initialize();
        return executor;
    }

    /**
     * 文档解析专用线程池
     * - 核心线程 1：解析是重 IO 任务（Python 子进程），串行执行避免资源争抢
     * - 最大线程 2：允许两个文档并行解析
     * - 队列 10
     */
    @Bean(name = "parseTaskExecutor")
    public ThreadPoolTaskExecutor parseTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(10);
        executor.setThreadNamePrefix("Parse-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(60);
        executor.initialize();
        return executor;
    }

    /**
     * 检索评测专用线程池
     * - 单线程串行执行 Case，避免评测任务并发争抢检索与本地 LLM 资源
     * - 队列 1 仅容纳取消后等待提交的下一 Run；业务层仍以唯一活跃 Run 为准
     * - AbortPolicy 快速拒绝，由 EvalRunService 转为业务错误
     */
    @Bean(name = "evalTaskExecutor")
    public ThreadPoolTaskExecutor evalTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(1);
        executor.setThreadNamePrefix("Eval-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.initialize();
        return executor;
    }

    /**
     * Case 自动生成任务调度线程池
     * - 与评测运行池隔离，避免长耗时生成任务把评测 Run 顶掉
     * - 单线程串行推进，队列 10 容纳不同评测集的生成请求
     */
    @Bean(name = "evalGenTaskExecutor")
    public ThreadPoolTaskExecutor evalGenTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(10);
        executor.setThreadNamePrefix("EvalGen-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.initialize();
        return executor;
    }

    /**
     * Case 自动生成 LLM 并行调用线程池
     * - 并发 3：把串行的「片段数 × 单次生成」压缩到约 1/3 耗时
     * - CallerRunsPolicy：池满时降级到任务线程执行，不丢片段
     */
    @Bean(name = "evalGenLlmExecutor")
    public ThreadPoolTaskExecutor evalGenLlmExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(3);
        executor.setMaxPoolSize(3);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("EvalGenLlm-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.initialize();
        return executor;
    }

    /**
     * 语义评分专用线程池
     * - 与评测运行、Case 生成池隔离：判官调用耗时不可控，不能挤占检索评测队列
     * - 单线程串行，队列 5 容纳不同运行的语义评分请求
     */
    @Bean(name = "evalSemanticTaskExecutor")
    public ThreadPoolTaskExecutor evalSemanticTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(5);
        executor.setThreadNamePrefix("EvalSemantic-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.initialize();
        return executor;
    }
}