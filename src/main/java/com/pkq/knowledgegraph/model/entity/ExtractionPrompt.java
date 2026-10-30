package com.pkq.knowledgegraph.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 用户自定义的抽取 Prompt。
 *
 * 一个用户最多一行；没有这行就说明用户在用内置默认 Prompt。
 * 之所以存库而不是存配置文件：改 Prompt 是运行期行为，改完立刻生效，
 * 不该因为「改配置要重启服务」而把调 Prompt 这件事挡在答辩演示之外。
 */
@Data
@TableName("extraction_prompt")
public class ExtractionPrompt {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    /** 完整的 system prompt 文本 */
    private String content;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
