package com.hiox.server.service;

import com.hiox.server.api.vo.SysUserPageVO;
import com.hiox.server.api.vo.SysUserSaveReqVO;
import com.hiox.server.api.vo.SysUserVO;

/**
 * 后台用户管理服务：sys_user 表的增删改查（sa-token 登录账号）。
 * 密码一律 BCrypt 哈希存储；列表/详情永不回显密码。
 */
public interface SysUserService {

    /** 分页查询（username/nickname 模糊，启用状态过滤）。 */
    SysUserPageVO page(String query, Boolean enabled, int page, int size);

    /** 新增用户：username 唯一校验 + BCrypt 存密码。 */
    SysUserVO create(SysUserSaveReqVO req);

    /** 编辑用户：username 不可改；password 留空 = 不改密码。 */
    SysUserVO update(long id, SysUserSaveReqVO req);

    /** 删除用户：不可删除当前登录账号。 */
    void delete(long id);
}
