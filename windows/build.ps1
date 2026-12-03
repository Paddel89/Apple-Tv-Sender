# Builds ATV-Sender.exe on Windows (PowerShell). Requires Go (https://go.dev/dl or: winget install GoLang.Go).
# Usage:  powershell -ExecutionPolicy Bypass -File windows\build.ps1 [-Out "C:\Ziel\Ordner"]
param([string]$Out = "")
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

if (-not (Get-Command go -ErrorAction SilentlyContinue)) {
    throw "Go ist nicht installiert. Installieren mit:  winget install GoLang.Go  (danach neues Terminal öffnen)"
}

$gz = Join-Path $PSScriptRoot "ffmpeg\ffmpeg.exe.gz"
if (-not (Test-Path $gz) -or (Get-Item $gz).Length -lt 1MB) {
    Write-Host "Lade FFmpeg für das Spiegeln (einmalig, ca. 22 MB) ..."
    $tmp = Join-Path $env:TEMP ("atvsender-ff-" + [guid]::NewGuid())
    New-Item -ItemType Directory -Path $tmp | Out-Null
    $tgz = Join-Path $tmp "ff.tgz"
    Invoke-WebRequest -UseBasicParsing -Uri "https://registry.npmjs.org/@ffmpeg-installer/win32-x64/-/win32-x64-4.1.0.tgz" -OutFile $tgz
    tar -xzf $tgz -C $tmp package/ffmpeg.exe
    New-Item -ItemType Directory -Force -Path (Split-Path $gz) | Out-Null
    $in = [IO.File]::OpenRead((Join-Path $tmp "package\ffmpeg.exe"))
    $outFile = [IO.File]::Create($gz)
    $z = New-Object IO.Compression.GZipStream($outFile, [IO.Compression.CompressionLevel]::Optimal)
    $in.CopyTo($z); $z.Close(); $in.Close()
    Remove-Item -Recurse -Force $tmp
}

$env:GOOS = "windows"; $env:GOARCH = "amd64"
go build -trimpath -ldflags "-H windowsgui -s -w" -o ATV-Sender.exe .
if ($LASTEXITCODE -ne 0) { throw "Build fehlgeschlagen" }
$exe = Join-Path $PSScriptRoot "ATV-Sender.exe"
if ($Out -ne "") { Copy-Item $exe -Destination $Out -Force; $exe = Join-Path $Out "ATV-Sender.exe" }
Write-Host "OK: $exe"
