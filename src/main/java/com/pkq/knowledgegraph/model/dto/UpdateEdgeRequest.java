package com.pkq.knowledgegraph.model.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 修改一条关系的类型。
 *
 * <p>用 (起点, 旧类型, 终点) 三要素定位一条边 —— 抽取时是 MERGE 写入，
 * 同向同类型只会有一条，所以三要素在本系统里是唯一的。
 */
@Data
public class UpdateEdgeRequest {

    @NotBlank(message = "起点实体不能为空")
    private String source;

    @NotBlank(message = "原关系类型不能为空")
    private String relation;

    @NotBlank(message = "终点实体不能为空")
    private String target;

    @NotBlank(message = "新关系类型不能为空")
    private String newRelation;
}
