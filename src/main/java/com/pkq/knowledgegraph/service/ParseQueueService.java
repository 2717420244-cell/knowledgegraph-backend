package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.exception.BusinessException;
import com.pkq.knowledgegraph.model.vo.ParseResultVO;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 解析队列：导入、新建、改正文之后，解析在后台自动排队执行，用户不用再点「解析」。
 *
 * <p>为什么需要它：解析一次要调一次大模型（10~30 秒），前端串行逐个调有两个硬伤——
 * 一是撞上「每分钟 5 次」的限流就停住，一次导 12 篇要手动再点两次；
 * 二是页面一关或一刷新，剩下的笔记就永久停在「未解析」。
 *
 * <p>为什么是单线程而不是线程池：解析是纯 IO + 外部 API 调用，并发只会让限流更早撞墙，
 * 同一用户的两次解析并发还会去抢同一份图谱。单线程顺序执行反而最快、也最省心。
 *
 * <p>为什么是内存队列：单实例毕业项目，加 Redis/RabbitMQ 只为一个队列属于过度设计。
 * 代价是重启会丢队列——用「启动恢复」补上：解析中的状态重置为未解析，
 * 最近 2 小时写入过且有正文的未解析笔记重新入队。这两点都写进文档。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ParseQueueService {

    /** 撞到「每分钟 5 次」限流后的退避：等 25 秒足够滑出一个配额 */
    private static final long RATE_LIMIT_BACKOFF_MS = 25_000L;

    /** 单篇最多排几次（首次 + 3 次退避），再多说明不是限流而是模型侧真出问题 */
    private static final int MAX_ATTEMPTS = 4;

    /** 编辑防抖：保存后 6 秒内又改，就取消上一次排队，避免连续编辑触发多次模型调用 */
    public static final long EDIT_DEBOUNCE_MS = 6_000L;

    private final ParseService parseService;
    private final NoteService noteService;

    /** 单线程守护线程：进程退出时不阻塞关闭 */
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "parse-queue");
        t.setDaemon(true);
        return t;
    });

    /** 待执行的任务，按 noteId 去重：同一篇同时只排一个，后加入的覆盖前面的 */
    private final Map<Long, ScheduledFuture<?>> pending = new ConcurrentHashMap<>();

    /** 每篇已经排过几次，用于给限流退避封顶 */
    private final Map<Long, Integer> attempts = new ConcurrentHashMap<>();

    // ==================== 对外入口 ====================

    /** 立刻排队（导入、新建之后用） */
    public void enqueue(Long userId, Long noteId) {
        enqueue(userId, noteId, 0L);
    }

    /**
     * 延时排队。
     *
     * @param delayMs 延时毫秒；编辑场景传 {@link #EDIT_DEBOUNCE_MS}
     */
    public void enqueue(Long userId, Long noteId, long delayMs) {
        if (userId == null || noteId == null) {
            return;
        }
        ScheduledFuture<?> task = worker.schedule(
                () -> run(userId, noteId), Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
        ScheduledFuture<?> previous = pending.put(noteId, task);
        if (previous != null) {
            // 同一篇又排了一次：取消上一次。已在执行时 cancel 无效，那边会靠「解析中」状态互斥挡住
            previous.cancel(false);
        }
        log.debug("笔记进入解析队列, noteId={}, delayMs={}, depth={}", noteId, delayMs, pending.size());
    }

    /** 当前排队中的篇数（不含正在解析的那一篇） */
    public int depth() {
        return pending.size();
    }

    /** 这篇笔记是否在队列里（前端据此显示「排队中」） */
    public boolean isQueued(Long noteId) {
        return pending.containsKey(noteId);
    }

    // ==================== 执行 ====================

    private void run(Long userId, Long noteId) {
        pending.remove(noteId);
        int attempt = attempts.merge(noteId, 1, Integer::sum);
        try {
            ParseResultVO result = parseService.parse(userId, noteId);
            attempts.remove(noteId);
            log.info("自动解析完成, noteId={}, nodes={}, edges={}, attempt={}",
                    noteId, result.getNodeCount(), result.getEdgeCount(), attempt);
        } catch (BusinessException e) {
            if (e.getCode() == 429 && attempt < MAX_ATTEMPTS) {
                log.info("自动解析撞上限流，{} 秒后重排, noteId={}, attempt={}",
                        RATE_LIMIT_BACKOFF_MS / 1000, noteId, attempt);
                enqueue(userId, noteId, RATE_LIMIT_BACKOFF_MS);
                return;
            }
            if (e.getCode() == 409) {
                // 用户同时点了「解析」：交给那条路径，不重复排队
                attempts.remove(noteId);
                log.info("笔记正被另一条路径解析，自动解析放弃, noteId={}", noteId);
                return;
            }
            attempts.remove(noteId);
            log.warn("自动解析失败, noteId={}, attempt={}: {}", noteId, attempt, e.getMessage());
        } catch (RuntimeException e) {
            attempts.remove(noteId);
            log.warn("自动解析异常, noteId={}, attempt={}", noteId, attempt, e);
        }
    }

    // ==================== 启动恢复 ====================

    /**
     * 服务启动完成后恢复队列：先重置卡住的「解析中」，再把最近的未解析笔记重新入队。
     *
     * <p>用 ApplicationReadyEvent 而不是构造器：此刻数据库连接池、Neo4j 驱动都已就绪，
     * 入队后线程才开始干活，不会和 Bean 初始化抢资源。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void recover() {
        try {
            int reset = noteService.resetStaleParsing();
            List<NoteService.NoteBrief> drafts = noteService.listRecentDrafts();
            for (NoteService.NoteBrief draft : drafts) {
                enqueue(draft.userId(), draft.id());
            }
            log.info("解析队列恢复完成：重置 {} 篇「解析中」，{} 篇未解析笔记重新入队", reset, drafts.size());
        } catch (RuntimeException e) {
            // 恢复失败不能影响服务启动：队列是增强，不是主链路
            log.warn("解析队列恢复失败，跳过：{}", e.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        worker.shutdownNow();
        log.info("解析队列已关闭，剩余 {} 篇未执行", pending.size());
    }
}
