[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('Start', 'Stop')]
    [string]$Action
)

$ErrorActionPreference = 'Stop'
$port = 8080
$jarPath = Join-Path $PSScriptRoot 'novel_factory-app.jar'
$statePath = Join-Path $PSScriptRoot '.novel-factory-process.json'
$hash = [Security.Cryptography.SHA256]::Create()
try {
    $directoryKey = [BitConverter]::ToString(
        $hash.ComputeHash([Text.Encoding]::UTF8.GetBytes($PSScriptRoot.ToUpperInvariant()))).Replace('-', '')
} finally {
    $hash.Dispose()
}
$mutex = New-Object Threading.Mutex($false, "Local\NovelFactory-$directoryKey")

function Get-OwnedProcess {
    if (-not (Test-Path -LiteralPath $statePath -PathType Leaf)) { return }
    $state = [IO.File]::ReadAllText($statePath) | ConvertFrom-Json
    if ($state.jarPath -ne $jarPath -or $state.started -notmatch '^\d{1,19}$' -or [int]$state.pid -le 0) {
        throw '小说工厂的进程记录无效。'
    }
    $candidate = Get-Process -Id ([int]$state.pid) -ErrorAction SilentlyContinue
    if ($null -eq $candidate) { return }
    # Keep a handle to the checked process even if Windows reuses its PID.
    $null = $candidate.Handle
    if ($candidate.HasExited -or $candidate.ProcessName -ne 'java' -or
        $candidate.StartTime.ToUniversalTime().Ticks.ToString() -ne $state.started) {
        $candidate.Dispose()
        return
    }
    return $candidate
}

function Get-Listeners {
    Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue
}

function Stop-OwnedProcessTree {
    param([Parameter(Mandatory = $true)] $Process)
    if ($Process.HasExited) { return }
    $taskkill = Join-Path $env:SystemRoot 'System32\taskkill.exe'
    if (-not (Test-Path -LiteralPath $taskkill -PathType Leaf)) { throw "未找到进程管理工具：$taskkill" }
    # 保留已验证的父进程句柄，避免 taskkill 执行期间 PID 被回收；不按进程名影响其他 Java。
    & $taskkill /PID ([string]$Process.Id) /T /F | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "小说工厂进程树未能停止（taskkill 退出码 $LASTEXITCODE），请重试。" }
    if (-not $Process.WaitForExit(5000)) { throw '小说工厂后端仍在运行，请重试。' }
}

$locked = $false
$process = $null
try {
    try {
        $locked = $mutex.WaitOne(5000)
    } catch [Threading.AbandonedMutexException] {
        $locked = $true
    }
    if (-not $locked) { throw '正在执行另一项启动或停止操作，请稍后重试。' }

    $process = Get-OwnedProcess
    if ($Action -eq 'Stop') {
        if ($null -ne $process) {
            Stop-OwnedProcessTree $process
            Write-Host '小说工厂后端及子进程已停止。'
        } else {
            Write-Host '本目录没有运行中的小说工厂后端。'
        }
        if (Test-Path -LiteralPath $statePath) { Remove-Item -LiteralPath $statePath }
        return
    }

    if ($null -eq $process) {
        if (Get-Listeners) { throw "端口 $port 已被其他进程占用。" }
        if (-not (Test-Path -LiteralPath $jarPath -PathType Leaf)) { throw "未找到应用 JAR：$jarPath" }
        $java = (Get-Command java.exe -CommandType Application | Select-Object -First 1).Source
        if (Test-Path -LiteralPath $statePath -PathType Leaf) { Remove-Item -LiteralPath $statePath }
        $logDir = Join-Path $PSScriptRoot 'data\log'
        $null = [IO.Directory]::CreateDirectory($logDir)
        $launch = @{
            FilePath = $java
            WorkingDirectory = $PSScriptRoot
            ArgumentList = @('-Dfile.encoding=UTF-8', '-jar', ('"' + $jarPath + '"'))
            WindowStyle = 'Hidden'
            PassThru = $true
            RedirectStandardOutput = Join-Path $logDir 'launcher-output.log'
            RedirectStandardError = Join-Path $logDir 'launcher-error.log'
        }
        $process = Start-Process @launch
        try {
            $state = @{
                pid = $process.Id
                started = $process.StartTime.ToUniversalTime().Ticks.ToString()
                jarPath = $jarPath
            } | ConvertTo-Json -Compress
            $tempState = "$statePath.tmp"
            [IO.File]::WriteAllText($tempState, $state)
            [IO.File]::Move($tempState, $statePath)
        } catch {
            if (-not $process.HasExited) { Stop-OwnedProcessTree $process }
            throw
        }
    }

    $mutex.ReleaseMutex()
    $locked = $false
    $deadline = [DateTime]::UtcNow.AddSeconds(60)
    while ([DateTime]::UtcNow -lt $deadline) {
        if ($process.HasExited) { throw '后端启动失败，请查看 data\log\launcher-error.log。' }
        if (Get-Listeners | Where-Object OwningProcess -eq $process.Id) {
            Start-Process "http://127.0.0.1:$port/"
            return
        }
        Start-Sleep -Milliseconds 500
    }
    throw '后端未在 60 秒内就绪，请查看 data\log\launcher-error.log。'
} finally {
    if ($null -ne $process) { $process.Dispose() }
    if ($locked) { $mutex.ReleaseMutex() }
    $mutex.Dispose()
}
