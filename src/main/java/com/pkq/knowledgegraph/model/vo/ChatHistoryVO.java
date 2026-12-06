package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 历史记录里的一问一答。
 *
 * 字段与 ChatResponse 对齐，前端拿到后可以直接塞回消息数组，
 * 不用为「新问答」和「历史问答」写两套渲染逻辑。
 */
@Data
public class ChatHistoryVO {

    /** AI 那条消息的 id，前端用作 key */
    private Long id;

    private String question;

    private String answer;

    private List<RelationPath> paths = new ArrayList<>();

    /** 完整链路（旧数据没有这个字段，前端按 paths 兜底显示） */
    private List<GraphPath> chains = new ArrayList<>();

    private List<SourceRef> sources = new ArrayList<>();

    private List<String> hitEntities = new ArrayList<>();

    private boolean hasEvidence = true;

    /** 依据强度（F-12）：STRONG / WEAK / NONE；旧数据为 null，前端按 hasEvidence 兜底 */
    private String evidenceLevel;

    /** 本次问答耗时（毫秒），即查询日志里的耗时 */
    private Integer latencyMs;

    private LocalDateTime createdAt;
}
