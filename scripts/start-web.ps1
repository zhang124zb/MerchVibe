param(
    [ValidateSet('web','admin')]
    [string]$App = 'web',
    [switch]$Built
)

. (Join-Path $PSScriptRoot 'common.ps1')
Assert-Node
$command = if ($Built) { 'preview' } else { 'dev' }
& npm.cmd --prefix (Join-Path $script:RepositoryRoot "frontend/$App") run $command
if ($LASTEXITCODE -ne 0) { throw "Frontend process exited with code $LASTEXITCODE." }
