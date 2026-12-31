using System;
using System.Collections.Generic;
using System.Collections.ObjectModel;
using System.ComponentModel;
using System.Linq;
using System.Text.RegularExpressions;

namespace OmniLinkZl60
{
    public class Obs : INotifyPropertyChanged
    {
        public event PropertyChangedEventHandler PropertyChanged;
        /// <summary>Everything on the object may have changed.</summary>
        public void Changed() { PropertyChanged?.Invoke(this, new PropertyChangedEventArgs("")); }
    }

    public class Channel : Obs
    {
        string id = "", name = "";
        public string Id { get { return id; } set { id = value.Trim(); Changed(); } }
        public string Name { get { return name; } set { name = value; Changed(); } }
        public int Number { get; set; }
    }

    public class Account : Obs
    {
        /// <summary>Its place on the radio, or -1 for a new one.</summary>
        public int Was = -1;
        public string WasNode = "", WasUser = "";
        public bool HasPassword;
        string name = "", node = "", host = "", port = "4569", intHost = "", intPort = "4569", username = "", password = "", callerId = "";
        public string Name { get { return name; } set { name = value; Changed(); } }
        public string Node { get { return node; } set { node = value.Trim(); Changed(); } }
        public string Host { get { return host; } set { host = value.Trim(); Changed(); } }
        public string Port { get { return port; } set { port = value.Trim(); Changed(); } }
        public string IntHost { get { return intHost; } set { intHost = value.Trim(); Changed(); } }
        public string IntPort { get { return intPort; } set { intPort = value.Trim(); Changed(); } }
        public string Username { get { return username; } set { username = value.Trim(); Changed(); } }
        public string Password { get { return password; } set { password = value; Changed(); } }
        public string CallerId { get { return callerId; } set { callerId = value.Trim().ToUpperInvariant(); Changed(); } }
        public string Label { get { return name != "" ? name : node != "" ? node : "New account"; } }
        public string PasswordHint { get { return HasPassword ? "Leave empty to keep the one on the radio" : "Not set yet"; } }
        public ObservableCollection<Channel> Channels { get; } = new ObservableCollection<Channel>();

        public Account Clone()
        {
            var a = (Account)MemberwiseCloneClean();
            foreach (var c in Channels) a.Channels.Add(new Channel { Id = c.Id, Name = c.Name });
            return a;
        }

        object MemberwiseCloneClean()
        {
            return new Account
            {
                Was = Was, WasNode = WasNode, WasUser = WasUser, HasPassword = HasPassword, name = name, node = node, host = host, port = port,
                intHost = intHost, intPort = intPort, username = username, password = password, callerId = callerId
            };
        }

        public Dictionary<string, object> ToRadio()
        {
            var d = new Dictionary<string, object>
            {
                { "was", Was }, { "wasNode", WasNode }, { "wasUser", WasUser }, { "name", Name.Trim() }, { "node", Node }, { "host", Host }, { "port", int.Parse(Port) },
                { "intHost", IntHost }, { "intPort", int.Parse(IntPort) }, { "username", Username }, { "callerId", CallerId },
                { "channels", Channels.Select(c => new Dictionary<string, object> { { "id", c.Id }, { "name", c.Name.Trim() } }).ToList() }
            };
            if (Password != "") d["password"] = Password;
            return d;
        }

        public string Key() { return string.Join("\u0001", Name.Trim(), Node, Host, Port, IntHost, IntPort, Username, CallerId); }
        public string ChannelsKey() { return string.Join("\u0002", Channels.Select(c => c.Id + "\u0001" + c.Name.Trim())); }
    }

    public class Aprs : Obs
    {
        bool on, smart = true, ptt = true; string call = "", pass = ""; int every = 180;
        public bool HasPass;
        public bool On { get { return on; } set { on = value; Changed(); } }
        public bool Smart { get { return smart; } set { smart = value; Changed(); } }
        public bool PttBeacon { get { return ptt; } set { ptt = value; Changed(); } }
        public string Call { get { return call; } set { call = value.Trim().ToUpperInvariant(); Changed(); } }
        public string Pass { get { return pass; } set { pass = value.Trim(); Changed(); } }
        /// <summary>Seconds.</summary>
        public int Every { get { return every; } set { every = value; Changed(); } }
        public string PassHint { get { return HasPass ? "Leave empty to keep the one on the radio" : "Not set yet"; } }

