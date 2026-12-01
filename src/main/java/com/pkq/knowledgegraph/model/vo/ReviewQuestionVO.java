package com.pkq.knowledgegraph.model.vo;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

/**
 * 一道复习题（不含答案）。
 *
 * <p>刻意不返回 correctKey / 解释：答案在提交后由 {@code POST /api/review/answer} 返回。
 * 前端拿不到答案，就没有「先看答案再答题」这条路。
 */
@Data
public class ReviewQuestionVO {

    /** 题目指纹 */
    private String key;

    /** RELATION / DIRECTION / MULTIHOP */
    private String type;

    /** 题意：关系类型 / 方向 / 多跳中间节点 */
    private String focus;

    /** HARD / NORMAL / EASY —— 干扰项越近邻越难 */
    private String difficulty;

    private String prompt;

    private List<Option> options;

    /**
     * 题目凭据（AES/GCM 密文）。
     *
     * <p>作答时原样带回，服务端解密后才知道这道题考的是哪条边。
     * 之所以不直接返回「主语/关系/宾语/中间节点」：多跳题的中间节点就是答案，
     * 关系类型题的关系类型就是答案——明文发出去等于把答案发给客户端。
     */
    private String token;

    @Data
    @AllArgsConstructor
    public static class Option {
        private String key;
        private String text;
    }
}
