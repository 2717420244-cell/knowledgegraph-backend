package com.pkq.knowledgegraph.controller;

import com.pkq.knowledgegraph.model.dto.MergeNodeRequest;
import com.pkq.knowledgegraph.model.dto.UpdateEdgeRequest;
import com.pkq.knowledgegraph.model.vo.GraphNodeDetailVO;
import com.pkq.knowledgegraph.model.vo.GraphNodeVO;
import com.pkq.knowledgegraph.model.vo.GraphStatsVO;
import com.pkq.knowledgegraph.model.vo.GraphGapsVO;
import com.pkq.knowledgegraph.model.vo.GraphPathVO;
import com.pkq.knowledgegraph.model.vo.GraphTopicsVO;
import com.pkq.knowledgegraph.model.vo.GraphVO;
import com.pkq.knowledgegraph.model.vo.Result;
import com.pkq.knowledgegraph.security.UserPrincipal;
import com.pkq.knowledgegraph.service.GraphCorrectionService;
import com.pkq.knowledgegraph.service.GraphGapService;
import com.pkq.knowledgegraph.service.GraphPathService;
import com.pkq.knowledgegraph.service.GraphTopicService;
import com.pkq.knowledgegraph.service.Neo4jGraphService;
import lombok.RequiredArgsConstructor;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 图谱查询与纠错接口。
 *
 * <p>所有接口都从 SecurityContext 取当前用户，所有 Cypher 只操作这个用户名下的节点；
 * 写接口（改类型 / 删边 / 删节点 / 合并）同样不带 userId 参数 ——
 * 图谱查询是 GET，如果前端能传 userId，就等于开放了「按 id 读别人的知识图谱」的越权入口。
 */
@RestController
@RequestMapping("/api/graph")
@RequiredArgsConstructor
public class GraphController {

    private final Neo4jGraphService neo4jGraphService;
    private final GraphGapService graphGapService;
    private final GraphTopicService graphTopicService;
    private final GraphPathService graphPathService;
    private final GraphCorrectionService graphCorrectionService;

    /**
     * 全图概览。前端首屏加载用。
     * GET /api/graph/overview?limit=100
     */
    @GetMapping("/overview")
    public Result<GraphVO> overview(@RequestParam(defaultValue = "100") int limit) {
        return Result.ok(neo4jGraphService.getOverview(limit, getCurrentUserId()));
    }

    /**
     * 以某实体为中心的 N 跳子图。双击节点展开时用。
     * GET /api/graph/subgraph?name=RAG&depth=2
     */
    @GetMapping("/subgraph")
    public Result<GraphVO> subgraph(@RequestParam String name,
                                    @RequestParam(defaultValue = "1") int depth) {
        return Result.ok(neo4jGraphService.getSubgraph(name, depth, getCurrentUserId()));
    }

    /**
     * 节点详情。单击节点后右侧抽屉用。
     * GET /api/graph/node?name=RAG
     */
    @GetMapping("/node")
    public Result<GraphNodeDetailVO> nodeDetail(@RequestParam String name) {
        return Result.ok(neo4jGraphService.getNodeDetail(name, getCurrentUserId()));
    }

    /**
     * 关键词搜索节点。搜索定位功能用。
     * GET /api/graph/search?keyword=RAG
     */
    @GetMapping("/search")
    public Result<List<GraphNodeVO>> search(@RequestParam String keyword,
                                            @RequestParam(defaultValue = "20") int limit) {
        return Result.ok(neo4jGraphService.searchNodes(keyword, limit, getCurrentUserId()));
    }

    /**
     * 图谱统计。首页仪表盘用。
     * GET /api/graph/stats
     */
    @GetMapping("/stats")
    public Result<GraphStatsVO> stats() {
        return Result.ok(neo4jGraphService.getStats(getCurrentUserId()));
    }

    /**
     * 知识缺口（断层诊断）。首页仪表盘「你还缺什么」卡片用。
     *
     * <p>四类缺口全部是图上的确定性计算（悬空、被提到却没连、割点、碎片），
     * 不调用大模型 —— 这类问题的答案取决于「全集的结构」，而不是一次语义检索。
     * GET /api/graph/gaps
     */
    @GetMapping("/gaps")
    public Result<GraphGapsVO> gaps() {
        return Result.ok(graphGapService.gaps(getCurrentUserId()));
    }

