# 诊断并修复 Windows 沙箱 ACL：缺 WRITE_DAC/WRITE_OWNER 的目录补当前用户完全控制。
#
# 用法（PowerShell，非沙箱执行；沙箱里的令牌改不了 ACL）：
#   .\scripts\repair-windows-sandbox-acl.ps1 -Path "E:\Pilot" -AllowRoot "E:\Pilot"
#
# 只加权限：不改所有者、不删拒绝 ACE、不跟符号链接/目录联接；每项变更回读验证后才报告。
# 给了 -Out（默认 <仓库>/.pilot/acl-repair）时会写：
#   acl-report.jsonl   每个目录的处理结果
#   acl-backup.jsonl   修复前的 DACL（SDDL）
#   acl-restore.ps1    按反向顺序回滚的命令
param(
    [Parameter(Mandatory = $true)][string]$Path,
    [string]$AllowRoot = '',
    [string]$Out = ''
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$runner = $env:PILOT_WINDOWS_SANDBOX_RUNNER
if (-not $runner) {
    $dataRunner = if ($env:PILOT_DATA_DIR) { Join-Path $env:PILOT_DATA_DIR 'bin/pilot-sandbox.exe' } else { '' }
    $runner = if ($dataRunner -and (Test-Path -LiteralPath $dataRunner -PathType Leaf)) {
        $dataRunner
    } else {
        Join-Path $root '.pilot/bin/pilot-sandbox.exe'
    }
}
if (-not (Test-Path -LiteralPath $runner -PathType Leaf)) {
    Write-Host "找不到沙箱运行器：$runner"
    Write-Host '先运行 scripts/build-windows-sandbox.ps1 构建，或设置 PILOT_WINDOWS_SANDBOX_RUNNER。'
    exit 1
}
if (-not $AllowRoot) { $AllowRoot = $Path }
if (-not $Out) { $Out = Join-Path $root '.pilot/acl-repair' }
$arguments = @('--repair-acl', $Path, '--allow-root', $AllowRoot, '--out', $Out)
& $runner @arguments
exit $LASTEXITCODE
