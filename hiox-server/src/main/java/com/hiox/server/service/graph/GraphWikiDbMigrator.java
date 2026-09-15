package com.hiox.server.service.graph;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;

/**
 * 图谱 / Wiki 存量库迁移（幂等 ALTER，沿用 KbIngestWorker 的 @PostConstruct 模式）：
 * kb_library 补 graph/wiki 开关与本体列，kb_document 补任务态列；
 * 随后把上次进程中断遗留的 PROCESSING 任务放回队列。
 */
@Component
public class GraphWikiDbMigrator {

    private static final Logger log = LoggerFactory.getLogger(GraphWikiDbMigrator.class);

    private final DataSource dataSource;
    private final com.hiox.storage.mysql.mapper.KbDocumentMapper kbDocuments;

    public GraphWikiDbMigrator(DataSource dataSource,
                               com.hiox.storage.mysql.mapper.KbDocumentMapper kbDocuments) {
        this.dataSource = dataSource;
        this.kbDocuments = kbDocuments;
    }

    @PostConstruct
    void migrateAndRecover() {
        String[][] columns = {
                // table, column, definition
                {"kb_library", "graph_enabled", "TINYINT NOT NULL DEFAULT 0"},
                {"kb_library", "wiki_enabled", "TINYINT NOT NULL DEFAULT 0"},
                {"kb_library", "ontology", "TEXT NOT NULL DEFAULT ('{}')"},
                {"kb_document", "graph_status", "VARCHAR(16) NOT NULL DEFAULT ('')"},
                {"kb_document", "graph_error", "VARCHAR(512) NOT NULL DEFAULT ('')"},
                {"kb_document", "graph_retry_count", "INT NOT NULL DEFAULT 0"},
                {"kb_document", "wiki_status", "VARCHAR(16) NOT NULL DEFAULT ('')"},
                {"kb_document", "wiki_error", "VARCHAR(512) NOT NULL DEFAULT ('')"},
                {"kb_document", "wiki_retry_count", "INT NOT NULL DEFAULT 0"},
                {"kb_wiki_page", "category", "VARCHAR(64) NOT NULL DEFAULT ('')"},
        };
        for (String[] col : columns) {
            try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE " + col[0] + " ADD COLUMN " + col[1] + " " + col[2]);
                log.info("[graph-wiki] 迁移：{} 增加列 {}", col[0], col[1]);
            } catch (Exception alreadyThere) {
                // 列已存在 / 表未建：静默
            }
        }
        try {
            int g = kbDocuments.resetGraphProcessingToPending();
            int w = kbDocuments.resetWikiProcessingToPending();
            if (g > 0 || w > 0) {
                log.info("[graph-wiki] 启动恢复：{} 个图谱任务、{} 个 Wiki 任务已放回队列", g, w);
            }
        } catch (Exception ignoreNotMigrated) {
            // 列缺失等情况静默（轮询同样安全跳过）
        }
    }
}
