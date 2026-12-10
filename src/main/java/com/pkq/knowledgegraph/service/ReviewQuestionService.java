package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.vo.GraphTopology;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

/**
 * 从图谱结构「出题」：纯函数，不碰数据库、不调用大模型。
 *
 * <p>核心主张：<b>题目和答案都来自图里那条边，不来自模型的生成</b>。
 * 题面按结构套模板，选项由邻域关系提供，标准答案就是边的三元组本身，
 * 判分是选项比对。这样「考出来的缺口」才有证据——答错能一路回溯到 Neo4j 的那条边，
 * 再回溯到抽出它的笔记原文。如果换成「模型出题、模型判分」，
 * 整条证据链就断在模型身上，别人一问「你怎么知道标准答案对」就答不上来。
 *
 * <p>三道闸门（详见 {@link #filterEdges} 与 {@link #verifyBySource}）：
 * <ol>
 *   <li><b>结构闸门</b>：名字互相包含、同一对节点多种关系类型、双向边、
 *       自环——这些情况题目有歧义，一律不出。</li>
 *   <li><b>出处核验</b>：一对概念必须能在<b>同一篇</b>笔记正文里同时被找到，
 *       否则这条边很可能是抽取时把两段不相干的内容连起来的。</li>
 *   <li><b>抽样均衡</b>：一个概念一轮最多 2 题、RELATED_TO 不超过三成。
 *       不均衡的话，枢纽概念（Harness 度 30）会占满整轮，
 *       考完也不知道你整体掌握得怎么样。</li>
 * </ol>
 */
public final class ReviewQuestionService {

    /** 一个概念一轮最多出几题 */
    public static final int MAX_PER_CONCEPT = 2;

    /** RELATED_TO（「相关」）占整轮的上限：它是抽不出类型时的兜底，出多了就是在考兜底 */
    public static final double MAX_RELATED_TO_RATIO = 0.30;

    public static final String RELATED_TO = "RELATED_TO";

    /** 名字短于这个长度不参与（单字概念会被字面包含判据全杀掉，也会在正文里到处命中） */
    public static final int MIN_NAME_LENGTH = 2;

    /** 出处核验时，两个名字在正文里的最大间隔（归一化字符数） */
    private static final int PROXIMITY_WINDOW = 200;

    /** 每题最多 4 个选项 */
    private static final int MAX_OPTIONS = 4;

    /** 一条边最多核对几篇共享笔记 */
    private static final int MAX_DOCS_PER_EDGE = 3;

    private static final String KEY_SEP = "\u0001";

    /** 对外可见的题目指纹分隔符：内部用 \u0001，对外用 | 便于在数据库与日志里读 */
    private static final String KEY_JOIN = "|";

    public enum QuestionType {
        RELATION, DIRECTION, MULTIHOP, CLOZE
    }

    public enum Difficulty {
        HARD, NORMAL, EASY
    }

    public record Option(String key, String text) {
    }

    public record ReviewQuestion(
            String key,
            QuestionType type,
            String focus,
            Difficulty difficulty,
            String subject,
            String relation,
            String object,
            String mid,
            String prompt,
            List<Option> options,
            String correctKey) {
    }

    private static final Map<String, String> RELATION_LABELS;

    static {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("DEPENDS_ON", "依赖");
        labels.put("RELATED_TO", "相关");
        labels.put("IS_A", "属于（是一种）");
        labels.put("USED_IN", "用于");
        labels.put("CREATED_BY", "由…创建");
        RELATION_LABELS = Collections.unmodifiableMap(labels);
    }

    private ReviewQuestionService() {
    }

    public static String labelOf(String relation) {
        return RELATION_LABELS.getOrDefault(relation, relation);
    }

    /**
     * 把一条边说成一句人话（题面与选项都用它，不再把 IS_A / USED_IN 这类枚举名摆到卷面上）。
     *
     * <p>方向按边的方向读：{@code 「主语」需要「宾语」}。用「需要/用于/属于/由…提出」而不是
     * 「依赖/用于/属于/创建」，是因为前者更像教材里的说法——同一件事，换个动词就从「数据库字段」
     * 变成了「学科语言」。
     */
    static String claimOf(String relation, String subject, String object) {
        String s = "「" + subject + "」";
        String o = "「" + object + "」";
        return switch (relation) {
            case "DEPENDS_ON" -> s + "需要" + o;
            case "USED_IN" -> s + "用于" + o;
            case "IS_A" -> s + "属于" + o;
            case "CREATED_BY" -> s + "由" + o + "提出";
            case "RELATED_TO" -> s + "与" + o + "有关";
            default -> s + "与" + o + "的关系是" + labelOf(relation);
        };
    }

