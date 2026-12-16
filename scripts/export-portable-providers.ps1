param(
    [string]$ProjectRoot = (Join-Path $PSScriptRoot '..'),
    [string]$OutputFile,
    [switch]$IncludeServiceEnvironment
)
$ErrorActionPreference = 'Stop'
$taskRoot = [IO.Path]::GetFullPath($ProjectRoot)
. (Join-Path $taskRoot 'scripts/desktop-common.ps1')
Assert-DesktopPowerShell
if (-not $OutputFile) { $OutputFile = Join-Path $taskRoot '.work/portable-handoff-build/portable-providers.json' }
$target = [IO.Path]::GetFullPath($OutputFile)
if (-not $target.StartsWith($taskRoot + [IO.Path]::DirectorySeparatorChar, [StringComparison]::OrdinalIgnoreCase)) {
    throw 'Provider export output must stay inside the selected project directory.'
}
if (Test-Path -LiteralPath $target) { throw 'Export target already exists; choose a new file rather than overwriting it.' }
$taskRuntime = Read-DesktopRuntime
$work = Join-Path $taskRoot '.work/portable-provider-export'
[IO.Directory]::CreateDirectory($work) | Out-Null
$java = Get-DesktopJava $taskRuntime
$javaHome = Split-Path -Parent (Split-Path -Parent $java)
$jar = Join-Path $taskRoot 'artifacts/backend/studio-backend.jar'
Push-Location $work
try {
    & (Join-Path $javaHome 'bin/jar.exe') xf $jar BOOT-INF/classes BOOT-INF/lib
    if ($LASTEXITCODE -ne 0) { throw 'Could not load provider export dependencies.' }
} finally { Pop-Location }
$classpath = (Join-Path $work 'BOOT-INF/classes') + [IO.Path]::PathSeparator + (Join-Path $work 'BOOT-INF/lib/*')
& (Join-Path $javaHome 'bin/javac.exe') -encoding UTF-8 -cp $classpath -d $work (Join-Path $PSScriptRoot 'java/ExportPortableProviders.java')
if ($LASTEXITCODE -ne 0) { throw 'Could not compile portable provider exporter.' }
$previousMaster = [Environment]::GetEnvironmentVariable('STUDIO_EXPORT_MASTER', 'Process')
$previousRuntime = [Environment]::GetEnvironmentVariable('STUDIO_EXPORT_RUNTIME', 'Process')
$pendingTarget = Join-Path (Split-Path -Parent $target) ('.portable-config-' + [guid]::NewGuid().ToString('N') + '.tmp')
try {
    $env:STUDIO_EXPORT_MASTER = Read-DesktopCredential (Join-Path $taskRoot '.private/provider-master.credential')
    $env:STUDIO_EXPORT_RUNTIME = Join-Path $taskRoot '.private/local/runtime.json'
    & $java -cp ($work + [IO.Path]::PathSeparator + $classpath) ExportPortableProviders $pendingTarget
    if ($LASTEXITCODE -ne 0) { throw 'Portable provider export did not complete.' }
    if ($IncludeServiceEnvironment) {
        . (Join-Path $taskRoot 'scripts/common.ps1')
        $settings = Read-StudioEnvironment (Join-Path $taskRoot '.env.local')
        $serviceEnvironment = [ordered]@{}
        foreach ($name in @(
            'STUDIO_REGISTRATION_ENABLED', 'STUDIO_PASSWORD_RESET_ENABLED',
            'STUDIO_MAIL_HOST', 'STUDIO_MAIL_PORT', 'STUDIO_MAIL_SECURITY', 'STUDIO_MAIL_FROM',
            'STUDIO_MAIL_USERNAME', 'STUDIO_MAIL_PASSWORD', 'STUDIO_AUDIO_SPEECH_PROVIDER',
            'STUDIO_VOICE_DRAFT_MODEL', 'STUDIO_COSYVOICE_WORKSPACE_ID', 'STUDIO_COSYVOICE_API_KEY',
            'STUDIO_PROVIDER_ALLOWED_HOSTS', 'STUDIO_PROVIDER_DOWNLOAD_HOSTS', 'STUDIO_ARK_DOWNLOAD_HOSTS',
            'STUDIO_TOKEN_PLAN_DOWNLOAD_HOSTS', 'STUDIO_QWEN_METERED_DOWNLOAD_HOSTS',
            'STUDIO_MINIMAX_DOWNLOAD_HOSTS', 'STUDIO_KLING_DOWNLOAD_HOSTS', 'STUDIO_ZHIPU_DOWNLOAD_HOSTS',
            'STUDIO_TOKENDANCE_DOWNLOAD_HOSTS', 'STUDIO_COMMERCE_CAPTIONS_POINTS',
            'STUDIO_COMMERCE_ADVANCED_STYLE_POINTS', 'STUDIO_COMMERCE_LOGO_POINTS', 'STUDIO_COMMERCE_MUSIC_POINTS'
        )) {
            if ($settings.ContainsKey($name)) { $serviceEnvironment[$name] = $settings[$name] }
        }
        $legacyDeepSeek = Join-Path $taskRoot '.private/deepseek.credential'
        if (Test-Path -LiteralPath $legacyDeepSeek -PathType Leaf) {
            $serviceEnvironment['DEEPSEEK_API_KEY'] = Read-DesktopCredential $legacyDeepSeek
        }
        if ($serviceEnvironment.Count) {
            $export = Get-Content -LiteralPath $pendingTarget -Raw | ConvertFrom-Json -AsHashtable -DateKind String
            $export['serviceEnv'] = $serviceEnvironment
            [IO.File]::WriteAllText($pendingTarget, ($export | ConvertTo-Json -Depth 40) + "`n", [Text.UTF8Encoding]::new($false))
        }
    }
    [IO.File]::Move($pendingTarget, $target)
} finally {
    [Environment]::SetEnvironmentVariable('STUDIO_EXPORT_MASTER',$previousMaster,'Process')
    [Environment]::SetEnvironmentVariable('STUDIO_EXPORT_RUNTIME',$previousRuntime,'Process')
    if (Test-Path -LiteralPath $pendingTarget) { Remove-Item -LiteralPath $pendingTarget -Force }
    $previousMaster=$null; $taskRuntime=$null; $settings=$null; $export=$null; $serviceEnvironment=$null
}
