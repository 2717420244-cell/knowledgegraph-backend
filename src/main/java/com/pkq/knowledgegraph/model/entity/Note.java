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

    /**
     * 上次自动解析失败的原因；解析成功后清空。
     *
     * <p>不引入独立的 failed 状态：状态机仍是 draft → parsing → parsed，
     * 失败退回 draft 的同时留下原因，前端据此把「未解析」显示成「未解析 · 上次失败」。
     * 这样既不动已有的状态流转（与限流退避、409 互斥都不冲突），又不用让用户去翻日志。
     */
    private String parseError;

    /**
     * 正文的 MD5（32 位小写）。
     *
     * <p>只为一件事存在：判断「这份文件是不是已经导过一次」。
     * 用内容而不是标题，是因为用户改个文件名/标题再导一次，仍然是同一份笔记；
     * 反过来「读书笔记 01」这种标题在两篇不同内容上很常见，按标题判重会误杀。
     */
    private String contentHash;

    private String sourceUrl;      // 原文链接

    @TableLogic
    private Integer deleted;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}