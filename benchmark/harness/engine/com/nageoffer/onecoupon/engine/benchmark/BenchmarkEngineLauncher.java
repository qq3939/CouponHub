package com.nageoffer.onecoupon.engine.benchmark;

import com.nageoffer.onecoupon.engine.EngineApplication;
import org.springframework.boot.SpringApplication;

public class BenchmarkEngineLauncher {
    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(EngineApplication.class, BenchmarkEngineConfig.class);
        app.run(args);
    }
}
