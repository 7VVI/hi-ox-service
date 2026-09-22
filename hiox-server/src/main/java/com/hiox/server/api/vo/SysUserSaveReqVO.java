package com.hiox.server.api.vo;

/**
 * 用户新增/编辑请求体。
 *
 * @param id       用户 ID（空 = 新增；非空 = 编辑）
 * @param username 登录名（仅新增时生效，创建后不可改）
 * @param password 密码（新增必填；编辑留空 = 不修改密码）
 * @param nickname 显示名
 * @param enabled  是否启用
 */
public record SysUserSaveReqVO(
        Long id,
        String username,
        String password,
        String nickname,
        Boolean enabled) {
}
