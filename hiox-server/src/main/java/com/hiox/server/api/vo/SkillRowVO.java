package com.hiox.server.api.vo;

/** SKILL 列表行 VO（元信息来自 sys_skill，文件数来自磁盘目录）。 */
public record SkillRowVO(String name, String description, long fileCount,
                         String dirName, boolean enabled) {
}