    // ==================== 闸门一：结构过滤 ====================

    /**
     * 结构闸门：把「有歧义、或在正文里根本对不上」的边先剔掉。
     *
     * <p>五条判据都对应一种会让题目无解的结构：
     * <ul>
     *   <li>自环：A 和 A 什么关系，题面就说不通；</li>
     *   <li>名字互相包含（「分块」与「分块大小」）：选项里两个看起来一样，没法选；</li>
     *   <li>同一对节点多种关系类型：问「什么关系」有两个正确答案；</li>
     *   <li>反向边（A→B 且 B→A）：方向题没有唯一答案；</li>
     *   <li>重复边：同一道题会被反复出。</li>
     * </ul>
     */
    public static List<GraphTopology.Edge> filterEdges(GraphTopology topology, Set<String> allowedRelations) {
        if (topology == null || topology.edges() == null || topology.edges().isEmpty()) {
            return List.of();
        }
        Set<String> allowed = allowedRelations == null ? Set.of() : allowedRelations;

        // 先统计：无序节点对 -> 关系类型集合；有向边 -> 存在性
        Map<String, Set<String>> pairTypes = new HashMap<>();
        Set<String> directed = new HashSet<>();
        for (GraphTopology.Edge edge : topology.edges()) {
            String a = normalize(edge.source());
            String b = normalize(edge.target());
            String type = edge.relationship();
            if (a.isEmpty() || b.isEmpty() || a.equals(b) || !allowed.contains(type)) {
                continue;
            }
            pairTypes.computeIfAbsent(pairKey(a, b), k -> new HashSet<>()).add(type);
            directed.add(directedKey(a, type, b));
        }

        List<GraphTopology.Edge> kept = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (GraphTopology.Edge edge : topology.edges()) {
            String a = normalize(edge.source());
            String b = normalize(edge.target());
            String type = edge.relationship();
            if (a.isEmpty() || b.isEmpty() || a.equals(b)) {
                continue;
            }
            if (a.length() < MIN_NAME_LENGTH || b.length() < MIN_NAME_LENGTH) {
                continue;
            }
            if (!allowed.contains(type)) {
                continue;
            }
            if (a.contains(b) || b.contains(a)) {
                continue;
            }
            if (pairTypes.getOrDefault(pairKey(a, b), Set.of()).size() > 1) {
                continue;
            }
            if (directed.contains(directedKey(b, type, a))) {
                continue;
            }
            if (!seen.add(directedKey(a, type, b))) {
                continue;
            }
            kept.add(edge);
        }
        return kept;
    }

    // ==================== 闸门二：出处核验 ====================

    /**
     * 出处核验：一对概念的边，必须能在同一篇笔记正文里同时找到这两个名字（且相距不远）。
     *
     * <p>这一步拦的是「抽取把两段不相干的内容连起来」这类错边——
     * 而这种错边的题目最危险：它会罚对了人（你答对笔记里真正写的关系，被判错）。
     *
     * <p>名字比对<b>先归一化</b>（去空白 + 小写）。不归一化会漏：实测 46 条误报里有 20 条是
     * 「RAG 评测」与「RAG评测」的空格差异，看起来是脏数据，其实是同名。
     */
    public static List<GraphTopology.Edge> verifyBySource(List<GraphTopology.Edge> edges,
                                                          Map<String, Set<Long>> conceptDocs,
                                                          Map<Long, String> noteTexts) {
        if (edges == null || edges.isEmpty() || conceptDocs == null || noteTexts == null) {
            return List.of();
        }
        List<GraphTopology.Edge> kept = new ArrayList<>();
        for (GraphTopology.Edge edge : edges) {
            Set<Long> docsOfA = conceptDocs.getOrDefault(edge.source(), Set.of());
            Set<Long> docsOfB = conceptDocs.getOrDefault(edge.target(), Set.of());
            if (docsOfA.isEmpty() || docsOfB.isEmpty()) {
                verifyByScanning(edge, noteTexts, kept);
                continue;
            }
            Set<Long> shared = new HashSet<>(docsOfA);
            shared.retainAll(docsOfB);
            if (shared.isEmpty()) {
                continue;
            }
            String a = normalize(edge.source());
            String b = normalize(edge.target());
            int checked = 0;
            for (Long docId : shared) {
                String raw = noteTexts.get(docId);
                if (raw == null) {
                    continue;
                }
                if (coOccur(raw, a, b)) {
                    kept.add(edge);
                    break;
                }
                if (++checked >= MAX_DOCS_PER_EDGE) {
                    break;
                }
            }
        }
        return kept;
    }

