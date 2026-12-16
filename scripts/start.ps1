param(
    [ValidateSet('user-api','admin-api','worker','migrate','provision-user','provision-admin')]
    [string]$Role = 'user-api',
    [string]$JavaHome,
    [string]$EnvFile,
    [int]$Port
)

. (Join-Path $PSScriptRoot 'common.ps1')
if (-not $EnvFile) { $EnvFile = Join-Path $script:RepositoryRoot '.env.local' }
$previous = Import-StudioEnvironment $EnvFile
$previousJavaHome = $env:JAVA_HOME
foreach ($key in @('STUDIO_DB_USER','STUDIO_DB_PASSWORD')) {
    if (-not $previous.ContainsKey($key)) { $previous[$key] = [Environment]::GetEnvironmentVariable($key, 'Process') }
}
try {
    $env:JAVA_HOME = Resolve-JavaHome $JavaHome
    $prefix = @{'user-api'='USER';'admin-api'='ADMIN';'worker'='WORKER';'migrate'='MIGRATION';'provision-user'='PROVISION_USER';'provision-admin'='PROVISION_ADMIN'}[$Role]
    foreach ($suffix in @('USER','PASSWORD')) {
        $value = [Environment]::GetEnvironmentVariable("STUDIO_${prefix}_DB_$suffix", 'Process')
        if (-not [string]::IsNullOrEmpty($value)) { [Environment]::SetEnvironmentVariable("STUDIO_DB_$suffix", $value, 'Process') }
    }
    $jar = Join-Path $script:RepositoryRoot 'artifacts/backend/studio-backend.jar'
    if (-not (Test-Path -LiteralPath $jar -PathType Leaf)) { throw 'Run scripts/build.ps1 before starting the application.' }
    $arguments = @('-jar', $jar, "--spring.profiles.active=release,$Role", '--server.address=127.0.0.1')
    if ($Port) { $arguments += "--server.port=$Port" }
    elseif ($Role -eq 'admin-api') { $arguments += '--server.port=8081' }
    & (Join-Path $env:JAVA_HOME 'bin/java.exe') @arguments
    if ($LASTEXITCODE -ne 0) { throw "Java process exited with code $LASTEXITCODE." }
} finally {
    Restore-StudioEnvironment $previous
    $env:JAVA_HOME = $previousJavaHome
}
