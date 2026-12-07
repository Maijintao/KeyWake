# KeyWake Windows 自动/手动模式图形设置窗口（Nothing 黑红原生 WPF，零依赖）
param(
  [string]$KwDir = (Split-Path -Parent $PSScriptRoot)
)
Add-Type -AssemblyName PresentationFramework
Add-Type -AssemblyName PresentationCore
Add-Type -AssemblyName WindowsBase

$autoDir = Join-Path $env:USERPROFILE ".keywake-auto"
$startupDir = [Environment]::GetFolderPath("Startup")
$vbsPath = Join-Path $startupDir "KeyWakeAutoWatch.vbs"

function Is-AutoEnabled {
  return (Test-Path $vbsPath)
}

function Enable-AutoMode {
  New-Item -ItemType Directory -Force -Path $autoDir | Out-Null
  Copy-Item -Force (Join-Path $KwDir "bin\prompt-win.ps1") (Join-Path $autoDir "prompt-win.ps1")
  Copy-Item -Force (Join-Path $KwDir "bin\watch-win.ps1") (Join-Path $autoDir "watch-win.ps1")

  $watchPs = Join-Path $autoDir "watch-win.ps1"
  $vbs = "Set sh = CreateObject(""WScript.Shell"")`r`n" +
         "sh.Run ""powershell.exe -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File """"" + $watchPs + """"""", 0, False`r`n"
  [System.IO.File]::WriteAllText($vbsPath, $vbs, [System.Text.Encoding]::ASCII)

  # 立即静默拉起后台 WMI 监听（0% CPU 休眠等待插盘）
  Start-Process -FilePath "wscript.exe" -ArgumentList "`"$vbsPath`""
}

function Disable-AutoMode {
  if (Test-Path $vbsPath) { Remove-Item -Force $vbsPath }
  # 结束正在运行的 KeyWake 监听 PowerShell 进程
  Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" | Where-Object {
    $_.CommandLine -like "*watch-win.ps1*"
  } | ForEach-Object {
    Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue
  }
  if (Test-Path $autoDir) { Remove-Item -Recurse -Force $autoDir }
}

$xaml = @"
<Window xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
        xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
        WindowStyle="None" AllowsTransparency="True" Background="Transparent"
        Topmost="True" WindowStartupLocation="CenterScreen"
        Width="440" Height="310" ResizeMode="NoResize">
  <Border CornerRadius="22" Background="#F5121318" BorderBrush="#45FFFFFF" BorderThickness="1.2" Margin="10">
    <Border.Effect>
      <DropShadowEffect BlurRadius="22" ShadowDepth="6" Opacity="0.55" Color="#000000"/>
    </Border.Effect>
    <Grid Margin="24,20,24,22">
      <Grid.RowDefinitions>
        <RowDefinition Height="Auto"/>
        <RowDefinition Height="Auto"/>
        <RowDefinition Height="*"/>
      </Grid.RowDefinitions>

      <Grid Grid.Row="0">
        <StackPanel Orientation="Horizontal" VerticalAlignment="Center">
          <Ellipse Width="10" Height="10" Fill="#F21E18" Margin="0,0,8,0"/>
          <TextBlock Text="KEYWAKE · AUTO MODE" Foreground="#9EA0AC" FontFamily="Consolas" FontWeight="Bold" FontSize="12"/>
        </StackPanel>
        <Button x:Name="BtnClose" Content="×" HorizontalAlignment="Right" Width="28" Height="28"
                Background="#282A34" Foreground="#D2D4DE" BorderThickness="0" FontSize="17" Cursor="Hand" IsCancel="True">
          <Button.Template>
            <ControlTemplate TargetType="Button">
              <Border Background="{TemplateBinding Background}" CornerRadius="14">
                <ContentPresenter HorizontalAlignment="Center" VerticalAlignment="Center" Margin="0,-2,0,0"/>
              </Border>
            </ControlTemplate>
          </Button.Template>
        </Button>
      </Grid>

      <StackPanel Grid.Row="1" Margin="0,12,0,16">
        <TextBlock Text="插盘自动唤醒设置" Foreground="#F4F4F8" FontFamily="Microsoft YaHei UI" FontWeight="Bold" FontSize="22"/>
        <TextBlock x:Name="TxtStatus" Text="当前状态：检测中..." Foreground="#39D98A" FontFamily="Microsoft YaHei UI" FontSize="13" Margin="0,6,0,0"/>
      </StackPanel>

      <StackPanel Grid.Row="2" VerticalAlignment="Bottom">
        <Button x:Name="BtnAuto" Height="42" Margin="0,0,0,10" Background="#F21E18" Foreground="#FFFFFF"
                BorderThickness="0" FontFamily="Microsoft YaHei UI" FontWeight="Bold" FontSize="14"
                Content="● 开启自动模式（插 U 盘弹「今天要演讲嘛！」）" Cursor="Hand">
          <Button.Template>
            <ControlTemplate TargetType="Button">
              <Border Background="{TemplateBinding Background}" CornerRadius="21">
                <ContentPresenter HorizontalAlignment="Center" VerticalAlignment="Center"/>
              </Border>
            </ControlTemplate>
          </Button.Template>
        </Button>

        <Button x:Name="BtnManual" Height="40" Margin="0,0,0,10" Background="#282A34" Foreground="#F2F2F5"
                BorderThickness="0" FontFamily="Microsoft YaHei UI" FontWeight="SemiBold" FontSize="13.5"
                Content="○ 切回手动模式（卸载监听 · 100% 零残留）" Cursor="Hand">
          <Button.Template>
            <ControlTemplate TargetType="Button">
              <Border Background="{TemplateBinding Background}" CornerRadius="20">
                <ContentPresenter HorizontalAlignment="Center" VerticalAlignment="Center"/>
              </Border>
            </ControlTemplate>
          </Button.Template>
        </Button>

        <Button x:Name="BtnPreview" Height="38" Background="#1D1F28" Foreground="#A5A8B6"
                BorderThickness="0" FontFamily="Microsoft YaHei UI" FontSize="12.5"
                Content="✦ 立即预览「今天要演讲嘛！」弹窗" Cursor="Hand">
          <Button.Template>
            <ControlTemplate TargetType="Button">
              <Border Background="{TemplateBinding Background}" CornerRadius="19">
                <ContentPresenter HorizontalAlignment="Center" VerticalAlignment="Center"/>
              </Border>
            </ControlTemplate>
          </Button.Template>
        </Button>
      </StackPanel>
    </Grid>
  </Border>
</Window>
"@

$reader = New-Object System.Xml.XmlNodeReader ([xml]$xaml)
$win = [Windows.Markup.XamlReader]::Load($reader)
$txtStatus = $win.FindName("TxtStatus")
$btnAuto = $win.FindName("BtnAuto")
$btnManual = $win.FindName("BtnManual")
$btnPreview = $win.FindName("BtnPreview")
$btnClose = $win.FindName("BtnClose")

function Refresh-Status {
  if (Is-AutoEnabled) {
    $txtStatus.Text = "● 当前：自动模式（插盘自动弹窗 · Enter 开连 · × 取消）"
    $txtStatus.Foreground = "#39D98A"
  } else {
    $txtStatus.Text = "○ 当前：手动模式（需双击 KeyWake-Win.bat 启动）"
    $txtStatus.Foreground = "#8E909A"
  }
}

$btnAuto.Add_Click({
  Enable-AutoMode
  Refresh-Status
})
$btnManual.Add_Click({
  Disable-AutoMode
  Refresh-Status
})
$btnPreview.Add_Click({
  $promptPs = Join-Path $KwDir "bin\prompt-win.ps1"
  $p = Start-Process -FilePath "powershell.exe" -WindowStyle Hidden -Wait -PassThru -ArgumentList @(
    "-NoProfile", "-ExecutionPolicy", "Bypass", "-STA", "-File", "`"$promptPs`""
  )
  if ($p.ExitCode -eq 0) {
    $exeFile = Join-Path $KwDir "bin\keywake-win-amd64.exe"
    $keyFile = Join-Path $KwDir "bin\key.json"
    $cfFile = Join-Path $KwDir "bin\cloudflared-win-amd64.exe"
    $usbRoot = Split-Path -Parent $KwDir
    Start-Process -FilePath $exeFile -ArgumentList @(
      "-key", "`"$keyFile`"", "-usb", "`"$usbRoot`"", "-cf", "`"$cfFile`""
    )
    $win.Close()
  }
})
$btnClose.Add_Click({ $win.Close() })

Refresh-Status
$null = $win.ShowDialog()
