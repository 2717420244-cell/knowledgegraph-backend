package com.pkq.knowledgegraph.model.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 把重复实体合并成一个。
 *
 * <p>from 会被删掉，它的关系与「出自笔记」都重连到 to 上；
 * to 保留自己的标签与名字（名字是用户在图上认得的那个）。
 */
@Data
public class MergeNodeRequest {

    @NotBlank(message = "被合并的实体不能为空")
    private String from;

    @NotBlank(message = "合并目标实体不能为空")
    private String to;
}
