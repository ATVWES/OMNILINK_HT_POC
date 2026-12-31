// A pretend adb with a pretend ZL60 behind it. Its state is a JSON file, so tests can set it up and look at it.
using System;
using System.Collections;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Web.Script.Serialization;
using System.Xml.Linq;

public static class FakeAdb
{
    static Dictionary<string, object> S;
    static string Str(string k) { object v; return S.TryGetValue(k, out v) && v != null ? v.ToString() : ""; }
    static bool Yes(string k) { return Str(k) == "True"; }
    static List<string> List(string k) { return ((IEnumerable)S[k]).Cast<object>().Select(x => x.ToString()).ToList(); }

    public static int Main(string[] a)
    {
        Console.OutputEncoding = new UTF8Encoding(false);
        var file = Environment.GetEnvironmentVariable("FAKE_ZL60");
        var js = new JavaScriptSerializer();
        using (var m = new Mutex(false, "FakeZl60" + file.GetHashCode()))
        {
            m.WaitOne();
            try
            {
                S = js.Deserialize<Dictionary<string, object>>(File.ReadAllText(file));
                File.AppendAllText(file + ".log", string.Join(" ", a) + "\n");
                var code = Run(a);
                File.WriteAllText(file, js.Serialize(S));
                return code;
            }
            finally { m.ReleaseMutex(); }
        }
    }

    static int Run(string[] a)
    {
        var devs = List("devices"); // serial|state|model
        if (a[0] == "devices") { Console.Write("List of devices attached\n" + string.Concat(devs.Select(d => d.Split('|')[0] + "\t" + d.Split('|')[1] + "\n")) + "\n"); return 0; }
        if (a[0] == "kill-server") return 0;
        var dev = devs.FirstOrDefault(d => d.StartsWith(a[1] + "|device|"));
        if (dev == null) { Console.Error.Write("error: device '" + a[1] + "' not found\n"); return 1; }
        if (a[2] == "push") { S["pushed"] = new FileInfo(a[3]).Length; return 0; }
        var input = Console.IsInputRedirected ? new StreamReader(Console.OpenStandardInput(), new UTF8Encoding(false)).ReadToEnd() : "";
        return Shell(a[3], dev.Split('|')[2], input);
    }

    static string Prefs(string k)
    {
        if (!S.ContainsKey(k) || Str("version") == "") return "";
        var d = (Dictionary<string, object>)S[k];
        return "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n" + new XElement("map", d.Select(p =>
            p.Value is bool ? new XElement("boolean", new XAttribute("name", p.Key), new XAttribute("value", p.Value.ToString().ToLower())) :
            p.Value is int ? new XElement("int", new XAttribute("name", p.Key), new XAttribute("value", p.Value)) :
            new XElement("string", new XAttribute("name", p.Key), p.Value))) + "\n";
    }

    static void TakeInbox()
    {
        if (Str("inbox") == "" || Yes("frozen")) return;
        var js = new JavaScriptSerializer();
        var o = js.Deserialize<Dictionary<string, object>>(Str("inbox"));
        S["inbox"] = "";
        var lite = (Dictionary<string, object>)S["lite"];
        if (o.ContainsKey("accounts"))
        {
            var old = js.Deserialize<List<Dictionary<string, object>>>((string)lite["accounts"]);
            var list = new List<Dictionary<string, object>>();
            foreach (var n in ((IEnumerable)o["accounts"]).Cast<Dictionary<string, object>>())
            {
                var was = (int)n["was"];
                var b = was < 0 ? new Dictionary<string, object> { { "pttMode", "key" }, { "rxGain", 0 } } : new Dictionary<string, object>(old[was]);
                foreach (var k in n.Keys.Where(k => !k.StartsWith("was"))) b[k] = n[k];
                list.Add(b);
            }
            lite["accounts"] = js.Serialize(list);
        }
        if (o.ContainsKey("aprs")) foreach (var p in (Dictionary<string, object>)o["aprs"]) ((Dictionary<string, object>)S["track"])[p.Key] = p.Value;
    }

