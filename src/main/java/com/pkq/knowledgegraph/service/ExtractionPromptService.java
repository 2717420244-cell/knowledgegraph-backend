package com.pkq.knowledgegraph.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.pkq.knowledgegraph.exception.BusinessException;
import com.pkq.knowledgegraph.mapper.ExtractionPromptMapper;
import com.pkq.knowledgegraph.model.entity.ExtractionPrompt;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 抽取 Prompt 的读写。
 *
 * 默认 Prompt 写在代码里、用户可以覆盖一份存库：默认值随版本走，
 * 想改用法只需在设置页改文本，不用重新打包。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ExtractionPromptService {

    public static final int MIN_LENGTH = 20;
    public static final int MAX_LENGTH = 4000;

    /**
     * 内置默认抽取 Prompt。
     *
     * 改动这里等于改变所有没自定义 Prompt 的用户的抽取行为，
     * 所以注释保留每条约束的来历（尤其是「不要输出 Document」，
     * 那是为了让笔记本身不被误当成知识点写进图谱）。
     */
    public static final String DEFAULT_PROMPT = """
            你是一个知识图谱抽取专家，专注于人工智能、大语言模型、RAG、向量检索、Embedding 等技术领域。

            请从用户给出的笔记文本中抽取知识实体和实体间的关系，只输出 JSON，不要输出任何解释性文字。

            输出格式必须严格如下：
            {
              "nodes": [
                {"name": "RAG", "type": "Concept", "description": "检索增强生成，结合检索与生成的技术范式"}
              ],
              "edges": [
                {"source": "RAG", "target": "向量检索", "relation": "DEPENDS_ON"}
              ]
            }

            约束条件：
            1. type 只能是 Concept、Person、Event 之一，绝大多数情况用 Concept。
               （不要输出 Document —— 笔记本身由系统维护，不是知识点。）
            2. relation 只能是 DEPENDS_ON、RELATED_TO、IS_A、USED_IN、CREATED_BY 之一。
               方向按「source -[relation]-> target 读作一句话」来选，不确定时用 RELATED_TO：
               - DEPENDS_ON：A 的运行需要 B。例：RAG -[DEPENDS_ON]-> 向量检索
               - IS_A：A 是 B 的一种/子类。例：LoRA -[IS_A]-> 参数高效微调
               - USED_IN：A 这个技术/组件被用在 B 这个系统或场景里（A 是零件，B 是整体）。例：重排 -[USED_IN]-> RAG
               - CREATED_BY：A 由 B 提出/创建，B 通常是人物或机构。例：Transformer -[CREATED_BY]-> Ashish Vaswani
               - RELATED_TO：泛关联兜底，仅当上面四种都不贴切时使用
            3. 实体名要简洁规范，2 到 10 个字，不要带解释性后缀。
            4. 只抽取文本中明确提到的内容，严禁脑补文本中不存在的知识。
            5. 抽取 5 到 15 个实体、5 到 20 条关系。
            6. edges 中的 source 和 target 必须出现在 nodes 的 name 中，不能凭空出现。
            7. 如果文本与 AI、大模型、RAG、向量检索等技术无关，仍然按上述规则抽取，不要拒绝回答。
            """;

    private final ExtractionPromptMapper extractionPromptMapper;

    /** 该用户当前生效的 Prompt：存过就用存的那份，没存过就用默认 */
    public String currentPrompt(Long userId) {
        ExtractionPrompt row = findRow(userId);
        if (row == null || row.getContent() == null || row.getContent().isBlank()) {
            return DEFAULT_PROMPT;
        }
        return row.getContent();
    }

    /** 用户是否自定义过 Prompt */
    public boolean isCustomized(Long userId) {
        ExtractionPrompt row = findRow(userId);
        return row != null && row.getContent() != null && !row.getContent().isBlank();
    }

    /** 自定义 Prompt 的最后修改时间；没自定义过返回 null */
    public java.time.LocalDateTime updatedAt(Long userId) {
        ExtractionPrompt row = findRow(userId);
        return row == null ? null : row.getUpdatedAt();
    }

    /**
     * 保存自定义 Prompt（一个用户一行，有则更新、无则插入）。
     * 长度下限是 20：太短的 Prompt 基本等于没写约束，容易抽出乱七八糟的实体，
     * 与其让它悄悄生效，不如直接拒绝并告诉用户哪里不对。
     */
    public void save(Long userId, String content) {
        if (content == null || content.isBlank()) {
            throw new BusinessException(400, "Prompt 不能为空；想恢复内置版本请点「恢复默认」");
        }
        String text = content.trim();
        if (text.length() < MIN_LENGTH) {
            throw new BusinessException(400, "Prompt 太短了（至少 " + MIN_LENGTH + " 个字符），"
                    + "请保留输出格式与约束条件，否则抽取结果会不可控");
        }
        if (text.length() > MAX_LENGTH) {
            throw new BusinessException(400, "Prompt 太长了（最多 " + MAX_LENGTH + " 个字符）");
        }

        ExtractionPrompt row = findRow(userId);
        if (row == null) {
            row = new ExtractionPrompt();
            row.setUserId(userId);
            row.setContent(text);
            extractionPromptMapper.insert(row);
        } else {
            row.setContent(text);
            extractionPromptMapper.updateById(row);
        }
        log.info("用户 {} 更新了抽取 Prompt，长度 {}", userId, text.length());
    }

    /** 恢复默认：删掉自定义的那一行，之后 currentPrompt 会重新返回内置版本 */
    public void reset(Long userId) {
        ExtractionPrompt row = findRow(userId);
        if (row != null) {
            extractionPromptMapper.deleteById(row.getId());
            log.info("用户 {} 恢复默认抽取 Prompt", userId);
        }
    }

    private ExtractionPrompt findRow(Long userId) {
        return extractionPromptMapper.selectOne(new LambdaQueryWrapper<ExtractionPrompt>()
                .eq(ExtractionPrompt::getUserId, userId)
                .last("LIMIT 1"));
    }
}
