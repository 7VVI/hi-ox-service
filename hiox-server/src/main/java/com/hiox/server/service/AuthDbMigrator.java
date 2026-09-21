package com.hiox.server.service;

import cn.dev33.satoken.secure.BCrypt;
import com.hiox.storage.mysql.leaf.LeafIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;

/**
 * 后台账号存量库迁移（幂等，沿用 SessionDbMigrator 的 @PostConstruct 模式）：
 * 建 sys_user 表 + 号段种子，并内置管理员 admin/admin123（BCrypt 现场哈希，
 * username 唯一键保证 INSERT IGNORE 幂等，不依赖 auto-schema 开关）。
 */
@Component
public class AuthDbMigrator {

    private static final Logger log = LoggerFactory.getLogger(AuthDbMigrator.class);

    private final DataSource dataSource;
    private final LeafIdGenerator leafIdGenerator;

    public AuthDbMigrator(DataSource dataSource, LeafIdGenerator leafIdGenerator) {
        this.dataSource = dataSource;
        this.leafIdGenerator = leafIdGenerator;
    }

    @PostConstruct
    void migrate() {
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS sys_user (
                      user_id     BIGINT        PRIMARY KEY,
                      username    VARCHAR(64)   NOT NULL,
                      password    VARCHAR(128)  NOT NULL,
                      nickname    VARCHAR(64)   NOT NULL DEFAULT '',
                      enabled     TINYINT       NOT NULL DEFAULT 1,
                      created_at  DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                      updated_at  DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
                      UNIQUE KEY uk_sys_user_username (username)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci""");
            st.execute("INSERT IGNORE INTO leaf_alloc(biz_tag, max_id, step, description) "
                    + "VALUES ('sys_user', 100000, 50, 'SYS USER ID')");
        } catch (Exception e) {
            log.warn("[auth] sys_user 建表迁移失败（可能库未就绪）: {}", e.toString());
            return;
        }
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT IGNORE INTO sys_user(user_id, username, password, nickname, enabled) "
                             + "VALUES (?, 'admin', ?, '管理员', 1)")) {
            ps.setLong(1, leafIdGenerator.nextId("sys_user"));
            ps.setString(2, BCrypt.hashpw("admin123"));
            int inserted = ps.executeUpdate();
            if (inserted > 0) {
                log.info("[auth] 内置管理员已种子：admin / admin123（请尽快修改默认密码）");
            }
        } catch (Exception e) {
            log.warn("[auth] 内置管理员种子失败: {}", e.toString());
        }
    }
}
