package com.hiox.storage.mysql;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MySqlDatabaseSplitterTest {

    @Test
    void splitsPlainStatements() {
        String sql = """
                CREATE TABLE a(id int);
                CREATE TABLE b(id int);
                """;
        List<String> out = MySqlDatabase.splitStatements(sql);
        assertEquals(2, out.size());
        assertTrue(out.get(0).startsWith("CREATE TABLE a"));
    }

    @Test
    void inlineFulltextAndForeignKeysStayIntact() {
        // schema.sql 的真实形态：索引/外键内联在建表语句内，整条执行不被截断
        String sql = """
                CREATE TABLE IF NOT EXISTS kb_chunk (
                  chunk_id   BIGINT AUTO_INCREMENT PRIMARY KEY,
                  document_id VARCHAR(64) NOT NULL,
                  content    MEDIUMTEXT  NOT NULL,
                  FULLTEXT KEY ft_chunk_content (content) WITH PARSER ngram,
                  CONSTRAINT fk_chunk_document FOREIGN KEY (document_id)
                    REFERENCES kb_document(doc_id) ON DELETE CASCADE
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
                """;
        List<String> out = MySqlDatabase.splitStatements(sql);
        assertEquals(1, out.size(), "建表语句必须作为完整语句: " + out);
        assertTrue(out.get(0).contains("WITH PARSER ngram"));
        assertEquals(1, MySqlDatabase.countStatements(sql));
    }

    @Test
    void commentOnlyLinesSkipped() {
        String sql = """
                -- 全是注释的一行;
                CREATE TABLE d(id int);
                """;
        assertEquals(1, MySqlDatabase.splitStatements(sql).size());
    }

    @Test
    void md5HelperProduces32HexChars_stableAcrossCalls() {
        String h = com.hiox.common.util.Digests.md5Hex(
                "HT-2000 续航45分钟".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(32, h.length());
        assertEquals(h, com.hiox.common.util.Digests.md5Hex(
                "HT-2000 续航45分钟".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
}
