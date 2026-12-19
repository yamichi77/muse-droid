[CmdletBinding()]
param([switch]$Checks, [switch]$PersonalAvatar)
$ErrorActionPreference = 'Stop'
$project = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$oldJava = $env:JAVA_HOME
$oldAndroid = $env:ANDROID_HOME
$oldPython = $env:MUSE_BUILD_PYTHON
Push-Location -LiteralPath $project
try {
    if (!$env:JAVA_HOME) {
        $env:JAVA_HOME = @("$HOME\.jdks\jbr-17.0.14","$env:ProgramFiles\Android\Android Studio\jbr") |
            Where-Object { Test-Path -LiteralPath "$_\bin\java.exe" } | Select-Object -First 1
    }
    if (!$env:ANDROID_HOME) { $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk" }
    if (!$env:MUSE_BUILD_PYTHON) {
        $py = "$project\.work\python\cpython-3.13-windows-x86_64-none\python.exe"
        if (Test-Path -LiteralPath $py) { $env:MUSE_BUILD_PYTHON = $py }
    }
    $tasks = @(':app:assembleRelease')
    $destination = if ($PersonalAvatar) { "$project\out\MuseDroid-personal.apk" } else { "$project\out\MuseDroid.apk" }
    if ($PersonalAvatar) { $tasks += '-PpersonalAvatar=true' }
    if ($Checks) {
        $tasks += @(':app:assembleDebug',':app:assembleDebugAndroidTest',':app:testDebugUnitTest',':app:lintDebug',':fixture:assembleDebug')
    }
    & .\gradlew.bat --max-workers=3 --console plain @tasks
    if ($LASTEXITCODE) { throw "Build failed ($LASTEXITCODE)" }
    $apk = "$project\app\build\outputs\apk\release\app-release.apk"
    $tools = "$env:ANDROID_HOME\build-tools\36.0.0"
    & "$tools\apksigner.bat" verify --verbose $apk
    if ($LASTEXITCODE) { throw 'Invalid APK signature.' }
    & "$tools\zipalign.exe" -c -P 16 4 $apk
    if ($LASTEXITCODE) { throw 'APK alignment check failed.' }
    New-Item -ItemType Directory -Path "$project\out" -Force | Out-Null
    Copy-Item -LiteralPath $apk -Destination $destination
    Get-Item -LiteralPath $destination | Select-Object FullName,Length
} finally {
    $env:JAVA_HOME = $oldJava
    $env:ANDROID_HOME = $oldAndroid
    $env:MUSE_BUILD_PYTHON = $oldPython
    Pop-Location
}
