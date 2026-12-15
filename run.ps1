# PulseBalance - Windows Compile & Run Script (Java 21+)
$ErrorActionPreference = "Stop"

$RootDir = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $RootDir

Write-Host "==================================================" -ForegroundColor Cyan
Write-Host "  PulseBalance - Dynamic L4 TCP Load Balancer" -ForegroundColor Cyan
Write-Host "==================================================" -ForegroundColor Cyan

# 1. Verify java and javac exist on PATH
if (-not (Get-Command java -ErrorAction SilentlyContinue) -or -not (Get-Command javac -ErrorAction SilentlyContinue)) {
    Write-Host "[ERROR] java or javac not found on PATH. Install JDK 21+ and try again." -ForegroundColor Red
    exit 1
}

# java -version writes to stderr; temporarily allow stderr so PowerShell 5.1 does not throw
$ErrorActionPreference = "Continue"
$javaVerOutput = (& java -version 2>&1 | Out-String)
$ErrorActionPreference = "Stop"

if ($javaVerOutput -match '"(\d+)') {
    $major = [int]$Matches[1]
    if ($major -lt 21) {
        Write-Host "[ERROR] Java 21 or higher is required. Detected major version: $major" -ForegroundColor Red
        exit 1
    }
    Write-Host "[OK] Detected Java $major" -ForegroundColor Green
} else {
    Write-Host "[WARN] Could not parse Java version; continuing..." -ForegroundColor Yellow
}

# 2. Clean & prepare output directory
$OutDir = Join-Path $RootDir "out"
if (Test-Path $OutDir) {
    Remove-Item -Recurse -Force $OutDir
}
New-Item -ItemType Directory -Path $OutDir | Out-Null

# 3. Collect all .java files without UTF-8 BOM (compatible with PowerShell 5.1 & 7+)
$SourceFiles = @(Get-ChildItem -Path (Join-Path $RootDir "src") -Filter "*.java" -Recurse |
    ForEach-Object { '"' + ($_.FullName -replace '\\', '/') + '"' })

if ($SourceFiles.Count -eq 0) {
    Write-Host "[ERROR] No Java source files found under src/" -ForegroundColor Red
    exit 1
}

$ArgFile = Join-Path $OutDir "sources.txt"
$Utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllLines($ArgFile, $SourceFiles, $Utf8NoBom)

# 4. Compile with Java 21 standard library only
Write-Host "[BUILD] Compiling $($SourceFiles.Count) Java files..." -ForegroundColor Yellow
$ErrorActionPreference = "Continue"
& javac --release 21 -encoding UTF-8 -d $OutDir "@$ArgFile"
if ($LASTEXITCODE -ne 0) {
    Write-Host "[ERROR] Compilation failed." -ForegroundColor Red
    exit $LASTEXITCODE
}
Write-Host "[OK] Compilation succeeded." -ForegroundColor Green

# 5. Launch PulseBalance
Write-Host "[START] Launching PulseBalance (Proxy :8080 | Dashboard http://127.0.0.1:9090)" -ForegroundColor Cyan
Write-Host "        Press Ctrl+C to stop cleanly." -ForegroundColor DarkGray
& java -cp $OutDir com.pulsebalance.PulseBalanceApp