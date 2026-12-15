#Requires -RunAsAdministrator
<#
.SYNOPSIS
  One-time WSL2 + Ubuntu install for the Cinema M0 PFFDTD run.

.DESCRIPTION
  Must run in an elevated PowerShell. Installs WSL2 and Ubuntu 24.04, then
  asks for a reboot. After the reboot, run tools/m0/setup_pffdtd.sh inside
  Ubuntu (see docs/acoustics/stages/M0-PFFDTD-VALIDATION.md).

.NOTES
  The RTX 5070 Laptop is sm_120; PFFDTD's stock Makefile targets sm_35 and
  must be patched, which setup_pffdtd.sh does automatically.
#>

$ErrorActionPreference = "Stop"

$principal = [Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    Write-Error "Run this script from an elevated PowerShell (Run as administrator)."
}

Write-Host "== Cinema M0: WSL2 + Ubuntu 24.04 =="
Write-Host "This enables the Windows Subsystem for Linux and Virtual Machine Platform."
Write-Host "A reboot is required before the next step."
Write-Host ""

# Enable the two features explicitly. wsl --install normally does this, but
# doing it first makes the failure mode obvious on locked-down machines.
Write-Host "Enabling Microsoft-Windows-Subsystem-Linux and VirtualMachinePlatform..."
dism.exe /online /enable-feature /featurename:Microsoft-Windows-Subsystem-Linux /all /norestart | Out-Host
dism.exe /online /enable-feature /featurename:VirtualMachinePlatform /all /norestart | Out-Host

Write-Host ""
Write-Host "Installing WSL2 and Ubuntu 24.04 (this can take a few minutes)..."
wsl.exe --install -d Ubuntu-24.04

Write-Host ""
Write-Host "Defaulting new distros to WSL2..."
wsl.exe --set-default-version 2

Write-Host ""
Write-Host "Done. Reboot Windows now, then open Ubuntu once to create your Linux user."
Write-Host "Next: copy tools/m0/setup_pffdtd.sh into Ubuntu (or run it from /mnt/c) and execute:"
Write-Host "  bash tools/m0/setup_pffdtd.sh"
Write-Host ""
Write-Host "After setup, verify from Ubuntu:"
Write-Host "  nvidia-smi"
Write-Host "  ~/pffdtd/c_cuda/fdtd_main_gpu_single.x"
