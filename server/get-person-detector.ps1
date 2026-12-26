# Fetches Google's MediaPipe person detector for the web page's "Follow movement" (it holds the
# view on a scene only while a person is moving in it). The files are served from this server, so
# the browsers of the people watching fetch nothing from anywhere else. Without them Follow
# movement still works; it just never holds the view for a person.
#
# Run once (needs Node's npm):   .\get-person-detector.ps1
$ErrorActionPreference = 'Stop'
$version = '1.5.0'
$model = 'https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/int8/1/efficientdet_lite0.tflite'
$target = Join-Path $PSScriptRoot '..\viewer\vendor\detector'
$work = Join-Path ([IO.Path]::GetTempPath()) ("person-detector-" + [Guid]::NewGuid().ToString('N'))

New-Item -ItemType Directory -Force $work | Out-Null
New-Item -ItemType Directory -Force $target | Out-Null
Push-Location $work
try {
    npm pack "@mediapipe/tasks-vision@$version" --silent | Out-Null
    tar -xzf (Get-ChildItem *.tgz | Select-Object -First 1).Name
    foreach ($file in 'vision_bundle.mjs', 'wasm\vision_wasm_internal.js', 'wasm\vision_wasm_internal.wasm', 'LICENSE') {
        Copy-Item (Join-Path 'package' $file) $target -Force
    }
    Invoke-WebRequest $model -OutFile (Join-Path $target 'efficientdet_lite0.tflite')
} finally {
    Pop-Location
    Remove-Item -Recurse -Force $work -Confirm:$false
}
Get-ChildItem $target | Format-Table Name, Length
