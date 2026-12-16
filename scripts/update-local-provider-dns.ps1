# Local workaround for proxy fake-IP DNS. This does not change Windows DNS or relax Java SSRF checks.
param([switch]$WorkerOnly)
. (Join-Path $PSScriptRoot 'desktop-common.ps1')
Assert-DesktopPowerShell
$runtime = Read-DesktopRuntime
$curl = (Get-Command curl.exe -CommandType Application -ErrorAction Stop).Source
$hosts = @('token-plan.maas.qianwenaiapi.com','api.deepseek.com','api.openai.com','ark.cn-beijing.volces.com',
    'dashscope-result-sz.oss-cn-shenzhen.aliyuncs.com','dashscope-result-sh.oss-cn-shanghai.aliyuncs.com',
    'dashscope-result-bj.oss-cn-beijing.aliyuncs.com','dashscope-result-wlcb.oss-cn-wulanchabu.aliyuncs.com',
    'dashscope-a717.oss-accelerate.aliyuncs.com')
foreach ($configuredHosts in @($runtime.providerAllowedHosts, $runtime.arkDownloadHosts, $runtime.tokenPlanDownloadHosts)) {
    $hosts += ([string]$configuredHosts -split ',' | ForEach-Object { $_.Trim().ToLowerInvariant() } | Where-Object { $_ })
}
$hosts = $hosts | Select-Object -Unique
$label = '[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?'
$hostnamePattern = '^(?:{0}\.)+{0}$' -f $label
$lines = [Collections.Generic.List[string]]::new()
$lines.Add('# Refreshed through HTTPS dns.alidns.com at ' + [DateTime]::UtcNow.ToString('o'))
$lines.Add('127.0.0.1 localhost')
$lines.Add('::1 localhost')
foreach ($hostName in $hosts) {
    if ($hostName.Length -gt 253 -or $hostName -match '^[0-9.]+$' -or $hostName -notmatch $hostnamePattern) { throw 'Invalid provider DNS hostname' }
    $uri = 'https://dns.alidns.com/resolve?type=A&name=' + [Uri]::EscapeDataString($hostName)
    # Pin the resolver's public address and verify its HTTPS hostname and certificate.
    $body = & $curl --disable --silent --show-error --fail --max-time 15 --proto '=https' `
        --noproxy dns.alidns.com --resolve 'dns.alidns.com:443:223.5.5.5' -- $uri
    if ($LASTEXITCODE -ne 0) { throw "Public DNS lookup failed for $hostName" }
    $reply = ($body -join "`n") | ConvertFrom-Json
    if ($reply.Status -ne 0) { throw "Public DNS lookup failed for $hostName" }
    $addresses = @($reply.Answer | Where-Object type -eq 1 | ForEach-Object { [string]$_.data } | Select-Object -Unique)
    if (-not $addresses.Count) { throw "Public DNS returned no IPv4 address for $hostName" }
    foreach($address in $addresses) {
        $parsed = $null
        if (-not [Net.IPAddress]::TryParse($address,[ref]$parsed) -or $parsed.AddressFamily -ne [Net.Sockets.AddressFamily]::InterNetwork) { throw 'Invalid DNS address' }
        # The Java transport still independently validates each address and the original TLS hostname.
        $lines.Add("$address $hostName")
    }
}
$pathField = if ($WorkerOnly) { 'workerProviderHostsFile' } else { 'providerHostsFile' }
$timeField = if ($WorkerOnly) { 'workerProviderDnsResolvedAt' } else { 'providerDnsResolvedAt' }
$file = Join-Path $script:DesktopRoot $script:DesktopRuntimePaths[$pathField]
$temporary = "$file.$PID.tmp"
try {
    [IO.File]::WriteAllLines($temporary,$lines,[Text.UTF8Encoding]::new($false))
    [IO.File]::Move($temporary,$file,$true)
} finally {
    if ([IO.File]::Exists($temporary)) { [IO.File]::Delete($temporary) }
}
$runtime[$pathField] = $file
$runtime[$timeField] = [DateTime]::UtcNow.ToString('o')
Write-DesktopRuntime $runtime
if ($WorkerOnly) { Write-Host 'Worker provider DNS file updated. Restart the worker to apply it.' }
else { Write-Host 'Local Java provider DNS file updated. Restart the project services to apply it.' }
