param([switch]$Online)
$ErrorActionPreference = 'Stop'
Push-Location $PSScriptRoot
try {
    $deps = Join-Path $PSScriptRoot 'target/deps.txt'
    $classes = Join-Path $PSScriptRoot 'out'
    $resolve = $Online -or !(Test-Path -LiteralPath $deps) -or
        ((Get-Item pom.xml).LastWriteTimeUtc -gt (Get-Item $deps).LastWriteTimeUtc)
    if (!$resolve) {
        foreach ($jar in ([IO.File]::ReadAllText($deps).Trim() -split ';')) {
            if (!(Test-Path -LiteralPath $jar)) { $resolve = $true; break }
        }
    }
    if ($resolve) {
        $options = @('-B', '-ntp', 'org.apache.maven.plugins:maven-dependency-plugin:3.6.1:build-classpath',
                     '-Dmdep.outputFile=target/deps.txt', '-Dmdep.regenerateFile=true')
        if (!$Online) { $options += '-o' }
        & mvn.cmd @options
        if ($LASTEXITCODE -ne 0) { throw 'Dependency resolution failed. Use build.ps1 -Online to populate a fresh Maven cache.' }
    }
    $libraries = [IO.File]::ReadAllText($deps).Trim()
    $sources = @(Get-ChildItem -LiteralPath src -Filter '*.java' -File | Select-Object -ExpandProperty FullName)
    [IO.Directory]::CreateDirectory($classes) | Out-Null
    & javac -encoding UTF-8 --release 21 -proc:none -classpath $libraries -d $classes @sources
    if ($LASTEXITCODE -ne 0) { throw 'Java compilation failed' }
    [IO.File]::WriteAllText((Join-Path $PSScriptRoot 'classpath.txt'), "$classes;$libraries")
    Write-Output "Compiled $($sources.Count) Java source files."
} finally {
    Pop-Location
}
