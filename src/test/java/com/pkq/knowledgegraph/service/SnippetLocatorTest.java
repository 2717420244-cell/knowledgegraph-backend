package com.pkq.knowledgegraph.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 轻量句级溯源的纯逻辑单测（不依赖 Spring 容器与外部服务）。
 */
class SnippetLocatorTest {

    @Test
    void 应定位到包含实体的句子并给出正文偏移() {
        String content = "开头。RAG 是检索增强生成技术。";

        List<SnippetLocator.Snippet> hits = SnippetLocator.locate(content, List.of("RAG"), 2);

        assertEquals(1, hits.size(), "只应有第一句命中");
        SnippetLocator.Snippet top = hits.get(0);
        assertEquals("RAG 是检索增强生成技术。", top.text());
        assertEquals(3, top.start(), "偏移应指向正文起点而非行首标记");
        assertEquals(List.of("RAG"), top.matchedEntities());
    }

    @Test
    void 正文没有实体时应返回空列表() {
        assertTrue(SnippetLocator.locate("这是一段与图谱无关的话。", List.of("RAG"), 2).isEmpty());
        assertTrue(SnippetLocator.locate("", List.of("RAG"), 2).isEmpty());
        assertTrue(SnippetLocator.locate("有内容。", List.of(), 2).isEmpty());
        assertTrue(SnippetLocator.locate("有内容。", List.of("RAG"), 0).isEmpty());
    }

    @Test
    void 多句命中时应按命中实体数排序() {
        String content = """
                第一句：RAG 依赖向量检索。
                第二句：RAG 依赖向量检索和 Embedding 模型。
                """;

        List<SnippetLocator.Snippet> hits =
                SnippetLocator.locate(content, List.of("RAG", "向量检索", "Embedding"), 2);

        assertEquals(2, hits.size());
        assertEquals(3, hits.get(0).matchedEntities().size(),
                "命中实体更多的句子应排在前面，实际：" + hits.get(0).text());
        assertTrue(hits.get(0).text().contains("Embedding"));
    }

    @Test
    void 长句应截断到两百字并补省略号() {
        String longSentence = "向量检索" + "很".repeat(300) + "。";

        List<SnippetLocator.Snippet> hits = SnippetLocator.locate(longSentence, List.of("向量检索"), 1);

        assertEquals(1, hits.size());
        String text = hits.get(0).text();
        assertEquals(SnippetLocator.MAX_SNIPPET_LEN + 1, text.length(), "200 字 + 一个省略号");
        assertTrue(text.endsWith("…"));
    }

    @Test
    void 代码块内的实体不应被当作证据() {
        String content = """
                ```java
                // RAG 的伪代码示例
                ```
                正文只讲工程实践。
                """;

        assertTrue(SnippetLocator.locate(content, List.of("RAG"), 2).isEmpty(),
                "代码块里的字样不是可引用证据");
    }

    @Test
    void 标题行与列表标记应被跳过但保留正文偏移() {
        String content = """
                # RAG 笔记

                - RAG 有两种检索方式。
                """;

        List<SnippetLocator.Snippet> hits = SnippetLocator.locate(content, List.of("RAG"), 2);

        assertEquals(1, hits.size(), "标题行不算证据");
        SnippetLocator.Snippet top = hits.get(0);
        assertEquals("RAG 有两种检索方式。", top.text(), "行首的 '- ' 应被去掉");
        assertEquals(content.indexOf("RAG 有两种检索方式"), top.start());
    }
}
