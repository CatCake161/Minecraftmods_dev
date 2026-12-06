$ErrorActionPreference = "Stop"

function Get-MinecraftWindow {
    Get-Process java, javaw -ErrorAction SilentlyContinue |
        Where-Object { $_.MainWindowTitle -and $_.MainWindowTitle -match 'Minecraft' } |
        Select-Object -First 1
}

$deadline = (Get-Date).AddSeconds(300)
$proc = $null
while ((Get-Date) -lt $deadline) {
    $proc = Get-MinecraftWindow
    if ($proc) { break }
    Start-Sleep -Seconds 2
}
if (-not $proc) { throw "Minecraft window did not appear within 5 minutes." }
Write-Host "Window: $($proc.MainWindowTitle) (PID $($proc.Id))"

$root = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$logPath = Join-Path $root "run\logs\latest.log"
$logDeadline = (Get-Date).AddSeconds(180)
while ((Get-Date) -lt $logDeadline) {
    if (Test-Path $logPath) {
        $text = Get-Content $logPath -Tail 200 -ErrorAction SilentlyContinue
        if ($text -match 'Preparing start region for dimension minecraft:overworld') { break }
    }
    Start-Sleep -Seconds 2
}
Write-Host "World load detected; waiting 12 s..."
Start-Sleep -Seconds 12

$shell = New-Object -ComObject WScript.Shell
if (-not $shell.AppActivate($proc.Id)) {
    if (-not $shell.AppActivate($proc.MainWindowTitle)) {
        throw "Could not activate the Minecraft window."
    }
}
Start-Sleep -Milliseconds 800

function Send-Chat([string]$text) {
    $shell.SendKeys("t")
    Start-Sleep -Milliseconds 700
    $shell.SendKeys($text)
    Start-Sleep -Milliseconds 300
    $shell.SendKeys("{ENTER}")
    Start-Sleep -Milliseconds 700
}

Send-Chat "/cinema_acoustics"
Write-Host "Sent /cinema_acoustics"
Start-Sleep -Seconds 8

Send-Chat "/cinema_acoustics paths 3"
Write-Host "Sent /cinema_acoustics paths 3"
Start-Sleep -Seconds 20

Send-Chat "/cinema_ir 5"
Write-Host "Sent /cinema_ir 5"
Start-Sleep -Seconds 15

Write-Host ""
Write-Host "== R0 log excerpts =="
Get-Content $logPath -Tail 600 | Select-String -Pattern `
    'acoustics: size=|acoustics: valid=|acoustics: alpha|acoustics: late |acoustics: paths |m0 export|cinema_ir:|wet points=|reflection taps|direct=|rt60=' |
    Select-Object -Last 120 | ForEach-Object { $_.Line }

Write-Host ""
Write-Host "== Newest IRs =="
Get-ChildItem (Join-Path $root "run\cinema-ir") -Filter *.wav |
    Sort-Object LastWriteTime -Descending | Select-Object -First 3 Name, LastWriteTime, Length
