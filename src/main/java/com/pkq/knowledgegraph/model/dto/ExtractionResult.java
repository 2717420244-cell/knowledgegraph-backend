package com.pkq.knowledgegraph.model.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 大模型一次抽取的完整结果。
 * JSON 形如：{"nodes":[...], "edges":[...]}
 */
@Data
public class ExtractionResult {

    private List<GraphNode> nodes = new ArrayList<>();

    private List<GraphEdge> edges = new ArrayList<>();
}