param(
    [ValidateSet('Both','Client','Admin','None')][string]$Open = 'Both',
    [ValidateRange(10,300)][int]$ReadinessTimeoutSeconds = 120
)

. (Join-Path $PSScriptRoot 'desktop-common.ps1')
Assert-DesktopPowerShell
$mutex = Enter-DesktopLock
$started = [Collections.Generic.List[string]]::new()
$config = $null
try {
    Assert-DesktopArtifacts
    $setup = Join-Path $PSScriptRoot 'setup-local.ps1'
    if (-not (Test-Path -LiteralPath $setup -PathType Leaf)) { throw 'scripts/setup-local.ps1 is missing.' }
    Write-Host 'Checking the persistent local database and accounts...'
    & $setup
    $config = Read-DesktopRuntime
    Get-DesktopJava $config | Out-Null
    Get-DesktopNode | Out-Null
    $pidFile = Join-Path $config.dataDirectory 'postmaster.pid'
    if (-not (Test-Path -LiteralPath $pidFile -PathType Leaf)) { throw 'Local setup did not start PostgreSQL.' }
    $postgresPid = [int](Get-Content -LiteralPath $pidFile -TotalCount 1)
    Write-DesktopManifest 'postgres' $postgresPid $config | Out-Null

    foreach ($name in @('user-api','admin-api','worker','web','admin-web')) {
        $result = & (Join-Path $PSScriptRoot 'desktop-service.ps1') -Role $name
        if ($result.Started) { $started.Add($name); Write-Host "Starting $name..." }
        else { Write-Host "Reusing $name..." }
    }
    foreach ($name in @('user-api','admin-api','worker','web','admin-web')) {
        Wait-DesktopService $name $config $ReadinessTimeoutSeconds
    }
    $clientUrl = "http://127.0.0.1:$($config.app.webPort)"
    $adminUrl = "http://127.0.0.1:$($config.app.adminWebPort)"
    Write-Host "Client ready: $clientUrl"
    Write-Host "Admin ready:  $adminUrl"
    Write-Host 'Local test accounts: .private/local/accounts.txt'
    if (Test-Path -LiteralPath (Join-Path $script:DesktopRoot '.private/local/管理员账号.txt') -PathType Leaf) {
        Write-Host 'Administrator account details: .private/local/管理员账号.txt'
    }
    Write-Host 'Logs: .work/desktop/logs. Use Stop.bat to stop these services and preserve all data.'
    if ($Open -in @('Both','Client')) { Start-Process $clientUrl }
    if ($Open -in @('Both','Admin')) { Start-Process $adminUrl }
} catch {
    $failure = $_
    if ($config) {
        for ($index = $started.Count - 1; $index -ge 0; $index--) {
            try { Stop-DesktopService $started[$index] $config } catch { Write-Warning $_.Exception.Message }
        }
    }
    Write-Host 'Startup failed. Services newly started by this attempt were stopped; existing services and database data were preserved.'
    throw $failure
} finally {
    $mutex.ReleaseMutex()
    $mutex.Dispose()
}
