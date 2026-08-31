package com.hiox.storage.pg;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Hikari 数据源工厂 + 幂等 Schema 安装。
 * SQL 单文件 resources/db/schema.sql；按“$..$ 引用块感知的 ; 行尾”切分逐条执行，
 * pgvector 缺失等场景的错误在 DO 块内自吞，不阻塞建表。
 */
public final class PgDatabase {

    private static final Logger log = LoggerFactory.getLogger(PgDatabase.class);

    private final HikariDataSource ds;
    private final boolean vectorCapable;

    public PgDatabase(String url, String user, String password, int maxPool) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(url);
        cfg.setUsername(user);
        cfg.setPassword(password);
        cfg.setMaximumPoolSize(Math.max(2, maxPool));
        cfg.setMinimumIdle(1);
        cfg.setConnectionTimeout(5_000);
        cfg.setPoolName("hiox-pg");
        this.ds = new HikariDataSource(cfg);
        this.vectorCapable = probeVector();
        log.info("[pg] pool ready: {} (max={}, vector={})",
                url.replaceAll("\\?.*$", ""), cfg.getMaximumPoolSize(), vectorCapable ? "yes" : "no");
    }

    public Connection conn() throws SQLException {
        return ds.getConnection();
    }

    public boolean vectorCapable() {
        return vectorCapable;
    }

    private boolean probeVector() {
        try (Connection c = conn(); Statement st = c.createStatement()) {
            st.execute("SELECT '[1]'::vector");
            return true;
        } catch (SQLException e) {
            log.warn("[pg] pgvector unavailable —— 向量检索降级为纯关键词: {}", e.getMessage());
            return false;
        }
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
                log.warn("[pg] statement skipped: {} … cause: {}", preview(stmt), e.getMessage());
            }
        }
        log.info("[pg] schema installed {}/{} statements ok", ok, stmts.size());
    }

    /** 语句计数（运维自检/单测用）。 */
    public static int countStatements(String sql) {
        return splitStatements(sql).size();
    }

    /**
     * 语句切分（字符级状态机）：
     * - $$…$$ dollar-quote 内的任何内容（含分号）不构成语句边界；
     * - -- 行注释内的分号忽略；
     * - 存出的语句已剥去结尾分号。
     */
    static List<String> splitStatements(String sql) {
        var out = new ArrayList<String>();
        var cur = new StringBuilder(sql.length());
        boolean inDollar = false;
        boolean inComment = false;

        int i = 0;
        while (i < sql.length()) {
            char ch = sql.charAt(i);
            char next = i + 1 < sql.length() ? sql.charAt(i + 1) : '\0';

            if (!inDollar && ch == '-' && next == '-') {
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
            if (ch == '$' && next == '$') {
                inDollar = !inDollar;
                cur.append("$$");
                i += 2;
                continue;
            }

            cur.append(ch);
            if (!inDollar && ch == ';') {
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
        return one.length() > 60 ? one.substring(0, 60) + "…" : one;
    }
}
