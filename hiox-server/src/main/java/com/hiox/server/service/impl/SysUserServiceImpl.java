package com.hiox.server.service.impl;

import cn.dev33.satoken.secure.BCrypt;
import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hiox.server.api.common.ConsoleException;
import com.hiox.server.api.vo.SysUserPageVO;
import com.hiox.server.api.vo.SysUserSaveReqVO;
import com.hiox.server.api.vo.SysUserVO;
import com.hiox.server.service.SysUserService;
import com.hiox.storage.mysql.entity.SysUserEntity;
import com.hiox.storage.mysql.leaf.LeafIdGenerator;
import com.hiox.storage.mysql.mapper.SysUserMapper;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 后台用户管理实现：MyBatis-Plus 分页 + BCrypt 密码。
 * 安全口径：新增必填 password（≥6 位）；编辑留空不改密码；不可删除当前登录账号。
 */
@Service
public class SysUserServiceImpl implements SysUserService {

    /** 内置管理员账号（AuthDbMigrator 种子）：系统保留，任何编辑/删除操作均拒绝。 */
    private static final String BUILTIN_ADMIN = "admin";

    private final SysUserMapper users;
    private final LeafIdGenerator leafIdGenerator;

    public SysUserServiceImpl(SysUserMapper users, LeafIdGenerator leafIdGenerator) {
        this.users = users;
        this.leafIdGenerator = leafIdGenerator;
    }

    @Override
    public SysUserPageVO page(String query, Boolean enabled, int page, int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(Math.max(1, size), 100);
        var wrapper = Wrappers.<SysUserEntity>lambdaQuery()
                .and(query != null && !query.isBlank(), w -> w
                        .like(SysUserEntity::getUsername, query.trim())
                        .or()
                        .like(SysUserEntity::getNickname, query.trim()))
                .eq(enabled != null, SysUserEntity::getEnabled, enabled)
                .orderByDesc(SysUserEntity::getCreatedAt);
        Page<SysUserEntity> result = users.selectPage(new Page<>(safePage, safeSize), wrapper);
        List<SysUserVO> items = result.getRecords().stream()
                .map(SysUserServiceImpl::toVo)
                .toList();
        return new SysUserPageVO(result.getTotal(), safePage, safeSize, items);
    }

    @Override
    public SysUserVO create(SysUserSaveReqVO req) {
        String username = nz(req.username());
        String password = nz(req.password());
        if (username.isEmpty()) {
            throw new ConsoleException("用户名不能为空");
        }
        if (password.length() < 6) {
            throw new ConsoleException("密码至少 6 位");
        }
        Long exists = users.selectCount(
                Wrappers.<SysUserEntity>lambdaQuery().eq(SysUserEntity::getUsername, username));
        if (exists != null && exists > 0) {
            throw new ConsoleException("用户名已存在：" + username);
        }
        SysUserEntity row = new SysUserEntity();
        row.setUserId(leafIdGenerator.nextId("sys_user"));
        row.setUsername(username);
        row.setPassword(BCrypt.hashpw(password));
        row.setNickname(nz(req.nickname()).isEmpty() ? username : nz(req.nickname()));
        row.setEnabled(!Boolean.FALSE.equals(req.enabled()));
        users.insert(row);
        return toVo(row);
    }

    @Override
    public SysUserVO update(long id, SysUserSaveReqVO req) {
        SysUserEntity row = users.selectById(id);
        if (row == null) {
            throw new ConsoleException("用户不存在", 404);
        }
        if (BUILTIN_ADMIN.equals(row.getUsername())) {
            throw new ConsoleException("内置管理员账号不允许修改");
        }
        // username 创建后不可改（登录名是各处引用键）；req.username() 即使传了也忽略
        if (req.password() != null && !req.password().isBlank()) {
            if (req.password().length() < 6) {
                throw new ConsoleException("密码至少 6 位");
            }
            row.setPassword(BCrypt.hashpw(req.password()));
        }
        if (req.nickname() != null) {
            row.setNickname(req.nickname().isBlank() ? row.getUsername() : req.nickname().trim());
        }
        if (req.enabled() != null) {
            if (!req.enabled() && id == currentUserId()) {
                throw new ConsoleException("不能停用当前登录账号");
            }
            row.setEnabled(req.enabled());
        }
        users.updateById(row);
        return toVo(row);
    }

    @Override
    public void delete(long id) {
        SysUserEntity row = users.selectById(id);
        if (row == null) {
            throw new ConsoleException("用户不存在", 404);
        }
        if (BUILTIN_ADMIN.equals(row.getUsername())) {
            throw new ConsoleException("内置管理员账号不允许删除");
        }
        if (id == currentUserId()) {
            throw new ConsoleException("不能删除当前登录账号");
        }
        users.deleteById(id);
    }

    private long currentUserId() {
        try {
            return StpUtil.getLoginIdAsLong();
        } catch (Exception notLogin) {
            return -1; // 未登录上下文（理论不可达：接口在登录拦截内）
        }
    }

    private static SysUserVO toVo(SysUserEntity row) {
        String createdAt = row.getCreatedAt() == null ? ""
                : row.getCreatedAt().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        return new SysUserVO(row.getUserId(), row.getUsername(), row.getNickname(),
                Boolean.TRUE.equals(row.getEnabled()), createdAt);
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }
}