    /**
     * 概念名在图里有、但 CONTAINS 关系缺失时的兜底：直接扫全部正文。
     *
     * <p>正常情况走不到这里（实体都是解析时从某篇笔记写进来的），
     * 但手工纠错、合并实体之后可能出现「概念在、来源没了」的节点，
     * 这时如果直接丢掉它，用户会看到「图谱里有这个概念却永远出不了题」。
     */
    private static void verifyByScanning(GraphTopology.Edge edge, Map<Long, String> noteTexts,
                                         List<GraphTopology.Edge> kept) {
        String a = normalize(edge.source());
        String b = normalize(edge.target());
        for (String raw : noteTexts.values()) {
            if (raw != null && coOccur(raw, a, b)) {
                kept.add(edge);
                return;
            }
        }
    }

    static boolean coOccur(String raw, String a, String b) {
        if (raw == null || a.isEmpty() || b.isEmpty()) {
            return false;
        }
        String text = normalize(raw);
        int from = 0;
        int index = text.indexOf(a, from);
        while (index >= 0) {
            int start = Math.max(0, index - PROXIMITY_WINDOW);
            int end = Math.min(text.length(), index + a.length() + PROXIMITY_WINDOW);
            if (text.substring(start, end).contains(b)) {
                return true;
            }
            from = index + 1;
            index = text.indexOf(a, from);
        }
        return false;
    }

    // ==================== 出题 ====================

    /**
     * 生成一轮题目。
     *
     * @param usableEdges 已通过结构闸门与出处核验的边
     * @param testedCount 概念 -> 历史作答次数（用于「没测过的概念优先」）
     * @param excludeKeys 近期已出过的题目指纹
     */
    public static List<ReviewQuestion> generate(List<GraphTopology.Edge> usableEdges,
                                                Map<String, Integer> testedCount,
                                                Set<String> excludeKeys,
                                                int size,
                                                Random random) {
        return generate(usableEdges, testedCount, excludeKeys, size, random, false);
    }

    /**
     * 生成一轮题目，可选择「只出单跳题」。
     *
     * <p>聚焦模式必须关掉多跳：多跳题测的是中间概念（focus=mid），
     * 不是用户点名要练的那个，混进来就成了「说好了考分块，一半题在考别的」。
     *
     * @param singleHopOnly true 时只出关系题与方向题
     */
    public static List<ReviewQuestion> generate(List<GraphTopology.Edge> usableEdges,
                                                Map<String, Integer> testedCount,
                                                Set<String> excludeKeys,
                                                int size,
                                                Random random,
                                                boolean singleHopOnly) {
        if (usableEdges == null || usableEdges.isEmpty() || size <= 0) {
            return List.of();
        }
        Random rnd = random == null ? new Random() : random;
        Map<String, Integer> tested = testedCount == null ? Map.of() : testedCount;
        Set<String> exclude = excludeKeys == null ? Set.of() : excludeKeys;

        Map<String, Set<String>> outTypes = new HashMap<>();
        Map<String, Set<String>> inTypes = new HashMap<>();
        Map<String, Set<String>> outNeighbors = new HashMap<>();
        Set<String> allTypes = new HashSet<>();
        Set<String> allNodes = new HashSet<>();
        for (GraphTopology.Edge edge : usableEdges) {
            outTypes.computeIfAbsent(edge.source(), k -> new HashSet<>()).add(edge.relationship());
            inTypes.computeIfAbsent(edge.target(), k -> new HashSet<>()).add(edge.relationship());
            outNeighbors.computeIfAbsent(edge.source(), k -> new HashSet<>()).add(edge.target());
            allTypes.add(edge.relationship());
            allNodes.add(edge.source());
            allNodes.add(edge.target());
        }

        List<ReviewQuestion> candidates = new ArrayList<>();
        for (GraphTopology.Edge edge : usableEdges) {
            ReviewQuestion relation = relationQuestion(edge, outTypes, inTypes, allTypes, rnd);
            if (relation != null) {
                candidates.add(relation);
            }
            if (!RELATED_TO.equals(edge.relationship())) {
                candidates.add(directionQuestion(edge, rnd));
            }
        }
        if (!singleHopOnly) {
            candidates.addAll(multihopQuestions(usableEdges, outNeighbors, allNodes, rnd));
        }

        List<ReviewQuestion> pool = new ArrayList<>();
        for (ReviewQuestion question : candidates) {
            if (!exclude.contains(question.key())) {
                pool.add(question);
            }
        }
        // 先洗牌再用稳定排序，让「没测过的概念」「难题」在同等条件下优先，同优先级内部随机
        Collections.shuffle(pool, rnd);
        pool.sort(Comparator
                .comparingInt((ReviewQuestion q) -> tested.getOrDefault(q.focus(), 0) == 0 ? 0 : 1)
                .thenComparingInt(q -> rank(q.difficulty())));

        return pick(interleaveByType(pool), size, rnd);
    }

