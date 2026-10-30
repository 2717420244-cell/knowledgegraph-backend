package com.pkq.knowledgegraph.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("note")
public class Note {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;           // 属于哪个用户

    private String title;          // 标题

    private String content;        // Markdown 原文

    private String fileType;       // markdown / pdf

    private String status;         // draft / parsing / parsed / archived

    private String sourceUrl;      // 原文链接

    @TableLogic
    private Integer deleted;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}