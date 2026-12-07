package com.pkq.knowledgegraph.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.output.Response;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.neo4j.core.Neo4jClient;
import org.springframework.stereotype.Service;
import com.pkq.knowledgegraph.mapper.NoteMapper;
import com.pkq.knowledgegraph.model.entity.Note;
import com.pkq.knowledgegraph.model.vo.GraphPath;
import com.pkq.knowledgegraph.model.vo.RelationPath;
import com.pkq.knowledgegraph.model.vo.SourceRef;
import com.pkq.knowledgegraph.model.vo.ChatResponse;
import com.pkq.knowledgegraph.model.vo.ChatTurn;

import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class GraphRagService {

    private final ChatLanguageModel chatLanguageModel;
    private final StreamingChatLanguageModel streamingChatLanguageModel;
    private final Neo4jClient neo4jClient;
    private final ObjectMapper objectMapper;
    private final NoteMapper noteMapper;
    private final ChunkIndex chunkIndex;

    /** 进 Prompt 的链路条数：8 条足够覆盖问题，30 条只会稀释注意力 */
    private static final int MAX_PROMPT_CHAINS = 8;
    /** 回给前端列表的链路条数（按分数排序后的前 N 条） */
    private static final int MAX_RESPONSE_CHAINS = 15;
    /** 两跳检索时每个实体最多收集多少条链路 */
    private static final int CHAINS_PER_ENTITY = 20;
    /** 三跳检索时每个实体最多收集多少条（路径更长，条数要收窄） */
    private static final int DEPTH3_CHAINS_PER_ENTITY = 15;
    /** 两跳链路少于此值时补跑一轮三跳：跨主题问题常常需要三个中间概念才连得上 */
    private static final int MIN_CHAINS_BEFORE_DEPTH3 = 12;

    /** 只从实体节点出发找链路（Document 是记录来源用的，不是知识概念） */
    private static final String ENTITY_LABEL_PREDICATE =
            "any(l IN labels(start) WHERE l IN ['Concept', 'Person', 'Event'])";
    /** 同上，变量名换成 n，供「按问题文本回查实体」使用 */
    private static final String ENTITY_LABEL_PREDICATE_N =
            "any(l IN labels(n) WHERE l IN ['Concept', 'Person', 'Event'])";
    /** 每篇笔记最多取几段原文进 Prompt */
    private static final int MAX_SNIPPETS_PER_NOTE = 2;
    /** Prompt 里原文片段的总字数上限，防止撑爆上下文 */
    private static final int MAX_SNIPPET_CHARS_IN_PROMPT = 1200;

    /** 最多带几轮上文进 Prompt（再多收益递减，只是多烧 token） */
    public static final int HISTORY_TURNS = 3;
    /** 上文里每个答案保留多少字（完整答案可达数百字，全部塞进去会挤掉图谱依据） */
    private static final int HISTORY_ANSWER_MAX = 400;
    /** 上文里每个问题保留多少字 */
    private static final int HISTORY_QUESTION_MAX = 120;

    /** 语义召回取几段原文并入来源 */
    private static final int VECTOR_TOP_K = 5;
    /**
     * 语义召回的「够相关」下限，单位是余弦。
     *
     * <p>0.45 是在 24 条人工标注问题上量出来的（12 条库内 / 12 条库外）：
     * 库内问题最高分 0.47—0.70（中位 0.64），库外 0.24—0.64（中位 0.39）。
     * 两侧在 0.45—0.50 之间重叠，所以**分数只做初筛**，真正的判据是下面的词面重合 ——
     * 库外最高分 0.64 的那个问题（"Kubernetes 的 Pod 和 Deployment 有什么区别"）
     * 与片段没有任何共同实词，被词面这一道拦下。</p>
     */
    private static final double VECTOR_MIN_SCORE = 0.45;

    /**
     * 通用二字词：它们在问题里表达「问什么」，不表达「问的是谁」。
     *
     * <p>第一版只用停用字过滤，结果「Kubernetes 的 Pod 和 Deployment 有什么区别」
     * 因为和一篇文章里的「区别」二字重合被判成有据 —— 关键词是「区别」，不是主题。
     * 这类词单独列出来，避免把问句模板当成主题。</p>
     */
    private static final Set<String> GENERIC_BIGRAMS = Set.of(
            "区别", "不同", "关系", "联系", "影响", "作用", "好处", "优点", "缺点", "原理",
            "原因", "方面", "内容", "问题", "方法", "步骤", "过程", "情况", "特点", "定义",
            "概念", "比较", "对比", "优劣", "差异", "是什么", "有哪些", "怎么办", "为什么");

    /**
     * 停用字：含有这些字的二字组（"什么""怎么""的是"）在任何句子里都出现，
     * 拿来判相关等于没判。
     */
    private static final Set<Character> STOP_CHARS = Set.of(
            '的', '了', '是', '有', '在', '和', '与', '也', '就', '都', '而', '及', '或',
            '什', '么', '怎', '为', '吗', '呢', '吧', '这', '那', '个', '些', '如', '何',
            '我', '你', '他', '她', '它', '们', '会', '能', '可', '以', '要', '不', '很');


    /** 来源总数上限：图谱来源 + 语义片段太多会把 Prompt 篇幅全吃掉 */
    private static final int MAX_SOURCES = 8;

    /** 图谱无依据且没有上文时的固定话术：不调生成模型，避免无依据编造 */
    private static final String REFUSAL_ANSWER = "未在知识图谱中找到与问题相关的信息。"
            + "请先解析相关笔记，或换个与已有关联概念相关的问题。";

    private static final String ENTITY_PROMPT = """
            你是知识图谱问答系统的实体识别模块。
            从用户的问题中提取出涉及的知识实体名称，只输出 JSON，不要解释。

            输出格式：
            {"entities": ["RAG", "微调"]}

            规则：
            1. 只提取问题中明确提到的或语义直接相关的实体，不要扩展
            2. 实体名尽量简洁，2 到 10 个字
            3. 最多提取 5 个
            4. 如果问题里没有明确实体，返回空数组
            """;

    /**
     * 检索阶段的产物。
     *
     * @param response 已经填好链路、来源、命中实体与 hasEvidence 的响应（此时还没有答案）
     * @param prompt   已经拼好的生成用 Prompt；needsLlm=false 时为空
     * @param needsLlm false 表示「图谱无依据且无上文」，正确答案是固定拒答话术，不该调模型
     */
    public record PreparedAnswer(ChatResponse response, String prompt, boolean needsLlm) {
    }

    /**
     * GraphRAG 主流程（单轮）：问题 → 抽实体 → 图谱检索 → 查来源 → 组装上下文 → LLM 生成
     */
    public ChatResponse answer(Long userId, String question) {
        return answer(userId, question, List.of());
    }

    /**
     * GraphRAG 主流程（带多轮上文）：
     * 问题 + 历史 → 抽实体 → 图谱检索 → 查来源 → 组装上下文 → LLM 生成
     *
     * @param history 同一会话最近几轮问答，按时间正序；为空表示单轮问答
     */
    public ChatResponse answer(Long userId, String question, List<ChatTurn> history) {
        PreparedAnswer prepared = prepare(userId, question, history);
        ChatResponse response = prepared.response();
        if (!prepared.needsLlm()) {
            return response;
        }
        response.setAnswer(chatLanguageModel.generate(prepared.prompt()));
        log.info("问答完成: 链路={}, 关系={}, 来源={}, 上文={}, 图谱依据={}",
                response.getChains().size(), response.getPaths().size(), response.getSources().size(),
                response.isUsedHistory() ? 1 : 0, response.isHasEvidence());
        return response;
    }

    /**
     * 检索阶段：问题 → 抽实体（含兜底回查）→ 图谱检索 → 打分 → 查来源 → 定位片段 → 拼 Prompt。
     *
     * <p>从 {@link #answer} 里拆出来的唯一目的是流式：检索只要几百毫秒，生成要几秒，
     * 拆开之后就能「检索完先把依据推给用户，再一个字一个字地推答案」。
     * 非流式路径依旧走 {@link #answer}，两段拼回去的行为与拆分前完全一致。</p>
     */
    public PreparedAnswer prepare(Long userId, String question, List<ChatTurn> history) {
        List<ChatTurn> turns = history == null ? List.of() : history;
        ChatResponse response = new ChatResponse();
        response.setUsedHistory(!turns.isEmpty());

        // 1. 从问题里定位入口实体。追问（"它的缺点呢"）本身没有实体，
        //    所以把上一轮问题一起交给抽取器，否则检索必然为空
        List<String> entities = extractEntitiesFromQuestion(entityQueryFor(question, turns));
        if (entities.isEmpty()) {
            // 抽取器偶尔会把「分块大小应该怎么选」这类问题判成"没有知识点实体"，
            // 直接拒答的话，图谱里明明有「分块」却答不出来。兜底用问题原文回查图谱，
            // 取最长匹配的前 3 个名字，避免「分」这种单字噪声。
            entities = matchEntitiesInGraph(question, userId);
            if (!entities.isEmpty()) {
                log.info("实体抽取为空，按问题文本回查图谱命中: {}", entities);
            }
        }
        response.setHitEntities(entities);
        log.info("从问题识别出实体: {}, 上文轮数={}", entities, turns.size());

        // 2. 图谱检索：先两跳，链路太少时补三跳；再按命中实体/关系强度/枢纽/跳数打分排序。
        //    排序是必须的：Cypher 返回顺序取决于实体抽取顺序，枢纽实体会把真正相关的链路挤到后面
        // F-11：命中实体先经别名词典展开再检索——问「LLM」也能从「大语言模型」出发建链路
        // F-13：把原始问句也交给打分器——「谁依赖 X」类反向问法识别后，入边链路排前面
        List<String> queryEntities = expandQueryEntities(entities, userId);
        Map<String, Integer> degrees = loadDegrees(userId);
        List<GraphPath> candidates = collectChains(queryEntities, userId);
        List<GraphPath> chains = PathScorer.rank(candidates, queryEntities, degrees, MAX_RESPONSE_CHAINS, question);
        List<RelationPath> paths = flattenEdges(chains);
        response.setChains(chains);
        response.setPaths(paths);

        // 3. 收集路径里涉及的所有节点名
        Set<String> nodeNames = new LinkedHashSet<>();
        for (RelationPath p : paths) {
            nodeNames.add(p.getSource());
            nodeNames.add(p.getTarget());
        }

        // 4. 查来源笔记，并把命中实体在正文里定位成原文片段（轻量句级溯源）
        //    包成 ArrayList：下面语义召回还要往里加来源，List.of() 是不可变的
        response.setSources(new ArrayList<>(findSources(nodeNames, userId)));
        fillSnippets(response.getSources(), userId);

        // 4.5 语义召回：图谱只认实体名，「文本里提到了、但抽取没连成边」的内容图谱召不回。
        //     并联一条向量通路补这块，命中片段并入 sources。
        //     注意过滤条件有两个：分数过阈值 + 与问题有词面重合。
        //     只用分数不行 —— 实测 24 条标注问题上，「Kubernetes 的 Pod 和 Deployment 有什么区别」
        //     对着一篇讲 Harness 的笔记拿到 0.69，比多数真相关问题还高：问句措辞的相似度
        //     盖过了主题差异。词面重合这一道把「问法像」和「内容真的相关」分开，
        //     代价是纯别名（问「智能体」图里存「Agent」）召不回 —— 那是别名词典要解决的事（F-11）。
        List<ChunkIndex.Hit> vectorHits = chunkIndex.search(userId, question, VECTOR_TOP_K);
        double vectorTopScore = vectorHits.isEmpty() ? 0d : vectorHits.get(0).score();
        List<ChunkIndex.Hit> groundedHits = vectorHits.stream()
                .filter(hit -> hit.score() >= VECTOR_MIN_SCORE)
                .filter(hit -> sharesTerm(question, hit.text()))
                .toList();
        mergeVectorSources(response.getSources(), groundedHits);
        response.setVectorHitCount(vectorHits.size());
        response.setVectorTopScore(round3(vectorTopScore));

        // 5. 依据强度判定（F-12）：图谱有链路只代表「图里有这条边」，不代表「边和问题相关」——
        //    问「红烧肉收汁的温度」也会撞上真实概念「温度」拿到十几条链路。
        //    强依据 = 链路与向量语义互相印证；只有一条腿 = 弱依据（照常作答，但如实降级标识）
        boolean hasGraphEvidence = !paths.isEmpty();
        boolean hasVectorEvidence = !groundedHits.isEmpty();
        String evidenceLevel = EvidenceGate.level(hasGraphEvidence, hasVectorEvidence, vectorTopScore);
        boolean hasEvidence = !EvidenceGate.NONE.equals(evidenceLevel);
        response.setHasEvidence(hasEvidence);
        response.setEvidenceLevel(evidenceLevel);
        if (!hasEvidence) {
            // 5.1 没有上文：和以前一样直接明说，不调 LLM。
            //     图谱查不到还让模型答，答案全靠通用知识却仍带「引用来源」框，
            //     观感上像是有溯源的 —— 这是最危险的一种幻觉。
            if (turns.isEmpty()) {
                response.setAnswer(REFUSAL_ANSWER);
                log.info("图谱与语义都无命中，直接拒答: question={}, 语义最高分={}", question, vectorTopScore);
                return new PreparedAnswer(response, null, false);
            }
            // 5.2 有上文：追问本就可能检索不到新实体（"那它的缺点呢"），
            //     继续生成，但 Prompt 里限定只能依据对话历史作答，并说明「依据来自上文」
            log.info("图谱与语义都无命中，但有 {} 轮上文，改为依据上文作答: question={}", turns.size(), question);
        }

        // 6. 组装上下文（生成放到调用方：非流式一次性 generate，流式交给 StreamingChatLanguageModel）
        String prompt = buildPrompt(question, chains, response.getSources(), turns,
                hasEvidence, hasGraphEvidence, evidenceLevel);
        log.info("检索完成: 实体={}, 链路={}, 关系={}, 来源={}(语义片段={}), 上文={}, 依据={}({}/{}), 语义最高分={}",
                entities.size(), chains.size(), paths.size(), response.getSources().size(), vectorHits.size(),
                turns.size(), evidenceLevel, hasGraphEvidence, hasEvidence, response.getVectorTopScore());
        return new PreparedAnswer(response, prompt, true);
    }

    /**
     * 流式问答：检索 → 推 meta → 逐 token 推 delta → 推 done。
     *
     * <p>两条特殊路径，都是为了不骗人：</p>
     * <ul>
     *   <li>图谱无依据且无上文：不调模型，直接把拒答话术当一个 delta 推完。
     *       既保持了「它会说没有」这个核心行为，又省掉三秒钟的白等。</li>
     *   <li>图谱无依据但有上文：照常生成，但 Prompt 已限定「只能依据对话历史作答」，
     *       且 hasEvidence 仍为 false，前端不会显示溯源区。</li>
     * </ul>
     *
     * <p>方法本身在调用线程里同步跑完检索段，模型的回调在 LangChain4j 的线程里执行，
     * 因此 {@code done}/{@code error} 可能晚于本方法返回 —— 调用方不能在本方法后面直接关流。</p>
     */
    public void answerStream(Long userId, String question, List<ChatTurn> history, AnswerStreamSink sink) {
        long startedAt = System.currentTimeMillis();
        List<ChatTurn> turns = history == null ? List.of() : history;

        PreparedAnswer prepared = prepare(userId, question, turns);
        ChatResponse response = prepared.response();

        // 依据先于文字到达：前端可以立刻把「命中实体 / 关系链路 / 引用来源」渲染出来
        sink.meta(response);

        if (!prepared.needsLlm()) {
            sink.delta(response.getAnswer());
            sink.done(response, System.currentTimeMillis() - startedAt);
            return;
        }

        StringBuilder answer = new StringBuilder();
        streamingChatLanguageModel.generate(prepared.prompt(), new StreamingResponseHandler<AiMessage>() {
            @Override
            public void onNext(String token) {
                answer.append(token);
                sink.delta(token);
            }

            @Override
            public void onComplete(Response<AiMessage> ignored) {
                response.setAnswer(answer.toString());
                long elapsed = System.currentTimeMillis() - startedAt;
                log.info("问答流式完成: 链路={}, 关系={}, 来源={}, 答案长度={}, 耗时={}ms",
                        response.getChains().size(), response.getPaths().size(),
                        response.getSources().size(), answer.length(), elapsed);
                sink.done(response, elapsed);
            }

            @Override
            public void onError(Throwable error) {
                log.warn("流式生成失败: {}", error.getMessage());
                sink.error(error);
            }
        });
    }

    /**
     * 组装实体抽取的输入。
     *
     * <p>追问里常常只有指代词（"它的缺点呢"），单看这一句抽不出实体；
     * 拼上上一轮问题后，同一次模型调用就能把话题实体带出来，不额外增加调用次数。
     */
    private String entityQueryFor(String question, List<ChatTurn> history) {
        if (history.isEmpty()) {
            return question;
        }
        String previous = history.get(history.size() - 1).question();
        return "上一轮问题：" + oneLine(previous, HISTORY_QUESTION_MAX) + "\n当前问题：" + question;
    }

    private List<String> extractEntitiesFromQuestion(String question) {
        try {
            String raw = chatLanguageModel.generate(ENTITY_PROMPT + "\n\n问题：" + question);
            JsonNode node = objectMapper.readTree(cleanJson(raw));
            List<String> result = new ArrayList<>();
            for (JsonNode e : node.path("entities")) {
                String name = e.asText().trim();
                if (!name.isEmpty()) {
                    result.add(name);
                }
            }
            return result;
        } catch (Exception e) {
            log.warn("实体识别失败，降级为整句匹配: {}", e.getMessage());
            return List.of(question);
        }
    }

    /**
     * 从命中实体出发，按完整链路取关系（最多两跳）。
     *
     * <p>之前是 {@code UNWIND relationships(path)} 把路径拍平成边集，丢掉顺序后
     * 「RAG -[依赖]-> 向量检索 -[相关]-> Embedding」变成三条互不相干的边，
     * 模型无法判断哪个是中间环节。这里改为按整条链路返回、按链路文本去重。
     */
    /**
     * 从命中实体出发收集链路：先两跳；链路太少（&lt; {@link #MIN_CHAINS_BEFORE_DEPTH3}）再补一轮三跳。
     *
     * <p>为什么固定两跳不够：跨主题问题（"vLLM 为什么快"）要经过
     * 量化 → 显存 → 并发 这样三个中间概念才连得上，两跳只能摸到"邻居的邻居"。
     * 为什么又不常驻三跳：三跳路径数是两跳的一个数量级，全量返回会把真正相关的短链挤下去，
     * 也让 Prompt 变长。所以用「链路太少才补」这个条件来控制代价。
     */
    private List<GraphPath> collectChains(List<String> entities, Long userId) {        List<GraphPath> chains = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        collectChains(entities, 2, CHAINS_PER_ENTITY, userId, chains, seen);
        if (chains.size() < MIN_CHAINS_BEFORE_DEPTH3) {
            int twoHop = chains.size();
            collectChains(entities, 3, DEPTH3_CHAINS_PER_ENTITY, userId, chains, seen);
            log.info("两跳链路仅 {} 条，补跑三跳后共 {} 条", twoHop, chains.size());
        }
        return chains;
    }

    private void collectChains(List<String> entities, int hops, int limit, Long userId,
                               List<GraphPath> chains, Set<String> seen) {
        // F-07 修复：实体名不再作为模式匹配条件，改到 WHERE 里做大小写无关比较。
        // 原写法 {name: $name} 是大小写敏感的等值匹配，LLM 抽出的 'harness'
        // 匹配不到图谱里的 'Harness'，导致有据可查却返回"图谱无此概念"。
        // 代价：toLower() 使 name 索引失效退化为扫描，本项目实体量级（百级）无感知；
        // 若数据量上到十万级，应改为写入时存 nameKey + 建索引（见缺陷记录 F-07 方案 B）。
        String cypher = """
                MATCH path = (start {ownerId: $ownerId})-[*1..%d]-(other)
                WHERE toLower(trim(start.name)) = toLower(trim($name))
                  AND %s
                  AND all(x IN nodes(path) WHERE x.ownerId = $ownerId)
                RETURN [n IN nodes(path) | coalesce(n.name, n.title, '')] AS nodes,
                       [r IN relationships(path) |
                        type(r) + '|' +
                        coalesce(startNode(r).name, startNode(r).title, '') + '|' +
                        coalesce(endNode(r).name, endNode(r).title, '')] AS rels
                LIMIT $limit
                """.formatted(hops, ENTITY_LABEL_PREDICATE);
        for (String name : entities) {
            try {
                neo4jClient.query(cypher)
                        .bind(name).to("name")
                        .bind(userId).to("ownerId")
                        .bind(limit).to("limit")
                        .fetch()
                        .all()
                        .forEach(row -> addChain(chains, seen, row.get("nodes"), row.get("rels")));
            } catch (Exception e) {
                log.warn("实体 [{}] 子图提取失败（{} 跳）: {}", name, hops, e.getMessage());
            }
        }
    }

    /**
     * F-11：把命中实体展开成「别名候选集」再交给子图提取。
     *
     * <p>入图时 {@link EntityNormalizer} 已经把「LLM」统一成「大语言模型」，
     * 但问题文本里出现的是别名，{@link #collectChains} 的等值匹配召不回。
     * 这里把每个命中实体经词典展开成同组全部写法，再用一条 Cypher 与图里
     * 实际存在的节点求交集——词典只负责「哪些写法算同一个东西」，
     * 图里有没有这个节点以数据库为准，避免把词典当事实（图里不存在
     * 「检索增强生成」节点时，不该拿它去撑链路、稀释打分）。
     *
     * <p>打分也用展开后的名字集：链路里的节点名是图里的规范名，
     * 用别名集打分反而全部 miss（hitCount=0），排序会退化。
     */
    private List<String> expandQueryEntities(List<String> entities, Long userId) {
        if (entities == null || entities.isEmpty()) {
            return entities == null ? List.of() : entities;
        }
        Set<String> candidates = new LinkedHashSet<>();
        for (String hit : entities) {
            if (hit == null || hit.isBlank()) continue;
            candidates.add(hit);
            candidates.addAll(EntityNormalizer.expandAliases(hit));
        }
        if (candidates.size() == entities.size()) {
            return entities; // 词典没展开出任何新写法，直接用原列表
        }
        try {
            // 图里的实体名一次性取回（本项目百级），在 Java 侧用与词典同一把尺子
            // （EntityNormalizer.comparisonKey）比对——不在 Cypher 里重写去标点逻辑，
            // 免得两处实现又只改一处（F-07 的老毛病）
            Set<String> keys = candidates.stream()
                    .map(EntityNormalizer::comparisonKey)
                    .filter(k -> !k.isEmpty())
                    .collect(java.util.stream.Collectors.toSet());
            List<String> matched = new ArrayList<>();
            neo4jClient.query("""
                            MATCH (n {ownerId: $ownerId})
                            WHERE %s
                            RETURN DISTINCT trim(n.name) AS name
                            """.formatted(ENTITY_LABEL_PREDICATE_N))
                    .bind(userId).to("ownerId")
                    .fetch()
                    .all()
                    .forEach(row -> {
                        Object name = row.get("name");
                        if (name == null) return;
                        String n = String.valueOf(name);
                        if (!n.isBlank() && keys.contains(EntityNormalizer.comparisonKey(n))) {
                            matched.add(n);
                        }
                    });
            // 兜底并入原始命中：命中集本来就出自图谱，正常情况下一定在交集里；
            // Neo4j 抽风时至少不丢已有证据
            Set<String> result = new LinkedHashSet<>(matched);
            result.addAll(entities);
            if (result.size() > entities.size()) {
                log.info("别名展开: {} -> {}", entities, result);
            }
            return new ArrayList<>(result);
        } catch (Exception e) {
            log.warn("别名实体展开失败，退回原始命中实体: {}", e.getMessage());
            return entities;
        }
    }

    /**
     * 一次查出所有实体度数，供链路打分用。
     *
     * <p>不逐条链路查度数：那是 O(链路数) 次数据库往返。这里一次返回全部节点（本项目百级），
     * 在内存里当查表用；查失败也只影响「枢纽加成」这一项，不能让问答整体失败。
     */
    private Map<String, Integer> loadDegrees(Long userId) {
        Map<String, Integer> degrees = new HashMap<>();
        try {
            neo4jClient.query("""
                            MATCH (n {ownerId: $ownerId})
                            WHERE %s
                            RETURN toLower(trim(n.name)) AS key, COUNT { (n)--() } AS degree
                            """.formatted(ENTITY_LABEL_PREDICATE_N))
                    .bind(userId).to("ownerId")
                    .fetch()
                    .all()
                    .forEach(row -> {
                        Object key = row.get("key");
                        Object degree = row.get("degree");
                        if (key != null && degree instanceof Number number) {
                            degrees.put(String.valueOf(key).trim(), number.intValue());
                        }
                    });
        } catch (Exception e) {
            log.warn("实体度数统计失败，链路打分忽略枢纽加成: {}", e.getMessage());
        }
        return degrees;
    }

    /**
     * 实体抽取为空的兜底：拿问题原文回图谱里找「问题中包含了哪些实体名」。
     *
     * <p>只在抽取器返回空数组时触发。取最长的 3 个匹配，避免短词（"分""图"）抢在前面；
     * 长度 &lt; 2 的名字直接排除。这条兜底处理不了"问题里没直说但语义相关"的情况，
     * 那是抽取器的职责，所以它只兜底、不替代。
     *
     * <p>F-11：匹配在 Java 侧做——除了「问题包含实体名」，还认「问题包含实体名的
     * 任一别名」（问「LLM 是什么」能命中图里的「大语言模型」）。词典与入图侧
     * 共用 {@link EntityNormalizer}，两处一把尺子。
     */
    private List<String> matchEntitiesInGraph(String question, Long userId) {
        if (question == null || question.isBlank()) {
            return List.of();
        }
        try {
            String questionKey = EntityNormalizer.comparisonKey(question);
            List<String> matched = new ArrayList<>();
            neo4jClient.query("""
                            MATCH (n {ownerId: $ownerId})
                            WHERE %s
                              AND size(trim(n.name)) >= 2
                            RETURN DISTINCT trim(n.name) AS name
                            """.formatted(ENTITY_LABEL_PREDICATE_N))
                    .bind(userId).to("ownerId")
                    .fetch()
                    .all()
                    .forEach(row -> {
                        Object name = row.get("name");
                        if (name == null) return;
                        String n = String.valueOf(name);
                        String key = EntityNormalizer.comparisonKey(n);
                        if (key.isEmpty() || !questionKey.contains(key)) {
                            // 原名没命中时再看别名：问题写「LLM」、图里存「大语言模型」
                            boolean aliasHit = EntityNormalizer.expandAliases(n).stream()
                                    .anyMatch(form -> form.length() >= 2 && questionKey.contains(form));
                            if (!aliasHit) {
                                return;
                            }
                        }
                        matched.add(n);
                    });
            // 原实现靠 Cypher ORDER BY size DESC LIMIT 3；改 Java 侧后语义保持一致
            return matched.stream()
                    .sorted((a, b) -> Integer.compare(b.length(), a.length()))
                    .limit(3)
                    .toList();
        } catch (Exception e) {
            log.warn("问题文本回查实体失败: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 解析一行 Cypher 结果（nodes=[A,B,C]、rels=["TYPE|A|B","TYPE|C|B"]），拼成链路并去重。
     *
     * <p>F-08 修复：无向匹配 {@code -[*1..2]-} 得到的路径，边是按「存储方向」返回的，
     * 而路径是按「遍历方向」排列的，两者可能相反。早期实现直接把边数组按顺序串成
     * {@code A -[R]-> B -[R2]-> C}，两跳路径里九成以上会拼出图谱中并不存在的边
     * （例：Agent 有两条出边，却被拼成 {@code Harness -[DEPENDS_ON]-> 大语言模型}）。
     *
     * <p>现在以 {@code nodes} 为路径骨架，逐跳判断边是正向还是反向；任何一跳对不上，
     * 整条链路直接丢弃——链路中间有一个洞，拼出来的就是谎言。
     */
    private void addChain(List<GraphPath> chains, Set<String> seen, Object nodesRaw, Object relsRaw) {
        if (!(nodesRaw instanceof Collection<?> nodeRows) || !(relsRaw instanceof Collection<?> relRows)
                || relRows.isEmpty()) {
            return;
        }
        List<String> nodes = new ArrayList<>(nodeRows.size());
        for (Object node : nodeRows) {
            nodes.add(String.valueOf(node).trim());
        }
        // 边数必须正好比节点数少一，否则这条路径的结构已经不完整
        if (nodes.size() != relRows.size() + 1) {
            return;
        }

        List<RelationPath> edges = new ArrayList<>(relRows.size());
        int hop = 0;
        for (Object item : relRows) {
            String[] parts = String.valueOf(item).split("\\|", -1);
            if (parts.length != 3) {
                return;
            }
            String relation = parts[0].trim();
            String storedFrom = parts[1].trim();
            String storedTo = parts[2].trim();
            String from = nodes.get(hop);
            String to = nodes.get(hop + 1);
            if (from.isEmpty() || to.isEmpty() || from.equals(to)) {
                return;
            }
            // CONTAINS 是「笔记包含实体」的记录边，属于来源信息，不是知识关系
            if ("CONTAINS".equals(relation)) {
                return;
            }
            boolean forward;
            if (storedFrom.equals(from) && storedTo.equals(to)) {
                forward = true;
            } else if (storedFrom.equals(to) && storedTo.equals(from)) {
                forward = false;
            } else {
                // 这一跳在图谱里并不存在，整条链路不可信
                return;
            }
            edges.add(new RelationPath(from, relation, to, forward));
            hop++;
        }
        if (edges.isEmpty()) {
            return;
        }
        GraphPath chain = GraphPath.of(edges);
        if (seen.add(chain.getText())) {
            chains.add(chain);
        }
    }

    /** 链路拍平成边（去重后仍按发现顺序），给前端表格和来源节点集合用 */
    private List<RelationPath> flattenEdges(List<GraphPath> chains) {
        Map<String, RelationPath> unique = new LinkedHashMap<>();
        for (GraphPath chain : chains) {
            for (RelationPath edge : chain.getEdges()) {
                // F-08：同一条边可能被正、反两个方向各遍历一次，落表前统一翻回存储方向再去重
                RelationPath stored = edge.isForward()
                        ? edge
                        : new RelationPath(edge.getTarget(), edge.getRelation(), edge.getSource(), true);
                unique.putIfAbsent(stored.toText(), stored);
            }
        }
        return new ArrayList<>(unique.values());
    }

    /**
     * 给每条来源补上「命中的原文片段」。
     *
     * <p>图谱只记了实体与关系，答案要能落到具体句子才算溯源；
     * 这里用实体名在正文里做字符串定位，不需要分块表与向量库。
     */
    private void fillSnippets(List<SourceRef> sources, Long userId) {
        for (SourceRef ref : sources) {
            if (ref.getNoteId() == null) {
                continue;
            }
            try {
                Note note = noteMapper.selectById(ref.getNoteId());
                if (note == null || note.getContent() == null || note.getContent().isBlank()) {
                    continue;
                }
                // 双保险：图谱已按 ownerId 过滤，这里再核一次笔记归属，
                // 避免历史上共享池时期留下的脏边把别人的正文带进 Prompt
                if (note.getUserId() != null && !note.getUserId().equals(userId)) {
                    log.warn("跳过非本人笔记的片段定位: noteId={}, owner={}, current={}",
                            ref.getNoteId(), note.getUserId(), userId);
                    continue;
                }
                List<SnippetLocator.Snippet> hits =
                        SnippetLocator.locate(note.getContent(), ref.getRelatedEntities(), MAX_SNIPPETS_PER_NOTE);
                if (hits.isEmpty()) {
                    continue;
                }

                // 最多两段，按命中实体数排序后的顺序拼接（前端用 blockquote 换行显示）
                List<String> texts = new ArrayList<>();
                List<String> matched = new ArrayList<>();
                for (SnippetLocator.Snippet hit : hits) {
                    texts.add(hit.text());
                    for (String entity : hit.matchedEntities()) {
                        if (!matched.contains(entity)) {
                            matched.add(entity);
                        }
                    }
                }
                ref.setSnippet(String.join("\n", texts));
                ref.setSnippetStart(hits.get(0).start());
                ref.setMatchedEntities(matched);

                int related = ref.getRelatedEntities() == null ? 0 : ref.getRelatedEntities().size();
                ref.setScore(related == 0 ? 0d
                        : Math.round(matched.size() * 100.0 / related) / 100.0);
            } catch (Exception e) {
                log.warn("笔记 [{}] 片段定位失败: {}", ref.getNoteId(), e.getMessage());
            }
        }
    }

    /**
     * 把语义召回的片段并入来源列表。
     *
     * <p>同一篇笔记如果图谱和向量都命中了，标成 {@code both} 并保留图谱那次的实体信息 ——
     * 用户关心的是「这篇笔记相关」，而不是「它被哪条通路找到两次」。</p>
     */
    private void mergeVectorSources(List<SourceRef> sources, List<ChunkIndex.Hit> hits) {
        if (hits == null || hits.isEmpty()) {
            return;
        }
        Map<Long, SourceRef> byNote = new LinkedHashMap<>();
        for (SourceRef source : sources) {
            if (source.getNoteId() != null) {
                byNote.put(source.getNoteId(), source);
            }
        }
        for (ChunkIndex.Hit hit : hits) {
            SourceRef existing = byNote.get(hit.noteId());
            if (existing != null) {
                existing.setFrom("both");
                if (existing.getSnippet() == null || existing.getSnippet().isBlank()) {
                    existing.setSnippet(hit.text());
                    existing.setSnippetStart(hit.start());
                }
                existing.setScore(Math.max(existing.getScore(), round3(hit.score())));
                continue;
            }
            if (sources.size() >= MAX_SOURCES) {
                break;
            }
            SourceRef reference = new SourceRef();
            reference.setNoteId(hit.noteId());
            reference.setNoteTitle(hit.noteTitle());
            reference.setFrom("vector");
            reference.setSnippet(hit.text());
            reference.setSnippetStart(hit.start());
            reference.setScore(round3(hit.score()));
            sources.add(reference);
            byNote.put(hit.noteId(), reference);
        }
    }

    private static double round3(double value) {
        return Math.round(value * 1000) / 1000d;
    }

    /**
     * 问题与片段有没有共同实词。
     *
     * <p>英文/数字按整词比（"vllm" 命中 "vLLM 与推理服务"），中文按二字组比并跳过停用字
     * （"什么""怎么""的是"这类不构成实词）。命中的条件是「至少一个」，不做比例 ——
     * 片段只有三百字，覆盖率门槛会把「只提到一个实词但正是答案」的片段误杀。</p>
     */
    private static boolean sharesTerm(String question, String text) {
        if (question == null || text == null) {
            return false;
        }
        String q = question.toLowerCase(Locale.ROOT);
        String t = text.toLowerCase(Locale.ROOT);
        for (String token : q.split("[^a-z0-9_.+-]+")) {
            if (token.length() >= 2 && t.contains(token)) {
                return true;
            }
        }
        for (String segment : q.split("[^\\u4e00-\\u9fa5]+")) {
            for (int i = 0; i + 2 <= segment.length(); i++) {
                if (STOP_CHARS.contains(segment.charAt(i)) || STOP_CHARS.contains(segment.charAt(i + 1))) {
                    continue;
                }
                String bigram = segment.substring(i, i + 2);
                if (GENERIC_BIGRAMS.contains(bigram)) {
                    continue;
                }
                if (t.contains(bigram)) {
                    return true;
                }
            }
        }
        return false;
    }

    private List<SourceRef> findSources(Set<String> nodeNames, Long userId) {
        if (nodeNames.isEmpty()) {
            return List.of();
        }

        List<SourceRef> sources = new ArrayList<>();
        neo4jClient.query("""
                        MATCH (d:Document {ownerId: $ownerId})-[:CONTAINS]->(n {ownerId: $ownerId})
                        WHERE n.name IN $names
                        RETURN DISTINCT d.id AS noteId, d.title AS title, collect(n.name) AS entities
                        """)
                .bind(new ArrayList<>(nodeNames)).to("names")
                .bind(userId).to("ownerId")
                .fetch()
                .all()
                .forEach(row -> {
                    SourceRef ref = new SourceRef();
                    Object id = row.get("noteId");
                    if (id != null) {
                        ref.setNoteId(Long.valueOf(String.valueOf(id)));
                    }
                    ref.setNoteTitle(String.valueOf(row.get("title")));
                    Object ents = row.get("entities");
                    if (ents instanceof Collection<?> list) {
                        ref.setRelatedEntities(list.stream().map(String::valueOf).toList());
                    }
                    sources.add(ref);
                });
        return sources;
    }

    private String buildPrompt(String question, List<GraphPath> chains, List<SourceRef> sources,
                               List<ChatTurn> history, boolean hasEvidence, boolean hasGraphEvidence,
                               String evidenceLevel) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是一个知识图谱问答助手。请基于下面从知识图谱中检索到的信息回答用户的问题。\n\n");

        sb.append("【知识图谱中的关系链路】\n");
        if (chains.isEmpty()) {
            sb.append("（未检索到相关链路）\n");
        } else {
            chains.stream().limit(MAX_PROMPT_CHAINS).forEach(c -> sb.append(c.getText()).append('\n'));
        }

        sb.append("\n【相关笔记原文】\n");
        if (sources.isEmpty()) {
            sb.append("（未找到相关笔记）\n");
        } else {
            int budget = MAX_SNIPPET_CHARS_IN_PROMPT;
            for (SourceRef s : sources) {
                // 语义召回的来源没有「相关实体」，硬拼会出现「（涉及：）」
                boolean hasEntities = s.getRelatedEntities() != null && !s.getRelatedEntities().isEmpty();
                sb.append("- 《").append(s.getNoteTitle()).append("》");
                if (hasEntities) {
                    sb.append("（涉及：").append(String.join("、", s.getRelatedEntities())).append("）");
                } else if ("vector".equals(s.getFrom())) {
                    sb.append("（语义召回）");
                }
                sb.append('\n');
                String snippet = s.getSnippet();
                if (snippet == null || snippet.isBlank() || budget <= 0) {
                    continue;
                }
                if (snippet.length() > budget) {
                    snippet = snippet.substring(0, budget) + "…";
                }
                sb.append("  原文：").append(snippet).append('\n');
                budget -= snippet.length();
            }
        }

        // 上文放在问题前面：模型读到问题之前，先知道「我们刚才在聊什么」
        String historyBlock = PromptHistory.render(history, HISTORY_TURNS, HISTORY_QUESTION_MAX, HISTORY_ANSWER_MAX);
        if (!historyBlock.isEmpty()) {
            sb.append('\n').append(historyBlock);
        }

        sb.append("\n【用户问题】\n").append(question).append('\n');

        List<String> rules = new ArrayList<>();
        rules.add("优先使用上面图谱中的关系链路和笔记原文作答");
        rules.add("图谱信息不足时，可以结合你的知识补充，但要明确说明\"以下内容来自通用知识\"");
        if (EvidenceGate.WEAK.equals(evidenceLevel)) {
            // F-12：弱依据 = 检索到的材料与问题的相关性没有得到两条通路互相印证。
            // 实测这种情况下模型往往能自己识破（「笔记里没有谈红烧肉的内容」），
            // 但必须显式要求它先核对主题，否则它可能顺着蹭词链路硬答
            rules.add("注意：检索到的材料可能只是与问题个别词语重合（如问题里的普通词恰好是图谱概念名），"
                    + "先判断材料主题与问题是否真的相关；不相关就在回答开头明确说明"
                    + "\"图谱与笔记中没有与问题主题相关的内容\"，再视情况用通用知识回答");
        }
        if (!hasEvidence && !history.isEmpty()) {
            rules.add("本轮没有检索到图谱依据：只能依据【对话历史】作答，"
                    + "开头注明\"依据来自上文\"，不要编造图谱中不存在的事实");
        } else if (!hasGraphEvidence) {
            // 只有语义召回的原文、没有关系链路：明确告诉模型「别推断关系」，
            // 否则它会从两段原文里"顺出来"一条图里根本不存在的关系（正是 F-08 那类问题）
            rules.add("本轮没有检索到图谱关系链路，只有原文片段：只依据原文回答，"
                    + "不要推断片段之外的实体关系");
            if (!history.isEmpty()) {
                rules.add("用户的问题可能依赖【对话历史】里的指代（如\"它\"\"这个\"），先结合上文理解再作答");
            }
        } else if (!history.isEmpty()) {
            rules.add("用户的问题可能依赖【对话历史】里的指代（如\"它\"\"这个\"），先结合上文理解再作答");
        }
        rules.add("回答控制在 300 字以内，条理清晰");
        if (hasGraphEvidence) {
            rules.add("回答结束后，另起一行列出你参考了图谱中的哪些实体，格式：【参考实体】RAG、向量检索");
        }

        // 编号动态生成：有没有上文、有没有依据，条目数不同，写死会出现「1 2 4 5」
        sb.append("\n【回答要求】\n");
        for (int i = 0; i < rules.size(); i++) {
            sb.append(i + 1).append(". ").append(rules.get(i)).append('\n');
        }

        return sb.toString();
    }

    /** 压成单行并截断：历史答案里的换行/空白会把 Prompt 的结构搅乱 */
    private String oneLine(String text, int max) {
        return PromptHistory.oneLine(text, max);
    }

    /** 剥掉 ``` 围栏，截出纯 JSON */
    private String cleanJson(String raw) {
        String json = raw.trim();
        if (json.startsWith("```")) {
            json = json.replaceAll("^```[a-zA-Z]*\\s*", "").replaceAll("```\\s*$", "").trim();
        }
        int start = json.indexOf('{');
        int end = json.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new IllegalArgumentException("返回内容中找不到 JSON");
        }
        return json.substring(start, end + 1);
    }
}