param(
    [ValidateSet('Both','Client','Admin','None')][string]$Open = 'Both',
    [string]$JavaHome,
    [string]$UnlockPasswordFile
)

. (Join-Path $PSScriptRoot 'desktop-common.ps1')
Assert-DesktopPowerShell
. (Join-Path $PSScriptRoot 'tester-credentials.ps1')
. (Join-Path $PSScriptRoot 'tester-voice.ps1')

$plainPackage = Join-Path $script:DesktopRoot 'test-config/providers.json'
$plainConfig = Test-Path -LiteralPath $plainPackage -PathType Leaf
$packageFile = if ($plainConfig) { $plainPackage } else { Join-Path $script:DesktopRoot 'test-config/providers.enc.json' }
if (-not (Test-Path -LiteralPath $packageFile -PathType Leaf)) { throw 'The tester configuration is missing.' }
$packageHash = (Get-FileHash -LiteralPath $packageFile -Algorithm SHA256).Hash.ToLowerInvariant()
$privateRoot = Join-Path $script:DesktopRoot '.private'
$localRoot = Join-Path $privateRoot 'local'
$stateFile = Join-Path $localRoot 'tester-import-state.json'
$completedFile = Join-Path $localRoot 'tester-config-imported.json'
$accountsFile = Join-Path $localRoot 'accounts.json'
$accountGuide = Join-Path $localRoot '测试账号.md'
$phase = 'checking test-package ownership'
$payload = $null
$session = $null
$publisherSession = $null
$adminBase = $null
$origin = $null
$savedEnvironment = [Collections.Generic.Dictionary[string,string]]::new()
$script:TesterLastHttpStatus=$null
$importLockHash = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($script:DesktopRoot.ToLowerInvariant())))
# This lock is deliberately different from the desktop launcher's own mutex.
$importMutex = [Threading.Mutex]::new($false, "Local\MerchVibeTesterImport_$importLockHash")
$locked = $false

function Save-TesterJson($Value, [string]$Path) {
    $temporary = "$Path.$PID.tmp"
    try {
        [IO.File]::WriteAllText($temporary, ($Value | ConvertTo-Json -Depth 16), [Text.UTF8Encoding]::new($false))
        Move-Item -LiteralPath $temporary -Destination $Path -Force
    } finally { if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary -Force } }
}

function Set-TesterEnvironment([string]$Name, [string]$Value) {
    if (-not $savedEnvironment.ContainsKey($Name)) { $savedEnvironment[$Name] = [Environment]::GetEnvironmentVariable($Name,'Process') }
    [Environment]::SetEnvironmentVariable($Name,$Value,'Process')
}

function Write-TesterAccountGuide($Accounts, $Runtime) {
    $roles=[ordered]@{
        user='用户端 · 测试用户'
        free='用户端 · 免费用户'
        admin='管理端 · 管理员'
        publisher='管理端 · 发布员'
        support='管理端 · 客服'
    }
    $lines=[Collections.Generic.List[string]]::new()
    $lines.AddRange([string[]]@(
        '# MerchVibe 测试账号', '',
        "- 用户端 http://127.0.0.1:$($Runtime.app.webPort)/",
        "- 管理端 http://127.0.0.1:$($Runtime.app.adminWebPort)/",
        '', '| 入口与角色 | 邮箱 | 初始密码 |', '|---|---|---|'
    ))
    foreach ($kind in $roles.Keys) {
        $account=$Accounts[$kind]
        if ($account) { $lines.Add(('| {0} | `{1}` | `{2}` |' -f $roles[$kind],$account.email,$account.password)) }
    }
    $lines.Add('')
    $lines.Add('账号在本机首次启动时创建。修改密码后请用新密码登录。此文件仅供当前测试环境使用。')
    $temporary="$accountGuide.$PID.tmp"
    try {
        [IO.File]::WriteAllLines($temporary,$lines,[Text.UTF8Encoding]::new($false))
        [IO.File]::Move($temporary,$accountGuide,$true)
    } finally {
        $lines.Clear()
        if ([IO.File]::Exists($temporary)) { [IO.File]::Delete($temporary) }
    }
}

