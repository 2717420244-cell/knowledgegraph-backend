package com.pkq.knowledgegraph.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.pkq.knowledgegraph.mapper.NoteMapper;
import com.pkq.knowledgegraph.model.entity.Note;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 笔记片段（chunk）向量索引：进程内、按用户隔离、暴力余弦检索。
 *
 * <p>为什么不是 Milvus：Milvus Lite 只有 Python 版，Java 侧要连 Milvus 就得再起一个容器；
 * 而本项目单个用户的规模是「数十篇笔记 / 数百个片段」，暴力余弦 < 5 ms，
 * 引一个外部向量库只会多一个要运维、要备内存的组件（Neo4j 已经被 OOM 杀过一次）。
 * 真正的切换条件是片段数上万或多实例部署 —— 那时才需要独立向量库。</p>
 *
 * <p>为什么是内存而不是新建 chunk 表：片段是笔记正文的派生数据，
 * 正文改了必须重建；存进表里就要维护「正文 → 片段」的一致性，
 * 而重建成本只有一两秒，远小于一致性维护的成本。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChunkIndex {

    /** 一个检索单元：属于哪篇笔记、第几段、原文起点、文本、向量 */
    public record Chunk(Long noteId, String noteTitle, int seq, int start, String text, float[] vector) {
    }

    /** 检索结果：命中的片段与相似度 */
    public record Hit(Long noteId, String noteTitle, String text, int start, double score) {
    }

    /** 合并阈值：短于这个长度的相邻段会被并进上一段，避免出现「一句话一个片段」 */
    private static final int MIN_CHUNK_CHARS = 120;
    /** 单片段上限：bge 的输入上限是 512 token，留出余量 */
    private static final int MAX_CHUNK_CHARS = 400;
    /** 单篇笔记最多索引的字符数，防止一篇 10 万字的笔记把内存吃满 */
    private static final int MAX_NOTE_CHARS = 20_000;

    private final NoteMapper noteMapper;
    private final EmbeddingService embeddingService;

    private final Map<Long, List<Chunk>> index = new ConcurrentHashMap<>();
    private final Set<Long> building = ConcurrentHashMap.newKeySet();

    /** 重建是纯 CPU 活，用单线程串行执行：并发重建同一用户没有意义，还会互相覆盖 */
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "chunk-index");
        t.setDaemon(true);
        return t;
    });

    /**
     * 启动预热：后端刚起来时用户就问问题的话，懒加载会让首个问题多等一两秒。
     * 索引只有几百个片段、一两秒建完，放在启动后异步做最划算。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void warmUp() {
        worker.submit(() -> {
            try {
                Map<Long, List<Note>> grouped = new ConcurrentHashMap<>();
                for (Note note : loadParsedNotes(null)) {
                    grouped.computeIfAbsent(note.getUserId(), k -> new ArrayList<>()).add(note);
                }
                grouped.forEach((ownerId, notes) -> {
                    index.put(ownerId, build(notes));
                    log.info("向量索引预热完成: owner={}, 片段={}", ownerId, index.get(ownerId).size());
                });
            } catch (Exception e) {
                log.warn("向量索引预热失败（首次问答时会重试）: {}", e.getMessage());
            }
        });
    }

    /** 检索：返回相似度最高的前 topK 个片段 */
    public List<Hit> search(Long userId, String query, int topK) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        List<Chunk> chunks = ensure(userId);
        if (chunks.isEmpty()) {
            return List.of();
        }
        float[] queryVector = embeddingService.embed(query);
        List<Hit> hits = new ArrayList<>();
        for (Chunk chunk : chunks) {
            double score = EmbeddingService.cosine(queryVector, chunk.vector());
            hits.add(new Hit(chunk.noteId(), chunk.noteTitle(), chunk.text(), chunk.start(), score));
        }
        hits.sort(Comparator.comparingDouble(Hit::score).reversed());
        return hits.subList(0, Math.min(topK, hits.size()));
    }

    /** 索引里有几个片段（0 表示还没建或者该用户没有已解析笔记） */
    public int size(Long userId) {
        List<Chunk> chunks = index.get(userId);
        return chunks == null ? 0 : chunks.size();
    }

    /** 笔记正文/状态变了，丢掉旧索引，下次检索时重建 */
    public void invalidate(Long userId) {
        if (userId == null) {
            return;
        }
        index.remove(userId);
        log.debug("向量索引失效: owner={}", userId);
    }

    /** 异步重建（解析完成、正文更新后调用，避免把重建耗时压到写接口上） */
    public void rebuildAsync(Long userId) {
        invalidate(userId);
        worker.submit(() -> {
            try {
                ensure(userId);
                log.info("向量索引已重建: owner={}, 片段={}", userId, size(userId));
            } catch (Exception e) {
                log.warn("向量索引重建失败: owner={}, {}", userId, e.getMessage());
            }
        });
    }

    private List<Chunk> ensure(Long userId) {
        List<Chunk> cached = index.get(userId);
        if (cached != null) {
            return cached;
        }
        // 同一用户的并发首问只允许一个线程建索引，其余线程等它建好
        if (!building.add(userId)) {
            for (int i = 0; i < 100 && !index.containsKey(userId); i++) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return List.of();
                }
            }
            return index.getOrDefault(userId, List.of());
        }
        try {
            List<Chunk> chunks = build(loadParsedNotes(userId));
            index.put(userId, chunks);
            log.info("向量索引构建完成: owner={}, 片段={}", userId, chunks.size());
            return chunks;
        } finally {
            building.remove(userId);
        }
    }

    /** 只索引已解析的笔记：未解析的正文还没进图谱，问答口径要保持一致 */
    private List<Note> loadParsedNotes(Long userId) {
        QueryWrapper<Note> query = new QueryWrapper<Note>()
                .select("id", "user_id", "title", "content")
                .eq("status", "parsed");
        if (userId != null) {
            query.eq("user_id", userId);
        }
        return noteMapper.selectList(query);
    }

    private List<Chunk> build(List<Note> notes) {
        List<Chunk> chunks = new ArrayList<>();
        for (Note note : notes) {
            String content = note.getContent();
            if (content == null || content.isBlank()) {
                continue;
            }
            if (content.length() > MAX_NOTE_CHARS) {
                content = content.substring(0, MAX_NOTE_CHARS);
            }
            String title = note.getTitle() == null ? "" : note.getTitle();
            List<int[]> ranges = split(content);
            int seq = 0;
            for (int[] range : ranges) {
                String text = content.substring(range[0], range[1]).trim();
                if (text.length() < 20) {
                    continue;
                }
                chunks.add(new Chunk(note.getId(), title, seq++, range[0], text, embeddingService.embed(text)));
            }
        }
        return chunks;
    }

    /**
     * 切段：先按空行切成自然段，再把过长的段落按句末标点切开，
     * 最后把过短的相邻段合并回一起。
     *
     * <p>不按固定 512 token 硬切：本项目的笔记是「一段讲一个子概念」的写法，
     * 硬切会把「A 依赖 B」和 B 的定义拆到两个片段里，检索到一半反而误导模型。</p>
     */
    static List<int[]> split(String content) {
        List<int[]> segments = new ArrayList<>();
        int cursor = 0;
        int length = content.length();
        while (cursor < length) {
            int blank = content.indexOf("\n\n", cursor);
            int end = blank < 0 ? length : blank + 2;
            // 段落内部再按句号等切开，保证没有超过 MAX_CHUNK_CHARS 的片段
            int from = cursor;
            while (from < end) {
                int to = Math.min(from + MAX_CHUNK_CHARS, end);
                if (to < end) {
                    int sentenceEnd = lastSentenceEnd(content, from, to);
                    if (sentenceEnd > from) {
                        to = sentenceEnd;
                    }
                }
                if (to > from) {
                    segments.add(new int[]{from, to});
                }
                from = to;
            }
            cursor = Math.max(end, cursor + 1);
        }

        // 合并过短的相邻段
        List<int[]> merged = new ArrayList<>();
        int[] pending = null;
        for (int[] segment : segments) {
            if (pending == null) {
                pending = new int[]{segment[0], segment[1]};
                continue;
            }
            int pendingLen = pending[1] - pending[0];
            int nextLen = segment[1] - segment[0];
            if (pendingLen < MIN_CHUNK_CHARS && pendingLen + nextLen <= MAX_CHUNK_CHARS) {
                pending[1] = segment[1];
            } else {
                merged.add(pending);
                pending = new int[]{segment[0], segment[1]};
            }
        }
        if (pending != null) {
            merged.add(pending);
        }
        return merged;
    }

    private static int lastSentenceEnd(String content, int from, int to) {
        for (int i = to - 1; i > from; i--) {
            char c = content.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '；' || c == '\n') {
                return i + 1;
            }
        }
        return -1;
    }
}
