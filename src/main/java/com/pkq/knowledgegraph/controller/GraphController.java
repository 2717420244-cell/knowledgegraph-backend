package com.pkq.knowledgegraph.controller;

import com.pkq.knowledgegraph.model.vo.GraphNodeDetailVO;
import com.pkq.knowledgegraph.model.vo.GraphNodeVO;
import com.pkq.knowledgegraph.model.vo.GraphStatsVO;
import com.pkq.knowledgegraph.model.vo.GraphVO;
import com.pkq.knowledgegraph.model.vo.Result;
import com.pkq.knowledgegraph.security.UserPrincipal;
import com.pkq.knowledgegraph.service.Neo4jGraphService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 图谱查询接口。
 *
 * <p>五个接口都从 SecurityContext 取当前用户，所有 Cypher 只查这个用户名下的节点。
 * <b>不接收任何 userId 参数</b>：图谱查询是 GET，如果前端能传 userId，
 * 就等于开放了「按 id 读别人的知识图谱」的越权入口。
 */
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

    private Long getCurrentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        UserPrincipal principal = (UserPrincipal) auth.getPrincipal();
        return principal.getUserId();
    }
}
