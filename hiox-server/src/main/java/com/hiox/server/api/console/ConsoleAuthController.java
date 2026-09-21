package com.hiox.server.api.console;

import com.hiox.common.response.ResponseHelper;
import com.hiox.common.response.Result;
import com.hiox.server.api.vo.AuthLoginReqVO;
import com.hiox.server.api.vo.AuthLoginVO;
import com.hiox.server.service.AuthService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理台登录接口：login 开放（拦截器放行），logout/me 需登录。
 * 会话走 sa-token cookie 模式——登录成功后浏览器自动携带，前端无需管理 token。
 */
@RestController
@RequestMapping("/admin/api/auth")
public class ConsoleAuthController {

    private final AuthService auth;

    public ConsoleAuthController(AuthService auth) {
        this.auth = auth;
    }

    @PostMapping("/login")
    public Result<AuthLoginVO> login(@RequestBody AuthLoginReqVO req) {
        return ResponseHelper.ok(auth.login(req));
    }

    @PostMapping("/logout")
    public Result<Void> logout() {
        auth.logout();
        return ResponseHelper.ok();
    }

    @GetMapping("/me")
    public Result<AuthLoginVO> me() {
        return ResponseHelper.ok(auth.me());
    }
}
