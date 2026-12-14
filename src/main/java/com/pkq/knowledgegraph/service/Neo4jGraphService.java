package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.exception.BusinessException;
import com.pkq.knowledgegraph.model.dto.ExtractionResult;
import com.pkq.knowledgegraph.model.dto.GraphEdge;
import com.pkq.knowledgegraph.model.dto.GraphNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.neo4j.core.Neo4jClient;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Iterator;

import com.pkq.knowledgegraph.model.vo.GraphEdgeVO;
import com.pkq.knowledgegraph.model.vo.GraphNodeDetailVO;
import com.pkq.knowledgegraph.model.vo.GraphNodeVO;
import com.pkq.knowledgegraph.model.vo.GraphStatsVO;
import com.pkq.knowledgegraph.model.vo.GraphTopology;
import com.pkq.knowledgegraph.model.vo.GraphVO;
import org.neo4j.driver.types.Node;
import org.neo4j.driver.types.Relationship;

import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class Neo4jGraphService {

    private final Neo4jClient neo4jClient;

    /**
     * 实体标签白名单：图谱里只认这三类实体。
     *
     * 大模型给的 type 不在里面就退回 Concept；
     * Document 也**不**在其中 —— 它是「笔记」锚点（只有 title 没有 name），
     * 只作为 Document -[:CONTAINS]-> 实体的溯源载体存在，由系统自己创建，
     * 不允许抽取结果创建 Document 实体。
     *
     * 为什么必须排除：Document 一旦进图就会渲染成无标签的空心点
     * （点它查详情 404、双击展开得到空子图）；进统计则会把"笔记数"混进"实体数"，
     * 孤立节点口径也跟着失真。
     */
    private static final List<String> ENTITY_LABELS = List.of("Concept", "Person", "Event");

    /** 允许的关系类型白名单。 */
    private static final Set<String> ALLOWED_RELATIONS =
            Set.of("DEPENDS_ON", "RELATED_TO", "IS_A", "USED_IN", "CREATED_BY");

    /** 生成「变量名属于实体标签」的 Cypher 片段（%s 处填变量名，如 n / m） */
    private static String visibleEntity(String var) {
        return "any(l IN labels(" + var + ") WHERE l IN ['"
                + String.join("', '", ENTITY_LABELS) + "'])";
    }

    /**
     * 单张图最多返回多少个节点。
     *
     * <p>力导向布局每帧要算所有节点两两之间的斥力，节点数翻倍、计算量翻四倍；
     * 300 是浏览器里仍能拖动、缩放流畅的量级，再多就该靠下钻与筛选去看。
     */
    private static final int MAX_GRAPH_NODES = 300;

    /**
     * 全量导出的一次性上限。
     *
     * <p>导出和渲染是两件事：渲染卡在浏览器算力（300），导出卡在
     * 「一次请求把整张图序列化进内存」的代价。5000 个节点约几 MB JSON，
     * 再多就该考虑分批或流式，而不是让一个 GET 把服务拖住。
     */
    private static final int MAX_EXPORT_NODES = 5000;

    /**
     * 把一次抽取的结果写进 Neo4j。
     * 用 MERGE 语义：已存在的节点更新属性，不存在则创建，自动去重。
     *
     * <p>所有实体都带 ownerId，去重键是 (name, ownerId) 而不是光看 name ——
     * 两个用户都提到「RAG」不会合并成同一个节点，这是"个人知识图谱"能够
     * 各自计算知识断层的前提。
     *
     * @return 写入的关系条数
     */
    public int saveGraph(Long noteId, String noteTitle, ExtractionResult result, Long ownerId) {
        if (result == null || result.getNodes() == null || result.getNodes().isEmpty()) {
            log.warn("抽取结果为空，跳过写入");
            return 0;
        }

        // 1. 先建这篇笔记对应的 Document 节点
        mergeDocument(noteId, noteTitle, ownerId);

        // 2. 建实体节点
        List<GraphNode> nodes = result.getNodes();
        for (GraphNode node : nodes) {
            if (node.getName() == null || node.getName().isBlank()) {
                continue;
            }
            mergeEntity(node, ownerId);
        }

        // 3. 建实体之间的关系
        int edgeCount = 0;
        for (GraphEdge edge : result.getEdges()) {
            if (mergeRelation(edge, ownerId)) {
                edgeCount++;
            }
        }

        // 4. 把笔记和它提到的实体连起来（笔记 CONTAINS 概念）
        for (GraphNode node : nodes) {
            if (node.getName() == null || node.getName().isBlank()) {
                continue;
            }
            linkNoteToEntity(noteId, node, ownerId);
        }

        log.info("图谱写入完成: noteId={}, 实体={}, 关系={}",
                noteId, nodes.size(), edgeCount);
        return edgeCount;
    }

    /** 笔记节点。id 是 MySQL 笔记主键，本身已全局唯一，ownerId 一并写上便于统计。 */
    private void mergeDocument(Long noteId, String title, Long ownerId) {
        neo4jClient.query("""
                        MERGE (d:Document {id: $noteId})
                        SET d.title = $title, d.type = 'markdown', d.ownerId = $ownerId
                        """)
                .bind(noteId).to("noteId")
                .bind(title).to("title")
                .bind(ownerId).to("ownerId")
                .run();
    }

    /** 实体节点。标签走白名单，防止大模型输出污染 Cypher。 */
    private void mergeEntity(GraphNode node, Long ownerId) {
        String label = safeLabel(node.getType());
        String cypher = String.format("""
                MERGE (n:%s {name: $name, ownerId: $ownerId})
                SET n.description = $description
                """, label);

        neo4jClient.query(cypher)
                .bind(node.getName()).to("name")
                .bind(node.getDescription()).to("description")
                .bind(ownerId).to("ownerId")
                .run();
    }

    /** 实体间关系。关系类型同样走白名单。 */
    private boolean mergeRelation(GraphEdge edge, Long ownerId) {
        String relation = safeRelation(edge.getRelation());

        String cypher = String.format("""
                MATCH (a {name: $source, ownerId: $ownerId}), (b {name: $target, ownerId: $ownerId})
                MERGE (a)-[r:%s]->(b)
                """, relation);

        neo4jClient.query(cypher)
                .bind(edge.getSource()).to("source")
                .bind(edge.getTarget()).to("target")
                .bind(ownerId).to("ownerId")
                .run();

        return true;
    }

    // ==================== 删除：笔记级联清理 ====================

    /**
     * 删除一篇笔记在图谱里的全部痕迹（用于「删除笔记」）。
     * 实际清理逻辑在 {@link #clearNoteGraph(Long, Long)}，这里只是语义化入口。
     */
    public void deleteNoteGraph(Long noteId, Long ownerId) {
        clearNoteGraph(noteId, ownerId);
        log.info("笔记图谱已级联删除: noteId={}, ownerId={}", noteId, ownerId);
    }

    /**
     * 只同步一篇笔记的标题到图谱里的 Document 节点（用于「改标题」）。
     *
     * <p>标题不参与抽取，改标题不影响任何实体与关系，所以既不该清图、也不该触发重解析；
     * 但 Document.title 是来源展示用的，不同步就会「正文改了、引用里还是旧标题」。
     */
    public void updateNoteTitle(Long noteId, Long ownerId, String title) {
        neo4jClient.query("""
                        MATCH (d:Document {id: $noteId, ownerId: $ownerId})
                        SET d.title = $title
                        """)
                .bind(noteId).to("noteId")
                .bind(ownerId).to("ownerId")
                .bind(title == null ? "" : title).to("title")
                .run();
    }

    // ==================== 写入：人工纠错 ====================

    /**
     * 可供纠错选择的关系类型。
     *
     * <p>与抽取用的是同一份白名单，前端下拉直接取这里 ——
     * 前后端各存一份的话，后端加了新类型、前端下拉还是旧的，用户就会出现
     * 「填了个系统不认的类型」的困惑。
     */
    public List<String> allowedRelations() {
        return ALLOWED_RELATIONS.stream().sorted().toList();
    }

    /**
     * 改一条关系的类型。
     *
     * <p>为什么不是 {@code SET r:TYPE}：Cypher 的关系类型不能参数绑定，
     * 只能拼字符串；而且「先删后建」在中间失败时会直接丢边。
     * 所以先 MERGE 新边、再 DELETE 旧边 —— 即使并发重复提交，结果也只是
     * 幂等地收敛到新类型。
     */
    public void updateEdge(String source, String relation, String target,
                           String newRelation, Long ownerId) {
        String oldType = requireRelation(relation);
        String newType = requireRelation(newRelation);
        if (oldType.equals(newType)) {
            return;   // 前端下拉没改就提交，不算错误
        }
        if (countEdge(source, oldType, target, ownerId) == 0) {
            throw new BusinessException(404, "关系不存在");
        }

        neo4jClient.query("""
                        MATCH (a {name: $source, ownerId: $ownerId})-[r:%s]->(b {name: $target, ownerId: $ownerId})
                        MERGE (a)-[r2:%s]->(b)
                        DELETE r
                        """.formatted(oldType, newType))
                .bind(source).to("source")
                .bind(target).to("target")
                .bind(ownerId).to("ownerId")
                .run();

        log.info("关系类型已修改: {} -[{}]-> {} => {}, ownerId={}",
                source, oldType, target, newType, ownerId);
    }

    /** 删除一条关系。三要素定位同 updateEdge。 */
    public void deleteEdge(String source, String relation, String target, Long ownerId) {
        String type = requireRelation(relation);
        if (countEdge(source, type, target, ownerId) == 0) {
            throw new BusinessException(404, "关系不存在");
        }

        neo4jClient.query("""
                        MATCH (a {name: $source, ownerId: $ownerId})-[r:%s]->(b {name: $target, ownerId: $ownerId})
                        DELETE r
                        """.formatted(type))
                .bind(source).to("source")
                .bind(target).to("target")
                .bind(ownerId).to("ownerId")
                .run();

        log.info("关系已删除: {} -[{}]-> {}, ownerId={}", source, type, target, ownerId);
    }

    /**
     * 删除一个实体节点（连同它的所有关系与「出自笔记」边）。
     *
     * <p>DETACH DELETE 会把边一起带走：若只删节点，Neo4j 会报
     * 「still has relationships」；而先删边再删点，两次操作之间会有一段时间
     * 图谱里出现「边指向不存在的节点」。
     */
    public void deleteNode(String name, Long ownerId) {
        if (countEntity(name, ownerId) == 0) {
            throw new BusinessException(404, "节点不存在");
        }

        neo4jClient.query("""
                        MATCH (n {name: $name, ownerId: $ownerId})
                        WHERE %s
                        DETACH DELETE n
                        """.formatted(visibleEntity("n")))
                .bind(name).to("name")
                .bind(ownerId).to("ownerId")
                .run();

        log.info("实体已删除: name={}, ownerId={}", name, ownerId);
    }

    /**
     * 把重复实体 from 合并到 to。
     *
     * <p>为什么在 Java 里循环而不是一句 Cypher：
     * 合并要「按方向逐条重连 + 去重」，Cypher 做不到通用重连；
     * 官方解法是 {@code apoc.refactor.mergeNodes}，需要装 APOC 插件 ——
     * 为这一个功能往容器里加插件不值得（部署复杂度换来的只是几十行 Java）。
     *
     * <p>逐条 MERGE 到目标上，天然去重：目标已有「同向同类型」的边时，
     * MERGE 命中已有边，不会长出重复边。
     *
     * @return 重连的关系条数（不含 CONTAINS）
     */
    public int mergeNodes(String from, String to, Long ownerId) {
        if (from.equals(to)) {
            throw new BusinessException(400, "不能把实体合并到它自己");
        }
        if (countEntity(from, ownerId) == 0) {
            throw new BusinessException(404, "被合并的实体不存在");
        }
        if (countEntity(to, ownerId) == 0) {
            throw new BusinessException(404, "目标实体不存在");
        }

        // 1. 出边 from -> neighbor（邻居已经是 to 的跳过：合并后会变成自环）
        Collection<Map<String, Object>> outgoing = neo4jClient.query("""
                        MATCH (a {name: $from, ownerId: $ownerId})-[r]->(b)
                        WHERE b.ownerId = $ownerId AND b.name <> $to
                        RETURN type(r) AS relation, b.name AS other
                        """)
                .bind(from).to("from")
                .bind(to).to("to")
                .bind(ownerId).to("ownerId")
                .fetch()
                .all();

        // 2. 入边 neighbor -> from
        Collection<Map<String, Object>> incoming = neo4jClient.query("""
                        MATCH (b)-[r]->(a {name: $from, ownerId: $ownerId})
                        WHERE b.ownerId = $ownerId AND b.name <> $to
                        RETURN type(r) AS relation, b.name AS other
                        """)
                .bind(from).to("from")
                .bind(to).to("to")
                .bind(ownerId).to("ownerId")
                .fetch()
                .all();

        int moved = 0;
        for (Map<String, Object> row : outgoing) {
            String relation = String.valueOf(row.get("relation"));
            if (!ALLOWED_RELATIONS.contains(relation)) {
                log.warn("合并时跳过白名单外的关系类型: {}", relation);
                continue;
            }
            // (to)-[类型]->(neighbor)
            linkMerged(relation, to, String.valueOf(row.get("other")), ownerId);
            moved++;
        }
        for (Map<String, Object> row : incoming) {
            String relation = String.valueOf(row.get("relation"));
            if (!ALLOWED_RELATIONS.contains(relation)) {
                log.warn("合并时跳过白名单外的关系类型: {}", relation);
                continue;
            }
            // (neighbor)-[类型]->(to)
            linkMerged(relation, String.valueOf(row.get("other")), to, ownerId);
            moved++;
        }

        // 3. 「出自笔记」也改挂到目标上，否则 to 会少掉这篇笔记的溯源
        neo4jClient.query("""
                        MATCH (d:Document)-[:CONTAINS]->(a {name: $from, ownerId: $ownerId})
                        MATCH (b {name: $to, ownerId: $ownerId})
                        MERGE (d)-[:CONTAINS]->(b)
                        """)
                .bind(from).to("from")
                .bind(to).to("to")
                .bind(ownerId).to("ownerId")
                .run();

        // 4. 目标没有描述时继承被合并者的描述（有就别覆盖，用户认的是目标那条）
        neo4jClient.query("""
                        MATCH (a {name: $from, ownerId: $ownerId}), (b {name: $to, ownerId: $ownerId})
                        WHERE coalesce(b.description, '') = '' AND coalesce(a.description, '') <> ''
                        SET b.description = a.description
                        """)
                .bind(from).to("from")
                .bind(to).to("to")
                .bind(ownerId).to("ownerId")
                .run();

        // 5. 最后删掉被合并的节点（它的边已重连完）
        neo4jClient.query("""
                        MATCH (a {name: $from, ownerId: $ownerId})
                        DETACH DELETE a
                        """)
                .bind(from).to("from")
                .bind(ownerId).to("ownerId")
                .run();

        log.info("实体已合并: {} -> {}, 重连关系={}, ownerId={}", from, to, moved, ownerId);
        return moved;
    }

    /**
     * 建一条重连后的关系：方向由调用方按「起点 / 终点」传好，
     * 这里统一写成 (from)-[类型]->(to)，不在方法内部再猜方向。
     */
    private void linkMerged(String relation, String from, String to, Long ownerId) {
        neo4jClient.query("""
                        MATCH (a {name: $from, ownerId: $ownerId}), (b {name: $to, ownerId: $ownerId})
                        MERGE (a)-[r:%s]->(b)
                        """.formatted(relation))
                .bind(from).to("from")
                .bind(to).to("to")
                .bind(ownerId).to("ownerId")
                .run();
    }

    /**
     * 关系类型强校验：拼进 Cypher 之前必须过白名单。
     * 与抽取侧的 {@link #safeRelation} 不同 —— 那里是"不认识就退回 RELATED_TO"，
     * 这里是用户明确提交的纠错请求，静默改写会让人以为改成功了。
     */
    private String requireRelation(String relation) {
        if (relation == null || !ALLOWED_RELATIONS.contains(relation)) {
            throw new BusinessException(400, "不支持的关系类型：" + relation);
        }
        return relation;
    }

    private long countEntity(String name, Long ownerId) {
        return neo4jClient.query("""
                        MATCH (n {name: $name, ownerId: $ownerId})
                        WHERE %s
                        RETURN count(n) AS c
                        """.formatted(visibleEntity("n")))
                .bind(name).to("name")
                .bind(ownerId).to("ownerId")
                .fetch()
                .one()
                .map(r -> ((Number) r.get("c")).longValue())
                .orElse(0L);
    }

    private long countEdge(String source, String relation, String target, Long ownerId) {
        return neo4jClient.query("""
                        MATCH (a {name: $source, ownerId: $ownerId})-[r:%s]->(b {name: $target, ownerId: $ownerId})
                        RETURN count(r) AS c
                        """.formatted(relation))
                .bind(source).to("source")
                .bind(target).to("target")
                .bind(ownerId).to("ownerId")
                .fetch()
                .one()
                .map(r -> ((Number) r.get("c")).longValue())
                .orElse(0L);
    }

    /**
     * 清掉一篇笔记在图谱里的痕迹，但**不动 MySQL**。
     *
     * 两个场景共用：
     * 1. 删除笔记 —— 随后删 MySQL 行；
     * 2. 重新解析 —— 随后写入新的抽取结果。
     *
     * 第 2 种场景是必须的：saveGraph 只有 MERGE 新增，
     * 笔记改过之后再解析，旧的 CONTAINS 边和旧实体会原样留着，
     * 图谱就和正文对不上了（「增量产生脏数据」）。
     *
     * 1. Document 节点 + 它的 CONTAINS 边（DETACH DELETE 一起带走）；
     * 2. 因为这篇笔记不再被引用而变成孤儿的实体（连同它们的关系）。
     *
     * 实体节点是按 name 全局 MERGE 去重、跨笔记共享的：
     * 比如「RAG」同时出现在两篇笔记里，清掉其中一篇，
     * RAG 节点仍被另一篇 CONTAINS，必须保留，只删真正无人引用的孤儿。
     *
     * 注意调用顺序：必须先删 Document 再清孤儿——
     * 孤儿判定依赖「没有 CONTAINS 指向它」，Document 还在时判定结果不对。
     */
    public void clearNoteGraph(Long noteId, Long ownerId) {
        // 1. 删 Document 节点及其 CONTAINS 出边（id 全局唯一，带上 ownerId 只是保险）
        neo4jClient.query("""
                        MATCH (d:Document {id: $noteId, ownerId: $ownerId})
                        DETACH DELETE d
                        """)
                .bind(noteId).to("noteId")
                .bind(ownerId).to("ownerId")
                .run();

        // 2. 清孤儿实体：只清理实体标签（不含 Document），且已无任何笔记 CONTAINS 它。
        //    限定 ownerId：别人的孤儿不该由我这次解析顺手清掉——
        //    全局 MERGE 时代这是"清理共享池"，按用户隔离后就是越界删除。
        neo4jClient.query("""
                        MATCH (n)
                        WHERE any(l IN labels(n) WHERE l IN ['Concept', 'Person', 'Event'])
                          AND n.ownerId = $ownerId
                          AND NOT ()-[:CONTAINS]->(n)
                        DETACH DELETE n
                        """)
                .bind(ownerId).to("ownerId")
                .run();
    }

    /** 笔记 CONTAINS 实体 */
    private void linkNoteToEntity(Long noteId, GraphNode node, Long ownerId) {
        String label = safeLabel(node.getType());
        String cypher = String.format("""
                MATCH (d:Document {id: $noteId}), (n:%s {name: $name, ownerId: $ownerId})
                MERGE (d)-[:CONTAINS]->(n)
                """, label);

        neo4jClient.query(cypher)
                .bind(noteId).to("noteId")
                .bind(node.getName()).to("name")
                .bind(ownerId).to("ownerId")
                .run();
    }

    /**
     * 标签白名单校验。
     * 为什么必须这么做：Cypher 的标签（:Concept）和关系类型不能用参数绑定，
     * 只能字符串拼进语句里。如果直接把大模型的输出拼进去，
     * 一旦模型返回 "Concept) DELETE n //" 这种内容，就是一次 Cypher 注入。
     * 白名单是唯一安全的做法。
     */
    private String safeLabel(String type) {
        if (type != null && ENTITY_LABELS.contains(type)) {
            return type;
        }
        return "Concept";
    }

    private String safeRelation(String relation) {
        if (relation != null && ALLOWED_RELATIONS.contains(relation)) {
            return relation;
        }
        return "RELATED_TO";
    }

//    /** 给前端可视化用：查全图（先简单实现，后面做子图时再优化） */
//    public List<Map<String, Object>> listAllNodes(int limit) {
//        Collection<Map<String, Object>> rows = neo4jClient.query("""
//                        MATCH (n)
//                        RETURN id(n) AS id, labels(n) AS labels, properties(n) AS props
//                        LIMIT $limit
//                        """)
//                .bind(limit).to("limit")
//                .fetch()
//                .all();
//
//        return new ArrayList<>(rows);
//    }
//    已优化，在下面

    // ==================== 查询：全图概览 ====================

    /**
     * 取全图快照。节点和边分开查，边只保留两端都在结果集里的。
     *
     * <p>节点按关联度倒序取，超出上限时截断并打 {@code truncated} 标记 ——
     * 力导向图在几百个节点以上就开始卡（每帧要算 O(n²) 的斥力），
     * 与其等浏览器假死，不如少画一些、告诉用户可以双击下钻。
     */
    public GraphVO getOverview(int limit, Long ownerId) {
        int size = Math.max(1, Math.min(limit, MAX_GRAPH_NODES));

        List<Node> nodes = neo4jClient.query("""
                        MATCH (n)
                        WHERE %s AND n.ownerId = $ownerId
                        WITH n, size([(n)--() | 1]) AS deg
                        ORDER BY deg DESC
                        RETURN n AS n
                        LIMIT $limit
                        """.formatted(visibleEntity("n")))
                .bind(size).to("limit")
                .bind(ownerId).to("ownerId")
                .fetch()
                .all()
                .stream()
                .map(row -> (Node) row.get("n"))
                .toList();

        GraphVO graph = buildGraph(nodes, fetchRelationshipsBetween(nodes));
        graph.setTotalNodes((int) countEntities(ownerId));
        graph.setTruncated(graph.getTotalNodes() > graph.getNodes().size());
        return graph;
    }

    // ==================== 查询：全量导出 ====================

    /**
     * 取全量图，供「导出」使用。
     *
     * <p>与 {@link #getOverview} 的唯一区别是<b>不传 LIMIT</b>：
     * 概览的 300 上限是为力导向图渲染性能服务的，导出要的是完整数据 ——
     * 两者目的不同，所以这里不复用概览接口，也不去放宽它的上限。
     *
     * <p>截断=false 是这里的语义承诺：调用方拿到的一定是全图。
     * 超过 {@link #MAX_EXPORT_NODES} 时直接报错，而不是悄悄截断 ——
     * 一个「导出成功但少了 200 个节点」的文件比报错更糟。
     */
    public GraphVO loadFullGraph(Long ownerId) {
        List<Node> nodes = neo4jClient.query("""
                        MATCH (n)
                        WHERE %s AND n.ownerId = $ownerId
                        WITH n, size([(n)--() | 1]) AS deg
                        ORDER BY deg DESC
                        RETURN n AS n
                        """.formatted(visibleEntity("n")))
                .bind(ownerId).to("ownerId")
                .fetch()
                .all()
                .stream()
                .map(row -> (Node) row.get("n"))
                .toList();

        if (nodes.size() > MAX_EXPORT_NODES) {
            throw new BusinessException(413,
                    "图太大（" + nodes.size() + " 个实体，上限 " + MAX_EXPORT_NODES + "），请先减少数据或分批导出");
        }

        GraphVO graph = buildGraph(nodes, fetchRelationshipsBetween(nodes));
        graph.setTotalNodes(nodes.size());
        graph.setTruncated(false);
        log.info("全量图导出, ownerId={}, nodes={}, edges={}",
                ownerId, graph.getNodes().size(), graph.getEdges().size());
        return graph;
    }

    // ==================== 查询：N 跳子图 ====================

    /**
     * 以某个实体为中心，向外扩展 depth 跳，取子图。
     * 这是 D3 "双击节点展开" 功能的后端实现。
     */
    public GraphVO getSubgraph(String name, int depth, Long ownerId) {
        // 跳数必须限制：图遍历是组合爆炸，5 跳可能返回几十万节点
        int d = Math.max(1, Math.min(depth, 3));

        // 先按行数封顶再 collect：不然 [*3] 在大图上会把整张图拉进内存
        String cypher = String.format("""
                MATCH path = (start {name: $name, ownerId: $ownerId})-[*0..%d]-(other)
                UNWIND nodes(path) AS n
                WITH DISTINCT n
                WHERE %s
                LIMIT $maxRows
                RETURN collect(n) AS nodes
                """, d, visibleEntity("n"));

        Map<String, Object> row = neo4jClient.query(cypher)
                .bind(name).to("name")
                .bind(ownerId).to("ownerId")
                .bind(MAX_GRAPH_NODES * 4).to("maxRows")
                .fetch()
                .one()
                .orElse(null);

        if (row == null || row.get("nodes") == null) {
            return new GraphVO();
        }

        @SuppressWarnings("unchecked")
        List<Node> nodes = (List<Node>) row.get("nodes");

        GraphVO graph = buildGraph(nodes, fetchRelationshipsBetween(nodes));
        graph.setTotalNodes(graph.getNodes().size());
        if (graph.getNodes().size() > MAX_GRAPH_NODES) {
            truncateTo(graph, MAX_GRAPH_NODES);
        }
        return graph;
    }

    // ==================== 查询：单篇笔记的图谱 ====================

    /**
     * 一篇笔记在图谱里贡献的那一块。
     *
     * <p>两段查询而不是一段：先取这篇笔记 CONTAINS 的实体（「它提出了什么」），
     * 再取这些实体的一跳外连邻居（「它们挂在整张图的哪里」）。外部邻居标 external=true，
     * 前端画成浅色、不计入这篇笔记的贡献数。
     *
     * <p>外部邻居按度数排序并限量：一篇笔记若是枢纽（比如总纲），一跳邻居可能有上百个，
     * 全画出来会把这块子图变成整张图。
     */
    public GraphVO getNoteGraph(Long noteId, Long ownerId) {
        List<Node> inside = neo4jClient.query("""
                        MATCH (:Document {id: $noteId, ownerId: $ownerId})-[:CONTAINS]->(n)
                        WHERE %s
                        RETURN collect(DISTINCT n) AS nodes
                        """.formatted(visibleEntity("n")))
                .bind(noteId).to("noteId")
                .bind(ownerId).to("ownerId")
                .fetch()
                .one()
                .map(row -> castNodes(row.get("nodes")))
                .orElse(List.of());

        if (inside.isEmpty()) {
            GraphVO empty = new GraphVO();
            empty.setTotalNodes(0);
            return empty;
        }

        Set<String> insideIds = new HashSet<>();
        for (Node n : inside) {
            insideIds.add(n.elementId());
        }

        int room = Math.max(0, MAX_GRAPH_NODES - inside.size());
        List<Node> outside = List.of();
        if (room > 0) {
            outside = neo4jClient.query("""
                            MATCH (:Document {id: $noteId, ownerId: $ownerId})-[:CONTAINS]->(n)--(m)
                            WHERE %s
                            WITH DISTINCT m, size([(m)--() | 1]) AS deg
                            ORDER BY deg DESC
                            LIMIT $limit
                            RETURN collect(m) AS nodes
                            """.formatted(visibleEntity("m")))
                    .bind(noteId).to("noteId")
                    .bind(ownerId).to("ownerId")
                    .bind(room * 2).to("limit")
                    .fetch()
                    .one()
                    .map(row -> castNodes(row.get("nodes")))
                    .orElse(List.of());
        }

        // 邻居里可能混进「同时被本篇 CONTAINS」的实体，以及重复项，这里按 id 去重并剔除内部节点
        Map<String, Node> merged = new LinkedHashMap<>();
        for (Node n : inside) {
            merged.put(n.elementId(), n);
        }
        int externalCount = 0;
        for (Node n : outside) {
            if (insideIds.contains(n.elementId()) || merged.containsKey(n.elementId())) {
                continue;
            }
            if (externalCount >= room) {
                break;
            }
            merged.put(n.elementId(), n);
            externalCount++;
        }

        GraphVO graph = buildGraph(new ArrayList<>(merged.values()),
                fetchRelationshipsBetween(new ArrayList<>(merged.values())));
        for (GraphNodeVO vo : graph.getNodes()) {
            vo.setExternal(!insideIds.contains(vo.getId()));
        }
        graph.setTotalNodes(inside.size());
        graph.setTruncated(externalCount >= room && !outside.isEmpty());
        log.info("笔记图谱, noteId={}, ownerId={}, inside={}, external={}, edges={}",
                noteId, ownerId, inside.size(), externalCount, graph.getEdges().size());
        return graph;
    }

    @SuppressWarnings("unchecked")
    private List<Node> castNodes(Object raw) {
        if (raw == null) {
            return List.of();
        }
        return (List<Node>) raw;
    }

    /**
     * 只保留关联度最高的 max 个节点，并丢掉两端不都在结果集里的边。
     * 度数高的是"枢纽概念"，截断时优先保留它们；孤立节点下钻时再单独看。
     */
    private void truncateTo(GraphVO graph, int max) {
        List<GraphNodeVO> kept = graph.getNodes().stream()
                .sorted(Comparator.comparingInt(GraphNodeVO::getDegree).reversed())
                .limit(max)
                .toList();

        Set<String> keptIds = new HashSet<>();
        for (GraphNodeVO node : kept) {
            keptIds.add(node.getId());
        }

        List<GraphEdgeVO> edges = new ArrayList<>();
        for (GraphEdgeVO edge : graph.getEdges()) {
            if (keptIds.contains(edge.getSource()) && keptIds.contains(edge.getTarget())) {
                edges.add(edge);
            }
        }

        graph.setNodes(new ArrayList<>(kept));
        graph.setEdges(edges);
        graph.setTruncated(true);
    }

    // ==================== 查询：节点详情 ====================

    public GraphNodeDetailVO getNodeDetail(String name, Long ownerId) {
        Map<String, Object> nodeRow = neo4jClient
                .query("MATCH (n {name: $name, ownerId: $ownerId}) RETURN n AS node LIMIT 1")
                .bind(name).to("name")
                .bind(ownerId).to("ownerId")
                .fetch()
                .one()
                .orElse(null);

        if (nodeRow == null || nodeRow.get("node") == null) {
            throw new BusinessException(404, "节点不存在");
        }

        Node node = (Node) nodeRow.get("node");

        GraphNodeDetailVO detail = new GraphNodeDetailVO();
        detail.setId(node.elementId());
        detail.setLabel(firstLabel(node));
        detail.setName(textValue(node, "name"));
        detail.setDescription(textValue(node, "description"));

        // 出边和入边（只列实体邻居，Document 由下面的「出自笔记」单独展示）
        neo4jClient.query("""
                        MATCH (n {name: $name, ownerId: $ownerId})-[r]-(m)
                        WHERE %s
                        RETURN type(r) AS relation,
                               startNode(r) = n AS outgoing,
                               m.name AS otherName,
                               labels(m)[0] AS otherLabel
                        """.formatted(visibleEntity("m")))
                .bind(name).to("name")
                .bind(ownerId).to("ownerId")
                .fetch()
                .all()
                .forEach(r -> {
                    GraphNodeDetailVO.Neighbor nb = new GraphNodeDetailVO.Neighbor();
                    nb.setRelation(String.valueOf(r.get("relation")));
                    nb.setOutgoing(Boolean.TRUE.equals(r.get("outgoing")));
                    nb.setOtherName(String.valueOf(r.get("otherName")));
                    nb.setOtherLabel(String.valueOf(r.get("otherLabel")));
                    detail.getNeighbors().add(nb);
                });

        // 出自哪篇笔记（Document -CONTAINS-> 本节点）
        neo4jClient.query("""
                        MATCH (d:Document)-[:CONTAINS]->(n {name: $name, ownerId: $ownerId})
                        RETURN d.id AS noteId, d.title AS title
                        """)
                .bind(name).to("name")
                .bind(ownerId).to("ownerId")
                .fetch()
                .all()
                .forEach(r -> {
                    GraphNodeDetailVO.SourceNote sn = new GraphNodeDetailVO.SourceNote();
                    Object noteId = r.get("noteId");
                    if (noteId != null) {
                        sn.setNoteId(Long.valueOf(String.valueOf(noteId)));
                    }
                    sn.setTitle(String.valueOf(r.get("title")));
                    detail.getSourceNotes().add(sn);
                });

        return detail;
    }

    // ==================== 查询：关键词搜索节点 ====================

    public List<GraphNodeVO> searchNodes(String keyword, int limit, Long ownerId) {
        List<Node> nodes = neo4jClient.query("""
                        MATCH (n)
                        WHERE n.ownerId = $ownerId
                          AND toLower(coalesce(n.name, '')) CONTAINS toLower($keyword)
                        RETURN n AS n
                        LIMIT $limit
                        """)
                .bind(keyword).to("keyword")
                .bind(ownerId).to("ownerId")
                .bind(limit).to("limit")
                .fetch()
                .all()
                .stream()
                .map(row -> (Node) row.get("n"))
                .toList();

        return nodes.stream().map(this::toNodeVO).toList();
    }

    // ==================== 查询：拓扑（断层诊断）====================

    /**
     * 取当前用户的裸拓扑，供 {@code GraphGapService} 做结构分析。
     *
     * <p>分三次查询而不是一条大 Cypher：节点、边、每个概念被几篇笔记提到，
     * 三者形状不同（一维、二维、一维），拼在一起会变成笛卡尔积
     * （459 个概念的节点列表会乘上每条边）。分开取再在 Java 里合并，代价是三次往返，
     * 换来的是一次请求内可控的内存占用。
     *
     * <p>口径与 {@link #getStats} 一致：只算实体、不算 Document 节点，也不算 CONTAINS 边。
     */
    public GraphTopology loadTopology(Long ownerId) {
        List<String> nodes = new ArrayList<>();
        neo4jClient.query("""
                        MATCH (n)
                        WHERE %s AND n.ownerId = $ownerId
                        RETURN trim(n.name) AS name
                        ORDER BY name
                        """.formatted(visibleEntity("n")))
                .bind(ownerId).to("ownerId")
                .fetch()
                .all()
                .forEach(row -> {
                    Object name = row.get("name");
                    if (name != null && !String.valueOf(name).isBlank()) {
                        nodes.add(String.valueOf(name).trim());
                    }
                });

        List<GraphTopology.Edge> edges = new ArrayList<>();
        neo4jClient.query("""
                        MATCH (a)-[r]->(b)
                        WHERE type(r) <> 'CONTAINS'
                          AND a.ownerId = $ownerId AND b.ownerId = $ownerId
                          AND %s AND %s
                        RETURN trim(a.name) AS source,
                               type(r) AS relationship,
                               trim(b.name) AS target
                        """.formatted(visibleEntity("a"), visibleEntity("b")))
                .bind(ownerId).to("ownerId")
                .fetch()
                .all()
                .forEach(row -> edges.add(new GraphTopology.Edge(
                        String.valueOf(row.get("source")),
                        String.valueOf(row.get("relationship")),
                        String.valueOf(row.get("target")))));

        Map<String, Integer> docCounts = new HashMap<>();
        neo4jClient.query("""
                        MATCH (d:Document {ownerId: $ownerId})-[:CONTAINS]->(n)
                        WHERE %s
                        RETURN trim(n.name) AS name, count(DISTINCT d) AS docs
                        """.formatted(visibleEntity("n")))
                .bind(ownerId).to("ownerId")
                .fetch()
                .all()
                .forEach(row -> docCounts.merge(String.valueOf(row.get("name")),
                        ((Number) row.get("docs")).intValue(), Integer::sum));

        return new GraphTopology(nodes, edges, docCounts);
    }

    /**
     * 概念名 → 一句话描述。
     *
     * <p>只给社区报告用：报告要说「这块讲的是什么」，光有概念名和边说不出来，
     * 得知道每个概念在笔记里被定义成了什么。拓扑本身不带描述（图算法不需要），
     * 所以单独取一次，而不是把 {@link GraphTopology} 撑大——那个 record 是给
     * 纯函数测试用的，多一个字段会让所有合成图用例都得编一段描述。
     */
    public Map<String, String> loadConceptDescriptions(Long ownerId) {
        Map<String, String> result = new HashMap<>();
        neo4jClient.query("""
                        MATCH (n)
                        WHERE %s AND n.ownerId = $ownerId
                          AND coalesce(n.description, '') <> ''
                        RETURN trim(n.name) AS name, n.description AS description
                        """.formatted(visibleEntity("n")))
                .bind(ownerId).to("ownerId")
                .fetch()
                .all()
                .forEach(row -> result.put(String.valueOf(row.get("name")),
                        String.valueOf(row.get("description"))));
        return result;
    }

    /**
     * 概念名 → 它出自哪几篇笔记（Document.id）。
     *
     * <p>只给复习出题做「出处核验」用：一对概念如果能出现在同一篇笔记里，
     * 这条边就有据可查；如果两篇都不沾，那多半是抽取时把不相干的两段连起来了。
     * 这条检查是整套出题机制里最便宜、也最有效的一道错题防线。
     */
    public Map<String, Set<Long>> loadConceptDocs(Long ownerId) {
        Map<String, Set<Long>> result = new HashMap<>();
        neo4jClient.query("""
                        MATCH (d:Document {ownerId: $ownerId})-[:CONTAINS]->(n)
                        WHERE %s
                        RETURN trim(n.name) AS name, d.id AS docId
                        """.formatted(visibleEntity("n")))
                .bind(ownerId).to("ownerId")
                .fetch()
                .all()
                .forEach(row -> {
                    Object name = row.get("name");
                    Object docId = row.get("docId");
                    if (name == null || docId == null) {
                        return;
                    }
                    try {
                        long id = Long.parseLong(String.valueOf(docId).trim());
                        result.computeIfAbsent(String.valueOf(name).trim(), k -> new HashSet<>()).add(id);
                    } catch (NumberFormatException ignored) {
                        // Document 上没有数字 id 的历史数据，跳过
                    }
                });
        return result;
    }

    // ==================== 查询：统计（仪表盘）====================

    public GraphStatsVO getStats(Long ownerId) {
        GraphStatsVO stats = new GraphStatsVO();

        // 口径统一：节点只数实体，边不算 CONTAINS（笔记→实体），否则看板里
        // 会多出一类「Document 节点」和「CONTAINS 关系」，数字也对不上正文字数
        stats.setNodeCount(countOne("""
                MATCH (n)
                WHERE %s AND n.ownerId = $ownerId
                RETURN count(n) AS c
                """.formatted(visibleEntity("n")), ownerId));
        stats.setRelationCount(countOne("""
                MATCH (a)-[r]->(b)
                WHERE type(r) <> 'CONTAINS'
                  AND a.ownerId = $ownerId AND b.ownerId = $ownerId
                RETURN count(r) AS c
                """, ownerId));
        // 孤立 = 与「其他实体」之间一条关系都没有。必须排掉 CONTAINS：
        // 每个概念都被所属笔记 CONTAINS 指向，把 -()-- 当成度数会永远得 0，
        // 与断层诊断（只算实体间边）的口径对不上。
        stats.setIsolatedNodeCount(countOne("""
                MATCH (n)
                WHERE %s
                  AND n.ownerId = $ownerId
                  AND NOT EXISTS {
                      (n)-[r]-(m)
                      WHERE type(r) <> 'CONTAINS'
                        AND m.ownerId = $ownerId
                        AND any(l IN labels(m) WHERE l IN ['Concept', 'Person', 'Event'])
                  }
                RETURN count(n) AS c
                """.formatted(visibleEntity("n")), ownerId));

        List<GraphStatsVO.TopNode> topNodes = new ArrayList<>();
        neo4jClient.query("""
                        MATCH (n)
                        WHERE EXISTS { MATCH (n)-[r]-() RETURN count(r) > 0 }
                          AND %s
                          AND n.ownerId = $ownerId
                        RETURN n.name AS name, labels(n)[0] AS label,
                               count { (n)--() } AS degree
                        ORDER BY degree DESC, name ASC
                        LIMIT 10
                        """.formatted(visibleEntity("n")))
                .bind(ownerId).to("ownerId")
                .fetch()
                .all()
                .forEach(r -> {
                    GraphStatsVO.TopNode tn = new GraphStatsVO.TopNode();
                    tn.setName(String.valueOf(r.get("name")));
                    tn.setLabel(String.valueOf(r.get("label")));
                    tn.setDegree(((Number) r.get("degree")).longValue());
                    topNodes.add(tn);
                });
        stats.setTopNodes(topNodes);

        List<GraphStatsVO.LabelCount> labelStats = new ArrayList<>();
        neo4jClient.query("""
                        MATCH (n)
                        WHERE %s AND n.ownerId = $ownerId
                        RETURN labels(n)[0] AS label, count(*) AS cnt
                        ORDER BY cnt DESC
                        """.formatted(visibleEntity("n")))
                .bind(ownerId).to("ownerId")
                .fetch()
                .all()
                .forEach(r -> {
                    GraphStatsVO.LabelCount lc = new GraphStatsVO.LabelCount();
                    lc.setLabel(String.valueOf(r.get("label")));
                    lc.setCount(((Number) r.get("cnt")).longValue());
                    labelStats.add(lc);
                });
        stats.setLabelStats(labelStats);

        List<GraphStatsVO.RelationCount> relationStats = new ArrayList<>();
        neo4jClient.query("""
                        MATCH (a)-[r]->(b)
                        WHERE type(r) <> 'CONTAINS'
                          AND a.ownerId = $ownerId AND b.ownerId = $ownerId
                        RETURN type(r) AS relation, count(*) AS cnt
                        ORDER BY cnt DESC
                        """)
                .bind(ownerId).to("ownerId")
                .fetch()
                .all()
                .forEach(r -> {
                    GraphStatsVO.RelationCount rc = new GraphStatsVO.RelationCount();
                    rc.setRelation(String.valueOf(r.get("relation")));
                    rc.setCount(((Number) r.get("cnt")).longValue());
                    relationStats.add(rc);
                });
        stats.setRelationStats(relationStats);

        return stats;
    }

    // ==================== 私有辅助方法 ====================

    /**
     * 查一组节点之间的所有关系。
     * 只保留两端都在节点集合内的边，否则前端会画出指向"不存在节点"的悬空线。
     */
    private List<Relationship> fetchRelationshipsBetween(List<Node> nodes) {
        if (nodes.isEmpty()) {
            return List.of();
        }

        List<String> ids = nodes.stream().map(Node::elementId).toList();

        return neo4jClient.query("""
                        MATCH (n)-[r]->(m)
                        WHERE elementId(n) IN $ids AND elementId(m) IN $ids
                        RETURN r AS r
                        """)
                .bind(ids).to("ids")
                .fetch()
                .all()
                .stream()
                .map(row -> (Relationship) row.get("r"))
                .toList();
    }

    /** 把节点和边组装成前端要的 GraphVO，顺带算度数 */
    private GraphVO buildGraph(List<Node> nodes, List<Relationship> rels) {
        GraphVO graph = new GraphVO();

        Map<String, Integer> degreeMap = new HashMap<>();
        for (Relationship r : rels) {
            degreeMap.merge(r.startNodeElementId(), 1, Integer::sum);
            degreeMap.merge(r.endNodeElementId(), 1, Integer::sum);
        }

        for (Node n : nodes) {
            GraphNodeVO vo = toNodeVO(n);
            vo.setDegree(degreeMap.getOrDefault(n.elementId(), 0));
            graph.getNodes().add(vo);
        }

        for (Relationship r : rels) {
            GraphEdgeVO e = new GraphEdgeVO();
            e.setSource(r.startNodeElementId());
            e.setTarget(r.endNodeElementId());
            e.setRelation(r.type());
            graph.getEdges().add(e);
        }

        return graph;
    }

    private GraphNodeVO toNodeVO(Node node) {
        GraphNodeVO vo = new GraphNodeVO();
        vo.setId(node.elementId());
        vo.setLabel(firstLabel(node));
        vo.setName(textValue(node, "name"));
        vo.setDescription(textValue(node, "description"));
        return vo;
    }

    private String firstLabel(Node node) {
        Iterator<String> it = node.labels().iterator();
        return it.hasNext() ? it.next() : "Unknown";
    }

    /** 安全取属性值，属性不存在时返回 null 而不是抛异常 */
    private String textValue(Node node, String key) {
        if (!node.containsKey(key)) {
            return null;
        }
        org.neo4j.driver.Value v = node.get(key);
        return v.isNull() ? null : v.asString();
    }

    private long countOne(String cypher, Long ownerId) {
        return neo4jClient.query(cypher)
                .bind(ownerId).to("ownerId")
                .fetch()
                .one()
                .map(r -> ((Number) r.get("c")).longValue())
                .orElse(0L);
    }

    /** 图谱里实体节点总数（不含 Document），只看该用户自己的 */
    private long countEntities(Long ownerId) {
        return countOne("MATCH (n) WHERE " + visibleEntity("n")
                + " AND n.ownerId = $ownerId RETURN count(n) AS c", ownerId);
    }
}
