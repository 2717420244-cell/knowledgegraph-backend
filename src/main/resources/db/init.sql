CREATE DATABASE IF NOT EXISTS knowledge_graph
    DEFAULT CHARACTER SET utf8mb4
    DEFAULT COLLATE utf8mb4_unicode_ci;

USE knowledge_graph;

CREATE TABLE IF NOT EXISTS sys_user (
                                        id          BIGINT PRIMARY KEY AUTO_INCREMENT,
                                        username    VARCHAR(64)  NOT NULL UNIQUE,
    password    VARCHAR(256) NOT NULL,
    email       VARCHAR(128),
    avatar_url  VARCHAR(512),
    deleted     TINYINT      DEFAULT 0 COMMENT '逻辑删除: 0-未删除, 1-已删除',
    created_at  DATETIME     DEFAULT CURRENT_TIMESTAMP,
    updated_at  DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_username (username)
    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 笔记表：存 Markdown 原文，解析后 status 由 draft 变为 parsed
CREATE TABLE IF NOT EXISTS note (
                                    id          BIGINT PRIMARY KEY AUTO_INCREMENT,
                                    user_id     BIGINT       NOT NULL COMMENT '属于哪个用户',
    title       VARCHAR(256) NOT NULL COMMENT '标题',
    content     LONGTEXT              COMMENT 'Markdown 原文',
    file_type   VARCHAR(16)  DEFAULT 'markdown' COMMENT 'markdown / pdf',
    status      VARCHAR(16)  DEFAULT 'draft' COMMENT 'draft-未解析 / parsing-解析中 / parsed-已解析 / archived-归档',
    parse_error VARCHAR(500) DEFAULT NULL COMMENT '上次自动解析失败的原因；解析成功后清空',
    content_hash CHAR(32)     DEFAULT '' COMMENT '正文 MD5，导入判重用（同一份文件导两次不会变成两篇）',
    source_url  VARCHAR(1024)         COMMENT '原文链接',
    deleted     TINYINT      DEFAULT 0 COMMENT '逻辑删除: 0-未删除, 1-已删除',
    created_at  DATETIME     DEFAULT CURRENT_TIMESTAMP,
    updated_at  DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_user_id (user_id),
    -- 只做普通索引，不做唯一索引：deleted 只有 0/1，唯一键会让「删掉再导入同一篇」撞键
    INDEX idx_user_hash (user_id, content_hash)
    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 问答会话表：一次「进入问答页」的问答都归在最新那个会话下
-- 现在就建表而不是把消息平铺一张表，是为了以后做多轮对话、多会话切换时不用改表结构
CREATE TABLE IF NOT EXISTS conversation (
                                            id          BIGINT PRIMARY KEY AUTO_INCREMENT,
                                            user_id     BIGINT       NOT NULL COMMENT '属于哪个用户',
    title       VARCHAR(128) DEFAULT '我的问答' COMMENT '会话标题',
    created_at  DATETIME     DEFAULT CURRENT_TIMESTAMP,
    updated_at  DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最近活跃时间，用于取最新会话',
    INDEX idx_user_id (user_id)
    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 消息表：一问一答两行。AI 那行存答案 + 依据快照 + 耗时，同时充当查询日志
-- 列名用 msg_role 而不是 role：ROLE 是 MySQL 8 的保留字
CREATE TABLE IF NOT EXISTS message (
                                       id              BIGINT PRIMARY KEY AUTO_INCREMENT,
                                       conversation_id BIGINT      NOT NULL COMMENT '所属会话',
                                       user_id         BIGINT      NOT NULL COMMENT '冗余一份，方便按用户取历史和清空',
    msg_role        VARCHAR(16) NOT NULL COMMENT 'user-提问 / ai-回答',
    content         LONGTEXT              COMMENT '问题原文或答案原文',
    sources_json    LONGTEXT              COMMENT 'AI 消息的依据快照 JSON: {paths, sources, hitEntities, hasEvidence}',
    has_evidence    TINYINT     DEFAULT 1 COMMENT '本次回答是否有图谱依据，0 表示走了拒答分支',
    latency_ms      INT                   COMMENT '本次问答耗时（毫秒），即查询日志',
    created_at      DATETIME    DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_conversation_id (conversation_id),
    INDEX idx_user_id (user_id)
    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 抽取 Prompt 自定义表：一个用户最多一行，没有行=用内置默认 Prompt
-- 存库而不是放配置文件，是为了改完立即生效、不用重启服务
CREATE TABLE IF NOT EXISTS extraction_prompt (
    id          BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id     BIGINT   NOT NULL COMMENT '属于哪个用户',
    content     TEXT     NOT NULL COMMENT '完整的 system prompt 文本',
    created_at  DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at  DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_user_id (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 复习作答表：掌握度测量的唯一数据来源
-- 只记「谁在什么时候对哪条关系选了什么、对没过」，不存题面：
-- 题库随图谱变化而现生成，历史成绩不会因为改出题规则而失真
-- focus 是掌握度归属的概念（关系/方向题=主语，多跳题=中间节点），聚合只按它分组，
-- 否则同一道题会同时抬高两端概念的分数
CREATE TABLE IF NOT EXISTS review_record (
    id            BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id       BIGINT       NOT NULL COMMENT '属于哪个用户',
    question_key  VARCHAR(512) NOT NULL COMMENT '题目指纹 type|subject|relation|object|mid，用于近期去重',
    question_type VARCHAR(16)  NOT NULL COMMENT 'RELATION / DIRECTION / MULTIHOP',
    focus         VARCHAR(128) NOT NULL COMMENT '掌握度归属的概念',
    subject       VARCHAR(128) NOT NULL,
    relation      VARCHAR(32)  NOT NULL,
    object        VARCHAR(128) NOT NULL,
    mid           VARCHAR(128)          COMMENT '多跳题的中间节点',
    chosen        VARCHAR(255) NOT NULL COMMENT '用户选中的选项 key',
    correct       TINYINT      NOT NULL COMMENT '1 对 / 0 错',
    created_at    DATETIME     DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_user_focus (user_id, focus),
    INDEX idx_user_created (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 人工纠错登记表：修 F-10（人工纠错被重新解析覆盖）
-- 图谱页的删边/改类型/删点/合并成功后在这里留一条「用户表达过的意图」；
-- 重新解析写图之前用它过滤模型输出：删过的不写回、合并过的重定向到目标名。
-- 为什么放 MySQL 不放 Neo4j 属性：被删的节点会被 DETACH DELETE 物理清掉，属性没地方挂
CREATE TABLE IF NOT EXISTS graph_correction (
    id          BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id     BIGINT       NOT NULL COMMENT '属于哪个用户',
    kind        VARCHAR(16)  NOT NULL COMMENT 'EDGE_DELETE / NODE_DELETE / NODE_MERGE',
    source      VARCHAR(128) NOT NULL COMMENT '边三要素之一 / 被删实体名 / 被合并实体名',
    relation    VARCHAR(32)           COMMENT '仅 EDGE_DELETE：被删（或被改掉）的关系类型',
    target      VARCHAR(128)          COMMENT '仅 EDGE_DELETE：边的目标实体名',
    merged_into VARCHAR(128)          COMMENT '仅 NODE_MERGE：合并目标实体名',
    created_at  DATETIME     DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_user (user_id),
    INDEX idx_user_kind (user_id, kind)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