    /**
     * 按题型轮转交织。
     *
     * <p>不交织的话，三种题在池子里的数量差三倍（多跳 793、关系 519、方向 314），
     * 排序又只看难度，一整轮就会全是「中间概念是谁」——同一种题连做 20 遍，
     * 考出来的信息比填空题还单一。
     */
    // ==================== 填空题（选填） ====================

    /**
     * 从笔记原句里挖一个空，选项是概念名——这是最像试卷的一种题。
     *
     * <p>为什么不用「A 和 B 是什么关系」：关系类型是抽取器的内部枚举，翻成中文就是
     * 「属于 / 用于 / 依赖 / 相关」，卷子上不会这么问；而且原文里的动词（观察、命名）
     * 在抽取时被压成了 RELATED_TO，考「关系」考的是抽取器的词汇表，不是你的笔记。
     *
     * <p>约束：空只能挖一个、句子必须同时出现两个概念（另一个是语境）、
     * 干扰项不能出现在句子里（否则一句话里有两个正确答案）。
     */
    public static List<ReviewQuestion> clozeQuestions(List<GraphTopology.Edge> edges,
                                                     Map<Long, String> texts,
                                                     Set<String> exclude,
                                                     List<String> universe,
                                                     int max,
                                                     Random random) {
        List<ReviewQuestion> out = new ArrayList<>();
        if (edges == null || edges.isEmpty() || texts == null || texts.isEmpty() || max <= 0) {
            return out;
        }
        List<String> sentences = new ArrayList<>();
        for (String text : texts.values()) {
            sentences.addAll(sentencesOf(text));
        }
        if (sentences.isEmpty()) {
            return out;
        }

        List<GraphTopology.Edge> shuffled = new ArrayList<>(edges);
        Collections.shuffle(shuffled, random);
        Map<String, Integer> perFocus = new HashMap<>();
        Set<String> usedKeys = new HashSet<>();
        // 同一句话可能被多条边复用（真核生物→动物、真核生物→植物 都落在同一句里），
        // 只按 key 去重会连着出两道一模一样的题，这里按「答案 + 句子」再去一次
        Set<String> usedStems = new HashSet<>();

        for (GraphTopology.Edge edge : shuffled) {
            if (out.size() >= max) {
                break;
            }
            String a = edge.source();
            String b = edge.target();
            if (a == null || b == null || a.length() < MIN_NAME_LENGTH || b.length() < MIN_NAME_LENGTH) {
                continue;
            }
            // 「细胞」与「真核细胞」互相包含：挖空之后句子会出现「真核____」这种歧义，直接跳过
            if (a.contains(b) || b.contains(a)) {
                continue;
            }
            String sentence = shortestSentenceWith(sentences, a, b);
            boolean blankSubject = Math.floorMod((a + "|" + b + "|" + edge.relationship()).hashCode(), 2) == 0;
            String answer = blankSubject ? a : b;
            String other = blankSubject ? b : a;
            if (sentence == null) {
                // 两个概念常被抽到相邻两段里，同一句里同时出现的情形不多。
                // 退一步：只要句子里出现了其中一个 + 至少另一个已知概念（语境仍在），
                // 就挖那个出现的——这比「因为跨段就一道填空题都出不了」有用。
                List<String> byLength = new ArrayList<>(sentences);
                byLength.sort(Comparator.comparingInt(String::length));
                for (String candidate : byLength) {
                    boolean hasA = containsName(candidate, a);
                    boolean hasB = containsName(candidate, b);
                    if (hasA == hasB) {
                        continue;
                    }
                    String one = hasA ? a : b;
                    if (!hasContext(candidate, universe, one)) {
                        continue;
                    }
                    sentence = candidate;
                    answer = one;
                    other = hasA ? b : a;
                    break;
                }
            }
            if (sentence == null) {
                continue;
            }
            String stem = blankFirst(sentence, answer);
            if (stem == null) {
                continue;
            }
            String key = keyOf(QuestionType.CLOZE.name(), answer, edge.relationship(), other, null);
            if (exclude != null && exclude.contains(key)) {
                continue;
            }
            if (!usedStems.add(answer + "|" + stem)) {
                continue;
            }
            if (perFocus.getOrDefault(answer, 0) >= MAX_PER_CONCEPT || !usedKeys.add(key)) {
                continue;
            }
            List<Option> options = clozeOptions(answer, stem, universe, random);
            if (options == null) {
                continue;
            }
            perFocus.merge(answer, 1, Integer::sum);
            out.add(new ReviewQuestion(key, QuestionType.CLOZE, answer, Difficulty.NORMAL,
                    answer, edge.relationship(), other, "", stem, options, answer));
        }
        return out;
    }

