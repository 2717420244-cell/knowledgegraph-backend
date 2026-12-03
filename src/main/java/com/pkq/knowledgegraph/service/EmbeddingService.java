package com.pkq.knowledgegraph.service;

import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.bgesmallzhv15.BgeSmallZhV15EmbeddingModel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 本地中文向量模型。
 *
 * <p>选 bge-small-zh-v15 而不是开题里写的 BGE-M3，原因只有一条：M3 是 2GB 级别的模型，
 * 需要单独的推理服务；而这个依赖把 512 维的 ONNX 模型和分词器直接打在 jar 里
 * （52 MB），启动即可用、不联网、不需要 GPU。代价是维度低、长文本表达弱 ——
 * 但本项目的检索单元是 300 字左右的笔记片段，正好落在它的舒适区。</p>
 *
 * <p>首次调用会触发 ONNX 模型加载与线程池创建（约 1—2 秒），之后单条 10—25 ms。</p>
 */
@Slf4j
@Service
public class EmbeddingService {

    /** bge 的输入上限是 512 token，中文约等于 512 字，超出部分截断 */
    private static final int MAX_INPUT_CHARS = 512;

    private final EmbeddingModel model = new BgeSmallZhV15EmbeddingModel();

    /**
     * 把文本编码成单位向量。
     * 归一化放在这里做，检索时才能直接点积当余弦用 —— 省掉每次检索的两次开方。
     *
     * <p>bge-zh-v1.5 官方建议查询侧加「为这个句子生成表示以用于检索相关文章：」前缀。
     * 在本语料上试过：24 条标注问题里 12 条相关的最高分从 0.493—0.780 降到 0.468—0.704，
     * 库外最高分 0.691→0.636，**两侧分界没变好，vLLM 那条还从命中正确笔记变成命中错笔记**，
     * 所以不用前缀。原因大概是查询都很短、且与片段同域，指令没有带来额外区分度。</p>
     */
    public float[] embed(String text) {
        String input = text == null ? "" : text.trim();
        if (input.isEmpty()) {
            return new float[dimension()];
        }
        if (input.length() > MAX_INPUT_CHARS) {
            input = input.substring(0, MAX_INPUT_CHARS);
        }
        float[] vector = model.embed(input).content().vector();
        normalize(vector);
        return vector;
    }

    public int dimension() {
        return model.dimension();
    }

    /** 两个单位向量的余弦相似度 = 点积 */
    public static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) {
            return 0d;
        }
        double sum = 0d;
        for (int i = 0; i < a.length; i++) {
            sum += (double) a[i] * b[i];
        }
        return sum;
    }

    private static void normalize(float[] vector) {
        double norm = 0d;
        for (float v : vector) {
            norm += (double) v * v;
        }
        if (norm <= 1e-12) {
            return;
        }
        float factor = (float) (1d / Math.sqrt(norm));
        for (int i = 0; i < vector.length; i++) {
            vector[i] *= factor;
        }
    }
}
