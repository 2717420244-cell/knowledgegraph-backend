package com.pkq.knowledgegraph.doc;

import java.util.List;
import java.util.Set;

/**
 * 接口清单：所有对外接口的唯一登记处。
 *
 * 不用 springdoc 的原因很实际：这台机器拿不到外网 Maven 仓库，
 * 新依赖下载不下来（离线仓库里没有 springdoc）。与其为一个纯展示功能
 * 卡住整个功能清单，不如手写一份最小但真实可用的 OpenAPI 文档：
 * 导出的 openapi.json 可以直接被 Apifox / Postman / Swagger Editor 导入。
 *
 * 代价是新增接口时必须在这里补一行，否则文档会漏 —— 所以 ApiDocTest
 * 会比对「登记数量」与「控制器里的映射数量」，漏登记直接让测试失败。
 */
public final class ApiCatalog {

    public static final String TITLE = "KnowledgeGraph GraphRAG API";
    public static final String VERSION = "1.0.0";    public static final String DESCRIPTION = """
            个人知识库的「笔记 → 图谱 → 问答」应用接口。
            除 /api/auth/** 与 /api/docs/** 外，均需在请求头携带 Authorization: Bearer <token>。
            业务错误统一放在响应体 code 字段里（HTTP 状态码通常仍为 200），
            401 未登录、429 限流、409 解析中会由前端弹对应提示。
            """;

    /** 一个接口的描述。secured=false 表示白名单接口 */
    public record Endpoint(String method, String path, String tag, String summary,
                           boolean secured, List<String> params, String body) {
    }

