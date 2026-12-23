#Requires -Version 5.1
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('warehouse','fieldofficers','security')][string]$App,
    [Parameter(Mandatory)][ValidateRange(1,2100000000)][int]$Code,
    [Parameter(Mandatory)][ValidatePattern('^[a-zA-Z0-9_.@-]+$')][string]$UserName,
    [switch]$StageOnly
)
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
$pkg='org.ffp.mobile.'+$App.ToLowerInvariant()
$folder=Join-Path $root "artifacts\releases\$pkg\$Code"
$apk=@(Get-ChildItem -LiteralPath $folder -Filter "$Code-*.apk")
if ($apk.Count -ne 1 -or $apk[0].Name -cne "$Code-$((Get-FileHash $apk[0].FullName).Hash.ToLowerInvariant()).apk") { throw 'Invalid local release' }
$remote='ffpmobile-updates-incoming/'+[guid]::NewGuid().ToString('N')
$options=@('-o','StrictHostKeyChecking=yes','-o','BatchMode=yes','-o','ConnectTimeout=12')
function Invoke-KratosUpdate([string]$command) {
    & ssh @options -l $UserName kratos $command
    if ($LASTEXITCODE) { throw 'Kratos release command failed' }
}
Invoke-KratosUpdate "umask 077; mkdir -p $remote"
function Send-Artifact([string]$path,[string]$name) {
    & scp @options -o "User=$UserName" $path "kratos:$remote/$name"
    if ($LASTEXITCODE) {throw 'Artifact transfer failed'}
}
Send-Artifact $apk[0].FullName $apk[0].Name
Send-Artifact (Join-Path $folder 'latest.signed') 'latest.signed'
Send-Artifact (Join-Path $env:LOCALAPPDATA "FFPMobile\Signing\$pkg.p12.cer") 'signer.cer'
Send-Artifact (Join-Path $root 'deploy\updates\publish.py') 'publish.py'
Invoke-KratosUpdate "python3 -I $remote/publish.py $remote --check $pkg $Code"
Write-Host "Private stage: $remote"
if (!$StageOnly) { Invoke-KratosUpdate "python3 -I $remote/publish.py $remote" }
