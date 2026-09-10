package com.hiox.server.api.vo;

import java.util.List;

/** SKILL 详情：SKILL.md 原文 + 目录文件清单 + 启停状态。 */
public record SkillDetailVO(String name, String description, String body,
                            List<SkillFileVO> files, boolean enabled) {

    public record SkillFileVO(String name, long size) {
    }
}
