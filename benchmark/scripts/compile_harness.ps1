$ErrorActionPreference = "Stop"
$JAVAC17 = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\javac.exe" } else { "javac" }
$ROOT = (Resolve-Path "$PSScriptRoot\..\..").Path
Set-Location $ROOT

New-Item -ItemType Directory -Force -Path "benchmark/harness/classes/engine" | Out-Null
New-Item -ItemType Directory -Force -Path "benchmark/harness/classes/settlement" | Out-Null
New-Item -ItemType Directory -Force -Path "benchmark/harness/classes/excel" | Out-Null
New-Item -ItemType Directory -Force -Path "benchmark/harness/classes/client" | Out-Null
New-Item -ItemType Directory -Force -Path "benchmark/raw_logs" | Out-Null
New-Item -ItemType Directory -Force -Path "benchmark/data" | Out-Null

$utf8NoBom = New-Object System.Text.UTF8Encoding($false)

$cpEngine = "engine/target/classes;" + ((Get-Content -Raw "benchmark/config/cp_engine.txt").Trim() -replace '\\','/')
[System.IO.File]::WriteAllText("$ROOT\benchmark\config\javac_cp_engine.txt", "-cp`n`"$cpEngine`"`n", $utf8NoBom)

$cpSettlement = "settlement/target/classes;" + ((Get-Content -Raw "benchmark/config/cp_settlement.txt").Trim() -replace '\\','/')
[System.IO.File]::WriteAllText("$ROOT\benchmark\config\javac_cp_settlement.txt", "-cp`n`"$cpSettlement`"`n", $utf8NoBom)

$cpExcel = "distribution/target/classes;merchant-admin/target/classes;" + ((Get-Content -Raw "benchmark/config/cp_distribution.txt").Trim() -replace '\\','/')
[System.IO.File]::WriteAllText("$ROOT\benchmark\config\javac_cp_excel.txt", "-cp`n`"$cpExcel`"`n", $utf8NoBom)

Write-Output "Compiling engine harness..."
& $JAVAC17 -encoding UTF-8 "@benchmark/config/javac_cp_engine.txt" -d "benchmark/harness/classes/engine" `
  "benchmark/harness/engine/com/nageoffer/onecoupon/engine/benchmark/BenchmarkBaselineRedeemController.java" `
  "benchmark/harness/engine/com/nageoffer/onecoupon/engine/benchmark/BenchmarkEngineConfig.java" `
  "benchmark/harness/engine/com/nageoffer/onecoupon/engine/benchmark/BenchmarkEngineLauncher.java"

Write-Output "Compiling settlement harness..."
& $JAVAC17 -encoding UTF-8 "@benchmark/config/javac_cp_settlement.txt" -d "benchmark/harness/classes/settlement" `
  "benchmark/harness/settlement/com/nageoffer/onecoupon/settlement/benchmark/BenchmarkBaselineSettlementController.java" `
  "benchmark/harness/settlement/com/nageoffer/onecoupon/settlement/benchmark/BenchmarkSettlementConfig.java" `
  "benchmark/harness/settlement/com/nageoffer/onecoupon/settlement/benchmark/BenchmarkSettlementLauncher.java"

Write-Output "Compiling excel harness..."
& $JAVAC17 -encoding UTF-8 "@benchmark/config/javac_cp_excel.txt" -d "benchmark/harness/classes/excel" `
  "benchmark/harness/excel/com/nageoffer/onecoupon/benchmark/excel/ExcelDataGenerator.java" `
  "benchmark/harness/excel/com/nageoffer/onecoupon/benchmark/excel/ExcelMemoryBenchmark.java"

Write-Output "Compiling HTTP load test client..."
& $JAVAC17 -encoding UTF-8 -d "benchmark/harness/classes/client" `
  "benchmark/harness/client/com/nageoffer/onecoupon/benchmark/client/LoadTestClient.java"

Write-Output "ALL HARNESS CLASSES COMPILED SUCCESSFULLY."
