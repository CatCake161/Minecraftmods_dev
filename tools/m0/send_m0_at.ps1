param(
    [Parameter(Mandatory = $true)][double]$X,
    [Parameter(Mandatory = $true)][double]$Y,
    [Parameter(Mandatory = $true)][double]$Z,
    [string]$Name = "room",
    [switch]$SkipIr
)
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

$inv = [System.Globalization.CultureInfo]::InvariantCulture
$coord = "{0} {1} {2}" -f $X.ToString($inv), $Y.ToString($inv), $Z.ToString($inv)
Send-Chat "/tp @s $coord"
Write-Host "Teleported to $coord"
Start-Sleep -Seconds 4

Send-Chat "/cinema_m0 export $Name"
Write-Host "Sent /cinema_m0 export $Name"
Start-Sleep -Seconds 12

if (-not $SkipIr) {
    Send-Chat "/cinema_ir 5"
    Write-Host "Sent /cinema_ir 5"
    Start-Sleep -Seconds 12
}

Write-Host "Bundles:"
Get-ChildItem (Join-Path $root "run\cinema-m0") -Directory |
    Sort-Object LastWriteTime -Descending | Select-Object -First 4 FullName, LastWriteTime
Write-Host "Newest IRs:"
Get-ChildItem (Join-Path $root "run\cinema-ir") -Filter *.wav |
    Sort-Object LastWriteTime -Descending | Select-Object -First 3 Name, LastWriteTime, Length
