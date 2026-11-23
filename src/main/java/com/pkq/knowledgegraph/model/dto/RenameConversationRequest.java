package com.pkq.knowledgegraph.model.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 重命名会话。
 *
 * <p>标题长度与表字段 VARCHAR(128) 对齐，超长在这里就挡掉，
 * 不等到 MySQL 报 Data too long。
 */
@Data
public class RenameConversationRequest {

    @NotBlank(message = "标题不能为空")
    @Size(max = 128, message = "标题最多 128 个字")
    private String title;
}
