# Launch one Minecraft client instance for in-game testing.
#
# Current test setup (default):
#   CUDA audio + CUDA RT + CUDA specular + unified RIR + 1600x900 window
#
# Usage:
#   .\run-test.ps1                # current test setup
#   .\run-test.ps1 -NoCuda        # force the CPU audio path
#   .\run-test.ps1 -NoCudaRT      # CUDA audio, no ray-traced field
#   .\run-test.ps1 -GlFinish      # CUDA audio + NVIDIA glFinish diagnostics
#   .\run-test.ps1 --info
#
# Extra arguments are passed to the Gradle runClient task.

param(
    [switch]$NoCuda,
    [switch]$NoCudaRT,
    [switch]$CudaRT,
    [switch]$GlFinish,
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$GradleArgs
)

$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot

$windowWidth = 1600
$windowHeight = 900

# Force UTF-8 for this console, PowerShell output and child processes.
try {
    $utf8 = [System.Text.UTF8Encoding]::new($false)
    [Console]::InputEncoding = $utf8
    [Console]::OutputEncoding = $utf8
    $OutputEncoding = $utf8
    & chcp.com 65001 | Out-Null
} catch {
    Write-Warning "Could not switch console to UTF-8: $($_.Exception.Message)"
}

# Loom 1.19.3 needs a Java 25+ JVM. Prefer the local JDKs that are known to
# work, then fall back to an existing JAVA_HOME or PATH.
$javaCandidates = @(
    'C:\Users\Whuch\.jdks\openjdk-26.0.2.1',
    'C:\Users\Whuch\AppData\Local\Programs\jdk-25',
    'C:\Users\Whuch\.jdks\temurin-21'
)
foreach ($candidate in $javaCandidates) {
    if (Test-Path -LiteralPath (Join-Path $candidate 'bin\java.exe')) {
        $env:JAVA_HOME = $candidate
        break
    }
}
if (-not $env:JAVA_HOME -and -not (Get-Command java -ErrorAction SilentlyContinue)) {
    throw 'JAVA_HOME is not set and java is not on PATH. Install JDK 25+ or set JAVA_HOME.'
}

# Pin the game window size. Minecraft reads overrideWidth/overrideHeight from
# options.txt when it creates the window; fullscreen must stay off.
$optionsPath = Join-Path $PSScriptRoot 'run\options.txt'
$options = @()
if (Test-Path -LiteralPath $optionsPath) {
    $options = [System.IO.File]::ReadAllLines($optionsPath)
}
$windowOptions = [ordered]@{
    fullscreen = 'false'
    overrideWidth = [string]$windowWidth
    overrideHeight = [string]$windowHeight
}
foreach ($key in $windowOptions.Keys) {
    $pattern = '^' + [regex]::Escape($key) + ':'
    $options = @($options | Where-Object { $_ -notmatch $pattern })
    $options += ('{0}:{1}' -f $key, $windowOptions[$key])
}
$optionsDirectory = Split-Path -Parent $optionsPath
if (-not (Test-Path -LiteralPath $optionsDirectory)) {
    New-Item -ItemType Directory -Path $optionsDirectory | Out-Null
}
[System.IO.File]::WriteAllLines($optionsPath, $options,
    [System.Text.UTF8Encoding]::new($false))

# CUDA audio is the default. Keep any unrelated JAVA_TOOL_OPTIONS the user
# already set, but replace our own toggles so the switches are authoritative.
$existingOptions = @()
if ($env:JAVA_TOOL_OPTIONS) {
    $existingOptions = $env:JAVA_TOOL_OPTIONS -split '\s+' |
        Where-Object { $_ -and $_ -notmatch '^-Dcinema\.(audio\.(cuda|cudaRT|cudaSpecular|rtEarlyDiffuse|rir|lateRir|r3low)|video\.glFinish)=' }
}
$cinemaOptions = @()
if (-not $NoCuda) {
    $cinemaOptions += '-Dcinema.audio.cuda=true'
    $cinemaOptions += '-Dcinema.audio.cudaSpecular=true'
    $cinemaOptions += '-Dcinema.audio.rtEarlyDiffuse=true'
    $cinemaOptions += '-Dcinema.audio.rir=true'
    $cinemaOptions += '-Dcinema.audio.lateRir=true'
    $cinemaOptions += '-Dcinema.audio.r3low=true'
    if (-not $NoCudaRT -or $CudaRT) {
        $cinemaOptions += '-Dcinema.audio.cudaRT=true'
    }
}
if ($GlFinish) {
    $cinemaOptions += '-Dcinema.video.glFinish=true'
}
$allOptions = @($cinemaOptions + $existingOptions | Where-Object { $_ })
if ($allOptions.Count -gt 0) {
    $env:JAVA_TOOL_OPTIONS = ($allOptions -join ' ')
} else {
    Remove-Item Env:JAVA_TOOL_OPTIONS -ErrorAction SilentlyContinue
}

if ($NoCuda) {
    Write-Host 'CUDA audio disabled; using the CPU FIR path.'
} else {
    Write-Host 'CUDA audio, CUDA specular and unified RIR enabled.'
    if ($NoCudaRT) {
        Write-Host 'CUDA ray-traced field disabled (NoCudaRT).'
    } else {
        Write-Host 'CUDA ray-traced diffuse/late field enabled.'
    }
}
if ($GlFinish) {
    Write-Host 'NVIDIA glFinish diagnostics enabled for this client.'
}

$gradlew = Join-Path $PSScriptRoot 'gradlew.bat'
if (-not (Test-Path -LiteralPath $gradlew)) {
    throw "gradlew.bat not found: $gradlew"
}

Write-Host ("Launching Minecraft test instance at {0}x{1}..." -f $windowWidth, $windowHeight)
& $gradlew runClient --console=plain @GradleArgs
exit $LASTEXITCODE
