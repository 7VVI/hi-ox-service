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
        log.info("[mysql] schema installed {}/{} statements ok", ok, stmts.size());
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
