package com.hiox.server.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;

/**
 * 会话存量库迁移（幂等 ALTER，沿用 GraphWikiDbMigrator 的 @PostConstruct 模式）：
 * chat_context_turn 补 created_at 列（2026-09 之前的存量库建表时无此列，
 * 对话审计详情/轮次查询按 schema.sql 口径引用它，缺列会导致审计弹窗空轮次）。
 */
@Component
public class SessionDbMigrator {

    private static final Logger log = LoggerFactory.getLogger(SessionDbMigrator.class);

    private final DataSource dataSource;

    public SessionDbMigrator(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @PostConstruct
    void migrate() {
        String[][] columns = {
                // table, column, definition（与 schema.sql 口径一致）
                {"chat_context_turn", "created_at",
                        "DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)"},
        };
        for (String[] col : columns) {
            try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE " + col[0] + " ADD COLUMN " + col[1] + " " + col[2]);
                log.info("[session] 迁移：{} 增加列 {}", col[0], col[1]);
            } catch (Exception alreadyThere) {
                // 列已存在 / 表未建：静默
            }
        }
    }
}
