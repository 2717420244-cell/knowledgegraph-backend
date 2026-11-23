package com.pkq.knowledgegraph.model.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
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

    /**
     * 可选：文件来源类型。手写新建不传（默认 markdown），文件导入时按扩展名传 markdown / text。
     * 只有这两种取值，其它值一律 400。
     */
    @Pattern(regexp = "markdown|text", message = "文件类型只能是 markdown 或 text")
    private String fileType;
}