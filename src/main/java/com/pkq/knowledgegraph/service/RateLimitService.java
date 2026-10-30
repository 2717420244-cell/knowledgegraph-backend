package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.exception.BusinessException;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 按用户限流：滑动窗口，按分钟计。
 *
 * <p>为什么需要：问答与解析每次都要调大模型，演示现场被人连点几下就是真金白银；
 * 更麻烦的是同一篇笔记被并发触发两次解析，图谱里会写进两份结果。
 *
 * <p>为什么用内存而不是 Redis：这是单实例部署的毕业项目，加一个 Redis 只为存计数器
 * 属于过度设计。代价是重启后计数清零、多实例之间不共享 —— 两点都写进了文档。
 */
@Service
public class RateLimitService {

    /** 问答：每分钟 20 次，正常提问远用不到 */
    public static final int CHAT_PER_MINUTE = 20;

    /** 解析：每分钟 5 次，一次解析动辄十几秒，再多也没意义 */
    public static final int PARSE_PER_MINUTE = 5;

    private static final long WINDOW_MS = 60_000L;

    /** 清理阈值：超过这么多 key 时顺手扫一遍空队列，防止长期运行内存只涨不降 */
    private static final int CLEANUP_THRESHOLD = 5_000;

    private final Map<String, Deque<Long>> hits = new ConcurrentHashMap<>();

    /**
     * 记一次调用；超限抛 429。
     *
     * @param action         动作名，用于区分不同配额（chat / parse）
     * @param userId         用户 id
     * @param limitPerMinute 每分钟允许的次数
     */
    public void check(String action, Long userId, int limitPerMinute) {
        long now = System.currentTimeMillis();
        String key = action + ":" + userId;

        Deque<Long> stamps = hits.computeIfAbsent(key, k -> new ArrayDeque<>());
        int waitSeconds;
        synchronized (stamps) {
            // 滑出窗口的旧时间戳：滑动窗口比固定窗口稳，
            // 固定窗口在 59 秒和 61 秒各打满一次，相当于瞬间放行两倍配额
            while (!stamps.isEmpty() && now - stamps.peekFirst() >= WINDOW_MS) {
                stamps.pollFirst();
            }
            if (stamps.size() >= limitPerMinute) {
                waitSeconds = (int) ((WINDOW_MS - (now - stamps.peekFirst())) / 1000) + 1;
                throw new BusinessException(429,
                        "操作太频繁，请 " + waitSeconds + " 秒后再试（每分钟最多 " + limitPerMinute + " 次）");
            }
            stamps.addLast(now);
        }

        if (hits.size() > CLEANUP_THRESHOLD) {
            hits.entrySet().removeIf(e -> e.getValue().isEmpty());
        }
    }
}
