# NexMart 2.1.0 · AI 智能导购电商系统

NexMart 将自然语言搜索、个性化推荐和购物助手接入商品浏览、结算及售后流程。用户可以先问“想买一副 300 元以内的耳机”，再说“预算再降 50”，打开实际商品比较价格，最后在结算页核对可用优惠。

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
| 商品详情 → AI 选购分析 | 根据选中规格、本站有效价和可核对的商品事实生成选购建议 | 至少两个独立可信来源才展示参考区间。当前价不含个人券 |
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
- **结构化输出**　[输出校验](src/main/java/com/nex/nexmart/service/ai/AiStructuredOutput.java) 用于搜索、搜索推荐、个人记录查找、评价总结和比价。格式校验后还要核对候选编号、评价来源和业务取值。
- **会话记忆**　每个会话可关联商品、订单或售后单。默认读取最近 10 轮。启用摘要后，满 15 轮时异步压缩最早 5 轮，后续按批推进，保留原始消息。若摘要与最近原话之间有缺口，暂不注入旧摘要。转人工草稿只取当前会话最近 5 轮。
- **流式交付**　登录后调用 `POST /api/ai/chat?toolStatus=true`，传入 `{"sessionId":42,"message":"我现在还能领什么券？"}`，会话 ID 换成本人的实际值。正文分块为 JSON 字符串，`tool_status` 是独立事件。工具轮暂存正文，最终轮通过检查后再交付，首字可能较晚。保存成功后发送 `[DONE]`，生成或保存失败发送 `[ERROR]`。每位用户每分钟最多提问 10 次。JWT 身份在单次请求属性中保留，供 MVC SSE 结束时的异步分派继续鉴权，不创建 HTTP 会话。

## AI 选购分析

登录后在商品详情选择规格，点击一次请求 `POST /api/ai/product-price-analysis/{productId}`，请求体为 `{"specId":123}`；无规格发送 `{}`。页面加载不会自动搜索。后端自行查询商品和有效促销价，不接受前端报价或任意检索网址。旧站内比价接口保留兼容。

- `SUPPORTED` / `SAME_PRODUCT`：至少两个独立可信同款报价才展示样本区间和报价来源。模型暂不可用时仍保留已核实报价。
- `INSUFFICIENT` / `WEB_CONTEXT`：同款报价不足时，可使用同型号官方规格资料给选购建议。通过 `references` 单列实际采用的资料。
- `INSUFFICIENT` 或 `UNAVAILABLE` / `PRODUCT_ONLY`：无可靠资料、未配置 Tavily 或联网失败时，资料充分可根据本站商品、所选规格和价格给建议。保护设施不可用或文案校验失败时仅给简短核对提示。频率超限返回 HTTP 429。
- `status` 表示报价证据状态，`analysisBasis` 表示建议依据。后两层只展示本站价。发生外部检索时返回带时区的检索时间。

报价不足时，模型依据筛选后的商品事实、所选规格和本站原价及当前价，自主撰写选购分析与购买建议。后端核对金额、关键参数和实际使用的资料编号，校验失败时给出简短的本站核对提示。事实校验覆盖结构和可识别的断言，个别场景推论仍需通过真实样本评估。

搜索只读取少量摘要，不抓取结果页面。同款报价核对型号、规格、人民币单品售价及来源。公开资料目前只采纳可匹配的 OPPO、华为和 Apple 官网规格页，从摘要提取明确参数。有效同款解读缓存 24 小时，仅报价缓存 2 分钟，有效降级建议缓存 10 分钟，联网不可用或无有效建议时不缓存。缓存键包含商品、规格、目录描述及有效价，缓存命中保留原检索时间。外部搜索和解读共享 9 秒预算，每次最多各一次请求，前端请求超时为 20 秒。外部实际售价以来源页为准，个人券后价以结算页为准。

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

后两个脚本建立并填充关键词知识表。新库已包含多会话、推荐反馈和摘要结构，无需再执行增量脚本。首次公开部署前请核对示例数据、替换演示凭据，并移除登录页中的演示账号提示。

### 配置与启动

参考 [application.yml](src/main/resources/application.yml)。默认启用 `prod`，可用环境变量或本机私有的 `application-prod.yml` 覆盖配置。该文件被 Git 忽略且不随 Maven 包发布。使用打包产物时请提供外置配置。

