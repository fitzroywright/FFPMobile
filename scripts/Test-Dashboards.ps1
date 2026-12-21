#Requires -Version 5.1
# Exercise installed debug APKs with empty fields only. No sign-in requests are sent.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$DeviceSerial,
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$OutputDirectory
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
if ($DeviceSerial -notmatch '^emulator-\d+$') { throw 'Select a development emulator.' }
if (!$OutputDirectory) { $OutputDirectory = Join-Path $PSScriptRoot '..\artifacts\dashboard-check' }
New-Item -ItemType Directory -Force -Path $OutputDirectory | Out-Null

function Invoke-Device {
    & $Adb -s $DeviceSerial @args
    if ($LASTEXITCODE) { throw "ADB failed for $DeviceSerial." }
}

function Read-Login {
    foreach ($attempt in 1..5) {
        Start-Sleep -Milliseconds 800
        $file = "/data/local/tmp/dashboard-check-$attempt.xml"
        $dump = & $Adb -s $DeviceSerial shell uiautomator dump $file
        if ("$dump" -match 'dumped') {
            [xml]$screen = Invoke-Device shell cat $file
            return $screen
        }
    }
    throw "Could not inspect the current Android window."
}

function Select-LoginAction($screen, $selector) {
    $node = $screen.SelectSingleNode($selector)
    if (!$node -or $node.bounds -notmatch '^\[(\d+),(\d+)\]\[(\d+),(\d+)\]$') {
        throw "Missing action $selector"
    }
    $x = [int](([int]$Matches[1] + [int]$Matches[3]) / 2)
    $y = [int](([int]$Matches[2] + [int]$Matches[4]) / 2)
    Invoke-Device shell input tap $x $y
}

$apps = @(
    @{ package='warehouse'; title='Warehouse Operations'; art='Storage racks, pallets and a forklift' }
    @{ package='security'; title='Security Post'; art='Guardhouse with a gated entrance' }
    @{ package='fieldofficers'; title='Field Officer'; art='Field officer using a tablet outside a Jamaican home' }
)
$originalSize = (Invoke-Device shell wm size | Select-String 'Override size: (.+)')
$originalDensity = (Invoke-Device shell wm density | Select-String 'Override density: (.+)')
$sizeReset = if ($originalSize) { $originalSize.Matches[0].Groups[1].Value } else { 'reset' }
$densityReset = if ($originalDensity) { $originalDensity.Matches[0].Groups[1].Value } else { 'reset' }
try {
    Invoke-Device shell input keyevent KEYCODE_WAKEUP
    Invoke-Device shell wm dismiss-keyguard
    $sizes = @(
        @{name='standard'; size='1080x2400'; density='440'}
        @{name='small'; size='720x1280'; density='360'}
        @{name='large'; size='1440x3120'; density='520'}
        @{name='tablet'; size='reset'; density='reset'}
    )
    foreach ($device in $sizes) {
        $dir = Join-Path $OutputDirectory $device.name
        New-Item -ItemType Directory -Force -Path $dir | Out-Null
        Invoke-Device shell wm size $device.size
        Invoke-Device shell wm density $device.density
        Start-Sleep -Seconds 2
        $size = (Invoke-Device shell wm size | Select-Object -Last 1) -replace '^.*: ', ''
        $x = [int]([int]($size.Split('x')[0]) / 2)
        foreach ($app in $apps) {
            $package = "org.ffp.mobile.$($app.package)"
            # Enter through the existing mock launcher, then open the read-only dashboard.
            Invoke-Device shell am start -S -W -n "$package/.MainActivity" --ez mockDemo true --ez dashboardPreview true | Out-Null
            Start-Sleep -Seconds 2
            $screen = Read-Login
            if (!$screen.SelectSingleNode("//node[@text='$($app.title)']") -or
                !$screen.SelectSingleNode("//node[@content-desc='Profile']")) { throw "Missing $package dashboard on $($device.name)" }
            Invoke-Device shell screencap -p /data/local/tmp/dashboard.png
            Invoke-Device pull /data/local/tmp/dashboard.png (Join-Path $dir "$($app.package).png")
            Write-Host "PASS $($app.title) $($device.name)"
            if (!$screen.SelectSingleNode("//node[@text='Food For The Poor']")) {
                $size = (Invoke-Device shell wm size | Select-Object -Last 1) -replace '^.*: ', ''
                $height = [int]($size.Split('x')[1])
                Invoke-Device shell input swipe $x ([int]($height * .82)) $x ([int]($height * .15)) 400
                Start-Sleep -Milliseconds 700
                $screen = Read-Login
                Invoke-Device shell screencap -p /data/local/tmp/dashboard.png
                Invoke-Device pull /data/local/tmp/dashboard.png (Join-Path $dir "$($app.package)-footer.png")
            }
            if (!$screen.SelectSingleNode("//node[@text='Food For The Poor']")) { throw "Missing branding in $package" }
            if ($app.package -eq 'warehouse' -and $device.name -eq 'standard') {
                if ($screen.SelectSingleNode("//node[@text='Repackaging']") -or
                    !$screen.SelectSingleNode("//node[@text='Goods Receival']")) { throw 'Incorrect Warehouse menu' }
                Select-LoginAction $screen "//node[@text='Inventory']"
                $inventory = Read-Login
                Invoke-Device shell screencap -p /data/local/tmp/dashboard.png
                Invoke-Device pull /data/local/tmp/dashboard.png (Join-Path $dir "inventory.png")
                if ($inventory.SelectSingleNode("//node[@text='Repackaging']")) { throw 'Unexpected Repackaging action' }
            }
        }
    }
} finally {
    Invoke-Device shell wm size $sizeReset
    Invoke-Device shell wm density $densityReset
}
