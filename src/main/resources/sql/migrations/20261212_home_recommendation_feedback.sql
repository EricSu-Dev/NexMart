CREATE TABLE IF NOT EXISTS home_recommendation_feedback (
  product_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  reason VARCHAR(32) NOT NULL,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (product_id, user_id),
  KEY idx_home_feedback_user (user_id, product_id),
  KEY idx_home_feedback_reason (reason, product_id),
  CONSTRAINT fk_home_feedback_product FOREIGN KEY (product_id) REFERENCES product (id) ON DELETE CASCADE,
  CONSTRAINT fk_home_feedback_user FOREIGN KEY (user_id) REFERENCES `user` (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
