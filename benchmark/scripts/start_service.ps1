param(
    [Parameter(Mandatory=$true)][ValidateSet("merchant-admin", "engine", "settlement", "distribution")][string]$Service
)
$ErrorActionPreference = "Stop"
$JAVA17 = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\java.exe" } else { "java" }
$ROOT = (Resolve-Path "$PSScriptRoot\..\..").Path
Set-Location $ROOT

switch ($Service) {
    "merchant-admin" {
        $cp = "benchmark/config;merchant-admin/target/classes;" + ((Get-Content -Raw "benchmark/config/cp_merchant_admin.txt").Trim() -replace '\\','/')
        $main = "com.nageoffer.onecoupon.merchant.admin.MerchantAdminApplication"
        $jvm = @("-Xms256m", "-Xmx512m", "-Dfile.encoding=UTF-8")
        $args = @(
            "--spring.datasource.url=jdbc:shardingsphere:classpath:shardingsphere-merchant-admin.yaml",
            "--mybatis-plus.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl"
        )
    }
    "engine" {
        $cp = "benchmark/config;benchmark/harness/classes/engine;engine/target/classes;" + ((Get-Content -Raw "benchmark/config/cp_engine.txt").Trim() -replace '\\','/')
        $main = "com.nageoffer.onecoupon.engine.benchmark.BenchmarkEngineLauncher"
        $jvm = @("-Xms512m", "-Xmx1024m", "-Dfile.encoding=UTF-8")
        $args = @(
            "--spring.datasource.url=jdbc:shardingsphere:classpath:shardingsphere-engine.yaml",
            "--spring.datasource.hikari.maximum-pool-size=30",
            "--mybatis-plus.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl",
            "--logging.level.com.nageoffer.onecoupon.framework.web.GlobalExceptionHandler=OFF",
            "--server.tomcat.threads.max=200",
            "--server.tomcat.accept-count=1000"
        )
    }
    "settlement" {
        $cp = "benchmark/config;benchmark/harness/classes/settlement;settlement/target/classes;" + ((Get-Content -Raw "benchmark/config/cp_settlement.txt").Trim() -replace '\\','/')
        $main = "com.nageoffer.onecoupon.settlement.benchmark.BenchmarkSettlementLauncher"
        $jvm = @("-Xms256m", "-Xmx512m", "-Dfile.encoding=UTF-8")
        $args = @(
            "--spring.datasource.url=jdbc:shardingsphere:classpath:shardingsphere-settlement.yaml",
            "--framework.cache.redis.prefix=",
            "--mybatis-plus.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl"
        )
    }
    "distribution" {
        $cp = "config;../distribution/target/classes;" + ((Get-Content -Raw "benchmark/config/cp_distribution.txt").Trim() -replace '\\','/')
        $main = "com.nageoffer.onecoupon.distribution.DistributionApplication"
        $jvm = @("-Xms256m", "-Xmx512m", "-Dfile.encoding=UTF-8")
        $args = @(
            "--spring.datasource.url=jdbc:shardingsphere:classpath:shardingsphere-distribution.yaml",
            "--mybatis-plus.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl"
        )
    }
}

$workDir = $ROOT
if ($Service -eq "distribution") {
    New-Item -ItemType Directory -Force -Path "$ROOT\benchmark\tmp" | Out-Null
    $workDir = "$ROOT\benchmark"
}

$logFile = "benchmark/raw_logs/service_${Service}.log"
$errFile = "benchmark/raw_logs/service_${Service}_err.log"
$argFile = "$ROOT\benchmark\config\cp_arg_${Service}.txt"
[System.IO.File]::WriteAllText($argFile, "-cp`n`"$cp`"`n", (New-Object System.Text.UTF8Encoding($false)))

$argRef = if ($Service -eq "distribution") { "@config/cp_arg_${Service}.txt" } else { "@benchmark/config/cp_arg_${Service}.txt" }
$fullArgs = $jvm + @($argRef, $main) + $args
Write-Output "Starting $Service (workdir=$workDir) -> log: $logFile (direct file redirect, no pipe bottleneck)"
$p = Start-Process -FilePath $JAVA17 -ArgumentList $fullArgs -WorkingDirectory $workDir `
    -RedirectStandardOutput "$ROOT\$logFile" -RedirectStandardError "$ROOT\$errFile" -NoNewWindow -PassThru
Write-Output "Started PID=$($p.Id)"
$p.WaitForExit()
