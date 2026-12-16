param(
 [switch]$IncludeTestCredentials,
 [string]$PlainConfigFile,
 [string]$EmailConfigFile,
 [ValidatePattern('^\d+\.\d+(?:\.\d+)?$')][string]$ReleaseVersion,
 [string]$OutputDirectory,
 [string]$PortableRuntimeDirectory,
 [string]$BuildArtifactsDirectory
)

. (Join-Path $PSScriptRoot 'common.ps1')
. (Join-Path $PSScriptRoot 'desktop-common.ps1')
. (Join-Path $PSScriptRoot 'tester-credentials.ps1')
Assert-DesktopPowerShell
if($IncludeTestCredentials -and $PlainConfigFile){throw 'Choose one tester credential format.'}
if($EmailConfigFile -and -not $PlainConfigFile){throw 'Email configuration requires the explicit plaintext package mode.'}
$root=$script:RepositoryRoot
if(-not $BuildArtifactsDirectory){$BuildArtifactsDirectory=Join-Path $root 'artifacts'}
$buildSource=(Resolve-Path -LiteralPath $BuildArtifactsDirectory).Path
if(-not $buildSource.StartsWith($root+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase) -or
   -not (Test-Path -LiteralPath $buildSource -PathType Container) -or
   ((Get-Item -LiteralPath $buildSource).Attributes -band [IO.FileAttributes]::ReparsePoint)){
 throw 'Build artifacts must be in a directory inside this repository.'
}
$stamp=[TimeZoneInfo]::ConvertTimeBySystemTimeZoneId([DateTimeOffset]::UtcNow,'China Standard Time').ToString('yyyyMMdd-HHmmss')
$packageLabel=if($ReleaseVersion){"MerchVibe v$ReleaseVersion"}else{'MerchVibe'}
$name=$packageLabel.Replace(' ','-')+'-Tester-Windows-x64-'+$stamp
if(-not $OutputDirectory){$OutputDirectory=Join-Path $root 'artifacts/deliveries'}
$OutputDirectory=[IO.Path]::GetFullPath($OutputDirectory)
if(-not $OutputDirectory.StartsWith($root+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)){throw 'Output must be inside this repository.'}
$stageParent=Join-Path $root ('.work/delivery-stage-'+[guid]::NewGuid().ToString('N'))
$stage=Join-Path $stageParent $packageLabel
$zip=Join-Path $OutputDirectory ($name+'.zip')
$pendingZip=Join-Path $OutputDirectory ('.'+$name+'-'+[guid]::NewGuid().ToString('N')+'.partial')
$secrets=[Collections.Generic.List[string]]::new()
$providerCount=0
$credentialProtection='none'
$plainRelative='test-config/providers.json'
$plainBytes=$null
$emailPassword=$null
$emailVerificationKey=$null
$inlineFiles=[ordered]@{}
$password=$null
$passwordFile=$null
$payload=$null
$succeeded=$false
$portableFfmpeg=$false
$portableFfprobe=$false

