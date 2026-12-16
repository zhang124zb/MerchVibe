# Portable test credentials. The unlock password is distributed separately from the ZIP.
$script:TesterCredentialFormat = 'MerchVibe.TestProviders.v1'
$script:TesterCredentialIterations = 600000

function Get-TesterCredentialKey([Security.SecureString]$Password, [byte[]]$Salt) {
    $pointer = [IntPtr]::Zero
    $derive = $null
    try {
        $pointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($Password)
        $plain = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($pointer)
        $derive = [Security.Cryptography.Rfc2898DeriveBytes]::new($plain, $Salt, $script:TesterCredentialIterations, [Security.Cryptography.HashAlgorithmName]::SHA256)
        return ,$derive.GetBytes(32)
    } finally {
        $plain = $null
        if ($derive) { $derive.Dispose() }
        if ($pointer -ne [IntPtr]::Zero) { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($pointer) }
    }
}

function Save-TesterProviderConfig($Payload, [string]$Path, [Security.SecureString]$Password) {
    if (-not $Password -or $Password.Length -lt 16) { throw 'Use an unlock password of at least 16 characters.' }
    $salt = [Security.Cryptography.RandomNumberGenerator]::GetBytes(16)
    $nonce = [Security.Cryptography.RandomNumberGenerator]::GetBytes(12)
    $key = Get-TesterCredentialKey $Password $salt
    $plain = [Text.Encoding]::UTF8.GetBytes(($Payload | ConvertTo-Json -Depth 12 -Compress))
    $cipher = [byte[]]::new($plain.Length)
    $tag = [byte[]]::new(16)
    $aes = $null
    try {
        if ($plain.Length -gt 65536) { throw 'Test provider configuration exceeds the supported size.' }
        $aes = [Security.Cryptography.AesGcm]::new($key,16)
        $aes.Encrypt($nonce,$plain,$cipher,$tag,[Text.Encoding]::UTF8.GetBytes($script:TesterCredentialFormat))
        $envelope = [ordered]@{
            format=$script:TesterCredentialFormat; kdf='PBKDF2-SHA256'; iterations=$script:TesterCredentialIterations
            salt=[Convert]::ToBase64String($salt); nonce=[Convert]::ToBase64String($nonce)
            ciphertext=[Convert]::ToBase64String($cipher); tag=[Convert]::ToBase64String($tag)
        }
        [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName([IO.Path]::GetFullPath($Path))) | Out-Null
        [IO.File]::WriteAllText($Path,($envelope|ConvertTo-Json -Depth 4),[Text.UTF8Encoding]::new($false))
    } finally {
        if ($aes) { $aes.Dispose() }
        [Array]::Clear($key,0,$key.Length)
        [Array]::Clear($plain,0,$plain.Length)
    }
}

function Read-TesterProviderConfig {
    param([Parameter(Mandatory)][string]$Path,[string]$PasswordFile,[Security.SecureString]$Password)
    $ownedPassword = $false
    $aes = $null
    $key = $null
    $plain = $null
    try {
        if ($PasswordFile -and $Password) { throw 'Choose one unlock password source.' }
        if (-not $Password) {
            if ($PasswordFile) {
                $value = [IO.File]::ReadAllText([IO.Path]::GetFullPath($PasswordFile)).Trim()
                $Password = ConvertTo-SecureString $value -AsPlainText -Force
                $value = $null
            } else { $Password = Read-Host 'Test package unlock password (hidden)' -AsSecureString }
            $ownedPassword = $true
        }
        if ($Password.Length -lt 16 -or (Get-Item -LiteralPath $Path).Length -gt 131072) { throw 'Invalid test credential envelope.' }
        $envelope = [IO.File]::ReadAllText([IO.Path]::GetFullPath($Path)) | ConvertFrom-Json -AsHashtable
        if ($envelope.format -ne $script:TesterCredentialFormat -or $envelope.kdf -ne 'PBKDF2-SHA256' -or $envelope.iterations -ne $script:TesterCredentialIterations) {
            throw 'Unsupported test credential envelope.'
        }
        $salt=[Convert]::FromBase64String($envelope.salt)
        $nonce=[Convert]::FromBase64String($envelope.nonce)
        $tag=[Convert]::FromBase64String($envelope.tag)
        $cipher=[Convert]::FromBase64String($envelope.ciphertext)
        if ($salt.Length -ne 16 -or $nonce.Length -ne 12 -or $tag.Length -ne 16 -or $cipher.Length -gt 65536) { throw 'Invalid test credential envelope.' }
        $key=Get-TesterCredentialKey $Password $salt
        $plain=[byte[]]::new($cipher.Length)
        $aes=[Security.Cryptography.AesGcm]::new($key,16)
        $aes.Decrypt($nonce,$cipher,$tag,$plain,[Text.Encoding]::UTF8.GetBytes($script:TesterCredentialFormat))
        $payload=[Text.Encoding]::UTF8.GetString($plain)|ConvertFrom-Json -AsHashtable
        if ($payload.version -ne 1 -or -not $payload.providers -or $payload.providers.Count -gt 10) { throw 'Invalid test provider payload.' }
        foreach ($provider in $payload.providers) {
            if ($provider.apiKey -notmatch '^[!-~]{8,8191}$' -or -not $provider.models -or $provider.models.Count -gt 20) { throw 'Invalid test provider payload.' }
        }
        return $payload
    } catch {
        throw 'Cannot unlock the test API configuration. Check the separate password and that the package is intact.'
    } finally {
        if ($aes) { $aes.Dispose() }
        if ($key) { [Array]::Clear($key,0,$key.Length) }
        if ($plain) { [Array]::Clear($plain,0,$plain.Length) }
        if ($ownedPassword -and $Password) { $Password.Dispose() }
    }
}
