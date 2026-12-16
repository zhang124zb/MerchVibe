$ErrorActionPreference = 'Stop'
$script:DesktopRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$script:DesktopState = Join-Path $script:DesktopRoot '.work/desktop'
$script:DesktopLogs = Join-Path $script:DesktopState 'logs'
$script:DesktopManifests = Join-Path $script:DesktopState 'services'
$script:DesktopRuntime = Join-Path $script:DesktopRoot '.private/local/runtime.json'
$script:DesktopRuntimePaths = @{
    postgresBin = '.work/tools/postgres-17.11/runtime/bin'
    dataDirectory = '.private/local/postgres/data'
    mediaDirectory = '.private/local/media'
    providerSecretDirectory = '.private/local/providers'
    providerHostsFile = '.private/local/provider-hosts'
    workerProviderHostsFile = '.private/local/worker-provider-hosts'
    javaHome = 'runtime/java'
}

function Read-DesktopCredential([string]$Path) {
    $protected = $null
    $pointer = [IntPtr]::Zero
    try {
        $protected = (Get-Content -LiteralPath $Path -Raw).Trim() | ConvertTo-SecureString
        $pointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($protected)
        return [Runtime.InteropServices.Marshal]::PtrToStringBSTR($pointer)
    } finally {
        if ($pointer -ne [IntPtr]::Zero) { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($pointer) }
        if ($protected) { $protected.Dispose() }
    }
}

function Assert-DesktopPowerShell {
    if (-not $IsWindows -or $PSVersionTable.PSVersion -lt [version]'7.4') {
        throw 'The desktop launcher requires Windows and PowerShell 7.4 or newer (pwsh.exe).'
    }
}

function Enter-DesktopLock {
    $hash = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($script:DesktopRoot.ToLowerInvariant())))
    $mutex = [Threading.Mutex]::new($false, "Local\GuangxuDesktop_$hash")
    try {
        try { $acquired = $mutex.WaitOne([TimeSpan]::FromSeconds(300)) }
        catch [Threading.AbandonedMutexException] { $acquired = $true }
        if (-not $acquired) { throw 'Another MerchVibe start or stop is still running. Try again after it finishes.' }
        return $mutex
    } catch { $mutex.Dispose(); throw }
}

