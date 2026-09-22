package com.hiox.server.api.console;

import com.hiox.common.response.ResponseHelper;
import com.hiox.common.response.Result;
import com.hiox.server.api.vo.SysUserPageVO;
import com.hiox.server.api.vo.SysUserSaveReqVO;
import com.hiox.server.api.vo.SysUserVO;
import com.hiox.server.service.SysUserService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台用户管理接口（/admin/api/users，登录拦截内）：
 * 分页查询 / 新增 / 编辑 / 删除。密码 BCrypt 存储，任何接口不回显。
 */
@RestController
@RequestMapping("/admin/api/users")
public class ConsoleSysUserController {

    private final SysUserService sysUsers;

    public ConsoleSysUserController(SysUserService sysUsers) {
        this.sysUsers = sysUsers;
    }

    @GetMapping
    public Result<SysUserPageVO> page(
            @RequestParam(defaultValue = "") String query,
            @RequestParam(required = false) Boolean enabled,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ResponseHelper.ok(sysUsers.page(query, enabled, page, size));
    }

    @PostMapping
    public Result<SysUserVO> create(@RequestBody SysUserSaveReqVO req) {
        return ResponseHelper.ok(sysUsers.create(req));
    }

    @PutMapping("/{id}")
    public Result<SysUserVO> update(@PathVariable long id, @RequestBody SysUserSaveReqVO req) {
        return ResponseHelper.ok(sysUsers.update(id, req));
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable long id) {
        sysUsers.delete(id);
        return ResponseHelper.ok();
    }
}
