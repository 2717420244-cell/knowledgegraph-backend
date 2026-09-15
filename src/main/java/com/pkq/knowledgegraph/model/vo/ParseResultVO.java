package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

/**
 * 解析结果，告诉前端这次抽了多少东西。
 */
@Data
public class ParseResultVO {

    private Long noteId;

    /** 写入图谱的实体数 */
    private int nodeCount;

    /** 写入图谱的关系数 */
    private int edgeCount;

    public static ParseResultVO of(Long noteId, int nodeCount, int edgeCount) {
        ParseResultVO vo = new ParseResultVO();
        vo.setNoteId(noteId);
        vo.setNodeCount(nodeCount);
        vo.setEdgeCount(edgeCount);
        return vo;
    }
}