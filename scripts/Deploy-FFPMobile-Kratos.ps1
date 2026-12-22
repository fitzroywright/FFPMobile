#Requires -Version 5.1
[CmdletBinding()]
param(
    [ValidatePattern('^[A-Za-z0-9][A-Za-z0-9.-]*$')] [string]$HostName = 'kratos',
    [Parameter(Mandatory)] [ValidatePattern('^[A-Za-z0-9_.@-]+$')] [string]$UserName,
    [ValidatePattern('^[a-f0-9]{32}$')] [string]$RollbackRelease,
    [ValidatePattern('^[a-f0-9]{32}$')] [string]$ActivateRelease,
    [string]$IdentityFile,
    [string]$ProjectsRoot = 'D:\Projects',
    [switch]$StageOnly
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
if (($RollbackRelease -and $ActivateRelease) -or ($StageOnly -and ($RollbackRelease -or $ActivateRelease))) {
    throw 'Choose only one deployment mode.'
}
$sshOptions = @('-o','BatchMode=yes','-o','StrictHostKeyChecking=yes','-o','ConnectTimeout=10')
if ($IdentityFile) { $sshOptions += @('-i', $IdentityFile) }
function Invoke-Checked {
    param([string]$Tool, [string[]]$Arguments)
    & $Tool @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Tool exited with code $LASTEXITCODE." }
}
function Invoke-KratosCommand([string]$Command) {
    Invoke-Checked ssh ($sshOptions + @('-l',$UserName,$HostName,$Command))
}
$helper='/usr/local/sbin/aegis-deploy-ffpmobile'
if ($RollbackRelease) {
    Invoke-KratosCommand "sudo -n $helper rollback $RollbackRelease"
    return
}
$release = if ($ActivateRelease) { $ActivateRelease } else { [Guid]::NewGuid().ToString('N') }
$remote = "ffpmobile-staging/$release"
if (!$ActivateRelease) {
    $root = Split-Path -Parent $PSScriptRoot
    $artifacts = Join-Path $root "artifacts\deploy\$release"
    $output = Join-Path $artifacts 'app'
    $bundle = Join-Path $artifacts 'app.tar.gz'
    $common=@('-c','Release','-m:1','-p:UseSharedCompilation=false',
        "-p:CommonSecurityRoot=$ProjectsRoot\Common.Security","-p:CommonRoot=$ProjectsRoot\Common")
    Invoke-Checked dotnet (@('test',(Join-Path $root 'tests/FFPMobile.Api.Tests'))+$common)
    Invoke-Checked dotnet (@('publish',(Join-Path $root 'services/FFPMobile.Api'),'-r','linux-x64',
        '--self-contained','false','-o',$output)+$common)
    if (Get-ChildItem $output -Recurse -File | Where-Object { $_.Name -match 'private\.json$|\.(pfx|pem|key|db|sqlite)$' }) {
        throw 'Protected configuration or state found in publish output.'
    }
    Invoke-Checked tar @('-czf',$bundle,'-C',$output,'.')
    $hash=(Get-FileHash -Algorithm SHA256 $bundle).Hash.ToLowerInvariant()
    [IO.File]::WriteAllText("$bundle.sha256","$hash  app.tar.gz`n",[Text.Encoding]::ASCII)
    Invoke-KratosCommand "umask 077; mkdir -p ffpmobile-staging && mkdir $remote"
    Invoke-Checked scp ($sshOptions + @('-o',"User=$UserName",'-r',$bundle,"$bundle.sha256",
        (Join-Path $root 'deploy\kratos'),"${HostName}:$remote/"))
    Invoke-Checked scp ($sshOptions + @('-o',"User=$UserName",(Join-Path $root 'deploy\updates\updates.nginx'),"${HostName}:$remote/kratos/"))
    Invoke-KratosCommand "set -e; cd $remote; sha256sum -c app.tar.gz.sha256; for f in kratos/ffpmobile-bootstrap kratos/ffpmobile-probe kratos/aegis-deploy-ffpmobile; do bash -n `"`$f`"; done; dotnet --list-runtimes | grep '^Microsoft.AspNetCore.App 11\.'"
    Write-Host "Staged $release under ~/$remote"
    if ($StageOnly) { return }
}
Invoke-KratosCommand "set -e; cd $remote; sha256sum -c app.tar.gz.sha256; sudo -n $helper deploy $release < app.tar.gz"
Write-Host "Active release $release"
