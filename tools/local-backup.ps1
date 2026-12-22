param([ValidatePattern('^newform-[0-9]{8}-[0-9]{6}-[0-9a-f]{8}\.dump$')][string]$Restore)

$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\local-postgres.ps1"
if ($env:NEWFORM_DB_URL -ne 'jdbc:postgresql://127.0.0.1:55438/postgres') {
    throw 'Only the private development database is supported.'
}

$folder = Join-Path $root 'backups'
$pgArgs = @('-h', '127.0.0.1', '-p', '55438', '-U', 'newform', '-w')
$previous = $env:PGPASSWORD
try {
    $env:PGPASSWORD = $env:NEWFORM_DB_PASSWORD
    $suffix = [guid]::NewGuid().ToString('N').Substring(0,8)
    if (!$Restore) {
        if (!(Test-Path $folder)) { New-Item -ItemType Directory $folder | Out-Null }
        $file = Join-Path $folder "newform-$(Get-Date -Format 'yyyyMMdd-HHmmss')-$suffix.dump"
        & "$bin\pg_dump.exe" @pgArgs -d postgres -n public --exclude-table-data=public.nf_rehearsal --exclude-table-data=public.nf_proposal --exclude-table-data=public.nf_visit_proposal --exclude-table-data=public.nf_release_review -Fc -f "$file.partial"
        if ($LASTEXITCODE) { throw 'Backup failed. Do not restore partial files.' }
        & "$bin\pg_restore.exe" --list "$file.partial" | Out-Null
        if ($LASTEXITCODE) { throw 'Cannot read the backup catalog.' }
        Move-Item -LiteralPath "$file.partial" -Destination $file
        Write-Output "Backup: $file"
    } else {
        $file = Join-Path $folder $Restore
        if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw 'Backup not found.' }
        $copy = "newform_restore_$suffix"
        & "$bin\createdb.exe" @pgArgs -T template0 $copy
        if ($LASTEXITCODE) { throw 'Could not create a separate restore database.' }
        & "$bin\pg_restore.exe" @pgArgs -d $copy --clean --if-exists --single-transaction --no-owner --no-privileges $file
        if ($LASTEXITCODE) { throw "Restore failed in $copy. Original database unchanged." }
        & "$bin\psql.exe" @pgArgs -X -d $copy -c 'select (select count(*) from nf_app) as apps, (select count(*) from nf_release) as releases, (select count(*) from nf_history) as events;'
        if ($LASTEXITCODE) { throw "Cannot verify platform tables in $copy." }
        Write-Output "Restored separately: jdbc:postgresql://127.0.0.1:55438/$copy"
    }
} finally {
    $env:PGPASSWORD = $previous
}
