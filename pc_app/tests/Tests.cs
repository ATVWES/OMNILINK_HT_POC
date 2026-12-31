// Drives the real screen and the real radio code against the pretend ZL60. Saves pictures of the pages.
using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using OmniLinkZl60;

public static class Tests
{
    static int failed; static string file, shots; static Window w; static ViewModel vm; static Radio radio;
    static readonly JavaScriptSerializer Js = new JavaScriptSerializer();
    static void Eq(string n, object a, object b) { var ok = Equals(a, b); if (!ok) failed++; Console.WriteLine((ok ? "ok   " : "FAIL ") + n + (ok ? "" : ": got <" + a + "> want <" + b + ">")); }
    static Dictionary<string, object> S { get { return Js.Deserialize<Dictionary<string, object>>(File.ReadAllText(file)); } }
    static void Set(string k, object v) { var s = S; s[k] = v; File.WriteAllText(file, Js.Serialize(s)); }
    static List<Dictionary<string, object>> Accounts() { return Js.Deserialize<List<Dictionary<string, object>>>((string)((Dictionary<string, object>)S["lite"])["accounts"]); }

    static void Reset(string version, params string[] devices)
    {
        var pk = AppGroup.All.SelectMany(g => g.Packages).Where(p => p != "com.qualcomm.embms").Concat(new[] { "android", "com.omnilink.ht" }).ToArray();
        var ch = "[{\"id\":\"2560\",\"name\":\"WIN System\"},{\"id\":\"2135\",\"name\":\"WAN System\"},{\"id\":\"2002\",\"name\":\"ASL Parrot\"}]";
        File.WriteAllText(file, Js.Serialize(new Dictionary<string, object> {
            { "devices", devices }, { "version", version }, { "lock", "" }, { "packages", pk }, { "off", new string[0] }, { "inbox", "" }, { "otherkey", false },
            { "lite", new Dictionary<string, object> { { "index", 0 }, { "accounts", version.Contains("lite") ?
                "[{\"name\":\"My node\",\"node\":\"12345\",\"host\":\"node.example.com\",\"port\":4569,\"intHost\":\"192.168.1.50\",\"intPort\":4569,\"username\":\"myuser\",\"password\":\"old&<secret>\",\"callerId\":\"N0CALL\",\"rxGain\":1,\"pttMode\":\"key\",\"channels\":" + ch + "}]" : "[]" } } },
            { "track", new Dictionary<string, object> { { "on", false }, { "smart", false }, { "every", 600 }, { "call", "" } } },
            { "inrange", "Home WiFi" }, { "wifipass", "pass word$1'\"" }, { "joined", "" }, { "typed", "" }, { "asked", "" } }));
        File.WriteAllText(file + ".log", "");
        radio = new Radio(new Adb(Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "fakeadb.exe"))) { Second = 1 };
        vm = new ViewModel(radio, file, () => false);
        w.DataContext = vm;
    }

    static void Shot(string name)
    {
        w.Dispatcher.Invoke(() => { }, DispatcherPriority.ApplicationIdle);
        var root = (FrameworkElement)w.Content;
        var b = new RenderTargetBitmap((int)root.ActualWidth, (int)root.ActualHeight, 96, 96, PixelFormats.Pbgra32);
        var v = new DrawingVisual();
        using (var c = v.RenderOpen()) { var r = new Rect(0, 0, root.ActualWidth, root.ActualHeight); c.DrawRectangle(w.Background, null, r); c.DrawRectangle(new VisualBrush(root), null, r); }
        b.Render(v);
        var e = new PngBitmapEncoder(); e.Frames.Add(BitmapFrame.Create(b));
        using (var f = File.Create(Path.Combine(shots, name + ".png"))) e.Save(f);
    }

    static async Task Installing()
    {
        Reset(""); await vm.Poll();
        Eq("no radio", vm.LinkText, "No radio found"); Shot("1-none");
        Set("devices", new[] { "AAA|unauthorized|" }); await vm.Poll(); Eq("silent", vm.LinkText, "Radio seen, but not answering"); Shot("2-silent");
        Set("devices", new[] { "PHONE|device|Pixel" }); await vm.Poll(); Eq("wrong", vm.LinkText, "This is not a ZL60"); Eq("wrong can't install", vm.Install.CanExecute(null), false);
        Set("devices", new[] { "AAA|device|ym_258", "BBB|device|ym_258" }); await vm.Poll(); Eq("two", vm.LinkText, "Two ZL60 radios found"); Eq("two can't install", vm.Install.CanExecute(null), false);

        Set("devices", new[] { "AAA|device|ym_258" }); await vm.Poll();
        Eq("connected", vm.LinkText, "Radio connected"); Eq("not installed", vm.RadioTitle, "This ZL60 is ready for OmniLink"); Eq("free", vm.FactFree, "1.7 GB"); Shot("3-new");
        vm.Page = 1; Eq("accounts blocked", vm.Blocked, true); Shot("4-blocked");
        var t = vm.InstallNow(); await Task.Delay(150); Shot("5-installing"); await t;
        Eq("installed", vm.FootText, "OmniLink is installed."); Eq("home", S["home"], "com.omnilink.ht/.HomeMenu"); Eq("ready", vm.ShowReady, true);
        Eq("zello off", vm.Apps.First(a => a.Label == "Zello").On, false); Eq("all off", vm.Apps.Any(a => a.On), false); Shot("6-ready");
        var log = File.ReadAllText(file + ".log"); Eq("zello off only after it opened", log.IndexOf("disable-user --user 0 com.loudtalks") > log.IndexOf("pidof"), true);

        Reset("1.7.5-lite1", "AAA|device|ym_258"); await vm.Poll(); Eq("old lite", vm.RadioTitle, "OmniLink needs an update"); Eq("update label", vm.InstallLabel, "Update OmniLink");
        vm.Trim = false; await vm.InstallNow(); Eq("kept accounts", vm.Accounts.Count, 1); Eq("apps left on", vm.Apps.All(a => a.On), true);
        Reset("1.7.5", "AAA|device|ym_258"); await vm.Poll(); Eq("normal version", vm.RadioTitle, "This radio has the normal OmniLink"); Shot("7-normal");

        Reset("1.1.0", "AAA|device|ym_258"); Set("otherkey", true); await vm.Poll(); await vm.InstallNow();
        Eq("other key", vm.ShowOtherKey, true); Eq("must tick", vm.Install.CanExecute(null), false); Eq("not erased", S["version"], "1.1.0"); Shot("8-otherkey");
        vm.Understood = true; await vm.InstallNow(); Eq("erased and installed", vm.ShowReady, true);
        Reset("", "AAA|device|ym_258"); Set("stuck", true); await vm.Poll(); await vm.InstallNow(); Eq("lock stuck", vm.FootText.StartsWith("The maker's install lock did not"), true); Eq("nothing installed", S["version"], "");
        Reset("", "AAA|device|ym_258"); Set("crash", true); await vm.Poll(); await vm.InstallNow(); Eq("did not stay open", vm.FootText.Contains("did not stay open"), true); Eq("zello left on", ((System.Collections.ICollection)S["off"]).Count, 0);

        Reset("1.7.5-lite5", "AAA|device|ym_258"); await vm.Poll(); vm.Apps[0].On = true; vm.Trim = true; await vm.InstallNow(); Eq("repeat install leaves apps on", vm.Apps.All(a => a.On), true);
    }

    static async Task Editing()
    {
        string log;
        Reset("1.7.5-lite5", "AAA|device|ym_258"); await vm.Poll(); Eq("read", vm.Accounts.Count, 1); Eq("clean", vm.Dirty.Count, 0); Eq("password not shown", vm.Current.Password, "");
        vm.Page = 1; Shot("9-accounts");
        vm.Current.Name = "Home & \"node\" é"; vm.Current.Channels[2].Name = "Parrot's"; vm.Up.Execute(vm.Current.Channels[2]);
        vm.Page = 2; Shot("10-channels"); Eq("dirty", string.Join(",", vm.Dirty), "accounts,channels");
        Set("devices", new string[0]); await vm.Poll(); Eq("lost", vm.LinkMore, "Plug it back in to continue. Your unsent changes are still here."); Eq("can't send", vm.Send.CanExecute(null), false); Shot("11-lost");
        Set("devices", new[] { "AAA|device|ym_258" }); await vm.Poll(); Eq("back, kept", vm.Current.Name, "Home & \"node\" é");
        await vm.SendNow(); Eq("sent", vm.FootText, "Saved on the radio: AllStar accounts, Channels.");
        var a1 = Accounts()[0]; Eq("name", a1["name"], "Home & \"node\" é"); Eq("old password kept", a1["password"], "old&<secret>"); Eq("rx gain kept", a1["rxGain"], 1);
        Eq("order", string.Join(",", ((System.Collections.IEnumerable)a1["channels"]).Cast<Dictionary<string, object>>().Select(c => c["id"])), "2560,2002,2135");

        vm.AddAccount.Execute(null); await vm.SendNow(); Eq("needs node", vm.FootText, "The new account needs a node number of 3 to 7 digits.");
        vm.Current.Node = "54321"; vm.Current.Username = "u2"; vm.Current.Host = "10.0.0.9"; await vm.SendNow(); Eq("needs password", vm.FootText, "54321 needs a password.");
        vm.Current.Password = "S3cret-Pw"; await vm.SendNow(); Eq("two accounts", Accounts().Count, 2); Eq("password box emptied", vm.Current.Password, ""); Eq("password sent", Accounts()[1]["password"], "S3cret-Pw");
        vm.Current = vm.Accounts[0]; vm.DeleteAccount.Execute(null); Eq("asks first", vm.Accounts.Count, 2); vm.DeleteAccount.Execute(null); await vm.SendNow();
        Eq("deleted the right one", Accounts().Single()["node"], "54321"); Eq("its password stayed", Accounts()[0]["password"], "S3cret-Pw");

        vm.Page = 4; vm.Aprs.On = true; await vm.SendNow(); Eq("aprs call", vm.FootText, "APRS needs your ham callsign.");
        vm.Aprs.Call = "wxyz123"; await vm.SendNow(); Eq("no gmrs", vm.FootText.StartsWith("Use your ham callsign"), true);
        vm.Aprs.Call = "w1aw-9"; vm.Aprs.Pass = "12345"; vm.Every = vm.Intervals.First(i => i.Seconds == 300); Shot("12-aprs"); await vm.SendNow();
        Eq("aprs sent", vm.FootText, "Saved on the radio: APRS."); var tr = (Dictionary<string, object>)S["track"]; Eq("aprs direct", tr["aprs"], "direct"); Eq("every", tr["every"], 300); Eq("pass", tr["pass"], "12345");

        vm.Page = 5; Shot("13-apps"); vm.Apps.First(a => a.Label == "Zello").On = false; await vm.SendNow(); Eq("apps", vm.FootText, "Saved on the radio: Built-in apps."); Eq("one off", ((System.Collections.ICollection)S["off"]).Count, 1);
        vm.Current.Name = "x"; vm.Undo.Execute(null); Eq("undo", vm.Dirty.Count, 0);
        Set("frozen", true); vm.Current.Name = "y"; await vm.SendNow(); Eq("not taken", vm.FootText.StartsWith("OmniLink did not take"), true); Eq("inbox wiped", S["inbox"], ""); Eq("change kept", vm.Dirty.Count, 1); Set("frozen", false);

        vm.Page = 3; vm.Ssid = "Home WiFi"; vm.WifiPass = "wrongpass"; await vm.JoinNow(); Eq("bad wifi password", vm.WifiNote, "The radio did not join Home WiFi. Check the password and try again.");
        vm.WifiPass = "pass word$1'\""; await vm.JoinNow(); Eq("joined", vm.WifiNote, "The radio joined Home WiFi and can reach the internet."); Eq("wifi box emptied", vm.WifiPass, ""); Shot("14-wifi");
        vm.Ssid = "Nowhere"; vm.WifiPass = "12345678"; await vm.JoinNow(); Eq("not in range", vm.WifiNote.StartsWith("The radio did not show a password box for Nowhere"), true);
        log = File.ReadAllText(file + ".log"); Eq("no secrets on command lines", new[] { "S3cret", "12345678", "pass word", "wrongpass" }.Any(log.Contains), false);

        vm.Current.Name = "z"; Set("devices", new[] { "CCC|device|ym_258" }); await vm.Poll(); Eq("another radio", vm.FootText, "This is a different radio, so the unsent changes were cleared.");
    }

    [STAThread]
    public static int Main(string[] a)
    {
        shots = a[0]; Directory.CreateDirectory(shots); file = Path.Combine(shots, "state.json");
        Environment.SetEnvironmentVariable("FAKE_ZL60", file);
        SynchronizationContext.SetSynchronizationContext(new DispatcherSynchronizationContext());
        w = Program.LoadWindow();
        w.WindowStartupLocation = WindowStartupLocation.Manual; w.Left = -4000; w.ShowActivated = false; w.ShowInTaskbar = false;
        System.Diagnostics.PresentationTraceSources.DataBindingSource.Listeners.Add(new System.Diagnostics.ConsoleTraceListener());
        System.Diagnostics.PresentationTraceSources.DataBindingSource.Switch.Level = System.Diagnostics.SourceLevels.Error;
        w.Show();
        var t = a[1] == "install" ? Installing() : Editing();
        t.ContinueWith(_ => w.Dispatcher.InvokeShutdown());
        Dispatcher.Run();
        if (t.IsFaulted) { Console.WriteLine("FAIL " + t.Exception.InnerException); failed++; }
        Console.WriteLine(failed + " failed"); return failed;
    }
}
