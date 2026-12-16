param(
    [switch]$Live,
    [string]$JavaHome,
    [string]$PostgresBin,
    [switch]$DownloadPostgres
)

. (Join-Path $PSScriptRoot 'desktop-common.ps1')
Assert-DesktopPowerShell
if (-not $Live) { throw 'This test generates one real image and one real video. Pass -Live explicitly to use provider quota.' }
$names = @('STUDIO_LIVE_PROVIDER_TEST','STUDIO_LIVE_TOKEN_PLAN_KEY','STUDIO_TOKEN_PLAN_DOWNLOAD_HOSTS','STUDIO_TEST_JAVA_HOSTS_FILE')
$previous = @{}
foreach ($name in $names) { $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process') }
try {
    $env:STUDIO_LIVE_PROVIDER_TEST = 'true'
    $runtime = Read-DesktopRuntime
    if ($runtime.providerHostsFile) { $env:STUDIO_TEST_JAVA_HOSTS_FILE = $runtime.providerHostsFile }
    $env:STUDIO_LIVE_TOKEN_PLAN_KEY = Read-DesktopCredential (Join-Path $script:DesktopRoot '.private/token-plan.credential')
    $env:STUDIO_TOKEN_PLAN_DOWNLOAD_HOSTS = 'dashscope-result-sz.oss-cn-shenzhen.aliyuncs.com,dashscope-result-sh.oss-cn-shanghai.aliyuncs.com,dashscope-result-bj.oss-cn-beijing.aliyuncs.com,dashscope-result-wlcb.oss-cn-wulanchabu.aliyuncs.com,dashscope-a717.oss-accelerate.aliyuncs.com'
    $options = @{LiveTokenPlan=$true}
    if ($JavaHome) { $options.JavaHome=$JavaHome }
    if ($PostgresBin) { $options.PostgresBin=$PostgresBin }
    if ($DownloadPostgres) { $options.DownloadPostgres=$true }
    & (Join-Path $PSScriptRoot 'test.ps1') @options
} finally {
    foreach ($name in $names) { [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process') }
}
