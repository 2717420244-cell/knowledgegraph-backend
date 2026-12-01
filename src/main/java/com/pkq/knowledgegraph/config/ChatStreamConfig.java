package com.pkq.knowledgegraph.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 问答流式输出专用的线程池。
 *
 * <p>为什么要单独一个池，而不是用 Spring Boot 默认的 {@code applicationTaskExecutor}：
 * 一次 SSE 问答会占住线程直到模型生成结束（几秒到几十秒）。如果和「保存笔记」
 * 这类短任务共用一个池，几个慢问答就能把默认池（核心线程数 = CPU 核数）占满，
 * 其他请求全部排队。隔离开之后，问答慢只会影响问答。</p>
 *
 * <p>容量取「核心 4 / 最大 8 / 队列 32」：单机演示规模，同时 4 个人问答足够；
 * 队列满时直接拒绝（AbortPolicy），由控制器翻译成 429 —— 明确拒绝比无限排队好，
 * 排队到 180 秒超时，用户看到的是一个「转圈然后失败」的页面。</p>
 */
@Configuration
public class ChatStreamConfig {

    @Bean(name = "chatStreamExecutor")
    public ThreadPoolTaskExecutor chatStreamExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("chat-sse-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        // 关停时等 20 秒，让正在生成的答案尽量写完再退
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(20);
        executor.initialize();
        return executor;
    }
}
