package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.mapper.NoteMapper;
import com.pkq.knowledgegraph.model.entity.Note;
import com.pkq.knowledgegraph.model.vo.GraphTopicsVO;
import com.pkq.knowledgegraph.model.vo.GraphTopology;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 主题聚簇：把「一片 459 个概念」变成「N 个主题」。
 *
 * <p>为什么用标签传播（Label Propagation）而不是 Louvain / GDS：
 * 它不装任何插件（Neo4j Community 没有 GDS），是纯 Java O(V+E) 实现，
 * 459 节点 / 589 边毫秒级出结果；同一份图两次调用结果**完全一致**
 * （平局取字典序小的标签），可复现——答辩被问「主题是怎么聚出来的」，
 * 答案是一段能指着讲的代码，而不是一个黑盒库。
 *
 * <p>口径与 {@code GraphGapService} 一致：只吃实体间关系（不含 CONTAINS），
 * 邻接用 Set 去重，孤立节点不参与聚簇（归入「未归类」）。
 *
 * <p>聚完再补一步「主题 → 笔记」：概念只说明结构，笔记才是原文。
 * 这一步不改聚簇结果，只是把簇内概念反查回它们被哪些笔记提到（CONTAINS），
 * 让主题页能点回原文——否则「主题」是悬空的中间层。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GraphTopicService {

    /** 每个主题最多列出几篇支撑笔记：5 篇够点，多了展开区就变成列表页 */
    private static final int NOTES_PER_TOPIC = 5;

    private final Neo4jGraphService neo4jGraphService;
    private final NoteMapper noteMapper;
    private final TopicReportService topicReportService;

    public GraphTopicsVO topics(Long ownerId) {
        long start = System.currentTimeMillis();
        GraphTopology topology = neo4jGraphService.loadTopology(ownerId);
        GraphTopicsVO result = GraphTopicAlgorithm.cluster(topology);

        attachNotes(result, ownerId);
        // 社区报告：缓存命中直接填，未命中先给 pending 再后台生成（请求线程不等模型）
        topicReportService.attach(result, topology, ownerId,
                neo4jGraphService.loadConceptDescriptions(ownerId));

        log.info("topic clustering: {} nodes, {} clusters, cost {}ms",
                result.getNodeCount(), result.getClusterCount(), System.currentTimeMillis() - start);
        return result;
    }

    /**
     * 把「主题 → 笔记」补上。
     *
     * <p>做法：概念 → 主题（assignments）× 概念 → 笔记（CONTAINS）。
     * 一篇笔记提到某主题的几个概念，就给它记几分；同一篇笔记重复提到同一概念只记一次
     * （loadConceptDocs 返回的是 Set，天然去了重）。
     */
    private void attachNotes(GraphTopicsVO result, Long ownerId) {
        Map<String, Set<Long>> conceptDocs = neo4jGraphService.loadConceptDocs(ownerId);
        if (conceptDocs.isEmpty() || result.getTopics().isEmpty()) {
            return;
        }

        // topicId → (noteId → 贡献概念数)
        Map<Integer, Map<Long, Integer>> perTopic = new HashMap<>();
        for (Map.Entry<String, Integer> entry : result.getAssignments().entrySet()) {
            int topicId = entry.getValue();
            if (topicId < 0) {
                continue;
            }
            Set<Long> docs = conceptDocs.get(entry.getKey());
            if (docs == null || docs.isEmpty()) {
                continue;
            }
            Map<Long, Integer> counter = perTopic.computeIfAbsent(topicId, k -> new HashMap<>());
            for (Long docId : docs) {
                counter.merge(docId, 1, Integer::sum);
            }
        }

        // 一次性把标题查回来，避免每个主题一次 SQL
        Set<Long> allIds = new HashSet<>();
        perTopic.values().forEach(counter -> allIds.addAll(counter.keySet()));
        Map<Long, String> titles = new HashMap<>();
        if (!allIds.isEmpty()) {
            for (Note note : noteMapper.selectBatchIds(allIds)) {
                titles.put(note.getId(), note.getTitle());
            }
        }

        for (GraphTopicsVO.Topic topic : result.getTopics()) {
            Map<Long, Integer> counter = perTopic.get(topic.getId());
            if (counter == null || counter.isEmpty()) {
                continue;
            }
            List<Map.Entry<Long, Integer>> sorted = new ArrayList<>(counter.entrySet());
            sorted.sort(Comparator
                    .comparingInt((Map.Entry<Long, Integer> e) -> -e.getValue())
                    .thenComparing(Map.Entry::getKey));

            topic.setNoteCount(counter.size());
            List<GraphTopicsVO.NoteRef> refs = new ArrayList<>();
            for (Map.Entry<Long, Integer> entry : sorted) {
                if (refs.size() >= NOTES_PER_TOPIC) {
                    break;
                }
                String title = titles.get(entry.getKey());
                refs.add(GraphTopicsVO.NoteRef.of(
                        entry.getKey(), title == null ? "未命名笔记" : title, entry.getValue()));
            }
            topic.setNotes(refs);
        }
    }
}
