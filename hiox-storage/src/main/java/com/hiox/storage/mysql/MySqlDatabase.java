package com.hiox.storage.mysql;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * MySQL 门面：共享 HikariCP 连接池（连接池统一由 Spring DataSource Bean 托管）
 * + 幂等 Schema 安装。SQL 单文件 resources/db/schema.sql；按"; 行尾"切分逐条执行，
 * 失败语句告警跳过不阻塞其余建表。
 *
 * <p>MySQL 为纯关系存储（会话/知识库文本/目录白名单，关键词召回走 FULLTEXT ngram）；
 * 向量统一在 Milvus。</p>
 */
public final class MySqlDatabase {

    private static final Logger log = LoggerFactory.getLogger(MySqlDatabase.class);

    private final DataSource ds;

    public MySqlDatabase(DataSource ds) {
        this.ds = ds;
        log.info("[mysql] pool ready (shared HikariDataSource)");
    }

    public Connection conn() throws SQLException {
        return ds.getConnection();
    }

    /** 安装内置 schema（幂等）。失败语句告警不抛出。 */
    public void installBuiltinSchema(Class<?> resourceAnchor) {
        String sql;
        try (var in = resourceAnchor.getResourceAsStream("/db/schema.sql")) {
            if (in == null) throw new IllegalStateException("缺少 db/schema.sql 资源");
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        List<String> stmts = splitStatements(sql);
        int ok = 0;
        for (String stmt : stmts) {
            if (stmt.isBlank()) continue;
            try (Connection c = conn(); Statement st = c.createStatement()) {
                st.execute(stmt);
                ok++;
            } catch (SQLException e) {
                log.warn("[mysql] statement skipped: {} … cause: {}", preview(stmt), e.getMessage());
            }
        }
        ok += migrateLegacyColumns();
        log.info("[mysql] schema installed {}/{} statements ok", ok, stmts.size());
    }

    /** 存量库平滑加列（CREATE TABLE IF NOT EXISTS 不会补新列）。 */
    private int migrateLegacyColumns() {
        int migrated = 0;
        // kb_library.enabled：知识库启用开关（检索过滤用）
        try (Connection c = conn(); var ps = c.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'kb_library' AND column_name = 'enabled'")) {
            try (var rs = ps.executeQuery()) {
                if (rs.next() && rs.getInt(1) == 0) {
                    try (var st = c.createStatement()) {
                        st.execute("ALTER TABLE kb_library ADD COLUMN enabled TINYINT NOT NULL DEFAULT 1");
                    }
                    migrated++;
                    log.info("[mysql] migrated kb_library.enabled");
                }
            }
        } catch (SQLException e) {
            log.warn("[mysql] migrate kb_library.enabled skipped: {}", e.getMessage());
        }
        // kb_document.created_at：文档首次上传时间（列表倒序排序用；存量行回填为 ingested_at）
        try (Connection c = conn(); var ps = c.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'kb_document' AND column_name = 'created_at'")) {
            try (var rs = ps.executeQuery()) {
                if (rs.next() && rs.getInt(1) == 0) {
                    try (var st = c.createStatement()) {
                        st.execute("ALTER TABLE kb_document ADD COLUMN created_at DATETIME(6) "
                                + "NOT NULL DEFAULT CURRENT_TIMESTAMP(6)");
                        st.execute("UPDATE kb_document SET created_at = ingested_at");
                    }
                    migrated++;
                    log.info("[mysql] migrated kb_document.created_at");
                }
            }
        } catch (SQLException e) {
            log.warn("[mysql] migrate kb_document.created_at skipped: {}", e.getMessage());
        }
        // sys_model_config.max_output_tokens：大语言模型最长输出 tokens（NULL=不限制）
        try (Connection c = conn(); var ps = c.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'sys_model_config' AND column_name = 'max_output_tokens'")) {
            try (var rs = ps.executeQuery()) {
                if (rs.next() && rs.getInt(1) == 0) {
                    try (var st = c.createStatement()) {
                        st.execute("ALTER TABLE sys_model_config ADD COLUMN max_output_tokens INT NULL "
                                + "AFTER context_window");
                    }
                    migrated++;
                    log.info("[mysql] migrated sys_model_config.max_output_tokens");
                }
            }
        } catch (SQLException e) {
            log.warn("[mysql] migrate sys_model_config.max_output_tokens skipped: {}", e.getMessage());
        }
        // sys_model_config.api_format：API 协议格式（存量行默认 Chat Completions，行为不变）
        try (Connection c = conn(); var ps = c.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'sys_model_config' AND column_name = 'api_format'")) {
            try (var rs = ps.executeQuery()) {
                if (rs.next() && rs.getInt(1) == 0) {
                    try (var st = c.createStatement()) {
                        st.execute("ALTER TABLE sys_model_config ADD COLUMN api_format VARCHAR(32) "
                                + "NOT NULL DEFAULT 'OPENAI_CHAT_COMPLETIONS' AFTER api_key");
                    }
                    migrated++;
                    log.info("[mysql] migrated sys_model_config.api_format");
                }
            }
        } catch (SQLException e) {
            log.warn("[mysql] migrate sys_model_config.api_format skipped: {}", e.getMessage());
        }
        // sys_model_config.api_key_env：环境变量名入口已下线（密钥一律后台直存），删除该列
        try (Connection c = conn(); var ps = c.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'sys_model_config' AND column_name = 'api_key_env'")) {
            try (var rs = ps.executeQuery()) {
                if (rs.next() && rs.getInt(1) > 0) {
                    try (var st = c.createStatement()) {
                        st.execute("ALTER TABLE sys_model_config DROP COLUMN api_key_env");
                    }
                    migrated++;
                    log.info("[mysql] migrated sys_model_config drop api_key_env");
                }
            }
        } catch (SQLException e) {
            log.warn("[mysql] migrate sys_model_config drop api_key_env skipped: {}", e.getMessage());
        }
        return migrated;
    }

    /** 已启用知识库允许检索的文档（禁用库的文档不参与 RAG 召回）。 */
    public java.util.Set<String> enabledLibraryDocIds() {
        var out = new java.util.HashSet<String>();
        String sql = """
                SELECT d.doc_id FROM kb_document d
                JOIN kb_library l ON l.library_id = d.library_id
                WHERE l.enabled = 1""";
        try (Connection c = conn(); var ps = c.prepareStatement(sql); var rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        } catch (Exception e) {
            log.warn("[mysql] enabledLibraryDocIds failed: {}", e.toString());
        }
        return out;
    }

    /** 已启用知识库的文档按向量模型分组（key="default"=库未配置模型，用默认向量模型）。 */
    public java.util.Map<String, java.util.Set<String>> enabledLibraryDocIdsByEmbedModel() {
        var out = new java.util.LinkedHashMap<String, java.util.Set<String>>();
        String sql = """
                SELECT d.doc_id, COALESCE(NULLIF(l.embed_model, ''), 'default') AS model
                FROM kb_document d
                JOIN kb_library l ON l.library_id = d.library_id AND l.enabled = 1""";
        try (Connection c = conn(); var ps = c.prepareStatement(sql); var rs = ps.executeQuery()) {
            while (rs.next()) {
                out.computeIfAbsent(rs.getString(2), k -> new java.util.HashSet<>())
                        .add(rs.getString(1));
            }
        } catch (Exception e) {
            log.warn("[mysql] enabledLibraryDocIdsByEmbedModel failed: {}", e.toString());
        }
        return out;
    }

    /** 语句计数（运维自检/单测用）。 */
    public static int countStatements(String sql) {
        return splitStatements(sql).size();
    }

    /**
     * 语句切分（字符级状态机）：
     * - -- 行注释内的分号忽略；
     * - 存出的语句已剥去结尾分号。
     *
     * <p>schema.sql 约定不使用存储过程/DELIMITER（无此需求），故无需更复杂的语法感知。</p>
     */
    static List<String> splitStatements(String sql) {
        var out = new ArrayList<String>();
        var cur = new StringBuilder(sql.length());
        boolean inComment = false;

        int i = 0;
        while (i < sql.length()) {
            char ch = sql.charAt(i);
            char next = i + 1 < sql.length() ? sql.charAt(i + 1) : '\0';

            if (!inComment && ch == '-' && next == '-') {
                inComment = true;
            }
            if (ch == '\n') {
                inComment = false;
                cur.append('\n');
                i++;
                continue;
            }
            if (inComment) {
                cur.append(ch);
                i++;
                continue;
            }

            cur.append(ch);
            if (ch == ';') {
                String s = cur.toString().trim();
                s = s.endsWith(";") ? s.substring(0, s.length() - 1).trim() : s;
                if (!s.isBlank()) {
                    out.add(s);
                }
                cur.setLength(0);
            }
            i++;
        }

        String tail = cur.toString().trim();
        if (tail.endsWith(";")) {
            tail = tail.substring(0, tail.length() - 1).trim();
        }
        if (!tail.isBlank()) {
            out.add(tail);
        }
        return out;
    }

    private static String preview(String s) {
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() <= 60 ? one : one.substring(0, 60) + "…";
    }
}