    /**
     * 主题聚簇（社区发现）。主题页、图谱着色、按主题分组的掌握度用。
     *
     * <p>标签传播算法，纯 Java O(V+E)，不装 GDS、不调大模型；同一份图两次调用
     * 结果完全一致（确定性平局规则），可复现。
     * GET /api/graph/topics
     */
    @GetMapping("/topics")
    public Result<GraphTopicsVO> topics() {
        return Result.ok(graphTopicService.topics(getCurrentUserId()));
    }

    /**
     * 学习路径：以目标概念为终点，沿 DEPENDS_ON 反向找出全部前置知识并排出学习顺序。
     *
     * <p>Tarjan 缩点 + DAG 最长链分层，纯结构计算不调大模型 ——
     * 路径的每一步都能在图谱里回查到那条依赖边。
     * GET /api/graph/path?target=GraphRAG
     */
    @GetMapping("/path")
    public Result<GraphPathVO> path(@RequestParam String target) {
        return Result.ok(graphPathService.path(getCurrentUserId(), target));
    }

    /**
     * 全量图导出（不截断）。
     *
     * <p>概览接口为了渲染性能把节点截到 300 个，导出要的是完整数据 ——
     * 两个目的不同，所以是独立接口而不是给 overview 加参数。
     * GET /api/graph/export
     */
    @GetMapping("/export")
    public Result<GraphVO> export() {
        return Result.ok(neo4jGraphService.loadFullGraph(getCurrentUserId()));
    }

    // ==================== 人工纠错（图谱维护） ====================

    /**
     * 可选的关系类型。前端「改类型」下拉用它，避免前后端各存一份白名单。
     * GET /api/graph/relations
     */
    @GetMapping("/relations")
    public Result<List<String>> relations() {
        return Result.ok(neo4jGraphService.allowedRelations());
    }

    /**
     * 改一条关系的类型。
     *
     * <p>改完还要登记「旧三要素已被人工否定」：重解析时 saveGraph 是 MERGE，
     * 不登记的话模型输出的旧类型边会原样复活、和新类型并存（缺陷 F-10）。
     * PATCH /api/graph/edge
     */
    @PatchMapping("/edge")
    public Result<Void> updateEdge(@Valid @RequestBody UpdateEdgeRequest request) {
        Long userId = getCurrentUserId();
        neo4jGraphService.updateEdge(request.getSource(), request.getRelation(),
                request.getTarget(), request.getNewRelation(), userId);
        graphCorrectionService.recordEdgeDelete(request.getSource(), request.getRelation(),
                request.getTarget(), userId);
        return Result.ok();
    }

    /**
     * 删一条关系。删完登记，防止重解析复活（缺陷 F-10）。
     * DELETE /api/graph/edge?source=Agent&relation=DEPENDS_ON&target=Harness
     */
    @DeleteMapping("/edge")
    public Result<Void> deleteEdge(@RequestParam String source,
                                   @RequestParam String relation,
                                   @RequestParam String target) {
        Long userId = getCurrentUserId();
        neo4jGraphService.deleteEdge(source, relation, target, userId);
        graphCorrectionService.recordEdgeDelete(source, relation, target, userId);
        return Result.ok();
    }

    /**
     * 删一个实体节点（连同它的关系与「出自笔记」边）。
     * 删完登记，重解析抽到同名实体时不再写回（缺陷 F-10）。
     * DELETE /api/graph/node?name=RAG
     */
    @DeleteMapping("/node")
    public Result<Void> deleteNode(@RequestParam String name) {
        Long userId = getCurrentUserId();
        neo4jGraphService.deleteNode(name, userId);
        graphCorrectionService.recordNodeDelete(name, userId);
        return Result.ok();
    }

    /**
     * 合并重复实体：from 合并到 to，关系重连并去重。
     * 合并完登记，重解析抽到 from 时自动重定向到 to（缺陷 F-10）。
     * POST /api/graph/node/merge
     *
     * @return 重连的关系条数
     */
    @PostMapping("/node/merge")
    public Result<Integer> mergeNodes(@Valid @RequestBody MergeNodeRequest request) {
        Long userId = getCurrentUserId();
        int moved = neo4jGraphService.mergeNodes(request.getFrom(), request.getTo(), userId);
        graphCorrectionService.recordNodeMerge(request.getFrom(), request.getTo(), userId);
        return Result.ok(moved);
    }

    private Long getCurrentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        UserPrincipal principal = (UserPrincipal) auth.getPrincipal();
        return principal.getUserId();
    }
}