| 用途 | 配置 |
| --- | --- |
| MySQL 与身份认证 | `DB_HOST`、`DB_USERNAME`、`DB_PASSWORD`、`JWT_SECRET` |
| Redis 与 RabbitMQ | `REDIS_HOST`、`RABBITMQ_HOST`、`RABBITMQ_USERNAME`、`RABBITMQ_PASSWORD`。Redis 启用密码时设置 `SPRING_DATA_REDIS_PASSWORD` |
| 对话与规则向量 | `DEEPSEEK_API_KEY`、`DASHSCOPE_API_KEY`。摘要另设开关 |
| 可选同款价格搜索 | `TAVILY_API_KEY`，仅后端读取。未配置时联网状态为 `UNAVAILABLE`，资料充分时仍可给本站商品建议 |
| 阿里云 OSS | `OSS_ACCESS_KEY_ID`、`OSS_ACCESS_KEY_SECRET`，同时核对 endpoint 和 bucket |
| 支付宝沙箱 | `ALIPAY_APP_ID`、`ALIPAY_PRIVATE_KEY`、`ALIPAY_PUBLIC_KEY`、`ALIPAY_SELLER_ID`、`ALIPAY_NOTIFY_URL` |

```bash
mvn test
mvn spring-boot:run
```

也可从 IDE 启动 `NexMartApplication`。各前端在自己的仓库运行 `npm ci`、`npm run dev`。部署时为 `/api`、`/ws` 配置转发，聊天 SSE 需关闭代理缓冲。跨域直连时核对 `APP_CORS_ALLOWED_ORIGINS`。

**支付联调**　支付宝异步通知需能从公网访问 `/api/user/payment/notify`。同步返回地址及 [PaymentController](src/main/java/com/nex/nexmart/controller/user/order/PaymentController.java) 的订单页跳转使用项目部署域名，本地启动不会自动切换。以服务端验签和订单状态为准，浏览器回跳不能证明支付入账。

## 已有数据库升级

先停止旧服务、备份并检查实际表结构。按顺序执行 [migrations](src/main/resources/sql/migrations) 中尚未应用的脚本，避免重复执行。已完成 1.1.3 对应迁移的库通常从第 4 步开始。

| 顺序 | 脚本 | 使用条件 |
| --- | --- | --- |
| 1 | `20260923_ws_refund_fixes.sql` | 旧退款结构。历史分笔退款需结合支付记录核对累计金额 |
| 2 | `20260923_ai_rag.sql` | 尚无向量索引表 |
| 3 | `20260923_ai_session_unique.sql` | 仅限旧单会话结构缺少唯一索引的库。会合并旧会话，多会话库严禁回跑 |
| 4 | `20261211_ai_multi_session.sql` | 旧库已有 `uk_ai_session_user_id`，需改为多会话并保留消息关联 |
| 5 | `20261212_home_recommendation_feedback.sql` | 尚无首页推荐反馈表 |
| 6 | `20261217_ai_chat_memory.sql` | 尚无摘要和覆盖进度字段。核对后才可设置 `NEXMART_AI_MEMORY_SUMMARY_ENABLED=true` |

详见[摘要启用与验证](src/main/resources/sql/migrations/20261217_ai_chat_memory.md)。摘要默认关闭，迁移本身不会触发模型调用。

## 规则库与评测

[规则文档](src/main/resources/rag/nexmart-rules.md) 按章节切分，调用百炼 `text-embedding-v4`，向量存入 MySQL。健康检索结果低于相关度要求时提示证据不足。未配置向量、空索引或检索服务不可用时可回退到可信关键词匹配。

1. 设置嵌入密钥，启动服务并以管理员身份调用 `POST /api/admin/ai/rag/reindex`，规则文档更新后重新建索引。
2. 用 `GET /api/admin/ai/rag/status` 查看状态，用同一路径下的 `/search?query=...` 和 `/baseline?query=...` 对照检索结果。
3. 参考 [eval](eval/README.md)，设置 `NEXMART_ADMIN_TOKEN` 后运行 `python eval/compare_rag.py`。命中率与事实覆盖率衡量检索结果，回答是否准确、引用是否支持结论仍需人工核验。`compare_rag_offline.py` 可跳过后端，但仍会请求外部模型。

后端测试位于 [src/test](src/test)。依赖已缓存时可运行 `mvn -o test`。模型替身可验证工具参数、结构化响应和异常分支，真实模型、支付回调及生产代理需单独联调。