function Resolve-DesktopRuntimePath([string]$Field, [string]$Value) {
    if (-not $Value) { return $null }
    $relative = $script:DesktopRuntimePaths[$Field].Replace('/','\')
    # A previously initialized folder may have been moved. Rebase only paths
    # matching the known layout; arbitrary external paths must never be reused.
    if ([IO.Path]::IsPathFullyQualified($Value)) {
        if ($Value.Replace('/','\').TrimEnd('\').EndsWith(('\' + $relative), [StringComparison]::OrdinalIgnoreCase)) {
            $Value = $relative
        } elseif ($Field -eq 'javaHome' -and (Test-Path -LiteralPath (Join-Path $script:DesktopRoot 'runtime/java/bin/java.exe') -PathType Leaf)) {
            $Value = $relative
        }
    } elseif ([IO.Path]::IsPathRooted($Value)) {
        throw "The runtime path for $Field must be relative to the extracted application directory."
    }
    $resolved = [IO.Path]::GetFullPath($Value,$script:DesktopRoot)
    $root = $script:DesktopRoot.TrimEnd('\','/') + [IO.Path]::DirectorySeparatorChar
    if (-not $resolved.StartsWith($root,[StringComparison]::OrdinalIgnoreCase)) {
        throw "The runtime path for $Field is outside the extracted application directory. Run a clean package without copying .private."
    }
    return $resolved
}

function Read-DesktopRuntime([switch]$AllowIncomplete) {
    if (-not (Test-Path -LiteralPath $script:DesktopRuntime -PathType Leaf)) {
        throw 'Local configuration is missing. Run Start.bat to initialize the local database and accounts.'
    }
    $config = Get-Content -LiteralPath $script:DesktopRuntime -Raw | ConvertFrom-Json -AsHashtable
    if ($config.version -ne 1 -or (-not $AllowIncomplete -and -not $config.initialized)) { throw 'Local setup has not completed. Run Start.bat again.' }
    if ($config.postgres.host -ne '127.0.0.1') { throw 'Desktop PostgreSQL must bind to 127.0.0.1.' }
    foreach ($port in @($config.postgres.port, $config.app.userPort, $config.app.adminPort, $config.app.workerPort, $config.app.webPort, $config.app.adminWebPort)) {
        if ([int]$port -lt 1024 -or [int]$port -gt 65535) { throw 'A local service port is missing or invalid in runtime.json.' }
    }
    $ports = @($config.postgres.port, $config.app.userPort, $config.app.adminPort, $config.app.workerPort, $config.app.webPort, $config.app.adminWebPort)
    if (@($ports | Select-Object -Unique).Count -ne $ports.Count) { throw 'Each desktop service requires a different port.' }
    foreach ($field in $script:DesktopRuntimePaths.Keys) {
        $value = [string]$config[$field]
        if (-not $value) { continue }
        $config[$field] = Resolve-DesktopRuntimePath $field $value
    }
    return $config
}

function Write-DesktopRuntime([System.Collections.IDictionary]$Config) {
    $portable = @{} + $Config
    foreach ($field in $script:DesktopRuntimePaths.Keys) {
        $value = [string]$portable[$field]
        if (-not $value) { continue }
        $resolved = Resolve-DesktopRuntimePath $field $value
        $portable[$field] = [IO.Path]::GetRelativePath($script:DesktopRoot,$resolved).Replace('\','/')
    }
    $temporary = "$($script:DesktopRuntime).$PID.tmp"
    try {
        [IO.File]::WriteAllText($temporary, ($portable | ConvertTo-Json -Depth 16), [Text.UTF8Encoding]::new($false))
        [IO.File]::Move($temporary,$script:DesktopRuntime,$true)
    } finally {
        if ([IO.File]::Exists($temporary)) { [IO.File]::Delete($temporary) }
    }
}

function Get-DesktopJava([hashtable]$Config) {
    $bundled = Join-Path $script:DesktopRoot 'runtime/java'
    $homePath = if (Test-Path -LiteralPath (Join-Path $bundled 'bin/java.exe') -PathType Leaf) { $bundled }
        elseif ($Config.javaHome) { $Config.javaHome } elseif ($env:JAVA_HOME) { $env:JAVA_HOME } else { $null }
    $java = if ($homePath) { Join-Path $homePath 'bin/java.exe' } else { (Get-Command java.exe -ErrorAction Stop).Source }
    if (-not (Test-Path -LiteralPath $java -PathType Leaf)) { throw 'Java was not found. Install Java 21 or newer and set JAVA_HOME, then run Start.bat.' }
    $versionText = (& $java -version 2>&1 | Out-String)
    if ($LASTEXITCODE -ne 0 -or $versionText -notmatch 'version "(?<major>\d+)' -or [int]$Matches.major -lt 21) {
        throw 'Java 21 or newer is required. Set JAVA_HOME or javaHome in .private/local/runtime.json.'
    }
    return [IO.Path]::GetFullPath($java)
}

function Get-DesktopNode {
    $bundled = Join-Path $script:DesktopRoot 'runtime/node/node.exe'
    $node = if (Test-Path -LiteralPath $bundled -PathType Leaf) { $bundled } else { (Get-Command node.exe -ErrorAction Stop).Source }
    $versionText = & $node --version
    if ($LASTEXITCODE -ne 0 -or $versionText -notmatch '^v(?<major>\d+)\.' -or [int]$Matches.major -lt 24) {
        throw 'Node.js 24 or newer is required to serve the compiled applications.'
    }
    return $node
}

function Assert-DesktopArtifacts {
    $required = @('artifacts/backend/studio-backend.jar', 'artifacts/web/index.html', 'artifacts/admin/index.html',
        'frontend/web/node_modules/vite/bin/vite.js', 'frontend/admin/node_modules/vite/bin/vite.js')
    foreach ($path in $required) {
        if (-not (Test-Path -LiteralPath (Join-Path $script:DesktopRoot $path) -PathType Leaf)) {
            throw "Missing $path. Build once with: pwsh -NoProfile -File .\scripts\build.ps1"
        }
    }
}

function Get-DesktopSpec([string]$Name, [hashtable]$Config) {
    if ($Name -eq 'postgres') {
        return @{Name=$Name; Executable=(Join-Path $Config.postgresBin 'postgres.exe'); Port=[int]$Config.postgres.port;
            Markers=@('-D', [IO.Path]::GetFullPath($Config.dataDirectory)); WorkingDirectory=$script:DesktopRoot}
    }
    if ($Name -in @('user-api', 'admin-api', 'worker')) {
        $portKey = @{'user-api'='userPort'; 'admin-api'='adminPort'; 'worker'='workerPort'}[$Name]
        $jar = Join-Path $script:DesktopRoot 'artifacts/backend/studio-backend.jar'
        $profile = "--spring.profiles.active=release,local,$Name"
        $arguments = @('-jar', $jar, $profile, '--server.address=127.0.0.1', "--server.port=$($Config.app[$portKey])")
        if ($Name -eq 'worker') { $arguments += '--spring.main.web-application-type=servlet' }
        return @{Name=$Name; Executable=(Get-DesktopJava $Config); Port=[int]$Config.app[$portKey];
            Markers=@($jar, $profile, '--server.address=127.0.0.1'); WorkingDirectory=$script:DesktopRoot;
            Arguments=$arguments;
            HealthPath='/actuator/health'}
    }
    if ($Name -in @('web', 'admin-web')) {
        $appName = if ($Name -eq 'web') { 'web' } else { 'admin' }
        $port = if ($Name -eq 'web') { [int]$Config.app.webPort } else { [int]$Config.app.adminWebPort }
        $appRoot = Join-Path $script:DesktopRoot "frontend/$appName"
        $vite = Join-Path $appRoot 'node_modules/vite/bin/vite.js'
        $bundle = Join-Path $script:DesktopRoot "artifacts/$appName"
        return @{Name=$Name; Executable=(Get-DesktopNode); Port=$port; WorkingDirectory=$appRoot;
            Markers=@($vite, 'preview', $bundle, "--port $port"); HealthPath='/';
            Arguments=@($vite, 'preview', $appRoot, '--outDir', $bundle, '--host', '127.0.0.1', '--port', "$port", '--strictPort')}
    }
    throw "Unknown desktop service: $Name"
}

function Get-DesktopManifestPath([string]$Name) {
    if ($Name -notin @('postgres','user-api','admin-api','worker','web','admin-web')) { throw 'Unknown desktop manifest name.' }
    return Join-Path $script:DesktopManifests "$Name.json"
}

function Read-DesktopManifest([string]$Name) {
    $path = Get-DesktopManifestPath $Name
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { return $null }
    try { return Get-Content -LiteralPath $path -Raw | ConvertFrom-Json -AsHashtable }
    catch { throw "Invalid service manifest: $path. Inspect it before starting or stopping services." }
}

function Get-DesktopProcessIdentity([int]$ProcessId) {
    $process = $null
    $retained = $false
    try {
        $process = Get-Process -Id $ProcessId -ErrorAction Stop
        if (-not $process -or $process.HasExited) { return $null }
        # Keep one validated handle and snapshot identity fields. A process can exit
        # between any two property reads; an unverifiable identity must fail closed.
        $handle = $process.SafeHandle
        if (-not $handle -or $handle.IsInvalid -or $handle.IsClosed) { return $null }
        $executable = $process.Path
        $started = $process.StartTime.ToUniversalTime()
        if (-not $executable) { return $null }
        if (-not ('GuangxuDesktopNativeProcess' -as [type])) {
            Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
using Microsoft.Win32.SafeHandles;
public static class GuangxuDesktopNativeProcess {
    [DllImport("ntdll.dll")]
    private static extern int NtQueryInformationProcess(SafeProcessHandle process, int informationClass, IntPtr data, uint length, out uint returned);
    [StructLayout(LayoutKind.Sequential)]
    private struct UnicodeString { public ushort Length; public ushort MaximumLength; public IntPtr Buffer; }
    public static string CommandLine(SafeProcessHandle process) {
        if (process == null || process.IsInvalid || process.IsClosed) throw new InvalidOperationException("Cannot inspect an unavailable process handle");
        uint required;
        NtQueryInformationProcess(process, 60, IntPtr.Zero, 0, out required);
        if (required < 16 || required > 1048576) throw new InvalidOperationException("Cannot determine process command line size");
        IntPtr data = Marshal.AllocHGlobal((int)required);
        try {
            int status = NtQueryInformationProcess(process, 60, data, required, out required);
            if (status != 0) throw new InvalidOperationException("Cannot inspect process command line");
            var text = Marshal.PtrToStructure<UnicodeString>(data);
            return Marshal.PtrToStringUni(text.Buffer, text.Length / 2);
        } finally { Marshal.FreeHGlobal(data); }
    }
}
'@
        }
        $commandLine = [GuangxuDesktopNativeProcess]::CommandLine($handle)
        if (-not $commandLine -or $process.HasExited -or $handle.IsClosed -or $handle.IsInvalid) { return $null }
        $identity = @{Process=$process; StartTimeUtc=$started.ToString('o'); StartTimeTicks=$started.Ticks;
            Executable=[IO.Path]::GetFullPath($executable); CommandLine=[string]$commandLine}
        $retained = $true
        return $identity
    } catch {
        # Includes exited/reused PIDs, denied inspection and native-query races.
        # Callers report a stale/unverifiable service and never stop it by PID alone.
        return $null
    } finally {
        if (-not $retained -and $process -is [IDisposable]) { $process.Dispose() }
    }
}

function Test-DesktopIdentity($Identity, [hashtable]$Spec) {
    if (-not $Identity -or -not $Identity.Executable.Equals([IO.Path]::GetFullPath($Spec.Executable), [StringComparison]::OrdinalIgnoreCase)) { return $false }
    foreach ($marker in $Spec.Markers) {
        if ($Identity.CommandLine.IndexOf($marker, [StringComparison]::OrdinalIgnoreCase) -lt 0) { return $false }
    }
    return $true
}

function Get-OwnedDesktopProcess([string]$Name, [hashtable]$Config, $Manifest = $null) {
    if (-not $Manifest) { $Manifest = Read-DesktopManifest $Name }
    if (-not $Manifest -or $Manifest.version -ne 1 -or $Manifest.name -ne $Name -or
        $Manifest.root -ne $script:DesktopRoot -or [int]$Manifest.pid -le 0) { return $null }
    $identity = Get-DesktopProcessIdentity ([int]$Manifest.pid)
    if (-not $identity) { return $null }
    $actualTicks = $identity.StartTimeTicks
    $recordedTicks = if ($Manifest.startTimeTicks) { [long]$Manifest.startTimeTicks } else { ([datetime]$Manifest.startTimeUtc).ToUniversalTime().Ticks }
    if ($actualTicks -ne $recordedTicks) { $identity.Process.Dispose(); return $null }
    $spec = Get-DesktopSpec $Name $Config
    if (-not (Test-DesktopIdentity $identity $spec)) { $identity.Process.Dispose(); return $null }
    if ($Name -eq 'postgres' -and -not (Test-DesktopPostgresPid $Config ([int]$Manifest.pid))) { $identity.Process.Dispose(); return $null }
    return $identity.Process
}

function Test-DesktopPostgresPid([hashtable]$Config, [int]$ProcessId) {
    $pidFile = Join-Path $Config.dataDirectory 'postmaster.pid'
    if (-not (Test-Path -LiteralPath $pidFile -PathType Leaf)) { return $false }
    $lines = @(Get-Content -LiteralPath $pidFile)
    if ($lines.Count -lt 6 -or $lines[0] -ne "$ProcessId" -or $lines[3] -ne "$($Config.postgres.port)" -or $lines[5] -ne '127.0.0.1') { return $false }
    return [IO.Path]::GetFullPath($lines[1]).Equals([IO.Path]::GetFullPath($Config.dataDirectory), [StringComparison]::OrdinalIgnoreCase)
}

function Write-DesktopManifest([string]$Name, [int]$ProcessId, [hashtable]$Config) {
    $spec = Get-DesktopSpec $Name $Config
    $identity = $null
    for ($attempt=0; $attempt -lt 30; $attempt++) {
        $identity = Get-DesktopProcessIdentity $ProcessId
        if (Test-DesktopIdentity $identity $spec) { break }
        Start-Sleep -Milliseconds 100
    }
    if (-not (Test-DesktopIdentity $identity $spec)) { throw "Cannot validate the identity of $Name (PID $ProcessId)." }
    if ($Name -eq 'postgres' -and -not (Test-DesktopPostgresPid $Config $ProcessId)) { throw 'PostgreSQL is not using the configured local data directory and port.' }
    New-Item -ItemType Directory -Path $script:DesktopManifests -Force | Out-Null
    $manifest = @{version=1; name=$Name; root=$script:DesktopRoot; pid=$ProcessId; startTimeUtc=$identity.StartTimeUtc; startTimeTicks=$identity.StartTimeTicks; executablePath=$identity.Executable; port=$spec.Port}
    $path = Get-DesktopManifestPath $Name
    $temporary = "$path.$PID.tmp"
    $manifest | ConvertTo-Json | Set-Content -LiteralPath $temporary -Encoding utf8
    Move-Item -LiteralPath $temporary -Destination $path -Force
    return $manifest
}

function Assert-DesktopPortFree([int]$Port, [string]$Name) {
    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, $Port)
    $listener.Server.ExclusiveAddressUse = $true
    try { $listener.Start() }
    catch { throw "Port $Port is occupied by a different process. $Name was not started; close that application or change the configured port." }
    finally { $listener.Stop() }
}

function ConvertTo-DesktopArgument([string]$Value) {
    if ($Value -notmatch '[\s"]' -and $Value.Length -gt 0) { return $Value }
    return '"' + [regex]::Replace([regex]::Replace($Value, '(\\*)"', '$1$1\"'), '(\\+)$', '$1$1') + '"'
}

function Wait-DesktopService([string]$Name, [hashtable]$Config, [int]$TimeoutSeconds = 120) {
    $spec = Get-DesktopSpec $Name $Config
    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
    while ([DateTime]::UtcNow -lt $deadline) {
        if (-not (Get-OwnedDesktopProcess $Name $Config)) { throw "$Name exited or its identity changed. Inspect .work/desktop/logs/$Name.*.log." }
        try {
            $response = Invoke-WebRequest -Uri "http://127.0.0.1:$($spec.Port)$($spec.HealthPath)" -TimeoutSec 3 -SkipHttpErrorCheck -NoProxy
            if ($response.StatusCode -eq 200) {
                # Actuator uses application/vnd.spring-boot.actuator.v3+json;
                # PowerShell may expose this media type as bytes instead of text.
                $content = if ($response.Content -is [byte[]]) { [Text.Encoding]::UTF8.GetString($response.Content) } else { [string]$response.Content }
                if ($Name -in @('web','admin-web') -or ($content | ConvertFrom-Json).status -eq 'UP') { return }
            }
        } catch { }
        Start-Sleep -Milliseconds 350
    }
    throw "$Name did not become ready within $TimeoutSeconds seconds. Inspect .work/desktop/logs/$Name.*.log."
}

function Stop-DesktopService([string]$Name, [hashtable]$Config) {
    $manifest = Read-DesktopManifest $Name
    if (-not $manifest) { return }
    $process = Get-OwnedDesktopProcess $Name $Config $manifest
    if (-not $process) {
        Write-Warning "Skipped ${Name}: the recorded process exited, changed identity, or cannot be inspected. No process was stopped."
        return
    }
    if ($Name -eq 'postgres') {
        & (Join-Path $Config.postgresBin 'pg_ctl.exe') -D $Config.dataDirectory stop -m fast -w -t 30
        if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL did not stop cleanly. Its data directory was preserved.' }
    } else {
        $process.Kill()
        if (-not $process.WaitForExit(15000)) { throw "$Name did not stop within 15 seconds." }
    }
    Remove-Item -LiteralPath (Get-DesktopManifestPath $Name) -Force
    Write-Host "Stopped $Name."
}
