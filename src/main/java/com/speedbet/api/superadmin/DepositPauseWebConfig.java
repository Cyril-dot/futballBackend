package com.speedbet.api.superadmin;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Registers the deposits-paused enforcement on wallet paths only;
 * the interceptor itself narrows to deposit-start POSTs, so every
 * other wallet call (withdrawals included) is untouched.
 */
@Configuration
@RequiredArgsConstructor
public class DepositPauseWebConfig implements WebMvcConfigurer {

    private final DepositPauseInterceptor depositPauseInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(depositPauseInterceptor)
                .addPathPatterns("/api/wallet/**");
    }
}
