package com.hiox.server.config;

import cn.dev33.satoken.context.SaHolder;
import cn.dev33.satoken.interceptor.SaInterceptor;
import cn.dev33.satoken.router.SaRouter;
import cn.dev33.satoken.stp.StpUtil;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 管理台鉴权配置（sa-token）：
 * <ul>
 *   <li>{@code /admin/api/**} 管理接口全部需登录（放行 /admin/api/auth/login）；
 *       未登录抛 NotLoginException，由 ConsoleExceptionHandler 转 401；</li>
 *   <li>{@code /admin} 页面在 AdminConsoleController 方法内校验（未登录重定向登录页，
 *       页面返回的是视图而非 JSON，不适合走拦截器统一 401）；</li>
 *   <li>C 端 {@code /api/v1/**} 与静态资源不鉴权（C 端用户鉴权为网关层职责，见
 *       ConversationController 鉴权占位注释）。</li>
 * </ul>
 *
 * <p>前后端分离支持：CORS 全局放行（允许携带 cookie 的跨域凭据），拦截器放行
 * OPTIONS 预检（预检请求不携带 cookie，若拦下会导致跨域方连正式请求都发不出）。</p>
 */
@Configuration
public class SaTokenConfigure implements WebMvcConfigurer {

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        // allowCredentials=true 时不允许通配 "*"，用 allowedOriginPatterns
        registry.addMapping("/**")
                .allowedOriginPatterns("*")
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .allowCredentials(true)
                .maxAge(3600);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new SaInterceptor(handle -> {
                    // OPTIONS 预检不带 cookie，直接放行（双保险：CORS 映射层已短路预检）
                    if ("OPTIONS".equalsIgnoreCase(SaHolder.getRequest().getMethod())) {
                        return;
                    }
                    SaRouter.match("/admin/api/**")
                            .notMatch("/admin/api/auth/login")
                            .check(r -> StpUtil.checkLogin());
                }))
                .addPathPatterns("/admin/api/**");
    }
}
