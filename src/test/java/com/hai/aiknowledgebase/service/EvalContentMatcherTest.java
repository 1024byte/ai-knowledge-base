package com.hai.aiknowledgebase.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class EvalContentMatcherTest {

    private static final String CONTEXT_PREFIX =
            "**上下文**: Hystrix 隔离策略细粒度控制 > execution.isolation.strategy\n\n";

    @Test
    void matchesProseSpanCopyAcrossChunks() {
        String gold = CONTEXT_PREFIX
                + "# Hystrix 隔离策略细粒度控制\n\n"
                + "## execution.isolation.strategy\n\n"
                + "一般用信号量常见于那种基于纯内存的一些业务逻辑服务，而不涉及到任何网络访问请求。";
        String retrieved = "**上下文**: Hystrix 隔离策略细粒度控制 > command key & command group\n\n"
                + "一般用信号量常见于那种基于纯内存的一些业务逻辑服务，而不涉及到任何网络访问请求。";

        assertThat(EvalContentMatcher.containsGoldSpan(retrieved, gold)).isTrue();
    }

    @Test
    void ignoresSharedCodePrefixShorterThanMinCodeSpan() {
        // 两段代码仅共享前 50 字（...withExecutionIsolation），其余分属 different 方法
        String gold = CONTEXT_PREFIX
                + "## execution.isolation.strategy\n\n"
                + "```java\n"
                + "HystrixCommandProperties.Setter().withExecutionIsolationStrategy(ExecutionIsolationStrategy.SEMAPHORE)\n"
                + "```\n";
        String retrieved = "**上下文**: Hystrix 隔离策略细粒度控制 > execution.isolation.semaphore.maxConcurrentRequests\n\n"
                + "## execution.isolation.semaphore.maxConcurrentRequests\n\n"
                + "```java\n"
                + "HystrixCommandProperties.Setter().withExecutionIsolationSemaphoreMaxConcurrentRequests(int value);\n"
                + "```\n";

        assertThat(EvalContentMatcher.containsGoldSpan(retrieved, gold)).isFalse();
    }

    @Test
    void matchesWholeCodeStatementWhenLongEnough() {
        String code = "HystrixCommandProperties.Setter().withExecutionIsolationStrategy(ExecutionIsolationStrategy.SEMAPHORE)";
        String gold = CONTEXT_PREFIX + "## execution.isolation.strategy\n\n```java\n" + code + "\n```\n";
        String retrieved = "**上下文**: Hystrix 隔离策略细粒度控制 > execution.isolation.strategy\n\n"
                + "正确写法如下：\n\n```java\n" + code + "\n```\n";

        assertThat(EvalContentMatcher.containsGoldSpan(retrieved, gold)).isTrue();
    }

    @Test
    void ignoresShortCodeRunMatchedInsideLongerIdentifier() {
        String gold = "配置方式：```java\nwithExecutionIsolation\n```";
        String retrieved = "HystrixCommandProperties.Setter().withExecutionIsolationSemaphoreMaxConcurrentRequests(10)";

        assertThat(EvalContentMatcher.containsGoldSpan(retrieved, gold)).isFalse();
    }

    @Test
    void matchesShortCodeRunOnIdentifierBoundary() {
        String gold = "配置方式：```java\nwithExecutionIsolation\n```";
        String retrieved = "HystrixCommandProperties.Setter().withExecutionIsolation().name()";

        assertThat(EvalContentMatcher.containsGoldSpan(retrieved, gold)).isTrue();
    }

    @Test
    void detectsOverlapCopyBetweenAdjacentChunks() {
        String shared = "如何在线程池和信号量之间做选择？**默认的策略**就是线程池。"
                + "**线程池**最大的好处就是对于网络访问请求，如果有超时的话，可以避免调用线程阻塞住。";
        String chunkA = "**上下文**: Hystrix 隔离策略细粒度控制 > 策略选择\n\n" + shared;
        String chunkB = "**上下文**: Hystrix 隔离策略细粒度控制 > command key & command group\n\n"
                + shared + "而使用信号量的场景，通常是针对超大并发量的场景。";

        assertThat(EvalContentMatcher.isOverlapCopy(chunkA, chunkB)).isTrue();
    }
}
