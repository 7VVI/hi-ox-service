package com.hiox.server.api.vo;

/** SKILL 新建/编辑请求 VO（name 即技能目录名，编辑时不可改名）。 */
public record SkillSaveReqVO(String name, String description, String body) {
}
