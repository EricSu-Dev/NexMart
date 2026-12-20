-- Apply before starting the backend with seckill coupon consume idempotency.
-- Existing coupon_user rows keep NULL; MySQL unique indexes allow multiple NULL values.
-- Old backend versions ignore the new column and continue to insert NULL rows.
ALTER TABLE coupon_user ADD COLUMN seckill_message_id varchar(36) DEFAULT NULL COMMENT 'Seckill coupon message id for consume idempotency';
CREATE UNIQUE INDEX uk_coupon_user_seckill_message ON coupon_user (seckill_message_id);
