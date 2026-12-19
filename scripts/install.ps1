[CmdletBinding(SupportsShouldProcess)]
param([string]$Serial, [switch]$Launch, [switch]$PersonalAvatar)
$ErrorActionPreference = 'Stop'
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = Join-Path $sdk 'platform-tools\adb.exe'
$apk = Join-Path $PSScriptRoot '..\out\MuseDroid.apk'
if ($PersonalAvatar) { $apk = Join-Path $PSScriptRoot '..\out\MuseDroid-personal.apk' }
if (!(Test-Path -LiteralPath $adb)) { throw "ADB not found at $adb" }
if (!$Serial) {
    & $adb devices -l
    if ($LASTEXITCODE) { throw 'Failed to list ADB devices.' }
    Write-Host 'Specify -Serial to install on one device. No changes made.'
    return
}
if (!(Test-Path -LiteralPath $apk)) { throw "Build '$apk' first." }
function Read-DeviceProperty([string]$Property) {
    $value = & $adb -s $Serial shell getprop $Property
    if ($LASTEXITCODE -or !$value) { throw "Device unavailable or unauthorized ($Serial)" }
    return $value.Trim()
}
$model = Read-DeviceProperty 'ro.product.model'
$api = [int](Read-DeviceProperty 'ro.build.version.sdk')
$abis = (Read-DeviceProperty 'ro.product.cpu.abilist') -split ','
if ($api -lt 29 -or !($abis -contains 'arm64-v8a' -or $abis -contains 'x86_64')) {
    throw "Unsupported device ($model, API $api, $abis)"
}
if ($PSCmdlet.ShouldProcess("$Serial / $model / API $api", "Install or update io.github.yamichi77.musedroid")) {
    & $adb -s $Serial install -r $apk
    if ($LASTEXITCODE) { throw 'Installation failed. Existing data was not removed.' }
    $path = & $adb -s $Serial shell pm path io.github.yamichi77.musedroid
    if ($LASTEXITCODE -or "$path" -notmatch 'package:') { throw 'App installation could not be verified.' }
    Write-Host "Installed on $model"
    if ($Launch) {
        $result = & $adb -s $Serial shell am start -W io.github.yamichi77.musedroid/.ControlActivity
        $result
        if ($LASTEXITCODE -or !($result -match '^\s*Status:\s*ok\s*$')) {
            throw 'App installed, but launch could not be confirmed.'
        }
    }
}
