param(
    [string]$JavaHome,
    [string]$MavenRepository,
    [switch]$Offline,
    [switch]$SkipInstall
)

. (Join-Path $PSScriptRoot 'common.ps1')
$previousJavaHome = $env:JAVA_HOME
$previousMavenHome = $env:MAVEN_USER_HOME
try {
    $env:JAVA_HOME = Resolve-JavaHome $JavaHome
    Assert-Node
    $env:MAVEN_USER_HOME = Join-Path $script:RepositoryRoot '.work/cache/maven-home'
    if (-not $MavenRepository) { $MavenRepository = Join-Path $script:RepositoryRoot '.work/cache/m2' }
    $MavenRepository = [System.IO.Path]::GetFullPath($MavenRepository)
    $wrapper = Join-Path $script:RepositoryRoot 'backend/mvnw.cmd'
    $backendOutput = Join-Path $script:RepositoryRoot 'artifacts/backend'
    Reset-GeneratedDirectory $backendOutput
    $arguments = @('--batch-mode', '--no-transfer-progress', "-Dmaven.repo.local=$MavenRepository", '-f', (Join-Path $script:RepositoryRoot 'backend/pom.xml'))
    if ($Offline) { $arguments += '--offline' }
    & $wrapper @arguments clean package
    if ($LASTEXITCODE -ne 0) { throw 'Backend build failed.' }
    Copy-Item -LiteralPath (Join-Path $script:RepositoryRoot 'backend/target/studio-backend-0.1.0-SNAPSHOT.jar') -Destination (Join-Path $backendOutput 'studio-backend.jar')
    foreach ($app in @('web', 'admin')) {
        $appRoot = Join-Path $script:RepositoryRoot "frontend/$app"
        if (-not $SkipInstall) {
            $npmArguments = @('--prefix', $appRoot, 'ci', '--no-audit', '--no-fund', '--cache', (Join-Path $script:RepositoryRoot '.work/cache/npm'))
            if ($Offline) { $npmArguments += '--offline' }
            & npm.cmd @npmArguments
            if ($LASTEXITCODE -ne 0) { throw "Dependency installation failed for $app." }
        }
        & npm.cmd --prefix $appRoot run build
        if ($LASTEXITCODE -ne 0) { throw "Frontend build failed for $app." }
        $destination = Join-Path $script:RepositoryRoot "artifacts/$app"
        Reset-GeneratedDirectory $destination
        Get-ChildItem -LiteralPath (Join-Path $appRoot 'dist') -Force | Copy-Item -Destination $destination -Recurse -Force
    }
    $jar = Join-Path $backendOutput 'studio-backend.jar'
    [ordered]@{
        builtAt = (Get-Date).ToUniversalTime().ToString('o')
        javaHome = $env:JAVA_HOME
        nodeVersion = (& node --version)
        backendSha256 = (Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash
    } | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $script:RepositoryRoot 'artifacts/build-info.json') -Encoding utf8
    Write-Output 'Build succeeded. Runtime files are in artifacts/backend, artifacts/web and artifacts/admin.'
} finally {
    $env:JAVA_HOME = $previousJavaHome
    $env:MAVEN_USER_HOME = $previousMavenHome
}
