package com.pkq.knowledgegraph.controller;

import com.pkq.knowledgegraph.model.vo.GraphNodeDetailVO;
import com.pkq.knowledgegraph.model.vo.GraphNodeVO;
import com.pkq.knowledgegraph.model.vo.GraphStatsVO;
import com.pkq.knowledgegraph.model.vo.GraphVO;
import com.pkq.knowledgegraph.model.vo.Result;
import com.pkq.knowledgegraph.service.Neo4jGraphService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/graph")
@RequiredArgsConstructor
public class GraphController {

    private final Neo4jGraphService neo4jGraphService;

    /**
     * 全图概览。前端首屏加载用。
     * GET /api/graph/overview?limit=100
     */
    @GetMapping("/overview")
    public Result<GraphVO> overview(@RequestParam(defaultValue = "100") int limit) {
        return Result.ok(neo4jGraphService.getOverview(limit));
    }

    /**
     * 以某实体为中心的 N 跳子图。双击节点展开时用。
     * GET /api/graph/subgraph?name=RAG&depth=2
     */
    @GetMapping("/subgraph")
    public Result<GraphVO> subgraph(@RequestParam String name,
                                    @RequestParam(defaultValue = "1") int depth) {
        return Result.ok(neo4jGraphService.getSubgraph(name, depth));
    }

    /**
     * 节点详情。单击节点后右侧抽屉用。
     * GET /api/graph/node?name=RAG
     */
    @GetMapping("/node")
    public Result<GraphNodeDetailVO> nodeDetail(@RequestParam String name) {
        return Result.ok(neo4jGraphService.getNodeDetail(name));
    }

    /**
     * 关键词搜索节点。搜索定位功能用。
     * GET /api/graph/search?keyword=RAG
     */
    @GetMapping("/search")
    public Result<List<GraphNodeVO>> search(@RequestParam String keyword,
                                            @RequestParam(defaultValue = "20") int limit) {
        return Result.ok(neo4jGraphService.searchNodes(keyword, limit));
    }

    /**
     * 图谱统计。首页仪表盘用。
     * GET /api/graph/stats
     */
    @GetMapping("/stats")
    public Result<GraphStatsVO> stats() {
        return Result.ok(neo4jGraphService.getStats());
    }
}