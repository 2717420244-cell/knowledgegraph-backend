package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.exception.BusinessException;
import com.pkq.knowledgegraph.mapper.NoteMapper;
import com.pkq.knowledgegraph.mapper.ReviewRecordMapper;
import com.pkq.knowledgegraph.model.dto.ReviewAnswerRequest;
import com.pkq.knowledgegraph.model.entity.Note;
import com.pkq.knowledgegraph.model.entity.ReviewRecord;
import com.pkq.knowledgegraph.model.vo.GraphTopology;
import com.pkq.knowledgegraph.model.vo.GraphTopicsVO;
import com.pkq.knowledgegraph.model.vo.ReviewAnswerVO;
import com.pkq.knowledgegraph.model.vo.ReviewConceptStat;
import com.pkq.knowledgegraph.model.vo.ReviewMasteryVO;
import com.pkq.knowledgegraph.model.vo.ReviewPlanVO;
import com.pkq.knowledgegraph.model.vo.ReviewQuestionVO;
import com.pkq.knowledgegraph.model.vo.ReviewSessionVO;
import com.pkq.knowledgegraph.model.vo.ReviewTopicStat;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 复习（掌握度测量）：取拓扑 → 过两道闸门 → 出题 → 判分落库 → 聚合掌握度。
 *
 * <p>这里只做「取数据」和「存记录」，所有判断逻辑都在
 * {@link ReviewQuestionService} 的纯函数里，可以脱离 Neo4j 与数据库单测。
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class ReviewService {

    private static final int MIN_SIZE = 1;
    private static final int MAX_SIZE = 30;
    private static final int DEFAULT_SIZE = 20;

    /** 近期去重窗口：3 天内出过的题不再出，更早的允许重考（错题本来就该重考） */
    private static final int DENY_WINDOW_DAYS = 3;

    /** 出处核验要读的正文上限，防止笔记极多时一次请求读上万篇 */
    private static final int MAX_NOTES_FOR_VERIFY = 500;

    private static final int MAX_WEAK_CONCEPTS = 10;
    private static final int MAX_UNTESTED_CONCEPTS = 10;

    /** 复习计划最多展示几个待巩固概念 */
    private static final int MAX_PLAN_QUEUE = 5;

    /** 聚焦某个概念出题时，相关关系少于这个数就放宽到同主题 */
    private static final int FOCUS_MIN_EDGES = 4;

    /** 顺序模式下，链上至少要有这么多条可用关系，才值得按链出题 */
    private static final int ORDER_MIN_EDGES = 3;

    private final Neo4jGraphService neo4jGraphService;
    private final ReviewRecordMapper reviewRecordMapper;
    private final NoteMapper noteMapper;
    private final ReviewTokenService reviewTokenService;
    private final MasteryQuery masteryQuery;

    // ==================== 出题 ====================

    public ReviewSessionVO session(Long userId, int size) {
        return session(userId, size, null, null);
    }

    public ReviewSessionVO session(Long userId, int size, String focus) {
        return session(userId, size, focus, null);
    }

    /**
     * 出一轮题。{@code focus} 非空时优先只考这个概念的可用关系：
     * 聚焦不足时依次放宽到「同主题簇」和「全库」，并在 hint 里写明——
     * 悄悄换题会让用户以为「系统按我说的做了」，实际考点已经变了。
     */
    public ReviewSessionVO session(Long userId, int size, String focus, String target) {
        return session(userId, size, focus, target, null);
    }

    /**
     * 出题入口。{@code concept} 非空即「严格单概念复习」：只考这一个概念，
     * 素材不足就少出题，绝不回落到同主题或全库。
     */
    public ReviewSessionVO session(Long userId, int size, String focus, String target, String concept) {
        int want = size < MIN_SIZE || size > MAX_SIZE ? DEFAULT_SIZE : size;
        String focusName = focus == null ? null : focus.trim();
        if (focusName != null && focusName.isEmpty()) {
            focusName = null;
        }
        String conceptName = concept == null ? null : concept.trim();
        if (conceptName != null && conceptName.isEmpty()) {
            conceptName = null;
        }
        boolean strict = conceptName != null;

        GraphTopology topology = neo4jGraphService.loadTopology(userId);
        Set<String> allowed = new HashSet<>(neo4jGraphService.allowedRelations());
        List<GraphTopology.Edge> structural = ReviewQuestionService.filterEdges(topology, allowed);

        List<GraphTopology.Edge> pool = structural;
        boolean focusFallback = false;
        String focusHint = "";

        // 顺序模式：目标概念非空时，先算出「从最远的前置到目标」的队列，
        // 再把题库限制在这条链上、按队列顺序排出题序——顺序是图给的，不是随机的
        String targetName = target == null ? null : target.trim();
        if (targetName != null && targetName.isEmpty()) {
            targetName = null;
        }
        Map<String, Integer> orderIndex = Map.of();
        if (strict) {
            // 原句挖空两个方向都能用：「细胞学说依赖显微镜」这句挖掉「显微镜」，考的仍是显微镜。
            // 只取「以它为主语」的边会让「显微镜 / 核糖体 / 细胞壁」这类多为宾语的节点一题都出不了。
            // 关系题 / 方向题的约束放在下面调用 generate 时单独收紧（那种题面必须把它当主语）。
            pool = involving(structural, conceptName);
            focusHint = "";
        } else if (targetName != null) {
            List<ReviewOrderService.Item> order = ReviewOrderService.prerequisiteOrder(topology, targetName, want);
            if (order.isEmpty()) {
                focusHint = "「" + targetName + "」在图谱里没有记录到前置关系（或它不在图里），本轮按随机出题。";
            } else {
                Map<String, Integer> index = new HashMap<>();
                for (int i = 0; i < order.size(); i++) {
                    index.put(order.get(i).concept(), i);
                }
                List<GraphTopology.Edge> onPath = new ArrayList<>();
                for (GraphTopology.Edge edge : structural) {
                    if (index.containsKey(edge.source())) {
                        onPath.add(edge);
                    }
                }
                boolean chainEnough = onPath.size() >= Math.min(want, ORDER_MIN_EDGES);
                if (chainEnough) {
                    pool = onPath;
                }
                orderIndex = index;
                if (order.size() <= 1) {
                    // 只有目标本身：要么它是叶子，要么它的前置都是 RELATED_TO（没有方向语义）
                    focusHint = "「" + targetName + "」在图谱里没有方向明确的前置关系（IS_A / DEPENDS_ON），"
                            + "本轮按全库出题。";
                } else if (!chainEnough) {
                    focusHint = "顺序来自图谱：" + ReviewOrderService.describe(order)
                            + "；但这条链上只有 " + onPath.size() + " 条可用关系，不够凑一轮，"
                            + "本轮改从全库抽题，顺序只保证目标排在最后。";
                } else {
                    focusHint = "顺序来自图谱：" + ReviewOrderService.describe(order)
                            + "（先修最远的前置，最后才是目标本身）。";
                }
            }
        } else if (focusName != null) {
            // 只取「以它为主语」的关系：focus 记到主语上，指向它的入边会把成绩记到别的概念头上
            List<GraphTopology.Edge> focused = anchored(structural, focusName);
            int needed = Math.min(want, FOCUS_MIN_EDGES);
            if (focused.size() >= needed) {
                pool = focused;
            } else {
                GraphTopicsVO topicsVo = GraphTopicAlgorithm.cluster(topology);
                Map<String, Integer> assignments = topicsVo.getAssignments() == null
                        ? Map.of() : topicsVo.getAssignments();
                Integer topicId = assignments.get(focusName);
                List<GraphTopology.Edge> inTopic = topicId == null || topicId < 0
                        ? List.of() : involvingTopic(structural, assignments, topicId);
                if (inTopic.size() >= needed) {
                    pool = inTopic;
                    focusHint = "「" + focusName + "」相关的可用关系只有 " + focused.size()
                            + " 条，已放宽到同一主题（" + inTopic.size() + " 条）。";
                } else {
                    focusFallback = true;
                    focusHint = "「" + focusName + "」相关的可用关系不足（" + focused.size()
                            + " 条），已改为随机出题。";
                }
            }
        }

        Map<String, Set<Long>> conceptDocs = neo4jGraphService.loadConceptDocs(userId);
        Map<Long, String> texts = loadNoteTexts(userId, pool, conceptDocs);
        List<GraphTopology.Edge> usable = ReviewQuestionService.verifyBySource(pool, conceptDocs, texts);

        Map<String, Integer> testedCount = new HashMap<>();
        for (Map.Entry<String, MasteryQuery.Mastery> e : masteryQuery.byConcept(userId).entrySet()) {
            testedCount.put(e.getKey(), e.getValue().total());
        }
        // 严格单概念复习不做「3 天内出过的题不再出」去重：用户是专门点它来复习的，
        // 同一个概念一周内练两次是正常需求，去重会让第二次点进来一道题都没有。
        Set<String> exclude = strict
                ? Set.of()
                : new HashSet<>(reviewRecordMapper.recentKeys(userId, DENY_WINDOW_DAYS));

        // 聚焦模式关掉多跳：多跳题测的是中间概念，不是用户点名要练的那个
        // 填空优先：题面来自笔记原句，最像试卷；不够再用关系/方向题补位
        // 干扰项只从「通过出处核验的边」里出现过的概念中取：直接用全部节点会混进
        // 「取镜和安放」「平面镜」这类步骤词，选项一眼假
        Set<String> clozeUniverse = new HashSet<>();
        for (GraphTopology.Edge edge : usable) {
            clozeUniverse.add(edge.source());
            clozeUniverse.add(edge.target());
        }
        if (strict) {
            // 严格复习的题库只有 1—2 条边，选项池会小到凑不出 4 个干扰项（实测「显微镜」一条都出不了）。
            // 干扰项从全图通过核验的概念里取，仍然都是笔记里真实出现的概念。
            for (GraphTopology.Edge edge : structural) {
                clozeUniverse.add(edge.source());
                clozeUniverse.add(edge.target());
            }
        }
        // 严格模式先按「含这个概念名的原句」挖空：答案永远是它自己；
        // 普通模式的填空题会在边的两端里挑一端，容易变成「考它」却考了邻居
        List<ReviewQuestionService.ReviewQuestion> questions = new ArrayList<>(strict
                ? ReviewQuestionService.clozeForConcept(usable, texts, conceptName, exclude,
                        new ArrayList<>(clozeUniverse), want, new Random())
                : ReviewQuestionService.clozeQuestions(usable, texts, exclude,
                        new ArrayList<>(clozeUniverse), want, new Random()));
        int remain = want - questions.size();
        if (remain > 0) {
            Set<String> keys = new HashSet<>();
            for (ReviewQuestionService.ReviewQuestion q : questions) {
                keys.add(q.key());
            }
            // 严格模式下补位的只能是「主语是它」的边：关系题/方向题的答案必须落在它身上
            List<GraphTopology.Edge> generatePool = strict ? anchored(usable, conceptName) : usable;
            for (ReviewQuestionService.ReviewQuestion q : ReviewQuestionService.generate(
                    generatePool, testedCount, exclude, remain, new Random(), strict || focusName != null)) {
                if (questions.size() >= want) {
                    break;
                }
                if (keys.add(q.key())) {
                    questions.add(q);
                }
            }
        }

        // 关系/方向题只在不缺题时补位：它们考的是抽取类型，读起来像「计算机内容」，
        // 一轮里留太多会把填空题挤掉；填空题不够时宁可这轮短一点
        int floor = Math.max(3, want / 2);
        for (java.util.Iterator<ReviewQuestionService.ReviewQuestion> it = questions.iterator(); it.hasNext(); ) {
            ReviewQuestionService.ReviewQuestion q = it.next();
            boolean weakType = q.type() == ReviewQuestionService.QuestionType.RELATION
                    || q.type() == ReviewQuestionService.QuestionType.DIRECTION;
            if (weakType && questions.size() > floor) {
                it.remove();
            }
        }

        // 按图谱算出的队列重排：同一概念的两道题挨着，概念之间的先后与图谱一致
        if (!orderIndex.isEmpty()) {
            Map<String, Integer> finalIndex = orderIndex;
            questions = new ArrayList<>(questions);
            questions.sort(Comparator.comparingInt(q -> finalIndex.getOrDefault(q.subject(), Integer.MAX_VALUE)));
        }

        List<ReviewQuestionVO> vos = new ArrayList<>(questions.size());
        for (ReviewQuestionService.ReviewQuestion question : questions) {
            vos.add(toVO(question));
        }

        String hint = hintOf(vos, want, pool, usable, !strict);
        if (!focusHint.isEmpty()) {
            hint = hint.isEmpty() ? focusHint : focusHint + " " + hint;
        }
        if (strict) {
            String strictHint;
            if (usable.isEmpty()) {
                strictHint = "「" + conceptName + "」在图谱里没有可用的明确关系（只有 RELATED_TO 或没有任何边），"
                        + "这一轮出不了题——先到概念页给它补一条 DEPENDS_ON / IS_A 关系，或换个节点。";
            } else if (vos.size() < want) {
                strictHint = "「" + conceptName + "」只有 " + usable.size() + " 条明确关系，本轮 " + vos.size()
                        + " 题：题量由它自己的笔记内容决定，没有拿别的概念凑数。";
            } else {
                strictHint = "";
            }
            hint = strictHint.isEmpty() ? hint : (hint.isEmpty() ? strictHint : strictHint + " " + hint);
        }
        log.info("复习出题 user={} 请求={} 实际={} L1={} L3={} focus={} concept={} fallback={}", userId, want,
                vos.size(), pool.size(), usable.size(), focusName, conceptName, focusFallback);
        return new ReviewSessionVO(vos, pool.size(), usable.size(), hint, strict ? conceptName : focusName,
                focusFallback, conceptName, strict);
    }

    private static List<GraphTopology.Edge> anchored(List<GraphTopology.Edge> edges, String name) {
        List<GraphTopology.Edge> out = new ArrayList<>();
        for (GraphTopology.Edge edge : edges) {
            if (name.equals(edge.source())) {
                out.add(edge);
            }
        }
        return out;
    }

    /** 与某个概念相连的全部边（不区分方向）：挖空题题面只要有它就算「在复习它」 */
    private static List<GraphTopology.Edge> involving(List<GraphTopology.Edge> edges, String name) {
        List<GraphTopology.Edge> out = new ArrayList<>();
        for (GraphTopology.Edge edge : edges) {
            if (name.equals(edge.source()) || name.equals(edge.target())) {
                out.add(edge);
            }
        }
        return out;
    }

    private static List<GraphTopology.Edge> involvingTopic(List<GraphTopology.Edge> edges,
                                                           Map<String, Integer> assignments, int topicId) {
        List<GraphTopology.Edge> out = new ArrayList<>();
        for (GraphTopology.Edge edge : edges) {
            Integer source = assignments.get(edge.source());
            Integer target = assignments.get(edge.target());
            if ((source != null && source == topicId) || (target != null && target == topicId)) {
                out.add(edge);
            }
        }
        return out;
    }

    /**
     * 题少／没题时给出能解释的原因。
     *
     * <p>不写这句的话，一个刚注册、只写了一篇笔记的用户看到「暂无题目」，
     * 会以为功能坏了；实际是图谱里的关系还没通过出处核验。
     */
    private String hintOf(List<ReviewQuestionVO> questions, int want,
                          List<GraphTopology.Edge> structural, List<GraphTopology.Edge> usable,
                          boolean dedupe) {
        if (questions.isEmpty()) {
            if (structural.isEmpty()) {
                return "知识图谱里还没有可用于出题的关系，先解析几篇笔记。";
            }
            if (usable.isEmpty()) {
                return "有 " + structural.size() + " 条关系，但都没有通过「出处核验」（两个概念要在同一篇笔记正文里同时出现）。"
                        + "这通常意味着这些关系是抽取时跨段拼接的，请先检查笔记或做一次图谱纠错。";
            }
            if (!dedupe) {
                return "这一轮出不了题：笔记原句里找不到含这个概念名、并且能挖空的句子。";
            }
            return "题库里的题目都出现在最近 " + DENY_WINDOW_DAYS + " 天里了，换一批需要等几天，或先增加笔记。";
        }
        if (questions.size() < want) {
            if (!dedupe) {
                return "本次只凑出 " + questions.size() + " 道题（这个概念的可用关系 " + usable.size()
                        + " 条，能挖空的原句就这些）。";
            }
            return "本次只凑出 " + questions.size() + " 道题（可用关系 " + usable.size()
                    + " 条，且与最近 " + DENY_WINDOW_DAYS + " 天出过的题去重）。";
        }
        return "";
    }

    private ReviewQuestionVO toVO(ReviewQuestionService.ReviewQuestion question) {
        ReviewQuestionVO vo = new ReviewQuestionVO();
        vo.setKey(question.key());
        vo.setType(question.type().name());
        vo.setFocus(question.focus());
        vo.setDifficulty(question.difficulty().name());
        vo.setPrompt(question.prompt());
        // 只发凭据，不发三要素：多跳题的 mid 与关系题的类型就是答案
        vo.setToken(reviewTokenService.seal(question));
        List<ReviewQuestionVO.Option> options = new ArrayList<>(question.options().size());
        for (ReviewQuestionService.Option option : question.options()) {
            options.add(new ReviewQuestionVO.Option(option.key(), option.text()));
        }
        vo.setOptions(options);
        return vo;
    }

    // ==================== 判分 ====================

    /**
     * 判分。正误只由 {@code chosen} 决定，服务端按题目三元组重新推出标准答案——
     * 客户端无法通过提交一个「correct=true」蒙混过关。
     */
    public ReviewAnswerVO answer(Long userId, ReviewAnswerRequest request) {
        ReviewTokenService.Payload payload = reviewTokenService.open(request.getToken().trim());
        String type = payload.type().trim().toUpperCase(Locale.ROOT);
        String subject = payload.subject().trim();
        String relation = payload.relation().trim();
        String object = payload.object().trim();
        String mid = payload.mid() == null ? "" : payload.mid().trim();
        String chosen = request.getChosen().trim();

        ReviewQuestionService.QuestionType questionType = parseType(type);
        String correctKey;
        String focus;
        switch (questionType) {
            case RELATION -> {
                correctKey = relation;
                focus = subject;
            }
            case DIRECTION -> {
                correctKey = "F";
                focus = subject;
            }
            case CLOZE -> {
                // 填空题的答案就是被挖掉的那个概念：出题时把答案放在 subject 里加密下发
                correctKey = subject;
                focus = subject;
            }
            default -> {
                if (mid.isEmpty()) {
                    throw new BusinessException(400, "多跳题缺少中间节点");
                }
                correctKey = mid;
                focus = mid;
            }
        }

        boolean correct = correctKey.equals(chosen);
        boolean directionReversed = questionType == ReviewQuestionService.QuestionType.DIRECTION && "R".equals(chosen);

        ReviewAnswerVO vo = new ReviewAnswerVO();
        vo.setCorrect(correct);
        vo.setCorrectKey(correctKey);
        vo.setCorrectText(correctText(questionType, subject, relation, object, mid));
        vo.setDirectionReversed(directionReversed);
        vo.setExplain(explain(questionType, correct, directionReversed, subject, relation, object, mid, chosen));
        vo.setNoteIds(evidenceNotes(userId, questionType, subject, object, mid));

        ReviewRecord record = new ReviewRecord();
        record.setUserId(userId);
        record.setQuestionKey(ReviewQuestionService.keyOf(type, subject, relation, object, mid.isEmpty() ? null : mid));
        record.setQuestionType(type);
        record.setFocus(focus);
        record.setSubject(subject);
        record.setRelation(relation);
        record.setObject(object);
        record.setMid(mid.isEmpty() ? null : mid);
        record.setChosen(chosen);
        record.setCorrect(correct);
        reviewRecordMapper.insert(record);

        log.info("复习作答 user={} type={} {}={} 结果={}", userId, type,
                questionType == ReviewQuestionService.QuestionType.MULTIHOP ? subject + "→" + object : subject,
                chosen, correct ? "对" : "错");
        return vo;
    }

    private ReviewQuestionService.QuestionType parseType(String type) {
        try {
            return ReviewQuestionService.QuestionType.valueOf(type);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(400, "未知题型：" + type);
        }
    }

    private String correctText(ReviewQuestionService.QuestionType type, String subject,
                               String relation, String object, String mid) {
        return switch (type) {
            case RELATION -> ReviewQuestionService.labelOf(relation);
            case DIRECTION -> "「" + subject + "」→「" + object + "」（" + ReviewQuestionService.labelOf(relation) + "）";
            case MULTIHOP -> mid;
            case CLOZE -> "「" + subject + "」";
        };
    }

    private String explain(ReviewQuestionService.QuestionType type, boolean correct, boolean directionReversed,
                           String subject, String relation, String object, String mid, String chosen) {
        String label = ReviewQuestionService.labelOf(relation);
        return switch (type) {
            case RELATION -> correct
                    ? "对。「" + subject + "」和「" + object + "」在笔记里是「" + label + "」关系。"
                    : "错。答案是「" + label + "」，你选的是「" + ReviewQuestionService.labelOf(chosen) + "」。"
                    + "「" + subject + "」和「" + object + "」在图谱里记为「" + label + "」。";
            case DIRECTION -> {
                if (correct) {
                    yield "对。「" + subject + "」→「" + object + "」（" + label + "），方向与笔记一致。";
                }
                yield directionReversed
                        ? "方向反了：笔记里是「" + subject + "」→「" + object + "」（" + label + "），不是反过来。"
                        : "错。正确写法是「" + subject + "」→「" + object + "」（" + label + "）。";
            }
            case MULTIHOP -> correct
                    ? "对。「" + subject + "」先连到「" + mid + "」，再从「" + mid + "」连到「" + object + "」。"
                    : "错。中间概念是「" + mid + "」：「" + subject + "」连到「" + mid
                    + "」，「" + mid + "」再连到「" + object + "」。";
            case CLOZE -> correct
                    ? "对。空格里是「" + subject + "」，你的笔记就是这么写的。"
                    : "错。空格里应该是「" + subject + "」，你填的是「" + chosen + "」。";
        };
    }

    /** 这条关系出自哪几篇笔记——判分的依据能一路点到原文 */
    private List<Long> evidenceNotes(Long userId, ReviewQuestionService.QuestionType type,
                                     String subject, String object, String mid) {
        Map<String, Set<Long>> conceptDocs = neo4jGraphService.loadConceptDocs(userId);
        Set<Long> docs;
        if (type == ReviewQuestionService.QuestionType.MULTIHOP) {
            docs = new LinkedHashSet<>(conceptDocs.getOrDefault(mid, Set.of()));
        } else {
            docs = new LinkedHashSet<>(conceptDocs.getOrDefault(subject, Set.of()));
            docs.retainAll(conceptDocs.getOrDefault(object, Set.of()));
        }
        return docs.stream().limit(3).toList();
    }

    // ==================== 掌握度 ====================

    public ReviewMasteryVO mastery(Long userId) {
        GraphTopology topology = neo4jGraphService.loadTopology(userId);
        int conceptCount = topology.nodes() == null ? 0 : topology.nodes().size();
        Map<String, MasteryQuery.Mastery> byConcept = masteryQuery.byConcept(userId);

        ReviewMasteryVO vo = new ReviewMasteryVO();
        vo.setConceptCount(conceptCount);
        vo.setTestedCount(byConcept.size());
        vo.setUntestedCount(Math.max(0, conceptCount - byConcept.size()));

        List<ReviewConceptStat> weak = new ArrayList<>();
        int totalAnswers = 0;
        int correctAnswers = 0;
        for (MasteryQuery.Mastery m : byConcept.values()) {
            totalAnswers += m.total();
            correctAnswers += m.correct();
            switch (m.level()) {
                case MasteryQuery.MASTERED -> vo.setMasteredCount(vo.getMasteredCount() + 1);
                case MasteryQuery.SHAKY -> vo.setShakyCount(vo.getShakyCount() + 1);
                case MasteryQuery.WEAK -> vo.setWeakCount(vo.getWeakCount() + 1);
                default -> vo.setProbingCount(vo.getProbingCount() + 1);
            }
            if (m.needsPractice()) {
                weak.add(toConceptStat(m));
            }
        }

        vo.setTotalAnswers(totalAnswers);
        vo.setCorrectAnswers(correctAnswers);
        vo.setCorrectRate(totalAnswers == 0 ? 0 : (double) correctAnswers / totalAnswers);

        // 薄弱优先看「错得多且测得少」的：同样 0%，测 2 次比测 8 次更可能是真的不会
        weak.sort(Comparator.comparingDouble(ReviewConceptStat::getRate)
                .thenComparing(Comparator.comparingInt(ReviewConceptStat::getTotal).reversed()));
        vo.setWeakConcepts(weak.stream().limit(MAX_WEAK_CONCEPTS).toList());

        // 全部已测概念：图谱页按掌握度给节点着色用（顺序与 weak 一致，方便前端直接取首条做「下一步练哪」）
        vo.setTestedConcepts(byConcept.values().stream()
                .map(ReviewService::toConceptStat)
                .sorted(Comparator.comparingDouble(ReviewConceptStat::getRate)
                        .thenComparing(Comparator.comparingInt(ReviewConceptStat::getTotal).reversed()))
                .toList());

        List<String> untested = new ArrayList<>();
        for (String name : topology.nodes()) {
            if (!byConcept.containsKey(name)) {
                untested.add(name);
            }
            if (untested.size() >= MAX_UNTESTED_CONCEPTS) {
                break;
            }
        }
        vo.setUntestedConcepts(untested);

        // 掌握度按主题分组：平铺的薄弱清单只说「哪几个点不会」，按主题聚起来才能回答「这块是不是整体没吃透」
        GraphTopicsVO topicsVo = GraphTopicAlgorithm.cluster(topology);
        vo.setTopicStats(buildTopicStats(topicsVo, byConcept));

        log.info("掌握度 user={} 概念={} 已测={} 作答={} 正确率={}", userId, conceptCount,
                byConcept.size(), totalAnswers, String.format(Locale.ROOT, "%.2f", vo.getCorrectRate()));
        return vo;
    }

    /**
     * 复习计划：测过什么、还差什么、下一步练哪个。
     *
     * <p>队列取「非掌握」概念里正确率最低的 5 个；建议句由规则生成，不调大模型——
     * 同一份记录重复请求必须给出同一句建议，否则用户无法判断「它是不是又乱说了」。
     */
    public ReviewPlanVO plan(Long userId) {
        GraphTopology topology = neo4jGraphService.loadTopology(userId);
        int conceptCount = topology.nodes() == null ? 0 : topology.nodes().size();
        Map<String, MasteryQuery.Mastery> byConcept = masteryQuery.byConcept(userId);

        List<ReviewConceptStat> queue = new ArrayList<>();
        int totalAnswers = 0;
        int correctAnswers = 0;
        for (MasteryQuery.Mastery m : byConcept.values()) {
            totalAnswers += m.total();
            correctAnswers += m.correct();
            if (m.needsPractice()) {
                queue.add(toConceptStat(m));
            }
        }
        queue.sort(Comparator.comparingDouble(ReviewConceptStat::getRate)
                .thenComparing(Comparator.comparingInt(ReviewConceptStat::getTotal).reversed()));

        List<ReviewConceptStat> limited = queue.stream().limit(MAX_PLAN_QUEUE).toList();

        ReviewPlanVO vo = new ReviewPlanVO();
        vo.setConceptCount(conceptCount);
        vo.setTestedCount(byConcept.size());
        vo.setHasRecord(totalAnswers > 0);
        vo.setTotalAnswers(totalAnswers);
        vo.setCorrectAnswers(correctAnswers);
        vo.setCorrectRate(totalAnswers == 0 ? 0 : (double) correctAnswers / totalAnswers);
        vo.setWeakCount(queue.size());
        vo.setQueue(limited);
        vo.setSuggestion(suggestionOf(totalAnswers, limited, conceptCount));

        log.info("复习计划 user={} 概念={} 已测={} 待巩固={} 建议={}", userId, conceptCount,
                byConcept.size(), queue.size(), vo.getSuggestion());
        return vo;
    }

    private static String suggestionOf(int totalAnswers, List<ReviewConceptStat> queue, int conceptCount) {
        if (totalAnswers == 0) {
            return conceptCount == 0
                    ? "图谱里还没有概念，先解析几篇笔记再来测。"
                    : "还没有测过。先做一组 20 道题，系统才知道你哪里没掌握。";
        }
        if (!queue.isEmpty()) {
            ReviewConceptStat top = queue.get(0);
            return "「" + top.getName() + "」测了 " + top.getTotal() + " 次、对 " + top.getCorrect()
                    + " 次，先聚焦它练 10 道。";
        }
        return "已测的概念都达到掌握（正确率 ≥ 80%）。可以换一批概念加测，或去补几篇还没解析的笔记。";
    }

    private static ReviewConceptStat toConceptStat(MasteryQuery.Mastery m) {
        ReviewConceptStat item = new ReviewConceptStat();
        item.setName(m.name());
        item.setTotal(m.total());
        item.setCorrect(m.correct());
        item.setRate(m.rate());
        item.setLevel(m.level());
        item.setLastAt(m.lastAt());
        return item;
    }

    /**
     * 把每概念的作答统计聚合到主题上。
     *
     * <p>主题归属来自标签传播聚簇的 assignments（概念→主题 id），聚簇是纯结构计算、
     * 结果可复现，不额外调 Neo4j。排序让「最该补的主题」排在前面：
     * 先按 薄弱+凑合 概念数降序，再按 size 降序；未归类（topicId=-1）排最后。
     */
    private static List<ReviewTopicStat> buildTopicStats(GraphTopicsVO topicsVo,
                                                         Map<String, MasteryQuery.Mastery> byConcept) {
        Map<String, Integer> assignments = topicsVo.getAssignments() == null
                ? Map.of() : topicsVo.getAssignments();

        // 主题 id → 聚行；先建满全部主题，没测过的也要出现（「还没测」本身就是信息）
        Map<Integer, ReviewTopicStat> byId = new HashMap<>();
        if (topicsVo.getTopics() != null) {
            for (GraphTopicsVO.Topic t : topicsVo.getTopics()) {
                ReviewTopicStat row = new ReviewTopicStat();
                row.setTopicId(t.getId());
                row.setTopicName(t.getName());
                row.setSize(t.getSize());
                byId.put(t.getId(), row);
            }
        }

        // 主题掌握度 = 组内每个概念的掌握度取平均，**没测过的概念按 0 计**（分母是组内全部概念）。
        // 只统计测过的概念会让「18 个没测 + 1 个满分」显示成 100%，与「这块我到底会不会」无关。
        Map<Integer, double[]> rateByTopic = new HashMap<>();
        for (MasteryQuery.Mastery m : byConcept.values()) {
            Integer topicId = assignments.getOrDefault(m.name(), -1);
            ReviewTopicStat row = byId.get(topicId);
            if (row == null) {
                // 概念在图里但聚簇没给归属（理论上不会发生），兜一行「未归类」
                row = byId.computeIfAbsent(topicId, k -> {
                    ReviewTopicStat un = new ReviewTopicStat();
                    un.setTopicId(k);
                    un.setTopicName("未归类");
                    return un;
                });
            }
            row.setTested(row.getTested() + 1);
            switch (m.level()) {
                case MasteryQuery.MASTERED -> row.setMastered(row.getMastered() + 1);
                case MasteryQuery.SHAKY -> row.setShaky(row.getShaky() + 1);
                case MasteryQuery.WEAK -> row.setWeak(row.getWeak() + 1);
                default -> row.setProbing(row.getProbing() + 1);
            }
            double[] acc = rateByTopic.computeIfAbsent(topicId, k -> new double[2]);
            acc[0] += m.rate();
            acc[1] += 1;
        }
        for (Map.Entry<Integer, double[]> e : rateByTopic.entrySet()) {
            ReviewTopicStat row = byId.get(e.getKey());
            if (row == null) {
                continue;
            }
            // size 为 0 说明这一行是兜底建出来的「未归类」，此时分母退回已测概念数
            int nodes = row.getSize() > 0 ? row.getSize() : (int) e.getValue()[1];
            row.setRate(nodes == 0 ? 0 : e.getValue()[0] / nodes);
        }

        List<ReviewTopicStat> rows = new ArrayList<>(byId.values());
        rows.sort(Comparator
                .comparingInt((ReviewTopicStat r) -> r.getTopicId() == -1 ? 1 : 0)
                .thenComparing(Comparator.comparingInt(
                        (ReviewTopicStat r) -> r.getWeak() + r.getShaky()).reversed())
                .thenComparing(Comparator.comparingInt(ReviewTopicStat::getSize).reversed())
                .thenComparing(ReviewTopicStat::getTopicName));
        return rows;
    }

    // ==================== 数据装载 ====================

    private Map<Long, String> loadNoteTexts(Long userId, List<GraphTopology.Edge> edges,
                                            Map<String, Set<Long>> conceptDocs) {
        Set<Long> ids = new HashSet<>();
        for (GraphTopology.Edge edge : edges) {
            ids.addAll(conceptDocs.getOrDefault(edge.source(), Set.of()));
            ids.addAll(conceptDocs.getOrDefault(edge.target(), Set.of()));
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        if (ids.size() > MAX_NOTES_FOR_VERIFY) {
            log.warn("出处核验要读 {} 篇笔记，超过上限 {}，只取前 {} 篇", ids.size(),
                    MAX_NOTES_FOR_VERIFY, MAX_NOTES_FOR_VERIFY);
            ids = ids.stream().sorted().limit(MAX_NOTES_FOR_VERIFY)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
        }
        Map<Long, String> texts = new HashMap<>();
        for (Note note : noteMapper.selectContents(userId, ids)) {
            if (note.getId() != null) {
                texts.put(note.getId(), note.getContent());
            }
        }
        return texts;
    }
}
