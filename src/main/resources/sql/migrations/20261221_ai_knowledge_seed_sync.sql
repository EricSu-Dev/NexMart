-- 将已安装旧版（10 章）AI 客服关键词备用知识库的数据库增量同步到 16 章商城规则种子。
-- 适用对象：已执行过旧版 ai_knowledge_schema.sql + 旧版 ai_knowledge_seed.sql 的数据库。
-- 全新空库请直接执行 ai_knowledge_schema.sql 与新版 ai_knowledge_seed.sql，无需本脚本。
-- 前置条件：ai_knowledge 表结构为 ai_knowledge_schema.sql 所述结构；MySQL 8.0（使用临时表，不产生持久辅助表）。
-- 执行方式：必须在同一个 MySQL 会话中一次执行完整个文件，例如：
--   mysql -h 127.0.0.1 -P 3306 -u <user> -p <database> < src/main/resources/sql/migrations/20261221_ai_knowledge_seed_sync.sql
-- 或在客户端中 SOURCE 本文件；不要拆成多次连接执行（临时表为会话级，断开即失效）。
-- 幂等性：可重复执行。首次执行更新 9 条内置旧记录、新增 7 条章节记录（另有 1 条旧导航记录保留）；再次执行 UPDATE/INSERT 影响行数均为 0，核对清单保持稳定。
-- 修改范围：仅当旧标题在 ai_knowledge 中唯一、且 category/content/tags 与旧版内置种子逐字节一致、且目标新标题不存在时，
--   才更新该行的 title/category/content/tags（保留 id、created_at 与 status，禁用状态不会被改回启用）。
--   任何重名、多条匹配、目标标题已存在、内容被人工修改的情况一律跳过并输出核对清单 A，不覆盖、不重复新增。
--   自定义记录、禁用记录及其它无关数据不受影响；旧版「商城导航与核心功能」无对应新章节，保留不删，并列入清单 C。
-- 本脚本只同步关键词备用知识库（ai_knowledge），不重建向量索引（ai_rag_chunk）。
-- 向量索引需在部署新版规则资源后由管理员另行调用 POST /api/admin/ai/rag/reindex 重建并核验。

SET NAMES utf8mb4;

-- 1. 冻结执行前的表内容，作为唯一性、存在性与差异判断的基线。
DROP TEMPORARY TABLE IF EXISTS tmp_ai_knowledge_snapshot;
CREATE TEMPORARY TABLE tmp_ai_knowledge_snapshot AS
SELECT id, title, category, content, tags, status FROM ai_knowledge;

