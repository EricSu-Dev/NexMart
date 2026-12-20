-- Apply before starting the new backend. Preserve NULL on unaudited historical rows.
ALTER TABLE seckill_item ADD COLUMN reservation_id varchar(36) DEFAULT NULL COMMENT 'Current product stock reservation';
ALTER TABLE seckill_item ADD COLUMN stock_settled tinyint DEFAULT NULL COMMENT 'NULL means legacy or no reservation';

ALTER TABLE `order` ADD COLUMN seckill_activity_id bigint DEFAULT NULL;
ALTER TABLE `order` ADD COLUMN seckill_reservation_id varchar(36) DEFAULT NULL;
CREATE INDEX idx_order_seckill_item_status ON `order` (seckill_item_id, status);
CREATE INDEX idx_order_seckill_activity_status ON `order` (seckill_activity_id, status);
CREATE INDEX idx_order_seckill_reservation_user ON `order` (seckill_reservation_id, user_id, status);
