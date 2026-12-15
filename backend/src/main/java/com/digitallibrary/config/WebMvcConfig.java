package com.digitallibrary.config;

import com.digitallibrary.web.PageSizeLimitInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Registers the page-size cap for all /api/** endpoints. */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    private final PageSizeLimitInterceptor pageSizeLimitInterceptor;

    public WebMvcConfig(PageSizeLimitInterceptor pageSizeLimitInterceptor) {
        this.pageSizeLimitInterceptor = pageSizeLimitInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(pageSizeLimitInterceptor).addPathPatterns("/api/**");
    }
}
