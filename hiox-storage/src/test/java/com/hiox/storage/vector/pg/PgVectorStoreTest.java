package com.hiox.storage.vector.pg;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PgVectorStore 纯函数单测：向量文本字面量 / PG 数组字面量（不触库）。
 */
class PgVectorStoreTest {

    @Test
    void vectorLiteralFormatsFloats() {
        assertEquals("[0.1,0.25,-0.5]", PgVectorStore.vectorLiteral(new float[]{0.1f, 0.25f, -0.5f}));
        assertEquals("[]", PgVectorStore.vectorLiteral(new float[0]));
    }

    @Test
    void arrayLiteralQuotesElements() {
        assertEquals("{}", PgVectorStore.toArrayLiteral(null));
        assertEquals("{}", PgVectorStore.toArrayLiteral(java.util.List.of()));
        assertEquals("{\"a\",\"b\"}", PgVectorStore.toArrayLiteral(java.util.List.of("a", "b")));
        // 值内双引号转义
        assertEquals("{\"say \\\"hi\\\"\"}", PgVectorStore.toArrayLiteral(java.util.List.of("say \"hi\"")));
    }
}
