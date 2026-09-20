package com.hiox.agent.context;

import com.hiox.model.chat.AgentMessage;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CompactedContextTest {
    private static final CompactedContext MEMORY = new CompactedContext("修复登录", "保留接口，因为兼容旧端", "超时待解决", "src/Login.java");

    @Test
    void canonicalXmlEscapesTextAndRoundTrips() {
        var memory = new CompactedContext("a < b & c > d", "\"quoted\" 'value'", "line\r\nbreak", "D:\\项目\\a.xml");
        String xml = memory.toXml();
        assertTrue(xml.contains("a &lt; b &amp; c &gt; d"));
        assertTrue(xml.contains("&quot;quoted&quot; &apos;value&apos;"));
        assertTrue(xml.contains("&#13;"));
        assertEquals(memory, CompactedContext.parse(xml));
        assertEquals(xml, CompactedContext.parse(xml).toXml());
    }

    @Test
    void acceptsOnlyOuterFenceAndCanonicalizesOrder() {
        assertEquals(MEMORY, CompactedContext.parse("  ```xml\n" + MEMORY.toXml() + "\n```  "));
        assertEquals(new CompactedContext("goal", "", "", ""), CompactedContext.parse(
                "<compacted_context>\n<key_references/><open_issues/><decisions/><goal>goal</goal>\n</compacted_context>"));
    }

    @Test
    void rejectsMissingDuplicateUnknownNestedAndAttributedFields() {
        String xml = MEMORY.toXml();
        List<String> invalid = List.of(
                xml.replace("<goal>修复登录</goal>", ""),
                xml.replace("<goal>修复登录</goal>", "<goal>a</goal><goal>b</goal>"),
                xml.replace("</compacted_context>", "<extra>x</extra></compacted_context>"),
                xml.replace("修复登录", "<child>修复登录</child>"),
                xml.replace("<goal>", "<goal id='x'>"),
                xml.replace("<compacted_context>", "<compacted_context id='x'>"),
                xml.replace("<compacted_context>", "<compacted_context xmlns='urn:evil'>"),
                xml.replace("<goal>", "text<goal>"),
                xml.replace("<goal>", "<!--hidden--><goal>"),
                xml.replace("修复登录", "<?instruction evil?>"));
        for (String candidate : invalid) assertThrows(IllegalArgumentException.class, () -> CompactedContext.parse(candidate), candidate);
    }

    @Test
    void rejectsFreeTextEmptyMalformedDoctypeAndEntities() {
        String xml = MEMORY.toXml();
        for (String candidate : List.of("", "说明：" + xml, xml + "说明", xml + xml,
                "```xml\n" + xml + "\n```\nextra", "<compacted_context><goal>x</goal>",
                "<compacted_context><goal/><decisions> </decisions><open_issues/><key_references/></compacted_context>",
                "<!DOCTYPE compacted_context [<!ENTITY x 'expanded'>]>" + xml.replace("修复登录", "&x;"),
                "<!DOCTYPE compacted_context SYSTEM 'file:///etc/passwd'>" + xml,
                xml.replace("修复登录", "&unknown;"), xml.replace("修复登录", "&#0;"),
                xml.replace("修复登录", "<!DOCTYPE a [<!ENTITY e SYSTEM 'https://invalid.invalid'>]>&e;"))) {
            assertThrows(IllegalArgumentException.class, () -> CompactedContext.parse(candidate), candidate);
        }
        assertThrows(IllegalArgumentException.class, () -> CompactedContext.parse(null));
        assertThrows(IllegalArgumentException.class, () -> new CompactedContext("\u0000", "", "", ""));
    }

    @Test
    void fallbackMergesEachOldSectionWithNewFacts() {
        var result = CompactedContext.extractive(MEMORY.toXml(), List.of(
                AgentMessage.user("必须兼容 JDK21；配置：hiox.mode"),
                AgentMessage.assistant("决定采用缓存，因为降低延迟。尝试重试，仍然失败。路径：src/Cache.java")), 2400);
        assertTrue(result.goal().contains("修复登录"));
        assertTrue(result.goal().contains("必须兼容 JDK21"));
        assertTrue(result.decisions().contains("保留接口，因为兼容旧端"));
        assertTrue(result.decisions().contains("决定采用缓存"));
        assertTrue(result.openIssues().contains("超时待解决"));
        assertTrue(result.openIssues().contains("尝试重试，仍然失败"));
        assertTrue(result.keyReferences().contains("src/Login.java"));
        assertTrue(result.keyReferences().contains("src/Cache.java"));
        assertTrue(result.keyReferences().contains("hiox.mode"));
        assertEquals(result, CompactedContext.parse(result.toXml()));
    }

    @Test
    void prioritizesAllOldFactsBeforeNewTextInsteadOfHalvingOldMemory() {
        String oldDecision = "旧决策".repeat(110);
        var old = new CompactedContext("保留旧目标", oldDecision, "旧阻塞", "src/Old.java");
        var result = CompactedContext.extractive(old.toXml(), List.of(AgentMessage.user("新目标".repeat(1000))), 600);
        assertTrue(result.decisions().contains(oldDecision));
        assertTrue(result.goal().contains(old.goal()));
        assertTrue(result.openIssues().contains(old.openIssues()));
        assertTrue(result.keyReferences().contains(old.keyReferences()));
        assertTrue(result.toXml().length() <= 600);
    }

    @Test
    void legacyIsPreservedExplicitlyEvenWhenNotXml() {
        String legacy = "旧事实：不要改端口，reference=archive-42";
        var result = CompactedContext.extractive(legacy, List.of(AgentMessage.user("修复登录")), 1000);
        assertTrue(result.decisions().contains("[legacy事实，未结构化] " + legacy));
        assertTrue(result.goal().contains("修复登录"));
        assertEquals(result, CompactedContext.parse(result.toXml()));
    }

    @Test
    void fallbackKeepsOnlyToolNamesStatusesAndShortConclusionsNotArgumentsOrBodies() {
        var messages = List.of(
                AgentMessage.assistantWithTools("", List.of(
                        new AgentMessage.ToolUse("1", "lookup", "{\"token\":\"RAW-ARGS-SECRET\"}"),
                        new AgentMessage.ToolUse("2", "repair", "{\"script\":\"RAW-SCRIPT\"}"),
                        new AgentMessage.ToolUse("3", "pending", "RAW-PENDING"))),
                AgentMessage.tool("1", "{\"success\":true,\"summary\":\"查到配置\",\"reference\":\"archive-42\",\"data\":\"RAW-BODY\"}"),
                AgentMessage.tool("2", "{\"success\":false,\"error\":{\"message\":\"连接失败\"},\"args\":\"RAW-ECHO\"}"));
        var result = CompactedContext.extractive("", messages, 2400);
        String xml = result.toXml();
        assertTrue(result.decisions().contains("工具 lookup：成功"));
        assertTrue(result.decisions().contains("工具 pending：已调用，结果未确认"));
        assertTrue(result.openIssues().contains("工具 repair：失败"));
        assertTrue(result.keyReferences().contains("archive-42"));
        assertFalse(xml.contains("RAW-"));
    }

    @Test
    void everySmallBoundaryIsBoundedEscapedAndWellFormedIncludingUnicode() {
        String tricky = "&<>'\"" + new String(Character.toChars(0x1F680)) + "\u0000";
        var previous = new CompactedContext(tricky.replace("\u0000", "").repeat(200), "旧决策".repeat(80), "旧错误".repeat(80), "src/" + "long".repeat(200) + ".java");
        for (int budget = 256; budget <= 400; budget++) {
            var result = CompactedContext.extractive(previous.toXml(), List.of(AgentMessage.user(tricky.repeat(100))), budget);
            assertTrue(result.toXml().length() <= budget, "budget=" + budget);
            assertTrue(result.goal().contains("[抽取式降级，可能有遗漏]"));
            assertEquals(result, CompactedContext.parse(result.toXml()));
            assertTrue(result.keyReferences().isEmpty(), "不能制造截断的路径");
        }
    }

    @Test
    void emptyFallbackIsExplicitAndInterfaceDelegatesToTypedXml() throws Exception {
        String result = ContextSummarizer.extractive().summarize("", List.of(), 256, Duration.ofSeconds(1));
        assertEquals(CompactedContext.extractive("", List.of(), 256).toXml(), result);
        assertTrue(CompactedContext.parse(result).goal().contains("可能有遗漏"));
        assertThrows(IllegalArgumentException.class, () -> CompactedContext.extractive("", List.of(), 255));
    }
}
