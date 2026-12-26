# Builds the release version of the Android app and puts it where the server hands it out
# (server\app), together with Gradle's note of its version, which the app's "a newer version is
# available" check reads. Phones that already have the app are then asked to update when opened.
#
# Usage:  .\publish-app.ps1            build and publish
#         .\publish-app.ps1 -Install   also install on every phone adb can see

param([switch]$Install)

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$env:JAVA_HOME = 'C:\Android\jdk-21'
$env:ANDROID_HOME = 'C:\Android\Sdk'
$log = Join-Path $env:TEMP 'x6-360-call-build.log'

# Windows now and then holds a build file open for a moment; one more try gets past it.
foreach ($try in 1..2) {
    cmd /c "cd /d $root\android && .\gradlew.bat assembleRelease --console=plain > `"$log`" 2>&1"
    if ($LASTEXITCODE -eq 0 -or -not (Select-String -Path $log -Pattern 'being used by another process' -Quiet)) { break }
}
if ($LASTEXITCODE -ne 0) {
    Select-String -Path $log -Pattern '^e: |error:|What went wrong' -Context 0, 4 | Select-Object -First 14
    throw "The build failed; the full log is $log"
}

$built = "$root\android\app\build\outputs\apk\release"
New-Item -ItemType Directory -Force "$PSScriptRoot\app" | Out-Null
Copy-Item "$built\app-release.apk" "$PSScriptRoot\app\x6-360-call.apk" -Force
Copy-Item "$built\output-metadata.json" "$PSScriptRoot\app\output-metadata.json" -Force
$version = (Get-Content "$built\output-metadata.json" -Raw | ConvertFrom-Json).elements[0]
"Published version $($version.versionName) (build $($version.versionCode))"

if ($Install) {
    $adb = "$env:ANDROID_HOME\platform-tools\adb.exe"
    & $adb devices | Select-String 'device$' | ForEach-Object {
        $phone = ($_.Line -split '\s+')[0]
        "$phone -> " + (& $adb -s $phone install -r "$PSScriptRoot\app\x6-360-call.apk" | Select-Object -Last 1)
    }
}
