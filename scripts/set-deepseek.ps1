. (Join-Path $PSScriptRoot 'common.ps1')
if (-not $IsWindows) { throw 'This credential file uses Windows account encryption.' }
$directory = Join-Path $script:RepositoryRoot '.private'
New-Item -ItemType Directory -Path $directory -Force | Out-Null
$key = Read-Host 'DeepSeek temporary API Key (hidden)' -AsSecureString
try {
    if ($key.Length -lt 10) { throw 'The credential is empty or incomplete.' }
    $ciphertext = ConvertFrom-SecureString -SecureString $key
    [IO.File]::WriteAllText((Join-Path $directory 'deepseek.credential'), $ciphertext, [Text.UTF8Encoding]::new($false))
} finally { $key.Dispose() }
Write-Host 'Credential saved with Windows account encryption for initial setup only.'
Write-Host 'If a prompt model is already configured, change its provider Key in the admin website: AI settings > provider > credential.'
Write-Host 'Start.bat imports this legacy credential only when no prompt-model configuration exists. Existing provider credentials are preserved.'
