using System;
using System.Collections.Generic;
using System.Collections.ObjectModel;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Web.Script.Serialization;
using System.Xml.Linq;

namespace OmniLinkZl60
{
    /// <summary>A problem to show to the user as it is written.</summary>
    public class RadioException : Exception { public RadioException(string m) : base(m) { } }

    /// <summary>The OmniLink on the radio was signed with another key, so Android won't update it.</summary>
    public class OtherKeyException : RadioException { public OtherKeyException() : base("This radio has a different OmniLink. See the note above.") { } }

    public class Result
    {
        public int Code; public string Out = "", Err = "";
        public string All { get { return Out + Err; } }
    }

    /// <summary>Runs adb.exe. Commands and what is typed into them are never logged.</summary>
    public class Adb
    {
        readonly string exe;
        public Adb(string exe) { this.exe = exe; }

        public Result Run(string args, string input = null, int timeout = 30000)
        {
            var p = new Process();
            p.StartInfo = new ProcessStartInfo(exe, args)
            {
                UseShellExecute = false, CreateNoWindow = true, RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true,
                StandardOutputEncoding = Encoding.UTF8, StandardErrorEncoding = Encoding.UTF8
            };
            var o = new StringBuilder(); var e = new StringBuilder();
            var ended = new CountdownEvent(2);
            p.OutputDataReceived += (s, d) => { if (d.Data == null) ended.Signal(); else lock (o) o.Append(d.Data).Append('\n'); };
            p.ErrorDataReceived += (s, d) => { if (d.Data == null) ended.Signal(); else lock (e) e.Append(d.Data).Append('\n'); };
            using (p)
            {
                p.Start();
                p.BeginOutputReadLine(); p.BeginErrorReadLine();
                try
                {
                    if (input != null) { var b = new UTF8Encoding(false).GetBytes(input); p.StandardInput.BaseStream.Write(b, 0, b.Length); }
                    p.StandardInput.Close();
                }
                catch (IOException) { } // adb ended early; its exit code says why
                if (!p.WaitForExit(timeout))
                {
                    try { p.Kill(); } catch (InvalidOperationException) { }
                    return new Result { Code = -1, Err = "timeout" };
                }
                // The adb server it may have started can hold the pipes open, so don't wait for them forever.
                ended.Wait(2000);
                lock (o) lock (e) return new Result { Code = p.ExitCode, Out = o.ToString(), Err = e.ToString() };
            }
        }

        /// <summary>Quotes one argument the way Windows programs read their command line.</summary>
        public static string Arg(string s)
        {
            return "\"" + Regex.Replace(Regex.Replace(s, "(\\\\*)\"", "$1$1\\\""), "(\\\\+)$", "$1$1") + "\"";
        }
    }

    public class Seen { public string Serial, State; }

    public class RadioInfo
    {
        public string Serial, Android, Free, Version = "";
        public bool IsZl60;
        /// <summary>The number after "-lite", or 0 when OmniLink is missing or another edition.</summary>
        public int Lite { get { var m = Regex.Match(Version, @"-lite(\d+)$"); return m.Success ? int.Parse(m.Groups[1].Value) : 0; } }
    }

    public class AppGroup
    {
        public string Label; public string[] Packages;
        public AppGroup(string label, params string[] packages) { Label = label; Packages = packages; }
        public static readonly AppGroup[] All =
        {
            new AppGroup("Zello", "com.loudtalks"),
            new AppGroup("Voice prompts and text-to-speech", "com.iflytek.speechcloud", "com.svox.pico"),
            new AppGroup("Phone, contacts list and text messages", "com.android.dialer", "com.android.contacts", "com.android.mms"),
            new AppGroup("Cell carrier tools", "com.leadcore.carriers", "com.leadcore.qmservice", "com.qualcomm.qti.uceShimService", "com.qualcomm.embms"),
            new AppGroup("Android's spare home screen", "com.android.launcher3"),
            new AppGroup("Fitness sensor radio (ANT)", "com.dsi.ant.server"),
            new AppGroup("Home screen tips and lunar calendar", "com.android.protips", "com.qualcomm.qti.lunarinfo"),
        };
    }

