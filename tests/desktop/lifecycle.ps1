param([ValidateRange(10,300)][int]$ReadinessTimeoutSeconds = 120)

$ErrorActionPreference = 'Stop'
$repository = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../..'))
. (Join-Path $repository 'scripts/desktop-common.ps1')
$launch = Join-Path $repository 'scripts/desktop-launch.ps1'
$stop = Join-Path $repository 'scripts/desktop-stop.ps1'
$accounts = Join-Path $repository '.private/local/accounts.json'
$reportPath = Join-Path $repository 'artifacts/test-results/desktop-lifecycle.json'
$serviceNames = @('postgres','user-api','admin-api','worker','web','admin-web')
$report = [ordered]@{
    status = 'running'
    startedAt = [DateTime]::UtcNow.ToString('o')
    checks = [Collections.Generic.List[object]]::new()
}
$stage = 'initial-start'

function Add-LifecycleCheck([string]$Name) {
    $report.checks.Add([ordered]@{ name=$Name; completedAt=[DateTime]::UtcNow.ToString('o') })
    Write-Host "Passed: $Name"
}

function Get-LifecycleIdentities([hashtable]$Config) {
    $identities = @{}
    foreach ($name in $serviceNames) {
        $manifest = Read-DesktopManifest $name
        if (-not $manifest -or -not (Get-OwnedDesktopProcess $name $Config $manifest)) {
            throw "A validated service manifest is missing for $name."
        }
        if (-not $manifest.startTimeTicks) { throw "The service manifest lacks startTimeTicks for $name." }
        $identities[$name] = @{ pid=[int]$manifest.pid; ticks=[long]$manifest.startTimeTicks }
    }
    return $identities
}

try {
    Assert-DesktopPowerShell
    # Each existing launcher acquires and releases its own mutex. Do not nest it here.
    & $launch -Open None -ReadinessTimeoutSeconds $ReadinessTimeoutSeconds
    $config = Read-DesktopRuntime
    $first = Get-LifecycleIdentities $config
    $accountHash = (Get-FileHash -LiteralPath $accounts -Algorithm SHA256).Hash
    Add-LifecycleCheck 'six real services started with validated process identities'

    $stage = 'repeat-start'
    & $launch -Open None -ReadinessTimeoutSeconds $ReadinessTimeoutSeconds
    $config = Read-DesktopRuntime
    $repeated = Get-LifecycleIdentities $config
    foreach ($name in $serviceNames) {
        if ($first[$name].pid -ne $repeated[$name].pid -or $first[$name].ticks -ne $repeated[$name].ticks) {
            throw "Repeated start replaced the running $name process."
        }
    }
    Add-LifecycleCheck 'repeated start preserved all six process IDs and start times'

    $stage = 'stop'
    & $stop
    foreach ($name in $serviceNames) {
        if (Test-Path -LiteralPath (Get-DesktopManifestPath $name)) {
            throw "Stop left the $name manifest behind."
        }
    }
    Add-LifecycleCheck 'stop cleared all six service manifests'

    $stage = 'restart-after-stop'
    & $launch -Open None -ReadinessTimeoutSeconds $ReadinessTimeoutSeconds
    $config = Read-DesktopRuntime
    $null = Get-LifecycleIdentities $config
    foreach ($name in @('user-api','admin-api','worker','web','admin-web')) {
        Wait-DesktopService $name $config $ReadinessTimeoutSeconds
    }
    if ($accountHash -ne (Get-FileHash -LiteralPath $accounts -Algorithm SHA256).Hash) {
        throw 'The local account file changed across the start/stop cycle.'
    }
    Add-LifecycleCheck 'restart preserved the account file and all application services are healthy'
    $report.status = 'passed'
    $report.servicesLeftRunning = $true
} catch {
    $report.status = 'failed'
    # Keep private configuration, account hashes and exception text out of the report.
    $report.failure = [ordered]@{ stage=$stage; type=$_.Exception.GetType().Name }
    throw
} finally {
    $report.endedAt = [DateTime]::UtcNow.ToString('o')
    New-Item -ItemType Directory -Path (Split-Path -Parent $reportPath) -Force | Out-Null
    $report | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $reportPath -Encoding utf8
    Write-Host 'Lifecycle report: artifacts/test-results/desktop-lifecycle.json'
}
