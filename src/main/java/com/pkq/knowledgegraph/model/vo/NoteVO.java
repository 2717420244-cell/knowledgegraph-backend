package com.pkq.knowledgegraph.model.vo;

import com.pkq.knowledgegraph.model.entity.Note;
import lombok.Data;

import java.time.LocalDateTime;

@Data
public class NoteVO {

    private Long id;
    private String title;
    private String content;
    private String fileType;
    private String status;

    /**
     * 上次自动解析失败的原因，成功解析后为空。
     *
     * <p>失败仍退回 draft，前端据此把徽章显示成「未解析 · 上次失败」并给出原因，
     * 否则用户只能看到「一直未解析」，分不清是没轮到还是已经失败。
     */
    private String parseError;

    private String sourceUrl;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    /**
     * 是否在解析队列里排队（不入库，只在列表接口里按内存队列回填）。
     *
     * <p>状态只有 draft / parsing / parsed 三个，用户分不清「等着解析」和「压根没打算解析」。
     * 这个字段让列表能显示「排队中」，队列清空后自然变回 false。
     */
    private Boolean queued;

    /**
     * 本次导入是否命中了已存在的笔记（不入库，只在导入接口回填）。
     *
     * <p>命中时 {@link #getId()} 指向那篇已经存在的笔记，前端据此显示「已存在，跳过 N 篇」。
     * 不用 409 报错，是因为批量导入 12 个文件时，报错会让「9 个成功、3 个重复」变成一个
     * 需要用户逐条处理的错误列表；而重复本身并不是错误。
     */
    private Boolean duplicate;

    /**
     * Entity → VO。把 Note 转成前端需要的格式。
     * 隐藏了 userId 和 deleted——这两个字段不应该暴露给前端。
     */
    public static NoteVO from(Note note) {
        NoteVO vo = new NoteVO();
        vo.setId(note.getId());
        vo.setTitle(note.getTitle());
        vo.setContent(note.getContent());
        vo.setFileType(note.getFileType());
        vo.setStatus(note.getStatus());
        vo.setParseError(note.getParseError());
        vo.setSourceUrl(note.getSourceUrl());
        vo.setCreatedAt(note.getCreatedAt());
        vo.setUpdatedAt(note.getUpdatedAt());
        return vo;
    }
}