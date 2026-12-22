#Requires -Version 5.1
[CmdletBinding()] param()
$ErrorActionPreference='Stop'
Set-StrictMode -Version Latest
Add-Type -AssemblyName System.Security
$java=Join-Path $env:ProgramFiles 'Android\Android Studio\jbr\bin\keytool.exe'
if (!(Test-Path -LiteralPath $java)) { throw 'Install the Android Studio JDK.' }
$root=Join-Path $env:LOCALAPPDATA 'FFPMobile\Signing'
if (!(Test-Path -LiteralPath $root)) { New-Item -ItemType Directory -Path $root | Out-Null }
if ((Get-Item -LiteralPath $root).Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Signing folder must be local.' }
$owner=[Security.Principal.WindowsIdentity]::GetCurrent().User
$acl=New-Object Security.AccessControl.DirectorySecurity
$acl.SetOwner($owner)
$acl.SetAccessRuleProtection($true,$false)
foreach ($sid in @($owner, [Security.Principal.SecurityIdentifier]::new('S-1-5-18'))) {
    $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new($sid,'FullControl','ContainerInherit,ObjectInherit','None','Allow'))
}
Set-Acl -LiteralPath $root -AclObject $acl
foreach ($name in 'warehouse','fieldofficers','security') {
    $package="org.ffp.mobile.$name"
    $store=Join-Path $root "$package.p12"
    $secret=Join-Path $root "$package.dpapi"
    if ((Test-Path $store) -or (Test-Path $secret)) {
        if (!(Test-Path $store) -or !(Test-Path $secret)) { throw "Incomplete signing identity for $package. Recover from backup." }
        Write-Host "Keeping existing identity for $package"
        continue
    }
    $bytes=New-Object byte[] 48
    $rng=[Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $rng.GetBytes($bytes)
        $sealed=[Security.Cryptography.ProtectedData]::Protect($bytes,[Text.Encoding]::UTF8.GetBytes($package),'CurrentUser')
        $file=[IO.File]::Open($secret,'CreateNew','Write','None')
        try { $file.Write($sealed,0,$sealed.Length) } finally { $file.Dispose() }
        $env:FFP_LOCAL_STORE_PASS=[Convert]::ToBase64String($bytes)
        & $java -genkeypair -alias release -keystore $store -storetype PKCS12 -keyalg RSA -keysize 4096 -validity 10950 -dname "CN=$package, O=Food For The Poor Jamaica, C=JM" -storepass:env FFP_LOCAL_STORE_PASS -noprompt
        if ($LASTEXITCODE) { throw "Key generation failed for $package" }
        & $java -exportcert -alias release -keystore $store -storepass:env FFP_LOCAL_STORE_PASS -file "$store.cer"
        if ($LASTEXITCODE) { throw 'Could not export public certificate.' }
        Write-Host "$package SHA-256 $((Get-FileHash "$store.cer").Hash)"
    } finally {
        Remove-Item Env:FFP_LOCAL_STORE_PASS -ErrorAction SilentlyContinue
        [Array]::Clear($bytes,0,$bytes.Length)
        $rng.Dispose()
    }
}