$ErrorActionPreference = 'Stop'
if (!$env:JAVA_HOME -or !(Test-Path "$env:JAVA_HOME\bin\javac.exe")) {
    $settings = & java -XshowSettings:properties -version 2>&1 | Out-String
    if ($settings -notmatch '(?m)^\s*java.home = (.+?)\s*$') {
        throw 'Set JAVA_HOME to a JDK 25 installation.'
    }
    $env:JAVA_HOME = $Matches[1]
}

Push-Location $PSScriptRoot
try {
    if (!(Test-Path '.\frontend\node_modules')) {
        npm.cmd --prefix frontend ci --no-audit --no-fund
        if ($LASTEXITCODE) { throw 'npm ci failed' }
    }
    npm.cmd --prefix frontend run build
    if ($LASTEXITCODE) { throw 'Frontend build failed' }
    mvn.cmd -B -ntp -f .\backend\pom.xml clean package
    if ($LASTEXITCODE) { throw 'Backend build failed' }
    & "$env:JAVA_HOME\bin\java.exe" -jar .\backend\target\studio-0.1.0-SNAPSHOT.jar
    if ($LASTEXITCODE) { throw 'Studio stopped unexpectedly' }
} finally {
    Pop-Location
}
