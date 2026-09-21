-- =====================================================================
-- hi-ox-service · MySQL 8 Schema（纯关系存储；向量统一在 Milvus，不在 MySQL）
-- 幂等可重复执行；由 SchemaInstaller 在 store.mode=mysql 时自动执行，
-- 或手动 mysql -f db/schema.sql
--
-- 命名规范：业务前缀_模块_实体
--   chat_     对话域（会话/历史/事件流水）
--   kb_       知识库域（库/文档/分块）
--   catalog_  产品目录域（产品/支持文档）
--   asset_    资产域（上传资产元数据）
--   ops_      运营域（工单/反馈/事故）
--   leaf_     基础设施（号段发号）
--
-- 主键约定：业务主键一律由 Leaf 号段发号器（leaf_alloc）生成，不用自增。
-- 索引全部内联在 CREATE TABLE 内（MySQL 无 CREATE INDEX IF NOT EXISTS）；
-- 全库不使用存储过程/DELIMITER，安装器按分号切分即可。
-- =====================================================================

-- --------------------------------------------------------------- Leaf 号段发号
-- biz_tag=业务标识，max_id=当前已发段尾；发号器每次取 step 个号段内存自增。
CREATE TABLE IF NOT EXISTS leaf_alloc (
  biz_tag     VARCHAR(64)  NOT NULL PRIMARY KEY COMMENT '业务标识（conversation/kb_document/...）',
  max_id      BIGINT       NOT NULL DEFAULT 1   COMMENT '当前已分配最大 ID',
  step        INT          NOT NULL DEFAULT 1000 COMMENT '号段步长',
  description VARCHAR(256) NOT NULL DEFAULT ''    COMMENT '用途说明',
  updated_at  DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 常驻业务的号段预置（step 可按业务量调整）
INSERT IGNORE INTO leaf_alloc(biz_tag, max_id, step, description) VALUES
  ('chat_conversation', 1000000, 200,  '对话会话 ID'),
  ('kb_library',        1000000, 200,  '知识库 ID'),
  ('kb_document',       1000000, 200,  '知识库文档 ID'),
  ('ops_ticket',        1000000, 100,  '工单号');

-- --------------------------------------------------------------- 对话域
CREATE TABLE IF NOT EXISTS chat_conversation (
  id              VARCHAR(64) PRIMARY KEY,                 -- Leaf 号段：chat_conversation
  user_id         VARCHAR(64) NOT NULL,
  channel         VARCHAR(32) NOT NULL DEFAULT 'web',
  title           VARCHAR(96),                             -- 会话标题（LLM 异步总结，兜底首条消息截断）
  skill_listing   TEXT,                                    -- 可用技能目录（会话级固定，system 后第一位）
  busy            BOOLEAN     NOT NULL DEFAULT FALSE,      -- 回合互斥（跨副本 TurnLock）
  busy_since      DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),  -- 超时可抢占（实例崩溃自愈）
  rolling_summary TEXT        NOT NULL,
  slot_memory     JSON        NOT NULL DEFAULT ('{}'),
  pending_clarify JSON,                                    -- {question,options[],allowFreeText}
  state_extra     JSON        NOT NULL DEFAULT ('{}'),     -- 兼容扩展字段
  created_at      DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  last_active_at  DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  KEY idx_chat_conversation_user   (user_id, last_active_at DESC),
  KEY idx_chat_conversation_active (last_active_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 注意：原始对话与摘要的唯一事实源是 chat_context_turn / chat_context_checkpoint（append-only），
-- 会话表只承载元数据；后台审计与轮次统计直接读归档表。
CREATE TABLE IF NOT EXISTS chat_rollout_event (
  conversation_id VARCHAR(64) NOT NULL,
  seq             BIGINT      NOT NULL,
  ts              DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  event_type      VARCHAR(48) NOT NULL,
  payload         JSON        NOT NULL,
  PRIMARY KEY (conversation_id, seq),
  KEY idx_chat_rollout_type (conversation_id, event_type),
  CONSTRAINT fk_chat_rollout_conversation FOREIGN KEY (conversation_id)
    REFERENCES chat_conversation(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 回合 Step/Span 追踪（可观测性）：一个 Turn 一棵 Span 树（root kind=TURN，子节点=Step）。
-- 概念对齐：Turn=用户↔Agent 一次完整交互（边界由用户驱动）；Step=Agent 内部单次动作
-- （llm.call / tool.execute / preprocess / ask_clarify…）；Span=Step 的可观测投影。
CREATE TABLE IF NOT EXISTS chat_turn_span (
  span_id         VARCHAR(64)  NOT NULL,
  conversation_id VARCHAR(64)  NOT NULL,
  turn_seq        BIGINT       NOT NULL,               -- 对齐 chat_context_turn.turn_seq
  parent_span_id  VARCHAR(64),                         -- 根 span 为空；树关系由父子 id 构成
  name            VARCHAR(96)  NOT NULL,               -- turn / llm.call / tool.execute…
  kind            VARCHAR(16)  NOT NULL,               -- TURN / LLM / TOOL / STEP
  duration_ms     BIGINT       NOT NULL DEFAULT 0,
  status          VARCHAR(16)  NOT NULL DEFAULT 'OK',  -- OK / ERROR / RUNNING
  meta            JSON         NOT NULL DEFAULT ('{}'),-- 模型名/token 用量/工具参数摘要/错误…
  created_at      DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (span_id),
  KEY idx_chat_turn_span_turn (conversation_id, turn_seq),
  CONSTRAINT fk_chat_turn_span_conversation FOREIGN KEY (conversation_id)
    REFERENCES chat_conversation(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
-- --------------------------------------------------------------- 知识库域（RAG）
-- 知识库实体：先建库，文档挂载到库下
CREATE TABLE IF NOT EXISTS kb_library (
  library_id   VARCHAR(64) PRIMARY KEY,                    -- Leaf 号段：kb_library
  name         VARCHAR(128) NOT NULL,
  description  VARCHAR(512) NOT NULL DEFAULT '',
  embed_model  VARCHAR(128) NOT NULL DEFAULT '',    -- 向量化模型（预留，当前统一 hiox.embed）
  slice_mode   VARCHAR(32)  NOT NULL DEFAULT 'AUTO',-- 库级默认切片策略（文档可覆盖）
  slice_config TEXT        NOT NULL DEFAULT ('{}'), -- 策略参数（分隔符/长度/重叠）JSON
  enabled      TINYINT      NOT NULL DEFAULT 1,      -- 启用开关：禁用的库文档不参与检索
  graph_enabled TINYINT     NOT NULL DEFAULT 0,      -- 知识图谱开关：摄取后 LLM 抽实体关系入 Neo4j
  wiki_enabled  TINYINT     NOT NULL DEFAULT 0,      -- Wiki 百科开关：摄取后 LLM 生成互链百科页
  ontology     TEXT         NOT NULL DEFAULT ('{}'), -- 库级本体 JSON：entityTypes/relationTypes 约束抽取
  created_at   DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS kb_document (
  doc_id      VARCHAR(64) PRIMARY KEY,                     -- sha256（内容寻址）；重传同内容 = 覆盖
  library_id  VARCHAR(64),
  file_name   VARCHAR(255) NOT NULL DEFAULT '',            -- 完整文件名（含后缀）
  title       VARCHAR(255) NOT NULL DEFAULT '',            -- 展示标题（不含后缀）
  file_type   VARCHAR(32)  NOT NULL DEFAULT '',            -- 扩展名小写（docx/pdf/xlsx...）
  mime        VARCHAR(128),
  file_size   BIGINT       NOT NULL DEFAULT 0,             -- 字节数
  sha256      CHAR(64)     NOT NULL,                       -- 内容摘要（去重键）
  version     INT         NOT NULL DEFAULT 1,              -- 同内容重传次数
  oss_key     TEXT,                                        -- 原文件对象存储键
  status      VARCHAR(24) NOT NULL DEFAULT 'ACTIVE',       -- ACTIVE(=READY)/PENDING/PROCESSING/READY/FAILED（异步摄取任务态）
  retry_count INT         NOT NULL DEFAULT 0,              -- 摄取失败自动重试次数（上限 3）
  last_error  VARCHAR(512) NOT NULL DEFAULT (''),           -- 最近一次摄取失败原因
  chunk_count INT         NOT NULL DEFAULT 0,
  slice_mode  VARCHAR(32),                                 -- 文档级切片策略覆盖（NULL=用库默认）
  slice_config TEXT        NOT NULL DEFAULT ('{}'),       -- 文档级策略参数 JSON
  graph_status VARCHAR(16) NOT NULL DEFAULT (''),          -- 图谱抽取任务态：''(未启用)/PENDING/PROCESSING/READY/FAILED
  graph_error  VARCHAR(512) NOT NULL DEFAULT (''),         -- 最近一次图谱抽取失败原因
  graph_retry_count INT NOT NULL DEFAULT 0,                -- 图谱抽取失败重试次数（上限 3）
  wiki_status  VARCHAR(16) NOT NULL DEFAULT (''),          -- Wiki 生成任务态：''/PENDING/PROCESSING/READY/FAILED
  wiki_error   VARCHAR(512) NOT NULL DEFAULT (''),         -- 最近一次 Wiki 生成失败原因
  wiki_retry_count INT NOT NULL DEFAULT 0,                 -- Wiki 生成失败重试次数（上限 3）
  created_at  DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),  -- 首次上传时间（排序用，重传不更新）
  ingested_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  KEY idx_kb_document_library (library_id),
  KEY idx_kb_document_sha256 (sha256)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 存量库升级（幂等需手动判断）：ALTER TABLE kb_document
--   ADD COLUMN retry_count INT NOT NULL DEFAULT 0,
--   ADD COLUMN last_error VARCHAR(512) NOT NULL DEFAULT ('');
--   ADD COLUMN graph_status VARCHAR(16) NOT NULL DEFAULT (''),
--   ADD COLUMN graph_error VARCHAR(512) NOT NULL DEFAULT (''),
--   ADD COLUMN graph_retry_count INT NOT NULL DEFAULT 0,
--   ADD COLUMN wiki_status VARCHAR(16) NOT NULL DEFAULT (''),
--   ADD COLUMN wiki_error VARCHAR(512) NOT NULL DEFAULT (''),
--   ADD COLUMN wiki_retry_count INT NOT NULL DEFAULT 0;
-- 存量行 status='ACTIVE' 视为 READY。图谱/Wiki 任务态由 GraphWikiDbMigrator 幂等 ALTER 补列。

-- 关键词召回走 FULLTEXT(ngram)：内置二元分词，中英混分开箱可用；向量召回统一在 Milvus
CREATE TABLE IF NOT EXISTS kb_chunk (
  chunk_id   BIGINT       PRIMARY KEY,                     -- Leaf 号段：kb_chunk
  document_id VARCHAR(64) NOT NULL,
  title      TEXT        NOT NULL,
  page_no    INT,
  content    MEDIUMTEXT  NOT NULL,
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  KEY idx_kb_chunk_doc (document_id),
  FULLTEXT KEY ft_kb_chunk_content (content) WITH PARSER ngram,
  CONSTRAINT fk_kb_chunk_document FOREIGN KEY (document_id)
    REFERENCES kb_document(doc_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- Wiki 百科页（参考 WeKnora wiki_pages）：文档摄取/图谱抽取后 LLM 自动生成的互链百科。
-- MySQL 是文本事实源；检索用向量镜像在 Milvus kb_wiki 集合（可随时重建）。
CREATE TABLE IF NOT EXISTS kb_wiki_page (
  page_id     BIGINT       PRIMARY KEY,                    -- Leaf 号段：kb_wiki_page
  library_id  VARCHAR(64)  NOT NULL,
  doc_id      VARCHAR(64),                                 -- 来源文档（索引页/库级页为 NULL）
  slug        VARCHAR(128) NOT NULL,                       -- 库内唯一短链：index / doc-{docId} / entity-{hash}
  title       VARCHAR(255) NOT NULL,
  page_type   VARCHAR(16)  NOT NULL DEFAULT 'SUMMARY',     -- SUMMARY / ENTITY / INDEX
  category    VARCHAR(64)  NOT NULL DEFAULT (''),          -- 概念分类（LLM 聚类归属，树视图按此分组）
  content     MEDIUMTEXT   NOT NULL,                       -- Markdown 正文（互链语法 [[slug]]）
  aliases     JSON         NOT NULL DEFAULT ('[]'),        -- 别名（实体名等价叫法，供 linkify 匹配）
  source_refs JSON         NOT NULL DEFAULT ('[]'),        -- 溯源：[{docId,title,pageNo,snippet}]
  links       JSON         NOT NULL DEFAULT ('[]'),        -- 出链 slug 列表（linkify 后回填）
  version     INT          NOT NULL DEFAULT 1,             -- 自动生成/手工编辑次数
  status      VARCHAR(16)  NOT NULL DEFAULT 'PUBLISHED',
  created_at  DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at  DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  UNIQUE KEY uk_kb_wiki_page_slug (library_id, slug),
  KEY idx_kb_wiki_page_doc (doc_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- --------------------------------------------------------------- 产品目录域（白名单卡片数据源）
CREATE TABLE IF NOT EXISTS catalog_product (
  sku        VARCHAR(32) PRIMARY KEY,
  name       TEXT        NOT NULL,
  category   VARCHAR(64) NOT NULL DEFAULT '',
  specs      JSON        NOT NULL DEFAULT ('{}'),
  image_url  TEXT        NOT NULL,
  detail_url TEXT        NOT NULL,
  status     VARCHAR(16) NOT NULL DEFAULT 'ONSALE'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS catalog_support_doc (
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
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- --------------------------------------------------------------- 资产域（图片/语音元数据）
CREATE TABLE IF NOT EXISTS asset_asset (
  asset_id     VARCHAR(64) PRIMARY KEY,
  owner_id     VARCHAR(64),
  kind         VARCHAR(16) NOT NULL,                    -- image/audio/file
  content_type VARCHAR(96) NOT NULL,
  bytes        BIGINT       NOT NULL,
  sha256       CHAR(64),
  oss_key      TEXT         NOT NULL,
  expire_at    DATETIME(6),                             -- 到期清理（语音/图片保留期策略）
  created_at   DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- --------------------------------------------------------------- 运营域（工单 / 反馈 / 事故）
CREATE TABLE IF NOT EXISTS ops_ticket (
  ticket_no       VARCHAR(32) PRIMARY KEY,               -- Leaf 号段：ops_ticket
  conversation_id VARCHAR(64),
  order_no        VARCHAR(64),
  issue           TEXT        NOT NULL,
  status          VARCHAR(16) NOT NULL DEFAULT 'OPEN',
  created_at      DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 点赞点踩反馈：一轮一评（turn_seq 对齐 chat_context_turn），
-- UNIQUE(conversation_id, turn_seq) 保证「确认后不可再次反馈」且写入幂等（first-wins）。
-- turn_id 存客户端上报的会话内轮次 id（t_xxx，便于与 rollout 事件对账），可空。
CREATE TABLE IF NOT EXISTS ops_feedback (
  feedback_id     BIGINT       PRIMARY KEY,              -- Leaf 号段：ops_feedback
  conversation_id VARCHAR(64)  NOT NULL,
  turn_seq        BIGINT       NOT NULL,                 -- 轮次序号（对齐 chat_context_turn.turn_seq）
  turn_id         VARCHAR(64),                           -- 会话内轮次 id（t_xxx）
  rating          VARCHAR(8)   NOT NULL,                 -- good/bad
  tag             VARCHAR(32),
  comment         TEXT,
  created_at      DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  KEY idx_ops_feedback_conv (conversation_id),
  UNIQUE KEY uk_ops_feedback_turn (conversation_id, turn_seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
-- 存量库升级（幂等需手动判断，沿用 kb_document 升级先例）：
--   ALTER TABLE ops_feedback
--     MODIFY conversation_id VARCHAR(64) NOT NULL,
--     ADD COLUMN turn_seq BIGINT NOT NULL DEFAULT 0,
--     ADD UNIQUE KEY uk_ops_feedback_turn (conversation_id, turn_seq);
-- 若存量已有按 (conversation_id, turn_id) 语义录入的数据，请先人工去重后再执行唯一键。

CREATE TABLE IF NOT EXISTS ops_incident (
  incident_id BIGINT       PRIMARY KEY,                  -- Leaf 号段：ops_incident
  level       VARCHAR(8)  NOT NULL,
  code        VARCHAR(48) NOT NULL,
  conversation_id VARCHAR(64),
  turn_id     VARCHAR(64),
  detail      JSON        NOT NULL DEFAULT ('{}'),
  occurred_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 会话按日统计（运营域）：活跃会话由 Redis 按日集合（hiox:stats:active:{yyyyMMdd}，成员=会话 ID）
-- 实时计数，定时任务周期 SCARD 落盘本表；趋势展示用「落盘历史 ∪ Redis 实时」取大，不依赖 Redis 存活。
CREATE TABLE IF NOT EXISTS ops_stat_daily (
  stat_date       DATE        PRIMARY KEY,               -- 统计日（服务器本地时区自然日）
  active_sessions INT         NOT NULL DEFAULT 0,        -- 当日活跃会话数（当日有互动的会话去重）
  updated_at      DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- --------------------------------------------------------------- 模型管理（后台配置持久化，热生效）
-- config_type: CHAT=对话模型（多条按 priority 构成兜底链）/ EMBED=向量化模型（单条生效）
CREATE TABLE IF NOT EXISTS sys_model_config (
  id              VARCHAR(64) PRIMARY KEY,                -- Leaf 号段：model_config
  config_type     VARCHAR(16) NOT NULL,                   -- CHAT / EMBED
  name            VARCHAR(128) NOT NULL,                  -- 模型名（如 deepseek-chat / bge-m3）
  base_url        VARCHAR(255) NOT NULL,                  -- OpenAI 兼容协议端点（Anthropic/Responses 按根地址或 /v1 结尾均可）
  api_key         VARCHAR(255) NOT NULL DEFAULT '',       -- 密钥（内网后台直存；列表接口打码）
  api_format      VARCHAR(32)  NOT NULL DEFAULT 'OPENAI_CHAT_COMPLETIONS',
                  -- API 协议格式：OPENAI_CHAT_COMPLETIONS(/chat/completions) / ANTHROPIC_MESSAGES(/v1/messages) / OPENAI_RESPONSES(/responses)
  priority        INT          NOT NULL DEFAULT 100,      -- CHAT：兜底链顺序（小者优先）
  multimodal      BOOLEAN      NOT NULL DEFAULT FALSE,
  context_window  INT          NOT NULL DEFAULT 32768,
  max_output_tokens INT,                                  -- CHAT：最长输出 tokens（NULL=不限制）
  role            VARCHAR(16)  NOT NULL DEFAULT 'NORMAL', -- NORMAL / FALLBACK
  cost_tier       VARCHAR(16)  NOT NULL DEFAULT 'MID',    -- HIGH / MID / LOW
  thinking_config TEXT        NOT NULL DEFAULT ('{}'),    -- 思考参数 JSON（原样合入请求体）
  thinking_budget INT          NOT NULL DEFAULT 4096,
  dims            INT          NOT NULL DEFAULT 1024,     -- EMBED：向量维度
  enabled         BOOLEAN      NOT NULL DEFAULT TRUE,
  created_at      DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at      DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  KEY idx_model_config_type (config_type, enabled, priority)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

INSERT IGNORE INTO leaf_alloc(biz_tag, max_id, step, description) VALUES
  ('model_config', 100000, 50, '模型配置 ID');

-- --------------------------------------------------------------- SKILL 元信息（后台管理 + 启停）
-- 磁盘 skills-dir 为内容事实源（SKILL.md 正文/细则文件），本表承载**管理元信息**：
-- 启停状态（禁用后：新会话技能目录过滤；老会话已快照的目录不变，触发加载时 Agent 层跳过）、
-- 描述/正文快照与审计字段。进程启动与技能增删改后由服务层同步（按 name 幂等 upsert）。
CREATE TABLE IF NOT EXISTS sys_skill (
  skill_id    VARCHAR(64)   PRIMARY KEY,                -- Leaf 号段：skill
  name        VARCHAR(128)  NOT NULL,                   -- 技能名（SKILL.md frontmatter 的 name）
  description VARCHAR(1024) NOT NULL DEFAULT '',        -- 路由描述（目录可见，同步自 frontmatter）
  dir_name    VARCHAR(128)  NOT NULL DEFAULT '',        -- 技能目录名（磁盘路径语义，内容事实源定位）
  prompt      MEDIUMTEXT    NOT NULL,                   -- SKILL.md 正文快照（指令内容，便于审计/预览）
  file_count  INT           NOT NULL DEFAULT 0,         -- 技能目录文件数（列表展示）
  enabled     TINYINT       NOT NULL DEFAULT 1,         -- 启停：0=禁用（新会话目录过滤 + 老会话触发跳过）
  created_at  DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at  DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  UNIQUE KEY uk_sys_skill_name (name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

INSERT IGNORE INTO leaf_alloc(biz_tag, max_id, step, description) VALUES
  ('skill', 100000, 50, 'SKILL ID');

-- --------------------------------------------------------------- 后台管理用户（sa-token 登录）
-- 管理台账号（无角色体系，登录即全量管理权限）；密码为 BCrypt 哈希（sa-token BCrypt 工具校验）。
-- 内置管理员 admin 由 AuthDbMigrator 以 INSERT IGNORE 幂等种子（密码现场哈希，schema 里不存明文/hash）。
CREATE TABLE IF NOT EXISTS sys_user (
  user_id     BIGINT        PRIMARY KEY,                -- Leaf 号段：sys_user
  username    VARCHAR(64)   NOT NULL,                   -- 登录名（唯一）
  password    VARCHAR(128)  NOT NULL,                   -- BCrypt 哈希（sa-token BCrypt.checkpw 校验）
  nickname    VARCHAR(64)   NOT NULL DEFAULT '',        -- 显示名
  enabled     TINYINT       NOT NULL DEFAULT 1,         -- 启用：0=禁用（拒绝登录）
  created_at  DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at  DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  UNIQUE KEY uk_sys_user_username (username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

INSERT IGNORE INTO leaf_alloc(biz_tag, max_id, step, description) VALUES
  ('sys_user', 100000, 50, 'SYS USER ID');

-- --------------------------------------------------------------- 原文归档（独立于可裁剪工作上下文）
-- 专用会话锁行，不设置会话级联外键，原文永久保留；NO PAD 二进制排序隔离会话标识。
CREATE TABLE IF NOT EXISTS chat_context_head (
  session_id VARCHAR(255) NOT NULL PRIMARY KEY
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS chat_context_turn (
  session_id VARCHAR(255) NOT NULL,
  turn_seq BIGINT NOT NULL,
  user_text LONGTEXT,
  assistant_text LONGTEXT,
  messages_json LONGTEXT NOT NULL,
  active BOOLEAN NOT NULL DEFAULT TRUE,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (session_id, turn_seq),
  KEY idx_context_turn_active (session_id, active, turn_seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS chat_context_checkpoint (
  session_id VARCHAR(255) NOT NULL,
  version BIGINT NOT NULL,
  covered_through_turn_seq BIGINT NOT NULL,
  summary LONGTEXT NOT NULL,
  source_digest CHAR(64) NOT NULL,
  checksum CHAR(64) NOT NULL,
  PRIMARY KEY (session_id, version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
