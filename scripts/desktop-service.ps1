param(
    [Parameter(Mandatory)][ValidateSet('user-api','admin-api','worker','web','admin-web')][string]$Role
)

. (Join-Path $PSScriptRoot 'desktop-common.ps1')
. (Join-Path $PSScriptRoot 'common.ps1')
Assert-DesktopPowerShell
$config = Read-DesktopRuntime
$spec = Get-DesktopSpec $Role $config
if (Get-OwnedDesktopProcess $Role $config) { return [pscustomobject]@{Name=$Role; Started=$false} }
Assert-DesktopPortFree $spec.Port $Role
New-Item -ItemType Directory -Path $script:DesktopLogs -Force | Out-Null

# Environment overrides apply only to this child. In particular, the provider key
# never enters the launching shell, a command line, a manifest, or an env file.
$environment = @{
    DEEPSEEK_API_KEY=$null; STUDIO_BOOTSTRAP_USER_PASSWORD=$null; STUDIO_BOOTSTRAP_ADMIN_PASSWORD=$null
}
if ($Role -eq 'web') { $environment.STUDIO_USER_API_PORT = [string]$config.app.userPort }
if ($Role -eq 'admin-web') { $environment.STUDIO_ADMIN_API_PORT = [string]$config.app.adminPort }
if ($Role -in @('user-api','admin-api','worker')) {
    $providerHostsFile = if ($Role -eq 'worker' -and $config.workerProviderHostsFile) { $config.workerProviderHostsFile } else { $config.providerHostsFile }
    if ($providerHostsFile) {
        $hostsPath = [IO.Path]::GetFullPath($providerHostsFile)
        $privateRoot = [IO.Path]::GetFullPath((Join-Path $script:DesktopRoot '.private/local')) + [IO.Path]::DirectorySeparatorChar
        if (-not $hostsPath.StartsWith($privateRoot,[StringComparison]::OrdinalIgnoreCase) -or -not (Test-Path -LiteralPath $hostsPath -PathType Leaf)) {
            throw 'The local provider DNS file must exist in .private/local.'
        }
        $spec.Arguments = @('-Djdk.net.hosts.file=' + $hostsPath) + $spec.Arguments
    }
    $credentials = $config.roles[$Role]
    if (-not $credentials.username -or -not $credentials.password) { throw "Database credentials are missing for $Role." }
    $environment.STUDIO_JDBC_URL = "jdbc:postgresql://127.0.0.1:$($config.postgres.port)/$($config.postgres.database)"
    $environment.STUDIO_DB_USER = $credentials.username
    $environment.STUDIO_DB_PASSWORD = $credentials.password
    $environment.STUDIO_USER_ORIGIN = "http://127.0.0.1:$($config.app.webPort)"
    $environment.STUDIO_ADMIN_ORIGIN = "http://127.0.0.1:$($config.app.adminWebPort)"
    $environment.STUDIO_MEDIA_DIR = $config.mediaDirectory
    $environment.STUDIO_PROVIDER_SECRET_DIR = $config.providerSecretDirectory
    $environment.STUDIO_PROVIDER_ALIASES = ''
    $environment.STUDIO_ARK_ALIASES = ''
    $environment.STUDIO_ARK_DOWNLOAD_HOSTS = ''
    $environment.STUDIO_TOKEN_PLAN_DOWNLOAD_HOSTS = ''
    $environment.STUDIO_LOCAL_ADMIN_EMAIL = $config.localAdminEmail
    $environment.STUDIO_LOCAL_ADMIN_EMAILS = if ($config.localAdminEmails) { @($config.localAdminEmails) -join ',' } else { '' }
    $environment.STUDIO_ADMIN_REF_KEY = $config.adminRefKey
    $environment.STUDIO_DB_POOL_SIZE = '4'
    $masterFile = Join-Path $script:DesktopRoot '.private/provider-master.credential'
    if (-not (Test-Path -LiteralPath $masterFile)) { throw 'Provider encryption key is missing. Run Start.bat to complete local setup.' }
    $environment.STUDIO_PROVIDER_MASTER_KEY = Read-DesktopCredential $masterFile
    if ($config.providerAllowedHosts) { $environment.STUDIO_PROVIDER_ALLOWED_HOSTS = [string]$config.providerAllowedHosts }
    if ($config.providerDownloadHosts) { $environment.STUDIO_PROVIDER_DOWNLOAD_HOSTS = [string]$config.providerDownloadHosts }
    if ($Role -eq 'worker' -and $config.arkDownloadHosts) { $environment.STUDIO_ARK_DOWNLOAD_HOSTS = [string]$config.arkDownloadHosts }
    if ($Role -eq 'worker' -and $config.tokenPlanDownloadHosts) { $environment.STUDIO_TOKEN_PLAN_DOWNLOAD_HOSTS = [string]$config.tokenPlanDownloadHosts }
    if ($Role -in @('worker','user-api')) {
        $bundledFfmpeg = Join-Path $script:DesktopRoot 'runtime/ffmpeg/bin/ffmpeg.exe'
        if (Test-Path -LiteralPath $bundledFfmpeg -PathType Leaf) {
            if (-not $env:STUDIO_FFMPEG_BIN) { $environment.STUDIO_FFMPEG_BIN = $bundledFfmpeg }
            if (-not $env:STUDIO_VIDEO_EDIT_FFMPEG_BIN -and (Test-Path -LiteralPath (Join-Path $script:DesktopRoot 'runtime/ffmpeg/bin/ffprobe.exe') -PathType Leaf)) {
                $environment.STUDIO_VIDEO_EDIT_FFMPEG_BIN = $bundledFfmpeg
            }
        }
    }
    if ($Role -eq 'user-api' -and (Test-Path -LiteralPath (Join-Path $script:DesktopRoot 'test-config/providers.json') -PathType Leaf)) {
        $environment.STUDIO_BILLING_SANDBOX_ENABLED = 'true'
    }
}

