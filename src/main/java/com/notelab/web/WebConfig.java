package com.notelab.web;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Spring MVC 全局配置（CORS + 接口权限门禁拦截器）。
 *
 * <p>位于 {@code com.notelab.web} 顶层装配包，避免底层 {@code common} 反向依赖业务层。
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOriginPatterns(
                        "http://localhost:3000", "https://localhost:3000",
                        "http://127.0.0.1:3000", "https://127.0.0.1:3000",
                        "https://haolo.cloud", "https://www.haolo.cloud",
                        "http://117.72.32.87", "https://117.72.32.87")
                .allowedMethods("*")
                .allowedHeaders("*")
                .allowCredentials(true);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new ApiPermInterceptor())
                .addPathPatterns("/api/**");
    }
}