function Invoke-TesterAdmin([string]$Path, $Body = $null, [string]$IdempotencyKey, $RequestSession = $session,
        [ValidateSet('POST','PUT')][string]$Method = 'POST') {
    $headers = @{Origin=$origin}
    if ($IdempotencyKey) { $headers['Idempotency-Key']=$IdempotencyKey }
    $request = @{Uri=($adminBase+$Path);Headers=$headers;WebSession=$RequestSession;TimeoutSec=35;MaximumRedirection=0;NoProxy=$true}
    if ($null -ne $Body) {
        $request.Method=$Method
        $request.Body=$Body | ConvertTo-Json -Depth 12 -Compress
        $request.ContentType='application/json; charset=utf-8'
    }
    try { return ,(Invoke-RestMethod @request) }
    catch {
        $status = if ($_.Exception.Response) { [int]$_.Exception.Response.StatusCode } else { 0 }
        $script:TesterLastHttpStatus=$status
        throw "The local administrative request failed (HTTP $status). No provider request was sent by this installer."
    } finally { $request.Body=$null }
}

function Resolve-TesterModelMode($Model, [int]$ConfigVersion) {
    $mode = ([string]$Model.mode).Trim().ToUpperInvariant()
    # Older packages used HIGH_SPEED for all models before the economy route existed.
    $legacyHighSpeed = $ConfigVersion -lt 3 -and $mode -eq 'HIGH_SPEED'
    if ($Model.type -in @('IMAGE','VIDEO') -and $Model.tier -in @('BASIC','PRO') -and
        (-not $mode -or $legacyHighSpeed)) {
        return 'ECONOMY'
    }
    if ($mode) { return $mode }
    return 'HIGH_SPEED'
}

function Test-TesterModelSpecs($Model, $Revision) {
    if (($Revision.ratio ?? $Revision.specs.ratios[0]) -cne $Model.ratio) { return $false }
    foreach ($field in @('imageSpecs','videoSpecs')) {
        $expected = $Model[$field]
        $saved = $Revision.$field
        if (($null -eq $expected) -ne ($null -eq $saved)) { return $false }
        if ($null -eq $expected) { continue }
        if ($expected.Count -ne $saved.Count) { return $false }
        foreach ($spec in $expected) {
            $match = $saved | Where-Object {
                $_.quality -ceq $spec.quality -and $_.duration -eq $spec.duration -and
                $_.supported -eq $spec.supported -and $_.enabled -eq $spec.enabled -and
                ($null -eq $_.points -and $null -eq $spec.points -or
                    $null -ne $_.points -and $null -ne $spec.points -and [decimal]$_.points -eq [decimal]$spec.points)
            }
            if (-not $match) { return $false }
        }
    }
    if ($Model.imageSpecs -or $Model.videoSpecs) { return $true }
    return $Revision.specs.qualities[0] -ceq $Model.quality -and
        ($null -eq $Model.duration -or $Revision.specs.durations[0] -eq $Model.duration)
}

function Resolve-TesterAccountPlan($Config) {
    $plan = ([string]$Config.testPlan).Trim().ToUpperInvariant()
    if ($Config.version -eq 2 -and $plan -eq 'BASIC') { return 'FREE' }
    return $plan
}

function Read-PlainTesterConfig {
    if ((Get-Item -LiteralPath $packageFile).Length -gt 8MB) { throw 'The tester configuration is too large.' }
    $definition = [IO.File]::ReadAllText($packageFile) | ConvertFrom-Json -AsHashtable
    if ($definition -isnot [System.Collections.IDictionary] -or $definition.version -notin @(2,3) -or
        $definition.providers -isnot [array] -or $definition.providers.Count -eq 0) {
        throw 'The plaintext tester configuration has an unsupported format.'
    }
    if ($definition.testPlan -and (Resolve-TesterAccountPlan $definition) -notin @('FREE','BASIC','PRO','FLAGSHIP')) {
        throw 'The tester membership tier is invalid.'
    }
    foreach ($provider in $definition.providers) {
        if ($provider -isnot [System.Collections.IDictionary] -or $provider.enabled -isnot [bool] -or
            $provider.models -isnot [array] -or
            ($null -ne $provider.apiKey -and ($provider.apiKey -isnot [string] -or $provider.apiKey -notmatch '^[!-~]{8,8191}$')) -or
            ($provider.models.Count -gt 0 -and -not $provider.apiKey)) {
            throw 'The plaintext tester configuration contains an invalid supplier definition.'
        }
        foreach ($model in $provider.models) {
            if ($model.status -notin @('DRAFT','PUBLISHED','SUSPENDED') -or ($model.status -eq 'PUBLISHED' -and -not $provider.enabled)) {
                throw 'The plaintext tester configuration contains an invalid model status.'
            }
        }
    }
    return $definition
}

