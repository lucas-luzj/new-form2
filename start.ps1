$ErrorActionPreference = 'Stop'
if (!$env:JAVA_HOME -or !(Test-Path "$env:JAVA_HOME\bin\javac.exe")) {
    $settings = & java -XshowSettings:properties -version 2>&1 | Out-String
    if ($settings -notmatch '(?m)^\s*java.home = (.+?)\s*$') {
        throw 'Set JAVA_HOME to a JDK 25 installation.'
    }
    $env:JAVA_HOME = $Matches[1]
}

$root = $PSScriptRoot
Push-Location $root
try {
    if (!(Test-Path '.\frontend\node_modules')) {
        npm.cmd --prefix frontend ci --no-audit --no-fund
        if ($LASTEXITCODE) { throw 'npm ci failed' }
    }
    if (!(Test-Path '.\.newform')) { New-Item -ItemType Directory '.\.newform' | Out-Null }
    $backend = Start-Process -FilePath 'mvn.cmd' -PassThru -NoNewWindow `
        -ArgumentList '-B','-ntp','-f','backend\pom.xml','spring-boot:run' `
        -RedirectStandardOutput '.\.newform\backend-dev.log' -RedirectStandardError '.\.newform\backend-dev.err.log'
    try {
        $ready = $false
        for ($n = 0; $n -lt 120; $n++) {
            Start-Sleep -Milliseconds 500
            if ($backend.HasExited) { throw 'Backend exited. Check .newform\backend-dev.log.' }
            try {
                Invoke-WebRequest 'http://127.0.0.1:8080/api/platform/session' -UseBasicParsing -TimeoutSec 1 | Out-Null
                $ready = $true
                break
            } catch {
            }
        }
        if (!$ready) { throw 'Backend startup timed out.' }
        Write-Output 'Backend:  http://127.0.0.1:8080'
        Write-Output 'Frontend: http://127.0.0.1:5173 (hot reload, Ctrl+C to stop both)'
        npm.cmd --prefix frontend run dev
        if ($LASTEXITCODE) { throw 'Frontend dev server stopped unexpectedly.' }
    } finally {
        if ($backend -and !$backend.HasExited) {
            Start-Process -FilePath 'taskkill.exe' -ArgumentList '/PID',$backend.Id,'/T','/F' -Wait -WindowStyle Hidden
            $backend.WaitForExit()
        }
    }
} finally {
    Pop-Location
}
