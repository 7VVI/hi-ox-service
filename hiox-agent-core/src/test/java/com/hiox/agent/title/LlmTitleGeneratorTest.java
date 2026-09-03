package com.hiox.agent.title;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** LLM 标题清洗：取首行、去包裹引号/句尾标点、限长。 */
class LlmTitleGeneratorTest {

    @Test
    void takesFirstLineAndStripsDecoration() {
        assertEquals("HT-2000 续航咨询", LlmTitleGenerator.sanitize("HT-2000 续航咨询\n（补充说明）"));
        assertEquals("测绘仪器推荐", LlmTitleGenerator.sanitize("“测绘仪器推荐”。"));
        assertEquals("产品对比", LlmTitleGenerator.sanitize("【产品对比】"));
    }

    @Test
    void capsLengthAndHandlesBlank() {
        String longLine = "标".repeat(40);
        assertEquals(12, LlmTitleGenerator.sanitize(longLine).length());
        assertEquals("", LlmTitleGenerator.sanitize(null));
        assertEquals("", LlmTitleGenerator.sanitize("  \n "));
    }
}