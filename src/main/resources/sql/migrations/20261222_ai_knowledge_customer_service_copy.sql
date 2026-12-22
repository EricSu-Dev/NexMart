-- 2.3 人工客服内置知识文案增量更新（仅更新 ai_knowledge 中唯一的内置「人工客服」记录）。
-- 适用对象：已执行 2.2.3 / 20261221 知识库种子同步、表中标题为「人工客服」的记录仍为 2.2.3 内置文案的数据库。
-- 全新空库无需本脚本，直接执行 ai_knowledge_schema.sql 与最新 ai_knowledge_seed.sql 即可。
-- 修改范围：仅当 title='人工客服' 在表中唯一，且 category/content/tags 与 2.2.3 内置值逐字节一致时，
--   才把 content/tags 更新为 2.3 文案并刷新 updated_at；保留 id、title、category、created_at 与 status（含禁用状态）。
--   标题缺失、同名多条、分类/正文/标签被人工修改过时一律跳过并输出核对清单，不覆盖、不删除、不新增。
-- 幂等性：可重复执行；首次执行 UPDATE 影响行数为 1，重复执行为 0，「人工客服」行内容与新版种子一致。
-- 前置条件：MySQL 8.0；必须在同一个 MySQL 会话中一次执行完整个文件（临时表为会话级）。
-- 执行方式：
--   mysql -h 127.0.0.1 -P 3306 -u <user> -p --default-character-set=utf8mb4 <database> < src/main/resources/sql/migrations/20261222_ai_knowledge_customer_service_copy.sql
-- 本脚本只维护关键词备用知识库 ai_knowledge，不重建向量索引 ai_rag_chunk；规则正文与种子更新后仍需管理员重建向量索引。

SET NAMES utf8mb4;

-- 1. 冻结执行前快照，作为唯一性与差异判断基线。
DROP TEMPORARY TABLE IF EXISTS tmp_cs_knowledge_snapshot;
CREATE TEMPORARY TABLE tmp_cs_knowledge_snapshot AS
SELECT id, title, category, content, tags, status FROM ai_knowledge;

