package com.pkq.knowledgegraph.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一条消息：user 存问题，ai 存答案 + 依据快照 + 耗时。
 *
 * 一问答两行，AI 那行同时充当「查询日志」：命中实体、引用笔记、耗时都在 sources_json 与 latency_ms 里。
 */
@Data
@TableName("message")
public class Message {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long conversationId;

    private Long userId;

    /** user / ai。列名用 msg_role，因为 ROLE 在 MySQL 8 是保留字 */
    @TableField("msg_role")
    private String role;

    private String content;

    /** AI 消息的依据快照 JSON：{paths, sources, hitEntities, hasEvidence} */
    private String sourcesJson;

    private Boolean hasEvidence;

    private Integer latencyMs;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
