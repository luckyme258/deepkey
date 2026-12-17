#Requires -Version 7.0
<#
.SYNOPSIS
  DeepKey 埋点回归：用 adb 广播把拼音注入 debug 包，跑完一批语料后拉日志。

.DESCRIPTION
  这是一次性的交互操作（输入法必须亮屏挂载），流程固定为：
    点亮屏 → 拉起调试页 → 逐条注入 → 拉日志 → 立刻息屏 → 核对 mWakefulness
  中途不空等，不重复亮屏。

.EXAMPLE
  .\debug-input.ps1
  .\debug-input.ps1 -Limit 10            # 只跑前 10 条，快速冒烟
#>
param(
    [string]$Adb = 'D:\tools\platform-tools\adb.exe',
    [string]$Corpus = (Join-Path $PSScriptRoot '..\telemetry\corpus.txt'),
    [string]$DeviceTelemetry = '/sdcard/Android/data/com.copydeep.deepkey/files/telemetry',
    [string]$LogDir = (Join-Path $env:TEMP 'deepkey-telemetry'),
    [int]$DelayMs = 400,
    [int]$Limit = 0
)

$ErrorActionPreference = 'Stop'
$Package = 'com.copydeep.deepkey'
$Receiver = "$Package/.debug.DebugInputReceiver"
$Activity = "$Package/.debug.DebugInputActivity"
$Action = 'com.copydeep.deepkey.DEBUG_INPUT'

function Invoke-Adb {
    param([Parameter(ValueFromRemainingArguments = $true)][string[]]$Args)
    $out = & $Adb @Args 2>&1
    return $out
}

if (-not (Test-Path -LiteralPath $Adb)) { throw "找不到 adb：$Adb" }
if (-not (Test-Path -LiteralPath $Corpus)) { throw "找不到语料文件：$Corpus" }

$device = (Invoke-Adb devices | Select-String 'device$')
if (-not $device) { throw '没有已连接的设备' }

$entries = Get-Content -LiteralPath $Corpus -Encoding utf8 |
    Where-Object { $_ -and -not $_.StartsWith('#') } |
    ForEach-Object {
        $p = $_ -split "`t"
        [pscustomobject]@{ Pinyin = $p[0].Trim(); Select = [int]($p[1].Trim()) }
    }
if ($Limit -gt 0) { $entries = $entries | Select-Object -First $Limit }
if ($entries.Count -eq 0) { throw '语料为空' }

Write-Host "语料 $($entries.Count) 条，开始注入"

# 确保是当前输入法
Invoke-Adb shell ime set "$Package/.ime.DeepKeyService" | Out-Null

# --- 唯一的亮屏周期：全程连续执行，结束立即息屏 ---
Invoke-Adb shell input keyevent KEYCODE_WAKEUP | Out-Null
Invoke-Adb shell wm dismiss-keyguard | Out-Null
Start-Sleep -Seconds 1

Invoke-Adb shell am start -n $Activity | Out-Null
Start-Sleep -Seconds 4

$before = (Invoke-Adb shell "wc -l $DeviceTelemetry/commit-*.tsv 2>/dev/null") -join ' '
Write-Host "注入前日志行数：$before"

foreach ($e in $entries) {
    Invoke-Adb shell am broadcast -a $Action -n $Receiver --es text $e.Pinyin --ei select $e.Select | Out-Null
    Start-Sleep -Milliseconds $DelayMs
}
Start-Sleep -Seconds 1

$after = (Invoke-Adb shell "wc -l $DeviceTelemetry/commit-*.tsv 2>/dev/null") -join ' '
Write-Host "注入后日志行数：$after"

# 埋点是每次事件直接追加写，等落盘即可，不要 kill 进程（会丢队列里的事件）
Start-Sleep -Seconds 2

# 拉日志
if (Test-Path -LiteralPath $LogDir) { Remove-Item -Recurse -Force -LiteralPath $LogDir }
New-Item -ItemType Directory -Force -Path $LogDir | Out-Null
Invoke-Adb pull $DeviceTelemetry $LogDir | Out-Null

# 立刻息屏并核对
Invoke-Adb shell input keyevent KEYCODE_SLEEP | Out-Null
Start-Sleep -Seconds 2
$power = (Invoke-Adb shell dumpsys power) -join "`n"
$state = ([regex]::Match($power, 'mWakefulness=(\w+)')).Groups[1].Value
Write-Host "息屏状态：mWakefulness=$state"

Get-ChildItem -Recurse -LiteralPath $LogDir -File -ErrorAction SilentlyContinue |
    Select-Object Name, Length

if ($state -ne 'Dozing' -and $state -ne 'Asleep') {
    Write-Warning "设备未进入休眠，请检查：mWakefulness=$state"
}