function Copy-PackageFile([string]$Relative,[string]$Source=(Join-Path $root $Relative)){
 if(-not (Test-Path -LiteralPath $source -PathType Leaf)){throw "Missing package input: $Relative"}
 if((Get-Item -LiteralPath $source).Attributes -band [IO.FileAttributes]::ReparsePoint){throw "Package input must not be a link: $Relative"}
 $target=Join-Path $stage $Relative
 [IO.Directory]::CreateDirectory((Split-Path -Parent $target))|Out-Null
 [IO.File]::Copy($source,$target,$false)
}
function Copy-PackageTree([string]$Relative,[string]$Source=(Join-Path $root $Relative)){
 if(-not (Test-Path -LiteralPath $source -PathType Container) -or ((Get-Item -LiteralPath $source).Attributes -band [IO.FileAttributes]::ReparsePoint)){
  throw "Missing or linked package input tree: $Relative"
 }
 foreach($item in Get-ChildItem -LiteralPath $source -Recurse -Force){
  $part=Join-Path $Relative ([IO.Path]::GetRelativePath($source,$item.FullName))
  $segments=$part -split '[\\/]'
  if(@($segments|Where-Object {$_ -in @('.git','.private','.vite-temp','.cache','.work','__pycache__')}).Count){continue}
  if($part -match '^backend[\\/]target([\\/]|$)|^frontend[\\/](web|admin)[\\/]dist([\\/]|$)'){continue}
  if($item.Attributes -band [IO.FileAttributes]::ReparsePoint){throw "Package tree contains a link: $part"}
  if($item.PSIsContainer){continue}
  if($item.Name -like '.env*' -and $item.Name -ne '.env.example'){continue}
  if($item.Extension -in @('.log','.pid','.key','.pem','.pfx','.p12','.tmp','.pyc')){continue}
  Copy-PackageFile $part $item.FullName
 }
}
function Add-ManifestEntry($Entries,[string]$Relative,[long]$Length,[string]$Hash){
 $Entries.Add([ordered]@{path=$Relative;bytes=$Length;sha256=$Hash.ToLowerInvariant()})
}
function Remove-StaleAppChunks([string]$App){
 # Keep the current HTML entry and its transitive JS/CSS chunks, not historical
 # hashes left beside a live deployment. Static media and public assets remain.
 $appRoot=Join-Path $stage "artifacts/$App"
 $assetRoot=Join-Path $appRoot 'assets'
 $chunks=@(Get-ChildItem -LiteralPath $assetRoot -File -Recurse | Where-Object { $_.Name -match '-[A-Za-z0-9_-]{6,}\.(js|css)$' })
 if(-not $chunks.Count){return}
 $pending=[Collections.Generic.Queue[string]]::new()
 $pending.Enqueue((Join-Path $appRoot 'index.html'))
 $retained=[Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
 while($pending.Count){
  $content=[IO.File]::ReadAllText($pending.Dequeue())
  foreach($chunk in $chunks){
   if(-not $retained.Contains($chunk.FullName) -and $content.Contains($chunk.Name,[StringComparison]::Ordinal)){
    $retained.Add($chunk.FullName)|Out-Null
    $pending.Enqueue($chunk.FullName)
   }
  }
 }
 if(-not $retained.Count){throw "Compiled $App entry did not reference a packaged application chunk."}
 $allowed=[IO.Path]::GetFullPath($assetRoot)+[IO.Path]::DirectorySeparatorChar
 foreach($chunk in $chunks){
  if($retained.Contains($chunk.FullName)){continue}
  $resolved=[IO.Path]::GetFullPath($chunk.FullName)
  if(-not $resolved.StartsWith($allowed,[StringComparison]::OrdinalIgnoreCase) -or ($chunk.Attributes -band [IO.FileAttributes]::ReparsePoint)){
   throw 'Refusing to remove a chunk outside the package staging assets.'
  }
  Remove-Item -LiteralPath $resolved
 }
}
function Assert-NoEmbeddedSecrets([IO.FileInfo]$File,[string]$Relative,[string[]]$Needles){
 if(-not $Needles.Count){return}
 $longest=($Needles | ForEach-Object Length | Measure-Object -Maximum).Maximum
 $buffer=[char[]]::new(65536)
 $tail=''
 $reader=[IO.StreamReader]::new($File.FullName,[Text.Encoding]::Latin1,$false)
 try{
  while(($read=$reader.Read($buffer,0,$buffer.Length)) -gt 0){
   $text=$tail+[string]::new($buffer,0,$read)
   foreach($needle in $Needles){
    if($text.Contains($needle,[StringComparison]::Ordinal)){throw "Cleartext credential detected in package input: $Relative"}
   }
   $tail=$text.Substring([Math]::Max(0,$text.Length-$longest+1))
  }
 }finally{$reader.Dispose()}
}
try{
 [IO.Directory]::CreateDirectory($stage)|Out-Null
 [IO.Directory]::CreateDirectory($OutputDirectory)|Out-Null
 foreach($file in @('README.md','.gitignore','.gitattributes','.env.example','Start.bat','Stop.bat','Client.bat','Admin.bat','ConfigureDeepSeek.bat')){Copy-PackageFile $file}
 foreach($directory in @('backend','frontend/web','frontend/admin','scripts','deploy/release','tests','docs')){Copy-PackageTree $directory}
 foreach($component in @('backend','web','admin')){Copy-PackageTree "artifacts/$component" (Join-Path $buildSource $component)}
 foreach($app in @('web','admin')){Remove-StaleAppChunks $app}
 Copy-PackageFile 'artifacts/build-info.json' (Join-Path $buildSource 'build-info.json')
 foreach($app in @('web','admin')) {
  foreach($required in @('node_modules/vite/bin/vite.js','node_modules/vite/dist/node/index.js','node_modules/@vitejs/plugin-vue/dist/index.mjs')) {
   if(-not (Test-Path -LiteralPath (Join-Path $stage "frontend/$app/$required") -PathType Leaf)){throw "Missing packaged runtime dependency: $app/$required"}
  }
 }
 $pg='.work/tools/postgres-17.11/postgres.zip'
 if((Get-FileHash -LiteralPath (Join-Path $root $pg) -Algorithm SHA256).Hash -ne '98040FAE18DD9633FF95932125B0CECF0A45A1A9312E216E2A33AD03A31D4251'){throw 'PostgreSQL cache does not match the pinned distribution.'}
 Copy-PackageFile $pg
 if($PortableRuntimeDirectory){
  $runtimeSource=(Resolve-Path -LiteralPath $PortableRuntimeDirectory).Path
  foreach($required in 'java/bin/java.exe','java/bin/javac.exe','java/bin/jar.exe','java/LICENSE','node/node.exe','node/LICENSE','pwsh/pwsh.exe','pwsh/LICENSE.txt','pwsh/ThirdPartyNotices.txt'){
   if(-not (Test-Path -LiteralPath (Join-Path $runtimeSource $required) -PathType Leaf)){throw "Missing bundled runtime file: $required"}
  }
  $components=@('java','node','pwsh')
  $portableFfmpeg=Test-Path -LiteralPath (Join-Path $runtimeSource 'ffmpeg/bin/ffmpeg.exe') -PathType Leaf
  $portableFfprobe=Test-Path -LiteralPath (Join-Path $runtimeSource 'ffmpeg/bin/ffprobe.exe') -PathType Leaf
  if(-not $portableFfmpeg -or -not $portableFfprobe){throw 'The ready-to-run package requires full FFmpeg and ffprobe for video selection, editing and composition.'}
  $encoders=(& (Join-Path $runtimeSource 'ffmpeg/bin/ffmpeg.exe') -hide_banner -encoders 2>&1 | Out-String)
  if($LASTEXITCODE -ne 0 -or $encoders -notmatch '\blibx264\b' -or $encoders -notmatch '\baac\b'){
   throw 'Bundled FFmpeg must support libx264 and AAC encoding.'
  }
  if($portableFfmpeg){$components+='ffmpeg'}
  foreach($component in $components){
   $source=Join-Path $runtimeSource $component
   if((Get-Item -LiteralPath $source).Attributes -band [IO.FileAttributes]::ReparsePoint){throw "Bundled runtime cannot be a link: $component"}
   foreach($item in Get-ChildItem -LiteralPath $source -Recurse -Force){
    if($item.Attributes -band [IO.FileAttributes]::ReparsePoint){throw "Bundled runtime contains a link: $component"}
    if($item.PSIsContainer){continue}
    $relative=[IO.Path]::GetRelativePath($runtimeSource,$item.FullName)
    $target=Join-Path $stage ('runtime/'+$relative)
    [IO.Directory]::CreateDirectory((Split-Path -Parent $target))|Out-Null
    [IO.File]::Copy($item.FullName,$target,$false)
   }
  }
 }
 [IO.File]::Copy((Join-Path $root 'docs/测试员交付说明.md'),(Join-Path $stage '测试员必读.md'))
 $build=Get-Content -LiteralPath (Join-Path $stage 'artifacts/build-info.json') -Raw|ConvertFrom-Json -AsHashtable
 if((Get-FileHash -LiteralPath (Join-Path $stage 'artifacts/backend/studio-backend.jar')).Hash -ne $build.backendSha256){throw 'Backend JAR does not match build metadata.'}
 if($PortableRuntimeDirectory){
  $build.javaHome='runtime/java'
  [IO.File]::WriteAllText((Join-Path $stage 'artifacts/build-info.json'),($build|ConvertTo-Json),[Text.UTF8Encoding]::new($false))
 }
 if($PlainConfigFile){
  $plainFile=Get-Item -LiteralPath $PlainConfigFile
  if($plainFile.PSIsContainer -or ($plainFile.Attributes -band [IO.FileAttributes]::ReparsePoint) -or
      $plainFile.Length -lt 2 -or $plainFile.Length -gt 8388608){throw 'Invalid plaintext tester configuration input.'}
  $plainBytes=[IO.File]::ReadAllBytes($plainFile.FullName)
  try{$payload=[Text.Encoding]::UTF8.GetString($plainBytes).TrimStart([char]0xFEFF)|ConvertFrom-Json -AsHashtable}
  catch{throw 'Plaintext tester configuration is not valid JSON.'}
  if($payload.version -notin @(2,3) -or $payload.providers -isnot [array] -or -not $payload.providers.Count){
   throw 'Expected an exported tester configuration with version 2 or 3 and at least one provider.'
  }
  foreach($definition in @($payload.providers)+@($payload.voice.providers)){
   if($null -eq $definition){continue}
   if($definition.apiKey -eq $null){continue}
   if($definition.apiKey -isnot [string] -or $definition.apiKey -cnotmatch '^[!-~]{8,8191}$'){
    throw 'Invalid test API credential format.'
   }
   $secrets.Add($definition.apiKey)
  }
  $providerCount=$payload.providers.Count
  $credentialProtection='plaintext'
  $inlineFiles[$plainRelative]=$plainBytes
  $payload=$null
 }elseif($IncludeTestCredentials){
  $token=Read-DesktopCredential (Join-Path $root '.private/token-plan.credential')
  $deepseek=Read-DesktopCredential (Join-Path $root '.private/deepseek.credential')
  foreach($value in @($token,$deepseek)){if($value -notmatch '^[!-~]{8,8191}$'){throw 'Invalid test API credential.'};$secrets.Add($value)}
  $payload=@{version=1;createdAt=[DateTime]::UtcNow.ToString('o');providers=@(
   @{name='千问 Token Plan（交付测试）';apiMode='TOKEN_PLAN';baseUrl='https://token-plan.maas.qianwenaiapi.com';chatPath='/compatible-mode/v1/chat/completions';modelsPath='/compatible-mode/v1/models';apiKey=$token;models=@(
    @{name='测试生成图片ai';providerModel='qwen-image-3.0-pro';type='IMAGE';tier='BASIC';cost=1;ratio='1:1';quality='1K'},
    @{name='测试生成视频ai';providerModel='wan3.0-video';type='VIDEO';tier='BASIC';cost=1;ratio='16:9';quality='480P';duration=4})},
   @{name='DeepSeek（交付测试提示词）';apiMode='OPENAI_COMPATIBLE';baseUrl='https://api.deepseek.com';chatPath='/chat/completions';modelsPath='/models';apiKey=$deepseek;models=@(
    @{name='测试提示词优化ai';providerModel='deepseek-flash';type='PROMPT';tier='BASIC';cost=0;ratio='1:1';quality='TEXT';priority=100})}
  )}
  $passwordText=[Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(18)).Replace('+','-').Replace('/','_')
  $password=ConvertTo-SecureString $passwordText -AsPlainText -Force
  $passwordDirectory=Join-Path $root '.private/deliveries'
  [IO.Directory]::CreateDirectory($passwordDirectory)|Out-Null
  $passwordFile=Join-Path $passwordDirectory ($name+'-解锁密码.txt')
  [IO.File]::WriteAllText($passwordFile,$passwordText+"`r`n",[Text.UTF8Encoding]::new($false))
  Save-TesterProviderConfig -Payload $payload -Path (Join-Path $stage 'test-config/providers.enc.json') -Password $password
  $verified=Read-TesterProviderConfig -Path (Join-Path $stage 'test-config/providers.enc.json') -Password $password
  if($verified.providers.Count -ne 2 -or $verified.providers[0].apiKey -ne $token -or $verified.providers[1].apiKey -ne $deepseek){throw 'Encrypted test credentials did not round-trip.'}
  $providerCount=$payload.providers.Count
  $credentialProtection='AES-256-GCM / PBKDF2-SHA256, separate unlock password'
  $verified=$null;$token=$null;$deepseek=$null;$payload=$null
 }
 if($EmailConfigFile){
  $emailFile=Get-Item -LiteralPath $EmailConfigFile
  if($emailFile.PSIsContainer -or ($emailFile.Attributes -band [IO.FileAttributes]::ReparsePoint) -or $emailFile.Length -gt 64KB){
   throw 'Invalid email configuration input.'
  }
  $mail=Read-StudioEnvironment $emailFile.FullName
  try{
   $port=0
   if($mail['STUDIO_MAIL_HOST'] -cnotmatch '^[a-zA-Z0-9][a-zA-Z0-9.\-]{0,252}$' -or
      -not [int]::TryParse($mail['STUDIO_MAIL_PORT'],[ref]$port) -or $port -lt 0 -or $port -gt 65535 -or
      $mail['STUDIO_MAIL_SECURITY'] -notin @('STARTTLS','SMTPS') -or
      ($mail['STUDIO_REGISTRATION_ENABLED'] -notin @('true','false') -and $mail['STUDIO_REGISTRATION_ENABLED']) -or
      ($mail['STUDIO_PASSWORD_RESET_ENABLED'] -notin @('true','false') -and $mail['STUDIO_PASSWORD_RESET_ENABLED']) -or
      [string]::IsNullOrWhiteSpace($mail['STUDIO_MAIL_FROM']) -or [string]::IsNullOrWhiteSpace($mail['STUDIO_MAIL_USERNAME']) -or
      [string]::IsNullOrWhiteSpace($mail['STUDIO_MAIL_PASSWORD'])){throw 'The email configuration is incomplete or invalid.'}
   $emailPassword=$mail['STUDIO_MAIL_PASSWORD']
   $emailVerificationKey=$mail['STUDIO_EMAIL_VERIFICATION_KEY']
   $newVerificationKey=[Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
   $emailLines=@('# MerchVibe tester registration email configuration',"STUDIO_EMAIL_VERIFICATION_KEY=$newVerificationKey")
   foreach($key in @('STUDIO_REGISTRATION_ENABLED','STUDIO_PASSWORD_RESET_ENABLED','STUDIO_MAIL_HOST','STUDIO_MAIL_PORT',
        'STUDIO_MAIL_SECURITY','STUDIO_MAIL_FROM','STUDIO_MAIL_USERNAME','STUDIO_MAIL_PASSWORD',
        'STUDIO_PROVIDER_ALLOWED_HOSTS','STUDIO_PROVIDER_DOWNLOAD_HOSTS','STUDIO_ARK_DOWNLOAD_HOSTS','STUDIO_TOKEN_PLAN_DOWNLOAD_HOSTS',
        'STUDIO_QWEN_METERED_DOWNLOAD_HOSTS','STUDIO_MINIMAX_DOWNLOAD_HOSTS','STUDIO_KLING_DOWNLOAD_HOSTS',
        'STUDIO_ZHIPU_DOWNLOAD_HOSTS','STUDIO_TOKENDANCE_DOWNLOAD_HOSTS','STUDIO_VOICE_DRAFT_MODEL',
        'STUDIO_AUDIO_SPEECH_PROVIDER','STUDIO_COSYVOICE_WORKSPACE_ID','STUDIO_COSYVOICE_API_KEY',
        'STUDIO_COMMERCE_CAPTIONS_POINTS','STUDIO_COMMERCE_ADVANCED_STYLE_POINTS',
        'STUDIO_COMMERCE_LOGO_POINTS','STUDIO_COMMERCE_MUSIC_POINTS')){
    if($mail.ContainsKey($key)){$emailLines+="$key=$($mail[$key])"}
   }
   if($mail['STUDIO_COSYVOICE_API_KEY']){$secrets.Add($mail['STUDIO_COSYVOICE_API_KEY'])}
   $inlineFiles['.env.local']=[Text.Encoding]::UTF8.GetBytes(($emailLines -join "`r`n")+"`r`n")
  }finally{$mail.Clear();$emailLines=$null;$newVerificationKey=$null}
 }
 $manifest=[Collections.Generic.List[object]]::new()
 $scanNeedles=@($secrets)
 if($passwordText){$scanNeedles+=@($passwordText)}
 if($emailPassword){$scanNeedles+=@($emailPassword)}
 if($emailVerificationKey){$scanNeedles+=@($emailVerificationKey)}
 foreach($file in Get-ChildItem -LiteralPath $stage -File -Recurse -Force){
  $relative=[IO.Path]::GetRelativePath($stage,$file.FullName).Replace('\','/')
  if($relative -match '(^|/)([.]private|[.]git)(/|$)'){throw 'Private state must not enter the ZIP.'}
  if($relative.StartsWith('.work/') -and $relative -ne '.work/tools/postgres-17.11/postgres.zip'){throw 'Unexpected local workspace file in the ZIP.'}
  if($inlineFiles.Contains($relative)){throw 'Plaintext tester configuration must come from the explicit package input.'}
  Assert-NoEmbeddedSecrets $file $relative $scanNeedles
  Add-ManifestEntry $manifest $relative $file.Length (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash
 }
 foreach($config in $inlineFiles.GetEnumerator()){
  Add-ManifestEntry $manifest $config.Key $config.Value.Length ([Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($config.Value)))
 }
 $metadata=[ordered]@{name=$packageLabel;releaseVersion=$ReleaseVersion;type='Windows-x64-internal-test';createdAt=[DateTime]::UtcNow.ToString('o');credentialsIncluded=($secrets.Count -gt 0);credentialProtection=$credentialProtection;emailConfigIncluded=[bool]$EmailConfigFile;privateStateIncluded=$false;demoDataIncluded=$false;portableRuntimeIncluded=[bool]$PortableRuntimeDirectory;portableFfmpegIncluded=$portableFfmpeg;portableFfprobeIncluded=$portableFfprobe;files=$manifest}
 [IO.File]::WriteAllText((Join-Path $stage 'package-manifest.json'),($metadata|ConvertTo-Json -Depth 6),[Text.UTF8Encoding]::new($false))
 [IO.Compression.ZipFile]::CreateFromDirectory($stage,$pendingZip,[IO.Compression.CompressionLevel]::Optimal,$true)
 if($inlineFiles.Count){
  # Write the clear input directly into the archive without a second plaintext staging file.
  $archive=[IO.Compression.ZipFile]::Open($pendingZip,[IO.Compression.ZipArchiveMode]::Update)
  try{
   foreach($config in $inlineFiles.GetEnumerator()){
    $entry=$archive.CreateEntry("$packageLabel/$($config.Key)",[IO.Compression.CompressionLevel]::Optimal)
    $stream=$entry.Open()
    try{$stream.Write($config.Value,0,$config.Value.Length)}finally{$stream.Dispose()}
   }
  }finally{$archive.Dispose()}
 }
 $archive=[IO.Compression.ZipFile]::OpenRead($pendingZip)
 try{
  foreach($entry in $archive.Entries){if($entry.FullName -match '(^|/)([.]private|[.]git)(/|$)'){throw 'Archive contains forbidden private state.'}}
  foreach($file in $manifest){
   $archived=$archive.GetEntry("$packageLabel/"+$file.path)
   if(-not $archived -or $archived.Length -ne $file.bytes){throw "Archive did not retain package input: $($file.path)"}
   if($inlineFiles.Contains($file.path)){
    $stream=$archived.Open()
    try{$actual=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($stream))}finally{$stream.Dispose()}
    if($actual -ne $file.sha256){throw 'Plaintext tester configuration did not round-trip.'}
   }
  }
  if(-not $archive.GetEntry("$packageLabel/package-manifest.json")){throw 'Package manifest is missing from the ZIP.'}
  $encryptedEntry=$archive.GetEntry("$packageLabel/test-config/providers.enc.json")
  if($IncludeTestCredentials -and -not $encryptedEntry){throw 'Test credential envelope is missing from the ZIP.'}
  if($plainBytes -and $encryptedEntry){throw 'Unexpected encrypted configuration in plaintext package.'}
 }finally{$archive.Dispose()}
 $hash=(Get-FileHash -LiteralPath $pendingZip -Algorithm SHA256).Hash.ToLowerInvariant()
 [IO.File]::Move($pendingZip,$zip,$false)
 [IO.File]::WriteAllText((Join-Path $OutputDirectory ($name+'.sha256.txt')),($hash+'  '+[IO.Path]::GetFileName($zip)+"`r`n"),[Text.UTF8Encoding]::new($false))
 $succeeded=$true
 [pscustomobject]@{ZipPath=$zip;Bytes=(Get-Item -LiteralPath $zip).Length;SHA256=$hash;Files=$manifest.Count+1;TestProviders=$providerCount;CredentialCount=$secrets.Count;CredentialProtection=$credentialProtection;UnlockPasswordFile=$passwordFile}
}finally{
 $payload=$null;$verified=$null;$token=$null;$deepseek=$null;$passwordText=$null
 foreach($bytes in $inlineFiles.Values){[Array]::Clear($bytes,0,$bytes.Length)}
 if($plainBytes){[Array]::Clear($plainBytes,0,$plainBytes.Length);$plainBytes=$null}
 $inlineFiles.Clear()
 $emailPassword=$null;$emailVerificationKey=$null
 $scanNeedles=$null
 $secrets.Clear()
 if($password){$password.Dispose()}
 $allowed=[IO.Path]::GetFullPath((Join-Path $root '.work'))+[IO.Path]::DirectorySeparatorChar
 if((Test-Path -LiteralPath $stageParent) -and [IO.Path]::GetFullPath($stageParent).StartsWith($allowed,[StringComparison]::OrdinalIgnoreCase) -and -not ((Get-Item -LiteralPath $stageParent).Attributes -band [IO.FileAttributes]::ReparsePoint)){
  Remove-Item -LiteralPath $stageParent -Recurse -Force
 }
 if(-not $succeeded -and $passwordFile -and (Test-Path -LiteralPath $passwordFile)){Remove-Item -LiteralPath $passwordFile -Force}
 if(Test-Path -LiteralPath $pendingZip -PathType Leaf){Remove-Item -LiteralPath $pendingZip -Force}
}
