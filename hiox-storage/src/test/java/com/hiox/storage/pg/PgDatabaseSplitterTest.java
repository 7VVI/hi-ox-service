package com.hiox.storage.pg;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PgDatabaseSplitterTest {

    @Test
    void splitsPlainStatements() {
        String sql = """
                CREATE TABLE a(id int);
                CREATE TABLE b(id int);
                """;
        List<String> out = PgDatabase.splitStatements(sql);
        assertEquals(2, out.size());
        assertTrue(out.get(0).startsWith("CREATE TABLE a"));
    }

    @Test
    void dollarQuotedDoBlocksStayIntact_despiteInnerSemicolons() {
        // RAISE NOTICE 行内含分号 —— 不得把 DO 块截断
        String sql = """
                CREATE EXTENSION IF NOT EXISTS vector;
                DO $$
                BEGIN
                  CREATE INDEX idx_t ON t USING hnsw (v vector_cosine_ops);
                EXCEPTION WHEN OTHERS THEN
                  RAISE NOTICE 'skip: %', SQLERRM;
                END $$;
                CREATE TABLE c(id int);
                """;
        List<String> out = PgDatabase.splitStatements(sql);
        assertEquals(3, out.size(), "DO 块必须作为完整语句: " + out);
        assertTrue(out.get(1).startsWith("DO $$"));
        assertTrue(out.get(1).contains("RAISE NOTICE") && out.get(1).trim().endsWith("END $$"));
        assertEquals(3, PgDatabase.countStatements(sql));
    }

    @Test
    void commentOnlyLinesSkipped() {
        String sql = """
                -- 全是注释的一行;
                CREATE TABLE d(id int);
                """;
        assertEquals(1, PgDatabase.splitStatements(sql).size());
    }

    @Test
    void md5HelperProduces32HexChars_stableAcrossCalls() {
        String h = com.hiox.storage.vec.PgHybridRetriever.md5Hex("HT-2000 续航45分钟");
        assertEquals(32, h.length());
        assertEquals(h, com.hiox.storage.vec.PgHybridRetriever.md5Hex("HT-2000 续航45分钟"));
    }
}