    private static final List<Endpoint> ENDPOINTS = List.of(
            // 认证
            new Endpoint("POST", "/api/auth/register", "认证", "注册新用户", false, List.of(),
                    "username, password, email?"),
            new Endpoint("POST", "/api/auth/login", "认证", "登录并返回 JWT", false, List.of(),
                    "username, password"),

            // 笔记
            new Endpoint("GET", "/api/notes", "笔记", "分页查询当前用户的笔记", true,
                    List.of("page=1", "size=10", "keyword"), null),
            new Endpoint("POST", "/api/notes", "笔记", "新建笔记（status=draft，需再触发解析）", true, List.of(),
                    "title, content"),
            new Endpoint("POST", "/api/notes/import", "笔记", "上传 .md / .txt 文件导入为笔记（≤1MB，建好后需再调解析）", true,
                    List.of(), "multipart/form-data: file"),
            new Endpoint("GET", "/api/notes/{id}", "笔记", "查询单篇笔记详情", true,
                    List.of("id"), null),
            new Endpoint("PUT", "/api/notes/{id}", "笔记", "更新笔记内容", true,
                    List.of("id"), "title, content"),
            new Endpoint("DELETE", "/api/notes/{id}", "笔记", "删除笔记，同时清掉它在图谱里的痕迹", true,
                    List.of("id"), null),
            new Endpoint("GET", "/api/notes/search", "笔记", "按关键词搜索笔记", true,
                    List.of("q"), null),
            new Endpoint("POST", "/api/notes/{id}/parse", "笔记", "解析笔记：抽取实体关系写入图谱（5 分钟内同正文走缓存）", true,
                    List.of("id"), null),
            new Endpoint("GET", "/api/notes/{id}/graph", "笔记", "单篇笔记贡献的图谱：它抽出的实体 + 一跳外连邻居（external=true）", true,
                    List.of("id"), null),

            // 图谱
            new Endpoint("GET", "/api/graph/overview", "图谱", "全图概览（截断至 300 个实体，返回 totalNodes / truncated）", true,
                    List.of("limit=300"), null),
            new Endpoint("GET", "/api/graph/subgraph", "图谱", "以某实体为中心展开子图", true,
                    List.of("name", "depth=2"), null),
            new Endpoint("GET", "/api/graph/node", "图谱", "单个实体详情（含邻居）", true,
                    List.of("name"), null),
            new Endpoint("GET", "/api/graph/search", "图谱", "按名称搜索实体", true,
                    List.of("q"), null),
            new Endpoint("GET", "/api/graph/stats", "图谱", "统计看板数据（节点/关系/孤立节点/标签分布）", true,
                    List.of(), null),
            new Endpoint("GET", "/api/graph/gaps", "图谱", "知识缺口：悬空概念 / 被提到却没连 / 割点 / 知识碎片（纯结构计算）", true,
                    List.of(), null),
            new Endpoint("GET", "/api/graph/topics", "图谱", "主题聚簇：标签传播把概念分成 N 个主题，含每主题 top 概念、跨主题桥、概念→主题映射（纯结构计算，结果可复现）", true,
                    List.of(), null),
            new Endpoint("GET", "/api/graph/path", "图谱", "学习路径：以目标概念为终点，沿 DEPENDS_ON 反向找前置知识并按依赖分层排序（Tarjan 缩点，纯结构计算）", true,
                    List.of("target"), null),
            new Endpoint("GET", "/api/graph/relations", "图谱", "可选的关系类型（纠错时改类型用）", true,
                    List.of(), null),
            new Endpoint("GET", "/api/graph/export", "图谱", "全量图导出（不截断；概览为渲染性能截断到 300，导出要完整数据）", true,
                    List.of(), null),
            new Endpoint("PATCH", "/api/graph/edge", "图谱", "改一条关系的类型（三要素定位：起点 + 原类型 + 终点）", true,
                    List.of(), "source, relation, target, newRelation"),
            new Endpoint("DELETE", "/api/graph/edge", "图谱", "删除一条关系", true,
                    List.of("source", "relation", "target"), null),
            new Endpoint("DELETE", "/api/graph/node", "图谱", "删除一个实体节点及其所有关系", true,
                    List.of("name"), null),
            new Endpoint("POST", "/api/graph/node/merge", "图谱", "合并重复实体（关系重连并去重，返回重连条数）", true,
                    List.of(), "from, to"),

            // 问答
            new Endpoint("POST", "/api/chat", "问答", "GraphRAG 问答：返回答案 + 关系链路 + 引用来源与原文片段", true,
                    List.of(), "question"),
            new Endpoint("POST", "/api/chat/stream", "问答",
                    "GraphRAG 问答（SSE 流式）：先推依据（链路/来源/命中实体），再逐片段推答案，最后推会话 id 与耗时", true,
                    List.of(), "question"),
            new Endpoint("POST", "/api/chat/baseline", "问答",
                    "实验基线：mode=vector 为朴素文本 RAG（B2，切块 + 向量召回 + 生成，不经过知识图谱），"
                            + "mode=llm 为裸模型（B1，不给任何笔记）", true,
                    List.of("mode=vector"), "question"),
            new Endpoint("GET", "/api/chat/history", "问答", "最近的问答历史（一问一答，含依据快照与耗时）", true,
                    List.of("limit=10"), null),
            new Endpoint("DELETE", "/api/chat/history", "问答", "清空当前用户的问答历史", true,
                    List.of(), null),
            new Endpoint("GET", "/api/chat/conversations", "问答", "会话列表（最近活跃倒序，含消息数）", true,
                    List.of(), null),
            new Endpoint("GET", "/api/chat/conversations/{id}", "问答", "某个会话里的全部问答", true,
                    List.of("id"), null),
            new Endpoint("PATCH", "/api/chat/conversations/{id}", "问答", "重命名会话", true,
                    List.of("id"), "title"),
            new Endpoint("DELETE", "/api/chat/conversations/{id}", "问答", "删除会话及其消息", true,
                    List.of("id"), null),

            // 设置
            new Endpoint("GET", "/api/prompt/extraction", "设置", "当前生效的抽取 Prompt + 内置默认值", true,
                    List.of(), null),
            new Endpoint("PUT", "/api/prompt/extraction", "设置", "保存自定义抽取 Prompt（20—4000 字符）", true,
                    List.of(), "content"),
            new Endpoint("DELETE", "/api/prompt/extraction", "设置", "恢复内置默认抽取 Prompt", true,
                    List.of(), null),

            // 复习（掌握度测量）
            new Endpoint("GET", "/api/review/session", "复习",
                    "出一轮复习题（关系类型 / 方向 / 多跳），题面与选项来自图谱结构，答案不下发（只发加密凭据）；"
                            + "focus 可指定只考某个概念的相关关系，不足时放宽并在 hint 里说明", true,
                    List.of("size=20", "focus?", "target?"), null),
            new Endpoint("GET", "/api/review/plan", "复习",
                    "复习计划：测过多少、还差多少、待巩固队列与下一步建议（规则生成，不调模型）", true,
                    List.of(), null),
            new Endpoint("POST", "/api/review/answer", "复习",
                    "提交一道题的答案：返回对错、正确答案、解释与出处笔记 id（三要素由题目凭据解密，正误由服务端重算）", true,
                    List.of(), "token, chosen"),
            new Endpoint("GET", "/api/review/mastery", "复习",
                    "掌握度地图：薄弱 / 待巩固 / 掌握 / 待测的概念分布与薄弱概念清单", true,
                    List.of(), null),

            // 个人中心
            new Endpoint("GET", "/api/user/me", "个人中心", "当前登录用户的资料（不含密码）", true,
                    List.of(), null),
            new Endpoint("PUT", "/api/user/profile", "个人中心", "修改邮箱与头像地址", true,
                    List.of(), "email?, avatarUrl?"),
            new Endpoint("PUT", "/api/user/password", "个人中心", "修改密码（需验原密码）", true,
                    List.of(), "oldPassword, newPassword"),
            new Endpoint("DELETE", "/api/user/me", "个人中心", "注销账号（逻辑删除，Token 下一请求失效）", true,
                    List.of(), null),

            // 文档自身
            new Endpoint("GET", "/api/docs", "文档", "可读的接口文档页面", false, List.of(), null),
            new Endpoint("GET", "/api/docs/openapi.json", "文档", "OpenAPI 3.0 文档（可导入 Apifox / Postman）", false,
                    List.of(), null)
    );

    private ApiCatalog() {
    }

    public static List<Endpoint> endpoints() {
        return ENDPOINTS;
    }

    public static List<String> tags() {
        return ENDPOINTS.stream().map(Endpoint::tag).distinct().toList();
    }

    public static Set<String> paths() {
        return ENDPOINTS.stream().map(Endpoint::path).collect(java.util.stream.Collectors.toSet());
    }
}
