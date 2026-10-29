package com.pkq.knowledgegraph.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * 轻量句级溯源：把实体名在笔记正文里做字符串定位，返回包含实体的句子片段。
 *
 * <p>这是「分块 + 向量检索」的轻量替代——没有 Chunk 表、没有 embedding，
 * 但足以回答「这条答案出自哪篇笔记的哪句话」，为溯源准确率指标提供可判定的依据。
 *
 * <p>纯函数、无 Spring 依赖，便于单测。
 */
public final class SnippetLocator {

    /** 单段最长字数，超出即截断（避免一段吃掉整篇） */
    static final int MAX_SNIPPET_LEN = 200;

    /** 句末标点：遇到即断句，标点保留在句子里 */
    private static final String SENTENCE_BREAKS = "。！？!?；;";

    /** 换行也断句，但换行符本身不进片段 */
    private static final String LINE_BREAKS = "\n\r";

    /** 行首 Markdown 标记，定位时跳过 */
    private static final String MD_MARKERS = "#>-*+ \t";

    private static final String FENCE = "```";

    private static final String ELLIPSIS = "…";

    private SnippetLocator() {
    }

    /**
     * 一段命中原文。
     *
     * @param text            片段文本（可能被截断，末尾带 …）
     * @param start           片段在原文中的起始偏移
     * @param matchedEntities 这段里实际出现的实体名
     */
    public record Snippet(String text, int start, List<String> matchedEntities) {
    }

    /**
     * 在正文里定位与实体相关的句子。
     *
     * @param content  笔记正文（Markdown）
     * @param entities 这篇笔记关联的实体名
     * @param limit    最多返回几段
     * @return 按「命中实体数降序、句长升序」排序后的片段；无命中返回空列表
     */
    public static List<Snippet> locate(String content, Collection<String> entities, int limit) {
        if (content == null || content.isBlank() || entities == null || limit <= 0) {
            return List.of();
        }

        // 长实体优先，避免「检索」把「向量检索」的位置吃掉
        List<String> names = entities.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();
        if (names.isEmpty()) {
            return List.of();
        }

        List<Integer> fences = fencePositions(content);
        List<Snippet> hits = new ArrayList<>();

        for (int[] range : sentences(content)) {
            if (range[1] <= range[0] || insideFence(fences, range[0]) || isHeading(content, range[0], range[1])) {
                continue;
            }
            int offset = skipMarkdownPrefix(content, range[0], range[1]);
            String text = content.substring(offset, range[1]).trim();
            if (text.isEmpty()) {
                continue;
            }

            List<String> matched = new ArrayList<>();
            for (String name : names) {
                if (text.contains(name) && !matched.contains(name)) {
                    matched.add(name);
                }
            }
            if (matched.isEmpty()) {
                continue;
            }
            hits.add(new Snippet(truncate(text), offset, matched));
        }

        hits.sort(Comparator.comparingInt((Snippet s) -> -s.matchedEntities().size())
                .thenComparingInt(s -> s.text().length()));
        return hits.size() <= limit ? hits : new ArrayList<>(hits.subList(0, limit));
    }

    /** 按句末标点与换行切句，返回 [start, end) 区间 */
    private static List<int[]> sentences(String content) {
        List<int[]> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            if (SENTENCE_BREAKS.indexOf(c) >= 0) {
                out.add(new int[]{start, i + 1});
                start = i + 1;
            } else if (LINE_BREAKS.indexOf(c) >= 0) {
                if (i > start) {
                    out.add(new int[]{start, i});
                }
                start = i + 1;
            }
        }
        if (start < content.length()) {
            out.add(new int[]{start, content.length()});
        }
        return out;
    }

    /** 所有 ``` 围栏的位置，用于判定某偏移是否落在代码块内 */
    private static List<Integer> fencePositions(String content) {
        List<Integer> positions = new ArrayList<>();
        for (int i = content.indexOf(FENCE); i >= 0; i = content.indexOf(FENCE, i + FENCE.length())) {
            positions.add(i);
        }
        return positions;
    }

    /** 落在代码块内（其前面未闭合的 ``` 数为奇数） */
    private static boolean insideFence(List<Integer> fences, int pos) {
        int before = 0;
        for (int p : fences) {
            if (p <= pos) {
                before++;
            }
        }
        return before % 2 == 1;
    }

    /** 标题行（# 开头）只是目录，不是证据，跳过 */
    private static boolean isHeading(String content, int start, int end) {
        int i = start;
        while (i < end && (content.charAt(i) == ' ' || content.charAt(i) == '\t')) {
            i++;
        }
        return i < end && content.charAt(i) == '#';
    }

    /** 跳过行首的 Markdown 标记与空白，返回正文起点 */
    private static int skipMarkdownPrefix(String content, int start, int end) {
        int i = start;
        while (i < end && MD_MARKERS.indexOf(content.charAt(i)) >= 0) {
            i++;
        }
        return i;
    }

    private static String truncate(String text) {
        return text.length() <= MAX_SNIPPET_LEN ? text : text.substring(0, MAX_SNIPPET_LEN) + ELLIPSIS;
    }
}
