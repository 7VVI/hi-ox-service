package com.hiox.agent.skill;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 技能注册表：frontmatter 解析、目录/正文消息格式、三层细则路径安全。 */
class SkillRegistryTest {

    @TempDir
    Path dir;

    private Path writeSkill(String dirName, String content) throws Exception {
        Path d = dir.resolve(dirName);
        Files.createDirectories(d);
        Files.writeString(d.resolve("SKILL.md"), content);
        return d;
    }

    @Test
    void loadsFrontmatter_andBuildsListing() throws Exception {
        writeSkill("troubleshoot", """
                ---
                name: troubleshoot
                description: 设备故障排查流程。当用户描述故障时使用；不适用于参数查询。
                ---

                # 故障排查流程

                1. 锁定设备与现象
                """);
        writeSkill("no-frontmatter", "# 只有正文的目录");
        Files.createDirectories(dir.resolve("no-skill-md")); // 无 SKILL.md 的目录应跳过

        var reg = new SkillRegistry(dir);

        assertEquals(2, reg.all().size(), "无 SKILL.md 的目录应跳过");
        assertTrue(reg.find("troubleshoot") != null);
        assertEquals("设备故障排查流程。当用户描述故障时使用；不适用于参数查询。",
                reg.find("troubleshoot").description());
        // 无 frontmatter 的技能：目录名作为 name，description 给出可见提示
        assertTrue(reg.find("no-frontmatter").description().contains("description"));

        String listing = reg.listing();
        assertTrue(listing.startsWith("\n<system-reminder>"));
        assertTrue(listing.contains(
                "The following skills are available for use with the Skill tool:"));
        assertTrue(listing.contains("- troubleshoot: 设备故障排查流程"));
        assertTrue(listing.contains("(file: " + dir.resolve("troubleshoot/SKILL.md") + ")"));
        assertTrue(listing.endsWith("</system-reminder>\n"));
    }

    @Test
    void contentMessage_wrapsBodyWithSystemReminder() throws Exception {
        writeSkill("s1", """
                ---
                name: s1
                description: 测试技能
                ---

                # 测试技能正文

                步骤一
                """);
        var reg = new SkillRegistry(dir);

        String msg = reg.contentMessage("s1");
        assertTrue(msg.startsWith("\n<system-reminder>"));
        assertTrue(msg.contains("技能 's1' 的完整操作指引"));
        assertTrue(msg.contains("# 测试技能正文"));
        assertTrue(msg.endsWith("</system-reminder>\n"));
        assertNull(reg.contentMessage("missing"));
    }

    @Test
    void resolveFile_blocksPathTraversal() throws Exception {
        Path secret = dir.resolve("secret.txt");
        Files.writeString(secret, "机密");
        Path skillDir = writeSkill("s1", """
                ---
                name: s1
                description: d
                ---
                正文
                """);
        Files.createDirectories(skillDir.resolve("reference"));
        Files.writeString(skillDir.resolve("reference/faq.md"), "FAQ 内容");

        var reg = new SkillRegistry(dir);

        assertEquals("FAQ 内容", Files.readString(reg.resolveFile("s1", "reference/faq.md")));
        assertNull(reg.resolveFile("s1", "../../secret.txt"), "穿越必须被拒绝");
        assertNull(reg.resolveFile("s1", "/etc/hosts"), "绝对路径必须被拒绝");
        assertNull(reg.resolveFile("s1", "missing.md"));
        assertNull(reg.resolveFile("missing", "any.md"));
    }

    @Test
    void emptyRegistry_rendersNothing() {
        var reg = SkillRegistry.empty();
        assertTrue(reg.isEmpty());
        assertEquals(List.of(), reg.all());
        assertEquals("", reg.listing());
    }
}