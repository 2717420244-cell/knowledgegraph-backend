package com.pkq.knowledgegraph.controller;

import com.pkq.knowledgegraph.model.vo.Result;
import com.pkq.knowledgegraph.service.Neo4jGraphService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/graph")
@RequiredArgsConstructor
public class GraphController {

    private final Neo4jGraphService neo4jGraphService;

    /**
     * 查图谱节点，给前端 D3 可视化用。
     * GET /api/graph/nodes?limit=100
     */
    @GetMapping("/nodes")
    public Result<List<Map<String, Object>>> listNodes(
            @RequestParam(defaultValue = "100") int limit) {
        return Result.ok(neo4jGraphService.listAllNodes(limit));
    }
}