-- 2. 同步映射表：old_title 为空的记录只做新增；old_* 为旧版内置种子的期望值（用于识别能否安全更新）。
DROP TEMPORARY TABLE IF EXISTS tmp_ai_knowledge_map;
CREATE TEMPORARY TABLE tmp_ai_knowledge_map (
  seq int NOT NULL PRIMARY KEY,
  old_title varchar(100) DEFAULT NULL,
  new_title varchar(100) NOT NULL,
  category varchar(50) DEFAULT NULL,
  content text NOT NULL,
  tags varchar(255) DEFAULT NULL,
  old_category varchar(50) DEFAULT NULL,
  old_content text,
  old_tags varchar(255) DEFAULT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

INSERT INTO tmp_ai_knowledge_map
  (seq, old_title, new_title, category, content, tags, old_category, old_content, old_tags)
VALUES
  (1, '账号注册登录与资料管理', '账号与个人资料', 'account', '注册后可使用用户名或手机号登录。忘记密码时，在登录页选择「忘记密码」，按提示通过手机验证码验证并重置密码。登录后可在个人中心管理个人资料、密码和收货地址，查看收藏、浏览记录、券包和积分。', '注册,登录,用户名,手机号,忘记密码,验证码,重置密码,个人中心,个人资料,密码,收货地址,收藏,浏览记录', 'account', '用户需要先注册再登录。忘记密码时，可以在登录页通过手机号验证码重置密码。个人中心支持商品收藏、浏览记录、券包、积分商城、地址管理、密码管理、关于我们，以及点击头像区域修改个人信息。商城暂不支持注销账号。', '注册,登录,密码,验证码,个人信息,头像,注销,账号'),
  (2, '商品浏览与评价规则', '商品与评价', 'product', '商品详情页可查看规格、价格、库存和买家评价。选购多规格商品时，请先选择所需规格，再核对该规格的价格和库存。可通过「问 AI 助手」咨询商品，也可查看买家评价总结，总结仅供参考，具体体验请查阅原评价。确认收货后，可从「我的订单」中的已完成订单进入评价；使用 AI 生成评价草稿时，请按真实使用体验核对、修改后自行提交。', '规格,多规格,买家评价,评价总结,评价草稿,问 AI 助手,AI 助手,助手,评价,确认收货后', 'product', '商品详情页展示库存、销量、规格、收藏按钮、加入购物车、立即购买、商品描述、商品评价和5星评级。发布评价需要先购买商品，在我的订单已完成标签下确认收货后点击评价按钮。评价发布后，登录用户可以点赞或评论，评论最多支持二级。', '商品,详情,库存,规格,收藏,评价,点赞,评论'),
  (3, '下单与支付流程', '购物车与下单', 'order', '可在商品详情页选择「立即购买」，也可将商品加入购物车，勾选要购买的商品后结算。提交前请核对收货地址、规格、数量和优惠，可按需填写备注。单件商品的活动价可以是 0 元（零元）；普通订单整单实付为 0 元（零元）时无法提交，请核对促销和用券情况，调整后重新结算。最终实付金额以提交订单时的计算结果为准。', '购物车,立即购买,加入购物车,结算,提交订单,实付,实付金额,零元,0 元,单件,整单实付,整单,活动价,备注,核对', 'order', '购买前需要先填写收货地址，之后默认使用默认地址，所有商品免运费。用户可以先加入购物车再去结算，也可以在商品详情页点击立即购买。结算页可切换地址、选择商品优惠券或订单券、填写备注，并查看订单原价、优惠金额和最终实付金额。提交订单后会进入我的订单待付款标签，点击去支付会出现支付宝二维码，扫码即可支付。', '购买,下单,支付,购物车,结算,地址,支付宝,二维码,待付款'),
  (4, '订单取消与确认收货', '支付与订单超时', 'order', '提交订单后，可在「我的订单」的「待付款」中选择「去支付」。本商城使用支付宝沙箱模拟支付，请使用沙箱测试账号，切勿使用真实支付宝账户付款。待付款订单可主动取消；下单后 15 分钟仍未付款，系统会自动取消订单。如支付渠道显示已付款，但商城仍显示待付款或已取消，请先核对支付记录并联系人工客服，避免重复付款。', '支付,付款,待付款,去支付,支付宝,沙箱,15 分钟,自动取消,超时,支付记录,重复付款', 'order', '下单后15分钟未支付会自动取消订单，并返还已使用的商品优惠券和订单优惠券。待付款订单用户也可以主动取消。订单状态为待收货且用户已收到商品时，可以点击确认收货，订单状态会变为已完成。已完成后可以点击再次购买，将商品项再次添加到购物车。', '订单,取消,超时,确认收货,待收货,已完成,再次购买'),
  (5, '退款售后规则', '退货与退款', 'refund', '只有已完成的订单可以申请退款（退货退款），申请期限从订单完成时起算 7 天（七天）。申请时选择需要退货的商品，填写原因，可上传图片凭证；申请中可以撤销，撤销后仍在期限内可重新申请，但同一订单明细已有未撤销的申请时不能重复提交。商家审核同意后，请按售后提示寄回商品；若被拒绝，可查看拒绝原因，有争议时联系人工客服。可在售后详情查看退款进度、退款金额和处理进度。商城显示退款已完成不代表款项已到账，实际到账请查原支付渠道的退款记录；商城没有统一的到账时长，无法据此确定到账日期。', '申请退款,退货退款,七天,7 天,申请期限,撤销,重新申请,重复提交,退款进度,到账,退款已完成,到账时长,图片凭证,凭证,退款金额,拒绝原因,争议', 'refund', '订单已完成且确认收货7天内可以申请退款。申请时退款金额不能大于实付金额，需要填写退款原因，也可以上传图片凭证。提交后状态变为退款申请中，用户可以取消申请。商家同意后会显示实际同意退款金额，用户退回商品后商家完成退款；若无法接受处理结果，可联系人工客服。退款原因不合理时，商家可能拒绝退款。', '退款,售后,退货,凭证,申请退款,商家,拒绝,客服'),
  (6, '优惠活动与优惠券规则', '优惠券与促销', 'coupon', '商品券可按全场、指定分类或指定商品限定适用范围。符合条件的商品券可以与促销优惠叠加。同一张商品券只能用一次，抵扣金额不超过对应商品明细的应付金额。每笔普通订单最多使用一张订单券。只要整单实际享受了促销减免，即使只有一件商品参加促销，也不能再用订单券。没有促销减免时，可以先抵扣适用的商品券，再按剩余金额计算可用的订单券优惠。', '优惠券,商品券,订单券,促销,促销减免,叠加,一件商品,商品明细,适用范围,抵扣金额,普通订单', 'coupon', 'NexMart会不定期举行优惠活动，有活动的商品会在图片左上角显示活动标签，优惠方式包括固定金额减免或折扣。优惠券分为商品优惠券和订单优惠券。商品优惠券可通过领券中心领取，可以与促销活动叠加；订单优惠券作用于整笔订单，优惠力度更大，不支持与优惠活动叠加，一个订单只能使用一张。', '优惠,促销,优惠券,商品券,订单券,领券,折扣,满减'),
  (7, '积分与签到规则', '积分与签到', 'points', '每天可在首页签到一次，连续签到可能获得额外积分，具体奖励和积分变动请查看签到规则及积分明细。积分可在积分商城兑换订单优惠券。兑换前请核对所需积分、领取时间、剩余数量和个人兑换限制；积分足够时仍可能因未到领取时间、领取已截止、券已抢光或达到限额而无法兑换。兑换成功后可在「我的券包」查看，结算时仍需满足订单券使用条件。', '积分,签到,连续签到,积分商城,积分明细,积分足够,领取已截止,未到领取时间,已抢光,限额,兑换限制', 'points', '用户可以通过首页签到领积分按钮领取积分，连续签到一定天数可以获得更多积分奖励。积分明细可在查看积分明细中查看。积分可以用于积分商城兑换订单优惠券。', '积分,签到,连续签到,积分商城,兑换,积分明细'),
  (8, '限时秒杀规则', '限时秒杀', 'seckill', '秒杀商品和秒杀订单券都受活动时间、剩余数量和个人限额约束。抢购商品前请先选择收货地址；提交后显示「排队中」仅表示请求已提交，请等待处理结果。抢购商品后请在「我的订单」核对是否生成订单，成功后需在待付款期限内支付。抢券后请在「我的券包」核对是否收到订单券。秒杀活动仍在进行时，订单券也可能已截止领取；即使提交时尚未截止，排队期间超过领取截止时间也可能领券失败。', '秒杀,秒杀商品,秒杀订单券,限时秒杀,排队中,排队,领券,领取截止,领取截止时间,个人限额,剩余数量,抢购,抢券,活动时间', 'seckill', '限时秒杀是优惠力度较大的活动，用户可以抢购秒杀商品，也可以抢购订单券。秒杀商品和秒杀订单券都有库存限制，并且通常存在每人限购限制。', '秒杀,限时,抢购,库存,限购,订单券'),
  (9, '人工客服能力', '人工客服', 'customer_service', '在客服中心可以发送文字、表情、图片、商品卡片和订单卡片。遇到支付状态不一致、未收到商品、售后争议或 AI 助手无法确认的问题，可向人工客服说明情况，并附上相关订单卡片。请勿发送密码、支付口令或短信验证码。', '人工客服,客服中心,订单卡片,商品卡片,表情,支付状态,短信验证码,支付口令,售后争议,争议', 'customer_service', '客服中心支持发送文本、表情、图片、商品卡片和订单卡片。如果选择商品时没有可选项，说明用户还没有浏览点击任何商品；如果选择订单时没有可选项，说明当前没有订单。客服查看用户消息后会显示已读；用户不在客服中心页面时，客服中心导航栏会出现红色气泡提醒。', '人工客服,客服中心,表情,图片,商品卡片,订单卡片,已读,气泡'),
  (10, NULL, '发货与确认收货', 'order', '付款成功后，待发货订单由商家处理。收到商品并核对无误后，在「我的订单」的「待收货」中选择「确认收货」，订单随即进入「已完成」。尚未收到商品时，请先核对订单信息或联系人工客服。', '确认收货,待发货,待收货,已完成,收到商品,发货,尚未收到', NULL, NULL, NULL),
  (11, NULL, '商品搜索与分类筛选', 'search', '可通过普通搜索输入商品名称或品牌，也可在分类页选择分类、输入关键词、设置价格范围，按销量、价格或新品排序。商品总数表示当前条件下的匹配总数，可翻页查看更多；修改筛选或排序后会回到第一页。', '普通搜索,搜索,分类,分类页,分类筛选,关键词,价格范围,排序,销量,新品,商品总数,翻页,筛选', NULL, NULL, NULL),
  (12, NULL, 'AI 搜索与继续筛选', 'ai_search', 'AI 搜索可用自然语言描述商品、预算和库存要求。例如「我想吃菠萝」表达具体品种，「想吃点水果」表达宽泛分类；搜索结果受商品名称和条件解析影响，找不到时可尝试商品名称中的关键词，或放宽分类和预算。点击「继续筛选」可沿用已有条件，例如先搜「300 元以内的电饭煲」，再说「预算再降 50」，目标上限为 250 元；想去掉价格限制可说「取消预算」，想清空全部旧条件请点击「开始新搜索」。请核对页面显示的生效条件。', 'AI 搜索,继续筛选,开始新搜索,取消预算,预算,预算再降,沿用,清空,生效条件,自然语言,条件解析', NULL, NULL, NULL),
  (13, NULL, '为你推荐与推荐理由', 'recommendation', '首页「为你推荐」可根据购买、收藏、浏览过的商品分类以及推荐反馈调整顺序。偏好信息较少时可能推荐热销商品，商家手动选品时按设置的顺序展示。可在支持的商品卡片上查看推荐理由或提交反馈。购物车下方的「为你推荐」沿用首页推荐顺序，并排除购物车中已有的商品，因此两处看到的商品可能不同。', '为你推荐,推荐理由,推荐,购物车,首页,排除,热销商品,推荐反馈,偏好,手动选品', NULL, NULL, NULL),
  (14, NULL, '领券中心与我的券包', 'coupon', '领券中心可查看商品券。未到领取开始时间、已过领取截止时间、剩余数量不足或达到个人限领次数时无法领取。订单券还可通过积分商城兑换或参加秒杀获得。领取时间决定何时能领券，使用有效期决定已领的券何时能用；领取截止后，已领的券能否使用仍要查看券本身的有效期和适用条件。可在「我的券包」按券的类型和状态筛选。', '领券中心,我的券包,券包,领券,领取截止,领取时间,领取开始时间,有效期,已领,已领的券,个人限领,限领次数,剩余数量,无法领取', NULL, NULL, NULL),
  (15, NULL, '结算用券建议与取消返券', 'checkout', '结算页的「用券建议」根据本次结算商品和可用优惠券提供搭配方案。请核对已选券、促销优惠和实付金额；变更商品、数量或优惠券后，请重新查看试算结果。查看建议不会直接提交订单。待付款订单取消后（含主动取消或超时取消成功），订单使用的商品券和订单券会返还；返还后请在「我的券包」核对状态，已过使用有效期的券不能再次使用。', '用券建议,取消返券,返还,待付款订单取消后,待付款订单,试算,搭配方案,已选券,使用有效期,不能再次使用,超时取消', NULL, NULL, NULL),
  (16, NULL, '我的订单与再次购买', 'order', '在「我的订单」可按订单状态筛选，输入完整订单号，或输入购买时的商品名称片段；只要其中一件商品名称匹配，就能查到包含全部明细的整笔订单。商品后来改名时，可尝试用下单时的名称搜索。在已完成或已取消的订单中选择「再次购买」可将商品重新加入购物车。若商品已下架、规格不可用或库存不足，可能无法再次购买；请重新核对规格、数量、当前价格和库存后再结算。', '我的订单,再次购买,改名,订单号,商品名称,筛选,无法再次购买,重新加入购物车,整笔订单,已取消,已完成', NULL, NULL, NULL);

-- 3. 执行前按标题汇总的计数（每个临时表在同一查询中只引用一次，兼容会话级临时表限制）。
DROP TEMPORARY TABLE IF EXISTS tmp_ai_knowledge_oldcnt;
CREATE TEMPORARY TABLE tmp_ai_knowledge_oldcnt AS
SELECT title, COUNT(*) AS c FROM tmp_ai_knowledge_snapshot GROUP BY title;

DROP TEMPORARY TABLE IF EXISTS tmp_ai_knowledge_targetcnt;
CREATE TEMPORARY TABLE tmp_ai_knowledge_targetcnt AS
SELECT title, COUNT(*) AS c FROM tmp_ai_knowledge_snapshot GROUP BY title;

-- 4. 更新可唯一确认的内置旧记录（保留 id/created_at/status）。
START TRANSACTION;

UPDATE ai_knowledge k
JOIN tmp_ai_knowledge_snapshot s ON s.id = k.id
JOIN tmp_ai_knowledge_map m ON m.old_title IS NOT NULL
	AND BINARY s.title = BINARY m.old_title
JOIN tmp_ai_knowledge_oldcnt oc ON BINARY oc.title = BINARY m.old_title
LEFT JOIN tmp_ai_knowledge_targetcnt tc ON BINARY tc.title = BINARY m.new_title
SET k.title = m.new_title,
	k.category = m.category,
	k.content = m.content,
	k.tags = m.tags,
	k.updated_at = CURRENT_TIMESTAMP
WHERE oc.c = 1
	AND COALESCE(tc.c, 0) = 0
	AND BINARY k.title = BINARY m.old_title
	AND BINARY k.category = BINARY m.old_category
	AND BINARY k.content = BINARY m.old_content
	AND BINARY k.tags = BINARY m.old_tags;

SELECT 'UPDATE 更新行数（首次应为 9，重复执行应为 0）' AS metric, ROW_COUNT() AS value;

-- 5. 新增目标标题尚不存在的章节（不覆盖同名的自定义/人工记录）。
INSERT INTO ai_knowledge (title, category, content, tags, status, created_at, updated_at)
SELECT m.new_title, m.category, m.content, m.tags, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
FROM tmp_ai_knowledge_map m
LEFT JOIN tmp_ai_knowledge_targetcnt tc ON BINARY tc.title = BINARY m.new_title
WHERE m.old_title IS NULL
	AND COALESCE(tc.c, 0) = 0;

SELECT 'INSERT 新增行数（首次应为 7，重复执行应为 0）' AS metric, ROW_COUNT() AS value;

COMMIT;

-- 6. 核对清单 A：旧内置记录中未自动更新的行（无输出表示全部可唯一确认的旧记录已同步）。
--    未迁移可能因为：旧标题重名多条 / 目标标题已存在 / 旧内置内容或标签被人工修改 / 其他，均需人工核对。
SELECT 'A' AS checklist, s.id, s.title AS existing_title, s.status, m.new_title AS expected_title,
	CASE
		WHEN oc.c > 1 THEN '旧标题重名多条，跳过未改，请人工合并'
		WHEN COALESCE(tc.c, 0) > 0 THEN '目标标题已存在，跳过未改，请核对同名记录'
		WHEN BINARY s.category <> BINARY m.old_category
			OR BINARY s.content <> BINARY m.old_content
			OR BINARY s.tags <> BINARY m.old_tags THEN '旧内置内容/分类/标签已被修改，保留原记录，请人工核对'
		ELSE '未更新（请人工核对状态或数据）'
	END AS skip_reason
FROM tmp_ai_knowledge_map m
JOIN tmp_ai_knowledge_oldcnt oc ON BINARY oc.title = BINARY m.old_title
JOIN tmp_ai_knowledge_snapshot s ON BINARY s.title = BINARY m.old_title
LEFT JOIN tmp_ai_knowledge_targetcnt tc ON BINARY tc.title = BINARY m.new_title
LEFT JOIN ai_knowledge k ON k.id = s.id
WHERE m.old_title IS NOT NULL
	AND (k.id IS NULL
		OR BINARY k.title <> BINARY m.new_title
		OR BINARY k.content <> BINARY m.content
		OR BINARY k.category <> BINARY m.category
		OR BINARY k.tags <> BINARY m.tags)
ORDER BY m.seq, s.id;

-- 7. 核对清单 C：保留的旧版导航记录（无对应新章节，未改动；不存在则无输出）。
SELECT 'C' AS checklist, s.id, s.title, s.status,
	'旧版导航章节无对应新章节，保留供导航类问题命中，未改动' AS note
FROM tmp_ai_knowledge_snapshot s
WHERE BINARY s.title = BINARY '商城导航与核心功能';

-- 8. 核对清单 B：16 个目标章节的当前状态（无输出异常时每行应为「一致」）。
DROP TEMPORARY TABLE IF EXISTS tmp_ai_knowledge_after;
CREATE TEMPORARY TABLE tmp_ai_knowledge_after AS
SELECT id, title, category, content, tags, status FROM ai_knowledge;

SELECT m.seq, m.new_title,
	COUNT(a.id) AS current_rows,
	COALESCE(GROUP_CONCAT(DISTINCT a.status ORDER BY a.status), '') AS statuses,
	CASE
		WHEN COUNT(a.id) = 0 THEN '缺少目标章节，请人工核对'
		WHEN COUNT(a.id) > 1 THEN '目标标题重名多条，请人工核对合并'
		WHEN COUNT(a.id) = 1 AND MAX(a.status) = 0
			AND BINARY MAX(a.content) = BINARY m.content
			AND BINARY MAX(a.category) = BINARY m.category
			AND BINARY MAX(a.tags) = BINARY m.tags THEN '内容一致但已禁用（保留禁用状态）'
		WHEN BINARY MAX(a.content) = BINARY m.content
			AND BINARY MAX(a.category) = BINARY m.category
			AND BINARY MAX(a.tags) = BINARY m.tags THEN '一致'
		ELSE '同名记录内容与新版种子不一致，保留原记录未覆盖，请人工核对'
	END AS check_result
FROM tmp_ai_knowledge_map m
LEFT JOIN tmp_ai_knowledge_after a ON BINARY a.title = BINARY m.new_title
GROUP BY m.seq, m.new_title, m.category, m.content, m.tags
ORDER BY m.seq;

-- 9. 清理会话级临时表（断开连接也会自动清理）。
DROP TEMPORARY TABLE IF EXISTS tmp_ai_knowledge_after;
DROP TEMPORARY TABLE IF EXISTS tmp_ai_knowledge_targetcnt;
DROP TEMPORARY TABLE IF EXISTS tmp_ai_knowledge_oldcnt;
DROP TEMPORARY TABLE IF EXISTS tmp_ai_knowledge_map;
DROP TEMPORARY TABLE IF EXISTS tmp_ai_knowledge_snapshot;
