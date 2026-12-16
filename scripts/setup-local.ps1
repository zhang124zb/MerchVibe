param([string]$JavaHome, [switch]$ProvisionSupport)

. (Join-Path $PSScriptRoot 'common.ps1')
. (Join-Path $PSScriptRoot 'desktop-common.ps1')
$privateRoot = Join-Path $script:RepositoryRoot '.private'
$localRoot = Join-Path $privateRoot 'local'
$configFile = Join-Path $localRoot 'runtime.json'
$accountsFile = Join-Path $localRoot 'accounts.json'
$previousVariables = [Collections.Generic.Dictionary[string,string]]::new()
$previousJavaHome = $env:JAVA_HOME
function Set-SetupVariable([string]$Name, [string]$Value) {
    if (-not $previousVariables.ContainsKey($Name)) { $previousVariables[$Name] = [Environment]::GetEnvironmentVariable($Name, 'Process') }
    [Environment]::SetEnvironmentVariable($Name, $Value, 'Process')
}
function New-LocalPassword { return [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32)).ToLowerInvariant() }
function Invoke-LocalJava([string[]]$Arguments) {
    & (Join-Path $env:JAVA_HOME 'bin/java.exe') @Arguments
    if ($LASTEXITCODE -ne 0) { throw 'Local database administration failed. Review the preceding error.' }
}
function Save-LocalJson($Value, [string]$Filename) {
    $Value | ConvertTo-Json -Depth 12 | Set-Content -LiteralPath $Filename -Encoding utf8
}
try {
    $bundledJava = Join-Path $script:DesktopRoot 'runtime/java'
    if (-not $JavaHome -and (Test-Path -LiteralPath (Join-Path $bundledJava 'bin/java.exe') -PathType Leaf)) {
        $JavaHome = $bundledJava
    } elseif (-not $JavaHome -and (Test-Path -LiteralPath $configFile)) {
        $JavaHome = (Read-DesktopRuntime -AllowIncomplete).javaHome
    }
    if (-not $JavaHome -and -not $env:JAVA_HOME) {
        $candidates = @(Get-ChildItem -LiteralPath 'C:/Program Files/Java' -Directory -ErrorAction SilentlyContinue | Sort-Object Name -Descending)
        foreach ($candidate in $candidates) {
            try { $JavaHome = Resolve-JavaHome $candidate.FullName; break } catch { }
        }
    }
    $env:JAVA_HOME = Resolve-JavaHome $JavaHome
    $node = Get-DesktopNode
    $jar = Join-Path $script:RepositoryRoot 'artifacts/backend/studio-backend.jar'
    if (-not (Test-Path -LiteralPath $jar)) { throw 'Build the project with scripts/build.ps1 first.' }
    New-Item -ItemType Directory -Path $privateRoot -Force | Out-Null
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
    & icacls.exe $privateRoot /inheritance:r /grant:r "*${identity}:(OI)(CI)F" '*S-1-5-18:(OI)(CI)F' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Cannot protect the local credential directory for the current Windows account.' }
    New-Item -ItemType Directory -Path $localRoot -Force | Out-Null
    if (-not (Test-Path -LiteralPath $configFile)) {
        # An optional first-run offset allows an isolated extracted package to
        # run alongside another installation. Persist the chosen ports once.
        $portOffset = 0
        if ($env:STUDIO_DESKTOP_PORT_OFFSET -and (-not [int]::TryParse($env:STUDIO_DESKTOP_PORT_OFFSET,[ref]$portOffset) -or
                $portOffset -lt 0 -or $portOffset -gt 45000)) {
            throw 'STUDIO_DESKTOP_PORT_OFFSET must be an integer from 0 to 45000.'
        }
        $firstPorts = @{postgres=15433;user=8080;admin=8081;worker=8082;web=5173;adminWeb=5174}
        foreach ($entry in $firstPorts.GetEnumerator()) { Assert-DesktopPortFree ($entry.Value + $portOffset) $entry.Key }
        $archive = & $node (Join-Path $PSScriptRoot 'prepare-postgres.mjs')
        if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL download failed.' }
        $tools = Split-Path -Parent $archive
        $runtime = Join-Path $tools 'runtime'
        if (-not (Test-Path -LiteralPath (Join-Path $runtime 'bin/postgres.exe'))) {
            [IO.Compression.ZipFile]::ExtractToDirectory($archive, $tools, $true)
            New-Item -ItemType Directory -Path $runtime -Force | Out-Null
            & tar.exe -xf (Join-Path $tools 'postgres-windows-x86_64.txz') -C $runtime
            if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL extraction failed.' }
        }
        $roles = [ordered]@{}
        foreach ($entry in @(@('migration','studio_migrator'),@('user-api','studio_user_api'),@('admin-api','studio_admin_api'),@('worker','studio_worker'),@('provision-user','studio_provision_user'),@('provision-admin','studio_provision_admin'))) {
            $roles[$entry[0]] = @{username=$entry[1];password=(New-LocalPassword)}
        }
        $config = [ordered]@{
            version=1; initialized=$false; ownerId=[guid]::NewGuid().ToString(); javaHome=$env:JAVA_HOME
            postgresBin=(Join-Path $runtime 'bin'); dataDirectory=(Join-Path $localRoot 'postgres/data')
            postgres=@{host='127.0.0.1';port=(15433+$portOffset);database='guangxu_local';username='guangxu_db_owner';password=(New-LocalPassword)}
            roles=$roles; localAdminEmail='admin@guangxu.local'; localAdminEmails=@('admin@guangxu.local')
            app=@{userPort=(8080+$portOffset);adminPort=(8081+$portOffset);workerPort=(8082+$portOffset);webPort=(5173+$portOffset);adminWebPort=(5174+$portOffset)}
            mediaDirectory=(Join-Path $localRoot 'media'); providerSecretDirectory=(Join-Path $localRoot 'providers')
            adminRefKey=[Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
        }
        Write-DesktopRuntime $config
    }
    $config = Read-DesktopRuntime -AllowIncomplete
    if ($config.version -ne 1 -or $config.postgres.host -ne '127.0.0.1') { throw 'Unsupported local runtime configuration.' }
    $masterFile = Join-Path $privateRoot 'provider-master.credential'
    if (-not (Test-Path -LiteralPath $masterFile)) {
        if ($config.providerMasterConfigured) {
            throw 'Provider encryption key is missing. Restore .private/provider-master.credential from your backup.'
        }
        $masterSecret = ConvertTo-SecureString ([Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))) -AsPlainText -Force
        try { ConvertFrom-SecureString $masterSecret | Set-Content -LiteralPath $masterFile -Encoding utf8 }
        finally { $masterSecret.Dispose() }
    }
    $config.providerMasterConfigured = $true
    Write-DesktopRuntime $config
    Set-SetupVariable STUDIO_SETUP_PROVIDER_MASTER_KEY (Read-DesktopCredential $masterFile)
    $expectedData = [IO.Path]::GetFullPath((Join-Path $localRoot 'postgres/data'))
    if ([IO.Path]::GetFullPath($config.dataDirectory) -ne $expectedData) { throw 'Local cluster path is outside the expected private directory.' }
    foreach ($directory in @($config.mediaDirectory,$config.providerSecretDirectory,(Split-Path -Parent $config.dataDirectory))) { New-Item -ItemType Directory -Path $directory -Force | Out-Null }
    if (-not (Test-Path -LiteralPath (Join-Path $config.dataDirectory 'PG_VERSION'))) {
        $passwordFile = Join-Path $localRoot 'initdb-password.tmp'
        [IO.File]::WriteAllText($passwordFile,$config.postgres.password,[Text.UTF8Encoding]::new($false))
        try {
            & (Join-Path $config.postgresBin 'initdb.exe') -D $config.dataDirectory -U $config.postgres.username --encoding=UTF8 --locale=C --auth=scram-sha-256 "--pwfile=$passwordFile" *> (Join-Path $localRoot 'initdb.log')
            if ($LASTEXITCODE -ne 0) { throw 'Persistent PostgreSQL initialization failed. See .private/local/initdb.log.' }
        } finally { Remove-Item -LiteralPath $passwordFile -Force -ErrorAction SilentlyContinue }
    }
    $pidFile = Join-Path $config.dataDirectory 'postmaster.pid'
    $running = $false
    if (Test-Path -LiteralPath $pidFile) {
        $pidLines = @(Get-Content -LiteralPath $pidFile)
        $postgresPid = [int]$pidLines[0]
        $process = Get-Process -Id $postgresPid -ErrorAction SilentlyContinue
        if ($process) {
            if ($process.ProcessName -ne 'postgres' -or $pidLines.Count -lt 4 -or [IO.Path]::GetFullPath($pidLines[1]) -ne $expectedData -or [int]$pidLines[3] -ne $config.postgres.port) { throw 'The local database PID file does not match this cluster.' }
            $running = $true
        }
    }
    if (-not $running) {
        $arguments = @('-D',('"'+$config.dataDirectory+'"'),'-h','127.0.0.1','-p',$config.postgres.port)
        Start-Process -FilePath (Join-Path $config.postgresBin 'postgres.exe') -ArgumentList $arguments -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $localRoot 'postgres.log') -RedirectStandardError (Join-Path $localRoot 'postgres-error.log') | Out-Null
    }
    $ready = $false
    for ($attempt = 0; $attempt -lt 120; $attempt++) {
        $client = [Net.Sockets.TcpClient]::new()
        try {
            $connection = $client.ConnectAsync('127.0.0.1',[int]$config.postgres.port)
            if ($connection.Wait(200) -and $client.Connected) { $ready = $true; break }
        } catch { }
        finally { $client.Dispose() }
        Start-Sleep -Milliseconds 250
    }
    if (-not $ready) { throw 'Persistent PostgreSQL startup timed out. See .private/local/postgres-error.log.' }
    # Record ownership before migrations/provisioning so Stop.bat also works if
    # first-time application setup fails while the database is already running.
    $postgresPid = [int](Get-Content -LiteralPath $pidFile -TotalCount 1)
    Write-DesktopManifest 'postgres' $postgresPid (Read-DesktopRuntime -AllowIncomplete) | Out-Null
    $work = Join-Path $script:RepositoryRoot '.work/local-setup'
    New-Item -ItemType Directory -Path $work -Force | Out-Null
    Push-Location $work
    try { & (Join-Path $env:JAVA_HOME 'bin/jar.exe') xf $jar BOOT-INF/lib BOOT-INF/classes; if($LASTEXITCODE -ne 0){throw 'Cannot read backend dependencies.'} } finally { Pop-Location }
    $classpath = (Join-Path $work 'BOOT-INF/classes') + [IO.Path]::PathSeparator + (Join-Path $work 'BOOT-INF/lib/*')
    & (Join-Path $env:JAVA_HOME 'bin/javac.exe') -encoding UTF-8 -cp $classpath -d $work (Join-Path $PSScriptRoot 'java/LocalDatabase.java')
    if ($LASTEXITCODE -ne 0) { throw 'Cannot compile local database administration helper.' }
    $classpath = $work + [IO.Path]::PathSeparator + $classpath
    Set-SetupVariable STUDIO_SETUP_CONFIG_FILE $configFile
    Set-SetupVariable STUDIO_SETUP_GRANTS_FILE (Join-Path $script:RepositoryRoot 'deploy/release/database-grants.sql')
    Invoke-LocalJava -Arguments @('-cp',$classpath,'LocalDatabase','infrastructure')
    Set-SetupVariable STUDIO_JDBC_URL "jdbc:postgresql://127.0.0.1:$($config.postgres.port)/$($config.postgres.database)"
    function Invoke-SetupRole([string]$Role, $Credentials) {
        Set-SetupVariable STUDIO_DB_USER $Credentials.username
        Set-SetupVariable STUDIO_DB_PASSWORD $Credentials.password
        Invoke-LocalJava -Arguments @('-jar',$jar,"--spring.profiles.active=release,$Role")
    }
    Invoke-SetupRole migrate $config.roles.migration
    Invoke-LocalJava -Arguments @('-cp',$classpath,'LocalDatabase','grants')
    if (-not (Test-Path -LiteralPath $accountsFile)) {
        $accounts = [ordered]@{}
        foreach ($kind in @('user','admin')) {
            $password = (New-LocalPassword).Substring(0,20)+'!Gx7'
            Set-SetupVariable STUDIO_SETUP_PASSWORD $password
            $hash = (& (Join-Path $env:JAVA_HOME 'bin/java.exe') -cp $classpath LocalDatabase hash | Out-String).Trim()
            if ($LASTEXITCODE -ne 0 -or $hash -notmatch '^\$2[aby]\$12\$') { throw 'Cannot hash the local account password.' }
            $accounts[$kind] = @{email=$(if($kind -eq 'user'){'test@guangxu.local'}else{'admin@guangxu.local'});name=$(if($kind -eq 'user'){'测试用户'}else{'本机管理员'});password=$password;passwordHash=$hash}
        }
        Save-LocalJson $accounts $accountsFile
    }
    $accounts = Get-Content -LiteralPath $accountsFile -Raw | ConvertFrom-Json
    if (-not $config.initialized) {
        Set-SetupVariable STUDIO_BOOTSTRAP_ADMIN_ROLE 'ADMIN'
        foreach ($kind in @('user','admin')) {
            $account = $accounts.$kind
            $prefix = $kind.ToUpperInvariant()
            Set-SetupVariable "STUDIO_BOOTSTRAP_${prefix}_EMAIL" $account.email
            Set-SetupVariable "STUDIO_BOOTSTRAP_${prefix}_NAME" $account.name
            Set-SetupVariable "STUDIO_BOOTSTRAP_${prefix}_PASSWORD_HASH" $account.passwordHash
            Invoke-SetupRole "provision-$kind" $config.roles["provision-$kind"]
        }
    }
    if ($ProvisionSupport) {
        $supportEmail = 'support@guangxu.local'
        if (-not $accounts.support) {
            $supportPassword = (New-LocalPassword).Substring(0,24)+'!Gx7'
            Set-SetupVariable STUDIO_SETUP_PASSWORD $supportPassword
            $supportHash = (& (Join-Path $env:JAVA_HOME 'bin/java.exe') -cp $classpath LocalDatabase hash | Out-String).Trim()
            if ($LASTEXITCODE -ne 0 -or $supportHash -notmatch '^\$2[aby]\$12\$') { throw 'Cannot hash the support account password.' }
            $accounts | Add-Member -NotePropertyName support -NotePropertyValue @{
                email=$supportEmail; name='客服'; password=$supportPassword; passwordHash=$supportHash
            }
            $pendingAccounts = "$accountsFile.$PID.tmp"
            try {
                Save-LocalJson $accounts $pendingAccounts
                [IO.File]::Move($pendingAccounts, $accountsFile, $true)
            } finally {
                if ([IO.File]::Exists($pendingAccounts)) { [IO.File]::Delete($pendingAccounts) }
            }
        }
        $support = $accounts.support
        if ($support.email -ne $supportEmail -or -not $support.password -or $support.passwordHash -notmatch '^\$2[aby]\$12\$') {
            throw 'The saved support account record is invalid; existing passwords were preserved.'
        }
        $localAdminEmails = @(@($config.localAdminEmails) + @($config.localAdminEmail, $supportEmail) |
            Where-Object { $_ } | Select-Object -Unique)
        if ($localAdminEmails.Count -gt 20) { throw 'The local administrator allowlist already has 20 accounts.' }
        Set-SetupVariable STUDIO_BOOTSTRAP_ADMIN_EMAIL $support.email
        Set-SetupVariable STUDIO_BOOTSTRAP_ADMIN_NAME $support.name
        Set-SetupVariable STUDIO_BOOTSTRAP_ADMIN_ROLE 'SUPPORT'
        Set-SetupVariable STUDIO_BOOTSTRAP_ADMIN_PASSWORD_HASH $support.passwordHash
        Invoke-SetupRole 'provision-admin' $config.roles['provision-admin']
        $config.localAdminEmails = $localAdminEmails
        @("本机客服", "邮箱 $supportEmail", "密码 $($support.password)", "管理网页 http://127.0.0.1:$($config.app.adminWebPort)/") |
            Set-Content -LiteralPath (Join-Path $localRoot 'support-account.txt') -Encoding utf8
    }
    @("本机测试用户", "邮箱 $($accounts.user.email)", "密码 $($accounts.user.password)", "", "本机管理员", "邮箱 $($accounts.admin.email)", "密码 $($accounts.admin.password)", "", "账号和数据库会保留，重复启动不会重置密码。", "用户网页 http://127.0.0.1:$($config.app.webPort)/", "管理网页 http://127.0.0.1:$($config.app.adminWebPort)/") | Set-Content -LiteralPath (Join-Path $localRoot 'accounts.txt') -Encoding utf8
    $legacyFile = Join-Path $privateRoot 'deepseek.credential'
    Set-SetupVariable STUDIO_SETUP_PROMPT_KEY ''
    if (Test-Path -LiteralPath $legacyFile) {
        try { Set-SetupVariable STUDIO_SETUP_PROMPT_KEY (Read-DesktopCredential $legacyFile) }
        catch { Write-Warning 'The legacy DeepSeek credential could not be imported. Configure a provider in the admin website.' }
    }
    Invoke-LocalJava -Arguments @('-cp',$classpath,'LocalDatabase','seed-prompt')
    $config.initialized = $true
    Write-DesktopRuntime $config
    Write-Output 'Persistent local database and internal application accounts are ready. Account details: .private/local/accounts.txt'
} finally {
    foreach ($entry in $previousVariables.GetEnumerator()) { [Environment]::SetEnvironmentVariable($entry.Key,$entry.Value,'Process') }
    $env:JAVA_HOME = $previousJavaHome
}
