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
    source_url  VARCHAR(1024)         COMMENT '原文链接',
    deleted     TINYINT      DEFAULT 0 COMMENT '逻辑删除: 0-未删除, 1-已删除',
    created_at  DATETIME     DEFAULT CURRENT_TIMESTAMP,
    updated_at  DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_user_id (user_id)
    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;