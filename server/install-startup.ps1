# Makes the three programs a call needs start when Windows starts, before anyone signs in,
# and keeps them running (see start-servers.ps1 -Background). Run once, as administrator:
#   powershell -ExecutionPolicy Bypass -File C:\Users\mike\git\x6-360-call\server\install-startup.ps1
#
# It replaces the task named "360 Call servers" (which until now started them at sign-in, in
# windows). The task runs under this Windows account without its password being stored.
# To undo:  Unregister-ScheduledTask -TaskName '360 Call servers' -Confirm:$false

$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$admin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole(
    [Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $admin) {
    Write-Host 'This needs an administrator PowerShell: right-click PowerShell, "Run as administrator", and run it again.'
    exit 1
}

$script = Join-Path $here 'start-servers.ps1'
$action = New-ScheduledTaskAction -Execute 'powershell.exe' -WorkingDirectory $here `
    -Argument "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$script`" -Background"
$trigger = New-ScheduledTaskTrigger -AtStartup
$trigger.Delay = 'PT30S'   # the network is up by then
$principal = New-ScheduledTaskPrincipal -UserId "$env:USERDOMAIN\$env:USERNAME" -LogonType S4U -RunLevel Limited
# No time limit (it runs for as long as the PC is on); started again if it ever ends by itself.
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -StartWhenAvailable `
    -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1) -MultipleInstances IgnoreNew

Register-ScheduledTask -TaskName '360 Call servers' -Force -Action $action -Trigger $trigger -Principal $principal -Settings $settings `
    -Description 'Starts the 360 Call media server, page server and https (Caddy) when Windows starts, and starts again any that stop.' |
    Select-Object TaskName, State
Write-Host 'Done. The programs already running are left alone; the task takes over at the next Windows start.'
Write-Host "To hand over now:  $here\stop-servers.ps1  then  Start-ScheduledTask -TaskName '360 Call servers'"
