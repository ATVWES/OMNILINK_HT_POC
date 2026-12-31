"""Writes app/MainWindow.xaml. The nine account boxes and the page headings are built here so they stay alike."""
def field(label, path, hint='', secret=False, max=''):
    h = f'<TextBlock Text="{hint}" Style="{{StaticResource Hint}}"/>' if hint else ''
    m = f' MaxLength="{max}"' if max else ''
    box = (f'<PasswordBox l:Secret.Text="{{Binding {path}, Mode=TwoWay}}" AutomationProperties.Name="{label}"{m}/>' if secret
           else f'<TextBox Text="{{Binding {path}, UpdateSourceTrigger=PropertyChanged}}" AutomationProperties.Name="{label}"{m}/>')
    return f'<StackPanel Margin="0,0,16,14"><TextBlock Text="{label}" Margin="0,0,0,4"/>{box}{h}</StackPanel>'
def page(flag, title, body):
    return f'<StackPanel Visibility="{{Binding {flag}, Converter={{StaticResource Vis}}}}"><TextBlock Text="{title}" Style="{{StaticResource H2}}"/>{body}</StackPanel>'
def vis(flag): return f'Visibility="{{Binding {flag}, Converter={{StaticResource Vis}}}}"'
def steps(*t): return ''.join(f'<TextBlock Text="{i+1}.  {s}" TextWrapping="Wrap" Margin="0,0,0,8"/>' for i, s in enumerate(t))
def check(path, label, hint):
    return f'<CheckBox IsChecked="{{Binding {path}}}" Margin="0,0,0,12"><StackPanel><TextBlock Text="{label}" TextWrapping="Wrap"/><TextBlock Text="{hint}" Style="{{StaticResource Hint}}" Margin="0"/></StackPanel></CheckBox>'
def fact(k, v): return f'<StackPanel><TextBlock Text="{k}" Style="{{StaticResource Hint}}" Margin="0,0,0,2"/><TextBlock Text="{v}" TextTrimming="CharacterEllipsis"/></StackPanel>'

account = ''.join([field('Name on the radio', 'Current.Name', max=40), field('Node number', 'Current.Node', max=7), field('Callsign', 'Current.CallerId', max=16),
    field('Outside address', 'Current.Host', 'Used away from home', max=253), field('Outside port', 'Current.Port', max=5), field('Username', 'Current.Username', max=64),
    field('Home address', 'Current.IntHost', 'Used on your own WiFi', max=253), field('Home port', 'Current.IntPort', max=5),
    field('Password', 'Current.Password', '{Binding Current.PasswordHint}', True, 128)])
W = '{Binding DataContext.%s, RelativeSource={RelativeSource AncestorType=Window}}'
row = ('<DataTemplate><Grid Margin="0,0,16,8"><Grid.ColumnDefinitions><ColumnDefinition Width="34"/><ColumnDefinition Width="3*"/><ColumnDefinition Width="110"/><ColumnDefinition Width="Auto"/></Grid.ColumnDefinitions>'
    '<TextBlock Text="{Binding Number}" VerticalAlignment="Center" Foreground="#9FB0BF"/>'
    '<TextBox Grid.Column="1" Text="{Binding Name, UpdateSourceTrigger=PropertyChanged}" MaxLength="40" Margin="0,0,8,0" AutomationProperties.Name="Channel name"/>'
    '<TextBox Grid.Column="2" Text="{Binding Id, UpdateSourceTrigger=PropertyChanged}" MaxLength="7" Margin="0,0,8,0" AutomationProperties.Name="Node number"/>'
    '<StackPanel Grid.Column="3" Orientation="Horizontal">'
    f'<Button Content="Up" Command="{W % "Up"}" CommandParameter="{{Binding}}" Padding="10,0" Margin="0,0,6,0"/>'
    f'<Button Content="Down" Command="{W % "Down"}" CommandParameter="{{Binding}}" Padding="10,0" Margin="0,0,6,0"/>'
    f'<Button Content="Remove" Command="{W % "RemoveChannel"}" CommandParameter="{{Binding}}" Padding="10,0" Foreground="#FFB3A5"/>'
    '</StackPanel></Grid></DataTemplate>')

