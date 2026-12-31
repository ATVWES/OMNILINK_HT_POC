using System;
using System.Collections.Generic;
using System.Collections.ObjectModel;
using System.Linq;
using System.Threading.Tasks;
using System.Windows.Input;
using System.Windows.Media;

namespace OmniLinkZl60
{
    public class Command : ICommand
    {
        readonly Action<object> run; readonly Func<bool> can;
        public Command(Action<object> run, Func<bool> can = null) { this.run = run; this.can = can; }
        public bool CanExecute(object p) { return can == null || can(); }
        public void Execute(object p) { if (CanExecute(p)) run(p); }
        public event EventHandler CanExecuteChanged;
        public void Refresh() { CanExecuteChanged?.Invoke(this, EventArgs.Empty); }
    }

    public class Step { public string Text { get; set; } public string State { get; set; } public Brush Ink { get; set; } }
    public class AppRow : Obs
    {
        bool on; public string Label { get; set; } public Action Edited;
        public bool On { get { return on; } set { on = value; Changed(); Edited?.Invoke(); } }
        public string State { get { return on ? "On" : "Off"; } }
        public void Load(bool v) { on = v; Changed(); }
    }
    public class Interval { public int Seconds; public override string ToString() { return Seconds % 60 == 0 ? Seconds / 60 + " min" : Seconds + " sec"; } }

    public enum Link { None, Silent, Wrong, Two, Checking, Ok, Lost }

    public class ViewModel : Obs
    {
        static Brush B(string c) { var b = (Brush)new BrushConverter().ConvertFromString(c); b.Freeze(); return b; }
        public static readonly Brush Cyan = B("#4FD8E8"), Amber = B("#FFB347"), Red = B("#FFB3A5"), Grey = B("#9FB0BF"), Pale = B("#C3CFDA");
        static readonly Brush CyanBg = B("#10282F"), AmberBg = B("#2A2215"), RedBg = B("#321D1B"), Panel = B("#16202B");
        static readonly Dictionary<string, string> Names = new Dictionary<string, string> { { "accounts", "AllStar accounts" }, { "channels", "Channels" }, { "aprs", "APRS" }, { "apps", "Built-in apps" } };

        readonly Radio radio; readonly string apk; readonly Func<bool> usbSeen;
        readonly List<Command> commands = new List<Command>();
        Command Cmd(Action<object> run, Func<bool> can = null) { var c = new Command(run, can); commands.Add(c); return c; }

        public Link Link { get; private set; } = Link.None;
        public RadioInfo Info { get; private set; }
        Settings saved; Settings now;
        int step = -1; bool eraseNow, trimNow; bool polling;
        string working = "", note = "", error = "";

        public ViewModel(Radio radio, string apk, Func<bool> usbSeen)
        {
            this.radio = radio; this.apk = apk; this.usbSeen = usbSeen;
            foreach (var p in new[] { "Radio", "AllStar accounts", "Channels", "WiFi", "APRS and GPS", "Built-in apps" }) Pages.Add(p);
            GoRadio = Cmd(_ => Page = 0);
            GoAccounts = Cmd(_ => Page = 1);
            Install = Cmd(_ => { var t = InstallNow(); }, () => Link == Link.Ok && !Busy && (!OtherKey || Understood));
            AddAccount = Cmd(_ => { var a = new Account(); Watch(a); Accounts.Add(a); Current = a; Edited(); });
            DeleteAccount = Cmd(_ => { if (!sure) { sure = true; Refresh(); return; } Accounts.Remove(Current); Current = Accounts.FirstOrDefault(); Edited(); });
            AddChannel = Cmd(_ => { var c = new Channel(); Watch(c); Current.Channels.Add(c); Edited(); });
            Up = Cmd(c => Move((Channel)c, -1)); Down = Cmd(c => Move((Channel)c, 1));
            RemoveChannel = Cmd(c => { Current.Channels.Remove((Channel)c); Edited(); });
            JoinWifi = Cmd(_ => { var t = JoinNow(); }, () => Link == Link.Ok && !Busy && Ssid.Trim() != "" && WifiPass.Length >= 8 && WifiPass.Length <= 63);
            AppsOff = Cmd(_ => { foreach (var a in Apps) a.On = false; }); AppsOn = Cmd(_ => { foreach (var a in Apps) a.On = true; });
            Undo = Cmd(_ => { Load(saved.Clone()); note = error = ""; Refresh(); }, () => !Busy && Dirty.Count > 0);
            Send = Cmd(_ => { var t = SendNow(); }, () => Link == Link.Ok && !Busy && Dirty.Count > 0);
        }

