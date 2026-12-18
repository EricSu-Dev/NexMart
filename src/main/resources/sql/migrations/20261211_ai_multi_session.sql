-- 停止旧后端后执行一次。保留原有会话 ID 和消息关联。
ALTER TABLE ai_session
    ADD COLUMN title varchar(80) DEFAULT NULL AFTER user_id,
    ADD COLUMN context_type varchar(16) DEFAULT NULL AFTER title,
    ADD COLUMN context_id bigint DEFAULT NULL AFTER context_type,
    ADD KEY idx_ai_session_user_recent (user_id, updated_at, id),
    DROP INDEX uk_ai_session_user_id;

UPDATE ai_session AS session
LEFT JOIN (
    SELECT session_id, MAX(created_at) AS last_message_at FROM ai_message GROUP BY session_id
) AS history ON history.session_id = session.id
SET session.title = '历史对话',
    session.updated_at = GREATEST(session.updated_at, COALESCE(history.last_message_at, session.updated_at))
WHERE session.title IS NULL;