function Open-TesterPages($Runtime) {
    if ($Open -in @('Both','Client')) { Start-Process "http://127.0.0.1:$($Runtime.app.webPort)" }
    if ($Open -in @('Both','Admin')) { Start-Process "http://127.0.0.1:$($Runtime.app.adminWebPort)" }
}

try {
    try { $locked=$importMutex.WaitOne([TimeSpan]::FromSeconds(1)) }
    catch [Threading.AbandonedMutexException] { $locked=$true }
    if (-not $locked) { throw 'Another test-package initialization is running in this directory.' }

    if (Test-Path -LiteralPath $completedFile -PathType Leaf) {
        $completed=Get-Content -LiteralPath $completedFile -Raw | ConvertFrom-Json -AsHashtable
        $runtime=Read-DesktopRuntime
        if ($completed.version -ne 1 -or $completed.packageSha256 -ne $packageHash -or $completed.ownerId -ne $runtime.ownerId) {
            throw 'This directory belongs to a different test package. Extract the new ZIP into a fresh directory.'
        }
        if (-not (Test-Path -LiteralPath $accountGuide -PathType Leaf)) {
            $accounts=Get-Content -LiteralPath $accountsFile -Raw | ConvertFrom-Json -AsHashtable
            Write-TesterAccountGuide $accounts $runtime
        }
        Write-Host 'Tester configuration is already imported. Reusing this machine''s own accounts and encrypted settings.'
        Write-Host 'Test account details: .private/local/测试账号.md'
        & (Join-Path $PSScriptRoot 'desktop-launch.ps1') -Open $Open
        return
    }

    if (Test-Path -LiteralPath $stateFile -PathType Leaf) {
        $state=Get-Content -LiteralPath $stateFile -Raw | ConvertFrom-Json -AsHashtable
        $parsedWalletKey=[guid]::Empty
        if ($state.version -ne 1 -or $state.packageSha256 -ne $packageHash -or -not [guid]::TryParse([string]$state.walletGrantKey,[ref]$parsedWalletKey)) {
            throw 'The incomplete test-package state does not match this package. Use a fresh extraction directory.'
        }
    } else {
        if ((Test-Path -LiteralPath $script:DesktopRuntime) -or
            ((Test-Path -LiteralPath $privateRoot) -and @(Get-ChildItem -LiteralPath $privateRoot -Force).Count -gt 0)) {
            throw 'An existing local environment was found. It will not be overwritten; extract the tester ZIP into a new directory.'
        }
        New-Item -ItemType Directory -Path $privateRoot -Force | Out-Null
        $identity=[Security.Principal.WindowsIdentity]::GetCurrent().User.Value
        & icacls.exe $privateRoot /inheritance:r /grant:r "*${identity}:(OI)(CI)F" '*S-1-5-18:(OI)(CI)F' | Out-Null
        if ($LASTEXITCODE -ne 0) { throw 'Cannot protect the tester credential directory.' }
        New-Item -ItemType Directory -Path $localRoot -Force | Out-Null
        $state=@{version=1;packageSha256=$packageHash;walletGrantKey=[guid]::NewGuid().ToString();createdAt=[DateTime]::UtcNow.ToString('o')}
        Save-TesterJson $state $stateFile
    }

    if ($plainConfig) {
        $phase='reading the tester configuration'
        $payload=Read-PlainTesterConfig
    } else {
        $phase='unlocking the encrypted test configuration'
        $readOptions=@{Path=$packageFile}
        if ($UnlockPasswordFile) { $readOptions.PasswordFile=$UnlockPasswordFile }
        $payload=Read-TesterProviderConfig @readOptions
    }

    $phase='initializing this machine''s private database and accounts'
    $setupOptions=@{ProvisionSupport=$true}
    if ($JavaHome) { $setupOptions.JavaHome=$JavaHome }
    & (Join-Path $PSScriptRoot 'setup-local.ps1') @setupOptions
    $runtime=Read-DesktopRuntime
    if ($state.ownerId -and $state.ownerId -ne $runtime.ownerId) { throw 'The local database owner does not match this test-package state.' }
    $state.ownerId=$runtime.ownerId
    Save-TesterJson $state $stateFile
    $accounts=Get-Content -LiteralPath $accountsFile -Raw | ConvertFrom-Json -AsHashtable
    $classpath=(Join-Path $script:DesktopRoot '.work/local-setup')+[IO.Path]::PathSeparator+
        (Join-Path $script:DesktopRoot '.work/local-setup/BOOT-INF/classes')+[IO.Path]::PathSeparator+
        (Join-Path $script:DesktopRoot '.work/local-setup/BOOT-INF/lib/*')
    $java=Get-DesktopJava $runtime

    $phase='provisioning the publisher and optional free-tier test user'
    $accountPlan=if ($plainConfig) { Resolve-TesterAccountPlan $payload }
    $additionalAccounts=@(@{kind='publisher';scope='ADMIN';email='publisher@guangxu.local';name='发布员'})
    if ($accountPlan -in @('BASIC','PRO','FLAGSHIP')) {
        $additionalAccounts+=@{kind='free';scope='USER';email='free-tester@guangxu.local';name='免费测试用户'}
    }
    Set-TesterEnvironment STUDIO_JDBC_URL "jdbc:postgresql://127.0.0.1:$($runtime.postgres.port)/$($runtime.postgres.database)"
    Set-TesterEnvironment STUDIO_BOOTSTRAP_ADMIN_ROLE 'PUBLISHER'
    foreach ($definition in $additionalAccounts) {
        $account=$accounts[$definition.kind]
        if (-not $account) {
            $password=[Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(24))+'!Mv7'
            Set-TesterEnvironment STUDIO_SETUP_PASSWORD $password
            $hash=(& $java -cp $classpath LocalDatabase hash | Out-String).Trim()
            $hashExitCode=$LASTEXITCODE
            Set-TesterEnvironment STUDIO_SETUP_PASSWORD ''
            if ($hashExitCode -ne 0 -or $hash -notmatch '^\$2[aby]\$12\$') { throw 'Cannot prepare a test account password hash.' }
            $account=@{email=$definition.email;name=$definition.name;password=$password;passwordHash=$hash}
            $accounts[$definition.kind]=$account
            Save-TesterJson $accounts $accountsFile
            $password=$null
        }
        if ($account.email -ne $definition.email -or -not $account.password -or $account.passwordHash -notmatch '^\$2[aby]\$12\$') {
            throw 'A saved test account is invalid; existing passwords were preserved.'
        }
        $scope=$definition.scope
        $role='provision-' + $scope.ToLowerInvariant()
        Set-TesterEnvironment STUDIO_DB_USER $runtime.roles[$role].username
        Set-TesterEnvironment STUDIO_DB_PASSWORD $runtime.roles[$role].password
        Set-TesterEnvironment "STUDIO_BOOTSTRAP_${scope}_EMAIL" $account.email
        Set-TesterEnvironment "STUDIO_BOOTSTRAP_${scope}_NAME" $account.name
        Set-TesterEnvironment "STUDIO_BOOTSTRAP_${scope}_PASSWORD_HASH" $account.passwordHash
        & $java -jar (Join-Path $script:DesktopRoot 'artifacts/backend/studio-backend.jar') "--spring.profiles.active=release,$role"
        if ($LASTEXITCODE -ne 0) { throw 'Cannot provision a test account; no existing password was reset.' }
    }
    # Bootstrap credentials apply only to that CLI process, not the long-running services.
    foreach ($entry in $savedEnvironment.GetEnumerator()) { [Environment]::SetEnvironmentVariable($entry.Key,$entry.Value,'Process') }
    $runtime.localAdminEmails=@(@($runtime.localAdminEmails)+@($runtime.localAdminEmail,$accounts.publisher.email) |
        Where-Object { -not [string]::IsNullOrWhiteSpace([string]$_) } | Select-Object -Unique)
    $runtime.tokenPlanDownloadHosts='dashscope-result-sz.oss-cn-shenzhen.aliyuncs.com,dashscope-result-sh.oss-cn-shanghai.aliyuncs.com,dashscope-result-bj.oss-cn-beijing.aliyuncs.com,dashscope-result-wlcb.oss-cn-wulanchabu.aliyuncs.com,dashscope-a717.oss-accelerate.aliyuncs.com'
    if ($plainConfig -and $payload.runtime) {
        foreach ($field in @('providerAllowedHosts','providerDownloadHosts','arkDownloadHosts','tokenPlanDownloadHosts')) {
            if ($payload.runtime[$field]) { $runtime[$field]=@($payload.runtime[$field]) -join ',' }
        }
    }
    Write-DesktopRuntime $runtime
    $accountLines=[Collections.Generic.List[string]]::new()
    $accountLines.Add('MerchVibe 管理员账号（在本机首次启动时生成）')
    $accountLines.Add("管理网页：http://127.0.0.1:$($runtime.app.adminWebPort)/")
    $accountLines.Add('')
    foreach ($kind in @('admin','publisher')) {
        $account=$accounts[$kind]
        $accountLines.Add("身份：$($account.name)")
        $accountLines.Add("账号：$($account.email)")
        $accountLines.Add("密码：$($account.password)")
        $accountLines.Add('')
    }
    $accountLines.Add('仅供本机测试，勿提交到 Git 或放入再次分发的 ZIP。')
    [IO.File]::WriteAllLines((Join-Path $localRoot '管理员账号.txt'),$accountLines,[Text.UTF8Encoding]::new($true))
    $accountLines.Clear()

    $phase='starting the real backend and both web applications'
    & (Join-Path $PSScriptRoot 'desktop-launch.ps1') -Open None
    $runtime=Read-DesktopRuntime
    $adminBase="http://127.0.0.1:$($runtime.app.adminPort)/api/admin/v1"
    $origin="http://127.0.0.1:$($runtime.app.adminWebPort)"
    $session=[Microsoft.PowerShell.Commands.WebRequestSession]::new()
    $null=Invoke-TesterAdmin '/auth/login' @{email=$accounts.admin.email;password=$accounts.admin.password}

    if ($plainConfig) {
        $publisherSession=[Microsoft.PowerShell.Commands.WebRequestSession]::new()
        $null=Invoke-TesterAdmin '/auth/login' @{email=$accounts.publisher.email;password=$accounts.publisher.password} -RequestSession $publisherSession
    }
    $phase='importing the provider settings and model catalog'
    foreach ($definition in $payload.providers) {
        $enabled=if ($plainConfig) { $definition.enabled } else { $true }
        $settings=@{name=$definition.name;apiMode=$definition.apiMode;baseUrl=$definition.baseUrl;enabled=$enabled;reason='MerchVibe 测试交付包初始化'}
        foreach ($field in @('chatPath','modelsPath')) { if ($definition.ContainsKey($field)) { $settings[$field]=$definition[$field] } }
        $allProviders=Invoke-TesterAdmin '/ai/providers'
        $namedProviders=@($allProviders | Where-Object {$_.name -ceq $definition.name})
        $matchingProviders=@($namedProviders | Where-Object {
            $_.apiMode -ceq $definition.apiMode -and $_.baseUrl.TrimEnd('/') -ceq ([string]$definition.baseUrl).TrimEnd('/') -and
            (-not $definition.chatPath -or $_.chatPath -ceq $definition.chatPath) -and
            (-not $definition.modelsPath -or $_.modelsPath -ceq $definition.modelsPath)
        })
        if ($matchingProviders.Count -gt 1 -or (-not $plainConfig -and $namedProviders.Count -gt 0 -and $matchingProviders.Count -eq 0)) {
            throw 'An existing test provider has different routing settings; it will not be overwritten.'
        }
        $provider=$matchingProviders | Select-Object -First 1
        if (-not $provider) {
            # A model draft requires an enabled managed connection. Restore the packaged setting after import.
            $settings.enabled=$enabled -or $definition.models.Count -gt 0
            $provider=Invoke-TesterAdmin '/ai/providers' $settings
        }
        if (-not $provider.keyConfigured -and $definition.apiKey) {
            $provider=Invoke-TesterAdmin "/ai/providers/$($provider.id)/credential" @{apiKey=$definition.apiKey;version=$provider.version;reason='导入授权的临时测试凭据'}
        }
        $catalog=Invoke-TesterAdmin '/model-catalog'
        $usedRevisions=[Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
        foreach ($model in $definition.models) {
            $mode=Resolve-TesterModelMode $model $payload.version
            $order=if ($null -ne $model.priority) { $model.priority } else { 100 }
            $desiredStatus=if ($plainConfig) { $model.status } else { 'DRAFT' }
            $compatible=@($catalog | Where-Object {
                -not $usedRevisions.Contains([string]$_.id) -and
                $_.providerAlias -ceq $provider.alias -and $_.name -ceq $model.name -and $_.providerModel -ceq $model.providerModel -and
                $_.type -ceq $model.type -and $_.tier -ceq $model.tier -and $_.mode -ceq $mode -and $_.cost -eq $model.cost -and
                $_.priority -eq $order -and [bool]$_.imageInput -eq [bool]$model.imageInput -and
                (Test-TesterModelSpecs $model $_)
            })
            $revision=$compatible | Where-Object status -eq $desiredStatus | Select-Object -First 1
            if (-not $revision) { $revision=$compatible | Where-Object status -eq 'DRAFT' | Select-Object -First 1 }
            if (-not $revision) {
                if (-not $provider.enabled) {
                    $settings.enabled=$true
                    $settings.version=$provider.version
                    $provider=Invoke-TesterAdmin "/ai/providers/$($provider.id)/update" $settings
                }
                $body=@{providerConnectionId=$provider.id;mode=$mode;reason='导入测试交付包模型配置'}
                foreach ($field in @('name','providerModel','type','tier','cost','ratio','quality','duration','priority','imageInput','imageSpecs','videoSpecs','videoDefaults')) {
                    if ($model.ContainsKey($field) -and $null -ne $model[$field]) { $body[$field]=$model[$field] }
                }
                $revision=Invoke-TesterAdmin '/model-revisions' $body
            }
            [void]$usedRevisions.Add([string]$revision.id)
            if ($desiredStatus -eq 'PUBLISHED' -and $revision.status -ne 'PUBLISHED') {
                $null=Invoke-TesterAdmin "/model-revisions/$($revision.id)/publish" @{reason='复用交付包中已核准的测试模型'} -RequestSession $publisherSession
            } elseif ($desiredStatus -eq 'SUSPENDED' -and $revision.status -ne 'SUSPENDED') {
                $null=Invoke-TesterAdmin "/model-revisions/$($revision.id)/suspend" @{reason='保留交付包中的暂停状态'}
            }
        }
        if ($provider.enabled -ne $enabled) {
            $settings.enabled=$enabled
            $settings.version=$provider.version
            $null=Invoke-TesterAdmin "/ai/providers/$($provider.id)/update" $settings
        }
    }

    $phase='restoring voice providers and pricing'
    Restore-TesterVoiceConfig $payload.voice

    $phase='granting the one-time test credits'
    $wallet=@{email=$accounts.user.email;credits=20;reason='MerchVibe 测试交付包初始测试积分'}
    if ($accountPlan) { $wallet.plan=$accountPlan }
    $null=Invoke-TesterAdmin '/wallet-adjustments' $wallet $state.walletGrantKey
    if ($accounts.free) {
        if (-not $state.freeWalletGrantKey) {
            $state.freeWalletGrantKey=[guid]::NewGuid().ToString()
            Save-TesterJson $state $stateFile
        }
        $freeWallet=@{email=$accounts.free.email;credits=20;reason='MerchVibe 测试交付包初始测试积分'}
        $null=Invoke-TesterAdmin '/wallet-adjustments' $freeWallet $state.freeWalletGrantKey
    }
    $state.walletGranted=$true
    Save-TesterJson $state $stateFile
    Write-TesterAccountGuide $accounts $runtime
    Save-TesterJson @{version=1;packageSha256=$packageHash;ownerId=$runtime.ownerId;importedAt=[DateTime]::UtcNow.ToString('o')} $completedFile
    Write-Host 'Tester initialization completed. No media generation was submitted.'
    Write-Host 'Test account details: .private/local/测试账号.md'
    if (-not $plainConfig) { Write-Host 'Use the independent publisher to review model drafts before generating content.' }
    try { $null=Invoke-TesterAdmin '/auth/logout' @{} } catch { }
    $session=$null
    Open-TesterPages $runtime
} catch {
    # Do not forward HTTP exception bodies, decrypted objects, passwords or provider credentials.
    $httpNote=if ($null -ne $script:TesterLastHttpStatus) { " (local HTTP $script:TesterLastHttpStatus)" } else { '' }
    throw "Tester initialization failed while $phase$httpNote. Existing passwords were preserved; rerun to resume, or inspect the local application logs."
} finally {
    if ($publisherSession -and $adminBase) { try { $null=Invoke-TesterAdmin '/auth/logout' @{} -RequestSession $publisherSession } catch { } }
    if ($session -and $adminBase) { try { $null=Invoke-TesterAdmin '/auth/logout' @{} } catch { } }
    foreach ($entry in $savedEnvironment.GetEnumerator()) { [Environment]::SetEnvironmentVariable($entry.Key,$entry.Value,'Process') }
    $payload=$null
    $accounts=$null
    $session=$null
    if ($locked) { $importMutex.ReleaseMutex() }
    $importMutex.Dispose()
}