    /// <summary>What the app does to a ZL60 over USB.</summary>
    public class Radio
    {
        public const string App = "com.omnilink.ht";
        /// <summary>The light version inside this app. Older ones are offered the update.</summary>
        public const int NeedLite = 5;
        const string Apk = "/data/local/tmp/omnilink.apk";
        readonly Adb adb;
        public Radio(Adb adb) { this.adb = adb; }
        /// <summary>Shortens the waits when testing.</summary>
        public int Second = 1000;

        static readonly JavaScriptSerializer Json = new JavaScriptSerializer { MaxJsonLength = 16 << 20 };

        public static string Q(string s) { return "'" + s.Replace("'", "'\\''") + "'"; }

        Result Shell(string serial, string command, string input = null, int timeout = 30000)
        {
            return adb.Run("-s " + Adb.Arg(serial) + " shell " + Adb.Arg(command), input, timeout);
        }

        string Must(string serial, string command, string problem, string input = null, int timeout = 30000)
        {
            var r = Shell(serial, command, input, timeout);
            if (r.Code != 0) throw new RadioException(problem);
            return r.Out;
        }

        // ---------- finding the radio ----------

        public List<Seen> Devices()
        {
            var r = adb.Run("devices", null, 20000);
            if (r.Code != 0) throw new RadioException("The USB helper could not start.");
            return r.Out.Split('\n').Select(l => l.Trim().Split('\t')).Where(f => f.Length == 2).Select(f => new Seen { Serial = f[0], State = f[1] }).ToList();
        }

        public RadioInfo Probe(string serial)
        {
            var r = Shell(serial, "for p in model name device brand manufacturer; do getprop ro.product.$p; done; echo ==; getprop ro.build.version.release; echo ==; " +
                "df /data | tail -1; echo ==; dumpsys package " + App + " | grep -m1 versionName=");
            var f = r.Out.Split(new[] { "==\n" }, StringSplitOptions.None);
            if (f.Length < 4) return null; // the cable went, or the radio is still starting
            var i = new RadioInfo { Serial = serial, IsZl60 = f[0].Split('\n').Any(l => l.Trim().Equals("ym_258", StringComparison.OrdinalIgnoreCase)), Android = f[1].Trim() };
            var df = Regex.Split(f[2].Trim(), @"\s+");
            long kb;
            i.Free = df.Length >= 4 && long.TryParse(df[3], out kb) ? (kb / 1048576.0).ToString("0.0") + " GB" : "Unknown";
            var v = Regex.Match(f[3], @"versionName=(\S+)");
            if (v.Success) i.Version = v.Groups[1].Value;
            return i;
        }

        // ---------- installing ----------

        public static List<string> Steps(bool erase, bool trim)
        {
            var l = new List<string> { "Check that this is a ZL60", "Turn off the maker's install lock (it comes back when the radio restarts)" };
            if (erase) l.Add("Remove the old OmniLink");
            l.Add("Copy OmniLink to the radio and install it");
            l.Add("Make OmniLink the home screen");
            l.Add("Open OmniLink and check that it stays open");
            if (trim) l.Add("Turn off Zello and the other unneeded apps");
            return l;
        }

