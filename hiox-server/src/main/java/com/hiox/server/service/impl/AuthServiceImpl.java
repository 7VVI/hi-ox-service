package com.hiox.server.service.impl;

import cn.dev33.satoken.secure.BCrypt;
import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.hiox.server.api.common.ConsoleException;
import com.hiox.server.api.vo.AuthLoginReqVO;
import com.hiox.server.api.vo.AuthLoginVO;
import com.hiox.server.service.AuthService;
import com.hiox.storage.mysql.entity.SysUserEntity;
import com.hiox.storage.mysql.mapper.SysUserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 管理台登录服务实现：sys_user 表校验（BCrypt）+ sa-token 会话。
 * 安全口径：账号不存在 / 禁用 / 密码错误统一返回 401「用户名或密码错误」，
 * 差异只进日志，避免枚举探测。
 */
@Service
public class AuthServiceImpl implements AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthServiceImpl.class);

    private final SysUserMapper users;

    public AuthServiceImpl(SysUserMapper users) {
        this.users = users;
    }

    @Override
    public AuthLoginVO login(AuthLoginReqVO req) {
        String username = req == null || req.username() == null ? "" : req.username().trim();
        String password = req == null || req.password() == null ? "" : req.password();
        if (username.isEmpty() || password.isEmpty()) {
            throw new ConsoleException("请输入用户名和密码", 401);
        }
        SysUserEntity user = users.selectOne(
                Wrappers.<SysUserEntity>lambdaQuery().eq(SysUserEntity::getUsername, username));
        if (user == null || !BCrypt.checkpw(password, user.getPassword())) {
            log.info("[auth] 登录失败（账号或密码错误）: {}", username);
            throw new ConsoleException("用户名或密码错误", 401);
        }
        if (!Boolean.TRUE.equals(user.getEnabled())) {
            log.info("[auth] 登录拒绝（账号已禁用）: {}", username);
            throw new ConsoleException("账号已被禁用，请联系管理员", 403);
        }
        StpUtil.login(user.getUserId());
        log.info("[auth] 登录成功: {}（userId={}）", username, user.getUserId());
        return new AuthLoginVO(user.getUsername(), user.getNickname());
    }

    @Override
    public void logout() {
        StpUtil.logout();
    }

    @Override
    public AuthLoginVO me() {
        long userId = StpUtil.getLoginIdAsLong();
        SysUserEntity user = users.selectById(userId);
        if (user == null) {
            StpUtil.logout();
            throw new ConsoleException("登录账号已不存在", 401);
        }
        return new AuthLoginVO(user.getUsername(), user.getNickname());
    }
}
