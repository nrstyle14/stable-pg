-- 이벤트·운영: docs/03-database.md 8.5의 DDL을 그대로 옮겼다. 고치지 말 것.

CREATE TABLE outbox_event (
  id             BIGINT PRIMARY KEY AUTO_INCREMENT,
  event_id       CHAR(36) NOT NULL,              -- UUID
  event_type     VARCHAR(50) NOT NULL,
  aggregate_key  VARCHAR(64) NOT NULL,           -- Kafka 파티션 키
  payload        JSON NOT NULL,
  published_at   DATETIME(6),
  created_at     DATETIME(6) NOT NULL,
  UNIQUE KEY uk_outbox_event (event_id),
  KEY ix_outbox_relay (published_at, id)
);

CREATE TABLE processed_event (
  consumer_group  VARCHAR(50) NOT NULL,
  event_id        CHAR(36) NOT NULL,
  processed_at    DATETIME(6) NOT NULL,
  PRIMARY KEY (consumer_group, event_id)
);

CREATE TABLE webhook_delivery (
  id                  BIGINT PRIMARY KEY AUTO_INCREMENT,
  merchant_id         BIGINT NOT NULL,
  event_id            CHAR(36) NOT NULL,
  url                 VARCHAR(500) NOT NULL,
  status              VARCHAR(10) NOT NULL,      -- PENDING, DELIVERED, FAILED
  attempt             INT NOT NULL DEFAULT 0,
  next_retry_at       DATETIME(6),
  last_response_code  INT,
  created_at          DATETIME(6) NOT NULL,
  UNIQUE KEY uk_webhook (merchant_id, event_id),
  KEY ix_webhook_retry (status, next_retry_at)
);

CREATE TABLE daily_merchant_stat (
  stat_date        DATE NOT NULL,
  merchant_id      BIGINT NOT NULL,
  approved_count   BIGINT NOT NULL DEFAULT 0,
  approved_amount  DECIMAL(38,0) NOT NULL DEFAULT 0,
  refunded_count   BIGINT NOT NULL DEFAULT 0,
  refunded_amount  DECIMAL(38,0) NOT NULL DEFAULT 0,
  fee_amount       DECIMAL(38,0) NOT NULL DEFAULT 0,
  PRIMARY KEY (stat_date, merchant_id)
);

CREATE TABLE admin_user (
  id             BIGINT PRIMARY KEY AUTO_INCREMENT,
  login_id       VARCHAR(50) NOT NULL,
  password_hash  VARCHAR(100) NOT NULL,
  role           VARCHAR(10) NOT NULL,           -- OPERATOR, APPROVER
  created_at     DATETIME(6) NOT NULL,
  updated_at     DATETIME(6) NOT NULL,
  UNIQUE KEY uk_admin_login (login_id)
);

CREATE TABLE approval_request (
  id            BIGINT PRIMARY KEY AUTO_INCREMENT,
  action_type   VARCHAR(30) NOT NULL,            -- REFUND, SETTLEMENT_RELEASE, SETTLEMENT_ADDRESS_CHANGE
  target_type   VARCHAR(20) NOT NULL,            -- REFUND, SETTLEMENT, MERCHANT
  target_id     BIGINT NOT NULL,
  payload       JSON NOT NULL,                   -- 승인 시 적용할 변경 내용
  status        VARCHAR(10) NOT NULL,            -- PENDING, APPROVED, REJECTED
  requested_by  BIGINT NOT NULL,
  decided_by    BIGINT,
  decided_at    DATETIME(6),
  created_at    DATETIME(6) NOT NULL,
  KEY ix_approval_queue (status, created_at),
  KEY ix_approval_target (target_type, target_id)
);

CREATE TABLE audit_log (
  id           BIGINT PRIMARY KEY AUTO_INCREMENT,
  actor_id     BIGINT NOT NULL,
  action       VARCHAR(50) NOT NULL,
  target_type  VARCHAR(20) NOT NULL,
  target_id    BIGINT NOT NULL,
  before_json  JSON,
  after_json   JSON,
  created_at   DATETIME(6) NOT NULL,
  KEY ix_audit_target (target_type, target_id),
  KEY ix_audit_actor (actor_id, created_at)
);
