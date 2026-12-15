# Windows, Java 21, Maven, Node 22+. One data directory per base port.
[CmdletBinding()]
param(
    [ValidateRange(1024,65515)][int]$Port=8710,
    [switch]$SkipBuild,
    [switch]$Online,
    [switch]$Wait
)
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
$engine=Join-Path $root 'engine'
$data=Join-Path $root "runtime\$Port"
[IO.Directory]::CreateDirectory($data) | Out-Null
$manifest=Join-Path $data 'launch.json'
$flag=Join-Path $data 'stop'
$launched=@()
$ready=$false
$guard=[IO.File]::Open((Join-Path $data 'startup.lock'),'OpenOrCreate','ReadWrite','None')
try {
    if (Test-Path -LiteralPath $manifest) {
        foreach ($entry in (Get-Content -Raw -LiteralPath $manifest | ConvertFrom-Json)) {
            $existing=Get-Process -Id $entry.pid -ErrorAction SilentlyContinue
            if ($existing -and $existing.ProcessName -eq $entry.name -and
                    $existing.StartTime.ToUniversalTime().Ticks -eq [long]$entry.ticks) {
                throw "Already running. Use scripts/stop.ps1 -Port $Port first."
            }
        }
    }
    foreach ($p in @($Port,($Port+10),($Port+20))) {
        $probe=[Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,$p)
        try { $probe.ExclusiveAddressUse=$true; $probe.Start() } finally { $probe.Stop() }
    }
    if (!$SkipBuild) {
        & (Join-Path $engine 'build.ps1') -Online:$Online
        if (!(Test-Path -LiteralPath (Join-Path $root 'terminal\dist\index.html'))) {
            Push-Location (Join-Path $root 'terminal')
            try {
                & npm.cmd install --no-fund --no-audit
                if ($LASTEXITCODE) {throw 'npm install failed'}
                & npm.cmd run build
                if ($LASTEXITCODE) {throw 'Terminal build failed'}
            } finally { Pop-Location }
        }
    }
    $cp=[IO.File]::ReadAllText((Join-Path $engine 'classpath.txt')).Trim()
    $java=(Get-Command java.exe).Source
    $node=(Get-Command node.exe).Source
    $prefix='@jvm.args -cp "'+$cp+'" '
    $folder='"'+$data+'"'
    $roles=[ordered]@{
        risk="Worker risk $folder"
        sequencer="Worker sequencer $folder"
        matching="Worker matching $folder"
        oms="Worker oms $folder"
        telemetry="Telemetry $folder $($Port+20)"
        gateway="Gateway $folder $($Port+10)"
        desk='"'+(Join-Path $root 'scripts\desk.mjs')+'" '+$Port+' '+$folder
    }
    if (Test-Path -LiteralPath $flag) { Remove-Item -LiteralPath $flag }
    foreach ($role in $roles.Keys) {
        $program=$java
        $arguments=$prefix+$roles[$role]
        if ($role -eq 'desk') { $program=$node; $arguments=$roles[$role] }
        $child=Start-Process -FilePath $program -ArgumentList $arguments -WorkingDirectory $engine -WindowStyle Hidden -PassThru -RedirectStandardOutput "$data\$role.out.log" -RedirectStandardError "$data\$role.err.log"
        $launched+=$child
        $entries=foreach ($proc in $launched) {
            $idx=[array]::IndexOf($launched,$proc)
            [pscustomobject]@{role=@($roles.Keys)[$idx];pid=$proc.Id;name=$proc.ProcessName;ticks=$proc.StartTime.ToUniversalTime().Ticks.ToString()}
        }
        ConvertTo-Json -InputObject @($entries) | Set-Content -LiteralPath $manifest -Encoding UTF8
    }
    $deadline=[datetime]::UtcNow.AddSeconds(120)
    do {
        if ($launched.Where({$_.HasExited}).Count) {throw "Process exited. Inspect $data\*.err.log"}
        $health=$null
        try { $health=Invoke-RestMethod -Uri "http://127.0.0.1:$Port/api/health" -TimeoutSec 2 } catch {}
        if ($health.online -and $health.services.Count -eq 6) {
            $verified=@($health.services | Where-Object {
                $s=$_
                $s.online -and @($entries | Where-Object { $_.role -eq $s.stage -and $_.pid -eq $s.pid }).Count -eq 1
            })
            if ($verified.Count -eq 6 -and @($verified.pid | Sort-Object -Unique).Count -eq 6) {
                $ready=$true
                break
            }
        }
        Start-Sleep -Milliseconds 350
    } while ([datetime]::UtcNow -lt $deadline)
    if (!$ready) { throw "Six healthy JVMs were not verified. Inspect $data\*.err.log" }
    $entries | Format-Table role,pid,name
    Write-Host "Terminal http://127.0.0.1:$Port/    Monitor http://127.0.0.1:$Port/monitor/"
} finally {
    if (!$ready -and $launched.Count) {
        [IO.File]::WriteAllText($flag,'startup failed')
        foreach ($proc in $launched) {
            if (!$proc.HasExited -and !$proc.WaitForExit(5000)) { $proc.Kill() }
        }
    }
    $guard.Dispose()
}
if ($Wait) {
    try {
        while (!(Test-Path -LiteralPath $flag)) {
            if ($launched.Where({$_.HasExited}).Count) {throw "A component stopped. Inspect $data"}
            Start-Sleep -Seconds 1
        }
    } finally {
        if (!(Test-Path -LiteralPath $flag)) { & "$PSScriptRoot\stop.ps1" -Port $Port }
    }
}