    /**
     * 严格单概念填空：答案永远是这个概念本身。
     *
     * <p>普通的 {@link #clozeQuestions} 在一条边的两端里挑一端挖空，于是「考 Harness」的一轮里
     * 会混进「Harness 依赖 ____」（答案是别的概念）这类题——用户点的是 Harness，一半题却在考别人。
     * 这里只从「含这个概念名的原句」里把它挖掉，题面与答案都落在这一个概念上。
     *
     * <p>题量由素材决定：一个概念在笔记里只出现过 2 句，就只出 2 题，不拿别的概念凑满。
     */
    public static List<ReviewQuestion> clozeForConcept(List<GraphTopology.Edge> edges,
                                                       Map<Long, String> texts,
                                                       String concept,
                                                       Set<String> exclude,
                                                       List<String> universe,
                                                       int max,
                                                       Random random) {
        List<ReviewQuestion> out = new ArrayList<>();
        if (concept == null || concept.isBlank() || texts == null || texts.isEmpty() || max <= 0) {
            return out;
        }
        List<String> sentences = new ArrayList<>();
        for (String text : texts.values()) {
            sentences.addAll(sentencesOf(text));
        }
        if (sentences.isEmpty()) {
            return out;
        }
        // 短句优先：长句挖空后题面太长，选项又挤在下面，读起来像阅读理解
        sentences.sort(Comparator.comparingInt(String::length));

        Map<String, String> relationOf = new HashMap<>();
        if (edges != null) {
            for (GraphTopology.Edge edge : edges) {
                if (concept.equals(edge.source()) && edge.target() != null) {
                    relationOf.putIfAbsent(edge.target(), edge.relationship());
                }
            }
        }
        Set<String> usedStems = new HashSet<>();
        for (String sentence : sentences) {
            if (out.size() >= max) {
                break;
            }
            if (!containsName(sentence, concept)) {
                continue;
            }
            // 句子里还有别的概念时，正好用它当 key 的另一端，同一个 key 不会重复出
            String other = "";
            for (String name : relationOf.keySet()) {
                if (!name.equals(concept) && containsName(sentence, name)) {
                    other = name;
                    break;
                }
            }
            String relation = other.isEmpty() ? "SELF" : relationOf.getOrDefault(other, "SELF");
            String stem = blankFirst(sentence, concept);
            if (stem == null || !usedStems.add(stem)) {
                continue;
            }
            String key = keyOf(QuestionType.CLOZE.name(), concept, relation, other, null);
            if (exclude != null && exclude.contains(key)) {
                continue;
            }
            List<Option> options = clozeOptions(concept, stem, universe, random);
            if (options == null) {
                continue;
            }
            out.add(new ReviewQuestion(key, QuestionType.CLOZE, concept, Difficulty.NORMAL,
                    concept, relation, other, "", stem, options, concept));
        }
        return out;
    }

    private static List<String> sentencesOf(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        // 去 Markdown 标记：标题的 #、列表的 -/*、加粗的 **，否则题面会带着符号出现
        String cleaned = text.replace("\r", "")
                .replace("**", "")
                .replaceAll("(?m)^\\s*[#>\\-\\*]+\\s*", "")
                .replaceAll("(?m)^\\s*\\d+[.、]\\s*", "");
        // 只收「以句号/问号/叹号结尾」的完整句：按换行切出来的标题、步骤片段
        // 挖空之后会变成「#的使用步骤」这种不成句的东西
        for (String raw : cleaned.split("(?<=[。！？!?])")) {
            String s = raw.replaceAll("\\s+", " ").trim();
            if (s.length() < 10 || s.length() > 120) {
                continue;
            }
            if (!s.matches(".*[。！？!?]$")) {
                continue;
            }
            out.add(s);
        }
        return out;
    }

    private static boolean containsName(String sentence, String name) {
        return sentence.toLowerCase(Locale.ROOT).contains(name.toLowerCase(Locale.ROOT));
    }

    /** 句子里的语境：除自己之外还出现了至少一个已知概念 */
    private static boolean hasContext(String sentence, List<String> universe, String self) {
        for (String name : universe) {
            if (name == null || name.length() < MIN_NAME_LENGTH || name.equals(self)) {
                continue;
            }
            if (containsName(sentence, name)) {
                return true;
            }
        }
        return false;
    }

    private static String shortestSentenceWith(List<String> sentences, String a, String b) {
        String best = null;
        for (String s : sentences) {
            String lower = s.toLowerCase(Locale.ROOT);
            if (lower.contains(a.toLowerCase(Locale.ROOT)) && lower.contains(b.toLowerCase(Locale.ROOT))) {
                if (best == null || s.length() < best.length()) {
                    best = s;
                }
            }
        }
        return best;
    }

