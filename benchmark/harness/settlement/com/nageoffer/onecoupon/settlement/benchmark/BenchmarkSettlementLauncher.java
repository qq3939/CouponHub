package com.nageoffer.onecoupon.settlement.benchmark;

import com.nageoffer.onecoupon.settlement.SettlementApplication;
import org.springframework.boot.SpringApplication;

public class BenchmarkSettlementLauncher {
    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(SettlementApplication.class, BenchmarkSettlementConfig.class);
        app.run(args);
    }
}
