$ErrorActionPreference = "Stop"
$deadline = (Get-Date).AddSeconds(300)
$log = Join-Path $PSScriptRoot "..\run\logs\latest.log"  # unused, kept simple

function Get-MinecraftWindow {
    Get-Process java, javaw -ErrorAction SilentlyContinue |
        Where-Object { $_.MainWindowTitle -and $_.MainWindowTitle -match 'Minecraft' } |
        Select-Object -First 1
}

Write-Host "Waiting for the Minecraft window..."
$proc = $null
while ((Get-Date) -lt $deadline) {
    $proc = Get-MinecraftWindow
    if ($proc) { break }
    Start-Sleep -Seconds 2
}
if (-not $proc) { throw "Minecraft window did not appear within 5 minutes." }
Write-Host "Window: $($proc.MainWindowTitle) (PID $($proc.Id))"

# Quick-play needs time to generate/load the world after the window appears.
# Wait for the log to mention the overworld start region, then give it 12 s.
$logPath = Join-Path (Split-Path (Split-Path $PSScriptRoot -Parent) -Parent) "run\logs\latest.log"
$logDeadline = (Get-Date).AddSeconds(180)
while ((Get-Date) -lt $logDeadline) {
    if (Test-Path $logPath) {
        $text = Get-Content $logPath -Tail 200 -ErrorAction SilentlyContinue
        if ($text -match 'Preparing start region for dimension minecraft:overworld' -or
            $text -match 'ServerLevel\[spike\]') {
            break
        }
    }
    Start-Sleep -Seconds 2
}
Write-Host "World load detected; waiting 12 s for the client to settle..."
Start-Sleep -Seconds 12

$shell = New-Object -ComObject WScript.Shell
if (-not $shell.AppActivate($proc.Id)) {
    if (-not $shell.AppActivate($proc.MainWindowTitle)) {
        throw "Could not activate the Minecraft window."
    }
}
Start-Sleep -Milliseconds 800

# The quick-play path lands directly in the world; activating the window also
# unpauses single-player.  Do not press Escape here: with no screen open it
# would open the pause menu and swallow the chat key.
$shell.SendKeys("t")
Start-Sleep -Milliseconds 800
$shell.SendKeys("/cinema_m0 export room")
Start-Sleep -Milliseconds 300
$shell.SendKeys("{ENTER}")
Write-Host "Sent /cinema_m0 export room"
Start-Sleep -Seconds 12

$shell.SendKeys("t")
Start-Sleep -Milliseconds 800
$shell.SendKeys("/cinema_ir 5")
Start-Sleep -Milliseconds 300
$shell.SendKeys("{ENTER}")
Write-Host "Sent /cinema_ir 5"
Start-Sleep -Seconds 15

$root = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$bundle = Join-Path $root "run\cinema-m0"
$ir = Join-Path $root "run\cinema-ir"
Write-Host "Bundles:"
if (Test-Path $bundle) { Get-ChildItem $bundle -Directory | Select-Object FullName,LastWriteTime }
Write-Host "Newest IRs:"
if (Test-Path $ir) { Get-ChildItem $ir -Filter *.wav | Sort-Object LastWriteTime -Descending | Select-Object -First 3 Name,LastWriteTime,Length }
