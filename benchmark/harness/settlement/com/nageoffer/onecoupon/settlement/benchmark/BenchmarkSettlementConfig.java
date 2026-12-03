package com.nageoffer.onecoupon.settlement.benchmark;

import cn.hutool.core.util.StrUtil;
import com.nageoffer.onecoupon.settlement.common.context.UserContext;
import com.nageoffer.onecoupon.settlement.common.context.UserInfoDTO;
import jakarta.annotation.Nullable;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@Import(BenchmarkBaselineSettlementController.class)
public class BenchmarkSettlementConfig implements WebMvcConfigurer {

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new BenchmarkSettlementUserInterceptor())
                .addPathPatterns("/**")
                .order(100);
    }

    static class BenchmarkSettlementUserInterceptor implements HandlerInterceptor {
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
