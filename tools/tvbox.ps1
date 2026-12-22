<#
  Taulu - Mi Box ADB yardimcisi
  Kullanim:
    .\tools\tvbox.ps1 test              # baglan + cihaz bilgisi + WebView surumu
    .\tools\tvbox.ps1 connect
    .\tools\tvbox.ps1 info
    .\tools\tvbox.ps1 shot              # ekran goruntusu -> tools\out\
    .\tools\tvbox.ps1 open http://192.168.1.20:8787   # TV'de URL ac
    .\tools\tvbox.ps1 key HOME          # tus gonder (HOME, BACK, DPAD_UP, ENTER, POWER, WAKEUP, SLEEP ...)
    .\tools\tvbox.ps1 install app.apk
  Ortam degiskeni TVBOX_IP ile IP degistirilebilir.
#>
param(
  [Parameter(Position = 0)][string]$Cmd = 'test',
  [Parameter(Position = 1)][string]$Arg
)

$ErrorActionPreference = 'Stop'
$Ip = if ($env:TVBOX_IP) { $env:TVBOX_IP } else { '192.168.1.50' }
$Target = "${Ip}:5555"

function Find-Adb {
  $cmd = Get-Command adb -ErrorAction SilentlyContinue
  if ($cmd) { return $cmd.Source }
  $wg = Join-Path $env:LOCALAPPDATA 'Microsoft\WinGet\Packages'
  $hit = Get-ChildItem $wg -Filter adb.exe -Recurse -ErrorAction SilentlyContinue | Select-Object -First 1
  if ($hit) { return $hit.FullName }
  throw 'adb bulunamadi. Kurulum: winget install Google.PlatformTools'
}
$Adb = Find-Adb

function Invoke-Adb { & $Adb -s $Target @args }

function Connect-MiBox {
  $out = & $Adb connect $Target 2>&1 | Out-String
  Write-Host $out.Trim()
  $state = (& $Adb -s $Target get-state 2>&1 | Out-String).Trim()
  if ($state -ne 'device') {
    $line = (& $Adb devices | Select-String $Ip | Out-String).Trim()
    if ($line -match 'unauthorized') {
      Write-Warning 'Cihaz yetkisiz: TV ekranindaki "USB hata ayiklamaya izin verilsin mi?" penceresinde "Bu bilgisayardan her zaman izin ver" isaretleyip Tamam deyin.'
    } else {
      Write-Warning "Cihaz hazir degil: $line"
    }
    exit 1
  }
  Write-Host "Bagli: $Target" -ForegroundColor Green
}

function Show-Info {
  $p = @{
    'Model'          = 'ro.product.model'
    'Cihaz'          = 'ro.product.device'
    'Android'        = 'ro.build.version.release'
    'API'            = 'ro.build.version.sdk'
    'Guvenlik yamasi' = 'ro.build.version.security_patch'
    'CPU ABI'        = 'ro.product.cpu.abi'
  }
  foreach ($k in $p.Keys) { '{0,-16}: {1}' -f $k, (Invoke-Adb shell getprop $p[$k]).Trim() }
  '{0,-16}: {1}' -f 'Ekran', ((Invoke-Adb shell wm size) -join ' ').Trim()
  '{0,-16}: {1}' -f 'Yogunluk', ((Invoke-Adb shell wm density) -join ' ').Trim()
  $mem = (Invoke-Adb shell cat /proc/meminfo | Select-Object -First 2) -join ' | '
  '{0,-16}: {1}' -f 'Bellek', $mem
  $wv = Invoke-Adb shell dumpsys webviewupdate | Select-String 'Current WebView package'
  '{0,-16}: {1}' -f 'WebView', ($wv -replace '.*package \(name, version\): ', '').Trim()
  $browsers = Invoke-Adb shell pm list packages | Select-String -Pattern 'browser|chrome|webview|tvbro' | ForEach-Object { $_ -replace 'package:', '' }
  '{0,-16}: {1}' -f 'Tarayicilar', ($browsers -join ', ')
}

switch ($Cmd) {
  'connect' { Connect-MiBox }
  'info'    { Connect-MiBox; Show-Info }
  'test'    {
    Connect-MiBox
    Show-Info
    $t = Measure-Command { Invoke-Adb shell echo ok | Out-Null }
    Write-Host ("ADB gidis-donus: {0:N0} ms" -f $t.TotalMilliseconds) -ForegroundColor Green
  }
  'shot'    {
    Connect-MiBox
    $dir = Join-Path $PSScriptRoot 'out'; New-Item -ItemType Directory -Force $dir | Out-Null
    $file = Join-Path $dir ("tvbox-{0:yyyyMMdd-HHmmss}.png" -f (Get-Date))
    Invoke-Adb shell screencap -p /sdcard/taulu-shot.png
    Invoke-Adb pull /sdcard/taulu-shot.png $file | Out-Null
    Invoke-Adb shell rm /sdcard/taulu-shot.png
    Write-Host "Kaydedildi: $file"
  }
  'open'    {
    if (-not $Arg) { throw 'URL verin: .\tools\tvbox.ps1 open http://...' }
    Connect-MiBox
    Invoke-Adb shell am start -a android.intent.action.VIEW -d $Arg
  }
  'key'     { Connect-MiBox; Invoke-Adb shell input keyevent ("KEYCODE_" + $Arg.ToUpper()) }
  'install' { Connect-MiBox; Invoke-Adb install -r $Arg }
  default   { Write-Host 'Komutlar: test | connect | info | shot | open <url> | key <TUS> | install <apk>' }
}
