#Requires -Version 5.1
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('warehouse','fieldofficers','security')][string]$App,
    [Parameter(Mandatory)][ValidateLength(1,4000)][string]$Notes,
    [ValidateRange(1,2100000000)][int]$MinimumSupported=1,
    [switch]$SkipBuild
)
Set-StrictMode -Version Latest
$ErrorActionPreference='Stop'
Add-Type -AssemblyName System.Security
$root=Split-Path -Parent $PSScriptRoot
$android=Join-Path $root 'android'
$App=$App.ToLowerInvariant()
$module=@{warehouse='app-warehouse';fieldofficers='app-field-officers';security='app-security-post'}[$App]
$pkg="org.ffp.mobile.$App"
$env:JAVA_HOME="$env:ProgramFiles\Android\Android Studio\jbr"
if (!$env:ANDROID_HOME) { $env:ANDROID_HOME="$env:LOCALAPPDATA\Android\Sdk" }
$tools=Get-ChildItem "$env:ANDROID_HOME\build-tools" -Directory |
    Where-Object { $_.Name -match '^\d+\.\d+\.\d+$' } | Sort-Object {[version]$_.Name} -Descending | Select-Object -First 1
if (!$tools) { throw 'Install Android SDK build-tools.' }
$env:Path="$env:JAVA_HOME\bin;$($tools.FullName);$env:Path"
$signer=Join-Path $tools.FullName 'apksigner.bat'
$keys=Join-Path $env:LOCALAPPDATA 'FFPMobile\Signing'
$store=Join-Path $keys "$pkg.p12"
$secret=Join-Path $keys "$pkg.dpapi"
if (!$SkipBuild) {
    Push-Location $android
    try {
        & .\gradlew.bat (':'+$module+':assembleRelease') --max-workers=1 --console=plain
        if ($LASTEXITCODE) { throw 'Release build failed' }
    } finally { Pop-Location }
}
$dir=Join-Path $android "$module\build\outputs\apk\release"
$metadata=Get-Content -Raw (Join-Path $dir 'output-metadata.json') | ConvertFrom-Json
if ($metadata.applicationId -cne $pkg -or $metadata.variantName -ne 'release' -or @($metadata.elements).Count -ne 1) {throw 'Expected one universal release APK'}
$entry=$metadata.elements[0]
$code=[long]$entry.versionCode
if ($MinimumSupported -gt $code -or [string]::IsNullOrWhiteSpace($Notes)) {throw 'Invalid minimum version or release notes'}
$inputApk=Join-Path $dir $entry.outputFile
$dest=Join-Path $root "artifacts\releases\$pkg\$code"
if(Test-Path -LiteralPath $dest) {throw 'Version already packaged. Use a fresh version code.'}
$temp=Join-Path $root ('artifacts\release-build\'+[guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $temp -Force | Out-Null
$apk=Join-Path $temp 'release.apk'
$raw=[Security.Cryptography.ProtectedData]::Unprotect([IO.File]::ReadAllBytes($secret),[Text.Encoding]::UTF8.GetBytes($pkg),'CurrentUser')
try {
    $env:FFP_LOCAL_STORE_PASS=[Convert]::ToBase64String($raw)
    & $signer sign --ks $store --ks-key-alias release --ks-pass env:FFP_LOCAL_STORE_PASS --v4-signing-enabled false --out $apk $inputApk
    if ($LASTEXITCODE) {throw 'Signing failed'}
    $cert=[Security.Cryptography.X509Certificates.X509Certificate2]::new($store,$env:FFP_LOCAL_STORE_PASS,[Security.Cryptography.X509Certificates.X509KeyStorageFlags]::EphemeralKeySet)
} finally {
    Remove-Item Env:FFP_LOCAL_STORE_PASS -ErrorAction SilentlyContinue
    [Array]::Clear($raw,0,$raw.Length)
}
$info=& $signer verify --verbose --print-certs $apk
$pin=(Get-FileHash "$store.cer").Hash
if ($LASTEXITCODE -or !($info -match "certificate SHA-256 digest: $pin$")) {throw 'APK signer verification failed'}
$badging=& (Join-Path $tools.FullName 'aapt.exe') dump badging $apk
if ($LASTEXITCODE -or !($badging -match ("^package: name='"+[regex]::Escape($pkg)+"' versionCode='$code' versionName='"+[regex]::Escape($entry.versionName)+"'")) -or ($badging -match '^application-debuggable')) {throw 'Unexpected signed APK identity'}
$sdkLine=$badging | Where-Object {$_ -match '^sdkVersion:'} | Select-Object -First 1
if ($sdkLine -notmatch "^sdkVersion:'(\d+)'") {throw 'Cannot determine minimum SDK'}
$minSdk=[int]$Matches[1]
$sha=(Get-FileHash $apk).Hash.ToLowerInvariant()
$size=(Get-Item $apk).Length
if($size -gt 512MB) {throw 'APK exceeds client limit'}
$body=[ordered]@{schema=1;package=$pkg;versionCode=$code;versionName=$entry.versionName;minimumSupported=$MinimumSupported;minSdk=$minSdk;bytes=$size;sha256=$sha;notes=$Notes}
$payload=[Text.Encoding]::UTF8.GetBytes(($body | ConvertTo-Json -Compress))
$rsa=[Security.Cryptography.X509Certificates.RSACertificateExtensions]::GetRSAPrivateKey($cert)
try {
    $sig=$rsa.SignData($payload,[Security.Cryptography.HashAlgorithmName]::SHA256,[Security.Cryptography.RSASignaturePadding]::Pkcs1)
} finally { $rsa.Dispose(); $cert.Dispose() }
$envelope=[Convert]::ToBase64String($payload)+'.'+[Convert]::ToBase64String($sig)
if ($envelope.Length -gt 32768) {throw 'Release notes are too large'}
[IO.File]::WriteAllText((Join-Path $temp 'latest.signed'),$envelope,[Text.Encoding]::ASCII)
Rename-Item -LiteralPath $apk -NewName "$code-$sha.apk"
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $dest) | Out-Null
Move-Item -LiteralPath $temp -Destination $dest
Write-Host "Verified release $pkg $code in $dest"
