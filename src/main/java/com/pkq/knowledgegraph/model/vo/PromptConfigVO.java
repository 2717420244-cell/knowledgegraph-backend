package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 抽取 Prompt 设置页的返回体。
 *
 * defaultContent 一并返回，是为了让设置页能「查看默认值 / 复制默认值」，
 * 否则用户改坏之后就不知道原来长什么样了。
 */
@Data
public class PromptConfigVO {

    /** 当前生效的 Prompt（可能是自定义的，也可能是默认的） */
    private String content;

    /** 内置默认 Prompt，用于对照与一键回填 */
    private String defaultContent;

    /** 是否在用自定义 Prompt */
    private boolean customized;

    /** 自定义 Prompt 的最后修改时间；用默认时为 null */
    private LocalDateTime updatedAt;
}
