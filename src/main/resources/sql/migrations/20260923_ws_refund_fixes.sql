-- Apply once to databases created before the refund fixes.
ALTER TABLE payment
    ADD COLUMN refunded_amount decimal(10,2) NOT NULL DEFAULT 0.00
    COMMENT '累计成功退款金额' AFTER amount;

ALTER TABLE coupon_user
    ADD COLUMN order_item_id bigint DEFAULT NULL
    COMMENT '商品券使用时关联的订单项ID' AFTER order_id;

-- Historical status=2 rows may include partial refunds. Reconcile their actual
-- Alipay refund totals before changing status or refunded_amount; the old
-- schema did not record enough information for an automatic backfill.