radio = f'''<StackPanel {vis("IsRadio")}>
<TextBlock Text="{{Binding RadioTitle}}" Style="{{StaticResource H2}}"/>
<TextBlock Text="{{Binding RadioText}}" Style="{{StaticResource Lead}}"/>
<StackPanel {vis("ShowNone")}>{steps("Turn the ZL60 on.", "Connect it to this PC with a USB cable that carries data. Some cables only charge.", "Wait a few seconds. The bar at the top changes to &quot;Radio connected&quot; by itself.")}</StackPanel>
<StackPanel {vis("ShowSilent")}>{steps("Look at the radio's screen. If it asks to allow USB debugging, choose Allow.", "If it asks nothing, check that USB debugging is on in the radio's settings.", "Unplug the cable, wait a few seconds and plug it in again.")}</StackPanel>
<Border {vis("Plugged")} Background="#16202B" CornerRadius="8" Padding="16" Margin="0,0,0,18"><UniformGrid Rows="1">{fact("Radio","KSUN ZL60")}{fact("Android","{Binding FactAndroid}")}{fact("OmniLink","{Binding FactVersion}")}{fact("Free space","{Binding FactFree}")}</UniformGrid></Border>
<Border {vis("ShowOtherKey")} BorderBrush="#FF9C8A" BorderThickness="1" CornerRadius="8" Padding="16" Margin="0,0,0,18"><StackPanel>
<TextBlock Text="This erases the accounts, channels and APRS settings on the radio" FontWeight="SemiBold" Foreground="#FFB3A5" TextWrapping="Wrap" Margin="0,0,0,8"/>
<TextBlock Text="The OmniLink on this radio is a different copy, so Android won't update it. It has to be removed first, and its settings go with it. Write down anything you need, passwords included." TextWrapping="Wrap" Margin="0,0,0,12"/>
<CheckBox IsChecked="{{Binding Understood}}" Content="I have what I need. Erase it and install the new one."/></StackPanel></Border>
<StackPanel {vis("ShowInstall")}><CheckBox IsChecked="{{Binding Trim}}" Margin="0,0,0,18"><TextBlock Text="Also turn off Zello and the built-in apps OmniLink doesn't need. You can turn them back on later." TextWrapping="Wrap"/></CheckBox>
<Button Content="{{Binding InstallLabel}}" Command="{{Binding Install}}" Style="{{StaticResource Main}}" HorizontalAlignment="Left"/></StackPanel>
<ItemsControl {vis("Installing")} ItemsSource="{{Binding Steps}}"><ItemsControl.ItemTemplate><DataTemplate><DockPanel Margin="0,0,0,10"><TextBlock Text="{{Binding State}}" Width="70" Foreground="{{Binding Ink}}"/><TextBlock Text="{{Binding Text}}" Foreground="{{Binding Ink}}" TextWrapping="Wrap"/></DockPanel></DataTemplate></ItemsControl.ItemTemplate></ItemsControl>
<WrapPanel {vis("ShowReady")}><Button Content="Edit AllStar accounts" Command="{{Binding GoAccounts}}" Style="{{StaticResource Main}}" Margin="0,0,10,10"/><Button Content="Install again, keep settings" Command="{{Binding Install}}" MinHeight="44" Margin="0,0,0,10"/></WrapPanel>
</StackPanel>'''

