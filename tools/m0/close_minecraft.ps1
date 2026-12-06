$ErrorActionPreference = "Stop"
$proc = Get-Process java, javaw -ErrorAction SilentlyContinue |
    Where-Object { $_.MainWindowTitle -and $_.MainWindowTitle -match 'Minecraft' } |
    Select-Object -First 1
if (-not $proc) { Write-Host "Minecraft is not running."; exit 0 }
Write-Host "Closing $($proc.MainWindowTitle) (PID $($proc.Id))..."
$shell = New-Object -ComObject WScript.Shell
[void]$shell.AppActivate($proc.Id)
Start-Sleep -Milliseconds 800
$shell.SendKeys("%{F4}")
$deadline = (Get-Date).AddSeconds(30)
while ((Get-Date) -lt $deadline) {
    if (-not (Get-Process -Id $proc.Id -ErrorAction SilentlyContinue)) {
        Write-Host "Closed."
        exit 0
    }
    Start-Sleep -Seconds 1
}
Write-Host "Still running; leaving it alone."
