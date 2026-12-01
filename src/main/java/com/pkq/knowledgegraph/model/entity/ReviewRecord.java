package com.pkq.knowledgegraph.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一次复习作答（对应表 review_record）。
 *
 * <p>这张表是「掌握度」的唯一数据来源：题面每次现生成、不落库，
 * 落库的只有「谁、在什么时候、对哪条关系、选了什么、对没过」。
 * 这样题库可以随图谱变化而重新生成，而历史成绩不会因为我改出题规则而失真。
 *
 * <p>{@code focus} 是掌握度的归属概念：关系题与方向题归属于主语（问的是「A 的关系」），
 * 多跳题归属于中间节点（问的是「中间那个是谁」）。聚合只按 focus 分组，
 * 否则同一道题会同时拉高 A 和 B 的分数，掌握度会虚高。
 */
@Data
@TableName("review_record")
public class ReviewRecord {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    /** 题目指纹：type|subject|relation|object|mid，用于近期去重 */
    private String questionKey;

    /** RELATION / DIRECTION / MULTIHOP */
    private String questionType;

    /** 掌握度归属的概念 */
    private String focus;

    private String subject;

    private String relation;

    private String object;

    /** 多跳题的中间节点，其它题型为空 */
    private String mid;

    /** 用户选中的选项 key */
    private String chosen;

    private Boolean correct;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