        public Command GoRadio { get; } public Command GoAccounts { get; } public Command Install { get; } public Command AddAccount { get; } public Command DeleteAccount { get; }
        public Command AddChannel { get; } public Command Up { get; } public Command Down { get; } public Command RemoveChannel { get; } public Command JoinWifi { get; }
        public Command AppsOff { get; } public Command AppsOn { get; } public Command Undo { get; } public Command Send { get; }

        void Refresh() { Changed(); foreach (var c in commands) c.Refresh(); }

        // ---------- pages ----------

        public ObservableCollection<string> Pages { get; } = new ObservableCollection<string>();
        int page; public int Page { get { return page; } set { if (value < 0) return; page = value; sure = false; Refresh(); } }
        public bool Busy { get { return working != ""; } }
        public bool Idle { get { return !Busy; } }
        /// <summary>Settings are loaded; they stay on screen when the cable comes out.</summary>
        public bool Ready { get { return now != null && step < 0; } }
        public bool Blocked { get { return page > 0 && !Ready; } }
        public string BlockedTitle { get { return step >= 0 ? "Installing now" : Link == Link.Ok && !Busy ? "Install OmniLink first" : Link == Link.Ok || Link == Link.Checking ? "Reading the radio" : "Plug in your ZL60 first"; } }
        public string BlockedText { get { return step >= 0 ? "You can change settings as soon as it is done." : Link == Link.Ok && !Busy ? "These settings live inside OmniLink, so it has to be on the radio before you can change them." : "The app reads the settings from the radio, so it needs to be connected."; } }
        public bool IsRadio { get { return page == 0; } }
        public bool IsAccounts { get { return page == 1 && Ready; } }
        public bool IsChannels { get { return page == 2 && Ready; } }
        public bool IsWifi { get { return page == 3 && Ready; } }
        public bool IsAprs { get { return page == 4 && Ready; } }
        public bool IsApps { get { return page == 5 && Ready; } }

        // ---------- the connection bar ----------

        object[] Bar()
        {
            const string tick = "M12,21 L18,27 L29,14", cross = "M14,14 L26,26 M26,14 L14,26", wait = "M20,11 L20,21 L26,25", bang = "M20,11 L20,22 M20,28 L20,28.5";
            if (step >= 0) return new object[] { "Radio connected, installing", "Keep the cable in until this says it is done.", Amber, AmberBg, wait };
            switch (Link)
            {
                case Link.Ok: return Busy ? new object[] { "Radio connected, working", working, Amber, AmberBg, wait } : new object[] { "Radio connected", "KSUN ZL60 found and answering. Serial " + Info.Serial + ".", Cyan, CyanBg, tick };
                case Link.Checking: return new object[] { "Radio found, checking it", "This takes a few seconds.", Amber, AmberBg, wait };
                case Link.Silent: return new object[] { "Radio seen, but not answering", "The PC sees it on USB but can't talk to it yet.", Amber, AmberBg, bang };
                case Link.Wrong: return new object[] { "This is not a ZL60", "Something else is plugged in. The app won't change anything on it.", Red, RedBg, bang };
                case Link.Two: return new object[] { "Two ZL60 radios found", "Unplug one so the right radio gets changed.", Red, RedBg, bang };
                case Link.Lost: return new object[] { "Radio disconnected", Dirty.Count > 0 ? "Plug it back in to continue. Your unsent changes are still here." : "Plug it back in to continue.", Red, RedBg, cross };
                default: return new object[] { "No radio found", "Plug the ZL60 into this PC with a USB data cable.", Pale, Panel, cross };
            }
        }
        public string LinkText { get { return (string)Bar()[0]; } }
        public string LinkMore { get { return (string)Bar()[1]; } }
        public Brush LinkInk { get { return (Brush)Bar()[2]; } }
        public Brush LinkBg { get { return (Brush)Bar()[3]; } }
        public Geometry LinkIcon { get { return Geometry.Parse((string)Bar()[4]); } }

        // ---------- the Radio page ----------