-- 2. 目标/旧/新文案定义。
DROP TEMPORARY TABLE IF EXISTS tmp_cs_knowledge_target;
CREATE TEMPORARY TABLE tmp_cs_knowledge_target (
  target_title varchar(100) NOT NULL PRIMARY KEY,
  category varchar(50) NOT NULL,
  old_content text NOT NULL,
  old_tags varchar(255) NOT NULL,
  new_content text NOT NULL,
  new_tags varchar(255) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

INSERT INTO tmp_cs_knowledge_target
  (target_title, category, old_content, old_tags, new_content, new_tags)
VALUES (
  '人工客服',
  'customer_service',
  '在客服中心可以发送文字、表情、图片、商品卡片和订单卡片。遇到支付状态不一致、未收到商品、售后争议或 AI 助手无法确认的问题，可向人工客服说明情况，并附上相关订单卡片。请勿发送密码、支付口令或短信验证码。',
  '人工客服,客服中心,订单卡片,商品卡片,表情,支付状态,短信验证码,支付口令,售后争议,争议',
  '在「人工客服」页面可以发送文字、表情、图片、商品卡片和订单卡片。遇到支付状态不一致、未收到商品、售后争议或 AI 助手无法确认的问题，可向人工客服说明情况，并附上相关订单卡片。请勿发送密码、支付口令或短信验证码。',
  '人工客服,订单卡片,商品卡片,表情,支付状态,短信验证码,支付口令,售后争议,争议'
);

-- 3. 统计同名行数（兼容临时表在同一查询中只引用一次的限制）。
DROP TEMPORARY TABLE IF EXISTS tmp_cs_knowledge_titlecnt;
CREATE TEMPORARY TABLE tmp_cs_knowledge_titlecnt AS
SELECT title, COUNT(*) AS c FROM tmp_cs_knowledge_snapshot GROUP BY title;

-- 4. 执行前预览：确认目标记录存在、唯一且为可确认的旧内置文案。
SELECT 'PREVIEW' AS stage, s.id, s.title, s.category, s.status,
  LEFT(s.content, 40) AS content_head, LEFT(s.tags, 40) AS tags_head,
  CASE
    WHEN tc.c > 1 THEN '标题重名多条，将跳过'
    WHEN BINARY s.category = BINARY t.category
      AND BINARY s.content = BINARY t.new_content
      AND BINARY s.tags = BINARY t.new_tags THEN '已是新版文案，无需更新'
    WHEN BINARY s.category = BINARY t.category
      AND BINARY s.content = BINARY t.old_content
      AND BINARY s.tags = BINARY t.old_tags THEN '符合旧内置文案，可安全更新'
    ELSE '分类/正文/标签与旧内置文案不一致，将跳过'
  END AS preview_result
FROM tmp_cs_knowledge_target t
JOIN tmp_cs_knowledge_titlecnt tc ON BINARY tc.title = BINARY t.target_title
JOIN tmp_cs_knowledge_snapshot s ON BINARY s.title = BINARY t.target_title
ORDER BY s.id;

-- 5. 仅在标题唯一且旧值逐字节一致时更新正文与标签；保留 id/title/category/created_at/status。
START TRANSACTION;

UPDATE ai_knowledge k
JOIN tmp_cs_knowledge_snapshot s ON s.id = k.id
JOIN tmp_cs_knowledge_titlecnt tc ON BINARY tc.title = BINARY s.title
JOIN tmp_cs_knowledge_target t ON BINARY t.target_title = BINARY s.title
SET k.content = t.new_content,
    k.tags = t.new_tags,
    k.updated_at = CURRENT_TIMESTAMP
WHERE tc.c = 1
  AND BINARY k.title = BINARY t.target_title
  AND BINARY k.category = BINARY t.category
  AND BINARY s.category = BINARY t.category
  AND BINARY k.content = BINARY t.old_content
  AND BINARY s.content = BINARY t.old_content
  AND BINARY k.tags = BINARY t.old_tags
  AND BINARY s.tags = BINARY t.old_tags;

SELECT 'UPDATE 更新行数（首次应为 1，重复执行应为 0）' AS metric, ROW_COUNT() AS value;

COMMIT;

-- 6. 核对清单：无异常时目标行应为「一致（已是最新）」或「一致（本次已更新）」；其余结果需人工核对，脚本不会覆盖。
DROP TEMPORARY TABLE IF EXISTS tmp_cs_knowledge_after;
CREATE TEMPORARY TABLE tmp_cs_knowledge_after AS
SELECT id, title, category, content, tags, status FROM ai_knowledge;

-- MySQL 不允许在同一查询中多次引用同一张临时表，先单次汇总结论。
DROP TEMPORARY TABLE IF EXISTS tmp_cs_knowledge_result;
CREATE TEMPORARY TABLE tmp_cs_knowledge_result AS
SELECT t.target_title,
  COALESCE(tc.c, 0) AS old_rows,
  COUNT(DISTINCT a.id) AS current_rows,
  COALESCE(GROUP_CONCAT(DISTINCT a.status ORDER BY a.status), '') AS statuses,
  MAX(CASE WHEN a.id IS NOT NULL
    AND BINARY a.category = BINARY t.category
    AND BINARY a.content = BINARY t.new_content
    AND BINARY a.tags = BINARY t.new_tags THEN 1 ELSE 0 END) AS after_matches_new,
  MAX(CASE WHEN s.id IS NOT NULL
    AND BINARY s.category = BINARY t.category
    AND BINARY s.content = BINARY t.new_content
    AND BINARY s.tags = BINARY t.new_tags THEN 1 ELSE 0 END) AS before_matches_new
FROM tmp_cs_knowledge_target t
LEFT JOIN tmp_cs_knowledge_titlecnt tc ON BINARY tc.title = BINARY t.target_title
LEFT JOIN tmp_cs_knowledge_after a ON BINARY a.title = BINARY t.target_title
LEFT JOIN tmp_cs_knowledge_snapshot s ON BINARY s.title = BINARY t.target_title
GROUP BY t.target_title, tc.c;

SELECT 'CHECK' AS checklist, r.target_title, r.current_rows, r.statuses,
  CASE
    WHEN r.old_rows = 0 THEN '缺少人工客服内置记录，请人工核对（如旧标题仍为「人工客服能力」，请先执行 20261221 同步脚本）'
    WHEN r.old_rows > 1 THEN '标题重名多条，已跳过未改，请人工合并'
    WHEN r.after_matches_new = 1 AND r.before_matches_new = 1 THEN '一致（已是最新，未改动）'
    WHEN r.after_matches_new = 1 THEN '一致（本次已更新为最新文案）'
    ELSE '分类/正文/标签已被人工修改，保留原记录未覆盖，请人工核对'
  END AS check_result
FROM tmp_cs_knowledge_result r;

-- 7. 清理会话级临时表。
DROP TEMPORARY TABLE IF EXISTS tmp_cs_knowledge_result;
DROP TEMPORARY TABLE IF EXISTS tmp_cs_knowledge_after;
DROP TEMPORARY TABLE IF EXISTS tmp_cs_knowledge_titlecnt;
DROP TEMPORARY TABLE IF EXISTS tmp_cs_knowledge_target;
DROP TEMPORARY TABLE IF EXISTS tmp_cs_knowledge_snapshot;