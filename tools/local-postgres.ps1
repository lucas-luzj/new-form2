$ErrorActionPreference = 'Stop'
if ($env:NEWFORM_DB_URL -and $env:NEWFORM_DB_URL -ne 'jdbc:postgresql://127.0.0.1:55438/postgres') { return }

$bin = $env:NEWFORM_PG_BIN
if (!$bin) {
    $bin = Get-ChildItem "$env:ProgramFiles\PostgreSQL" -Directory |
        Where-Object { $_.Name -match '^\d+$' -and [int]$_.Name -ge 16 } |
        Sort-Object { [int]$_.Name } -Descending | Select-Object -First 1 |
        ForEach-Object { Join-Path $_.FullName 'bin' }
}
if (!$bin -or !(Test-Path "$bin\pg_ctl.exe")) { throw 'Set NEWFORM_PG_BIN to the PostgreSQL 16+ bin directory.' }
$root = Join-Path (Split-Path $PSScriptRoot) '.newform'
$data = Join-Path $root 'data'
$keyFile = Join-Path $root 'local.key'
if (!(Test-Path $root)) { New-Item -ItemType Directory $root | Out-Null }
if (!(Test-Path $keyFile)) {
    if (Test-Path $data) { throw 'Local database key missing. Restore it before starting.' }
    $bytes = New-Object byte[] 32
    [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
    $password = ConvertTo-SecureString ([Convert]::ToBase64String($bytes)) -AsPlainText -Force
    ConvertFrom-SecureString $password | Set-Content -Path $keyFile
}
$secret = Get-Content $keyFile | ConvertTo-SecureString
$env:NEWFORM_DB_USER = 'newform'
$env:NEWFORM_DB_PASSWORD = [Net.NetworkCredential]::new('', $secret).Password
if (!(Test-Path "$data\PG_VERSION")) {
    $initFile = [IO.Path]::GetTempFileName()
    try {
        [IO.File]::WriteAllText($initFile, $env:NEWFORM_DB_PASSWORD, [Text.Encoding]::ASCII)
        & "$bin\initdb.exe" -D $data -U newform -A scram-sha-256 "--pwfile=$initFile" --encoding=UTF8 --locale=C
        if ($LASTEXITCODE) { throw 'Could not initialize the private development database.' }
    } finally {
        Remove-Item -LiteralPath $initFile
    }
}
& "$bin\pg_ctl.exe" -D $data status *> $null
if ($LASTEXITCODE -ne 0) {
    & "$bin\pg_ctl.exe" -D $data -l "$root\postgres.log" -o '-p 55438 -h 127.0.0.1' -w start
    if ($LASTEXITCODE) { throw 'Could not start the private database on port 55438.' }
}
$env:NEWFORM_DB_URL = 'jdbc:postgresql://127.0.0.1:55438/postgres'