pages = radio + page('Blocked', '{Binding BlockedTitle}', '<TextBlock Text="{Binding BlockedText}" Style="{StaticResource Lead}"/><Button Content="Go to Radio" Command="{Binding GoRadio}" HorizontalAlignment="Left"/>')
pages += page('IsAccounts', 'AllStar accounts', f'''<WrapPanel Margin="0,0,0,12"><ListBox ItemsSource="{{Binding Accounts}}" SelectedItem="{{Binding Current}}" DisplayMemberPath="Label" Style="{{StaticResource Tabs}}" AutomationProperties.Name="Accounts"/><Button Content="Add account" Command="{{Binding AddAccount}}" Margin="0,0,0,8"/></WrapPanel>
<StackPanel {vis("HasAccount")}><UniformGrid Columns="3">{account}</UniformGrid><WrapPanel><Button Content="{{Binding DeleteLabel}}" Command="{{Binding DeleteAccount}}" Foreground="#FFB3A5" BorderBrush="#FF9C8A" Margin="0,0,14,0"/><TextBlock Text="Passwords go to the radio only. This PC never saves them." Foreground="#9FB0BF" VerticalAlignment="Center"/></WrapPanel></StackPanel>''')
pages += page('IsChannels', 'Channels', f'''<TextBlock Text="{{Binding ChannelText}}" Style="{{StaticResource Lead}}"/><ItemsControl ItemsSource="{{Binding Current.Channels}}" Focusable="False"><ItemsControl.ItemTemplate>{row}</ItemsControl.ItemTemplate></ItemsControl><Button {vis("HasAccount")} Content="Add channel" Command="{{Binding AddChannel}}" HorizontalAlignment="Left" Margin="0,6,0,0"/>''')
pages += page('IsWifi', 'WiFi', f'''<TextBlock Text="Type the network here instead of on the radio's keypad. OmniLink closes on the radio while it joins, then opens again." Style="{{StaticResource Lead}}"/><UniformGrid Columns="2">{field("Network name","Ssid","Exactly as the router shows it",max=32)}{field("Password","WifiPass","",True,63)}</UniformGrid><Button Content="Join network" Command="{{Binding JoinWifi}}" Style="{{StaticResource Main}}" HorizontalAlignment="Left" Margin="0,0,0,14"/><TextBlock Text="{{Binding WifiNote}}" Foreground="{{Binding WifiInk}}" TextWrapping="Wrap" AutomationProperties.LiveSetting="Polite"/>''')
pages += page('IsAprs', 'APRS and GPS', check('Aprs.On', 'Send my position to APRS', 'Other people can see where the radio is.') + check('Aprs.Smart', 'Smart beaconing', 'Sends more often when you move or turn.') + check('Aprs.PttBeacon', 'Send after PTT', 'Sends your position when you finish talking.') +
    f'''<UniformGrid Columns="2" Margin="0,6,0,0">{field("Callsign and SSID","Aprs.Call","Like W1AW-9. Ham calls only, GMRS calls can't go on APRS.",max=9)}{field("Passcode","Aprs.Pass","{Binding Aprs.PassHint}",True,5)}</UniformGrid><TextBlock Text="Send every" Margin="0,0,0,4"/><ListBox ItemsSource="{{Binding Intervals}}" SelectedItem="{{Binding Every}}" Style="{{StaticResource Tabs}}" AutomationProperties.Name="Send every"/>''')
pages += page('IsApps', 'Built-in apps', '''<TextBlock Text="The ZL60 has little memory, so turning these off helps OmniLink stay open. Nothing is deleted. Tick an app to turn it back on." Style="{StaticResource Lead}"/><ItemsControl ItemsSource="{Binding Apps}" Focusable="False"><ItemsControl.ItemTemplate><DataTemplate><Border BorderBrush="#2B3743" BorderThickness="0,0,0,1" Padding="0,10"><DockPanel><TextBlock DockPanel.Dock="Right" Text="{Binding State}" Foreground="#9FB0BF" Margin="0,0,16,0"/><CheckBox IsChecked="{Binding On}" Content="{Binding Label}"/></DockPanel></Border></DataTemplate></ItemsControl.ItemTemplate></ItemsControl><WrapPanel Margin="0,16,0,0"><Button Content="Turn all off" Command="{Binding AppsOff}" Margin="0,0,10,0"/><Button Content="Turn all back on" Command="{Binding AppsOn}"/></WrapPanel>''')