    static int Shell(string c, string model, string input)
    {
        if (c.StartsWith("for p in model"))
        {
            Console.Write(model + "\nELINK\nELINK\nELINK\nELINK\n==\n8.1.0\n==\n/dev/block/dm-0 5000000 3200000 1782579 65% /data\n==\n" + (Str("version") != "" ? "    versionName=" + Str("version") + "\n" : ""));
            return Str("version") != "" ? 0 : 1;
        }
        if (c == "setprop ro.build.install 1") { if (!Yes("stuck")) S["lock"] = "1"; return 0; }
        if (c == "getprop ro.build.install") { Console.Write(Str("lock") + "\n"); return 0; }
        if (c == "pm uninstall com.omnilink.ht") { S["version"] = ""; S["otherkey"] = false; ((Dictionary<string, object>)S["lite"])["accounts"] = "[]"; Console.Write("Success\n"); return 0; }
        if (c.StartsWith("pm install "))
        {
            if (Str("lock") != "1") { Console.Write("Failure [Restrict installation applications]\n"); return 1; }
            if (Yes("otherkey")) { Console.Write("Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: Package com.omnilink.ht signatures do not match the previously installed version; ignoring!]\n"); return 1; }
            S["version"] = "1.7.5-lite5"; Console.Write("Success\n"); return 0;
        }
        if (c.StartsWith("run-as com.omnilink.ht pm enable")) { S["menu"] = true; return 0; }
        if (c.StartsWith("cmd package set-home-activity")) { S["home"] = c.Split(' ').Last(); Console.Write("Success\n"); return 0; }
        if (c.StartsWith("pidof")) { if (Yes("crash")) return 1; Console.Write("4321\n"); return 0; }
        if (c == "pm list packages") { Console.Write(string.Concat(List("packages").Select(p => "package:" + p + "\n"))); return 0; }
        if (c == "pm list packages -d") { Console.Write(string.Concat(List("off").Select(p => "package:" + p + "\n"))); return 0; }
        if (c.StartsWith("pm disable-user --user 0 ") || c.StartsWith("pm enable "))
        {
            var p = c.Split(' ').Last(); var off = List("off");
            if (!List("packages").Contains(p)) { Console.Error.Write("Error: java.lang.IllegalArgumentException: Unknown package: " + p + "\n"); return 1; }
            if (c.StartsWith("pm enable")) off.Remove(p); else if (!off.Contains(p)) off.Add(p);
            S["off"] = off; return 0;
        }
        if (c.Contains("cat shared_prefs/omnilink_lite.xml")) { if (Str("version") == "") return 1; Console.Write(Prefs("lite") + "\n=====\n" + Prefs("track") + "\n=====\nend\n"); return 0; }
        if (c.Contains("cat > files/inbox.tmp")) { S["inbox"] = input; return 0; }
        if (c.Contains("if [ -e files/inbox.json ]")) { Console.Write(Str("inbox") != "" ? "waiting\n" : "taken\n"); return 0; }
        if (c.Contains("rm -f files/inbox.json")) { S["inbox"] = ""; return 0; }
        if (c.Contains("am start -n com.omnilink.ht/.MainActivity")) { TakeInbox(); return 0; }
        // WiFi
        var w = Regex.Match(c, "wifi_start_connect_ssid '([^']*)'");
        if (w.Success) { S["asked"] = w.Groups[1].Value; S["typed"] = ""; return 0; }
        if (c.StartsWith("cat /data/local/tmp/u.xml"))
        {
            var box = Str("asked") == Str("inrange") ? "<node resource-id=\"com.android.settings:id/password\" text=\"" + new string('\u2022', Str("typed").Length) + "\" bounds=\"[10,40][150,60]\"/><node resource-id=\"android:id/button1\" enabled=\"true\" bounds=\"[90,100][150,120]\"/>" : "<node focused=\"true\" content-desc=\"Other,Wifi\"/>";
            Console.Write("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation=\"0\">" + box + "</hierarchy>"); return 0;
        }
        if (c.StartsWith("IFS=")) { S["typed"] = input.TrimEnd('\n'); return 0; }
        if (c == "input tap 120 110") { S["joined"] = Str("typed") == Str("wifipass") ? Str("asked") : ""; return 0; }
        if (c.StartsWith("dumpsys wifi"))
        {
            Console.Write(Str("joined") != "" ? "mNetworkInfo [type: WIFI[], state: CONNECTED/CONNECTED, reason: (unspecified), extra: \"" + Str("joined") + "\"]\nmWifiInfo SSID: " + Str("joined") + ", BSSID: 00:00:00:00:00:00\n"
                : "mNetworkInfo [type: WIFI[], state: DISCONNECTED/DISCONNECTED, extra: <unknown ssid>]\n"); return 0;
        }
        if (Regex.IsMatch(c, "^(pm grant|rm -f|input |uiautomator|ping)")) return 0;
        Console.Error.Write("fake: unknown command " + c + "\n"); return 127;
    }
}
