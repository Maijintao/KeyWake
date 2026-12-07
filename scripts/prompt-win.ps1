# KeyWake Windows 原生 WPF 无边框 Nothing 黑红插盘弹窗
# 退出码: 0 = 用户按 Enter / 点击开始连接; 1 = 点右上角 × 或按 Esc（无事发生）
Add-Type -AssemblyName PresentationFramework
Add-Type -AssemblyName PresentationCore
Add-Type -AssemblyName WindowsBase

$xaml = @"
<Window xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
        xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
        WindowStyle="None" AllowsTransparency="True" Background="Transparent"
        Topmost="True" ShowInTaskbar="False" WindowStartupLocation="CenterScreen"
        Width="420" Height="228" ResizeMode="NoResize">
  <Border CornerRadius="22" Background="#F5121318" BorderBrush="#75F21E18" BorderThickness="1.3" Margin="10">
    <Border.Effect>
      <DropShadowEffect BlurRadius="22" ShadowDepth="6" Opacity="0.55" Color="#000000"/>
    </Border.Effect>
    <Grid Margin="24,20,24,22">
      <Grid.RowDefinitions>
        <RowDefinition Height="Auto"/>
        <RowDefinition Height="*"/>
        <RowDefinition Height="Auto"/>
      </Grid.RowDefinitions>

      <Grid Grid.Row="0">
        <StackPanel Orientation="Horizontal" VerticalAlignment="Center">
          <Ellipse Width="10" Height="10" Fill="#F21E18" Margin="0,0,8,0"/>
          <TextBlock Text="KEYWAKE" Foreground="#9EA0AC" FontFamily="Consolas" FontWeight="Bold" FontSize="12"/>
        </StackPanel>
        <Button x:Name="BtnClose" Content="×" HorizontalAlignment="Right" Width="28" Height="28"
                Background="#282A34" Foreground="#D2D4DE" BorderThickness="0" FontSize="17" Cursor="Hand"
                IsCancel="True">
          <Button.Template>
            <ControlTemplate TargetType="Button">
              <Border Background="{TemplateBinding Background}" CornerRadius="14">
                <ContentPresenter HorizontalAlignment="Center" VerticalAlignment="Center" Margin="0,-2,0,0"/>
              </Border>
            </ControlTemplate>
          </Button.Template>
        </Button>
      </Grid>

      <StackPanel Grid.Row="1" VerticalAlignment="Center" Margin="0,6,0,8">
        <TextBlock Text="今天要演讲嘛！" Foreground="#F4F4F8" FontFamily="Microsoft YaHei UI"
                   FontWeight="Bold" FontSize="26"/>
        <TextBlock Text="检测到你的专属 KeyWake 演讲 U 盘，按 Enter 立即进入连接"
                   Foreground="#8E909A" FontFamily="Microsoft YaHei UI" FontSize="12.5" Margin="0,8,0,0"/>
      </StackPanel>

      <Button x:Name="BtnEnter" Grid.Row="2" Height="46" Background="#F21E18" Foreground="#FFFFFF"
              BorderThickness="0" FontFamily="Microsoft YaHei UI" FontWeight="Bold" FontSize="15"
              Content="●  开始连接   ↵ Enter" Cursor="Hand" IsDefault="True">
        <Button.Template>
          <ControlTemplate TargetType="Button">
            <Border Background="{TemplateBinding Background}" CornerRadius="23">
              <ContentPresenter HorizontalAlignment="Center" VerticalAlignment="Center"/>
            </Border>
          </ControlTemplate>
        </Button.Template>
      </Button>
    </Grid>
  </Border>
</Window>
"@

$reader = New-Object System.Xml.XmlNodeReader ([xml]$xaml)
$win = [Windows.Markup.XamlReader]::Load($reader)
$btnEnter = $win.FindName("BtnEnter")
$btnClose = $win.FindName("BtnClose")

$script:go = $false
$btnEnter.Add_Click({
  $script:go = $true
  $win.Close()
})
$btnClose.Add_Click({
  $script:go = $false
  $win.Close()
})
$win.Add_KeyDown({
  param($s, $e)
  if ($e.Key -eq [System.Windows.Input.Key]::Return) {
    $script:go = $true
    $win.Close()
  } elseif ($e.Key -eq [System.Windows.Input.Key]::Escape) {
    $script:go = $false
    $win.Close()
  }
})
$win.Add_ContentRendered({
  $win.Activate() | Out-Null
  $btnEnter.Focus() | Out-Null
})

$null = $win.ShowDialog()
if ($script:go) { exit 0 } else { exit 1 }
