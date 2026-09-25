-- AI 客服 RAG 向量索引。存储的是可由 src/main/resources/rag 文档重建的派生数据。
-- 适用于已有数据库；执行后调用管理员重建索引接口。
CREATE TABLE IF NOT EXISTS `ai_rag_chunk` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `source_key` varchar(190) NOT NULL,
  `source_title` varchar(120) NOT NULL,
  `source_path` varchar(255) NOT NULL,
  `chunk_index` int NOT NULL,
  `content` text NOT NULL,
  `embedding` json NOT NULL,
  `embedding_model` varchar(80) NOT NULL,
  `content_hash` char(64) NOT NULL,
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_source_key` (`source_key`),
  KEY `idx_source_path` (`source_path`),
  KEY `idx_embedding_model` (`embedding_model`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='AI客服可重建的知识片段向量索引';
