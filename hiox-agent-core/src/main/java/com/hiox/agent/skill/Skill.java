package com.hiox.agent.skill;

import java.nio.file.Path;

/**
 * 一个技能 = 独立、可按需加载的知识包（Claude Code Agent Skills 机制）。
 *
 * @param name        技能名（SKILL.md frontmatter，缺省用目录名）
 * @param description 路由描述：写"何时该用我"而非"我能做什么"，目录可见
 * @param body        SKILL.md 正文（去掉 frontmatter），按需加载
 * @param baseDir     技能目录（三层细则子文档的读取根，路径访问限制在此目录内）
 */
public record Skill(String name, String description, String body, Path baseDir) {
}