item = lambda pad, extra: f'''<Setter Property="ItemContainerStyle"><Setter.Value><Style TargetType="ListBoxItem"><Setter Property="Foreground" Value="#C3CFDA"/><Setter Property="Template"><Setter.Value><ControlTemplate TargetType="ListBoxItem"><Border x:Name="b" Background="Transparent" CornerRadius="6" Padding="{pad}" BorderThickness="1" {extra}><ContentPresenter VerticalAlignment="Center"/></Border><ControlTemplate.Triggers><Trigger Property="IsMouseOver" Value="True"><Setter TargetName="b" Property="Background" Value="#1D2935"/></Trigger><Trigger Property="IsSelected" Value="True"><Setter TargetName="b" Property="Background" Value="#2B3743"/><Setter TargetName="b" Property="BorderBrush" Value="#4FD8E8"/><Setter Property="Foreground" Value="White"/></Trigger><Trigger Property="IsKeyboardFocused" Value="True"><Setter TargetName="b" Property="BorderBrush" Value="White"/></Trigger></ControlTemplate.Triggers></ControlTemplate></Setter.Value></Setter></Style></Setter.Value></Setter>'''
listbase = '<Setter Property="Background" Value="Transparent"/><Setter Property="BorderThickness" Value="0"/><Setter Property="Padding" Value="0"/><Setter Property="ScrollViewer.HorizontalScrollBarVisibility" Value="Disabled"/>'
def button(bg, fg, extra=''):
    return f'''<Setter Property="Foreground" Value="{fg}"/><Setter Property="Background" Value="{bg}"/><Setter Property="BorderBrush" Value="#5B6D7E"/><Setter Property="MinHeight" Value="38"/><Setter Property="Padding" Value="16,0"/>{extra}<Setter Property="Template"><Setter.Value><ControlTemplate TargetType="Button"><Border x:Name="b" Background="{{TemplateBinding Background}}" BorderBrush="{{TemplateBinding BorderBrush}}" BorderThickness="1" CornerRadius="6" Padding="{{TemplateBinding Padding}}"><ContentPresenter HorizontalAlignment="Center" VerticalAlignment="Center"/></Border><ControlTemplate.Triggers><Trigger Property="IsMouseOver" Value="True"><Setter TargetName="b" Property="BorderBrush" Value="#4FD8E8"/></Trigger><Trigger Property="IsKeyboardFocused" Value="True"><Setter TargetName="b" Property="BorderBrush" Value="White"/></Trigger><Trigger Property="IsEnabled" Value="False"><Setter TargetName="b" Property="Opacity" Value="0.45"/></Trigger></ControlTemplate.Triggers></ControlTemplate></Setter.Value></Setter>'''
boxset = '<Setter Property="Background" Value="#0A0F15"/><Setter Property="Foreground" Value="#E6EDF3"/><Setter Property="CaretBrush" Value="#E6EDF3"/><Setter Property="BorderBrush" Value="#5B6D7E"/><Setter Property="Height" Value="38"/><Setter Property="Padding" Value="8,0"/><Setter Property="VerticalContentAlignment" Value="Center"/>'

