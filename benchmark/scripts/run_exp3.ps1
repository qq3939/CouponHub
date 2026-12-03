$ErrorActionPreference = "Stop"
$JAVA17 = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\java.exe" } else { "java" }
$ROOT = (Resolve-Path "$PSScriptRoot\..\..").Path
Set-Location $ROOT

$USER_ID = "1810518709471555585"
$BODY_FILE = "benchmark/config/exp3_query_body.json"

Write-Output "=== Step 1: Seeding 50 realistic coupons for user $USER_ID via real merchant-admin + Redis ==="
python benchmark/scripts/seed_exp3_redis.py $USER_ID 50 2>&1 | Tee-Object -FilePath "benchmark/raw_logs/exp3_seed_50coupons.log"

Write-Output "`n=== Step 2: Verifying Functional Equivalence (Baseline vs Optimized) ==="
python benchmark/scripts/verify_exp3_correctness.py $BODY_FILE $USER_ID 2>&1 | Tee-Object -FilePath "benchmark/raw_logs/exp3_equivalence_check.log"

$commonClientJvm = @(
    "-Xms256m", "-Xmx512m",
    "-Dfile.encoding=UTF-8",
    "-Djdk.httpclient.connectionPoolSize=128",
    "-Djdk.httpclient.keepalive.timeout=60",
    "-cp", "benchmark/harness/classes/client",
    "com.nageoffer.onecoupon.benchmark.client.LoadTestClient"
)

# --- BASELINE (Loop Single HGETALL + Serial Calculation) ---
Write-Output "`n=== Step 3A: Experiment 3 Baseline Warm-up (30 requests) ==="
& $JAVA17 @($commonClientJvm + @(
    "--mode=settlement",
    "--url=http://127.0.0.1:10030/api/benchmark/settlement/coupon-query-baseline",
    "--body-file=$BODY_FILE",
    "--concurrency=1",
    "--requests=30",
    "--warmup=0",
    "--fixed-user-id=$USER_ID"
)) | Out-Null

python benchmark/scripts/redis_cmdstats.py reset | Out-Null
Write-Output "=== Step 3B: Experiment 3 Baseline Measured (100 sequential requests, 50 coupons) ==="
& $JAVA17 @($commonClientJvm + @(
    "--mode=settlement",
    "--url=http://127.0.0.1:10030/api/benchmark/settlement/coupon-query-baseline",
    "--body-file=$BODY_FILE",
    "--concurrency=1",
    "--requests=100",
    "--warmup=0",
    "--fixed-user-id=$USER_ID",
    "--csv-out=benchmark/raw_logs/exp3_baseline_seq100_latencies.csv"
)) 2>&1 | Tee-Object -FilePath "benchmark/raw_logs/exp3_baseline_seq100_summary.log"
python benchmark/scripts/redis_cmdstats.py show 2>&1 | Tee-Object -FilePath "benchmark/raw_logs/exp3_baseline_seq100_redis_stats.log"

# --- OPTIMIZED (Redis Pipeline + CompletableFuture Parallel Calculation) ---
Write-Output "`n=== Step 4A: Experiment 3 Optimized Warm-up (30 requests) ==="
& $JAVA17 @($commonClientJvm + @(
    "--mode=settlement",
    "--url=http://127.0.0.1:10030/api/settlement/coupon-query",
    "--body-file=$BODY_FILE",
    "--concurrency=1",
    "--requests=30",
    "--warmup=0",
    "--fixed-user-id=$USER_ID"
)) | Out-Null

python benchmark/scripts/redis_cmdstats.py reset | Out-Null
Write-Output "=== Step 4B: Experiment 3 Optimized Measured (100 sequential requests, 50 coupons) ==="
& $JAVA17 @($commonClientJvm + @(
    "--mode=settlement",
    "--url=http://127.0.0.1:10030/api/settlement/coupon-query",
    "--body-file=$BODY_FILE",
    "--concurrency=1",
    "--requests=100",
    "--warmup=0",
    "--fixed-user-id=$USER_ID",
    "--csv-out=benchmark/raw_logs/exp3_optimized_seq100_latencies.csv"
)) 2>&1 | Tee-Object -FilePath "benchmark/raw_logs/exp3_optimized_seq100_summary.log"
python benchmark/scripts/redis_cmdstats.py show 2>&1 | Tee-Object -FilePath "benchmark/raw_logs/exp3_optimized_seq100_redis_stats.log"

# --- SUPPLEMENTARY CONCURRENT TEST (20 threads x 500 requests) ---
Write-Output "`n=== Step 5A: Supplementary Concurrent Load (20 threads, 500 reqs) - Baseline ==="
& $JAVA17 @($commonClientJvm + @(
    "--mode=settlement",
    "--url=http://127.0.0.1:10030/api/benchmark/settlement/coupon-query-baseline",
    "--body-file=$BODY_FILE",
    "--concurrency=20",
    "--requests=500",
    "--warmup=50",
    "--fixed-user-id=$USER_ID",
    "--csv-out=benchmark/raw_logs/exp3_baseline_c20_latencies.csv"
)) 2>&1 | Tee-Object -FilePath "benchmark/raw_logs/exp3_baseline_c20_summary.log"

Write-Output "`n=== Step 5B: Supplementary Concurrent Load (20 threads, 500 reqs) - Optimized ==="
& $JAVA17 @($commonClientJvm + @(
    "--mode=settlement",
    "--url=http://127.0.0.1:10030/api/settlement/coupon-query",
    "--body-file=$BODY_FILE",
    "--concurrency=20",
    "--requests=500",
    "--warmup=50",
    "--fixed-user-id=$USER_ID",
    "--csv-out=benchmark/raw_logs/exp3_optimized_c20_latencies.csv"
)) 2>&1 | Tee-Object -FilePath "benchmark/raw_logs/exp3_optimized_c20_summary.log"
