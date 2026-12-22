# 人工客服内置知识文案增量更新说明（2.3）

适用范围：已部署 2.2.3 并执行过 `20261221_ai_knowledge_seed_sync.sql` 的数据库。此时 `ai_knowledge` 中内置的「人工客服」记录仍是旧文案；2.3 的规则文档与 `ai_knowledge_seed.sql` 已改为「在「人工客服」页面可以发送…」并同步调整标签。

全新空库无需本脚本，直接按 `README.md` 顺序执行 `ai_knowledge_schema.sql` 与最新 `ai_knowledge_seed.sql` 即可（新种子已包含最新人工客服正文）。不要重跑 2.2.1 或 2.2.3 的旧迁移脚本；本脚本只处理旧库中尚未更新的人工客服内置文案。

本脚本只维护关键词备用知识库表 `ai_knowledge`，不读写向量索引表 `ai_rag_chunk`；向量索引升级仍是独立步骤。

## 1. 执行前检查与备份

```sql
-- 确认表结构与目标记录（应只有一条 title='人工客服'）
SHOW CREATE TABLE ai_knowledge;
SELECT id, title, category, status, LEFT(content, 40) AS content_head, LEFT(tags, 60) AS tags_head
FROM ai_knowledge WHERE title = '人工客服' ORDER BY id;
```

记录现有记录与行数，并用逻辑备份保留回滚点，确认备份文件已生成且非空：

```bash
mysqldump -h <host> -P <port> -u <user> -p \
  --single-transaction --default-character-set=utf8mb4 \
  <database> ai_knowledge > ai_knowledge_backup_$(date +%Y%m%d_%H%M%S).sql
```

若目标库当前仍是旧标题「人工客服能力」，说明尚未执行 20261221 同步脚本，请先完成上一步同步再执行本脚本。

## 2. 执行方式

脚本使用会话级临时表，**必须在同一个 MySQL 会话中一次执行完整个文件**，不要拆成多次连接执行。

```bash
mysql -h <host> -P <port> -u <user> -p --default-character-set=utf8mb4 \
  <database> < src/main/resources/sql/migrations/20261222_ai_knowledge_customer_service_copy.sql
```

也可在已连接的客户端中先 `USE <database>`，再执行：

```sql
SOURCE src/main/resources/sql/migrations/20261222_ai_knowledge_customer_service_copy.sql;
```

## 3. 预期输出与判读

- **PREVIEW 行**：首次执行应为 `符合旧内置文案，可安全更新`；重复执行应为 `已是新版文案，无需更新`。
- **UPDATE 更新行数**：首次应为 `1`，重复执行应为 `0`。
- **CHECK 行**：首次执行后应为 `一致（本次已更新为最新文案）`；重复执行后应为 `一致（已是最新，未改动）`。`current_rows` 应为 `1`。

出现以下结果说明脚本已按冲突保护跳过，需人工核对，不会覆盖或删除任何数据：

| check_result | 含义与处理 |
| --- | --- |
| `缺少人工客服内置记录，请人工核对…` | 表中没有 `title='人工客服'` 的行。可能记录被改名或删除，或仍停留在「人工客服能力」旧标题；确认来源后人工处理或先执行 20261221 脚本。 |
| `标题重名多条，已跳过未改，请人工合并` | 存在多条同名「人工客服」记录。需人工确认保留哪一条并合并后再执行。 |
| `分类/正文/标签已被人工修改，保留原记录未覆盖，请人工核对` | 行仍唯一，但 `category`、`content` 或 `tags` 已不是旧内置值。脚本未覆盖人工内容；确认要采用新版文案时人工修改，或把三项恢复为旧内置值后重新执行。 |

## 4. 幂等、保留范围与冲突保护

- 可重复执行；第二次执行 `PREVIEW` 为“已是新版文案”，`UPDATE` 影响行数为 `0`，`CHECK` 为“一致（已是最新，未改动）”，数据稳定。
- 仅当 `title='人工客服'` 在表中唯一，且执行时行的 `category`、`content`、`tags` 与 2.2.3 内置旧值逐字节一致时，才更新 `content`、`tags` 与 `updated_at`。
- 保留 `id`、`title`、`category`、`created_at`、`status`；原本 `status=0` 的禁用记录更新后仍为禁用，不会擅自启用。
- 自定义记录、其他 15 条章节、重名记录、人工修改过的记录均不删除、不覆盖；不整表清空、不重复导入整份种子。

## 5. 回滚指引

优先使用第 1 步的逻辑备份整体恢复（恢复后，备份之后新增或修改的数据会丢失；如已有新改动请先单独导出当前表）：

```bash
mysql -h <host> -P <port> -u <user> -p --default-character-set=utf8mb4 <database> < ai_knowledge_backup_xxx.sql
```

若只需定向回滚本次文案，且「人工客服」仍唯一、内容仍为新版，可执行：

```sql
UPDATE ai_knowledge
SET content = '在客服中心可以发送文字、表情、图片、商品卡片和订单卡片。遇到支付状态不一致、未收到商品、售后争议或 AI 助手无法确认的问题，可向人工客服说明情况，并附上相关订单卡片。请勿发送密码、支付口令或短信验证码。',
    tags = '人工客服,客服中心,订单卡片,商品卡片,表情,支付状态,短信验证码,支付口令,售后争议,争议',
    updated_at = CURRENT_TIMESTAMP
WHERE title = '人工客服'
  AND category = 'customer_service'
  AND content = '在「人工客服」页面可以发送文字、表情、图片、商品卡片和订单卡片。遇到支付状态不一致、未收到商品、售后争议或 AI 助手无法确认的问题，可向人工客服说明情况，并附上相关订单卡片。请勿发送密码、支付口令或短信验证码。'
  AND tags = '人工客服,订单卡片,商品卡片,表情,支付状态,短信验证码,支付口令,售后争议,争议'
  AND (SELECT c FROM (SELECT COUNT(*) AS c FROM ai_knowledge WHERE title = '人工客服') t) = 1;
```

定向回滚后请检查 `ROW_COUNT()` 为 `1`；若不是，说明记录已被改动或出现重名，应改用备份恢复并人工核对。

## 6. 与向量索引重建的先后关系

1. 部署包含新版 `rag/nexmart-rules.md`、`ai_knowledge_seed.sql` 与本迁移脚本的后端包。
2. 先核对旧库状态：确认已完成 2.2.1/2.2.3 迁移且不要重跑旧脚本；按第 1 步备份并检查唯一「人工客服」记录后，执行本脚本更新关键词备用知识库（只影响向量不可用时的关键词回退）。
3. 关键词增量与向量索引互相独立。本脚本完成后，由管理员调用 `POST /api/admin/ai/rag/reindex` 单独重建 RAG 索引，再调用 `GET /api/admin/ai/rag/status` 并抽查检索接口，逐章核对 16 章及「人工客服」章节正文，确认已由“在客服中心可以发送……”更新为“在「人工客服」页面可以发送……”；不能只核对分块数量等于 16。
4. 人工客服正文/标签只影响知识库与检索资料；AI 搜索中商品型号若只存在于规格字段、未出现在商品名称或可检索文本中仍可能搜不到，需在发布说明中如实告知。