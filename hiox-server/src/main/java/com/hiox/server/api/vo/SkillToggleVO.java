package com.hiox.server.api.vo;

/**
 * 技能启停切换结果 VO。
 */
public record SkillToggleVO(
        /** 技能名 */
        String name,
        /** 切换后的启用状态 */
        boolean enabled) {
}
