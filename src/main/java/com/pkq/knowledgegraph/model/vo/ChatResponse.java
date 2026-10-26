package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
public class ChatResponse {

    /** LLM 生成的答案 */
    private String answer;

    /** 本次问答用到的图谱关系路径 */
    private List<RelationPath> paths = new ArrayList<>();

    /** 引用来源（笔记） */
    private List<SourceRef> sources = new ArrayList<>();

    /** 从问题里识别出的入口实体 */
    private List<String> hitEntities = new ArrayList<>();
}