-- 现有数据库升级：合并同一用户的重复 AI 会话后添加唯一约束。
-- 一次性迁移，执行前备份 ai_session 和 ai_message。
CREATE TEMPORARY TABLE ai_session_keep AS
SELECT user_id, MIN(id) AS keep_id FROM ai_session GROUP BY user_id;

UPDATE ai_message AS message
JOIN ai_session AS session ON message.session_id = session.id
JOIN ai_session_keep AS keep_row ON session.user_id = keep_row.user_id
SET message.session_id = keep_row.keep_id
WHERE session.id <> keep_row.keep_id;

DELETE session FROM ai_session AS session
JOIN ai_session_keep AS keep_row ON session.user_id = keep_row.user_id
WHERE session.id <> keep_row.keep_id;

DROP TEMPORARY TABLE ai_session_keep;
ALTER TABLE ai_session ADD UNIQUE KEY uk_ai_session_user_id (user_id);
