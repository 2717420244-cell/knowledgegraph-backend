// ============================================================
// 一次性升级脚本：图谱从「全局共享」改为「按用户隔离」
// ------------------------------------------------------------
// 在 Neo4j Browser / cypher-shell 里整体执行一次即可，之后不用再跑。
//
// 背景：
//   旧版本 Concept / Person / Event 只按 name 全局 MERGE，节点没有 ownerId。
//   新版本去重键是 (name, ownerId)，所有查询都要求 n.ownerId = 当前用户。
//   因此旧节点在新版里「看不见但还在」，会一直占着 name。
//
// 本脚本做两件事：
//   1. 删掉旧的全库唯一约束（否则新节点按 (name, ownerId) MERGE 时，
//      会被旧的 name 唯一约束拦住）；
//   2. 删掉所有没有 ownerId 的实体节点与 Document 节点。
//
// 删完之后到 MySQL 里把笔记状态改回 draft（见文件末尾），
// 再在页面上重新解析 —— 重新解析会按新规则（带 ownerId）重建图谱。
// ============================================================

// 1. 旧约束（存在才删，名字按早期手动创建时的写法）
DROP CONSTRAINT concept_name IF EXISTS;
DROP CONSTRAINT person_name IF EXISTS;
DROP CONSTRAINT event_name IF EXISTS;

// 2. 清掉没有归属的旧节点（连带关系一起删）
MATCH (n)
WHERE n.ownerId IS NULL
DETACH DELETE n;

// 3. 复合唯一约束由应用启动时的 Neo4jSchemaInitializer 自动创建，
//    这里可以不写；手工建的话是：
// CREATE CONSTRAINT concept_name_owner IF NOT EXISTS
//   FOR (n:Concept) REQUIRE (n.name, n.ownerId) IS UNIQUE;
// CREATE CONSTRAINT person_name_owner IF NOT EXISTS
//   FOR (n:Person) REQUIRE (n.name, n.ownerId) IS UNIQUE;
// CREATE CONSTRAINT event_name_owner IF NOT EXISTS
//   FOR (n:Event) REQUIRE (n.name, n.ownerId) IS UNIQUE;

// 4. MySQL 侧：把已解析的笔记改回 draft，让它们可以被重新解析
//    （在 MySQL 客户端里执行下面这句，不在 Neo4j 里执行）
// UPDATE note SET status = 'draft' WHERE status = 'parsed';