        public void Install(string serial, string apk, bool erase, bool trim, Action<int> step)
        {
            var n = 0;
            step(n++);
            var info = Probe(serial);
            if (info == null) throw new RadioException("The radio stopped answering. Check the cable and try again.");
            if (!info.IsZl60) throw new RadioException("This is not a ZL60, so nothing was changed.");

            step(n++);
            Shell(serial, "setprop ro.build.install 1");
            if (Must(serial, "getprop ro.build.install", "The radio stopped answering. Check the cable and try again.").Trim() != "1")
                throw new RadioException("The maker's install lock did not turn off. Restart the radio and try again.");

            if (erase)
            {
                step(n++);
                if (!Shell(serial, "pm uninstall " + App, null, 90000).Out.Contains("Success") && Probe(serial)?.Version != "")
                    throw new RadioException("The old OmniLink could not be removed.");
            }

            step(n++);
            if (adb.Run("-s " + Adb.Arg(serial) + " push " + Adb.Arg(apk) + " " + Apk, null, 180000).Code != 0)
                throw new RadioException("OmniLink could not be copied to the radio. Check the cable and try again.");
            var r = Shell(serial, "pm install -r -d -g " + Apk, null, 240000);
            Shell(serial, "rm -f " + Apk);
            if (!r.All.Contains("Success"))
            {
                if (r.All.Contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE") || r.All.Contains("signatures do not match")) throw new OtherKeyException();
                if (r.All.Contains("INSUFFICIENT_STORAGE")) throw new RadioException("The radio is out of storage space.");
                if (r.All.IndexOf("restrict", StringComparison.OrdinalIgnoreCase) >= 0) throw new RadioException("The maker's install lock stopped the install. Restart the radio and try again.");
                throw new RadioException("The install did not finish. Check the cable and try again.");
            }

            step(n++);
            // GPS switch inside OmniLink; not fatal without it.
            Shell(serial, "pm grant " + App + " android.permission.WRITE_SECURE_SETTINGS");
            Must(serial, "run-as " + App + " pm enable " + App + "/.HomeMenu", "OmniLink is installed, but its home menu could not be turned on.");
            Must(serial, "cmd package set-home-activity " + App + "/.HomeMenu", "OmniLink is installed, but it could not be made the home screen.");

            step(n++);
            Open(serial);
            Thread.Sleep(4 * Second);
            var pid = Pid(serial);
            Thread.Sleep(4 * Second);
            if (pid == "" || Pid(serial) != pid) throw new RadioException("OmniLink is installed, but it did not stay open. Zello was left as it is. Restart the radio and open OmniLink.");

            if (trim)
            {
                step(n++);
                SetApps(serial, AppGroup.All.ToDictionary(g => g.Label, g => false));
            }
        }

        string Pid(string serial) { return Shell(serial, "pidof " + App).Out.Trim(); }

        void Open(string serial) { Shell(serial, "input keyevent 224; am start -n " + App + "/.MainActivity"); }

        // ---------- built-in apps ----------

        static HashSet<string> Packages(string text)
        {
            return new HashSet<string>(text.Split('\n').Select(l => l.Trim()).Where(l => l.StartsWith("package:")).Select(l => l.Substring(8)));
        }

        /// <summary>Which groups this radio has, and whether each is on.</summary>
        public Dictionary<string, bool> ReadApps(string serial)
        {
            const string problem = "The list of built-in apps could not be read.";
            var all = Packages(Must(serial, "pm list packages", problem));
            var off = Packages(Must(serial, "pm list packages -d", problem));
            return AppGroup.All.Where(g => g.Packages.Any(all.Contains)).ToDictionary(g => g.Label, g => g.Packages.Any(p => all.Contains(p) && !off.Contains(p)));
        }

        public void SetApps(string serial, Dictionary<string, bool> wanted)
        {
            var now = ReadApps(serial);
            foreach (var g in AppGroup.All.Where(g => now.ContainsKey(g.Label) && wanted.ContainsKey(g.Label) && wanted[g.Label] != now[g.Label]))
                foreach (var p in g.Packages)
                    Shell(serial, wanted[g.Label] ? "pm enable " + p : "pm disable-user --user 0 " + p); // not every radio has every package
            var after = ReadApps(serial);
            var bad = wanted.Where(w => after.ContainsKey(w.Key) && after[w.Key] != w.Value).Select(w => w.Key).ToList();
            if (bad.Count > 0) throw new RadioException("The radio did not change: " + string.Join(", ", bad) + ".");
        }

        // ---------- settings ----------

        public Settings Read(string serial)
        {
            const string problem = "OmniLink's settings could not be read.";
            var s = new Settings();
            var file = Must(serial, "run-as " + App + " sh -c 'cat shared_prefs/omnilink_lite.xml 2>/dev/null; echo; echo =====; cat shared_prefs/omnilink_track.xml 2>/dev/null; echo; echo =====; echo end'", problem)
                .Split(new[] { "=====\n" }, StringSplitOptions.None);
            if (file.Length < 3) throw new RadioException(problem);
            try
            {
                var lite = Prefs(file[0]);
                var n = 0;
                foreach (Dictionary<string, object> a in Json.Deserialize<List<Dictionary<string, object>>>(Get(lite, "accounts", "[]")))
                {
                    // The radio's app leaves out accounts that were never filled in; keep the same places as it has.
                    if (new[] { "node", "username", "host", "intHost" }.All(k => Str(a, k) == "")) continue;
                    var acc = new Account
                    {
                        Was = n++, WasNode = Str(a, "node"), WasUser = Str(a, "username"), Name = Str(a, "name"), Node = Str(a, "node"), Host = Str(a, "host"), Port = Str(a, "port", "4569"),
                        IntHost = Str(a, "intHost"), IntPort = Str(a, "intPort", "4569"), Username = Str(a, "username"), CallerId = Str(a, "callerId"),
                        HasPassword = Str(a, "password") != ""
                    };
                    object list;
                    if (a.TryGetValue("channels", out list) && list is System.Collections.IEnumerable)
                        foreach (var c in ((System.Collections.IEnumerable)list).OfType<Dictionary<string, object>>()) acc.Channels.Add(new Channel { Id = Str(c, "id"), Name = Str(c, "name") });
                    s.Accounts.Add(acc);
                }
                var t = Prefs(file[1]);
                s.Aprs = new Aprs
                {
                    On = Get(t, "on", "false") == "true" && Get(t, "aprs", "off") == "direct", Smart = Get(t, "smart", "true") == "true", PttBeacon = Get(t, "pttBeacon", "true") == "true",
                    Call = Get(t, "call", ""), HasPass = Get(t, "pass", "") != "", Every = int.Parse(Get(t, "every", "180"))
                };
            }
            catch (RadioException) { throw; }
            catch (Exception) { throw new RadioException(problem); } // no details: the text holds passwords
            s.Apps = ReadApps(serial);
            return s;
        }

        static Dictionary<string, string> Prefs(string xml)
        {
            if (xml.Trim() == "") return new Dictionary<string, string>();
            return XDocument.Parse(xml.Trim()).Root.Elements().ToDictionary(e => (string)e.Attribute("name"), e => (string)e.Attribute("value") ?? e.Value);
        }

        static string Get(Dictionary<string, string> d, string k, string other) { string v; return d.TryGetValue(k, out v) ? v : other; }
        static string Str(Dictionary<string, object> d, string k, string other = "") { object v; return d.TryGetValue(k, out v) && v != null ? Convert.ToString(v) : other; }

        /// <summary>Sends what changed, waits until OmniLink has taken it, and returns what the radio now holds.</summary>
        public Settings Save(string serial, Settings now, ICollection<string> changed)
        {
            var m = new Dictionary<string, object>();
            var accounts = changed.Contains("accounts") || changed.Contains("channels");
            if (accounts) m["accounts"] = now.Accounts.Select(a => a.ToRadio()).ToList();
            if (changed.Contains("aprs")) m["aprs"] = now.Aprs.ToRadio();
            if (m.Count > 0)
            {
                if (now.Aprs.On && changed.Contains("aprs"))
                    Shell(serial, "pm grant " + App + " android.permission.ACCESS_FINE_LOCATION; settings put secure location_providers_allowed +gps");
                Must(serial, "run-as " + App + " sh -c 'mkdir -p files && cat > files/inbox.tmp && mv files/inbox.tmp files/inbox.json'",
                    "The radio did not take the settings. Check the cable and try again.", Json.Serialize(m));
                Open(serial);
                var taken = false;
                for (var i = 0; i < 20 && !taken; i++)
                {
                    Thread.Sleep(Second);
                    var r = Shell(serial, "run-as " + App + " sh -c 'if [ -e files/inbox.json ]; then echo waiting; else echo taken; fi'");
                    taken = r.Out.Trim() == "taken";
                }
                if (!taken)
                {
                    Shell(serial, "run-as " + App + " rm -f files/inbox.json"); // it holds passwords
                    throw new RadioException("OmniLink did not take the settings. Open OmniLink on the radio and try again.");
                }
                Thread.Sleep(Second);
            }
            if (changed.Contains("apps")) SetApps(serial, now.Apps);
            var after = Read(serial);
            if (accounts && after.AccountsKey(true) != now.AccountsKey(true)) throw new RadioException("The radio did not keep the accounts as sent. Look at its screen, then try again.");
            if (changed.Contains("aprs") && after.Aprs.Key(true) != now.Aprs.Key(true)) throw new RadioException("The radio did not keep the APRS settings as sent. Look at its screen, then try again.");
            return after;
        }

        // ---------- WiFi, by typing into the radio's own WiFi screen ----------

        XElement[] Screen(string serial)
        {
            Shell(serial, "uiautomator dump /data/local/tmp/u.xml >/dev/null 2>&1");
            var x = Shell(serial, "cat /data/local/tmp/u.xml; rm -f /data/local/tmp/u.xml").Out;
            try { return XDocument.Parse(x.Trim()).Descendants("node").ToArray(); } catch (System.Xml.XmlException) { return new XElement[0]; }
        }

        static string At(XElement e, string k) { return (string)e.Attribute(k) ?? ""; }
        static XElement ById(XElement[] s, string id) { return s.FirstOrDefault(e => At(e, "resource-id") == id); }

        void Tap(string serial, XElement e)
        {
            var b = Regex.Matches(At(e, "bounds"), @"\d+").Cast<Match>().Select(m => int.Parse(m.Value)).ToArray();
            if (b.Length == 4) Shell(serial, "input tap " + (b[0] + b[2]) / 2 + " " + (b[1] + b[3]) / 2);
        }

        bool On(string serial, string ssid)
        {
            var o = Shell(serial, "dumpsys wifi | grep -E 'mNetworkInfo|mWifiInfo'").Out;
            return o.Contains("CONNECTED/CONNECTED") && (o.Contains("SSID: " + ssid + ",") || o.Contains("SSID: \"" + ssid + "\",") || o.Contains("extra: \"" + ssid + "\""));
        }

        /// <summary>Joins a network and returns what to tell the user.</summary>
        public string JoinWifi(string serial, string ssid, string password)
        {
            const string field = "com.android.settings:id/password";
            try
            {
                // OmniLink is closed meanwhile: with both open, this radio runs out of memory.
                Must(serial, "input keyevent 224; am force-stop " + App + "; am force-stop com.android.settings; am start -a android.settings.WIFI_SETTINGS --es wifi_start_connect_ssid " + Q(ssid) + " >/dev/null",
                    "The radio stopped answering. Check the cable and try again.");
                Thread.Sleep(4 * Second);
                var box = ById(Screen(serial), field);
                // Already saved on the radio: hold the middle key on its row to get the password box again.
                for (var i = 0; i < 8 && box == null; i++)
                {
                    var row = Screen(serial).Any(e => At(e, "focused") == "true" && At(e, "content-desc").StartsWith(ssid + ","));
                    Shell(serial, row ? "input keyevent --longpress 23" : "input keyevent 20");
                    if (row) { Thread.Sleep(2 * Second); box = ById(Screen(serial), field); }
                }
                if (box == null) throw new RadioException("The radio did not show a password box for " + ssid + ". Check the name, and that the network is in range.");

                var typed = false;
                for (var i = 0; i < 3 && !typed; i++)
                {
                    box = ById(Screen(serial), field);
                    if (box == null) break;
                    Tap(serial, box);
                    Thread.Sleep(Second);
                    Shell(serial, "input keyevent 123 " + string.Join(" ", Enumerable.Repeat("67", 64)));
                    // Through standard input, so it never shows in a command line on the PC.
                    Shell(serial, "IFS=; set -f; read -r p; input text \"$p\"", password + "\n");
                    Thread.Sleep(Second);
                    // Count the dots to be sure all of it arrived and nothing else did.
                    box = ById(Screen(serial), field);
                    typed = box != null && At(box, "text").Length == password.Length && At(box, "text") != "(unchanged)";
                }
                if (!typed) throw new RadioException("The password did not reach the radio correctly, so nothing was saved. Try again without pressing anything on the radio.");
                var ok = ById(Screen(serial), "android:id/button1");
                if (ok != null && At(ok, "enabled") == "true") Tap(serial, ok); else Shell(serial, "input keyevent 66");
                for (var i = 0; i < 12; i++)
                {
                    Thread.Sleep(3 * Second);
                    if (!On(serial, ssid)) continue;
                    var net = Shell(serial, "ping -c 2 -W 3 1.1.1.1", null, 20000).Code == 0;
                    return "The radio joined " + ssid + (net ? " and can reach the internet." : ", but it can't reach the internet through it.");
                }
                throw new RadioException("The radio did not join " + ssid + ". Check the password and try again.");
            }
            finally { Open(serial); }
        }
    }
}
