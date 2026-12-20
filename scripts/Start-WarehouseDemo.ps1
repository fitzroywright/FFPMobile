#Requires -Version 5.1
[CmdletBinding()]
param(
    [string]$DeviceSerial = $env:ANDROID_SERIAL,
    [string]$AndroidSdkDirectory,
    [string]$JavaSdkDirectory,
    [string]$CommonRoot,
    [string]$CommonSecurityRoot
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function Invoke-Checked([string]$Executable, [string[]]$CommandArguments) {
    & $Executable @CommandArguments
    if ($LASTEXITCODE -ne 0) {
        throw "$(Split-Path -Leaf $Executable) $($CommandArguments[0]) failed with exit code $LASTEXITCODE."
    }
}

function Find-ToolDirectory([string[]]$Candidates, [string]$File, [string]$Option) {
    foreach ($candidate in $Candidates) {
        if ($candidate -and (Test-Path -LiteralPath (Join-Path $candidate $File) -PathType Leaf)) {
            return (Resolve-Path -LiteralPath $candidate).Path
        }
    }
    throw "Cannot find $File. Specify -$Option."
}

function Export-DemoCertificate([string]$Dotnet, [string]$Destination) {
    & $Dotnet dev-certs https --check --trust | Out-Host
    if ($LASTEXITCODE -ne 0) {
        Invoke-Checked $Dotnet @('dev-certs', 'https', '--trust') | Out-Host
        Invoke-Checked $Dotnet @('dev-certs', 'https', '--check', '--trust') | Out-Host
    }
    $directory = Split-Path -Parent $Destination
    New-Item -ItemType Directory -Path $directory -Force | Out-Null
    $temporary = Join-Path (Split-Path -Parent $directory) ('.export-' + [guid]::NewGuid() + '.cer')
    try {
        Invoke-Checked $Dotnet @('dev-certs', 'https', '--export-path', $temporary, '--format', 'PEM') | Out-Host
        $pem = Get-Content -LiteralPath $temporary -Raw
        if ($pem -notmatch '\A-----BEGIN CERTIFICATE-----\s+([A-Za-z0-9+/=\s]+?)-----END CERTIFICATE-----\s*\z') {
            throw 'The export must contain exactly one public PEM certificate.'
        }
        $certificate = [Security.Cryptography.X509Certificates.X509Certificate2]::new([Convert]::FromBase64String($Matches[1]))
        if ($certificate.HasPrivateKey) { throw 'A public-only certificate is required.' }
        if (!(Test-Path -LiteralPath $Destination) -or (Get-Content -LiteralPath $Destination -Raw) -cne $pem) {
            Move-Item -LiteralPath $temporary -Destination $Destination -Force
        }
        return $certificate
    } finally {
        if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary }
    }
}

function Get-ManagedApi([string]$StatePath, [string]$Executable) {
    if (!(Test-Path -LiteralPath $StatePath)) { return }
    $state = Get-Content -LiteralPath $StatePath -Raw | ConvertFrom-Json
    $process = Get-Process -Id $state.processId -ErrorAction SilentlyContinue
    if ($process -and $process.Path -eq $Executable -and $process.StartTime.ToUniversalTime().Ticks -eq $state.started) {
        return $process
    }
}

