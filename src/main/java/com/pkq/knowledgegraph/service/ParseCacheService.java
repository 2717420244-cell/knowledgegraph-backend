package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.vo.ParseResultVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 同一篇笔记 5 分钟内重复解析的结果缓存。
 *
 * <p>命中条件不是「同一个 noteId」而是「同一个 noteId + 同样的正文」：
 * 用户改了笔记再解析必须真的重新抽取，否则缓存会把旧结果当成新结果，
 * 看起来像"改完内容图谱没变"。
 *
 * <p>只缓存「解析结果摘要」（实体数 / 关系数），不缓存抽取结果本身 ——
 * 图的权威数据在 Neo4j 里，这里缓存的目的是省掉一次大模型调用，
 * 而不是替代图数据库。
 */
@Slf4j
@Service
public class ParseCacheService {

    private static final long TTL_MS = 5 * 60_000L;

    private record Entry(String contentHash, long at, int nodeCount, int edgeCount) {
    }

    private final Map<Long, Entry> cache = new ConcurrentHashMap<>();

    /** 命中返回结果（cached=true），否则返回 null */
    public ParseResultVO get(Long noteId, String content) {
        Entry entry = cache.get(noteId);
        if (entry == null) {
            return null;
        }
        if (System.currentTimeMillis() - entry.at() > TTL_MS) {
            cache.remove(noteId);
            return null;
        }
        if (!entry.contentHash().equals(hash(content))) {
            return null;
        }
        ParseResultVO vo = ParseResultVO.of(noteId, entry.nodeCount(), entry.edgeCount());
        vo.setCached(true);
        log.info("解析命中缓存: noteId={}, nodes={}, edges={}", noteId, entry.nodeCount(), entry.edgeCount());
        return vo;
    }

    public void put(Long noteId, String content, ParseResultVO result) {
        cache.put(noteId, new Entry(hash(content), System.currentTimeMillis(),
                result.getNodeCount(), result.getEdgeCount()));
    }

    public void invalidate(Long noteId) {
        cache.remove(noteId);
    }

    private static String hash(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest((content == null ? "" : content).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes);
        } catch (Exception e) {
            // 摘要算法不会缺，退化成按长度比较也比直接抛异常好
            return String.valueOf(content == null ? 0 : content.length());
        }
    }
}
