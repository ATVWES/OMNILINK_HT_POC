using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Management;
using System.Net.NetworkInformation;
using System.Reflection;
using System.Security.Cryptography;
using System.Threading;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Data;
using System.Windows.Markup;
using System.Windows.Threading;

[assembly: AssemblyTitle("OmniLink ZL60 Setup")]
[assembly: AssemblyProduct("OmniLink ZL60 Setup")]
[assembly: AssemblyVersion("0.1.0.0")]

namespace OmniLinkZl60
{
    /// <summary>Lets a password box be bound like a text box. The text stays in memory only.</summary>
    public static class Secret
    {
        public static readonly DependencyProperty TextProperty = DependencyProperty.RegisterAttached("Text", typeof(string), typeof(Secret),
            new FrameworkPropertyMetadata(null, FrameworkPropertyMetadataOptions.BindsTwoWayByDefault, (d, e) =>
            {
                var b = (PasswordBox)d;
                b.PasswordChanged -= Typed;
                if (b.Password != ((string)e.NewValue ?? "")) b.Password = (string)e.NewValue ?? "";
                b.PasswordChanged += Typed;
            }));
        static void Typed(object s, RoutedEventArgs e) { SetText((DependencyObject)s, ((PasswordBox)s).Password); }
        public static string GetText(DependencyObject d) { return (string)d.GetValue(TextProperty); }
        public static void SetText(DependencyObject d, string v) { d.SetCurrentValue(TextProperty, v); }
    }

    public static class Program
    {
        const int AdbPort = 5037;

        public static Window LoadWindow()
        {
            var me = Assembly.GetExecutingAssembly();
            using (var r = new StreamReader(me.GetManifestResourceStream("MainWindow.xaml")))
                return (Window)XamlReader.Parse(r.ReadToEnd().Replace("ASSEMBLY", me.GetName().Name));
        }

        /// <summary>Puts adb and the OmniLink package in a folder of this app's own. Done again only when the content differs.</summary>
        public static string Unpack()
        {
            var dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "OmniLinkZl60Setup");
            Directory.CreateDirectory(dir);
            var me = Assembly.GetExecutingAssembly();
            foreach (var name in new[] { "adb.exe", "AdbWinApi.dll", "AdbWinUsbApi.dll", "NOTICE.txt", "omnilink.apk" })
                using (var s = me.GetManifestResourceStream(name))
                {
                    var m = new MemoryStream(); s.CopyTo(m);
                    var file = Path.Combine(dir, name);
                    if (!File.Exists(file) || !Same(File.ReadAllBytes(file), m.ToArray())) File.WriteAllBytes(file, m.ToArray());
                }
            return dir;
        }

        static bool Same(byte[] a, byte[] b) { using (var h = SHA256.Create()) return a.Length == b.Length && h.ComputeHash(a).SequenceEqual(h.ComputeHash(b)); }

        /// <summary>Whether Windows sees the ZL60's USB id, even when adb gets no answer from it.</summary>
        public static bool UsbSeen()
        {
            try
            {
                using (var q = new ManagementObjectSearcher("SELECT DeviceID FROM Win32_PnPEntity WHERE Present = TRUE AND DeviceID LIKE 'USB\\\\VID[_]05C6&PID[_]9091%'"))
                    return q.Get().Count > 0;
            }
            catch (ManagementException) { return false; }
        }

        static bool ServerRunning() { return IPGlobalProperties.GetIPGlobalProperties().GetActiveTcpListeners().Any(e => e.Port == AdbPort); }

        [STAThread]
        public static void Main()
        {
            bool first;
            using (new Mutex(true, "OmniLinkZl60Setup", out first))
            {
                if (!first) { MessageBox.Show("OmniLink ZL60 Setup is already open.", "OmniLink ZL60 Setup"); return; }
                string dir;
                try { dir = Unpack(); }
                catch (Exception e) when (e is IOException || e is UnauthorizedAccessException)
                { MessageBox.Show("The app could not prepare its files. Restart the PC and try again.\n\n" + e.Message, "OmniLink ZL60 Setup"); return; }
                var adb = new Adb(Path.Combine(dir, "adb.exe"));
                var others = ServerRunning(); // another program's adb is left running when this app closes
                var vm = new ViewModel(new Radio(adb), Path.Combine(dir, "omnilink.apk"), UsbSeen);
                var w = LoadWindow();
                w.DataContext = vm;
                w.Closing += (s, e) =>
                {
                    if (vm.Busy) e.Cancel = MessageBox.Show("The app is still working on the radio. Close anyway?", w.Title, MessageBoxButton.YesNo, MessageBoxImage.Warning) != MessageBoxResult.Yes;
                    else if (vm.Dirty.Count > 0) e.Cancel = MessageBox.Show("Some changes were not sent to the radio. Close and lose them?", w.Title, MessageBoxButton.YesNo, MessageBoxImage.Warning) != MessageBoxResult.Yes;
                };
                var t = new DispatcherTimer { Interval = TimeSpan.FromSeconds(2) };
                t.Tick += async (s, e) => await vm.Poll();
                w.Loaded += async (s, e) => { t.Start(); await vm.Poll(); };
                new Application().Run(w);
                if (!others) adb.Run("kill-server", null, 5000);
            }
        }
    }
}