    /** 只挖第一次出现；挖完还含有答案说明句子里出现了两次，作废 */
    private static String blankFirst(String sentence, String name) {
        int at = sentence.toLowerCase(Locale.ROOT).indexOf(name.toLowerCase(Locale.ROOT));
        if (at < 0) {
            return null;
        }
        String stem = sentence.substring(0, at) + "____" + sentence.substring(at + name.length());
        return stem.toLowerCase(Locale.ROOT).contains(name.toLowerCase(Locale.ROOT)) ? null : stem;
    }

    /**
     * 三个干扰项：不能是答案、不能出现在句子里（否则一句话有两个正确答案）、
     * 也不能与答案互相包含——「显微镜」和「显微镜成像」同时出现时，选项本身就是提示。
     */
    private static List<Option> clozeOptions(String answer, String stem, List<String> universe, Random random) {
        Set<String> taken = new HashSet<>();
        taken.add(answer);
        String lowerStem = stem.toLowerCase(Locale.ROOT);
        String lowerAnswer = answer.toLowerCase(Locale.ROOT);
        List<String> pool = new ArrayList<>();
        for (String name : universe) {
            if (name == null || name.length() < MIN_NAME_LENGTH || taken.contains(name)) {
                continue;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (lowerStem.contains(lower)) {
                continue;
            }
            if (lower.contains(lowerAnswer) || lowerAnswer.contains(lower)) {
                continue;
            }
            pool.add(name);
        }
        if (pool.size() < MAX_OPTIONS - 1) {
            return null;
        }
        Collections.shuffle(pool, random);
        List<Option> options = new ArrayList<>();
        options.add(new Option(answer, answer));
        for (int i = 0; i < MAX_OPTIONS - 1; i++) {
            String name = pool.get(i);
            options.add(new Option(name, name));
        }
        Collections.shuffle(options, random);
        return options;
    }

    private static List<ReviewQuestion> interleaveByType(List<ReviewQuestion> sorted) {
        List<List<ReviewQuestion>> buckets = new ArrayList<>();
        for (QuestionType type : QuestionType.values()) {
            List<ReviewQuestion> bucket = new ArrayList<>();
            for (ReviewQuestion question : sorted) {
                if (question.type() == type) {
                    bucket.add(question);
                }
            }
            buckets.add(bucket);
        }
        List<ReviewQuestion> ordered = new ArrayList<>(sorted.size());
        int index = 0;
        boolean any = true;
        while (any) {
            any = false;
            for (List<ReviewQuestion> bucket : buckets) {
                if (index < bucket.size()) {
                    ordered.add(bucket.get(index));
                    any = true;
                }
            }
            index++;
        }
        return ordered;
    }

    /**
     * 按名额挑题：概念上限 + RELATED_TO 比例做两轮，题库太小时第三轮全放开。
     *
     * <p>第三轮是必要的：新用户只有三五条关系时，前两轮会把题目卡到 0 道，
     * 那时「均衡」没有意义，先让他考得起来。
     */
    private static List<ReviewQuestion> pick(List<ReviewQuestion> pool, int size, Random random) {
        List<ReviewQuestion> picked = new ArrayList<>(size);
        List<ReviewQuestion> overflow = new ArrayList<>();
        Map<String, Integer> perFocus = new HashMap<>();
        int relatedBudget = (int) Math.floor(size * MAX_RELATED_TO_RATIO);
        int relatedUsed = 0;

        for (ReviewQuestion question : pool) {
            if (picked.size() >= size) {
                break;
            }
            if (perFocus.getOrDefault(question.focus(), 0) >= MAX_PER_CONCEPT) {
                overflow.add(question);
                continue;
            }
            if (RELATED_TO.equals(question.relation()) && relatedUsed >= relatedBudget) {
                overflow.add(question);
                continue;
            }
            picked.add(question);
            perFocus.merge(question.focus(), 1, Integer::sum);
            if (RELATED_TO.equals(question.relation())) {
                relatedUsed++;
            }
        }

        // 第二轮：放宽 RELATED_TO 比例，仍守概念名额
        if (picked.size() < size) {
            for (ReviewQuestion question : overflow) {
                if (picked.size() >= size) {
                    break;
                }
                if (perFocus.getOrDefault(question.focus(), 0) >= MAX_PER_CONCEPT) {
                    continue;
                }
                picked.add(question);
                perFocus.merge(question.focus(), 1, Integer::sum);
            }
        }

        // 第三轮：题库太小，概念名额也放开（否则一道题都出不了）
        if (picked.size() < size) {
            for (ReviewQuestion question : pool) {
                if (picked.size() >= size) {
                    break;
                }
                if (!picked.contains(question)) {
                    picked.add(question);
                }
            }
        }

        Collections.shuffle(picked, random);
        return picked;
    }

    private static ReviewQuestion relationQuestion(GraphTopology.Edge edge,
                                                   Map<String, Set<String>> outTypes,
                                                   Map<String, Set<String>> inTypes,
                                                   Set<String> allTypes,
                                                   Random random) {
        String correct = edge.relationship();
        // 「相关」是对称兜底类型，问「A 和 B 是什么关系」时它永远「也对」，不能当正解
        if (RELATED_TO.equals(correct)) {
            return null;
        }
        // 近邻干扰项：主语的其他出边类型 + 宾语的其他入边类型。
        // 这两类是「同一片语境里出现过的关系」，比全库随机抽的更难，也更像真错。
        Set<String> near = new TreeSet<>();
        near.addAll(outTypes.getOrDefault(edge.source(), Set.of()));
        near.addAll(inTypes.getOrDefault(edge.target(), Set.of()));
        near.remove(correct);
        // 「与…有关」永远说得通（它是最弱的一种关系），当干扰项等于送分，直接不进选项
        near.remove(RELATED_TO);

        List<String> distractors = new ArrayList<>(near);
        if (distractors.size() > MAX_OPTIONS - 1) {
            distractors = new ArrayList<>(distractors.subList(0, MAX_OPTIONS - 1));
        }
        if (distractors.size() < MAX_OPTIONS - 1) {
            // 用「全部有名字的关系类型」兜底，而不是「本轮 usable 里出现过的类型」：
            // 后者在题库很小时只有两三种，凑不出四个选项，题就退化成 50/50
            Set<String> universe = new TreeSet<>(RELATION_LABELS.keySet());
            universe.addAll(allTypes);
            universe.remove(correct);
            universe.remove(RELATED_TO);
            List<String> rest = new ArrayList<>(universe);
            rest.removeAll(distractors);
            Collections.shuffle(rest, random);
            for (String type : rest) {
                if (distractors.size() >= MAX_OPTIONS - 1) {
                    break;
                }
                distractors.add(type);
            }
        }
        if (distractors.isEmpty()) {
            // 全库只有一种关系类型时出不了选择题（选项都一样）
            return null;
        }

        Difficulty difficulty = near.size() >= MAX_OPTIONS - 1 ? Difficulty.HARD
                : near.isEmpty() ? Difficulty.EASY : Difficulty.NORMAL;

        List<Option> options = new ArrayList<>();
        options.add(new Option(correct, claimOf(correct, edge.source(), edge.target())));
        for (String type : distractors) {
            options.add(new Option(type, claimOf(type, edge.source(), edge.target())));
        }
        Collections.shuffle(options, random);

        // 题面不再问「是什么关系」：卷子上不会这么问，改成「哪一句成立」，
        // 四个选项是四句完整的说法，读起来是一道判断题而不是一道本体填空题
        String prompt = "根据你在笔记里写的内容，下面哪一句成立？";
        return new ReviewQuestion(key(QuestionType.RELATION, edge.source(), correct, edge.target(), null),
                QuestionType.RELATION, edge.source(), difficulty,
                edge.source(), correct, edge.target(), null,
                prompt, List.copyOf(options), correct);
    }

    /**
     * 方向题：给两个方向相反的说法，问哪个对。
     *
     * <p>只对非 RELATED_TO 出——「相关」本身是对称的，问方向没有意义，
     * 强行出题会变成「两个都对吧」的无效题。
     */
    private static ReviewQuestion directionQuestion(GraphTopology.Edge edge, Random random) {
        String forward = claimOf(edge.relationship(), edge.source(), edge.target());
        String reverse = claimOf(edge.relationship(), edge.target(), edge.source());
        List<Option> options = new ArrayList<>();
        options.add(new Option("F", forward));
        options.add(new Option("R", reverse));
        Collections.shuffle(options, random);

        String prompt = "你的笔记里写的是下面哪一种？";
        return new ReviewQuestion(key(QuestionType.DIRECTION, edge.source(), edge.relationship(), edge.target(), null),
                QuestionType.DIRECTION, edge.source(), Difficulty.NORMAL,
                edge.source(), edge.relationship(), edge.target(), null,
                prompt, List.copyOf(options), "F");
    }

    /**
     * 多跳题：A 经过一个中间概念到 C，问中间是谁。
     *
     * <p>只出「中间节点唯一」的对：如果 A→X→C 和 A→Y→C 同时成立，
     * 这道题就有两个正确答案，必须整对排除（实测 768 对里有 24 对是这种）。
     */
    private static List<ReviewQuestion> multihopQuestions(List<GraphTopology.Edge> edges,
                                                          Map<String, Set<String>> outNeighbors,
                                                          Set<String> allNodes,
                                                          Random random) {
        Map<String, Set<String>> mids = new HashMap<>();
        Map<String, String> firstRelation = new HashMap<>();
        for (GraphTopology.Edge first : edges) {
            String start = first.source();
            String mid = first.target();
            Set<String> nexts = outNeighbors.get(mid);
            if (nexts == null) {
                continue;
            }
            for (String end : nexts) {
                if (end.equals(start) || end.equals(mid) || start.equals(mid)) {
                    continue;
                }
                String pair = start + KEY_SEP + end;
                mids.computeIfAbsent(pair, k -> new HashSet<>()).add(mid);
                firstRelation.put(pair + KEY_SEP + mid, first.relationship());
            }
        }

        List<String> nodePool = new ArrayList<>(allNodes);
        List<ReviewQuestion> questions = new ArrayList<>();
        for (Map.Entry<String, Set<String>> entry : mids.entrySet()) {
            if (entry.getValue().size() != 1) {
                continue;
            }
            String[] pair = entry.getKey().split(KEY_SEP, -1);
            String start = pair[0];
            String end = pair[1];
            String mid = entry.getValue().iterator().next();

            List<String> distractors = new ArrayList<>();
            Set<String> neighbors = outNeighbors.getOrDefault(start, Set.of());
            List<String> nearNeighbors = new ArrayList<>(neighbors);
            nearNeighbors.remove(end);
            nearNeighbors.remove(mid);
            Collections.shuffle(nearNeighbors, random);
            for (String candidate : nearNeighbors) {
                if (distractors.size() >= MAX_OPTIONS - 1) {
                    break;
                }
                distractors.add(candidate);
            }
            if (distractors.size() < MAX_OPTIONS - 1) {
                List<String> rest = new ArrayList<>(nodePool);
                rest.remove(start);
                rest.remove(end);
                rest.remove(mid);
                rest.removeAll(distractors);
                Collections.shuffle(rest, random);
                for (String candidate : rest) {
                    if (distractors.size() >= MAX_OPTIONS - 1) {
                        break;
                    }
                    distractors.add(candidate);
                }
            }

            List<Option> options = new ArrayList<>();
            options.add(new Option(mid, mid));
            for (String candidate : distractors) {
                options.add(new Option(candidate, candidate));
            }
            Collections.shuffle(options, random);

            String prompt = "从「" + start + "」出发，只经过一个中间概念就能到达「" + end
                    + "」。中间这个概念是？";
            // 干扰项若本身就是 start 的邻居，说明「看着能连上但不通向 end」，更难
            long nearCount = distractors.stream().filter(neighbors::contains).count();
            Difficulty difficulty = nearCount >= 2 ? Difficulty.HARD
                    : nearCount == 1 ? Difficulty.NORMAL : Difficulty.EASY;
            questions.add(new ReviewQuestion(
                    key(QuestionType.MULTIHOP, start, firstRelation.getOrDefault(entry.getKey() + KEY_SEP + mid, ""), end, mid),
                    QuestionType.MULTIHOP, mid, difficulty,
                    start, firstRelation.getOrDefault(entry.getKey() + KEY_SEP + mid, ""), end, mid,
                    prompt, List.copyOf(options), mid));
        }
        return questions;
    }

    // ==================== 工具 ====================

    public static String key(QuestionType type, String subject, String relation, String object, String mid) {
        return type.name() + KEY_JOIN + subject + KEY_JOIN + relation + KEY_JOIN + object
                + KEY_JOIN + (mid == null ? "" : mid);
    }

    public static String keyOf(String type, String subject, String relation, String object, String mid) {
        return type + KEY_JOIN + subject + KEY_JOIN + relation + KEY_JOIN + object
                + KEY_JOIN + (mid == null ? "" : mid);
    }

    private static int rank(Difficulty difficulty) {
        if (difficulty == Difficulty.HARD) {
            return 0;
        }
        return difficulty == Difficulty.NORMAL ? 1 : 2;
    }

    private static String pairKey(String a, String b) {
        return a.compareTo(b) <= 0 ? a + KEY_SEP + b : b + KEY_SEP + a;
    }

    private static String directedKey(String a, String type, String b) {
        return a + KEY_SEP + type + KEY_SEP + b;
    }

    /** 归一化：去全部空白 + 小写。中文名里的空格是抽取噪声，不是语义 */
    static String normalize(String value) {
        if (value == null) {
            return "";
        }
        return value.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }
}
