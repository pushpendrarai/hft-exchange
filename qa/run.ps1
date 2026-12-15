# QA owns only the cluster it started on dedicated port 8711.
[CmdletBinding()]
param([switch]$Online,[switch]$SkipBuild)
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
$port=8711
$data=Join-Path $root "runtime\$port"
$owned=$false
function Invoke-ExchangeCase([string]$Phase) {
    & python "$PSScriptRoot\e2e.py" $Phase --port $port
    if ($LASTEXITCODE) {throw "QA phase failed: $Phase"}
}
try {
    if (!$SkipBuild) { & "$root\engine\build.ps1" -Online:$Online }
    & "$root\scripts\start.ps1" -Port $port -SkipBuild
    $owned=$true
    Invoke-ExchangeCase 'exercise'
    $risk=Get-Content -Raw "$data\launch.json" | ConvertFrom-Json | ForEach-Object { $_ } | Where-Object role -eq 'risk'
    $beat=Get-Content -Raw "$data\risk.json" | ConvertFrom-Json
    $proc=Get-Process -Id $risk.pid
    if ($beat.stage -ne 'risk' -or $beat.pid -ne $proc.Id -or $proc.ProcessName -ne 'java' -or
            $proc.StartTime.ToUniversalTime().Ticks -ne [long]$risk.ticks) {throw 'Risk process ownership mismatch'}
    $proc.Kill()
    if (!$proc.WaitForExit(5000)) {throw 'Risk worker did not exit'}
    Invoke-ExchangeCase 'worker-down'
    & "$root\scripts\stop.ps1" -Port $port
    $owned=$false
    & "$root\scripts\start.ps1" -Port $port -SkipBuild
    $owned=$true
    Invoke-ExchangeCase 'recover'
} finally {
    if ($owned) { & "$root\scripts\stop.ps1" -Port $port }
}
