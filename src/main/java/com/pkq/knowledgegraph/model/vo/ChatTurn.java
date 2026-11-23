package com.pkq.knowledgegraph.model.vo;

/**
 * 一轮对话（一问一答），只用于把上文喂给模型。
 *
 * <p>和 {@link ChatHistoryVO} 的区别：那个是给前端展示的完整记录（带链路、来源、耗时），
 * 这个只保留「问」和「答」两段文字，避免把几百行依据快照塞进 Prompt。
 *
 * @param question 用户当时问的
 * @param answer   系统当时答的
 */
public record ChatTurn(String question, String answer) {
}
