$ErrorActionPreference = 'Stop'
Push-Location (Split-Path $PSScriptRoot)
try {
    . .\tools\local-postgres.ps1
    if ($env:NEWFORM_DB_URL -ne 'jdbc:postgresql://127.0.0.1:55438/postgres') {
        throw 'Browser verification requires the local development database.'
    }
    $env:PGPASSWORD = $env:NEWFORM_DB_PASSWORD
    $schema = 'verify_' + [guid]::NewGuid().ToString('N')
    $pgArgs = @('-h','127.0.0.1','-p','55438','-d','postgres','-U','newform','-X','-w','-q')
    & "$bin\psql.exe" @pgArgs -c "create schema $schema"
    if ($LASTEXITCODE) { throw 'Could not create the test schema.' }
    $env:NEWFORM_DB_URL += "?currentSchema=$schema"
    $env:NEWFORM_E2E = 'isolated'
    $service = $null
    try {
        $jdk = if (Test-Path "$env:JAVA_HOME\bin\java.exe") { $env:JAVA_HOME } else {
            $settings = & java -XshowSettings:properties -version 2>&1 | Out-String
            if ($settings -notmatch '(?m)^\s*java.home = (.+?)\s*$') { throw 'JDK not found.' }
            $Matches[1]
        }
        $service = Start-Process -FilePath "$jdk\bin\java.exe" -PassThru -NoNewWindow `
            -ArgumentList '-jar','backend\target\studio-0.1.0-SNAPSHOT.jar','--server.port=18081',`
                '--studio.model.url=','--studio.model.name=','--studio.model.key=','--DEEPSEEK_API_KEY=','--DEEPSEEK_MODEL=' `
            -RedirectStandardOutput '.newform\e2e.log'
        for ($n=0; $n -lt 60; $n++) {
            Start-Sleep -Milliseconds 500
            if ($service.HasExited) { throw 'Test service exited. Check .newform\e2e.log.' }
            if (Select-String -Path '.newform\e2e.log' -SimpleMatch 'Started StudioApplication' -Quiet) { break }
        }
        if ($n -eq 60) { throw 'Test service startup timed out.' }
        Push-Location frontend
        try {
            & .\node_modules\.bin\playwright.cmd test workspace.spec.ts --reporter=line --timeout=150000 --output=..\.newform\browser-results
            if ($LASTEXITCODE) { throw 'Workspace verification failed.' }
        } finally {
            Pop-Location
        }
    } finally {
        if ($service -and !$service.HasExited) {
            Stop-Process -Id $service.Id
            $service.WaitForExit()
        }
        $registry = & "$bin\psql.exe" @pgArgs -At -c "select to_regclass('$schema.nf_rehearsal') is not null"
        if ($LASTEXITCODE) { throw 'Could not inspect the test rehearsal registry.' }
        if ($registry -eq 't') {
            $spaces = & "$bin\psql.exe" @pgArgs -At -c "select 'sim_' || replace(id::text,'-','') from $schema.nf_rehearsal"
            if ($LASTEXITCODE) { throw 'Could not list test rehearsals.' }
            foreach ($space in $spaces) {
                if ($space -notmatch '^sim_[0-9a-f]{32}$') { throw 'Invalid test rehearsal schema.' }
                & "$bin\psql.exe" @pgArgs -c "drop schema if exists $space cascade"
                if ($LASTEXITCODE) { throw 'Could not clean up a test rehearsal.' }
            }
        }
        & "$bin\psql.exe" @pgArgs -c "drop schema $schema cascade"
        if ($LASTEXITCODE) { throw 'Could not clean up the test schema.' }
    }
} finally {
    Pop-Location
}
