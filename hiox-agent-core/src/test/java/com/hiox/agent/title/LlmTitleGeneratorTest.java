package com.hiox.agent.title;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** LLM 标题提取与清洗：JSON 约定解析 + 纯文本回落 + 取首行去装饰限长。 */
class LlmTitleGeneratorTest {

    // ------------------------------------------------------------- JSON 提取（提示词输出约定）

    @Test
    void extractsTitleFromPlainJson() {
        assertEquals("天气查询", LlmTitleGenerator.extractTitle("{\"title\": \"天气查询\"}"));
    }

    @Test
    void extractsTitleFromFencedJson() {
        assertEquals("Fix mobile login button", LlmTitleGenerator.extractTitle(
                "```json\n{\"title\": \"Fix mobile login button\"}\n```"));
    }

    @Test
    void extractsTitleWithSurroundingProse() {
        assertEquals("排查 CI 失败", LlmTitleGenerator.extractTitle(
                "好的，标题如下：\n{\"title\": \"排查 CI 失败\"}\n以上就是。"));
    }

    @Test
    void fallsBackToPlainTextWhenNotJson() {
        // 模型没按约定输出 JSON：整段按纯文本回落（由 sanitize 再清洗）
        assertEquals("Python scraping script", LlmTitleGenerator.extractTitle("Python scraping script"));
        assertEquals("", LlmTitleGenerator.extractTitle(null));
        assertEquals("", LlmTitleGenerator.extractTitle("  "));
    }

    @Test
    void brokenJsonFallsBackToRawText() {
        assertEquals("{\"title\": \"天气查询\"", LlmTitleGenerator.extractTitle("{\"title\": \"天气查询\""));
    }

    // ------------------------------------------------------------- 清洗

    @Test
    void takesFirstLineAndStripsDecoration() {
        assertEquals("HT-2000 续航咨询", LlmTitleGenerator.sanitize("HT-2000 续航咨询\n（补充说明）"));
        assertEquals("测绘仪器推荐", LlmTitleGenerator.sanitize("“测绘仪器推荐”。"));
        assertEquals("产品对比", LlmTitleGenerator.sanitize("【产品对比】"));
    }

    @Test
    void capsLengthAndHandlesBlank() {
        // 提示词约束 2~5 词；保险上限 20 字截断模型失控输出
        String longLine = "标".repeat(40);
        assertEquals(20, LlmTitleGenerator.sanitize(longLine).length());
        assertEquals("", LlmTitleGenerator.sanitize(null));
        assertEquals("", LlmTitleGenerator.sanitize("  \n "));
    }
}
