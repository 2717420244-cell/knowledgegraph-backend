package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.vo.ChatResponse;

/**
 * 流式问答的输出端口。
 *
 * <p>为什么不让 GraphRagService 直接碰 {@code SseEmitter}：Service 层应该只表达
 * 「发生了什么」（元信息到了、下一个字到了、结束了、错了），至于这些事件是推给浏览器
 * （SSE）、写进日志，还是被单元测试收进一个 List，由调用方决定。
 * 这样 {@code answerStream} 可以在没有 Web 环境的测试里直接断言事件序列。</p>
 *
 * <p>事件顺序约定：{@code meta} 恰好一次 → {@code delta} 零到多次 → {@code done} 或 {@code error} 恰好一次。</p>
 */
public interface AnswerStreamSink {

    /**
     * 检索阶段结束：链路、来源、命中实体、是否有依据都已确定，但一个字都还没生成。
     *
     * <p>先推它的意义在于：用户能立刻看到「正在基于这 8 条关系作答」，
     * 而不是对着空白等模型的首个 token。</p>
     */
    void meta(ChatResponse response);

    /** 模型生成的一个片段（一个 token 或几个字），可能含换行。 */
    void delta(String token);

    /**
     * 生成结束。
     *
     * @param response  已填好 answer 的完整响应
     * @param elapsedMs 从收到问题到生成结束的耗时，用于前端展示与性能统计
     */
    void done(ChatResponse response, long elapsedMs);

    /** 生成失败。调用方应保证此后不再有 delta / done。 */
    void error(Throwable error);
}
