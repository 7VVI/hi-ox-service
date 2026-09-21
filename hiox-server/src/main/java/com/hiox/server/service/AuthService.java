package com.hiox.server.service;

import com.hiox.server.api.vo.AuthLoginReqVO;
import com.hiox.server.api.vo.AuthLoginVO;

/**
 * 管理台登录服务：账号密码校验 + sa-token 会话（登录/登出/当前用户）。
 * 未登录访问受限接口时 sa-token 抛 NotLoginException，由全局异常处理转 401。
 */
public interface AuthService {

    /** 账号密码登录：校验通过后写入 sa-token 会话（cookie 模式），返回用户信息。 */
    AuthLoginVO login(AuthLoginReqVO req);

    /** 登出当前会话（幂等：未登录调用无副作用）。 */
    void logout();

    /** 当前登录用户信息；未登录时抛 NotLoginException（→ 401）。 */
    AuthLoginVO me();
}
