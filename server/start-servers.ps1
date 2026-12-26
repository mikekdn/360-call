# Starts the three programs a call needs, if they are not running already:
#   media server  (mediamtx)        carries the sound and pictures
#   page server   (serve-viewer.js) the page friends open, the chat, and call setup
#   https         (caddy)           the address that works from outside the home network
#
# By hand, each in its own window (close a window to stop that program):
#   powershell -ExecutionPolicy Bypass -File C:\Users\mike\git\x6-360-call\server\start-servers.ps1
#
# With -Background, as Windows runs it at startup (see install-startup.ps1): no windows; what
# each program prints goes to server\logs\, and one that stops is started again within half a
# minute. This script then keeps running for as long as the PC is on. To stop everything:
#   powershell -ExecutionPolicy Bypass -File C:\Users\mike\git\x6-360-call\server\stop-servers.ps1
param([switch]$Background)

$here = Split-Path -Parent $MyInvocation.MyCommand.Path

$programs = @(
    @{ Title = 'X6 call: media server'; Log = 'mediamtx'; Port = 8889; Folder = (Join-Path $here 'mediamtx')
       Exe = (Join-Path $here 'mediamtx\mediamtx.exe'); Arguments = 'mediamtx.yml'; Command = '.\mediamtx.exe mediamtx.yml' },
    @{ Title = 'X6 call: page server'; Log = 'page'; Port = 8080; Folder = $here
       Exe = 'node'; Arguments = 'serve-viewer.js 8080'; Command = 'node serve-viewer.js 8080' },
    @{ Title = 'X6 call: https'; Log = 'caddy'; Port = 443; Folder = (Join-Path $here 'caddy')
       Exe = (Join-Path $here 'caddy\caddy.exe'); Arguments = 'run'; Command = '.\caddy.exe run' }
)

function Test-Listening([int]$Port) {
    [bool](Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue)
}

if (-not $Background) {
    foreach ($program in $programs) {
        if (Test-Listening $program.Port) {
            Write-Host "$($program.Title) is already running (port $($program.Port) is in use)."
            continue
        }
        Start-Process powershell -WorkingDirectory $program.Folder -ArgumentList @(
            '-NoExit', '-Command', "`$Host.UI.RawUI.WindowTitle = '$($program.Title)'; $($program.Command)"
        )
        Write-Host "Started $($program.Title)."
    }
    return
}

$logs = Join-Path $here 'logs'
New-Item -ItemType Directory -Force $logs | Out-Null
$diary = Join-Path $logs 'startup.log'
function Write-Diary([string]$Line) {
    Add-Content -Path $diary -Value "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')  $Line" -Encoding utf8
}

Write-Diary 'Watching the three programs.'
while ($true) {
    foreach ($program in $programs) {
        if (Test-Listening $program.Port) { continue }
        # A log that has grown large is put aside (one old copy is kept) before the program starts.
        foreach ($kind in 'out', 'err') {
            $log = Join-Path $logs "$($program.Log)-$kind.log"
            if ((Test-Path $log) -and (Get-Item $log).Length -gt 20MB) { Move-Item -Force $log "$log.old" }
        }
        try {
            $started = Start-Process -FilePath $program.Exe -ArgumentList $program.Arguments -WorkingDirectory $program.Folder `
                -WindowStyle Hidden -PassThru `
                -RedirectStandardOutput (Join-Path $logs "$($program.Log)-out.log") `
                -RedirectStandardError (Join-Path $logs "$($program.Log)-err.log")
            Write-Diary "Started $($program.Title) (process $($started.Id))."
        } catch {
            Write-Diary "Could not start $($program.Title): $($_.Exception.Message)"
        }
    }
    Start-Sleep -Seconds 30
}
