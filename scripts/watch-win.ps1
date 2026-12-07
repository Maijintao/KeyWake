# KeyWake Windows 零占用 WMI 插盘监听守护脚本
# 仅监听 Win32_VolumeChangeEvent (EventType=2 磁盘插入)，识别到专属 KeyWake U 盘瞬间弹窗
$ErrorActionPreference = "SilentlyContinue"
$autoDir = Join-Path $env:USERPROFILE ".keywake-auto"

# 防止重复启动多个守护实例
$mutex = New-Object System.Threading.Mutex($false, "Global\KeyWakeAutoMountWatcher")
if (-not $mutex.WaitOne(0, $false)) { exit 0 }

try {
  $query = "SELECT * FROM Win32_VolumeChangeEvent WHERE EventType = 2"
  Register-WmiEvent -Query $query -SourceIdentifier "KeyWakeUsbArrive" | Out-Null

  while ($true) {
    $ev = Wait-Event -SourceIdentifier "KeyWakeUsbArrive"
    $drive = $ev.SourceEventArgs.NewEvent.DriveName
    Remove-Event -EventIdentifier $ev.EventIdentifier
    if ([string]::IsNullOrWhiteSpace($drive)) { continue }

    $kwDir = Join-Path $drive "KeyWake"
    $keyFile = Join-Path $kwDir "bin\key.json"
    $exeFile = Join-Path $kwDir "bin\keywake-win-amd64.exe"
    if (-not (Test-Path $keyFile) -or -not (Test-Path $exeFile)) { continue }
    if (Get-Process -Name "keywake-win-amd64" -ErrorAction SilentlyContinue) { continue }

    $promptPs = Join-Path $kwDir "bin\prompt-win.ps1"
    if (-not (Test-Path $promptPs)) { $promptPs = Join-Path $autoDir "prompt-win.ps1" }
    if (-not (Test-Path $promptPs)) { continue }

    $p = Start-Process -FilePath "powershell.exe" -WindowStyle Hidden -Wait -PassThru -ArgumentList @(
      "-NoProfile", "-ExecutionPolicy", "Bypass", "-STA", "-File", "`"$promptPs`""
    )
    if ($p.ExitCode -eq 0) {
      $cfFile = Join-Path $kwDir "bin\cloudflared-win-amd64.exe"
      Start-Process -FilePath $exeFile -ArgumentList @(
        "-key", "`"$keyFile`"", "-usb", "`"$drive\`"", "-cf", "`"$cfFile`""
      )
    }
  }
} finally {
  Unregister-Event -SourceIdentifier "KeyWakeUsbArrive" -ErrorAction SilentlyContinue
  $mutex.ReleaseMutex() | Out-Null
}