$secure = $null
$keyPointer = [IntPtr]::Zero
try {
    if ($Role -in @('user-api','admin-api','worker')) {
        $settings = Read-StudioEnvironment (Join-Path $script:DesktopRoot '.env.local')
        try {
            if ($settings['STUDIO_PROVIDER_ALLOWED_HOSTS']) {
                $environment.STUDIO_PROVIDER_ALLOWED_HOSTS = $settings['STUDIO_PROVIDER_ALLOWED_HOSTS']
            }
            if ($settings['STUDIO_PROVIDER_DOWNLOAD_HOSTS']) {
                $environment.STUDIO_PROVIDER_DOWNLOAD_HOSTS = $settings['STUDIO_PROVIDER_DOWNLOAD_HOSTS']
            }
            foreach ($name in @('STUDIO_COMMERCE_CAPTIONS_POINTS','STUDIO_COMMERCE_ADVANCED_STYLE_POINTS',
                'STUDIO_COMMERCE_LOGO_POINTS','STUDIO_COMMERCE_MUSIC_POINTS')) {
                if ($settings.ContainsKey($name) -and $settings[$name] -ne '') { $environment[$name] = $settings[$name] }
            }
            if ($Role -eq 'worker') {
                foreach ($name in @('STUDIO_ARK_DOWNLOAD_HOSTS','STUDIO_TOKEN_PLAN_DOWNLOAD_HOSTS','STUDIO_QWEN_METERED_DOWNLOAD_HOSTS',
                    'STUDIO_MINIMAX_DOWNLOAD_HOSTS','STUDIO_KLING_DOWNLOAD_HOSTS','STUDIO_ZHIPU_DOWNLOAD_HOSTS','STUDIO_TOKENDANCE_DOWNLOAD_HOSTS',
                    'STUDIO_VIDEO_EDIT_FFMPEG_BIN','STUDIO_COMMERCE_FONT')) {
                    if ($settings[$name]) { $environment[$name] = $settings[$name] }
                }
            }
            if ($Role -eq 'user-api') {
                foreach ($name in @('STUDIO_REGISTRATION_ENABLED', 'STUDIO_PASSWORD_RESET_ENABLED', 'STUDIO_EMAIL_VERIFICATION_KEY',
                    'STUDIO_MAIL_HOST', 'STUDIO_MAIL_PORT', 'STUDIO_MAIL_SECURITY', 'STUDIO_MAIL_FROM',
                    'STUDIO_MAIL_USERNAME', 'STUDIO_MAIL_PASSWORD', 'STUDIO_AUDIO_SPEECH_PROVIDER', 'STUDIO_VOICE_DRAFT_MODEL', 'STUDIO_COSYVOICE_WORKSPACE_ID',
                    'STUDIO_COSYVOICE_API_KEY', 'STUDIO_VIDEO_EDIT_FFMPEG_BIN')) {
                    if ($settings.ContainsKey($name)) { $environment[$name] = $settings[$name] }
                }
            }
        } finally {
            $settings.Clear()
        }
    }
    if ($Role -eq 'user-api') {
        $keyFile = Join-Path $script:DesktopRoot '.private/deepseek.credential'
        if (Test-Path -LiteralPath $keyFile -PathType Leaf) {
            try {
                $secure = Get-Content -LiteralPath $keyFile -Raw | ConvertTo-SecureString
                $keyPointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
                $environment.DEEPSEEK_API_KEY = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($keyPointer)
            } catch { throw 'The encrypted DeepSeek credential cannot be unlocked by this Windows user. Reconfigure it with ConfigureDeepSeek.bat.' }
        }
    }
    $arguments = ($spec.Arguments | ForEach-Object { ConvertTo-DesktopArgument $_ }) -join ' '
    $process = Start-Process -FilePath $spec.Executable -ArgumentList $arguments -WorkingDirectory $spec.WorkingDirectory `
        -Environment $environment -WindowStyle Hidden -RedirectStandardOutput (Join-Path $script:DesktopLogs "$Role.stdout.log") `
        -RedirectStandardError (Join-Path $script:DesktopLogs "$Role.stderr.log") -PassThru
    try {
        # Starting the native Java/Node process directly avoids untracked shell children.
        Write-DesktopManifest $Role $process.Id $config | Out-Null
    } catch {
        if (-not $process.HasExited) { $process.Kill(); $process.WaitForExit(10000) | Out-Null }
        throw
    }
    return [pscustomobject]@{Name=$Role; Started=$true}
} finally {
    if ($keyPointer -ne [IntPtr]::Zero) { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($keyPointer) }
    if ($secure) { $secure.Dispose() }
    $environment.Clear()
}
