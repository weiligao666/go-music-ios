param(
    [string]$Task = ":shared:compileKotlinIosArm64",
    [string]$Extra = ""
)

$ErrorActionPreference = "Continue"
$env:KONAN_DATA_DIR = "D:\gradle-cache\konan"
Set-Location "D:\artical download\deepseek-harness\REA\go-music-dl-ios"

$log = "D:\artical download\deepseek-harness\REA\go-music-dl-ios\build\check.log"
New-Item -ItemType Directory -Force -Path (Split-Path $log) | Out-Null

# Fail fast instead of hanging on unreachable hosts (this machine cannot resolve maven.pkg.jetbrains.space).
$jvmArgs = @(
    "-Dorg.gradle.internal.http.connectionTimeout=20000",
    "-Dorg.gradle.internal.http.socketTimeout=30000",
    "-Dorg.gradle.internal.repository.max.retries=1"
)

$argList = @($Task, "--console=plain", "-Pkonan.data.dir=D:/gradle-cache/konan") + $jvmArgs
if ($Extra -ne "") { $argList += $Extra -split " " }

$raw = & .\gradlew.bat @argList *>&1 | Out-String
[System.IO.File]::WriteAllText($log, $raw, (New-Object System.Text.UTF8Encoding($false)))

Write-Output "=== EXIT: $LASTEXITCODE ==="
$errors = ($raw -split "`r?`n") | Where-Object { $_ -match '^e: ' }
Write-Output "=== ERROR COUNT: $($errors.Count) ==="
$errors | Select-Object -First 60 | ForEach-Object { $_ -replace 'e: file:///D:/artical%20download/deepseek-harness/REA/go-music-dl-ios/shared/src/', '' }
Write-Output "=== BUILD RESULT ==="
($raw -split "`r?`n") | Where-Object { $_ -match '^BUILD |^> |^\* What went wrong' } | Select-Object -Last 25
