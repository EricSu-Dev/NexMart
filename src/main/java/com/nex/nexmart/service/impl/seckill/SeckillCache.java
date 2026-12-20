package com.nex.nexmart.service.impl.seckill;

import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Slf4j
final class SeckillCache {

	private SeckillCache() {}

	static void afterCommit(Runnable update) {
		Runnable safeUpdate = () -> {
			try {
				update.run();
			} catch (RuntimeException e) {
				log.warn("秒杀事务已提交，后续缓存更新或通知失败", e);
			}
		};
		if (TransactionSynchronizationManager.isSynchronizationActive()) {
			TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
				@Override public void afterCommit() { safeUpdate.run(); }
			});
		} else {
			safeUpdate.run();
		}
	}
}
