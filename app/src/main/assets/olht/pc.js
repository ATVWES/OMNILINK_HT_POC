// What the PC setup app may read and change. No page or Android code in here, so it can be tested on its own.
(function (root) {
  'use strict';
  const NODE = /^[A-Za-z0-9*#_+-]{1,32}$/, CHAN = /^\d{3,7}$/, HOST = /^[A-Za-z0-9.:\-\[\]]{1,253}$/;
  const POWER = ['chan', 'low', 'high'], text = (v, max) => String(v == null ? '' : v).trim().slice(0, max);
  const port = (v) => (/^\d{1,5}$/.test(String(v)) && Number(v) >= 1 && Number(v) <= 65535 ? Number(v) : 0);

  function hash(s) { let h = 5381; for (let i = 0; i < s.length; i++) h = ((h * 33) ^ s.charCodeAt(i)) >>> 0; return h.toString(16); }

  // Everything the PC shows. Passwords stay on the radio: the PC only learns whether there is one.
  function read(s) {
    const accounts = s.accounts.map((a) => ({
      name: a.name || '', node: String(a.node || ''), host: a.host || '', port: port(a.port) || 4569, intHost: a.intHost || '', intPort: port(a.intPort) || port(a.port) || 4569,
      username: a.username || '', callerId: a.callerId || '',
      hasPassword: !!(a.password && (a.node || a.host || a.intHost)),   // a starter account only holds a placeholder
      channels: (Array.isArray(a.channels) ? a.channels : []).map((c) => ({ id: String(c.id), name: c.name || '' })),
    }));
    const out = { accounts: accounts, uhf: !!s.zones, zones: s.zones || [], power: s.uhf.power, limit: s.uhf.limit, gain: s.uhf.rep.gain === undefined ? 15 : s.uhf.rep.gain };
    out.stamp = hash(JSON.stringify(out));
    return out;
  }

  // The new accounts, zones and UHF settings, or { error }. Nothing in `s` is changed. RF is the page's own channel checker.
  function change(s, m, RF) {
    const err = (e) => ({ error: e });
    if (m.stamp !== read(s).stamp) return err('changed');
    const out = { accounts: s.accounts, zones: s.zones, uhf: JSON.parse(JSON.stringify(s.uhf)), idx: s.idx, accountsChanged: false };
    if (m.accounts) {
      const list = [];
      for (const n of m.accounts) {
        const was = Number(n.was), old = was >= 0 ? s.accounts[was] : { pttMode: 'key', rxGain: 0 };
        if (!old) return err('changed');
        const a = Object.assign({}, old, { name: text(n.name, 40), node: text(n.node, 32), host: text(n.host, 253), port: port(n.port), intHost: text(n.intHost, 253),
          username: text(n.username, 64), callerId: text(n.callerId, 16).toUpperCase() });
        a.intPort = a.intHost ? port(n.intPort) : '';
        if (n.password) a.password = String(n.password);
        a.channels = (n.channels || []).map((c) => ({ id: text(c.id, 7), name: text(c.name, 40) }));
        const who = a.name || a.node || 'An account';
        if (!a.port || (a.intHost && !a.intPort)) return err(who + ' has a port that can\'t be used');
        if ([a.host, a.intHost].some((h) => h && !HOST.test(h))) return err(who + ' has an address that can\'t be used');
        // A starter account may stay as empty as it was.
        if ((was < 0 || old.node || a.node) && !NODE.test(a.node)) return err(who + ' has a node number that can\'t be used');
        if (a.channels.some((c) => !CHAN.test(c.id))) return err(who + ' has a channel that can\'t be used');
        list.push(a);
      }
      const at = (i) => m.accounts.findIndex((n) => Number(n.was) === i);
      out.accounts = list; out.accountsChanged = true;
      out.idx = Math.max(0, at(s.idx));
      const rep = at(out.uhf.rep.acct);
      if (rep < 0) out.uhf.rep.node = '';
      out.uhf.rep.acct = Math.max(0, rep);
    }
    if (m.zones) {
      if (!s.zones) return err('This radio has no UHF');
      if (m.zones.length !== RF.ZONES) return err('The zones are not complete');
      for (const z of m.zones) {
        if (z.channels.length > RF.MAX_CH) return err('A zone can hold ' + RF.MAX_CH + ' channels');
        const bad = z.channels.findIndex((c) => !RF.channel(c));
        if (bad >= 0) return err('Channel ' + (bad + 1) + ' in ' + (z.name || 'a zone') + ' has a value the radio can\'t use');
      }
      const zones = RF.zones(m.zones);
      // Stay on the channel in use when the list was rearranged, so the radio never moves to another frequency unasked.
      const same = (z, i) => {
        const c = s.zones[z].channels[i], l = zones[z].channels, k = (x) => JSON.stringify(x), f = (x) => x.rx + x.tx + x.rxTone + x.txTone;
        if (!c) return 0;
        const j = l.findIndex((x) => k(x) === k(c));
        return Math.max(0, j >= 0 ? j : l.findIndex((x) => f(x) === f(c)));
      };
      for (let z = 0; z < RF.ZONES; z++) out.uhf.chan[z] = same(z, Number(s.uhf.chan[z]) || 0);
      out.uhf.rep.chan = same(out.uhf.rep.zone, out.uhf.rep.chan);
      out.zones = zones;
    }
    if (m.power !== undefined) { if (POWER.indexOf(m.power) < 0) return err('That power setting can\'t be used'); out.uhf.power = m.power; }
    if (m.limit !== undefined) { if ([30, 60, 90, 120, 180].indexOf(m.limit) < 0) return err('That time limit can\'t be used'); out.uhf.limit = m.limit; }
    if (m.gain !== undefined) { if (!(m.gain >= 0 && m.gain <= 30 && m.gain % 3 === 0)) return err('That relay volume can\'t be used'); out.uhf.rep.gain = m.gain; }
    return out;
  }
  // A copy of another radio, as it goes into this one's storage: { set } or { error }. What belongs to the moment stays behind:
  // the radio starts in AllStar mode, unlinked, and never with Repeat mode on, which would put a second relay on the air.
  function paste(page) {
    const bad = { error: 'The copy can\'t be used' }, set = {};
    if (!page || typeof page !== 'object') return bad;
    for (const k of Object.keys(page)) {
      let v;
      try { v = JSON.parse(page[k]); } catch (e) { return bad; }
      if (!/^olht\.[A-Za-z]+$/.test(k) || v === null) return bad;
      if (k === 'olht.links') continue;
      if (k === 'olht.uhf') { v.mode = false; if (v.rep) v.rep.on = false; set[k] = JSON.stringify(v); } else set[k] = page[k];
    }
    let a; try { a = JSON.parse(set['olht.accounts']); } catch (e) { return bad; }
    return Array.isArray(a) ? { set: set } : bad;
  }
  root.OLPC = { read: read, change: change, paste: paste };
})(typeof window !== 'undefined' ? window : globalThis);
