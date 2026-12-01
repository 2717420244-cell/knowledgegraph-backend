package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 按概念聚合的复习成绩（数据库投影，不对外返回）。
 */
@Data
public class ReviewFocusStat {

    private String focus;

    private Integer total;

    private Integer rightCount;

    private LocalDateTime lastAt;
}
