$ErrorActionPreference = "Stop"
$JAVA17 = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\java.exe" } else { "java" }
$ROOT = (Resolve-Path "$PSScriptRoot\..\..").Path
Set-Location $ROOT

Write-Output "=== Step 1: Creating Experiment 1 Coupon Templates via real merchant-admin API ==="
python benchmark/scripts/create_exp1_templates.py 2>&1 | Tee-Object -FilePath "benchmark/raw_logs/exp1_templates_seed.log"
$tpl = Get-Content -Raw "benchmark/config/exp1_templates.json" | ConvertFrom-Json

$shop = $tpl.shopNumber
$warmupBody = "{`"source`":0,`"shopNumber`":`"$shop`",`"couponTemplateId`":`"$($tpl.warmup_template_id)`"}"
$baseBody   = "{`"source`":0,`"shopNumber`":`"$shop`",`"couponTemplateId`":`"$($tpl.baseline_template_id)`"}"
$syncBody   = "{`"source`":0,`"shopNumber`":`"$shop`",`"couponTemplateId`":`"$($tpl.sync_lua_template_id)`"}"
$optBody    = "{`"source`":0,`"shopNumber`":`"$shop`",`"couponTemplateId`":`"$($tpl.optimized_template_id)`"}"

$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText("$ROOT\benchmark\config\exp1_body_warmup.json", $warmupBody, $utf8NoBom)
[System.IO.File]::WriteAllText("$ROOT\benchmark\config\exp1_body_baseline.json", $baseBody, $utf8NoBom)
[System.IO.File]::WriteAllText("$ROOT\benchmark\config\exp1_body_sync.json", $syncBody, $utf8NoBom)
[System.IO.File]::WriteAllText("$ROOT\benchmark\config\exp1_body_optimized.json", $optBody, $utf8NoBom)

$commonClientJvm = @(
    "-Xms256m", "-Xmx512m",
    "-Dfile.encoding=UTF-8",
    "-Djdk.httpclient.connectionPoolSize=1024",
    "-Djdk.httpclient.keepalive.timeout=60",
    "-cp", "benchmark/harness/classes/client",
    "com.nageoffer.onecoupon.benchmark.client.LoadTestClient"
)

Write-Output "`n=== Step 2: Running Experiment 1A - Baseline (Direct DB Query + Conditional Decrement, No Lua/MQ) ==="
$argsBase = $commonClientJvm + @(
    "--mode=redeem",
    "--url=http://127.0.0.1:10020/api/benchmark/user-coupon/redeem-db-baseline",
    "--warmup-url=http://127.0.0.1:10020/api/benchmark/user-coupon/redeem-db-baseline",
    "--body-file=benchmark/config/exp1_body_baseline.json",
    "--warmup-body-file=benchmark/config/exp1_body_warmup.json",
    "--concurrency=500",
    "--requests=5000",
    "--unique-users=3000",
    "--duplicate-users=100",
    "--base-user-id=3100000000000000000",
    "--warmup=400",
    "--warmup-threads=200",
    "--csv-out=benchmark/raw_logs/exp1_baseline_latencies.csv"
)
& $JAVA17 @argsBase 2>&1 | Tee-Object -FilePath "benchmark/raw_logs/exp1_baseline_summary.log"

Write-Output "`n=== Step 3: Running Experiment 1B - Intermediate (Redis Lua + Sync DB Write: /api/engine/user-coupon/redeem) ==="
$argsSync = $commonClientJvm + @(
    "--mode=redeem",
    "--url=http://127.0.0.1:10020/api/engine/user-coupon/redeem",
    "--warmup-url=http://127.0.0.1:10020/api/engine/user-coupon/redeem",
    "--body-file=benchmark/config/exp1_body_sync.json",
    "--warmup-body-file=benchmark/config/exp1_body_warmup.json",
    "--concurrency=500",
    "--requests=5000",
    "--unique-users=3000",
    "--duplicate-users=100",
    "--base-user-id=3200000000000000000",
    "--warmup=400",
    "--warmup-threads=200",
    "--csv-out=benchmark/raw_logs/exp1_sync_lua_latencies.csv"
)
& $JAVA17 @argsSync 2>&1 | Tee-Object -FilePath "benchmark/raw_logs/exp1_sync_lua_summary.log"

Write-Output "`n=== Step 4: Running Experiment 1C - Optimized (Redis Lua + RocketMQ Async: /api/engine/user-coupon/redeem-mq) ==="
$argsOpt = $commonClientJvm + @(
    "--mode=redeem",
    "--url=http://127.0.0.1:10020/api/engine/user-coupon/redeem-mq",
    "--warmup-url=http://127.0.0.1:10020/api/engine/user-coupon/redeem-mq",
    "--body-file=benchmark/config/exp1_body_optimized.json",
    "--warmup-body-file=benchmark/config/exp1_body_warmup.json",
    "--concurrency=500",
    "--requests=5000",
    "--unique-users=3000",
    "--duplicate-users=100",
    "--base-user-id=3300000000000000000",
    "--warmup=400",
    "--warmup-threads=200",
    "--csv-out=benchmark/raw_logs/exp1_optimized_mq_latencies.csv"
)
& $JAVA17 @argsOpt 2>&1 | Tee-Object -FilePath "benchmark/raw_logs/exp1_optimized_mq_summary.log"

Write-Output "`n=== Step 5: Waiting 10s for RocketMQ async consumers to finish persisting all 100 coupons ==="
Start-Sleep -Seconds 10

Write-Output "`n=== Step 6: Real MySQL & Redis Consistency Verification ==="
python benchmark/scripts/verify_exp1_db.py $($tpl.baseline_template_id) 100 2>&1 | Tee-Object -FilePath "benchmark/raw_logs/exp1_verify_db_baseline.log"
python benchmark/scripts/verify_exp1_db.py $($tpl.sync_lua_template_id) 100 2>&1 | Tee-Object -FilePath "benchmark/raw_logs/exp1_verify_db_sync_lua.log"
python benchmark/scripts/verify_exp1_db.py $($tpl.optimized_template_id) 100 2>&1 | Tee-Object -FilePath "benchmark/raw_logs/exp1_verify_db_optimized_mq.log"

Write-Output "`n=== Step 7: Inspecting Lua EXPIRE TTL observation in Redis ==="
$sampleLimitKey = docker exec onecoupon-bench-redis redis-cli -a 123456 --no-auth-warning --scan --pattern "one-coupon_engine:user-template-limit:*_$($tpl.optimized_template_id)" | Select-Object -First 3
foreach ($k in $sampleLimitKey) {
    $ttl = docker exec onecoupon-bench-redis redis-cli -a 123456 --no-auth-warning TTL $k
    Write-Output "LIMIT_KEY=$k TTL_SECONDS=$ttl" | Tee-Object -Append -FilePath "benchmark/raw_logs/exp1_verify_db_optimized_mq.log"
}
