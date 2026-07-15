package com.pkq.knowledgegraph.model.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class UpdateNoteRequest {

    @Size(max = 256, message = "标题最长 256 个字符")
    private String title;

    private String content;
}