$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '../../scripts/desktop-common.ps1')
Assert-DesktopPowerShell
$projectRoot = $script:DesktopRoot
$testRoot = Join-Path $projectRoot ('.work/portable-runtime-paths-' + [guid]::NewGuid().ToString('N'))
$firstRoot = Join-Path $testRoot '初次 解压/应用'
$secondRoot = Join-Path $testRoot '移动后 新目录/应用'
function Assert-Equal($Actual,$Expected,[string]$Message) {
    if ($Actual -ne $Expected) { throw $Message }
}
function Set-TestRoot([string]$Root) {
    $script:DesktopRoot = [IO.Path]::GetFullPath($Root)
    $script:DesktopRuntime = Join-Path $script:DesktopRoot '.private/local/runtime.json'
    New-Item -ItemType Directory -Path (Split-Path -Parent $script:DesktopRuntime) -Force | Out-Null
    $javaDirectory = Join-Path $script:DesktopRoot 'runtime/java/bin'
    New-Item -ItemType Directory -Path $javaDirectory -Force | Out-Null
    [IO.File]::WriteAllBytes((Join-Path $javaDirectory 'java.exe'),[byte[]]@())
}
$passed = $false
try {
    Set-TestRoot $firstRoot
    $config = @{version=1;initialized=$true;postgres=@{host='127.0.0.1';port=15433};
        app=@{userPort=8080;adminPort=8081;workerPort=8082;webPort=5173;adminWebPort=5174}}
    foreach ($field in $script:DesktopRuntimePaths.Keys) {
        $config[$field] = Join-Path $script:DesktopRoot $script:DesktopRuntimePaths[$field]
    }
    Write-DesktopRuntime $config
    $stored = Get-Content -LiteralPath $script:DesktopRuntime -Raw | ConvertFrom-Json -AsHashtable
    foreach ($field in $script:DesktopRuntimePaths.Keys) {
        Assert-Equal $stored[$field] $script:DesktopRuntimePaths[$field] "Runtime stores a machine path for $field."
    }
    $firstConfig = $script:DesktopRuntime
    Set-TestRoot $secondRoot
    Copy-Item -LiteralPath $firstConfig -Destination $script:DesktopRuntime -Force
    $moved = Read-DesktopRuntime
    foreach ($field in $script:DesktopRuntimePaths.Keys) {
        Assert-Equal $moved[$field] ([IO.Path]::GetFullPath((Join-Path $secondRoot $script:DesktopRuntimePaths[$field]))) "Moved runtime did not resolve $field from the new extraction root."
    }
    # Known old absolute layout rebases. The old external JDK is replaced by
    # the bundled JDK rather than reused from its original machine.
    foreach ($field in $script:DesktopRuntimePaths.Keys) { $config[$field] = Join-Path $firstRoot $script:DesktopRuntimePaths[$field] }
    $config.javaHome = 'D:\original-machine\jdk-23'
    [IO.File]::WriteAllText($script:DesktopRuntime,($config | ConvertTo-Json -Depth 8),[Text.UTF8Encoding]::new($false))
    $legacy = Read-DesktopRuntime
    Assert-Equal $legacy.javaHome (Join-Path $secondRoot 'runtime/java') 'Legacy JDK path did not use the bundled Java.'
    Assert-Equal $legacy.dataDirectory (Join-Path $secondRoot '.private/local/postgres/data') 'Legacy data path did not rebase.'
    Write-DesktopRuntime $legacy
    $saved = Get-Content -LiteralPath $script:DesktopRuntime -Raw | ConvertFrom-Json -AsHashtable
    foreach ($field in $script:DesktopRuntimePaths.Keys) {
        Assert-Equal $saved[$field] $script:DesktopRuntimePaths[$field] "Rewritten runtime is not portable for $field."
    }
    foreach ($badPath in @('../outside','C:\unrelated\database','\rooted-without-drive')) {
        $rejected = $false
        try { Resolve-DesktopRuntimePath 'dataDirectory' $badPath | Out-Null }
        catch { $rejected = $true }
        if (-not $rejected) { throw 'A runtime path outside the extracted directory was accepted.' }
    }
    $invalid = @{} + $legacy
    $invalid.mediaDirectory = '../outside-media'
    $rejected = $false
    try { Write-DesktopRuntime $invalid } catch { $rejected = $true }
    if (-not $rejected) { throw 'An external path was persisted in runtime.json.' }
    $again = Get-Content -LiteralPath $script:DesktopRuntime -Raw | ConvertFrom-Json -AsHashtable
    Assert-Equal $again.mediaDirectory '.private/local/media' 'Rejected write altered the saved runtime.'
    $passed = $true
    'PASS portable runtime paths: relative persistence, different extraction root, moved root, legacy JDK rebasing and external-path rejection.'
} finally {
    $script:DesktopRoot = $projectRoot
    if ($passed -and (Test-Path -LiteralPath $testRoot)) {
        $allowed = [IO.Path]::GetFullPath((Join-Path $projectRoot '.work')) + [IO.Path]::DirectorySeparatorChar
        $resolved = [IO.Path]::GetFullPath($testRoot)
        if (-not $resolved.StartsWith($allowed,[StringComparison]::OrdinalIgnoreCase) -or
                ((Get-Item -LiteralPath $resolved).Attributes -band [IO.FileAttributes]::ReparsePoint)) {
            throw 'Refusing to remove an unexpected portable-path test directory.'
        }
        Remove-Item -LiteralPath $resolved -Recurse -Force
    }
}
