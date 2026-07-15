package com.pkq.knowledgegraph.model.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class CreateNoteRequest {

    @NotBlank(message = "标题不能为空")
    @Size(max = 256, message = "标题最长 256 个字符")
    private String title;

    @NotBlank(message = "内容不能为空")
    private String content;

    private String sourceUrl;     // 可选，原文链接
}