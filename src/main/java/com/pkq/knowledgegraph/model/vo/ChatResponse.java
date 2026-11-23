package com.pkq.knowledgegraph.model.vo;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
public class ChatResponse {

    /** LLM 生成的答案 */
    private String answer;

    /** 本次问答用到的图谱关系路径（拍平成边，前端表格展示用） */
    private List<RelationPath> paths = new ArrayList<>();

    /**
     * 本次问答用到的完整链路（边按顺序串起来）。
     * 与 paths 是同一批数据的两种视角：paths 便于列表展示，chains 保留顺序供模型推导。
     */
    private List<GraphPath> chains = new ArrayList<>();

    /** 引用来源（笔记） */
    private List<SourceRef> sources = new ArrayList<>();

    /** 从问题里识别出的入口实体 */
    private List<String> hitEntities = new ArrayList<>();

    /**
     * 本次回答是否有图谱依据。
     * false = 图谱里一条相关关系/笔记都没检索到，答案是不经 LLM 的固定话术，
     * 前端据此隐藏「命中实体 / 引用来源」区，避免"看起来有溯源、其实是模型自由发挥"。
     */
    @JsonProperty("hasEvidence")
    private boolean hasEvidence = true;

    /**
     * 本次问答落在哪个会话。
     * 新会话由后端创建后通过这里回传，前端据此把「新对话」标记为已有会话。
     */
    private Long conversationId;
}