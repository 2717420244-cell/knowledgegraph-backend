package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.mapper.ReviewRecordMapper;
import com.pkq.knowledgegraph.model.vo.ReviewFocusStat;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;

/**
 * 掌握度聚合的唯一口径。
 *
 * <p>掌握度地图、复习计划、学习路径三处都要「某个概念测了几次、对了几次、算哪个档位」。
 * 如果每处各写一份 levelOf，迟早会出现「同一个概念在复习页显示待巩固、在路径页显示掌握」——
 * 这类不一致比算错更难发现，所以聚合只在这里做一次。
 *
 * <p>本类只读，不写库，也不调用大模型。
 */
@Service
@RequiredArgsConstructor
public class MasteryQuery {

    public static final String WEAK = "WEAK";
    public static final String SHAKY = "SHAKY";
    public static final String MASTERED = "MASTERED";
    public static final String PROBING = "PROBING";
    /** 图里有、但一次都没测过 */
    public static final String UNTESTED = "UNTESTED";

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final ReviewRecordMapper reviewRecordMapper;

    /** 一个概念的掌握度快照（不可变） */
    public record Mastery(String name, int total, int correct, double rate, String level, String lastAt) {

        public boolean mastered() {
            return MASTERED.equals(level);
        }

        /** 非掌握（薄弱/凑合/样本不足）都算「还该练」 */
        public boolean needsPractice() {
            return !mastered();
        }
    }

    /**
     * 概念 → 掌握度。没测过的概念不会出现在结果里（调用方按「未测」补默认值）。
     */
    public Map<String, Mastery> byConcept(Long userId) {
        Map<String, Mastery> map = new HashMap<>();
        for (ReviewFocusStat stat : reviewRecordMapper.statsByFocus(userId)) {
            if (stat.getFocus() == null || stat.getTotal() == null || stat.getTotal() <= 0) {
                continue;
            }
            int total = stat.getTotal();
            int right = stat.getRightCount() == null ? 0 : stat.getRightCount();
            double rate = (double) right / total;
            map.put(stat.getFocus(), new Mastery(stat.getFocus(), total, right, rate,
                    levelOf(total, rate), stat.getLastAt() == null ? "" : stat.getLastAt().format(TIME_FORMAT)));
        }
        return map;
    }

    /**
     * 五档判定。样本不足 2 次不给「掌握/薄弱」，只记「测过一次」——
     * 4 选 1 蒙对一次就标成掌握，比不测更误导。
     */
    public static String levelOf(int total, double rate) {
        if (total <= 1) {
            return PROBING;
        }
        if (rate >= 0.8) {
            return MASTERED;
        }
        if (rate >= 0.4) {
            return SHAKY;
        }
        return WEAK;
    }
}
