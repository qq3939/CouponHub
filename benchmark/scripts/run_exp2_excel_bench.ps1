param(
    [string]$ExcelFile = "benchmark/data/coupon_task_100k.xlsx",
    [string]$Tag = "100k"
)
$ErrorActionPreference = "Stop"
$JAVA17 = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\java.exe" } else { "java" }
$JSTAT17 = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\jstat.exe" } else { "jstat" }
$ROOT = (Resolve-Path "$PSScriptRoot\..\..").Path
Set-Location $ROOT

foreach ($mode in @("poi", "easyexcel", "easyexcel-cnt")) {
    $stdoutLog = "$ROOT\benchmark\raw_logs\exp2_${Tag}_${mode}_stdout.log"
    $stderrLog = "$ROOT\benchmark\raw_logs\exp2_${Tag}_${mode}_stderr.log"
    $gcLogRel  = "benchmark/raw_logs/exp2_${Tag}_${mode}_gc.log"
    $jstatLog  = "$ROOT\benchmark\raw_logs\exp2_${Tag}_${mode}_jstat.log"

    Write-Output ">>> Running Experiment 2 [$Tag] mode=$mode (-Xms256m -Xmx512m -XX:+UseG1GC)..."
    $procArgs = @(
        "-Xms256m",
        "-Xmx512m",
        "-XX:+UseG1GC",
        "-Dfile.encoding=UTF-8",
        "-Xlog:gc*,gc+heap=info:file=${gcLogRel}:time,uptime,level,tags",
        "@benchmark/config/cp_arg_excel.txt",
        "com.nageoffer.onecoupon.benchmark.excel.ExcelMemoryBenchmark",
        $mode,
        $ExcelFile
    )

    $proc = Start-Process -FilePath $JAVA17 -ArgumentList $procArgs -WorkingDirectory $ROOT `
        -RedirectStandardOutput $stdoutLog -RedirectStandardError $stderrLog -NoNewWindow -PassThru

    # Attach jstat -gc -t <pid> 200 to record real external JVM GC & heap telemetry
    $jstatProc = Start-Process -FilePath $JSTAT17 -ArgumentList @("-gc", "-t", "$($proc.Id)", "200") `
        -WorkingDirectory $ROOT -RedirectStandardOutput $jstatLog -NoNewWindow -PassThru

    $proc.WaitForExit()
    Start-Sleep -Milliseconds 300
    if (-not $jstatProc.HasExited) {
        try { $jstatProc.Kill() } catch {}
    }

    Write-Output "<<< Mode=$mode exited with code=$($proc.ExitCode)"
    Get-Content $stdoutLog | Select-String -Pattern "^===|MODE=|PARSED_ROWS=|ELAPSED_MS=|OOM_TRIGGERED=|ERROR=|SAMPLED_PEAK_HEAP_MB=|POOL_PEAK_SUM_MB=|POOL_PEAKS=|GC_COUNT_TOTAL=|GC_TIME_MS_TOTAL=|GC_DETAILS=" | ForEach-Object { $_.Line }
    Write-Output ""
}
