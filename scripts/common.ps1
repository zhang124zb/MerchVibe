$ErrorActionPreference = 'Stop'
$script:RepositoryRoot = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))

function Resolve-JavaHome([string]$RequestedJavaHome) {
    $selected = if ($RequestedJavaHome) { $RequestedJavaHome } else { $env:JAVA_HOME }
    if ($selected) {
        $java = Join-Path $selected 'bin/java.exe'
        if (-not (Test-Path -LiteralPath $java -PathType Leaf)) { throw "Java executable is missing under $selected" }
    } else {
        $java = (Get-Command java -ErrorAction Stop).Source
        $selected = Split-Path -Parent (Split-Path -Parent $java)
    }
    $versionText = (& $java -version 2>&1 | Out-String)
    if ($versionText -notmatch 'version "(?<major>\d+)') { throw 'Cannot determine the Java version.' }
    if ([int]$Matches.major -lt 21) { throw 'Java 21 or newer is required. Set JAVA_HOME or pass -JavaHome.' }
    return $selected
}

function Assert-Node {
    $version = (& node --version)
    if ($LASTEXITCODE -ne 0 -or $version -notmatch '^v(?<major>\d+)\.') { throw 'Node.js is required.' }
    if ([int]$Matches.major -lt 24) { throw 'Node.js 24 or newer is required.' }
}

function Reset-GeneratedDirectory([string]$Path) {
    $resolved = [System.IO.Path]::GetFullPath($Path)
    $allowedRoot = (Join-Path $script:RepositoryRoot 'artifacts') + [System.IO.Path]::DirectorySeparatorChar
    if (-not $resolved.StartsWith($allowedRoot, [StringComparison]::OrdinalIgnoreCase)) { throw 'Generated directory must remain inside artifacts.' }
    if (Test-Path -LiteralPath $resolved) {
        $item = Get-Item -LiteralPath $resolved
        if ($item.Attributes -band [System.IO.FileAttributes]::ReparsePoint) { throw 'Generated directory cannot be a link.' }
        Remove-Item -LiteralPath $resolved -Recurse -Force
    }
    New-Item -ItemType Directory -Path $resolved -Force | Out-Null
}

function Read-StudioEnvironment([string]$Filename) {
    $settings = [System.Collections.Generic.Dictionary[string, string]]::new([StringComparer]::OrdinalIgnoreCase)
    if (-not (Test-Path -LiteralPath $Filename)) { return ,$settings }
    foreach ($line in Get-Content -LiteralPath $Filename) {
        if ([string]::IsNullOrWhiteSpace($line) -or $line.TrimStart().StartsWith('#')) { continue }
        if ($line -notmatch '^\s*(STUDIO_[A-Z0-9_]+)\s*=(.*)$') { throw 'Configuration lines must use STUDIO_NAME=value.' }
        $key = $Matches[1]
        $value = $Matches[2].Trim()
        if ($settings.ContainsKey($key)) { throw "Duplicate configuration name $key" }
        if ($value.Length -ge 2 -and (($value.StartsWith('"') -and $value.EndsWith('"')) -or ($value.StartsWith("'") -and $value.EndsWith("'")))) {
            $value = $value.Substring(1, $value.Length - 2)
        }
        $settings[$key] = $value
    }
    return ,$settings
}

function Import-StudioEnvironment([string]$Filename) {
    $settings = Read-StudioEnvironment $Filename
    $saved = [System.Collections.Generic.Dictionary[string, string]]::new()
    foreach ($entry in $settings.GetEnumerator()) {
        $saved[$entry.Key] = [Environment]::GetEnvironmentVariable($entry.Key, 'Process')
        [Environment]::SetEnvironmentVariable($entry.Key, $entry.Value, 'Process')
    }
    return ,$saved
}

function Restore-StudioEnvironment($Saved) {
    foreach ($entry in $Saved.GetEnumerator()) { [Environment]::SetEnvironmentVariable($entry.Key, $entry.Value, 'Process') }
}
