package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 会话列表里的一项。
 *
 * <p>只带列表需要的字段，消息内容走详情接口，
 * 否则一次拉 50 个会话会把每个会话的全文都带回来。
 */
@Data
public class ConversationVO {

    private Long id;

    /** 会话标题，创建时取第一个问题的前 20 字，之后可改 */
    private String title;

    /** 最近活跃时间，列表按它倒序 */
    private LocalDateTime updatedAt;

    /** 该会话里的消息条数（一问一答算两条），列表里显示「N 条」 */
    private long messageCount;
}
