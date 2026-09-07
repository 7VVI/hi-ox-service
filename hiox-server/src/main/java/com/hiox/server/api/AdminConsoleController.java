package com.hiox.server.api;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 运营后台控制台入口：Thymeleaf 渲染单页壳（左侧菜单 + 视图容器）。
 * 页面数据由 console 包下按业务拆分的各 *Controller（统一 Result 封装）与
 * 既有 /admin 运维端点以 JSON 提供。
 *
 * <p>页面 HTML/JS 单文件随版本演进变化较快，强制禁缓存——
 * 否则浏览器陈旧脚本调用新版接口会出现字段错位（表现为列表空白/数据丢失）。</p>
 */
@Controller
public class AdminConsoleController {

    @GetMapping("/admin")
    public String console(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store, no-cache, must-revalidate");
        response.setHeader("Pragma", "no-cache");
        return "admin/console";
    }
}
