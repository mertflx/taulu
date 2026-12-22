$ErrorActionPreference = 'SilentlyContinue'
Stop-ScheduledTask -TaskName 'TauluPcAgent'
Unregister-ScheduledTask -TaskName 'TauluPcAgent' -Confirm:$false
Get-Process TauluPcAgent | Stop-Process -Force
Write-Host 'TauluPcAgent kaldirildi.' -ForegroundColor Yellow
