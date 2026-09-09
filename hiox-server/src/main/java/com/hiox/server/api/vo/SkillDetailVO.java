package com.hiox.server.api.vo;

import java.util.List;

/** SKILL 详情 VO（SKILL.md 原文 + 技能目录文件清单）。 */
public record SkillDetailVO(String name, String description, String body, List<SkillFileVO> files) {

    public record SkillFileVO(String name, long size) {
    }
}