        public Aprs Clone() { return new Aprs { on = on, smart = smart, ptt = ptt, call = call, pass = pass, every = every, HasPass = HasPass }; }

        public Dictionary<string, object> ToRadio()
        {
            var d = new Dictionary<string, object> { { "smart", Smart }, { "pttBeacon", PttBeacon }, { "call", Call }, { "every", Every }, { "on", On } };
            if (On) { d["aprs"] = "direct"; d["srv"] = false; } // the same as switching it on at the radio
            if (Pass != "") d["pass"] = Pass;
            return d;
        }

        public string Key(bool sent) { return string.Join("|", On, Smart, PttBeacon, Call, Every, sent ? "" : Pass); }
    }

    public class Settings
    {
        public List<Account> Accounts = new List<Account>();
        public Aprs Aprs = new Aprs();
        public Dictionary<string, bool> Apps = new Dictionary<string, bool>();

        public Settings Clone() { return new Settings { Accounts = Accounts.Select(a => a.Clone()).ToList(), Aprs = Aprs.Clone(), Apps = new Dictionary<string, bool>(Apps) }; }

        /// <summary>For telling two lists apart. With channels it is what the radio should hold after a save.</summary>
        public string AccountsKey(bool withChannels)
        {
            return string.Join("\u0003", Accounts.Select(a => withChannels ? a.Key() + "\u0004" + a.ChannelsKey() : a.Was + a.Key() + "\u0004" + a.Password));
        }

        public List<string> Differences(Settings saved)
        {
            var d = new List<string>();
            if (AccountsKey(false) != saved.AccountsKey(false)) d.Add("accounts");
            if (string.Join("\u0003", Accounts.Select(a => a.Was + a.ChannelsKey())) != string.Join("\u0003", saved.Accounts.Select(a => a.Was + a.ChannelsKey()))
                && Accounts.Any(a => a.Was < 0 ? a.Channels.Count > 0 : saved.Accounts.First(s => s.Was == a.Was).ChannelsKey() != a.ChannelsKey())) d.Add("channels");
            if (Aprs.Key(false) != saved.Aprs.Key(false)) d.Add("aprs");
            if (Apps.Any(a => saved.Apps[a.Key] != a.Value)) d.Add("apps");
            return d;
        }

        /// <summary>What to fix before sending, or null.</summary>
        public string Problem()
        {
            foreach (var a in Accounts)
            {
                var who = a.Label == "New account" ? "The new account" : a.Label;
                if (!Regex.IsMatch(a.Node, @"^\d{3,7}$")) return who + " needs a node number of 3 to 7 digits.";
                if (a.Username == "") return who + " needs a username.";
                if (a.Host == "" && a.IntHost == "") return who + " needs an outside or home address.";
                if (!IsPort(a.Port) || !IsPort(a.IntPort)) return who + " needs ports from 1 to 65535.";
                if (!a.HasPassword && a.Password == "") return who + " needs a password.";
                for (var i = 0; i < a.Channels.Count; i++)
                    if (!Regex.IsMatch(a.Channels[i].Id, @"^\d{3,7}$")) return "Channel " + (i + 1) + " of " + a.Label + " needs a node number of 3 to 7 digits.";
                var twice = a.Channels.GroupBy(c => c.Id).FirstOrDefault(g => g.Count() > 1);
                if (twice != null) return a.Label + " has node " + twice.Key + " in its channels twice.";
            }
            if (Aprs.Call != "" && !Regex.IsMatch(Aprs.Call, @"^[A-Z]{1,2}[0-9][A-Z]{1,3}(-([1-9]|1[0-5]))?$")) return "Use your ham callsign and SSID for APRS, like W1AW-9.";
            if (Aprs.On && Aprs.Call == "") return "APRS needs your ham callsign.";
            if (Aprs.Pass != "" && !Regex.IsMatch(Aprs.Pass, @"^\d{1,5}$")) return "The APRS passcode is a number of up to 5 digits.";
            return null;
        }

        static bool IsPort(string s) { int p; return Regex.IsMatch(s, @"^\d{1,5}$") && int.TryParse(s, out p) && p >= 1 && p <= 65535; }
    }
}
