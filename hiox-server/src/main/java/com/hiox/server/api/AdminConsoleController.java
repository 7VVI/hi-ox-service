package com.hiox.server.api;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.stp.StpUtil;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 运营后台控制台入口：Thymeleaf 渲染单页壳（左侧菜单 + 视图容器）。
 * 页面数据由 console 包下按业务拆分的各 *Controller（统一 Result 封装）与
 * 既有 /admin 运维端点以 JSON 提供。
 *
 * <p>Thymeleaf + Vite + Vue 混合增强模式：
 * 本壳仅服务端渲染首屏骨架；内容区交互由 Vue 组件接管（源码 hiox-server/admin-ui）。
 * {@code admin-ui.dev=true} 时页面改引 Vite Dev Server（HMR 热更新），
 * 默认引用 static/admin 下的构建产物（固定文件名，无散列）。</p>
 *
 * <p>登录控制：页面在方法内校验 sa-token 会话（未登录重定向 /admin/login，
 * 页面非 JSON 不走统一 401）；登录页放行，已登录访问登录页回跳控制台。</p>
 */
@Controller
public class AdminConsoleController {

    private final boolean adminUiDev;
    /** 静态资源版本号（应用启动时间戳）：产物文件名固定无散列，用查询参数使每次重启后浏览器缓存失效。 */
    private final String assetVersion = String.valueOf(System.currentTimeMillis());

    public AdminConsoleController(@Value("${admin-ui.dev:false}") boolean adminUiDev) {
        this.adminUiDev = adminUiDev;
    }

    @GetMapping("/admin")
    public String console(Model model, HttpServletResponse response) {
        try {
            StpUtil.checkLogin();
        } catch (NotLoginException notLoggedIn) {
            return "redirect:/admin/login";
        }
        response.setHeader("Cache-Control", "no-store, no-cache, must-revalidate");
        response.setHeader("Pragma", "no-cache");
        model.addAttribute("adminUiDev", adminUiDev);
        model.addAttribute("assetVersion", assetVersion);
        return "admin/console";
    }

    /** 登录页（自包含，不依赖 admin-ui 产物）；已登录直接回控制台。 */
    @GetMapping("/admin/login")
    public String login() {
        try {
            StpUtil.checkLogin();
            return "redirect:/admin";
        } catch (NotLoginException notLoggedIn) {
            return "admin/login";
        }
    }
}
