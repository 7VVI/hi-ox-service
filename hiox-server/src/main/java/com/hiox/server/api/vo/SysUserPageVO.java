package com.hiox.server.api.vo;

import java.util.List;

/**
 * 用户分页返回体。
 *
 * @param total 总记录数
 * @param page  当前页码（从 1 起）
 * @param size  每页条数
 * @param items 当前页用户列表
 */
public record SysUserPageVO(
        long total,
        int page,
        int size,
        List<SysUserVO> items) {
}
