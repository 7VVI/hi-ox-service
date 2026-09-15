package com.hiox.server.api.vo;

/**
 * 技能 ZIP 上传创建结果 VO。
 */
public record SkillUploadVO(
        /** 创建成功的技能名（取自包内 SKILL.md frontmatter） */
        String name) {
}
