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
import com.pkq.knowledgegraph.model.vo.ReviewFocusStat;
import com.pkq.knowledgegraph.model.vo.ReviewMasteryVO;
import com.pkq.knowledgegraph.model.vo.ReviewQuestionVO;
import com.pkq.knowledgegraph.model.vo.ReviewSessionVO;
import com.pkq.knowledgegraph.model.vo.ReviewTopicStat;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.format.DateTimeFormatter;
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

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final Neo4jGraphService neo4jGraphService;
    private final ReviewRecordMapper reviewRecordMapper;
    private final NoteMapper noteMapper;
    private final ReviewTokenService reviewTokenService;

    // ==================== 出题 ====================

    public ReviewSessionVO session(Long userId, int size) {
        int want = size < MIN_SIZE || size > MAX_SIZE ? DEFAULT_SIZE : size;

        GraphTopology topology = neo4jGraphService.loadTopology(userId);
        Set<String> allowed = new HashSet<>(neo4jGraphService.allowedRelations());
        List<GraphTopology.Edge> structural = ReviewQuestionService.filterEdges(topology, allowed);

        Map<String, Set<Long>> conceptDocs = neo4jGraphService.loadConceptDocs(userId);
        Map<Long, String> texts = loadNoteTexts(userId, structural, conceptDocs);
        List<GraphTopology.Edge> usable = ReviewQuestionService.verifyBySource(structural, conceptDocs, texts);

        Map<String, Integer> testedCount = new HashMap<>();
        for (ReviewFocusStat stat : reviewRecordMapper.statsByFocus(userId)) {
            testedCount.put(stat.getFocus(), stat.getTotal() == null ? 0 : stat.getTotal());
        }
        Set<String> exclude = new HashSet<>(reviewRecordMapper.recentKeys(userId, DENY_WINDOW_DAYS));

        List<ReviewQuestionService.ReviewQuestion> questions = ReviewQuestionService.generate(
                usable, testedCount, exclude, want, new Random());

        List<ReviewQuestionVO> vos = new ArrayList<>(questions.size());
        for (ReviewQuestionService.ReviewQuestion question : questions) {
            vos.add(toVO(question));
        }

        log.info("复习出题 user={} 请求={} 实际={} L1={} L3={}", userId, want, vos.size(),
                structural.size(), usable.size());
        return new ReviewSessionVO(vos, structural.size(), usable.size(), hintOf(vos, want, structural, usable));
    }

    /**
     * 题少／没题时给出能解释的原因。
     *
     * <p>不写这句的话，一个刚注册、只写了一篇笔记的用户看到「暂无题目」，
     * 会以为功能坏了；实际是图谱里的关系还没通过出处核验。
     */
    private String hintOf(List<ReviewQuestionVO> questions, int want,
                          List<GraphTopology.Edge> structural, List<GraphTopology.Edge> usable) {
        if (questions.isEmpty()) {
            if (structural.isEmpty()) {
                return "知识图谱里还没有可用于出题的关系，先解析几篇笔记。";
            }
            if (usable.isEmpty()) {
                return "有 " + structural.size() + " 条关系，但都没有通过「出处核验」（两个概念要在同一篇笔记正文里同时出现）。"
                        + "这通常意味着这些关系是抽取时跨段拼接的，请先检查笔记或做一次图谱纠错。";
            }
            return "题库里的题目都出现在最近 " + DENY_WINDOW_DAYS + " 天里了，换一批需要等几天，或先增加笔记。";
        }
        if (questions.size() < want) {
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

        List<ReviewFocusStat> stats = reviewRecordMapper.statsByFocus(userId);
        ReviewMasteryVO vo = new ReviewMasteryVO();
        vo.setConceptCount(conceptCount);
        vo.setTestedCount(stats.size());
        vo.setUntestedCount(Math.max(0, conceptCount - stats.size()));

        List<ReviewConceptStat> weak = new ArrayList<>();
        int totalAnswers = 0;
        int correctAnswers = 0;
        Set<String> tested = new HashSet<>();
        for (ReviewFocusStat stat : stats) {
            int total = stat.getTotal() == null ? 0 : stat.getTotal();
            int right = stat.getRightCount() == null ? 0 : stat.getRightCount();
            if (total <= 0 || stat.getFocus() == null) {
                continue;
            }
            totalAnswers += total;
            correctAnswers += right;
            tested.add(stat.getFocus());
            double rate = (double) right / total;
            String level = levelOf(total, rate);
            switch (level) {
                case "MASTERED" -> vo.setMasteredCount(vo.getMasteredCount() + 1);
                case "SHAKY" -> vo.setShakyCount(vo.getShakyCount() + 1);
                case "WEAK" -> vo.setWeakCount(vo.getWeakCount() + 1);
                default -> vo.setProbingCount(vo.getProbingCount() + 1);
            }
            if (!"MASTERED".equals(level)) {
                ReviewConceptStat item = new ReviewConceptStat();
                item.setName(stat.getFocus());
                item.setTotal(total);
                item.setCorrect(right);
                item.setRate(rate);
                item.setLevel(level);
                item.setLastAt(stat.getLastAt() == null ? "" : stat.getLastAt().format(TIME_FORMAT));
                weak.add(item);
            }
        }

        vo.setTotalAnswers(totalAnswers);
        vo.setCorrectAnswers(correctAnswers);
        vo.setCorrectRate(totalAnswers == 0 ? 0 : (double) correctAnswers / totalAnswers);

        // 薄弱优先看「错得多且测得少」的：同样 0%，测 2 次比测 8 次更可能是真的不会
        weak.sort(Comparator.comparingDouble(ReviewConceptStat::getRate)
                .thenComparing(Comparator.comparingInt(ReviewConceptStat::getTotal).reversed()));
        vo.setWeakConcepts(weak.stream().limit(MAX_WEAK_CONCEPTS).toList());

        List<String> untested = new ArrayList<>();
        for (String name : topology.nodes()) {
            if (!tested.contains(name)) {
                untested.add(name);
            }
            if (untested.size() >= MAX_UNTESTED_CONCEPTS) {
                break;
            }
        }
        vo.setUntestedConcepts(untested);

        // 掌握度按主题分组：平铺的薄弱清单只说「哪几个点不会」，按主题聚起来才能回答「这块是不是整体没吃透」
        GraphTopicsVO topicsVo = GraphTopicAlgorithm.cluster(topology);
        vo.setTopicStats(buildTopicStats(topicsVo, stats));

        log.info("掌握度 user={} 概念={} 已测={} 作答={} 正确率={}", userId, conceptCount,
                stats.size(), totalAnswers, String.format(Locale.ROOT, "%.2f", vo.getCorrectRate()));
        return vo;
    }

    /**
     * 把每概念的作答统计聚合到主题上。
     *
     * <p>主题归属来自标签传播聚簇的 assignments（概念→主题 id），聚簇是纯结构计算、
     * 结果可复现，不额外调 Neo4j。排序让「最该补的主题」排在前面：
     * 先按 薄弱+凑合 概念数降序，再按 size 降序；未归类（topicId=-1）排最后。
     */
    private static List<ReviewTopicStat> buildTopicStats(GraphTopicsVO topicsVo,
                                                         List<ReviewFocusStat> stats) {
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

        // 每主题的题数/对题数累加器，用于按「题目数」加权算主题正确率——
        // 测了 20 题的概念不该和测了 2 题的等权
        Map<Integer, int[]> totalsByTopic = new HashMap<>();
        for (ReviewFocusStat stat : stats) {
            int total = stat.getTotal() == null ? 0 : stat.getTotal();
            int right = stat.getRightCount() == null ? 0 : stat.getRightCount();
            if (total <= 0 || stat.getFocus() == null) {
                continue;
            }
            Integer topicId = assignments.getOrDefault(stat.getFocus(), -1);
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
            double rate = (double) right / total;
            switch (levelOf(total, rate)) {
                case "MASTERED" -> row.setMastered(row.getMastered() + 1);
                case "SHAKY" -> row.setShaky(row.getShaky() + 1);
                case "WEAK" -> row.setWeak(row.getWeak() + 1);
                default -> row.setProbing(row.getProbing() + 1);
            }
            int[] acc = totalsByTopic.computeIfAbsent(topicId, k -> new int[2]);
            acc[0] += total;
            acc[1] += right;
        }
        for (Map.Entry<Integer, int[]> e : totalsByTopic.entrySet()) {
            ReviewTopicStat row = byId.get(e.getKey());
            if (row != null) {
                int[] acc = e.getValue();
                row.setRate(acc[0] == 0 ? 0 : (double) acc[1] / acc[0]);
            }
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

    /**
     * 五档判定。样本不足 2 次不给「掌握/薄弱」，只记「测过一次」——
     * 4 选 1 蒙对一次就标成掌握，比不测更误导。
     */
    private static String levelOf(int total, double rate) {
        if (total <= 0) {
            return "PROBING";
        }
        if (total == 1) {
            return "PROBING";
        }
        if (rate >= 0.8) {
            return "MASTERED";
        }
        if (rate >= 0.4) {
            return "SHAKY";
        }
        return "WEAK";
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
