#Requires -Version 5.1
[CmdletBinding()]
param(
    [string]$PrivateConfig = $env:FFPMOBILE_CONFIG_FILE,
    [string]$DeviceSerial,
    [switch]$SkipBuild
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$runtime = Join-Path $root 'artifacts/inventory'
New-Item -ItemType Directory -Force $runtime | Out-Null
if ($PrivateConfig) {
    $env:FFPMOBILE_CONFIG_FILE = (Resolve-Path -LiteralPath $PrivateConfig).Path
}
$env:ASPNETCORE_ENVIRONMENT = 'Development'
$env:Security__Mock__Enabled = 'false'
$env:Development__EnableDirectoryCheck = 'false'
if (!$PrivateConfig) {
    $env:Security__SqlitePath = Join-Path $runtime 'accounts.db'
    $env:Devices__SqlitePath = Join-Path $runtime 'devices.db'
}
if ($DeviceSerial) {
    if ($DeviceSerial -notmatch '^emulator-\d+$') { throw 'Select a development emulator.' }
    $adb = Join-Path $env:LOCALAPPDATA 'Android/Sdk/platform-tools/adb.exe'
    $cert = Join-Path $root 'android/core-auth/build/mock-tls-assets/warehouse-mock.cer'
    New-Item -ItemType Directory -Force (Split-Path $cert -Parent) | Out-Null
    dotnet dev-certs https --check --trust
    if ($LASTEXITCODE) { throw 'A trusted localhost development certificate is required.' }
    dotnet dev-certs https --export-path $cert --format PEM
    if ($LASTEXITCODE) { throw 'Unable to export the public certificate.' }
    & $adb -s $DeviceSerial reverse tcp:7241 tcp:7245
    if ($LASTEXITCODE) { throw 'Emulator reverse failed.' }
}
Push-Location (Join-Path $root 'services/FFPMobile.Api')
try {
    if (!$SkipBuild) {
        dotnet build --configuration Debug
        if ($LASTEXITCODE) { throw 'API build failed.' }
    }
    dotnet ./bin/Debug/net11.0/FFPMobile.Api.dll --urls https://localhost:7245
    if ($LASTEXITCODE) { throw 'Bridge failed.' }
} finally { Pop-Location }
