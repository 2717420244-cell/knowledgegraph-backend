package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

import java.util.List;

/**
 * 答案的引用来源：这条答案出自哪篇笔记、涉及哪些实体。
 */
@Data
public class SourceRef {

    private Long noteId;

    private String noteTitle;

    /** 这篇笔记里跟本次问答相关的实体 */
    private List<String> relatedEntities = new java.util.ArrayList<>();
}