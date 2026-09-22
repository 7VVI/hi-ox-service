package com.hiox.server.api.vo;

/**
 * 后台用户列表/详情条目（不含密码，永不回显）。
 *
 * @param id        用户 ID
 * @param username  登录名（唯一，创建后不可改）
 * @param nickname  显示名
 * @param enabled   是否启用（禁用后拒绝登录）
 * @param createdAt 创建时间（yyyy-MM-dd HH:mm）
 */
public record SysUserVO(
        Long id,
        String username,
        String nickname,
        boolean enabled,
        String createdAt) {
}
