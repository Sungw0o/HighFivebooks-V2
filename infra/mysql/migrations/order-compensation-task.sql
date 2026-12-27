-- order-server prod 프로필은 ddl-auto=validate라 배포 전에 highfive_order에 먼저 적용한다.
CREATE TABLE compensation_task (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  order_key VARCHAR(36) NOT NULL,
  type VARCHAR(20) NOT NULL,
  order_id BIGINT NULL,
  member_id BIGINT NULL,
  amount BIGINT NULL,
  book_ids TEXT NULL,
  status VARCHAR(20) NOT NULL,
  attempts INT NOT NULL,
  next_attempt_at DATETIME(6) NOT NULL,
  last_error VARCHAR(500) NULL,
  UNIQUE KEY uk_compensation_order_type (order_key, type),
  KEY idx_compensation_status_next (status, next_attempt_at)
);
