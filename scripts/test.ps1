param(
    [string]$JavaHome,
    [string]$PostgresBin,
    [switch]$DownloadPostgres,
    [string]$EnvFile,
    [switch]$LiveTokenPlan,
    [switch]$BillingOnly,
    [switch]$EmailOnly,
    [switch]$ReferenceOnly
)

. (Join-Path $PSScriptRoot 'common.ps1')
Assert-Node
if ($LiveTokenPlan -and ($env:STUDIO_LIVE_PROVIDER_TEST -ne 'true' -or -not $env:STUDIO_LIVE_TOKEN_PLAN_KEY)) {
    throw 'Real generation requires an explicit live-test flag and a temporary Key injected through process environment.'
}
$previousJavaHome = $env:JAVA_HOME
$previous = if ($EnvFile) { Import-StudioEnvironment $EnvFile } else { [System.Collections.Generic.Dictionary[string, string]]::new() }
foreach ($key in @('STUDIO_TEST_JDBC_URL','STUDIO_TEST_DB_USER','STUDIO_TEST_DB_PASSWORD','STUDIO_TEST_ALLOW_DATABASE_CREATE')) {
    if (-not $previous.ContainsKey($key)) { $previous[$key] = [Environment]::GetEnvironmentVariable($key, 'Process') }
}
$databaseProcess = $null
$workspace = $null
$completed = $false
try {
    $env:JAVA_HOME = Resolve-JavaHome $JavaHome
    if (-not (Test-Path -LiteralPath (Join-Path $script:RepositoryRoot 'artifacts/backend/studio-backend.jar'))) { throw 'Run scripts/build.ps1 before tests.' }
    if ($DownloadPostgres) {
        if ($PostgresBin) { throw 'Choose either -PostgresBin or -DownloadPostgres.' }
        $archive = & node (Join-Path $PSScriptRoot 'prepare-postgres.mjs')
        if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL download failed.' }
        $toolDirectory = Split-Path -Parent $archive
        $extracted = Join-Path $toolDirectory 'runtime'
        if (-not (Test-Path -LiteralPath (Join-Path $extracted 'bin/postgres.exe'))) {
            [System.IO.Compression.ZipFile]::ExtractToDirectory($archive, $toolDirectory, $true)
            New-Item -ItemType Directory -Path $extracted -Force | Out-Null
            & tar.exe -xf (Join-Path $toolDirectory 'postgres-windows-x86_64.txz') -C $extracted
            if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL extraction failed.' }
        }
        $PostgresBin = Join-Path $extracted 'bin'
    }
    if ($PostgresBin) {
        $PostgresBin = [System.IO.Path]::GetFullPath($PostgresBin)
        foreach ($tool in @('initdb.exe','postgres.exe','pg_ctl.exe')) {
            if (-not (Test-Path -LiteralPath (Join-Path $PostgresBin $tool) -PathType Leaf)) { throw "Missing PostgreSQL tool $tool" }
        }
        $workspace = Join-Path $script:RepositoryRoot ('.work/test-db-' + [guid]::NewGuid().ToString('N'))
        New-Item -ItemType Directory -Path $workspace -Force | Out-Null
        $passwordFile = Join-Path $workspace 'password.txt'
        $password = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
        [IO.File]::WriteAllText($passwordFile, $password, [Text.UTF8Encoding]::new($false))
        & (Join-Path $PostgresBin 'initdb.exe') -D (Join-Path $workspace 'data') -U studio_test_admin --encoding=UTF8 --locale=C --auth=scram-sha-256 "--pwfile=$passwordFile" *> (Join-Path $workspace 'initdb.log')
        if ($LASTEXITCODE -ne 0) { throw "PostgreSQL initialization failed. Inspect $workspace/initdb.log" }
        Remove-Item -LiteralPath $passwordFile -Force
        $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
        $listener.Start()
        $port = $listener.LocalEndpoint.Port
        $listener.Stop()
        $dataDirectory = Join-Path $workspace 'data'
        $arguments = @('-D', ('"' + $dataDirectory + '"'), '-h', '127.0.0.1', '-p', $port)
        $databaseProcess = Start-Process -FilePath (Join-Path $PostgresBin 'postgres.exe') -ArgumentList $arguments -PassThru -WindowStyle Hidden -RedirectStandardOutput (Join-Path $workspace 'postgres.log') -RedirectStandardError (Join-Path $workspace 'postgres-error.log')
        $env:STUDIO_TEST_JDBC_URL = "jdbc:postgresql://127.0.0.1:$port/postgres"
        $env:STUDIO_TEST_DB_USER = 'studio_test_admin'
        $env:STUDIO_TEST_DB_PASSWORD = $password
        $env:STUDIO_TEST_ALLOW_DATABASE_CREATE = 'true'
        $ready = $false
        for ($attempt = 0; $attempt -lt 80; $attempt++) {
            if ($databaseProcess.HasExited) { throw "PostgreSQL stopped. Inspect $workspace/postgres-error.log" }
            if ((Test-Path -LiteralPath (Join-Path $workspace 'postgres-error.log')) -and
                (Select-String -LiteralPath (Join-Path $workspace 'postgres-error.log') -Pattern 'ready to accept connections' -Quiet)) { $ready = $true; break }
            Start-Sleep -Milliseconds 250
        }
        if (-not $ready) { throw "PostgreSQL startup timed out. Inspect $workspace/postgres-error.log" }
    }
    $nodeArguments = @((Join-Path $script:RepositoryRoot 'tests/integration/run.mjs'))
    if ($LiveTokenPlan) { $nodeArguments += '--live-token-plan' }
    if ($BillingOnly) { $nodeArguments += '--billing-only' }
    if ($EmailOnly) { $nodeArguments += '--email-only' }
    if ($ReferenceOnly) { $nodeArguments += '--reference-only' }
    & node @nodeArguments
    if ($LASTEXITCODE -ne 0) { throw 'Integration tests failed. Inspect artifacts/test-results.' }
    $completed = $true
} finally {
    if ($databaseProcess -and -not $databaseProcess.HasExited) {
        & (Join-Path $PostgresBin 'pg_ctl.exe') -D (Join-Path $workspace 'data') -m fast -w stop | Out-Null
        if ($LASTEXITCODE -ne 0) { Write-Warning 'PostgreSQL could not stop cleanly; its test workspace was retained.' }
    }
    if ($workspace -and (Test-Path -LiteralPath (Join-Path $workspace 'password.txt'))) { Remove-Item -LiteralPath (Join-Path $workspace 'password.txt') -Force }
    if ($completed -and $workspace -and (-not $databaseProcess -or $databaseProcess.HasExited)) {
        $allowedRoot = (Join-Path $script:RepositoryRoot '.work') + [IO.Path]::DirectorySeparatorChar
        $resolved = [IO.Path]::GetFullPath($workspace)
        if ($resolved.StartsWith($allowedRoot, [StringComparison]::OrdinalIgnoreCase) -and
            -not ((Get-Item -LiteralPath $resolved).Attributes -band [IO.FileAttributes]::ReparsePoint)) {
            Remove-Item -LiteralPath $resolved -Recurse -Force
        }
    }
    Restore-StudioEnvironment $previous
    $env:JAVA_HOME = $previousJavaHome
}
