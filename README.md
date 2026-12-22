# NexMart 2.3 · AI 智能导购电商系统

NexMart 将自然语言搜索、个性化推荐和购物助手接入商品浏览、结算及售后流程。用户可以先问“想买一副 300 元以内的耳机”，再说“预算再降 50”，打开实际商品查看价格，最后在结算页核对可用优惠。

Spring Boot 3.5.11 · Java 21 · Spring AI 1.1.8 · MyBatis-Plus · MySQL · Redis · RabbitMQ · Vue 3

[更新记录](CHANGELOG.md) · [本地运行](#本地运行) · [已有数据库升级](#已有数据库升级) · [规则库与评测](#规则库与评测)

| 仓库 | 职责 | 本地入口 |
| --- | --- | --- |
| NexMart（本仓库） | REST API、AI 服务、订单与库存、实时消息 | [接口文档](http://localhost:8087/swagger-ui.html) |
| [NexMart-user](https://github.com/EricSu-Dev/NexMart-user) · [Gitee](https://gitee.com/EricSu-Dev/NexMart-user) | 搜索、导购、购物、售后及客服 | [用户端](http://localhost:8085/user/) |
| [NexMart-admin](https://github.com/EricSu-Dev/NexMart-admin) · [Gitee](https://gitee.com/EricSu-Dev/NexMart-admin) | 首页运营、商品库存、营销、订单、退款与人工客服 | [管理端](http://localhost:8086/admin/) |

## 导购如何使用商城数据

| 用户问题 | 后端如何处理 | 结果边界 |
| --- | --- | --- |
| “预算再降 50” | 合并历史筛选条件，校验分类、排序和预算，按有效促销价过滤后分页 | 没提到的条件保留，明确取消的条件清除。推荐只从当前页有效候选中选择 |
| “为什么推荐这件商品？” | 按购买、收藏、浏览的分类偏好和候选销量评分，结合用户反馈调整顺序 | 后端确定商品和理由依据。缺少偏好时可按热度补位，手动选品保留运营顺序 |
| “还有更合适的券吗？” | 核对持有券、可领取资格和候选方案，复用结算计价 | 展示已比较方案及不可用原因，不承诺遍历全部组合 |
| “这单还能退吗？退款多久到账？” | 核验订单归属和售后资格，另行检索商城规则 | 区分退款申请、处理进度与实际到账，不推算银行到账时间 |

普通助手仍可查询积分余额、指定券兑换差额和可兑换券。积分商城直接展示领取资格及不可兑换原因，移除独立 AI 积分弹窗。普通搜索的相关商品兜底来自数据库，另有 AI 搜索入口；我的券包支持类型和状态组合筛选。

商品详情还可总结买家评价，评价草稿结合商品信息与评分生成，由买家确认后提交。收藏和浏览查找限定本人记录，浏览时间取商品最后一次浏览时间。

### 从提问到回答

```mermaid
flowchart LR
    UI[用户端] --> API[Spring Security 与会话归属校验]
    API --> Chat[AI 助手]
    Chat --> Tools[只读业务工具]
    Tools --> DB[(MySQL)]
    Chat --> Rules[规则检索]
    Rules --> DB
    Chat --> Model[Spring AI / DeepSeek]
    Chat --> Stream[SSE 工具状态和回答]
    Stream --> UI
    API --> Shop[搜索与结算等业务服务]
    Shop --> DB
```

- **业务查询**　[助手服务](src/main/java/com/nex/nexmart/service/ai/AiChatService.java) 通过 Spring AI Tool Calling 调用[受限工具](src/main/java/com/nex/nexmart/service/ai/AiChatToolQueries.java)。账号由后端确定。明确的收货地址查询由本地处理，可同时回答购物车问题。
- **结构化输出**　[输出校验](src/main/java/com/nex/nexmart/service/ai/AiStructuredOutput.java) 用于搜索、搜索推荐、个人记录查找和评价总结。格式校验后还要核对候选编号、评价来源和业务取值。
- **会话记忆**　每个会话可关联商品、订单或售后单。默认读取最近 10 轮。启用摘要后，满 15 轮时异步压缩最早 5 轮，后续按批推进，保留原始消息。若摘要与最近原话之间有缺口，暂不注入旧摘要。转人工草稿只取当前会话最近 5 轮。
- **流式交付**　登录后调用 `POST /api/ai/chat?toolStatus=true`，传入 `{"sessionId":42,"message":"我现在还能领什么券？"}`，会话 ID 换成本人的实际值。正文分块为 JSON 字符串，`tool_status` 是独立事件。工具轮暂存正文，最终轮通过检查后再交付，首字可能较晚。保存成功后发送 `[DONE]`，生成或保存失败发送 `[ERROR]`。每位用户每分钟最多提问 10 次。JWT 身份在单次请求属性中保留，供 MVC SSE 结束时的异步分派继续鉴权，不创建 HTTP 会话。

## 2.3 · AI 独立审查补修与首页联动发布

本轮对 AI 导购与规则知识库做独立复核并补修已确认问题：商品别名「苹果平板」只替换对应别名，不再误改比较/排除语义或带“的”的配件表述，并保留 Air、Pro、256G 等型号信息（B08）；修正混合提问被预算规则直接吞掉、多命中引用编号不稳和检索异常兜底边界（A01）；促销查询异常时保留整段商品事实并展示折扣门槛，明确询问订单或退款时不再注入当前商品上下文（C03）；订单、退款、售后指引与页面实际入口对齐，区分待发货进度、已完成订单的评价/7 天/售后入口和已取消订单的再次购买位置（D03）。C01 复查无缺陷，评价草稿（C05）未改动。

- **人工客服文案增量**　旧库若已在 2.2.3 执行 `20261221_ai_knowledge_seed_sync.sql`，内置「人工客服」记录仍是旧文案。部署 2.3 资源后先备份并核对，再执行 `migrations/20261222_ai_knowledge_customer_service_copy.sql` 更新正文与标签（首次 UPDATE 1，可重复执行）；该脚本仅适用于已有库，全新空库直接使用新版 `ai_knowledge_seed.sql`，无需执行。不要重跑 2.2.1 或 2.2.3 的旧迁移脚本。
- **RAG 索引单独重建**　关键词表增量更新与向量索引互相独立。旧库完成人工客服增量后，由管理员调用 `POST /api/admin/ai/rag/reindex` 单独重建 RAG 索引，再核对 16 章及「人工客服」正文是否已统一为“在「人工客服」页面可以发送……”，不能只看分块数量。
- **AI 搜索边界**　商品型号若只存在于规格字段、未出现在商品名称或可检索文本中，AI/关键词搜索仍可能搜不到；提示词与离线替身测试不代表真实模型对所有口语说法或规格型号都能命中，真实模型效果需部署后另行验收。
- **版本**　后端与用户端升级至 2.3，管理端保持 2.2.2 不变。

## 2.2.3 · 商城规则与 AI 关键词知识库同步

规则文档 `rag/nexmart-rules.md` 由旧 10 章整理为 16 章：账号与个人资料、商品与评价、购物车与下单、支付与订单超时、发货与确认收货、退货与退款、优惠券与促销、积分与签到、限时秒杀、人工客服、商品搜索与分类筛选、AI 搜索与继续筛选、为你推荐与推荐理由、领券中心与我的券包、结算用券建议与取消返券、我的订单与再次购买。本次只更新规则原文、关键词备用种子与离线测试，未修改业务代码、AI 提示词或模型参数。

- **新库种子**　`ai_knowledge_seed.sql` 改为与 16 章一一对应的 16 条种子，仅用于全新空库初始化。
- **旧库增量同步**　已安装旧 10 章种子的数据库执行 `migrations/20261221_ai_knowledge_seed_sync.sql`：首次预期 UPDATE 9、INSERT 7，可重复执行（再次执行为 0/0）；旧版「商城导航与核心功能」无对应新章节，保留不删，继续服务导航类问题的关键词回退；人工修改、重名或同名记录跳过并列入核对清单，详见同目录 `.md` 说明。
- **重建向量索引**　关键词库升级与向量重建互相独立。部署新版规则资源并完成增量同步后，由管理员调用 `POST /api/admin/ai/rag/reindex` 重建 16 章向量索引，再用 `/api/admin/ai/rag/status` 与 `/search`、`/baseline` 按标题与正文核验。
- **测试边界**　新增检索测试使用概念向量替身与真实种子行验证切章、评分、阈值、回退边界与问答路由，不代表真实 `text-embedding-v4` 的召回效果；真实检索需在部署后重建索引并单独验收。
- **版本**　仅后端升级至 2.2.3，用户端、管理端仍为 2.2.2，无配套前端改动。

## 2.2.2 · AI 商品搜索条件解析

用户点名具体商品、品种、品牌或型号时，AI 搜索保留能区分该商品的关键词，不再只用更宽泛的分类代替；只有用户确实只说宽泛品类且存在对应分类时，才仅按分类筛选。例如“我想吃菠萝”保留关键词“菠萝”，“想吃点水果”才直接按新鲜水果分类查询。

搜索示例改为按运行时实际在售分类动态构造，分类 ID 不写死，分类缺失时跳过对应示例。多轮追问继续支持条件继承与显式清除，并明确区分“只换商品”“开始新搜索”“取消或重置”等语义；后端在全新搜索时发送的全空条件会被识别为“没有已有条件”。提示词仍受模型输出与商品命名差异影响，不保证所有口语说法都能命中。

从已完成全部 2.2.1 迁移的数据库升级到本版，无需新增 SQL 或配置变更。本版未修改检索 SQL 或模型参数，用户端、管理端同步升级至 2.2.2。

## 2.2.1 补丁 · 秒杀项绑定、领券原因与分类排序

秒杀项只在其指向的活动仍然存在时视为已绑定；活动删除后残留的失效 `activity_id` 按未绑定处理，可正常删除、修改、上下架或重新绑定，列表不再展示孤儿绑定。领券中心返回不可领原因（未开始、已过期、已抢完、已达限领）与领取开始时间，领券列表包含未开始券并过滤已过期券。管理端优惠券支持“未过期”筛选，删除前校验秒杀项引用；分类管理支持拖拽批量排序，新增分类默认排在末尾。修复秒杀统计 SQL 的排序规则冲突。

本补丁无新增 SQL 脚本或配置项，需配套 2.2.2 用户端与管理端使用。

## 2.2.1 · 商品分页与秒杀库存

普通商品分页在主排序值相同时按商品 ID 排序，固定数据集下翻页顺序稳定。管理端绑定秒杀项时，服务端先排除已绑定项、无秒杀余量的商品和领取已截止的券，再计算分页总数。

商品秒杀按绑定批次记录库存预占。待付款订单取消时，清算前恢复原批次的秒杀余量，清算后恢复原商品及对应规格的普通库存。订单券在提交和消费时校验领取窗口，并使用消息 ID 防止重复发券。

**从旧版升级前请先阅读[已有数据库升级](#已有数据库升级)**，尤其要处理仍在售的旧绑定和未完结秒杀订单。

## 2.2.0 · 从商品找回订单

用户和管理员都可以输入完整订单号，或输入“耳机”等商品名称片段。系统按订单明细中的商品名搜索，即使商品后来改名，仍能用购买时的名称找到整笔订单。用户端仅返回本人的订单，关键词可与订单状态组合使用。

首页最多展示 9 个能匹配在售商品的热词。有效候选不足时按实际数量返回。由 2.1.1 升级到本版无需新增配置或执行数据库迁移。

## 商品详情与推荐

商品详情保留规格、促销价、买家评价总结和「问 AI 助手」。普通助手仍可查询当前商品及本站报价。独立 AI 选购分析和旧站内比价入口已移除。

购物车底部复用首页推荐，保留排序并排除已在购物车中的商品。分类页支持输入后自动搜索和价格筛选，券包筛选栏居中。管理端概览新增订单状态分布和热销商品 Top 5，随时间范围刷新。

## 交易与运营

- **商品与订单**　支持规格、购物车、促销、商品券和订单券。结算预览与下单复用[计价服务](src/main/java/com/nex/nexmart/service/impl/order/CheckoutPricingService.java)。商品满减券按单件标价判断门槛。订单明细保存交易快照，退款按明细可退金额及剩余实付上限校验。
- **库存与秒杀**　普通下单使用条件更新扣减库存。秒杀从商品库存预占，Redis Lua 校验限购与库存，RabbitMQ 异步落单。待付款订单通过延迟消息和定时任务处理超时取消。
- **会员与客服**　签到、积分流水、兑换及领券由业务服务维护。人工客服通过 WebSocket 处理消息、商品卡片和订单卡片，AI 会话单独保存。

## 本地运行

准备 JDK 21、Maven 3.9、MySQL 8、Redis 7、RabbitMQ 4。两个前端分别安装 Node.js 与 npm 依赖。开发时使用隔离的数据源和消息队列，避免本地与已部署实例同时消费同一批业务消息。

```bash
git clone https://github.com/EricSu-Dev/NexMart.git
git clone https://github.com/EricSu-Dev/NexMart-user.git
git clone https://github.com/EricSu-Dev/NexMart-admin.git
cd NexMart
```

### 初始化空库

**仅用于全新测试库。** [初始化脚本](src/main/resources/sql/nexmart.sql) 包含删表语句。已有数据库请先阅读下方升级说明。在后端根目录启动 MySQL 客户端后依次执行以下命令。

```sql
CREATE DATABASE nexmart_db CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE nexmart_db;
SOURCE src/main/resources/sql/nexmart.sql;
SOURCE src/main/resources/sql/ai_knowledge_schema.sql;
SOURCE src/main/resources/sql/ai_knowledge_seed.sql;
```

后两个脚本建立并填充关键词知识表；新版 `ai_knowledge_seed.sql` 为与 16 章规则对应的 16 条记录。新库已包含多会话、推荐反馈和摘要结构，无需再执行增量脚本。首次公开部署前请核对示例数据、替换演示凭据，并移除登录页中的演示账号提示。

### 配置与启动

参考 [application.yml](src/main/resources/application.yml)。默认启用 `prod`，可用环境变量或本机私有的 `application-prod.yml` 覆盖配置。该文件被 Git 忽略且不随 Maven 包发布。使用打包产物时请提供外置配置。

| 用途 | 配置 |
| --- | --- |
| MySQL 与身份认证 | `DB_HOST`、`DB_USERNAME`、`DB_PASSWORD`、`JWT_SECRET` |
| Redis 与 RabbitMQ | `REDIS_HOST`、`RABBITMQ_HOST`、`RABBITMQ_USERNAME`、`RABBITMQ_PASSWORD`。Redis 启用密码时设置 `SPRING_DATA_REDIS_PASSWORD` |
| 对话与规则向量 | `DEEPSEEK_API_KEY`、`DASHSCOPE_API_KEY`。摘要另设开关 |
| 阿里云 OSS | `OSS_ACCESS_KEY_ID`、`OSS_ACCESS_KEY_SECRET`，同时核对 endpoint 和 bucket |
| 支付宝沙箱 | `ALIPAY_APP_ID`、`ALIPAY_PRIVATE_KEY`、`ALIPAY_PUBLIC_KEY`、`ALIPAY_SELLER_ID`、`ALIPAY_NOTIFY_URL` |

```bash
mvn test
mvn spring-boot:run
```

也可从 IDE 启动 `NexMartApplication`。各前端在自己的仓库运行 `npm ci`、`npm run dev`。部署时为 `/api`、`/ws` 配置转发，聊天 SSE 需关闭代理缓冲。跨域直连时核对 `APP_CORS_ALLOWED_ORIGINS`。

**支付联调**　支付宝异步通知需能从公网访问 `/api/user/payment/notify`。同步返回地址及 [PaymentController](src/main/java/com/nex/nexmart/controller/user/order/PaymentController.java) 的订单页跳转使用项目部署域名，本地启动不会自动切换。以服务端验签和订单状态为准，浏览器回跳不能证明支付入账。

## 已有数据库升级

先备份并检查实际表结构。从 2.2.0 升级时，暂停秒杀接单及相关库存写入，核对队列、在途消息和未完结订单。记录活动、商品、规格、限购和余量。仅对可证明原预占仍有效且无未完成依赖的商品项，使用旧版正常解绑并核实库存归还。历史归属不明的记录保持隔离，不自动回填或重复归还。

完成交接后停止旧服务。按顺序执行 [migrations](src/main/resources/sql/migrations) 中尚未应用的脚本，避免重复执行。已完成 1.1.3 对应迁移的库通常从第 4 步开始。

| 顺序 | 脚本 | 使用条件 |
| --- | --- | --- |
| 1 | `20260923_ws_refund_fixes.sql` | 旧退款结构。历史分笔退款需结合支付记录核对累计金额 |
| 2 | `20260923_ai_rag.sql` | 尚无向量索引表 |
| 3 | `20260923_ai_session_unique.sql` | 仅限旧单会话结构缺少唯一索引的库。会合并旧会话，多会话库严禁回跑 |
| 4 | `20261211_ai_multi_session.sql` | 旧库已有 `uk_ai_session_user_id`，需改为多会话并保留消息关联 |
| 5 | `20261212_home_recommendation_feedback.sql` | 尚无首页推荐反馈表 |
| 6 | `20261217_ai_chat_memory.sql` | 尚无摘要和覆盖进度字段。核对后才可设置 `NEXMART_AI_MEMORY_SUMMARY_ENABLED=true` |
| 7 | [商品秒杀预占](src/main/resources/sql/migrations/20261220_seckill_reservation.sql) | 增加秒杀项及订单的预占归属、清算标记和查询索引 |
| 8 | [秒杀券消息幂等](src/main/resources/sql/migrations/20261220_seckill_coupon_idempotency.sql) | 增加领券消息 ID 及唯一索引，历史记录保留 NULL |
| 9 | [AI 关键词种子增量同步](src/main/resources/sql/migrations/20261221_ai_knowledge_seed_sync.sql) | 已安装旧 10 章 `ai_knowledge` 种子、需保留人工修改/禁用/自定义记录时增量升级到 16 章；全新空库直接执行新版 seed，无需本脚本；已执行过的库不要重跑 |
| 10 | [人工客服内置文案增量](src/main/resources/sql/migrations/20261222_ai_knowledge_customer_service_copy.sql) | 已在 2.2.3 执行第 9 步、需更新「人工客服」旧文案的已有库；全新空库直接使用新版 seed，无需执行；执行后由管理员单独重建 RAG 索引 |

全新库导入本版初始化脚本后已包含第 7、8 步。MySQL DDL 可分步生效，中断后先核对列和索引定义，只补缺失步骤。两步共新增 5 个可空列和 4 个索引。仅启动新版后端，核对后重新绑定仍有效的商品项。新批次重新计算限购，历史已购用户可能再次获得名额。对账完成后再恢复接单。产生新版预占后，不能直接切回旧后端。

**2.2.2 升级说明**　从已完成全部 2.2.1 迁移的数据库升级时，本版不新增 SQL 脚本或配置项；包含 AI 商品搜索条件解析提示词及离线测试，以及 2.2.1 补丁中的分类排序、领券原因与秒杀项绑定修复。未完成 2.2.1 迁移的库仍需先按上表处理。

**2.2.3 升级说明**　后端规则文档升级为 16 章，关键词备用种子同步为 16 条。新库直接执行新版 `ai_knowledge_seed.sql`；已有旧 10 章种子的库先备份 `ai_knowledge`，部署新版后端后执行上表第 9 步增量同步（首次 UPDATE 9、INSERT 7；核对清单 A 无异常、清单 C 保留旧导航、清单 B 16 行一致），再由管理员调用 `POST /api/admin/ai/rag/reindex` 重建向量索引并核验。用户端、管理端保持 2.2.2。

**2.3 升级说明**　后端与用户端同步升级至 2.3，管理端保持 2.2.2。全新空库按上方初始化顺序执行新版 `ai_knowledge_seed.sql` 即可；已完成 2.2.3 的已有库不要重跑 2.2.1/2.2.3 旧迁移，先核对并执行上表第 10 步人工客服文案增量（仅更新旧内置文案，人工修改、重名或记录缺失会跳过并提示），再由管理员调用 `POST /api/admin/ai/rag/reindex` 单独重建 RAG 索引，核查 16 章及人工客服正文无误后再放量。AI 搜索若型号只写在规格字段中仍可能搜不到，属于本轮已知边界。

详见[摘要启用与验证](src/main/resources/sql/migrations/20261217_ai_chat_memory.md)。摘要默认关闭，迁移本身不会触发模型调用。

## 规则库与评测

[规则文档](src/main/resources/rag/nexmart-rules.md) 按章节切分，调用百炼 `text-embedding-v4`，向量存入 MySQL。健康检索结果低于相关度要求时提示证据不足。未配置向量、空索引或检索服务不可用时可回退到可信关键词匹配。

1. 设置嵌入密钥，启动服务并以管理员身份调用 `POST /api/admin/ai/rag/reindex`，规则文档更新后重新建索引。
2. 用 `GET /api/admin/ai/rag/status` 查看状态，用同一路径下的 `/search?query=...` 和 `/baseline?query=...` 对照检索结果。
3. 参考 [eval](eval/README.md)，设置 `NEXMART_ADMIN_TOKEN` 后运行 `python eval/compare_rag.py`。命中率与事实覆盖率衡量检索结果，回答是否准确、引用是否支持结论仍需人工核验。`compare_rag_offline.py` 可跳过后端，但仍会请求外部模型。

后端测试位于 [src/test](src/test)。依赖已缓存时可运行 `mvn -o test`。模型替身可验证工具参数、结构化响应和异常分支，真实模型、支付回调及生产代理需单独联调。
