$ErrorActionPreference = 'Stop'
$props = @{}
Get-Content (Join-Path (Split-Path $PSScriptRoot) 'backend\src\main\resources\application.properties') |
    Where-Object { $_ -match '^\s*([^#=]+)=(.*)$' } |
    ForEach-Object { $props[$Matches[1].Trim()] = $Matches[2].Trim() }
$env:SPRING_DATASOURCE_URL = if ($env:SPRING_DATASOURCE_URL) { $env:SPRING_DATASOURCE_URL } else { $props['spring.datasource.url'] }
$env:SPRING_DATASOURCE_USERNAME = if ($env:SPRING_DATASOURCE_USERNAME) { $env:SPRING_DATASOURCE_USERNAME } else { $props['spring.datasource.username'] }
$env:SPRING_DATASOURCE_PASSWORD = if ($env:SPRING_DATASOURCE_PASSWORD) { $env:SPRING_DATASOURCE_PASSWORD } else { $props['spring.datasource.password'] }
$dbUri = [Uri]::new($env:SPRING_DATASOURCE_URL -replace '^jdbc:', '')
$dbHost = $dbUri.Host
$dbPort = $dbUri.Port
$dbName = $dbUri.AbsolutePath.TrimStart('/')
$bin = $env:NEWFORM_PG_BIN
if (!$bin) {
    $bin = Get-ChildItem "$env:ProgramFiles\PostgreSQL" -Directory |
        Where-Object { $_.Name -match '^\d+$' -and [int]$_.Name -ge 16 } |
        Sort-Object { [int]$_.Name } -Descending | Select-Object -First 1 |
        ForEach-Object { Join-Path $_.FullName 'bin' }
}
if (!$bin -or !(Test-Path "$bin\pg_ctl.exe")) { throw 'Set NEWFORM_PG_BIN to the PostgreSQL 16+ bin directory.' }
