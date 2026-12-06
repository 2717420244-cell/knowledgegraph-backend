package com.pkq.knowledgegraph.service;

/**
 * 依据强度判定（F-12）。
 *
 * <p>修复前的判定是「图谱有链路 或 向量过阈值 → 有依据」：只要问题里随便一个词
 * 撞上图谱里的真实概念（「红烧肉收汁的温度」撞上「温度」、「家庭装修的成本核算」
 * 撞上「成本核算」），就会拿到十几条货真价实但与问题主题无关的链路，
 * 前端于是显示「有依据」+ 引用来源框 —— 依据是真的，相关性是假的。</p>
 *
 * <p>图谱链路和向量相似度是两条<b>独立</b>的通路：链路证明「图里有这条边」，
 * 向量分数证明「笔记原文和问题在语义上接近」。真问题的两条通路会互相印证
 * （问 LoRA，链路从 LoRA 出发、原文片段也谈 LoRA）；蹭词假问题只有链路一条腿
 * （链路从「温度」出发，但没有任何原文片段真的在谈红烧肉的温度）。
 * 所以强依据 = 两条通路都达标，只有一条达标 = 弱依据。</p>
 *
 * <p>阈值 0.55 来自 10 题双向标定（5 道嵌真实概念词的无关问题 + 5 道真题）：
 * 假问题带链路的向量最高分 ≤0.518，真题 ≥0.59（唯一例外 vLLM 0.481），
 * 0.55 落在两段之间的空隙里。误伤的代价是「真题被标弱依据」（仍正常作答，
 * 只是前端如实降级标识），漏放的代价是「假依据冒充真依据」，后者严重得多。</p>
 *
 * <p>纯函数：不查库、不调模型，输入两个通路的原始信号，输出三档之一。
 * 弱依据<b>不是</b>拒答 —— 实测 LLM 面对弱依据材料时会自己声明「笔记内容与问题无关」，
 * 回答质量并不差，差的是系统此前把 hasEvidence=true 这个信号给错了。</p>
 */
public final class EvidenceGate {

    /** 强依据档位：图谱链路与向量语义互相印证 */
    public static final String STRONG = "STRONG";

    /** 弱依据档位：只有一条通路达标，材料可能与问题主题无关，前端降级标识 */
    public static final String WEAK = "WEAK";

    /** 无依据档位：两条通路都没材料，维持原拒答行为 */
    public static final String NONE = "NONE";

    /**
     * 向量语义「达标」分数线。标定数据：带链路的假问题最高 0.518（烤箱发酵面团），
     * 真题最低 0.59（RAG），0.55 取两段之间。
     */
    static final double VECTOR_STRONG_SCORE = 0.55;

    private EvidenceGate() {
    }

    /**
     * 判定依据强度。
     *
     * @param hasGraphChains   图谱是否检索到关系链路（PathScorer 排序后的 chains 非空）
     * @param hasVectorChunks  向量通路是否有过闸片段（分数≥0.45 且与问题有词面重合）
     * @param vectorTopScore   向量召回的原始最高分（未过滤，与 ChatResponse.vectorTopScore 同值）
     * @return {@link #STRONG} / {@link #WEAK} / {@link #NONE}
     */
    public static String level(boolean hasGraphChains, boolean hasVectorChunks, double vectorTopScore) {
        if (!hasGraphChains && !hasVectorChunks) {
            return NONE;
        }
        if (hasGraphChains && vectorTopScore >= VECTOR_STRONG_SCORE) {
            return STRONG;
        }
        return WEAK;
    }
}
