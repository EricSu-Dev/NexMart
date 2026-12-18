-- 在 20261211_ai_multi_session.sql 之后执行一次。新增列允许为 NULL，现有问答与会话无需回填。
ALTER TABLE ai_session
    ADD COLUMN memory_summary TEXT NULL COMMENT '较早会话的增量摘要' AFTER context_id,
    ADD COLUMN summary_through_message_id BIGINT NULL COMMENT '摘要覆盖到的最后一条助手消息 ID' AFTER memory_summary;
