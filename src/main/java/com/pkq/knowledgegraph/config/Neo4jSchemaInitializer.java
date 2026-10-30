package com.pkq.knowledgegraph.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.neo4j.core.Neo4jClient;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 启动时校准 Neo4j 的唯一约束。
 *
 * <p>图谱改成按用户隔离后，实体的去重键从 {@code name} 变成 {@code (name, ownerId)}。
 * 如果库里还留着旧的全库唯一约束（{@code concept_name} 只约束 name），
 * {@code MERGE (n:Concept {name, ownerId})} 依然会按 name 抢同一个节点 ——
 * 用户隔离等于没做，而且两个用户先后解析同名概念时第二个会直接失败。
 *
 * <p>所以这里做两件事：
 * <ol>
 *   <li>把旧约束 DROP 掉（存在才删，用 {@code IF EXISTS}）；</li>
 *   <li>建复合唯一约束（三个实体标签各一条，{@code IF NOT EXISTS} 保证幂等）。</li>
 * </ol>
 *
 * <p>失败只记 warn 不阻断启动：Neo4j 暂时连不上时，应用仍然能起来处理
 * "图谱部分不可用"的场景，等它恢复后下次启动会重试。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class Neo4jSchemaInitializer implements ApplicationRunner {

    private final Neo4jClient neo4jClient;

    /** 实体标签，和 Neo4jGraphService.ENTITY_LABELS 保持一致 */
    private static final List<String> ENTITY_LABELS = List.of("Concept", "Person", "Event");

    /** 历史遗留的、只约束 name 的约束名 */
    private static final List<String> LEGACY_CONSTRAINTS =
            List.of("concept_name", "person_name", "event_name");

    @Override
    public void run(ApplicationArguments args) {
        for (String name : LEGACY_CONSTRAINTS) {
            run("DROP CONSTRAINT " + name + " IF EXISTS");
        }
        for (String label : ENTITY_LABELS) {
            // 约束名用小写 + 下划线，和 Neo4j 默认约定一致
            run(String.format(
                    "CREATE CONSTRAINT %s_name_owner IF NOT EXISTS "
                            + "FOR (n:%s) REQUIRE (n.name, n.ownerId) IS UNIQUE",
                    label.toLowerCase(), label));
        }
        log.info("Neo4j 约束已校准：实体按 (name, ownerId) 唯一");
    }

    private void run(String cypher) {
        try {
            neo4jClient.query(cypher).run();
        } catch (Exception e) {
            log.warn("执行约束语句失败（不影响启动）: {} -> {}", cypher, e.getMessage());
        }
    }
}
