package com.hiox.agent.title;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 截断兜底策略：空白折叠 + 限长。 */
class TruncateTitleGeneratorTest {

    private final TruncateTitleGenerator g = new TruncateTitleGenerator();

    @Test
    void collapsesWhitespaceAndTrims() {
        assertEquals("帮我查 续航 参数", g.generateTitle("  帮我查\n续航\t参数  ", Duration.ZERO));
    }

    @Test
    void longTextTruncatedWithEllipsis() {
        String longText = "很".repeat(40);
        String title = g.generateTitle(longText, Duration.ZERO);
        assertEquals(13, title.length()); // 12 字 + 省略号
        assertEquals("…", title.substring(12));
    }

    @Test
    void nullAndEmptyYieldEmpty() {
        assertEquals("", g.generateTitle(null, Duration.ZERO));
        assertEquals("", g.generateTitle("  ", Duration.ZERO));
    }
}