# AI 客服关键词备用知识库增量同步说明（旧 10 章种子 → 新 16 章种子）

适用对象：已经执行过旧版 `ai_knowledge_schema.sql` 与旧版 `ai_knowledge_seed.sql`（10 条内置记录）的数据库。

全新空库不需要本脚本，直接按 `README.md` 的顺序执行 `ai_knowledge_schema.sql` 与新版 `ai_knowledge_seed.sql` 即可得到 16 条章节记录。

本脚本只维护关键词备用知识库表 `ai_knowledge`，不读写向量索引表 `ai_rag_chunk`。关键词库升级与向量索引重建是两个独立步骤。

## 1. 执行前检查与备份

```sql
-- 确认表结构（应含 id/title/category/content/tags/status/created_at/updated_at）
SHOW CREATE TABLE ai_knowledge;

-- 记录现有记录，确认内置旧记录是否存在重名或被人工修改
SELECT id, title, category, status, LEFT(content, 30) AS content_head FROM ai_knowledge ORDER BY id;
```

使用逻辑备份保留回滚点，并核对备份文件已生成且非空：

```bash
mysqldump -h <host> -P <port> -u <user> -p \
  --single-transaction --default-character-set=utf8mb4 \
  <database> ai_knowledge > ai_knowledge_backup_$(date +%Y%m%d_%H%M%S).sql
```

## 2. 执行同步脚本

脚本使用会话级临时表，**必须在同一个 MySQL 会话中一次执行完整个文件**，不要拆成多次连接执行，否则临时表会失效。

```bash
mysql -h <host> -P <port> -u <user> -p --default-character-set=utf8mb4 \
  <database> < src/main/resources/sql/migrations/20261221_ai_knowledge_seed_sync.sql
```

也可以在已连接的客户端中执行 `SOURCE src/main/resources/sql/migrations/20261221_ai_knowledge_seed_sync.sql;`（注意客户端当前库已 `USE` 目标库）。

## 3. 预期输出与判读

首次执行时的汇总行：

| 指标 | 首次预期 | 重复执行预期 |
| --- | --- | --- |
| `UPDATE 更新行数` | 9 | 0 |
| `INSERT 新增行数` | 7 | 0 |

更新 9 条旧内置记录（账号、商品、下单、订单取消与确认收货、退款、优惠券、积分、秒杀、人工客服），新增 7 个旧版没有的章节（发货与确认收货、商品搜索与分类筛选、AI 搜索与继续筛选、为你推荐与推荐理由、领券中心与我的券包、结算用券建议与取消返券、我的订单与再次购买）。旧版「商城导航与核心功能」没有对应新章节，保留不删，在清单 C 中单独列出，继续服务导航类问题的关键词回退。

三类清单含义：

- **清单 A（旧内置记录未自动更新）**：没有输出表示全部可唯一确认的旧记录已同步。每条都给出原因，脚本不会覆盖或重复新增：
  - `旧标题重名多条，跳过未改，请人工合并`：旧标题在表中有多条匹配，需人工确认保留哪一条。
  - `目标标题已存在，跳过未改，请核对同名记录`：目标章节标题已被人工记录占用，未覆盖。
  - `旧内置内容/分类/标签已被修改，保留原记录，请人工核对`：内置记录被人工改过，未覆盖。
  - 其他原因需人工核对数据。
- **清单 C（保留的旧导航记录）**：仅在旧版「商城导航与核心功能」仍存在时输出，表示未改动。
- **清单 B（16 个目标章节核对）**：正常应 16 行均为 `一致`，`current_rows = 1`。出现以下结果需人工处理：
  - `缺少目标章节`：通常是因为对应的旧记录被清单 A 跳过，先处理 A 中的冲突再重新执行脚本。
  - `目标标题重名多条`：人工记录与章节重名，需人工合并。
  - `同名记录内容与新版种子不一致`：保留了人工内容，未覆盖；确认要采用新规则时人工修改或改名后再执行。
  - `内容一致但已禁用`：该章节原本被禁用，脚本只更新了内容并保留禁用状态，启用与否由管理员决定。

处理完清单 A 中的冲突（例如删除多余的重名自定义记录、给占用的同名人工记录改名）后，可在同一套脚本上重新执行：仍满足条件的旧记录会被更新，已同步的数据不会重复新增。若旧记录已被人工修改且决定采用新种子，应先人工核对差异，再手工改回或直接按新种子更新该行。

## 4. 幂等、保留范围与回滚

- 脚本可重复执行；第二次执行 `UPDATE`/`INSERT` 影响行数均为 0，数据与清单保持稳定。
- 只更新满足以下全部条件的旧内置记录：旧标题在表中唯一、`category`/`content`/`tags` 与旧版内置种子逐字节一致、目标新标题不存在。更新时只改 `title`/`category`/`content`/`tags`/`updated_at`，保留 `id`、`created_at` 与 `status`（已禁用记录更新后仍为禁用）。
- 自定义记录、禁用记录、重名记录及无关数据不会被删除或覆盖；脚本不清空表、不重建库、不重复导入整份种子。
- 回滚：使用第 1 步的备份恢复表（例如 `mysql ... <database> < ai_knowledge_backup_xxx.sql`）。恢复会用备份时的表内容整体替换当前表，备份之后新增或修改的内容会丢失；如已有新的手工改动，应先单独导出当前数据再恢复。

## 5. 与向量索引重建的先后关系

1. 部署包含新版 `rag/nexmart-rules.md` 的后端包。
2. 执行本增量脚本升级关键词备用知识库（只影响向量不可用时的回退）。
3. 由管理员调用 `POST /api/admin/ai/rag/reindex` 重建向量索引。`RagDocumentLoader` 会按 `## ` 把新版规则切成 16 章并沿用 `nexmart-rules.md#<章节序号>-<块序号>` 形式的 `sourceKey`，`RagIndexService` 先完成全部嵌入再整体替换 `ai_rag_chunk`，因此原有 `sourceKey` 对应的旧 10 章正文会被新版正文替换。
4. 调用 `GET /api/admin/ai/rag/status` 核对块数量（`indexedChunks` 应为 16）、嵌入模型（`embeddingModel`）与是否已配置（`embeddingConfigured`），再用同一路径下的 `GET /api/admin/ai/rag/search?query=...` 与 `GET /api/admin/ai/rag/baseline?query=...` 抽查章节标题、正文和来源标题，确认没有旧章节内容残留。旧版章节顺序与新版不同，抽查时应按标题与正文判断，而不是只看 `sourceKey` 编号。