xaml = f'''<Window xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation" xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml" xmlns:l="clr-namespace:OmniLinkZl60;assembly=ASSEMBLY"
 Title="OmniLink ZL60 Setup" Width="1080" Height="800" MinWidth="860" MinHeight="560" Background="#0E141C" Foreground="#E6EDF3" FontFamily="Segoe UI" FontSize="14.5" WindowStartupLocation="CenterScreen" UseLayoutRounding="True">
<Window.Resources>
<BooleanToVisibilityConverter x:Key="Vis"/>
<Style x:Key="H2" TargetType="TextBlock"><Setter Property="FontSize" Value="23"/><Setter Property="FontWeight" Value="SemiBold"/><Setter Property="Margin" Value="0,0,0,12"/><Setter Property="TextWrapping" Value="Wrap"/></Style>
<Style x:Key="Lead" TargetType="TextBlock"><Setter Property="Foreground" Value="#C3CFDA"/><Setter Property="TextWrapping" Value="Wrap"/><Setter Property="MaxWidth" Value="640"/><Setter Property="HorizontalAlignment" Value="Left"/><Setter Property="Margin" Value="0,0,0,18"/></Style>
<Style x:Key="Hint" TargetType="TextBlock"><Setter Property="Foreground" Value="#9FB0BF"/><Setter Property="FontSize" Value="12.5"/><Setter Property="TextWrapping" Value="Wrap"/><Setter Property="Margin" Value="0,4,0,0"/></Style>
<Style TargetType="TextBox">{boxset}</Style><Style TargetType="PasswordBox">{boxset}</Style>
<Style TargetType="CheckBox"><Setter Property="Foreground" Value="#E6EDF3"/><Setter Property="VerticalContentAlignment" Value="Center"/><Setter Property="Padding" Value="8,0,0,0"/></Style>
<Style TargetType="Button">{button("Transparent", "#E6EDF3")}</Style>
<Style x:Key="Main" TargetType="Button">{button("#FFB347", "#0E141C", '<Setter Property="FontWeight" Value="SemiBold"/>').replace('Value="38"','Value="44"').replace('Value="16,0"','Value="24,0"')}</Style>
<Style x:Key="Tabs" TargetType="ListBox">{listbase}<Setter Property="ItemsPanel"><Setter.Value><ItemsPanelTemplate><WrapPanel/></ItemsPanelTemplate></Setter.Value></Setter>{item("14,8",'BorderBrush="#5B6D7E" Margin="0,0,8,8"')}</Style>
<Style x:Key="Nav" TargetType="ListBox">{listbase}{item("14,11",'BorderBrush="Transparent" Margin="0,0,0,4"')}</Style>
</Window.Resources>
<DockPanel>
<Border DockPanel.Dock="Top" Background="{{Binding LinkBg}}" BorderBrush="{{Binding LinkInk}}" BorderThickness="0,0,0,1" Padding="20,14"><DockPanel>
<Grid Width="40" Height="40" Margin="0,0,16,0"><Ellipse Stroke="{{Binding LinkInk}}" StrokeThickness="3" Margin="1"/><Path Data="{{Binding LinkIcon}}" Stroke="{{Binding LinkInk}}" StrokeThickness="3" StrokeStartLineCap="Round" StrokeEndLineCap="Round" StrokeLineJoin="Round"/></Grid>
<StackPanel VerticalAlignment="Center"><TextBlock Text="{{Binding LinkText}}" FontSize="20" FontWeight="SemiBold" Foreground="{{Binding LinkInk}}" AutomationProperties.LiveSetting="Assertive"/><TextBlock Text="{{Binding LinkMore}}" TextWrapping="Wrap"/></StackPanel></DockPanel></Border>
<Border DockPanel.Dock="Bottom" Background="#16202B" BorderBrush="#2B3743" BorderThickness="0,1,0,0" Padding="20,12"><DockPanel>
<StackPanel DockPanel.Dock="Right" Orientation="Horizontal" Margin="16,0,0,0"><Button Content="Undo changes" Command="{{Binding Undo}}" MinHeight="44" Margin="0,0,10,0"/><Button Content="Send to radio" Command="{{Binding Send}}" Style="{{StaticResource Main}}"/></StackPanel>
<TextBlock Text="{{Binding FootText}}" Foreground="{{Binding FootInk}}" TextWrapping="Wrap" VerticalAlignment="Center" AutomationProperties.LiveSetting="Polite"/></DockPanel></Border>
<Border DockPanel.Dock="Left" Width="200" Background="#121A24" Padding="12"><ListBox ItemsSource="{{Binding Pages}}" SelectedIndex="{{Binding Page}}" Style="{{StaticResource Nav}}" AutomationProperties.Name="Sections"/></Border>
<ScrollViewer VerticalScrollBarVisibility="Auto" Focusable="False"><StackPanel Margin="24,22,10,22" IsEnabled="{{Binding Idle}}">{pages}</StackPanel></ScrollViewer>
</DockPanel></Window>'''
open('app/MainWindow.xaml', 'w', encoding='utf8', newline='\n').write(xaml)