        public bool Plugged { get { return Link == Link.Ok && Info != null; } }
        public bool ShowNone { get { return Link == Link.None; } }
        public bool ShowSilent { get { return Link == Link.Silent; } }
        public bool Installing { get { return step >= 0; } }
        public bool OtherKey { get; private set; }
        public bool ShowOtherKey { get { return OtherKey && Plugged && !Installing; } }
        bool understood; public bool Understood { get { return understood; } set { understood = value; Refresh(); } }
        bool trim = true; public bool Trim { get { return trim; } set { trim = value; Refresh(); } }
        bool Good { get { return Info != null && Info.Lite >= Radio.NeedLite; } }
        public bool ShowInstall { get { return Plugged && !Installing && !(Good && now != null); } }
        public bool ShowReady { get { return Plugged && !Installing && Good && now != null; } }
        public string InstallLabel { get { return OtherKey ? "Erase and install" : Info != null && Info.Lite > 0 ? "Update OmniLink" : "Install OmniLink"; } }
        public string RadioTitle
        {
            get
            {
                if (Installing) return "Installing OmniLink";
                switch (Link)
                {
                    case Link.None: return "Plug in your ZL60";
                    case Link.Silent: return "Get the radio to answer";
                    case Link.Wrong: return "Unplug this and connect your ZL60";
                    case Link.Two: return "Unplug one of the radios";
                    case Link.Lost: return "Waiting for the radio";
                    case Link.Checking: return "Checking the radio";
                }
                if (OtherKey) return "This radio has a different OmniLink";
                if (Good) return "OmniLink is on this radio";
                return Info.Version == "" ? "This ZL60 is ready for OmniLink" : Info.Lite > 0 ? "OmniLink needs an update" : "This radio has the normal OmniLink";
            }
        }
        public string RadioText
        {
            get
            {
                if (Installing) return "Leave the cable in and don't press anything on the radio.";
                switch (Link)
                {
                    case Link.None: return "The app looks for the radio over USB. Nothing needs to be typed on the radio.";
                    case Link.Silent: return "Try these in order. The bar at the top changes to \"Radio connected\" when it works.";
                    case Link.Wrong: return "This app is made for the KSUN ZL60 only. If this is a ZL60, the app doesn't recognize its model yet.";
                    case Link.Two: return "The app works with one ZL60 at a time.";
                    case Link.Lost: return "Check both ends of the cable and that the radio is still on. The bar at the top changes to \"Radio connected\" when it is back.";
                    case Link.Checking: return "Finding out which radio this is and what is on it.";
                }
                if (OtherKey) return "It can be replaced, but read this first.";
                if (Good) return now == null ? "Its settings could not be read. Install it again to repair it. Your settings are kept." : "Pick a section to change its settings. Nothing changes on the radio until you press Send to radio.";
                if (Info.Version == "") return "One button does the whole install, including the maker's install lock. It takes a few minutes. Leave the cable in.";
                return Info.Lite > 0 ? "This app has a newer OmniLink, which is needed to change settings from the PC. The update keeps your accounts, channels and APRS settings."
                    : "The ZL60 needs the light version because it has little memory. Accounts from the normal version don't carry over, so you enter them again here.";
            }
        }
        public string FactAndroid { get { return Info?.Android; } }
        public string FactVersion { get { return string.IsNullOrEmpty(Info?.Version) ? "Not installed" : Info.Version; } }
        public string FactFree { get { return Info?.Free; } }
        public List<Step> Steps
        {
            get { return Radio.Steps(eraseNow, trimNow).Select((t, i) => new Step { Text = t, State = i < step ? "Done" : i == step ? "Now" : "Waiting", Ink = i < step ? Cyan : i == step ? Amber : Grey }).ToList(); }
        }

        // ---------- settings ----------

