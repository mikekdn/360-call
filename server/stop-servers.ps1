# Stops the three programs a call needs and, first, the Windows task that would start them
# again (see start-servers.ps1 -Background and install-startup.ps1). They come back at the next
# Windows start, or at once with:  Start-ScheduledTask -TaskName '360 Call servers'
#   powershell -ExecutionPolicy Bypass -File C:\Users\mike\git\x6-360-call\server\stop-servers.ps1

$here = Split-Path -Parent $MyInvocation.MyCommand.Path

Stop-ScheduledTask -TaskName '360 Call servers' -ErrorAction SilentlyContinue

# Only this project's own programs are stopped: the two that live in this folder by their path,
# and the node that is listening on the page server's port.
$mine = @((Join-Path $here 'mediamtx\mediamtx.exe'), (Join-Path $here 'caddy\caddy.exe'))
Get-Process mediamtx, caddy -ErrorAction SilentlyContinue | Where-Object { $mine -contains $_.Path } | ForEach-Object {
    Write-Host "Stopping $($_.ProcessName) (process $($_.Id))."
    Stop-Process -Id $_.Id -Force
}
Get-NetTCPConnection -LocalPort 8080 -State Listen -ErrorAction SilentlyContinue | Select-Object -ExpandProperty OwningProcess -Unique | ForEach-Object {
    $process = Get-Process -Id $_ -ErrorAction SilentlyContinue
    if ($process -and $process.ProcessName -eq 'node') {
        Write-Host "Stopping the page server (process $($process.Id))."
        Stop-Process -Id $process.Id -Force
    }
}
