package com.pkq.knowledgegraph.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一条人工纠错登记（对应表 graph_correction）。
 *
 * <p>为什么需要这张表：图谱上的删除/改类型/合并只改了 Neo4j 的现状，
 * 而重新解析会把大模型的抽取结果无条件 MERGE 回去 —— 用户删掉的边会「复活」，
 * 改过的类型会新旧并存（缺陷 F-10）。Neo4j 里的现状本身挡不住 MERGE：
 * 节点被 DETACH DELETE 之后，MERGE {name, ownerId} 会把它原样建回来。
 *
 * <p>所以每次人工纠错都在 MySQL 里留一条「用户表达过的意图」，
 * 重新解析写图之前先用它过滤抽取结果（见 CorrectionFilter）：
 * 删过的不再写入、合并过的重定向到目标名。
 *
 * <p>kind 三种取值对应的字段用法：
 * <ul>
 *   <li>EDGE_DELETE：source/relation/target 三要素定位被删（或被改掉旧类型）的边</li>
 *   <li>NODE_DELETE：source = 被删实体名</li>
 *   <li>NODE_MERGE：source = 被合并实体名，mergedInto = 合并目标名</li>
 * </ul>
 */
@Data
@TableName("graph_correction")
public class GraphCorrection {

    /** 删边 / 改类型（改类型 = 删掉旧类型那条边，复活机制就是旧三要素被 MERGE 回来） */
    public static final String KIND_EDGE_DELETE = "EDGE_DELETE";

    /** 删实体节点 */
    public static final String KIND_NODE_DELETE = "NODE_DELETE";

    /** 合并实体：source 合并到 mergedInto */
    public static final String KIND_NODE_MERGE = "NODE_MERGE";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    /** EDGE_DELETE / NODE_DELETE / NODE_MERGE */
    private String kind;

    /** 边三要素之一 / 被删实体名 / 被合并实体名 */
    private String source;

    /** 仅 EDGE_DELETE 使用 */
    private String relation;

    /** 仅 EDGE_DELETE 使用 */
    private String target;

    /** 仅 NODE_MERGE 使用：合并目标实体名 */
    private String mergedInto;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
