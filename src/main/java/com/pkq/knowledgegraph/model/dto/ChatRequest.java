package com.pkq.knowledgegraph.model.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

@Data
public class ChatRequest {

    @NotBlank(message = "问题不能为空")
    private String question;

    /**
     * 落在哪个会话。空 = 新建一个会话（标题取问题前 20 字）。
     * 前端「新对话」第一次提问时就不传，拿到响应里的 conversationId 后再传。
     */
    private Long conversationId;
}