        public ObservableCollection<Account> Accounts { get; } = new ObservableCollection<Account>();
        Account current; bool sure, loading;
        public Account Current { get { return current; } set { if (value == null && Accounts.Count > 0) return; current = value; sure = false; Refresh(); } }
        public bool HasAccount { get { return current != null; } }
        public string DeleteLabel { get { return sure ? "Press again to delete" : "Delete account"; } }
        public string ChannelText
        {
            get
            {
                return current == null ? "Add an AllStar account first. Each account has its own channels."
                    : "These belong to " + (current.Label == "New account" ? "the new account" : current.Label) + ". The radio's channel buttons go through them in this order.";
            }
        }
        public Aprs Aprs { get; private set; } = new Aprs();
        public List<Interval> Intervals { get; private set; } = new List<Interval>();
        public Interval Every { get { return Intervals.FirstOrDefault(i => i.Seconds == Aprs.Every); } set { if (value != null) { Aprs.Every = value.Seconds; } } }
        public ObservableCollection<AppRow> Apps { get; } = new ObservableCollection<AppRow>();
        string ssid = "", wifiPass = "", wifiNote = ""; Brush wifiInk = Pale;
        public string Ssid { get { return ssid; } set { ssid = value; wifiNote = ""; Refresh(); } }
        public string WifiPass { get { return wifiPass; } set { wifiPass = value; if (value != "") wifiNote = ""; Refresh(); } }
        public string WifiNote { get { return wifiNote != "" ? wifiNote : "WiFi passwords have 8 to 63 characters. Networks without a password can't be joined from here."; } }
        public Brush WifiInk { get { return wifiNote != "" ? wifiInk : Pale; } }

        void Watch(Obs o) { o.PropertyChanged += (s, e) => Edited(); }

        void Edited()
        {
            if (loading) return;
            foreach (var a in Accounts) for (var i = 0; i < a.Channels.Count; i++) if (a.Channels[i].Number != i + 1) { a.Channels[i].Number = i + 1; loading = true; a.Channels[i].Changed(); loading = false; }
            note = error = ""; sure = false;
            Refresh();
        }

        void Move(Channel c, int by)
        {
            var l = Current.Channels; var i = l.IndexOf(c);
            if (i + by >= 0 && i + by < l.Count) { l.Move(i, i + by); Edited(); }
        }

        void Load(Settings s)
        {
            loading = true;
            now = s;
            var at = Math.Max(0, Accounts.IndexOf(current));
            current = null;
            Accounts.Clear(); Apps.Clear();
            if (s != null)
            {
                foreach (var a in s.Accounts)
                {
                    Watch(a);
                    for (var i = 0; i < a.Channels.Count; i++) { a.Channels[i].Number = i + 1; Watch(a.Channels[i]); }
                    Accounts.Add(a);
                }
                Aprs = s.Aprs; Watch(Aprs);
                Intervals = new[] { 60, 120, 180, 300, 600, 900 }.Union(new[] { Aprs.Every }).OrderBy(x => x).Select(x => new Interval { Seconds = x }).ToList();
                foreach (var a in s.Apps) { var r = new AppRow { Label = a.Key, Edited = Edited }; r.Load(a.Value); Apps.Add(r); }
                current = at < Accounts.Count ? Accounts[at] : Accounts.FirstOrDefault();
            }
            loading = false;
            Refresh();
        }

        /// <summary>The settings as they stand on the screen.</summary>
        Settings Shown() { return new Settings { Accounts = Accounts.ToList(), Aprs = Aprs, Apps = Apps.ToDictionary(a => a.Label, a => a.On) }; }
        public List<string> Dirty { get { return now == null || saved == null || loading ? new List<string>() : Shown().Differences(saved); } }
        public string FootText { get { return error != "" ? error : Busy && step < 0 ? working : Dirty.Count > 0 ? "Not sent yet: " + string.Join(", ", Dirty.Select(d => Names[d])) : note != "" ? note : "No changes to send"; } }
        public Brush FootInk { get { return error != "" ? Red : Dirty.Count > 0 || Busy ? Amber : note != "" ? Cyan : Grey; } }

        // ---------- work on the radio ----------

        async Task Work(string what, Func<Task> body)
        {
            working = what; note = error = ""; Refresh();
            try { await body(); }
            catch (OtherKeyException e) { OtherKey = true; Understood = false; error = e.Message; Page = 0; }
            catch (RadioException e) { error = e.Message; }
            catch (Exception e) { error = "Something went wrong (" + e.GetType().Name + "). Check the cable and try again."; }
            finally { working = ""; step = -1; Refresh(); }
        }

        public async Task InstallNow()
        {
            if (!Install.CanExecute(null)) return;
            var serial = Info.Serial; var erase = eraseNow = OtherKey; var alsoTrim = trimNow = trim && !ShowReady; // a repeat install leaves the apps as the user set them
            var ui = System.Windows.Threading.Dispatcher.CurrentDispatcher;
            var done = false;
            step = 0; Page = 0;
            await Work("Installing OmniLink", async () =>
            {
                await Task.Run(() => radio.Install(serial, apk, erase, alsoTrim, n => ui.Invoke(() => { step = n; Refresh(); })));
                OtherKey = false; done = true;
            });
            var problem = error;
            await Look(serial, !done);
            error = problem; note = done && problem == "" && error == "" ? "OmniLink is installed." : "";
            Refresh();
        }

