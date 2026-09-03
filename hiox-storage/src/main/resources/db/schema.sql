-- =====================================================================
-- hi-ox-service · PostgreSQL Schema（含 pgvector）
-- 幂等可重复执行；由 SchemaInstaller 在 store.mode=postgres 时自动执行，
-- 或手动 psql -f db/schema.sql
-- =====================================================================

-- pgvector 扩展可能不存在于普通 postgres 镜像；失败时仅向量能力降级，不阻塞建表
DO $$
BEGIN
  CREATE EXTENSION IF NOT EXISTS vector;
EXCEPTION WHEN OTHERS THEN
  RAISE NOTICE 'pgvector extension unavailable, vector columns will be added as placeholder text: %', SQLERRM;
END $$;

-- --------------------------------------------------------------- 会话
CREATE TABLE IF NOT EXISTS conversation (
  id              VARCHAR(64) PRIMARY KEY,
  user_id         VARCHAR(64) NOT NULL,
  channel         VARCHAR(32) NOT NULL DEFAULT 'web',
  title           VARCHAR(96),                             -- 会话标题（LLM 异步总结，兜底首条消息截断）
  skill_listing   TEXT,                                    -- 可用技能目录（会话级固定，system 后第一位）
  busy            BOOLEAN     NOT NULL DEFAULT FALSE,      -- 回合互斥（跨副本 TurnLock）
  busy_since      TIMESTAMPTZ NOT NULL DEFAULT now(),      -- 超时可抢占（实例崩溃自愈）
  rolling_summary TEXT        NOT NULL DEFAULT '',
  slot_memory     JSONB       NOT NULL DEFAULT '{}',
  pending_clarify JSONB,                                    -- {question,options[],allowFreeText}
  state_extra     JSONB       NOT NULL DEFAULT '{}',       -- 兼容扩展字段
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  last_active_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- 存量库平滑加列（幂等；全新库由上方建表语句覆盖）
ALTER TABLE conversation ADD COLUMN IF NOT EXISTS title VARCHAR(96);
ALTER TABLE conversation ADD COLUMN IF NOT EXISTS skill_listing TEXT;
CREATE INDEX IF NOT EXISTS idx_conversation_user   ON conversation(user_id, last_active_at DESC);
CREATE INDEX IF NOT EXISTS idx_conversation_active ON conversation(last_active_at DESC);

-- 近期对话快照（官方名 history_snapshot，另见 rollout_event 全量流水）
CREATE TABLE IF NOT EXISTS conversation_history (
  conversation_id VARCHAR(64) NOT NULL REFERENCES conversation(id) ON DELETE CASCADE,
  turn_seq        BIGINT      NOT NULL,
  user_preview    TEXT        NOT NULL,
  assistant_digest TEXT       NOT NULL,
  injected_messages JSONB,                                -- 本轮注入消息正文（XML包裹Markdown），重放保持原位
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (conversation_id, turn_seq)
);
-- 存量库平滑加列（幂等）
ALTER TABLE conversation_history ADD COLUMN IF NOT EXISTS injected_messages JSONB;

-- --------------------------------------------------------------- 事件流水(Rollout)
CREATE TABLE IF NOT EXISTS rollout_event (
  conversation_id VARCHAR(64) NOT NULL REFERENCES conversation(id) ON DELETE CASCADE,
  seq             BIGINT      NOT NULL,
  ts              TIMESTAMPTZ NOT NULL DEFAULT now(),
  event_type      VARCHAR(48) NOT NULL,
  payload         JSONB       NOT NULL,
  PRIMARY KEY (conversation_id, seq)
);
CREATE INDEX IF NOT EXISTS idx_rollout_type ON rollout_event(conversation_id, event_type);

-- --------------------------------------------------------------- 知识库（RAG）
CREATE TABLE IF NOT EXISTS kb_document (
  doc_id      VARCHAR(64) PRIMARY KEY,
  title       TEXT        NOT NULL,
  version     INT         NOT NULL DEFAULT 1,
  mime        VARCHAR(128),
  oss_key     TEXT,                                     -- 原文件对象存储键
  status      VARCHAR(24) NOT NULL DEFAULT 'ACTIVE',
  chunk_count INT         NOT NULL DEFAULT 0,
  ingested_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS kb_chunk (
  chunk_id   BIGSERIAL PRIMARY KEY,
  document_id VARCHAR(64) NOT NULL REFERENCES kb_document(doc_id) ON DELETE CASCADE,
  title      TEXT        NOT NULL,
  page_no    INT,
  content    TEXT        NOT NULL,
  tsv        TSVECTOR,                                 -- 关键词路（English/Chinese混分靠 extra_desc word 分段已预处理）
  embedding  VECTOR(1024),                           -- 向量路（维度与嵌入模型对齐：bge-m3=1024）
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_chunk_doc ON kb_chunk(document_id);
-- GIN: 关键词召回
CREATE INDEX IF NOT EXISTS idx_chunk_tsv ON kb_chunk USING GIN (tsv);
-- HNSW: 余弦向量召回（仅在 pgvector 可用时创建成功）
DO $$
BEGIN
  CREATE INDEX IF NOT EXISTS idx_chunk_hnsw ON kb_chunk
    USING hnsw (embedding vector_cosine_ops) WITH (m = 16, ef_construction = 64);
EXCEPTION WHEN OTHERS THEN
  RAISE NOTICE 'skip hnsw index: %', SQLERRM;
END $$;

CREATE TABLE IF NOT EXISTS kb_faq (
  faq_id    BIGSERIAL PRIMARY KEY,
  question  TEXT        NOT NULL,
  answer    TEXT        NOT NULL,
  tags      TEXT[]      NOT NULL DEFAULT '{}',
  embedding VECTOR(1024),
  hit_count BIGINT      NOT NULL DEFAULT 0,
  UNIQUE (question)
);

-- --------------------------------------------------------------- 产品 / 支持文档（白名单卡片数据源）
CREATE TABLE IF NOT EXISTS product (
  sku        VARCHAR(32) PRIMARY KEY,
  name       TEXT        NOT NULL,
  category   VARCHAR(64) NOT NULL DEFAULT '',
  specs      JSONB       NOT NULL DEFAULT '{}',
  image_url  TEXT        NOT NULL DEFAULT '',
  detail_url TEXT        NOT NULL DEFAULT '',
  status     VARCHAR(16) NOT NULL DEFAULT 'ONSALE'
);

CREATE TABLE IF NOT EXISTS support_doc (
  doc_id      VARCHAR(32) PRIMARY KEY,
  product_sku VARCHAR(32),
  title       TEXT        NOT NULL,
  doc_type    VARCHAR(16) NOT NULL DEFAULT 'MANUAL',    -- MANUAL/FIRMWARE/DRIVER/CASE
  version     VARCHAR(32) NOT NULL DEFAULT 'v1.0',
  format      VARCHAR(16) NOT NULL DEFAULT 'PDF',
  size_label  VARCHAR(32) NOT NULL DEFAULT '',
  oss_key     TEXT        NOT NULL,
  download_url TEXT       NOT NULL,
  status      VARCHAR(16) NOT NULL DEFAULT 'PUBLISHED'
);

-- --------------------------------------------------------------- 资产元数据（图片/语音）
CREATE TABLE IF NOT EXISTS asset (
  asset_id     VARCHAR(64) PRIMARY KEY,
  owner_id     VARCHAR(64),
  kind         VARCHAR(16) NOT NULL,                    -- image/audio/file
  content_type VARCHAR(96) NOT NULL,
  bytes        BIGINT       NOT NULL,
  sha256       CHAR(64),
  oss_key      TEXT         NOT NULL,
  expire_at    TIMESTAMPTZ,                             -- 到期清理（语音/图片保留期策略）
  created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- --------------------------------------------------------------- 工单 / 反馈 / 事故
CREATE TABLE IF NOT EXISTS ticket (
  ticket_no       VARCHAR(32) PRIMARY KEY,
  conversation_id VARCHAR(64),
  order_no        VARCHAR(64),
  issue           TEXT        NOT NULL,
  status          VARCHAR(16) NOT NULL DEFAULT 'OPEN',
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS feedback (
  feedback_id     BIGSERIAL PRIMARY KEY,
  conversation_id VARCHAR(64),
  turn_id         VARCHAR(64),
  rating          VARCHAR(8)  NOT NULL,                 -- good/bad
  tag             VARCHAR(32),
  comment         TEXT,
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_feedback_conv ON feedback(conversation_id);

CREATE TABLE IF NOT EXISTS incident (
  incident_id BIGSERIAL PRIMARY KEY,
  level       VARCHAR(8)  NOT NULL,
  code        VARCHAR(48) NOT NULL,
  conversation_id VARCHAR(64),
  turn_id     VARCHAR(64),
  detail      JSONB       NOT NULL DEFAULT '{}',
  occurred_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
