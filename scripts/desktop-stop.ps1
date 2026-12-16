param([switch]$KeepDatabase)

. (Join-Path $PSScriptRoot 'desktop-common.ps1')
Assert-DesktopPowerShell
$mutex = Enter-DesktopLock
try {
    if (-not (Test-Path -LiteralPath $script:DesktopManifests -PathType Container)) {
        Write-Host 'No desktop services have been recorded.'
        return
    }
    $config = Read-DesktopRuntime -AllowIncomplete
    $failures = [Collections.Generic.List[string]]::new()
    $names = @('admin-web','web','worker','admin-api','user-api')
    if (-not $KeepDatabase) { $names += 'postgres' }
    foreach ($name in $names) {
        try { Stop-DesktopService $name $config }
        catch { $failures.Add("${name}: $($_.Exception.Message)") }
    }
    if ($failures.Count -gt 0) { throw ($failures -join [Environment]::NewLine) }
    Write-Host 'Desktop stop completed. Database, accounts, media and encrypted credentials were preserved.'
} finally {
    $mutex.ReleaseMutex()
    $mutex.Dispose()
}