        public async Task SendNow()
        {
            if (!Send.CanExecute(null)) return;
            var s = Shown();
            error = s.Problem() ?? "";
            if (error != "") { note = ""; Refresh(); return; }
            var what = Dirty; var serial = Info.Serial;
            await Work("Sending to the radio", async () =>
            {
                var after = await Task.Run(() => radio.Save(serial, s, what));
                saved = after; Load(after.Clone());
                note = "Saved on the radio: " + string.Join(", ", what.Select(d => Names[d])) + ".";
            });
        }

        public async Task JoinNow()
        {
            if (!JoinWifi.CanExecute(null)) return;
            var serial = Info.Serial; var name = Ssid.Trim(); var pass = WifiPass;
            var said = "";
            await Work("Joining " + name + ". Don't press anything on the radio.", async () => { said = await Task.Run(() => radio.JoinWifi(serial, name, pass)); });
            if (said != "") wifiPass = "";
            wifiNote = said != "" ? said : error; wifiInk = said != "" ? Cyan : Red; error = "";
            Refresh();
        }

        /// <summary>Finds out what is on the radio. Unsent changes are kept when it is the same radio coming back.</summary>
        async Task Look(string serial, bool keep)
        {
            RadioInfo i = null;
            try { i = await Task.Run(() => radio.Probe(serial)); } catch (Exception) { }
            if (i == null) { Refresh(); return; } // tried again on the next look
            if (!i.IsZl60) { Link = Link.Wrong; Info = i; Refresh(); return; }
            var same = Info != null && Info.Serial == serial;
            var had = Dirty.Count > 0;
            if (!same) { OtherKey = false; understood = false; }
            Info = i; Link = Link.Ok;
            if (!Good) { saved = null; Load(null); return; }
            if (same && keep && had) { Refresh(); return; }
            working = "Reading its settings"; Refresh();
            try { var s = await Task.Run(() => radio.Read(serial)); saved = s; Load(s.Clone()); error = ""; note = had && !same ? "This is a different radio, so the unsent changes were cleared." : ""; }
            catch (Exception e) { saved = null; Load(null); error = e is RadioException ? e.Message : "OmniLink's settings could not be read."; }
            finally { working = ""; Refresh(); }
        }

        /// <summary>Looks once at what is plugged in. Called every two seconds.</summary>
        public async Task Poll()
        {
            if (polling || Busy) return;
            polling = true;
            try
            {
                List<Seen> all;
                try { all = await Task.Run(() => radio.Devices()); }
                catch (Exception) { if (!Busy) { error = "The USB helper could not start. Close other radio or phone programs and open this app again."; Refresh(); } return; }
                if (Busy) return; // the user started something meanwhile
                var up = all.Where(d => d.State == "device").ToList();
                if (Link == Link.Ok && up.Count(d => d.Serial == Info.Serial) == 1 && up.Count == 1) return;

                var zl60 = new List<RadioInfo>();
                foreach (var d in up)
                {
                    if (Info != null && Info.IsZl60 && Info.Serial == d.Serial && Link == Link.Ok) { zl60.Add(Info); continue; }
                    if (Link == Link.None || Link == Link.Silent || Link == Link.Lost) { Link = Link.Checking; Refresh(); }
                    var serial = d.Serial;
                    var i = await Task.Run(() => radio.Probe(serial));
                    if (i == null) return; // still starting; look again
                    if (i.IsZl60) zl60.Add(i);
                }
                if (Busy) return;
                if (zl60.Count == 1) { if (Link != Link.Ok || Info.Serial != zl60[0].Serial) await Look(zl60[0].Serial, true); return; }
                Link next;
                if (zl60.Count > 1) next = Link.Two;
                else if (up.Count > 0) next = Link.Wrong;
                else if (Info != null && Info.IsZl60) next = Link.Lost;
                else if (all.Count > 0 || await Task.Run(usbSeen)) next = Link.Silent;
                else next = Link.None;
                if (next != Link) { Link = next; if (next == Link.Lost) note = ""; Refresh(); }
            }
            finally { polling = false; }
        }
    }
}
