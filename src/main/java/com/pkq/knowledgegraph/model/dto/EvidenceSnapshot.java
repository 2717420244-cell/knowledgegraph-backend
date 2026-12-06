package com.pkq.knowledgegraph.model.dto;

import com.pkq.knowledgegraph.model.vo.ChatResponse;
import com.pkq.knowledgegraph.model.vo.GraphPath;
import com.pkq.knowledgegraph.model.vo.RelationPath;
import com.pkq.knowledgegraph.model.vo.SourceRef;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 一次回答的依据快照，序列化后存进 message.sources_json。
 *
 * 为什么要存快照而不是只存 answer：历史记录里的「命中实体 / 引用笔记 / 原文片段」
 * 是那一刻的检索结果，事后图谱变了不应该篡改历史；顺带也免了回放时再查一遍 Neo4j。
 */
@Data
public class EvidenceSnapshot {

    private List<RelationPath> paths = new ArrayList<>();

    private List<GraphPath> chains = new ArrayList<>();

    private List<SourceRef> sources = new ArrayList<>();

    private List<String> hitEntities = new ArrayList<>();

    private boolean hasEvidence = true;

    /**
     * 依据强度（F-12）：STRONG / WEAK / NONE。
     * 旧快照没有这个字段，Jackson 反序列化后为 null，前端按 hasEvidence 兜底显示。
     */
    private String evidenceLevel;

    public static EvidenceSnapshot from(ChatResponse response) {
        EvidenceSnapshot snapshot = new EvidenceSnapshot();
        snapshot.setPaths(response.getPaths() == null ? new ArrayList<>() : response.getPaths());
        snapshot.setChains(response.getChains() == null ? new ArrayList<>() : response.getChains());
        snapshot.setSources(response.getSources() == null ? new ArrayList<>() : response.getSources());
        snapshot.setHitEntities(response.getHitEntities() == null ? new ArrayList<>() : response.getHitEntities());
        snapshot.setHasEvidence(response.isHasEvidence());
        snapshot.setEvidenceLevel(response.getEvidenceLevel());
        return snapshot;
    }
}
