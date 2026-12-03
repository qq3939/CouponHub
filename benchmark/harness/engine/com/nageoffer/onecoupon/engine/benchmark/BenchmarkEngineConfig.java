package com.nageoffer.onecoupon.engine.benchmark;

import cn.hutool.core.util.StrUtil;
import com.nageoffer.onecoupon.engine.common.context.UserContext;
import com.nageoffer.onecoupon.engine.common.context.UserInfoDTO;
import jakarta.annotation.Nullable;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@Import(BenchmarkBaselineRedeemController.class)
public class BenchmarkEngineConfig implements WebMvcConfigurer {

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // Order 100 ensures this runs AFTER UserConfiguration's UserTransmitInterceptor (default order 0)
        registry.addInterceptor(new BenchmarkMultiUserInterceptor())
                .addPathPatterns("/**")
                .order(100);
    }

    static class BenchmarkMultiUserInterceptor implements HandlerInterceptor {
        @Override
        public boolean preHandle(@Nullable HttpServletRequest request, @Nullable HttpServletResponse response, @Nullable Object handler) {
            if (request != null) {
                String headerUserId = request.getHeader("X-User-Id");
                if (StrUtil.isNotBlank(headerUserId)) {
                    UserContext.setUser(new UserInfoDTO(headerUserId.trim(), "bench_user_" + headerUserId.trim(), 1810714735922956666L));
                }
            }
            return true;
        }

        @Override
        public void afterCompletion(@Nullable HttpServletRequest request, @Nullable HttpServletResponse response, @Nullable Object handler, Exception ex) {
            UserContext.removeUser();
        }
    }
}
