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
if (!$OutputDirectory) { $OutputDirectory = Join-Path $PSScriptRoot '..\artifacts\option-d' }
New-Item -ItemType Directory -Force -Path $OutputDirectory | Out-Null

function Invoke-Device {
    & $Adb -s $DeviceSerial @args
    if ($LASTEXITCODE) { throw "ADB failed for $DeviceSerial." }
}

function Read-Login {
    Invoke-Device shell uiautomator dump /data/local/tmp/option-d.xml | Out-Null
    [xml]$screen = Invoke-Device shell cat /data/local/tmp/option-d.xml
    return $screen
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
foreach ($app in $apps) {
    $package = "org.ffp.mobile.$($app.package)"
    # Enter through the existing mock launcher, then select the standard AD form.
    Invoke-Device shell am start -S -W -n "$package/.MainActivity" --ez mockDemo true | Out-Null
    $screen = Read-Login
    Select-LoginAction $screen "//node[@content-desc='Sign-in options']"
    $menu = Read-Login
    Select-LoginAction $menu "//node[@text='Use Active Directory']"
    $screen = Read-Login
    $labels = @($screen.SelectNodes('//node') | ForEach-Object { $_.GetAttribute('text') -replace '\s+', ' ' })
    foreach ($label in $app.title,'Username','Password','Sign In','Food For The Poor Jamaica') {
        if ($label -cnotin $labels) { throw "$package missing $label" }
    }
    if (!$screen.SelectSingleNode("//node[@package='$package' and @content-desc='$($app.art)']") -or
        !$screen.SelectSingleNode("//node[@content-desc='Show password']") -or
        !($labels -match '^v\d') -or !($labels -match '^(Online|Offline|Local network)$') -or
        ($labels -match 'Mock sign-in|Thinking Machines')) {
        throw "$package has unexpected branding, mode or connection state."
    }
    $fields = $screen.SelectNodes("//node[@class='android.widget.EditText']")
    if ($fields.Count -ne 2 -or @($fields | Where-Object { $_.GetAttribute('text') }).Count) {
        throw 'Capture requires two empty inputs.'
    }
    Invoke-Device shell screencap -p /data/local/tmp/option-d.png
    Invoke-Device pull /data/local/tmp/option-d.png (Join-Path $OutputDirectory "$($app.package).png")
    Write-Host "PASS $($app.title)"
}