function Start-MockApi([string]$Executable, [string]$RuntimeDirectory, [hashtable]$Configuration) {
    $previous = @{}
    # Keep deployment configuration from the caller out of the loopback demo process.
    $overrides = Get-ChildItem Env: | Where-Object Name -Match '^(ASPNETCORE_|DOTNET_|(Kestrel|Security|Devices|Ingress|FfpManager|CommonSecrets)(:|__)|FFPMOBILE_CONFIG_FILE$|URLS$|HTTP_PORTS$|HTTPS_PORTS$)'
    foreach ($name in @($overrides | ForEach-Object Name) + @($Configuration.Keys)) {
        $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
    }
    try {
        foreach ($name in $previous.Keys) { [Environment]::SetEnvironmentVariable($name, $null, 'Process') }
        foreach ($name in $Configuration.Keys) { [Environment]::SetEnvironmentVariable($name, $Configuration[$name], 'Process') }
        Start-Process -FilePath $Executable -WorkingDirectory (Split-Path -Parent $Executable) `
            -ArgumentList @('--urls', 'https://localhost:7241') -WindowStyle Hidden -PassThru `
            -RedirectStandardOutput (Join-Path $RuntimeDirectory 'api-out.log') `
            -RedirectStandardError (Join-Path $RuntimeDirectory 'api-err.log')
    } finally {
        foreach ($name in $previous.Keys) { [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process') }
    }
}

function Confirm-ApiCertificate($Certificate) {
    $client = [Net.Sockets.TcpClient]::new('localhost', 7241)
    try {
        $stream = $client.GetStream()
        $stream.ReadTimeout = 5000
        $stream.WriteTimeout = 5000
        $tls = [Net.Security.SslStream]::new($stream)
        try {
            $tls.AuthenticateAsClient('localhost')
            if ($tls.RemoteCertificate.GetCertHashString() -ne $Certificate.Thumbprint) {
                throw 'The API is serving a different certificate. Stop the managed demo API and rerun the script.'
            }
        } finally { $tls.Dispose() }
    } finally { $client.Dispose() }
}

function Confirm-ApkAsset([string]$Apk, [string]$CertificatePath) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = [IO.Compression.ZipFile]::OpenRead($Apk)
    try {
        $asset = $archive.GetEntry('assets/warehouse-mock.cer')
        if (!$asset) { throw 'The Warehouse debug APK is missing assets/warehouse-mock.cer.' }
        $reader = [IO.StreamReader]::new($asset.Open())
        try {
            if ($reader.ReadToEnd() -cne (Get-Content -LiteralPath $CertificatePath -Raw)) {
                throw 'The certificate in the Warehouse debug APK differs from the public certificate on disk.'
            }
        } finally { $reader.Dispose() }
    } finally { $archive.Dispose() }
}

$repo = Split-Path -Parent $PSScriptRoot
$android = Join-Path $repo 'android'
$dotnet = (Get-Command dotnet -CommandType Application).Source
if (!$AndroidSdkDirectory) {
    $AndroidSdkDirectory = Find-ToolDirectory @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, "$env:LOCALAPPDATA\Android\Sdk") `
        'platform-tools\adb.exe' 'AndroidSdkDirectory'
}
if (!$JavaSdkDirectory) {
    $JavaSdkDirectory = Find-ToolDirectory @($env:JAVA_HOME, "$env:ProgramFiles\Android\Android Studio\jbr") `
        'bin\java.exe' 'JavaSdkDirectory'
}
$adb = Join-Path (Resolve-Path -LiteralPath $AndroidSdkDirectory).Path 'platform-tools\adb.exe'
$java = (Resolve-Path -LiteralPath $JavaSdkDirectory).Path
$parent = Split-Path -Parent $repo
if (!$CommonRoot) { $CommonRoot = Join-Path $parent 'Common' }
if (!$CommonSecurityRoot) { $CommonSecurityRoot = Join-Path $parent 'Common.Security' }
$CommonRoot = Find-ToolDirectory @($CommonRoot) 'Common.Secrets\Common.Secrets.csproj' 'CommonRoot'
$CommonSecurityRoot = Find-ToolDirectory @($CommonSecurityRoot) 'Common.Security.csproj' 'CommonSecurityRoot'

$emulators = @(Invoke-Checked $adb @('devices') | ForEach-Object {
    if ($_ -match '^(emulator-\d+)\s+device\s*$') { $Matches[1] }
})
if (!$DeviceSerial -and $emulators.Count -eq 1) { $DeviceSerial = $emulators[0] }
if ($DeviceSerial -notin $emulators) {
    throw "Start an Android emulator and select it with -DeviceSerial. Online emulators: $($emulators -join ', ')"
}

$mutex = [Threading.Mutex]::new($false, 'Local\FFPMobile.WarehouseDemo.7241')
$ownsMutex = $false
try {
    try { $ownsMutex = $mutex.WaitOne(0) } catch [Threading.AbandonedMutexException] { $ownsMutex = $true }
    if (!$ownsMutex) { throw 'Another Warehouse demo setup is running.' }

    $certificatePath = Join-Path $android 'core-auth\build\mock-tls-assets\warehouse-mock.cer'
    $certificate = Export-DemoCertificate $dotnet $certificatePath
    $runtimeDirectory = Join-Path $repo 'artifacts\warehouse-demo'
    $output = Join-Path $runtimeDirectory 'api'
    $executable = Join-Path $output 'FFPMobile.Api.exe'
    $statePath = Join-Path $runtimeDirectory 'api-process.json'
    New-Item -ItemType Directory -Path $runtimeDirectory -Force | Out-Null
    $api = Get-ManagedApi $statePath $executable
    if ($api) {
        Write-Host "Reusing the Warehouse demo API (PID $($api.Id))."
    } else {
        $listeners = [Net.NetworkInformation.IPGlobalProperties]::GetIPGlobalProperties().GetActiveTcpListeners()
        if ($listeners | Where-Object Port -eq 7241) { throw 'Port 7241 is already in use by another process.' }
        $project = Join-Path $repo 'services\FFPMobile.Api\FFPMobile.Api.csproj'
        Invoke-Checked $dotnet @('build', $project, '--configuration', 'Debug', '--output', $output,
            "-p:CommonRoot=$CommonRoot", "-p:CommonSecurityRoot=$CommonSecurityRoot")
        $api = Start-MockApi $executable $runtimeDirectory @{
            ASPNETCORE_ENVIRONMENT = 'Development'
            Security__SqlitePath = (Join-Path $runtimeDirectory 'accounts.db')
            Devices__SqlitePath = (Join-Path $runtimeDirectory 'devices.db')
            Security__Mock__Enabled = 'true'
            Security__Mock__IsolationConfirmed = 'true'
            Security__Mock__Password = 'demo'
            Security__Mock__Identities__0__LoginName = 'warehouse-demo'
            Security__Mock__Identities__0__SubjectId = 'warehouse-demo'
            Security__Mock__Identities__0__DisplayName = 'Warehouse Demo'
        }
        @{ processId = $api.Id; started = $api.StartTime.ToUniversalTime().Ticks } |
            ConvertTo-Json | Set-Content -LiteralPath $statePath -Encoding Ascii
        Write-Host "Started the Warehouse demo API (PID $($api.Id))."
    }

    $deadline = [DateTime]::UtcNow.AddSeconds(45)
    do {
        $api.Refresh()
        if ($api.HasExited) { throw "FFPMobile API exited. Check api-out.log and api-err.log under $runtimeDirectory." }
        try {
            $health = Invoke-RestMethod 'https://localhost:7241/health' -TimeoutSec 3
            if ($health.status -eq 'alive') { break }
        } catch {
            if ([DateTime]::UtcNow -ge $deadline) { throw }
        }
        Start-Sleep -Seconds 1
    } while ([DateTime]::UtcNow -lt $deadline)
    $listeners = [Net.NetworkInformation.IPGlobalProperties]::GetIPGlobalProperties().GetActiveTcpListeners()
    if ($listeners | Where-Object { $_.Port -eq 7241 -and ![Net.IPAddress]::IsLoopback($_.Address) }) {
        throw 'Port 7241 has a non-loopback listener. The Warehouse demo must run on loopback only.'
    }
    Confirm-ApiCertificate $certificate
    $loginRequest = @{ userName = 'warehouse-demo'; password = 'demo'; application = 'warehouse-operations' } | ConvertTo-Json
    $demo = Invoke-RestMethod 'https://localhost:7241/api/auth/mock/login' -Method Post -ContentType 'application/json' `
        -Body $loginRequest -TimeoutSec 10
    if ($demo.displayName -ne 'Warehouse Demo' -or !$demo.authorizedModules -or $demo.PSObject.Properties['accessToken']) {
        throw 'The loopback API did not return the expected Warehouse demo session.'
    }

    Invoke-Checked $adb @('-s', $DeviceSerial, 'reverse', 'tcp:7241', 'tcp:7241')
    $forwarding = Invoke-Checked $adb @('-s', $DeviceSerial, 'reverse', '--list')
    if (!($forwarding -match '\btcp:7241\s+tcp:7241\s*$')) { throw "ADB reverse forwarding is missing on $DeviceSerial." }

    $oldJava = $env:JAVA_HOME
    $oldSdk = $env:ANDROID_HOME
    Push-Location $android
    try {
        $env:JAVA_HOME = $java
        $env:ANDROID_HOME = Split-Path -Parent (Split-Path -Parent $adb)
        Invoke-Checked '.\gradlew.bat' @(':app-warehouse:assembleDebug', '--console=plain')
    } finally {
        $env:JAVA_HOME = $oldJava
        $env:ANDROID_HOME = $oldSdk
        Pop-Location
    }
    $apk = Join-Path $android 'app-warehouse\build\outputs\apk\debug\app-warehouse-debug.apk'
    Confirm-ApkAsset $apk $certificatePath
    Invoke-Checked $adb @('-s', $DeviceSerial, 'install', '-r', $apk)
    $launch = Invoke-Checked $adb @('-s', $DeviceSerial, 'shell', 'am', 'start', '-S', '-W', '-n', 'org.ffp.mobile.warehouse/.MainActivity')
    $launch | Write-Output
    # A busy emulator can finish drawing after Activity Manager's own wait times out.
    $deadline = [DateTime]::UtcNow.AddSeconds(45)
    do {
        $windows = Invoke-Checked $adb @('-s', $DeviceSerial, 'shell', 'dumpsys', 'window')
        $foreground = $windows -match 'mCurrentFocus=.*org\.ffp\.mobile\.warehouse/'
        if ($foreground) { break }
        Start-Sleep -Seconds 2
    } while ([DateTime]::UtcNow -lt $deadline)
    if (!$foreground) { throw "Warehouse did not reach the foreground on $DeviceSerial." }
    Write-Host "Warehouse demo is ready on $DeviceSerial. Sign in as warehouse-demo with password demo."
} finally {
    if ($ownsMutex) { $mutex.ReleaseMutex() }
    $mutex.Dispose()
}
