[CmdletBinding()]
param([Parameter(Mandatory)][string]$Serial)
$ErrorActionPreference = 'Stop'
$project = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = Join-Path $sdk 'platform-tools\adb.exe'
$base = Join-Path $project '.work\face\res'
$folder = Join-Path $base 'drawable'
New-Item -ItemType Directory -Path $folder -Force | Out-Null
$png = Join-Path $folder 'access_avatar.png'
$remote = '/sdcard/Android/data/io.github.yamichi77.musedroid/files/MuseDroid-icon.png'
& $adb -s $Serial pull $remote $png
if ($LASTEXITCODE) { throw 'Export the avatar in Sharing settings, then retry within two minutes.' }
$bytes = [IO.File]::ReadAllBytes($png)
if ($bytes.Length -gt 524288 -or [BitConverter]::ToString($bytes,0,24) -ne '89-50-4E-47-0D-0A-1A-0A-00-00-00-0D-49-48-44-52-00-00-01-00-00-00-01-00') { throw 'Expected a 256px PNG.' }
& (Join-Path $PSScriptRoot 'build.ps1') -PersonalAvatar
