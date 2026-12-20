package com.nex.nexmart.common.constant;

public class RedisSeckillConstants {
	// 秒杀券
	public static final String SECKILL_COUPON_STOCK = "NexMart:seckill:coupon:stock:";
	public static final String SECKILL_COUPON_USERS = "NexMart:seckill:coupon:users:";

	// 秒杀商品
	public static final String SECKILL_PRODUCT_PENDING = "NexMart:seckill:product:pending:";

	// 秒杀活动
	public static final String SECKILL_ACTIVITY = "NexMart:seckill:activity:list:";
	public static final String SECKILL_ACTIVITY_LOCK= "NexMart:seckill:activity:lock:";

	// 秒杀券列表
	public static final String SECKILL_COUPON_LIST = "NexMart:seckill:coupon:list:";
	public static final String SECKILL_COUPON_LIST_LOCK = "NexMart:seckill:coupon:lock:";

	// 秒杀商品列表
	public static final String SECKILL_PRODUCT_LIST = "NexMart:seckill:product:list:";
	public static final String SECKILL_PRODUCT_LIST_LOCK = "NexMart:seckill:product:lock:";

	// 秒杀检验库存以及限购的Lua脚本
	public static final String SECKILL_LUA =
			"local stock = tonumber(redis.call('GET', KEYS[1])) " +
					"if not stock or stock <= 0 then return -1 end " +
					"local bought = tonumber(redis.call('HGET', KEYS[2], ARGV[1])) or 0 " +
					"if bought >= tonumber(ARGV[2]) then return -2 end " +
					"redis.call('DECR', KEYS[1]) " +
					"redis.call('HINCRBY', KEYS[2], ARGV[1], 1) " +
					"return 1";

	/**
	 * 安全释放锁的 Lua 脚本
	 * 如果当前锁的值等于传入的 requestId，则删除锁并返回1
	 * 否则返回0（避免误删其他线程的锁）
	 */
	public static final String RELEASE_LOCK_SCRIPT =
			"if redis.call('get', KEYS[1]) == ARGV[1] " +
					"then return redis.call('del', KEYS[1]) " +
					"else return 0 end";

	// 秒杀消息旧版去重键（仅保留写入兼容，不再作为处理中/成功判定依据）
	public static final String SECKILL_MSG_DEDUP = "NexMart:seckill:msg:dedup:";

	// 秒杀消息处理租约：值为持有者 token，带 TTL，进程中断后可过期恢复
	public static final String SECKILL_MSG_PROCESSING = "NexMart:seckill:msg:processing:";

	// 秒杀消息业务结果与终止状态（用于确认结果未知时核验、防止重复补偿和迟到消费）
	public static final String SECKILL_MSG_DONE = "NexMart:seckill:msg:done:";
	public static final String SECKILL_MSG_COMPENSATED = "NexMart:seckill:msg:compensated:";
	public static final String SECKILL_MSG_ABORTED = "NexMart:seckill:msg:aborted:";
	public static final String SECKILL_MSG_FAILED_NOTIFIED = "NexMart:seckill:msg:failed-notified:";
	// 补偿终态的失败队列转发是否已完成，保证重投只补未完成的失败转发
	public static final String SECKILL_MSG_FAILED_FORWARDED = "NexMart:seckill:msg:failed-forwarded:";

	// mq失败回滚脚本（保留兼容）
	public static final String SECKILL_ROLLBACK_LUA =
			"redis.call('incr', KEYS[1])\n" +
					"redis.call('hincrby', KEYS[2], ARGV[1], -1)\n" +
					"return 1";

	/**
	 * 秒杀订单券失败补偿：已成功发券则跳过；同一消息仅允许补偿一次。
	 * KEYS: doneKey, compensatedKey, couponStockKey, couponUsersKey
	 * ARGV: userId, ttlSeconds
	 */
	public static final String SECKILL_COUPON_COMPENSATE_LUA =
			"if redis.call('exists', KEYS[1]) == 1 then return -1 end\n" +
					"if redis.call('set', KEYS[2], '1', 'NX', 'EX', ARGV[2]) == false then return 0 end\n" +
					"redis.call('incr', KEYS[3])\n" +
					"redis.call('hincrby', KEYS[4], ARGV[1], -1)\n" +
					"return 1";
}
