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
     * 本次回答是否有依据（图谱关系路径，或语义召回的相似度超过阈值）。
     * false = 两条通路都没找到可用材料，答案是不经 LLM 的固定话术，
     * 前端据此隐藏「命中实体 / 引用来源」区，避免"看起来有溯源、其实是模型自由发挥"。
     */
    @JsonProperty("hasEvidence")
    private boolean hasEvidence = true;

    /**
     * 本次问答是否用上了同一会话的历史轮次。
     * true 时前端在答案上方显示「结合上文」，让用户知道这个回答参考了前面的对话，
     * 而不是只靠本轮检索到的图谱依据。
     */
    private boolean usedHistory = false;

    /**
     * 本次问答落在哪个会话。
     * 新会话由后端创建后通过这里回传，前端据此把「新对话」标记为已有会话。
     */
    private Long conversationId;

    /**
     * 向量语义召回命中的片段数（0 表示这条通路没参与）。
     *
     * <p>之所以要单独回传：图谱靠实体名精确匹配，问「RAG」而图里存的是「检索增强生成」时
     * 图谱召不回，只有语义召回能兜住。把数量暴露出来，用户和评测都能看见
     * 「这条答案是靠图谱答的，还是靠语义兜的」。</p>
     */
    private int vectorHitCount;

    /** 语义召回的最高相似度，用于解释为什么判定为「有依据」或「无依据」 */
    private double vectorTopScore;

    /**
     * 依据强度（F-12）：STRONG / WEAK / NONE，由 {@code EvidenceGate} 判定。
     *
     * <p>hasEvidence 只回答「有没有材料」，不回答「材料跟问题搭不搭界」：
     * 问「红烧肉收汁的温度」也会撞上图谱里的「温度」拿到十几条真链路。
     * WEAK = 图谱链路与向量语义没有互相印证（链路是真的但主题可能无关，
     * 或只有词面重合的片段）。前端据此把溯源区降级为「弱依据」样式 ——
     * 依据如实展示，但不冒充强证据。NONE 与 hasEvidence=false 等价（拒答或依据上文）。</p>
     */
    private String evidenceLevel = "NONE";
}