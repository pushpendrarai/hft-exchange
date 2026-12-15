[CmdletBinding()]
param([ValidateRange(1024,65515)][int]$Port=8710)
$ErrorActionPreference='Stop'
$data=Join-Path (Split-Path -Parent $PSScriptRoot) "runtime\$Port"
$manifest=Join-Path $data 'launch.json'
if (!(Test-Path -LiteralPath $manifest)) { return }
$guard=[IO.File]::Open((Join-Path $data 'startup.lock'),'OpenOrCreate','ReadWrite','None')
try {
    $owned=foreach ($entry in (Get-Content -Raw -LiteralPath $manifest | ConvertFrom-Json)) {
        $proc=Get-Process -Id $entry.pid -ErrorAction SilentlyContinue
        if ($proc -and $proc.ProcessName -in @('java','node') -and $proc.ProcessName -eq $entry.name -and
                $proc.StartTime.ToUniversalTime().Ticks -eq [long]$entry.ticks) {
            $proc
        }
    }
    [IO.File]::WriteAllText((Join-Path $data 'stop'),'stop')
    foreach ($proc in $owned) {
        if (!$proc.HasExited -and !$proc.WaitForExit(10000)) {
            Write-Warning "Process $($proc.Id) did not stop gracefully"
            $proc.Kill()
            if (!$proc.WaitForExit(5000)) {throw "Process $($proc.Id) failed to exit"}
        }
    }
    Write-Host "Stopped the exchange on $Port. Journals retained at $data"
} finally { $guard.Dispose() }
