<#
  Taulu PC Ajani - Windows baslangic kurulumu
  Kullanim (Yonetici PowerShell ile):
    .\pc-agent\install-task.ps1 -PushKey <TV_PUSH_KEY> [-TvUrl http://192.168.1.50:8787] [-HostName PC]
#>
param(
  [string]$TvUrl = 'http://192.168.1.50:8787',
  [string]$PushKey = '',
  [string]$HostName = $env:COMPUTERNAME
)

$ErrorActionPreference = 'Stop'
$AgentDir = $PSScriptRoot
$PubDir = Join-Path $AgentDir 'publish'
$ExePath = Join-Path $PubDir 'TauluPcAgent.exe'
$CfgPath = Join-Path $PubDir 'config.json'

if (-not $PushKey) {
  $existing = Join-Path $PubDir 'config.json'
  if (Test-Path $existing) {
    $old = Get-Content $existing -Raw | ConvertFrom-Json
    if ($old.pushKey) { $PushKey = $old.pushKey }
  }
}
if (-not $PushKey) {
  $PushKey = Read-Host 'TV Ayarlar ekranindaki pushKey degerini girin (veya adb logcat pushKey)'
}
if (-not $PushKey) { throw 'pushKey gerekli.' }

Write-Host 'TauluPcAgent derleniyor...' -ForegroundColor Cyan
dotnet publish (Join-Path $AgentDir 'TauluPcAgent.csproj') -c Release -o $PubDir --nologo
if ($LASTEXITCODE -ne 0) { throw 'dotnet publish basarisiz.' }

$cfg = @{
  tvUrl            = $TvUrl.TrimEnd('/')
  pushKey          = $PushKey.Trim()
  intervalMs       = 5000
  hostName         = $HostName
  usageFallback    = $true
  usageIntervalSec = 180
}
$json = $cfg | ConvertTo-Json
[System.IO.File]::WriteAllText($CfgPath, $json, [System.Text.UTF8Encoding]::new($false))

# VBS sarmalayici: konsol penceresi hic acilmadan arka planda calistirir (Unicode/Turkce klasor adlariyla tam uyumlu)
$VbsPath = Join-Path $PubDir 'run-hidden.vbs'
$vbs = @'
Set fso = CreateObject("Scripting.FileSystemObject")
Set sh = CreateObject("WScript.Shell")
dir = fso.GetParentFolderName(WScript.ScriptFullName)
sh.CurrentDirectory = dir
sh.Run """" & dir & "\TauluPcAgent.exe"" -c """ & dir & "\config.json""", 0, False
'@
[System.IO.File]::WriteAllText($VbsPath, $vbs, [System.Text.UTF8Encoding]::new($false))

$TaskName = 'TauluPcAgent'
Stop-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue
Get-Process TauluPcAgent -ErrorAction SilentlyContinue | Stop-Process -Force
$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)

if (-not $isAdmin) {
  Write-Warning 'Yonetici yetkisi yok: gorev normal yetkiyle kuruluyor (Ryzen CPU sicakligi icin Yonetici PowerShell ile tekrar calistirin).'
} elseif (-not (Get-Service -Name 'PawnIO' -ErrorAction SilentlyContinue)) {
  Write-Warning 'PawnIO surucusu bulunamadi. AMD Ryzen CPU sicakligi icin tek seferlik: winget install namazso.PawnIO'
}

$action = New-ScheduledTaskAction -Execute 'wscript.exe' -Argument "//B `"$VbsPath`"" -WorkingDirectory $PubDir
$trigger = New-ScheduledTaskTrigger -AtLogOn -User $env:USERNAME
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -MultipleInstances IgnoreNew -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1)
$runLevel = if ($isAdmin) { 'Highest' } else { 'Limited' }
$principal = New-ScheduledTaskPrincipal -UserId $env:USERNAME -LogonType Interactive -RunLevel $runLevel

Register-ScheduledTask -TaskName $TaskName -Action $action -Trigger $trigger -Settings $settings -Principal $principal -Force | Out-Null
Start-ScheduledTask -TaskName $TaskName
Write-Host "Kuruldu ve baslatildi: $TaskName ($runLevel)" -ForegroundColor Green
