# 诊断并修复 Windows 沙箱 ACL：缺 WRITE_DAC/WRITE_OWNER 的目录补当前用户完全控制。
#
# 用法（在 PowerShell 里，非沙箱执行）：
#   .\scripts\repair-windows-sandbox-acl.ps1 -Path "E:\Pilot" -AllowRoot "E:\Pilot"
#
# 只加权限：不改所有者、不删拒绝 ACE、不跟符号链接/目录联接；每项变更都会回读验证后再报告。
param(
    [Parameter(Mandatory = $true)][string]$Path,
    [string]$AllowRoot = ''
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$runner = $env:PILOT_WINDOWS_SANDBOX_RUNNER
if (-not $runner) { $runner = Join-Path $root '.pilot/bin/pilot-sandbox.exe' }
if (-not (Test-Path -LiteralPath $runner -PathType Leaf)) {
    Write-Host "找不到沙箱运行器：$runner"
    Write-Host '先运行 scripts/build-windows-sandbox.ps1 构建，或设置 PILOT_WINDOWS_SANDBOX_RUNNER。'
    exit 1
}
if (-not $AllowRoot) { $AllowRoot = $Path }
$arguments = @('--repair-acl', $Path, '--allow-root', $AllowRoot)
& $runner @arguments
exit $LASTEXITCODE
