(function () {
  'use strict';
  const $ = (id) => document.getElementById(id);
  const K = { acct: 'olht.accounts', idx: 'olht.account', auto: 'olht.auto', fav: 'olht.favorites', dtmf: 'olht.dtmf',
              map: 'olht.btMap', fp: 'olht.floatPtt', links: 'olht.links', uhf: 'olht.uhf', zones: 'olht.uhfZones', people: 'olht.dmrContacts' };
  const NODE_RE = /^\d{3,7}$/;
  const DTMF_RE = /^[0-9*#A-D]{1,32}$/;
  const HOST_RE = /^[A-Za-z0-9.:\-\[\]]{1,253}$/;
  const CALLED_RE = /^[A-Za-z0-9*#_+-]{1,32}$/;
  const load = (k, d) => { try { const v = JSON.parse(localStorage.getItem(k)); return v == null ? d : v; } catch (e) { return d; } };
  const save = (k, v) => { try { localStorage.setItem(k, JSON.stringify(v)); } catch (e) { /* storage off */ } };

  // Native radio engine; stubbed so the page still renders in a desktop browser.
  const NEEDS_APP = 'Radio link needs the Android app';
  const N = window.AndroidHT || {
    radioConnect: () => NEEDS_APP, radioDisconnect: () => {}, radioPtt: () => NEEDS_APP, radioDtmf: () => NEEDS_APP,
    radioState: () => '{"state":"idle"}', describeNode: () => '', isBtAudio: () => false, setBtAudio: () => {}, openAdvanced: () => toast(NEEDS_APP),
    releaseAll: () => {}, getVersion: () => 'preview',
  };

  const S = {
    accounts: load(K.acct, []), idx: Number(load(K.idx, 0)) || 0,
    sel: 0, pendingLink: '', users: 0, linkAt: 0, switchUntil: 0,
    links: load(K.links, []).filter((n) => NODE_RE.test(n)),
    radio: { state: 'idle', detail: '', tx: false, remoteKeyed: false },
    text: '', textAt: 0, lastRx: 0, editIdx: -1,
  };
  let pttHeld = false;

  // UHF side. U.mode: the screen, PTT and speaker belong to UHF; AllStar is disconnected unless Repeat Mode joins them.
  const RF = window.OLRF;
  const hasUhf = !!(RF && N.hasUhf && N.hasUhf());
  const U = Object.assign({ mode: false, zone: 0, chan: [], power: 'chan', limit: 60, save: true,
    rep: { on: false, zone: 0, chan: 0, acct: 0, node: '', mon: false } }, load(K.uhf, {}));
  if (!hasUhf) U.mode = false;
  let zoneList = RF ? RF.zones(load(K.zones, null) || (N.uhfSeed && N.uhfSeed())) : [];
  let people = RF ? RF.contacts((load(K.people, null) || []).concat((N.dmrSeed && N.dmrSeed()) || [])) : [];
  const savePeople = () => save(K.people, people);
  let uhfState = { on: false, ready: false, rx: 0, signal: 0, tx: false, relay: false, detail: '' };
  const saveU = () => save(K.uhf, U);
  const saveZones = () => save(K.zones, zoneList);
  const onAir = () => pttHeld || (U.mode ? uhfState.tx : S.radio.tx);

  // ---------- helpers ----------
  let toastTimer = 0;
  function toast(msg, ms) {
    const el = $('toast'); el.textContent = msg; el.classList.remove('mail'); el.classList.add('show');
    clearTimeout(toastTimer); toastTimer = setTimeout(() => el.classList.remove('show'), ms || 2600);
  }
  const vibrate = (ms) => { if (navigator.vibrate) navigator.vibrate(ms); };
  const account = () => (S.accounts.length ? S.accounts[((S.idx % S.accounts.length) + S.accounts.length) % S.accounts.length] : null);
  const acctLabel = (a) => a.name || a.host || a.intHost;
  const connected = () => S.radio.state === 'connected';
  const busy = () => S.radio.state === 'connected' || S.radio.state === 'connecting';
  // Channels belong to an account: [{ id: AllStar node number, name: title }].
  const chans = () => { const a = account(); if (!a) return []; if (!Array.isArray(a.channels)) a.channels = []; return a.channels; };
  const saveAccts = () => save(K.acct, S.accounts);
  const favOf = (id) => chans().find((f) => f.id === String(id));
  const nodeName = (id) => { const f = favOf(id); return f && f.name ? f.name : 'Node ' + id; };
  const saveLinks = () => save(K.links, S.links);

  // ---------- connection ----------
  // UHF and AllStar run one at a time, so connecting from UHF mode goes back to AllStar. `relay`: Repeat Mode itself is connecting.
  function connect(relay) {
    if (U.mode && !relay) {
      if (U.rep.on) { toast('Repeat mode is on'); return; }
      pttUp();
      U.mode = false; saveU(); N.uhfOn(false);
    }
    const a = account();
    if (!a) { toast('Add an account first'); openSettings('acct'); return; }
    if (!(a.host || a.intHost) || !a.node || !a.username || !a.password) {
      toast('Edit the account settings before connecting'); openSettings('acct'); return;
    }
    const err = N.radioConnect(JSON.stringify({
      host: a.host || '', port: Number(a.port) || 4569, intHost: a.intHost || '', intPort: Number(a.intPort) || Number(a.port) || 4569,
      node: a.node, username: a.username, password: a.password || '', callerId: a.callerId || '', pttMode: a.pttMode || 'key', rxGain: Number(a.rxGain) || 0,
    }));
    if (err) { toast(err); return; }
    if (!relay) save(K.auto, true);
  }
  function disconnect() {
    if (repeating()) setRepeat(false);
    pttUp();
    N.radioDisconnect();
    save(K.auto, false);
  }

  // ---------- PTT ----------
  function pttDown() {
    if (pttHeld) return;
    if (U.mode) {
      if (repeating()) { toast('Repeat mode is on'); return; }
      if (!uhfState.ready) { toast(uhfState.detail || 'UHF radio is starting'); return; }
      if (!uhfChan()) { toast('No UHF channel - open CH to add one'); return; }
      N.radioPtt(true);
      pttHeld = true; vibrate(15); paint();
      return;
    }
    if (!connected()) { toast(account() ? 'Not connected - press Green or open Settings' : 'Add an account in Settings'); return; }
    const err = N.radioPtt(true);
    if (err) { toast(err); return; }
    pttHeld = true; vibrate(15); paint();
  }
  function pttUp() {
    if (!pttHeld) return;
    pttHeld = false;
    N.radioPtt(false);
    paint();
  }

  // ---------- node commands (DTMF over the IAX link) ----------
  function sendDtmf(code) {
    if (!connected()) { toast('Not connected'); return false; }
    const err = N.radioDtmf(code);
    if (err) { toast(err); return false; }
    return true;
  }
  function linkNode(id) {
    id = String(id || '').trim();
    if (!NODE_RE.test(id)) { toast('Enter a 3-7 digit node'); return; }
    if (!connected()) { S.pendingLink = id; if (!busy()) connect(); paint(); return; }
    // One link at a time. The saved link covers one the node may still hold from before a restart or reconnect.
    const old = S.links.concat(load(K.links, [])).filter((n, i, all) => n !== id && NODE_RE.test(n) && all.indexOf(n) === i);
    for (const other of old) N.radioDtmf('*1' + other);
    if (!sendDtmf('*3' + id)) return;
    S.pendingLink = '';
    S.nodeText = '';
    S.linkAt = Date.now(); S.switchUntil = S.linkAt + (old.length ? 2500 : 1000);   // about how long the codes take to send
    S.links = [id]; saveLinks(); paint();
  }
  function unlinkNode(id) {
    id = String(id || '').trim();
    if (!NODE_RE.test(id)) { toast('Enter a 3-7 digit node'); return; }
    if (!sendDtmf('*1' + id)) return;
    S.links = S.links.filter((n) => n !== id); saveLinks(); paint();
  }
  function unlinkAll() {
    if (!sendDtmf('*76')) return;
    S.links = []; saveLinks(); paint();
  }

  // ---------- main screen navigation ----------
  // Focus ring walked by Left/Right: channel line, account letter, CH (channel list), CONNECT and the settings gear.
  // While the channel line is highlighted, Left/Right step through channels instead.
  const ring = () => ['+line', '+acct', '+msg', '+chan', '+conn', '+gear'];
  const ringItem = () => ring()[S.sel] || '';
  function selItem(item) { const i = ring().indexOf(item); if (i >= 0) S.sel = i; }
  function moveSel(dir) {
    const n = ring().length;
    S.sel = (S.sel + dir + n) % n;
    paint();
  }
  function sideKey(dir) { if (ringItem() === '+line') (U.mode ? stepUhf : stepChannel)(dir); else moveSel(dir); }
  // Up/Down jump between the screen's rows: channel line, account letter, then CH / CONNECT / gear (bottom).
  const ROWS = [['+line'], ['+acct'], ['+msg'], ['+chan', '+conn', '+gear']];
  function moveRow(dir) {
    const item = ringItem();
    const row = Math.max(0, ROWS.findIndex((r) => r.indexOf(item) >= 0));
    selItem(ROWS[(row + dir + ROWS.length) % ROWS.length][0]);
    paint();
  }
  function activate() {
    const item = ringItem();
    if (item === '+msg') { openSettings('msgs'); return; }
    if (U.mode && item !== '+gear' && item !== '+acct') {
      if (item === '+conn') stepZone(1); else showRfChannels();
      return;
    }
    if (item === '+line') tuneNow(true);
    else if (item === '+chan') openChannels();
    else if (item === '+conn') toggleConnect();
    else if (item === '+gear') openSettings();
    else if (item === '+acct') cycleAccount(1);
  }
  // Select a node: link it (dropping any other link); select the linked node again to unlink.
  function selectNode(id) {
    if (S.links.indexOf(id) >= 0 && connected()) { unlinkNode(id); return; }
    linkNode(id);
  }
  function toggleConnect() {
    if (busy()) { S.pendingLink = ''; disconnect(); toast('Disconnected'); } else connect();
    paint();
  }
  // ---------- channels ----------
  // Channel the line points at: the linked one, else where the arrows were last left.
  function curChanIdx() {
    const list = chans();
    if (S.chanIdx == null || S.chanIdx >= list.length) {
      const f = S.links[0] ? favOf(S.links[0]) : null;
      S.chanIdx = f ? list.indexOf(f) : 0;
    }
    return S.chanIdx;
  }
  // Arrows step through channels; the shown channel links once the arrows rest (like a radio's channel knob).
  const TUNE_MS = 800;
  let tuneTimer = 0;
  function stepChannel(dir) {
    const list = chans();
    if (!list.length) { toast('No channels yet - open CHANNEL to add one'); return; }
    S.chanIdx = (curChanIdx() + dir + list.length) % list.length;
    clearTimeout(tuneTimer);
    tuneTimer = setTimeout(() => { if (connected()) tuneNow(false); else { tuneTimer = 0; paint(); } }, TUNE_MS);
    paint();
  }
  // Link the shown channel now. From Select: selecting the linked channel again unlinks it.
  function tuneNow(toggle) {
    clearTimeout(tuneTimer); tuneTimer = 0;
    const f = chans()[curChanIdx()];
    if (!f) { openChannels(); return; }
    if (S.links.indexOf(f.id) >= 0) { if (toggle) selectNode(f.id); else paint(); return; }
    linkNode(f.id);
  }

  function openChannels(focusIdx) {
    if (!account()) { toast('Add an account first'); openSettings('acct'); return; }
    paintChannels();
    $('chanModal').classList.add('open');
    kfReset();
    const b = focusIdx != null ? $('chanList').children[focusIdx] : null;
    if (b && b.tagName === 'BUTTON') { kfIdx = kfList().indexOf(b); kfShow(b); }
  }
  function closeChannels() { $('chanModal').classList.remove('open'); paint(); }
  function paintChannels() {
    const box = $('chanList'); box.innerHTML = '';
    $('chanTitle').textContent = acctLabel(account()) + ' channels';
    chans().forEach((f, i) => {
      const on = S.links.indexOf(f.id) >= 0;
      const b = document.createElement('button');
      b.type = 'button';
      b.className = 'chrow' + (on ? ' on' : '');
      [['n', String(i + 1)], ['t', f.name || 'Node ' + f.id], ['id', (on ? '\u25cf ' : '') + f.id]].forEach((c) => {
        const sp = document.createElement('span'); sp.className = c[0]; sp.textContent = c[1]; b.appendChild(sp);
      });
      b._hold = () => openChanMenu(i);   // D-pad / Green: hold Select
      let held = false;
      bindLongPress(b, () => { held = true; vibrate(25); openChanMenu(i); });
      b.onclick = () => { if (held) { held = false; return; } pickChannel(i); };
      box.appendChild(b);
    });
    if (!chans().length) empty(box, 'No channels yet - add an AllStar node.');
  }
  function pickChannel(i) {
    const f = chans()[i];
    if (!f) return;
    S.chanIdx = i;
    clearTimeout(tuneTimer); tuneTimer = 0;
    closeChannels();
    linkNode(f.id);   // choosing from the list always connects, never unlinks
  }

  let menuIdx = -1;
  function openChanMenu(i) {
    const f = chans()[i];
    if (!f) return;
    menuIdx = i;
    $('cmTitle').textContent = 'CH ' + (i + 1) + ' \u00b7 ' + (f.name || f.id);
    $('cmMain').hidden = false; $('cmConfirm').hidden = true;
    $('chanModal').classList.remove('open');
    $('chanMenu').classList.add('open');
    kfReset();
  }
  function closeChanMenu() { $('chanMenu').classList.remove('open'); openChannels(menuIdx); }
  function askDeleteChannel() {
    const f = chans()[menuIdx];
    if (!f) return;
    $('cmQ').textContent = 'Delete channel ' + (menuIdx + 1) + ' (' + (f.name ? f.name + ', ' : '') + 'node ' + f.id + ')?';
    $('cmMain').hidden = true; $('cmConfirm').hidden = false;
    kfReset();
    kfIdx = kfList().indexOf($('cmNo')); kfShow($('cmNo'));   // safe default: Cancel
  }
  function deleteChannel() {
    const list = chans();
    if (!list[menuIdx]) return;
    const f = list.splice(menuIdx, 1)[0];
    saveAccts();
    if (S.chanIdx != null && S.chanIdx >= menuIdx) S.chanIdx = Math.max(0, S.chanIdx - 1);
    toast('Deleted ' + (f.name || f.id));
    $('chanMenu').classList.remove('open');
    openChannels(Math.min(menuIdx, list.length - 1));
    paint();
  }

  const chEd = { idx: -1, from: 'chan' };
  function openChanEdit(i, presetId, from) {
    chEd.idx = i; chEd.from = from || 'chan';
    const f = i >= 0 ? chans()[i] : { id: presetId || '', name: '' };
    $('chEdTitle').textContent = i >= 0 ? 'Edit channel ' + (i + 1) : 'Add channel';
    $('chNode').value = f.id; $('chName').value = f.name || '';
    closeSettings();
    $('chanModal').classList.remove('open'); $('chanMenu').classList.remove('open');
    $('chEdModal').classList.add('open');
    kfReset();
  }
  function closeChanEdit(focusIdx) {
    $('chEdModal').classList.remove('open');
    if (chEd.from === 'nodes') openSettings('nodes');
    else openChannels(focusIdx != null ? focusIdx : chEd.idx >= 0 ? chEd.idx : null);
  }
  function saveChanEdit(e) {
    e.preventDefault();
    const id = $('chNode').value.trim(), name = $('chName').value.trim().slice(0, 16);
    if (!NODE_RE.test(id)) { toast('AllStar node number: 3-7 digits'); return; }
    const list = chans(), dup = list.findIndex((f) => f.id === id);
    if (dup >= 0 && dup !== chEd.idx) { toast('Node ' + id + ' is already channel ' + (dup + 1)); return; }
    let i = chEd.idx;
    if (i >= 0 && list[i]) list[i] = { id: id, name: name };
    else { list.push({ id: id, name: name }); i = list.length - 1; }
    saveAccts();
    toast('Saved channel ' + (i + 1) + ': ' + (name || id));
    closeChanEdit(i);
    paint();
  }

  function removeFavorite(id) {
    const list = chans(), i = list.findIndex((f) => f.id === id);
    if (i < 0 || !confirm('Remove channel ' + (i + 1) + ' (node ' + id + ')?')) return;
    list.splice(i, 1); saveAccts();
    paint(); paintNodes();
  }

  // ---------- radio keys ----------
  function greenPress() { activate(); }
  function redPress() {
    if (U.mode) { leaveUhf(); return; }
    if (S.links.length && connected()) {
      for (const id of S.links) N.radioDtmf('*1' + id);
      S.links = []; saveLinks(); paint();
      return;
    }
    if (busy()) { S.pendingLink = ''; disconnect(); toast('Disconnected'); paint(); }
  }
  function cycleAccount(dir) {
    // UHF is one more stop after the last account.
    const at = U.mode ? S.accounts.length : S.accounts.indexOf(account());
    if (hasUhf) {
      const n = S.accounts.length + 1, to = (at + dir + n) % n;
      if (to === S.accounts.length) { enterUhf(); return; }
      if (U.mode) { leaveUhf(to); return; }
    }
    if (S.accounts.length < 2) { toast(S.accounts.length ? 'Only one account' : 'No accounts yet'); return; }
    S.idx = (S.idx + dir + S.accounts.length) % S.accounts.length;
    save(K.idx, S.idx);
    // Links belong to the previous account's node.
    S.links = []; S.pendingLink = ''; saveLinks();
    S.chanIdx = null; clearTimeout(tuneTimer); tuneTimer = 0;
    const a = account();
    toast('Account: ' + acctLabel(a));
    if (busy()) connect(); else paint();
  }
  function addFavorite(id) {
    if (!account()) { toast('Add an account first'); return; }
    if (!NODE_RE.test(id)) { toast('Enter a 3-7 digit node'); return; }
    if (favOf(id)) { toast(nodeName(id) + ' is already a channel'); return; }
    openChanEdit(-1, id, 'nodes');
  }

  // ---------- UHF ----------
  const repeating = () => U.mode && U.rep.on;
  const zoneAt = () => (repeating() ? U.rep.zone : U.zone);
  const uhfChans = () => (zoneList[zoneAt()] || { channels: [] }).channels;
  function uhfIdx() {
    const i = repeating() ? U.rep.chan : Number(U.chan[U.zone]) || 0;
    return Math.max(0, Math.min(i, uhfChans().length - 1));
  }
  const uhfChan = () => uhfChans()[uhfIdx()] || null;
  const repGain = () => (U.rep.gain === undefined ? 15 : U.rep.gain);   // dB added to analog audio on its way to the network
  const sendUhfConfig = () => N.uhfConfig({ save: U.save, limit: U.limit, monitor: !!U.rep.mon, dmrId: RF.dmrId(U.dmrId), gain: repGain() });
  function sendUhf() {
    const c = uhfChan();
    sendUhfConfig();
    N.uhfChannel(c ? RF.wire(c, U.power) : null);
  }
  function enterUhf() {
    if (!hasUhf) return;
    pttUp();
    clearTimeout(tuneTimer); tuneTimer = 0; S.pendingLink = '';
    U.mode = true; saveU();
    N.radioDisconnect();   // one side at a time; leaves "connect at start" as it was
    N.uhfOn(true); sendUhf();
    if (U.rep.on) startRepeat();
    paint();
  }
  // Back to AllStar, on account `to` or the one used last, reconnecting if it was in use.
  function leaveUhf(to) {
    pttUp();
    let relink = load(K.links, [])[0] || '';   // the channel in use before UHF
    if (U.rep.on) { U.rep.on = false; N.uhfRelay(false); N.radioDisconnect(); S.pendingLink = ''; relink = ''; }
    U.mode = false; saveU();
    N.uhfOn(false);
    if (to != null && to !== S.idx) { S.idx = to; save(K.idx, to); S.links = []; saveLinks(); S.chanIdx = null; relink = ''; }
    const a = account();
    if (a) toast('Account: ' + acctLabel(a));
    if (a && load(K.auto, false)) { S.pendingLink = NODE_RE.test(relink) ? relink : ''; connect(); }
    paint();
  }
  let uhfTune = 0;
  function tuneUhf() { clearTimeout(uhfTune); uhfTune = setTimeout(sendUhf, 350); paint(); }   // send once the arrows rest
  function stepUhf(dir) {
    if (repeating()) { toast('Repeat mode is on'); return; }
    const n = uhfChans().length;
    if (!n) { toast('No UHF channels here - open CH to add one'); return; }
    pttUp();
    U.chan[U.zone] = (uhfIdx() + dir + n) % n; saveU(); tuneUhf();
  }
  function stepZone(dir) {
    if (repeating()) { toast('Repeat mode is on'); return; }
    pttUp();
    U.zone = (U.zone + dir + RF.ZONES) % RF.ZONES; saveU(); tuneUhf();
  }
  // Repeat Mode joins the chosen UHF channel and the chosen AllStar channel.
  function startRepeat() {
    const a = S.accounts[U.rep.acct];
    if (!a || !uhfChan()) { U.rep.on = false; saveU(); toast('Pick an RF channel and a PoC account'); return false; }
    S.idx = U.rep.acct; save(K.idx, S.idx); S.chanIdx = null;
    sendUhf();
    S.pendingLink = U.rep.node;   // linked once connected
    connect(true);
    N.uhfRelay(true);
    return true;
  }
  function setRepeat(on) {
    if (on === U.rep.on) return;
    pttUp();
    U.rep.on = on; saveU();
    if (on) { if (U.mode) startRepeat(); else enterUhf(); }
    else { N.uhfRelay(false); S.pendingLink = ''; N.radioDisconnect(); sendUhf(); }
    if (on) toast(U.rep.on ? 'Repeat mode on' : 'Pick an RF channel and a PoC account');
    paint();
  }

  let rfFrom = 'main', rfZoneIdx = 0, rfEdit = -1;
  function openRfChannels(from, focusIdx) {
    rfFrom = from || 'main';
    closeSettings();
    paintRfChannels();
    $('rfModal').classList.add('open');
    kfReset();
    const b = $('rfList').children[focusIdx != null ? focusIdx : rfZoneIdx === zoneAt() ? uhfIdx() : 0];
    if (b && b.tagName === 'BUTTON') { kfIdx = kfList().indexOf(b); kfShow(b); }
  }
  function showRfChannels() { rfZoneIdx = zoneAt(); openRfChannels('main'); }
  function closeRfChannels() { $('rfModal').classList.remove('open'); if (rfFrom === 'set') openSettings('rf'); paint(); }
  const options = (el, list, value) => {
    el.innerHTML = '';
    list.forEach((o) => { const e = document.createElement('option'); e.value = o[0]; e.textContent = o[1]; el.appendChild(e); });
    el.value = String(value);
    if (el.selectedIndex < 0 && list.length) el.selectedIndex = 0;
  };
  const zoneOptions = () => zoneList.map((z, i) => [i, (i + 1) + '  ' + z.name + '  (' + z.channels.length + ')']);
  const uhfName = (c) => c.name || RF.show(c.rx);
  const hasDmr = hasUhf && !!(N.hasDmr && N.hasDmr());
  function paintRfChannels() {
    const z = zoneList[rfZoneIdx], box = $('rfList');
    options($('rfZone'), zoneOptions(), rfZoneIdx);
    $('rfZoneName').value = z.name;
    box.innerHTML = '';
    z.channels.forEach((c, i) => {
      const on = rfZoneIdx === zoneAt() && i === uhfIdx();
      const b = document.createElement('button');
      b.type = 'button'; b.className = 'chrow' + (on ? ' on' : '');
      [['n', String(i + 1)], ['t', uhfName(c)], ['id', RF.show(c.rx) + (c.dmr ? ' \u00b7 ' + RF.dmrLabel(c.dmr) : '')]].forEach((x) => {
        const sp = document.createElement('span'); sp.className = x[0]; sp.textContent = x[1]; b.appendChild(sp);
      });
      b._hold = () => openRfEdit(i);
      let held = false;
      bindLongPress(b, () => { held = true; vibrate(25); openRfEdit(i); });
      b.onclick = () => { if (held) { held = false; return; } pickRf(i); };
      box.appendChild(b);
    });
    if (!z.channels.length) empty(box, 'No channels in this zone yet.');
  }
  function pickRf(i) {
    if (!U.mode) { openRfEdit(i); return; }   // from the AllStar side the list is for editing
    if (repeating()) { toast('Repeat mode is on'); return; }
    U.zone = rfZoneIdx; U.chan[U.zone] = i; saveU();
    rfFrom = 'main'; closeRfChannels();
    sendUhf();
  }
  function openRfEdit(i) {
    const list = zoneList[rfZoneIdx].channels;
    if (i < 0 && list.length >= RF.MAX_CH) { toast('This zone is full (' + RF.MAX_CH + ')'); return; }
    rfEdit = i;
    const c = i >= 0 ? list[i] : { name: '', rx: '', tx: '', rxTone: '', txTone: '', wide: true, high: true, sq: 2 };
    const r = RF.toneParts(c.rxTone), t = RF.toneParts(c.txTone);
    $('rfEdTitle').textContent = i >= 0 ? 'Edit channel ' + (i + 1) : 'Add UHF channel';
    $('reName').value = c.name; $('reRx').value = RF.show(c.rx); $('reTx').value = c.tx === c.rx ? '' : RF.show(c.tx);
    $('reRxType').value = r.type; $('reRxTone').value = r.value; $('reTxType').value = t.type; $('reTxTone').value = t.value;
    $('reBw').value = c.wide ? '1' : '0'; $('rePwr').value = c.high ? '1' : '0'; $('reSq').value = String(c.sq);
    const d = c.dmr || { cc: 1, slot: 1, call: 'group', to: '', groups: [] };
    $('reKindRow').hidden = !hasDmr; $('reKind').value = c.dmr ? 'dmr' : 'fm';
    options($('reCc'), Array.from({ length: 16 }, (x, k) => [k, String(k)]), d.cc);
    $('reSlot').value = String(d.slot); $('reCall').value = d.call; $('reTo').value = d.to || ''; $('reGroups').value = d.groups.join(', ');
    $('reDelete').hidden = i < 0;
    paintToneInputs(); paintKind();
    $('rfModal').classList.remove('open'); $('rfEdModal').classList.add('open');
    kfReset();
  }
  function paintToneInputs() {
    [['reRxType', 'reRxTone'], ['reTxType', 'reTxTone']].forEach((p) => {
      const type = $(p[0]).value;
      $(p[1]).hidden = type === 'none'; $(p[1]).placeholder = type === 'ctcss' ? '141.3' : '132';
    });
  }
  function paintKind() {
    const dig = $('reKind').value === 'dmr', call = $('reCall').value;
    $('reFm').hidden = dig; $('reDmr').hidden = !dig;
    $('reToRow').hidden = call === 'all'; $('reToLabel').textContent = call === 'private' ? 'DMR ID to call' : 'Talkgroup';
  }
  function closeRfEdit(focusIdx) { $('rfEdModal').classList.remove('open'); openRfChannels(rfFrom, focusIdx); }
  function saveRfEdit(e) {
    e.preventDefault();
    const rx = RF.freq($('reRx').value), tx = $('reTx').value.trim() ? RF.freq($('reTx').value) : rx;
    if (!rx || !tx) { toast((rx ? 'Transmit' : 'Receive') + ' MHz must be ' + RF.MIN + ' to ' + RF.MAX); return; }
    if ($('reKind').value === 'dmr') {
      const d = RF.dmr({ cc: $('reCc').value, slot: $('reSlot').value, call: $('reCall').value, to: $('reTo').value, groups: $('reGroups').value.split(/[\s,]+/).filter(Boolean) });
      if (!d) { toast('Check the DMR talkgroup numbers'); return; }
      storeRf(RF.channel({ name: $('reName').value, rx: rx, tx: tx, high: $('rePwr').value === '1', dmr: d }));
      return;
    }
    const rt = RF.tone($('reRxType').value, $('reRxTone').value), tt = RF.tone($('reTxType').value, $('reTxTone').value);
    if (rt == null || tt == null) { toast('The radio has no such ' + (rt == null ? 'receive' : 'transmit') + ' tone'); return; }
    const c = RF.channel({ name: $('reName').value, rx: rx, tx: tx, rxTone: rt, txTone: tt, wide: $('reBw').value === '1', high: $('rePwr').value === '1', sq: $('reSq').value });
    storeRf(c);
  }
  function storeRf(c) {
    const list = zoneList[rfZoneIdx].channels;
    if (rfEdit >= 0) list[rfEdit] = c; else { list.push(c); rfEdit = list.length - 1; }
    saveZones(); toast('Saved ' + uhfName(c));
    if (U.mode && rfZoneIdx === zoneAt()) sendUhf();
    closeRfEdit(rfEdit);
  }
  function deleteRf() {
    const list = zoneList[rfZoneIdx].channels, c = list[rfEdit];
    if (!c || !confirm('Delete UHF channel ' + (rfEdit + 1) + ' (' + uhfName(c) + ')?')) return;
    if (U.rep.zone === rfZoneIdx && U.rep.chan >= rfEdit) { if (U.rep.chan === rfEdit) setRepeat(false); U.rep.chan = Math.max(0, U.rep.chan - 1); }
    if (Number(U.chan[rfZoneIdx]) > rfEdit) U.chan[rfZoneIdx]--;
    list.splice(rfEdit, 1); saveZones(); saveU();
    if (U.mode && rfZoneIdx === zoneAt()) sendUhf();
    closeRfEdit(Math.max(0, Math.min(rfEdit, list.length - 1)));
  }

  function paintPeople() {
    const box = $('dcList'); box.innerHTML = '';
    people.forEach((p, i) => box.appendChild(row(p.name, String(p.id), [['\u2715', '', () => { people.splice(i, 1); savePeople(); paintPeople(); paint(); }]])));
    if (!people.length) empty(box, 'No DMR contacts yet.');
  }
  function paintRf() {
    $('rfDmr').hidden = !hasDmr; $('rfDmrId').value = RF.dmrId(U.dmrId) || '';
    $('rfMode').textContent = U.mode ? 'Back to AllStar mode' : 'Switch to UHF mode';
    $('rfNote').textContent = repeating() ? 'Repeat mode is on.' : 'UHF and AllStar run one at a time. Only Repeat mode uses both.';
  }
  function paintRep() {
    const r = U.rep, z = zoneList[r.zone] || zoneList[0], a = S.accounts[r.acct] || S.accounts[0];
    $('rpGain').value = String(repGain());
    $('rpOn').checked = r.on; $('rpMon').checked = !!r.mon;
    options($('rpZone'), zoneOptions(), r.zone);
    options($('rpChan'), z.channels.length ? z.channels.map((c, i) => [i, (i + 1) + '  ' + uhfName(c)]) : [['', 'No channels in this zone']], r.chan);
    options($('rpAcct'), S.accounts.map((x, i) => [i, acctLabel(x)]), r.acct);
    options($('rpNode'), [['', 'Node only (no link)']].concat(((a && a.channels) || []).map((c) => [c.id, c.name || 'Node ' + c.id])), r.node);
  }
  function changeRep(key, el, number) {
    if (U.rep.on) setRepeat(false);   // a new choice takes effect when it is switched on again
    U.rep[key] = number ? Number(el.value) || 0 : el.value;
    if (key === 'zone') U.rep.chan = 0;
    if (key === 'acct') U.rep.node = '';
    saveU(); paintRep();
  }

  // ---------- screen ----------
  const DB_MIN = -45, DB_MAX = 3, LED_N = 32;
  (function buildMeter() {
    const pos = (db) => ((db - DB_MIN) / (DB_MAX - DB_MIN) * 100) + '%';
    [-45, -30, -20, -10, -3, 0, 3].forEach((db) => {
      const t = document.createElement('i'); t.style.left = pos(db); $('track').appendChild(t);
    });
    for (let i = 0; i < LED_N; i++) {
      const db = DB_MIN + (i + 0.5) * (DB_MAX - DB_MIN) / LED_N;
      const b = document.createElement('b');
      b.className = db < -12 ? '' : db < -3 ? 'a' : 'r';
      b.setAttribute('data-db', db.toFixed(1));
      $('leds').appendChild(b);
    }
  })();
  const ledEls = Array.prototype.slice.call($('leds').children);
  const ledDb = ledEls.map((b) => Number(b.getAttribute('data-db')));
  let level = 0, ledsOn = 0;
  // Native level is 0..100 over -45..0 dBFS.
  function setLevel(pct) {
    level = Math.max(0, Math.min(100, Number(pct) || 0));
    if (!modalOpen()) paintLeds();
  }
  // Touches only the lights that change. Behind an open menu it waits; the display timer catches up afterwards.
  function paintLeds() {
    const db = level > 0 ? level * 0.45 - 45 : -999;
    let n = 0;
    while (n < LED_N && ledDb[n] <= db) n++;
    for (; ledsOn < n; ledsOn++) ledEls[ledsOn].classList.add('on');
    for (; ledsOn > n; ledsOn--) ledEls[ledsOn - 1].classList.remove('on');
  }

  // Audio display under the blue strip. It stays still: flat and dark when quiet, and it lights up in place while audio is
  // received. The native side sends one loudness value, not frequencies, so the peak positions are fixed styling and only
  // their height and brightness follow the received audio. Transmit audio is not shown here.
  const COLS = 120, BANDS = 12, SCOPE_MS = 100, SPLIT = 0.52;   // SPLIT: where the colour band starts
  const PEAKS = [[0.28, 0.026, 0.9], [0.40, 0.024, 0.92], [0.485, 0.02, 0.5], [0.555, 0.026, 1], [0.74, 0.034, 0.55]];   // position, width, height
  const NOISE = []; for (let i = 0; i < COLS * BANDS; i++) NOISE.push(Math.random());   // fixed grain, never moves
  const recent = PEAKS.map(() => 0);   // last few received levels; each peak follows its own slightly delayed one
  const amp = PEAKS.map(() => 0);
  let scopeIdle = false, band = null;
  function sizeScope() {
    const c = $('scope'), r = window.devicePixelRatio || 1;
    c.width = Math.max(1, Math.round(c.clientWidth * r)); c.height = Math.max(1, Math.round(c.clientHeight * r));
    drawScope();
  }
  function drawScope() {
    const c = $('scope'), g = c.getContext('2d'), w = c.width, h = c.height;
    const split = Math.round(h * SPLIT), px = Math.max(1, Math.round(w / 240)), cw = w / COLS, rh = (h - split) / BANDS;
    const loud = Math.max.apply(null, amp), vals = [];
    for (let i = 0; i < COLS; i++) {
      const x = (i + 0.5) / COLS;
      let v = 0;
      PEAKS.forEach((p, k) => { const d = (x - p[0]) / p[1]; v += amp[k] * p[2] / (1 + d * d); });
      vals.push(Math.min(1, v));
    }
    g.fillStyle = '#02060c'; g.fillRect(0, 0, w, h);
    // colour band, written as pixels: one drawing call instead of 1,440
    if (h > split) {
      if (!band || band.width !== w || band.height !== h - split) { band = g.createImageData(w, h - split); band.data.fill(255); }
      const d = band.data;
      for (let r = 0; r < BANDS; r++) {
        const y0 = Math.floor(split + r * rh) - split, y1 = Math.floor(split + (r + 1) * rh) - split;
        if (y1 <= y0) continue;
        for (let i = 0; i < COLS; i++) {
          const n = NOISE[r * COLS + i], t = Math.min(1, vals[i] * (0.45 + 0.75 * n) + loud * 0.22 * n * n);
          const red = Math.round(6 + 130 * t * t), green = Math.round(24 + 14 * n + 190 * t), blue = Math.round(70 + 26 * n + 145 * t);
          for (let x = Math.floor(i * cw), x1 = Math.floor((i + 1) * cw); x < x1; x++) {
            const at = (y0 * w + x) * 4;
            d[at] = red; d[at + 1] = green; d[at + 2] = blue;
          }
        }
        for (let y = y0 + 1; y < y1; y++) d.copyWithin(y * w * 4, y0 * w * 4, (y0 + 1) * w * 4);
      }
      g.putImageData(band, 0, split);
    }
    // grid
    g.fillStyle = '#1f4166';
    for (let i = 1; i < 6; i++) g.fillRect(Math.round(w * i / 6), 0, px, h);
    g.fillRect(0, Math.round(split * 0.3), w, px); g.fillRect(0, Math.round(split * 0.65), w, px);
    // trace
    const y = (v) => split - px * 3 - v * (split - px * 11);
    g.beginPath(); g.moveTo(0, y(vals[0]));
    vals.forEach((v, i) => g.lineTo((i + 0.5) * cw, y(v)));
    g.lineTo(w, y(vals[COLS - 1]));
    g.strokeStyle = '#62e6ea'; g.lineWidth = px * 2; g.lineJoin = 'round'; g.stroke();
    g.lineTo(w, split); g.lineTo(0, split); g.closePath();
    g.fillStyle = 'rgba(70, 170, 215, .45)'; g.fill();
    // centre marker
    const m = px * 5;
    g.fillStyle = '#fff'; g.beginPath(); g.moveTo(w / 2 - m, 0); g.lineTo(w / 2 + m, 0); g.lineTo(w / 2, m); g.fill();
  }
  setInterval(() => {
    if (document.hidden || modalOpen()) return;   // nothing moves behind an open menu, so the menu stays quick
    paintLeds();
    if (fp.on && fp.size === 'l') return;   // the large talk key covers the display
    const receiving = U.mode ? uhfState.rx === 2 && !onAir() : !onAir() && S.radio.state === 'connected' && Date.now() - S.lastRx < 400;
    // UHF reports signal strength, not loudness, so its display gets a little movement of its own.
    recent.unshift(receiving ? (U.mode ? level / 100 * (0.55 + 0.45 * Math.random()) : level / 100) : 0); recent.pop();
    let top = 0;
    amp.forEach((a, k) => {
      const v = recent[(k * 2) % recent.length];
      amp[k] = v > a ? a + (v - a) * 0.7 : a + (v - a) * 0.4;   // quick rise, softer fall
      if (amp[k] < 0.01) amp[k] = 0;
      top = Math.max(top, amp[k], v);
    });
    if (!top && scopeIdle) return;   // already drawn flat; save the radio's CPU
    scopeIdle = !top; drawScope();
  }, SCOPE_MS);
  window.addEventListener('resize', () => { sizeScope(); fitName(); applyFp(); });

  // Every channel name has the same letter height. A name too long for the line is narrowed, not shrunk;
  // past the narrowest setting the CSS adds an ellipsis.
  const NARROWEST = 0.7;
  function fitName() {
    const el = $('linkText');
    el.style.flex = el.style.margin = el.style.transform = '';
    const need = el.scrollWidth + 1, room = el.clientWidth;
    if (!room || need <= room + 1) return;
    const k = Math.max(NARROWEST, room / need), wide = room / k;
    el.style.flex = '0 0 ' + wide + 'px';
    el.style.margin = '0 ' + (room - wide) / 2 + 'px';
    el.style.transform = 'scaleX(' + k + ')';
  }

  const pad2 = (n) => (n < 10 ? '0' : '') + n;
  // Blue strip, left side: what the radio is doing now.
  // On DMR, the name of whoever is talking takes the place of RECEIVE and TRANSMIT.
  const talker = (id) => { const c = uhfChan(); return c && c.dmr && id ? RF.contactName(people, id) || 'ID ' + id : ''; };
  const setClass = (el, c) => { if (el.className !== c) el.className = c; };
  function paintMode() {
    if (U.mode) {
      const u = uhfState, m = !u.ready ? ['STARTING', ''] : U.rep.on ? (u.tx ? ['POC > RF', 'tx'] : u.rx === 2 ? ['RF > POC', 'rx'] : S.radio.state === 'connected' ? ['REPEAT ON', ''] : ['POC OFFLINE', 'err'])
        : onAir() ? [talker(RF.dmrId(U.dmrId)).toUpperCase() || 'TRANSMIT', 'tx'] : u.rx === 2 ? [talker(u.caller).toUpperCase() || 'RECEIVE', 'rx'] : u.rx === 1 ? ['BUSY', ''] : [uhfChan() ? 'STANDBY' : 'NO CHANNEL', ''];
      if ($('modeText').textContent !== m[0]) $('modeText').textContent = m[0];
      setClass($('strip'), 'strip lcd ' + m[1]);
      return;
    }
    const st = S.radio.state, tx = pttHeld || S.radio.tx;
    const rx = !tx && (S.radio.remoteKeyed || Date.now() - S.lastRx < 400);
    const f = chans()[curChanIdx()], linked = !!(S.links[0] && (!f || S.links.indexOf(f.id) >= 0));
    const m = st === 'failed' ? ['FAILED', 'err'] : st === 'connecting' ? ['CONNECTING', '']
      : st !== 'connected' ? ['OFFLINE', ''] : tx ? [String((account() || {}).callerId || '').toUpperCase() || 'TRANSMIT', 'tx'] : Date.now() < S.switchUntil ? ['SWITCHING', ''] : rx ? [(S.talker || 'RECEIVE').toUpperCase(), 'rx'] : [linked ? 'LINKED' : 'NOT LINKED', ''];
    if ($('modeText').textContent !== m[0]) $('modeText').textContent = m[0];
    setClass($('strip'), 'strip lcd ' + m[1]);
  }

  function paintChan(tx) {
    const list = chans();
    // While the arrows are resting on a channel, follow the actual link.
    if (!tuneTimer && S.links[0] && favOf(S.links[0])) S.chanIdx = list.indexOf(favOf(S.links[0]));
    const i = curChanIdx(), f = list[i];
    const shownId = f ? f.id : S.links[0] || '';
    const linked = !!shownId && S.links.indexOf(shownId) >= 0;
    const lt = $('linkText');
    const text = f ? (f.name || f.id) : S.links[0] || 'NO CHANNELS';
    if (lt.textContent !== text) { lt.textContent = text; fitName(); }
    $('linkline').className = 'linkline' + (tx ? ' tx' : linked ? ' linked' : '') + (ringItem() === '+line' ? ' sel' : '');
    $('chanText').textContent = list.length ? pad2(i + 1) + 'CH' : '--CH';
    $('chanBtn').className = 'chanbtn' + (ringItem() === '+chan' ? ' sel' : '');
  }

  // Same screen in UHF mode: zone where the account was, channel frequency on the right, ZONE key in the middle.
  function paintUhf() {
    const a = account(), c = uhfChan(), tx = onAir(), sel = ringItem(), lt = $('linkText');
    // The operator's own call sign from the APRS page (without the SSID); the AllStar account only when that is empty.
    $('call').textContent = String((trackConf() || {}).call || '').split('-')[0] || (a ? a.callerId || a.name : '') || 'OMNILINK';
    $('acctName').textContent = U.rep.on ? 'POC: ' + (U.rep.node ? nodeName(U.rep.node) : a ? acctLabel(a) : '') : 'UHF: ' + zoneList[zoneAt()].name;
    $('statusText').textContent = uhfState.ready ? (U.rep.on ? 'Repeat' : c && c.dmr ? RF.dmrLabel(c.dmr) : 'Ready') : uhfState.detail || 'Starting';
    $('status').className = 'status lcd' + (uhfState.ready ? ' ok' : '');
    $('userCount').textContent = c ? RF.show(tx ? c.tx : c.rx) : '';
    const text = c ? uhfName(c) : 'NO CHANNELS';
    if (lt.textContent !== text) { lt.textContent = text; fitName(); }
    $('linkline').className = 'linkline' + (tx ? ' tx' : '') + (sel === '+line' ? ' sel' : '');
    $('chanText').textContent = c ? pad2(uhfIdx() + 1) + 'CH' : '--CH';
    $('chanBtn').className = 'chanbtn' + (sel === '+chan' ? ' sel' : '');
    $('conn').className = 'conn' + (sel === '+conn' ? ' sel' : '');
    $('connText').textContent = 'ZONE ' + (zoneAt() + 1);
    $('gear').classList.toggle('sel', sel === '+gear');
    $('acctBtn').classList.toggle('sel', sel === '+acct');
    $('acctBtn').textContent = 'U'; $('acctBtn').setAttribute('aria-label', 'UHF \u2013 tap for AllStar');
    const low = U.power === 'low' || (U.power === 'chan' && c && !c.high);
    $('pwrText').hidden = !c; $('pwrText').textContent = low ? 'PWR-L' : 'PWR-H';   // transmit power
    paintMode(); applyFp();
  }

  function paint() {
    paintMsgBar();
    if (U.mode) { paintUhf(); return; }
    $('pwrText').hidden = true;
    const a = account();
    const r = S.radio;
    const tx = pttHeld || r.tx;
    $('call').textContent = a ? (a.callerId || a.name || 'NODE ' + a.node) : 'OMNILINK';
    $('statusText').textContent = !a ? 'No account'
      : r.state === 'connected' ? 'Connected: ' + a.node
      : r.state === 'connecting' ? (r.detail || 'Connecting\u2026')
      : r.state === 'failed' ? (r.detail || 'Connection failed')
      : 'Disconnected';
    $('status').className = 'status lcd' + (r.state === 'connected' ? ' ok' : r.state === 'failed' ? ' err' : '');
    $('acctName').textContent = a ? acctLabel(a) : '';
    $('userCount').textContent = r.state === 'connected' && S.users ? S.users + ' online' : '';
    $('conn').className = 'conn' + (r.state === 'connected' ? ' live' : r.state === 'connecting' ? ' busy' : '') + (ringItem() === '+conn' ? ' sel' : '');
    $('connText').textContent = r.state === 'connected' ? 'DISCONNECT' : r.state === 'connecting' ? 'CONNECTING' : 'CONNECT';
    $('gear').classList.toggle('sel', ringItem() === '+gear');
    $('acctBtn').classList.toggle('sel', ringItem() === '+acct');
    $('acctBtn').setAttribute('aria-label', a ? 'Account: ' + acctLabel(a) + ' \u2013 tap for next' : 'No accounts');
    $('acctBtn').textContent = a ? String.fromCharCode(65 + S.accounts.indexOf(a) % 26) : '-';
    paintChan(tx);
    paintMode();
    applyFp();
  }
  setInterval(() => {
    if (!U.mode) $('linkline').classList.toggle('rx', !(pttHeld || S.radio.tx) && (S.radio.remoteKeyed || Date.now() - S.lastRx < 400));
    if (!modalOpen()) paintMode();
  }, 150);


  // A station starts talking: ask our node and the linked one whether it is them.
  function rxStarted() {
    S.talker = '';
    const a = account(), ids = [a && a.node, S.links[0]].filter((x, i, l) => x && l.indexOf(x) === i);
    if (N.askKeyed && connected() && a.callerId) ids.forEach((id) => N.askKeyed(id));
  }

  // Called by the native app.
  window.HT = {
    // Errors from the native side; after one of them the talk key no longer counts as held.
    toast(msg) { if (U.mode && pttHeld) { pttHeld = false; paint(); } toast(String(msg || '')); },
    onState(s) {
      const was = S.radio.state;
      S.radio = s || S.radio;
      if (!S.radio.tx && pttHeld && S.radio.state !== 'connected') pttHeld = false;
      if (S.radio.state === 'connected' && was !== 'connected' && S.pendingLink) {
        const id = S.pendingLink;
        setTimeout(() => linkNode(id), 800);
      }
      if (S.radio.state === 'idle') { S.links = []; S.users = 0; }
      else if (S.radio.state !== 'connected') S.users = 0;
      paint();
      if ($('view-acct').classList.contains('on')) paintAccts();
    },
    onLevel(rx, tx) {
      if (U.mode) return;   // the meter shows UHF signal strength
      if (rx > 0) { if (Date.now() - S.lastRx > 700) rxStarted(); S.lastRx = Date.now(); }
      setLevel(pttHeld || S.radio.tx ? tx : rx);
    },
    onUhf(s) {
      uhfState = s || uhfState;
      if (!uhfState.tx && !uhfState.ready && U.mode) pttHeld = false;
      if (U.mode) { setLevel(uhfState.rx ? Math.max(20, uhfState.signal) : 0); paint(); }
    },
    onTrack(s) {
      const c = trackConf(); track = s || track;
      if (c && s && s.gps !== undefined && s.gps !== c.gps) { c.gps = s.gps; paintTrackConfig(); } else paintTrack();
    },
    warmUp: warmUp,
    onTrackConfig() { fillQuick(); paintTrackConfig(); paint(); paintMail(); if ($('ctModal').classList.contains('open')) openContacts(ctCall); },
    onMail() { paintMail(); paintMsgBar(); paintMailCount(); paintAprsIcon(); },
    onNewMail(call, text) { toast(whoIs(call) + ': ' + text, 8000); $('toast').classList.add('mail'); },
    onText(t) {
      // app_rpt sends its network as "L T27339,T1000,R2000"; show only the user count, not the raw list.
      t = String(t || '').replace(/\0/g, '').trim();
      // Answer to askKeyed: "K <us> <node> <keyed 0/1> <seconds>". Only a node that says it is keyed gets its name shown.
      const k = /^K \S+ (\S+) ([01]) \d+$/.exec(t);
      if (k) { if (k[2] === '1') { S.talker = nodeName(k[1]); paint(); } return; }
      if (t.indexOf('L ') !== 0 && t !== 'L') return;
      const own = account() ? String(account().node) : '';
      const nodes = t.slice(1).split(',').map((s) => s.trim().replace(/^[A-Z]/, '')).filter((s) => s && s !== own);
      // The node reports no links at all: stop showing an old one as linked. New links get time to appear in the report.
      if (!nodes.length && S.links.length && Date.now() - S.linkAt > 40000) { S.links = []; paint(); }
      if (nodes.length !== S.users) { S.users = nodes.length; paint(); }
    },
    // The PC setup app reads the settings, or sends new ones. After a change the page starts over, so no old copy is left in use.
    pc(m) {
      const s = { accounts: S.accounts, idx: S.idx, zones: hasUhf ? zoneList : null, uhf: U };
      if (m.do === 'read') { N.pcDone(m.id, '', window.OLPC.read(s)); return; }
      const mine = () => Object.keys(localStorage).filter((k) => k.indexOf('olht.') === 0);
      if (m.do === 'copy') {   // everything, passwords included, for another radio
        const page = {};
        mine().forEach((k) => { if (load(k, null) !== null) page[k] = localStorage.getItem(k); });
        page[K.acct] = JSON.stringify(S.accounts); page[K.uhf] = JSON.stringify(U);
        if (hasUhf) { page[K.zones] = JSON.stringify(zoneList); page[K.people] = JSON.stringify(people); }
        N.pcDone(m.id, '', { page: page }); return;
      }
      if (onAir()) { N.pcDone(m.id, 'The radio is transmitting. Try again when it is done'); return; }
      if (repeating()) { N.pcDone(m.id, 'Repeat mode is on. Turn it off on the radio first'); return; }
      if (m.do === 'paste') {
        const p = window.OLPC.paste(m.page);
        if (p.error) { N.pcDone(m.id, p.error); return; }
        if (U.mode) N.uhfOn(false);
        N.radioDisconnect();
        mine().forEach((k) => localStorage.removeItem(k));
        Object.keys(p.set).forEach((k) => localStorage.setItem(k, p.set[k]));
        N.pcDone(m.id, '', { saved: true }, true);
        setTimeout(() => location.reload(), 300);
        return;
      }
      const c = window.OLPC.change(s, m, RF);
      if (c.error) { N.pcDone(m.id, c.error); return; }
      if (!m.accounts && !m.zones && m.power === undefined && m.limit === undefined && m.gain === undefined) { N.pcDone(m.id, '', { saved: true }); return; }
      if (c.accountsChanged) { N.radioDisconnect(); save(K.idx, c.idx); if (c.idx !== S.idx || c.accounts.every((a) => a.node !== (account() || {}).node)) save(K.links, []); }
      save(K.acct, c.accounts); save(K.uhf, c.uhf);
      if (hasUhf) save(K.zones, c.zones);
      N.pcDone(m.id, '', { saved: true }, true);
      setTimeout(() => location.reload(), 300);
    },
    onDirectory() { $('linkText').textContent = ''; paint(); },
    onButton(type, code, label) { buttonEvent(type === 'down', code, label); },
    openSettings() { if ($('setModal').classList.contains('open')) closeSettings(); else openSettings(); },
    // Device Back key: returns true when it closed/stepped back a dialog, false to let the app go to the background.
    back() { if (!modalOpen()) return false; modalBack(); return true; },
  };

  // ---------- button mapping (hardware keys, OEM PTT intents, Bluetooth buttons) ----------
  const ACTIONS = [['ptt', 'PTT (hold)'], ['up', 'Up \u2013 previous account'], ['down', 'Down \u2013 next account'],
    ['left', 'Left \u2013 previous channel / move'], ['right', 'Right \u2013 next channel / move'], ['green', 'Green / Select \u2013 select highlighted item'], ['red', 'Red \u2013 unlink / disconnect']];
  const ACTION_FN = { up: () => cycleAccount(-1), down: () => cycleAccount(1), left: () => sideKey(-1), right: () => sideKey(1), green: greenPress, red: redPress };
  const bt = { learning: null, map: load(K.map, {}) };
  const typing = (e) => e.target && e.target.closest && e.target.closest('input, textarea, select');
  const keyAction = (code) => Object.keys(bt.map).find((a) => { const b = bt.map[a]; return b && b.codes && b.codes.indexOf(code) >= 0; });
  function assign(action, binding) {
    for (const k of Object.keys(bt.map)) {
      if (k !== action && binding && bt.map[k] && bt.map[k].codes.some((c) => binding.codes.indexOf(c) >= 0)) delete bt.map[k];   // one button, one job
    }
    if (binding) bt.map[action] = binding; else delete bt.map[action];
    bt.learning = null;
    save(K.map, bt.map);
    paintBt();
    const name = (ACTIONS.find((x) => x[0] === action) || [0, action])[1];
    toast(binding ? name + ': ' + binding.label : name + ': cleared');
  }
  // The AnySecu W6 PRO's channel knob, unless its codes are assigned to something else. Ignored in menus and on the air.
  const KNOB = { HT_KEY_291: 1, HT_KEY_292: -1 };
  function knob(dir) { if (!modalOpen() && !pttHeld && !onAir()) (U.mode ? stepUhf : stepChannel)(dir); }
  function press(action) {
    if (action === 'ptt') { pttDown(); return; }
    if (modalOpen() && MODAL_FN[action]) { MODAL_FN[action](); return; }
    if (ACTION_FN[action]) ACTION_FN[action]();
  }
  function release(action) { if (action === 'ptt') pttUp(); else if (action === 'green') kfSelectUp(); }
  // One entry point for native radio buttons/OEM intents (HT.onButton) and desktop keyboards.
  // The ZL8668's side keys: F7/F8 comes at the press, the Up/Down arrow only once the key is let go (a one second hold gives
  // Left/Right instead). Once that pairing has been seen, menus move at the press and the arrow that follows is skipped.
  const SIDE = { F7: [38, -1], F8: [40, 1] };
  const side = { pairs: false, code: '', up: 0, skip: 0 };
  function sideKeyEvent(down, code) {
    const s = SIDE[code];
    if (!s || hasDmr) return;   // on the AnySecu W6 PRO, F7 means that a call ended
    if (!down) { side.code = code; side.up = Date.now(); return; }
    side.code = ''; side.skip = 0;
    const list = side.pairs && modalOpen() ? kfList() : [];
    if (!list.length || kfHold || list[kfCurrent(list)].tagName === 'SELECT') return;   // on a choice, a hold changes the value: wait
    side.skip = s[0]; kfMove(s[1]);
  }
  // True when the arrow was already acted on at the press.
  function sideArrow(key) {
    if (SIDE[side.code] && SIDE[side.code][0] === key && Date.now() - side.up < 400) side.pairs = true;
    side.code = '';
    if (!side.skip) return false;
    const dir = side.skip === 40 ? 1 : -1, same = key === side.skip;
    side.skip = 0;
    if (same) return true;
    if (key === 38 + dir) { if (modalOpen()) kfMove(dir); return true; }   // held: one more step, and never a changed value
    return false;
  }
  function buttonEvent(down, code, label) {
    if (!code) return false;
    if (bt.learning) {
      if (down) assign(bt.learning, { codes: [code], label: label || code });
      return true;
    }
    const a = keyAction(code);
    if (!a && KNOB[code]) { if (down) knob(KNOB[code]); return true; }
    if (!a) { sideKeyEvent(down, code); return false; }
    if (down) press(a); else release(a);
    return true;
  }
  const domCode = (e) => e.code || e.key || e.keyIdentifier || (e.keyCode ? 'Key' + e.keyCode : '');
  const modalOpen = () => !!document.querySelector('.modal.open');

  // ---------- dialog navigation (radio D-pad / mapped buttons) ----------
  // Dialogs get an app-drawn highlight too. A field is only DOM-focused (which pops the on-screen keyboard) on Select.
  let kfEl = null, kfIdx = 0, kfEditing = false;
  function kfList() {
    const m = document.querySelector('.modal.open');
    if (!m) return [];
    return Array.prototype.filter.call(m.querySelectorAll('button, input, select'),
      (el) => !el.disabled && el.offsetParent !== null && getComputedStyle(el).visibility !== 'hidden');
  }
  function kfShow(el) {
    if (kfEl && kfEl !== el) kfEl.classList.remove('kf');
    kfEl = el;
    if (!el) return;
    el.classList.add('kf');
    if (el.scrollIntoViewIfNeeded) el.scrollIntoViewIfNeeded(false); else el.scrollIntoView(false);
  }
  // Index of the highlighted control; if a repaint replaced it, the control now at the same position.
  function kfCurrent(list) {
    const i = list.indexOf(kfEl);
    return i >= 0 ? i : Math.max(0, Math.min(kfIdx, list.length - 1));
  }
  function kfReset() {
    const a = document.activeElement;
    if (a && a !== document.body && a.blur) a.blur();
    kfIdx = 0; kfEditing = false;
    // Start on the dialog's first real item, not the Back / × header buttons.
    const list = kfList();
    const first = list.filter((el) => !el.closest('.sethead'))[0] || list[0] || null;
    kfIdx = Math.max(0, list.indexOf(first));
    kfShow(first);
  }
  function kfMove(dir) {
    const list = kfList();
    if (!list.length) return;
    let i = kfCurrent(list);
    if (list[i] === kfEl) i = (i + dir + list.length) % list.length;
    kfIdx = i; kfShow(list[i]);
  }
  function kfSide(dir) {
    const el = kfEl;
    if (el && el.tagName === 'SELECT' && kfList().indexOf(el) >= 0) {
      const n = el.options.length;
      el.selectedIndex = (el.selectedIndex + dir + n) % n;
      el.dispatchEvent(new Event('change', { bubbles: true }));
    } else kfMove(dir);
  }
  // Select on a control with a hold action (channel rows): short press = click, hold = el._hold().
  const HOLD_MS = 600;
  let kfHold = null;
  function kfSelectDown() {
    const list = kfList();
    if (!list.length) return;
    kfIdx = kfCurrent(list);
    const el = list[kfIdx];
    if (!el._hold) { kfActivate(); return; }
    if (kfHold) return;
    kfShow(el);
    const h = { el: el, fired: false };
    h.timer = setTimeout(() => { h.fired = true; vibrate(25); el._hold(); }, HOLD_MS);
    kfHold = h;
  }
  function kfSelectUp() {
    const h = kfHold;
    if (!h) return;
    kfHold = null;
    clearTimeout(h.timer);
    if (!h.fired && document.body.contains(h.el)) h.el.click();
  }
  // A held key repeats; treat the first repeat as the hold (also covers devices that report long-press quickly).
  function kfHoldFire() {
    const h = kfHold;
    if (!h || h.fired) return;
    clearTimeout(h.timer);
    h.fired = true; vibrate(25); h.el._hold();
  }
  function kfActivate() {
    const list = kfList();
    if (!list.length) return;
    kfIdx = kfCurrent(list);
    const el = list[kfIdx];
    kfShow(el);
    if (el.tagName === 'SELECT') kfSide(1);
    else if (el.tagName === 'INPUT' && el.type !== 'checkbox') editField(el);
    else el.click();
  }
  // The radio's keyboard doesn't open for page fields; type in a native dialog instead.
  function editField(el) {
    if (!N.editText || !el.id) { kfEditing = true; el.focus(); return; }
    const lbl = document.querySelector('label[for="' + el.id + '"]');
    N.editText({ id: el.id, value: el.value, label: lbl ? lbl.textContent : el.placeholder || '', hint: el.placeholder || '',
      password: el.type === 'password', decimal: el.inputMode === 'decimal', numeric: el.inputMode === 'numeric', max: el.maxLength > 0 ? el.maxLength : 0 });
  }
  // Back / Red: finish editing a field, then step back through the dialogs.
  function modalBack() {
    const a = document.activeElement;
    if (a && a !== document.body && a.closest && a.closest('.modal')) { a.blur(); kfEditing = false; kfShow(a); return; }
    const open = (document.querySelector('.modal.open') || {}).id;
    if (open === 'ctModal') closeContacts();
    else if (open === 'ctAsk') closeAsk();
    else if (open === 'credModal') $('cfCancel').click();
    else if (open === 'chEdModal') closeChanEdit();
    else if (open === 'rfEdModal') closeRfEdit(rfEdit);
    else if (open === 'rfModal') closeRfChannels();
    else if (open === 'chanMenu') closeChanMenu();
    else if (open === 'chanModal') closeChannels();
    else if ($('setBack').style.visibility === 'visible') $('setBack').click();
    else closeSettings();
  }
  const MODAL_FN = { up: () => kfMove(-1), down: () => kfMove(1), left: () => kfSide(-1), right: () => kfSide(1), green: kfSelectDown, red: modalBack };
  // List repaints (e.g. Accounts after "Use") replace the highlighted button; re-highlight the same position.
  if (window.MutationObserver) {
    const mo = new MutationObserver(() => {
      if (kfEl && !document.body.contains(kfEl) && modalOpen()) { const l = kfList(); kfShow(l[kfCurrent(l)] || null); }
    });
    Array.prototype.forEach.call(document.querySelectorAll('.modal'), (m) => mo.observe(m, { childList: true, subtree: true }));
  }
  // Radio D-pad (unmapped): Left/Right walk the focus ring, Up/Down jump between rows, Select/Enter activates.
  const NAV = { 37: -1, 39: 1 };
  const ROW = { 38: -1, 40: 1 };
  let keysDown = {};
  window.addEventListener('blur', () => { keysDown = {}; });
  document.addEventListener('keydown', (e) => {
    if (typing(e)) {
      // Editing a field picked with the D-pad: the keyboard's Enter (or Up/Down) finishes editing instead of submitting.
      if (kfEditing && (e.keyCode === 13 || ROW[e.keyCode])) {
        e.preventDefault();
        e.target.blur(); kfEditing = false; kfShow(e.target);
        if (ROW[e.keyCode]) kfMove(ROW[e.keyCode]);
      }
      return;
    }
    // The app owns the highlight; stop the WebView moving its own focus between buttons (and popping the keyboard).
    const navKey = NAV[e.keyCode] || ROW[e.keyCode] || e.keyCode === 13 || e.keyCode === 23;
    if (navKey) e.preventDefault();
    // Chrome 49 (the radio's WebView) sends a held key as plain repeated keydowns without e.repeat; track held keys ourselves.
    const repeat = e.repeat || !!keysDown[e.keyCode];
    keysDown[e.keyCode] = true;
    if (repeat) {
      if (kfHold && (e.keyCode === 13 || e.keyCode === 23)) kfHoldFire();
      else if (modalOpen() && ROW[e.keyCode]) kfMove(ROW[e.keyCode]);
      return;
    }
    if (buttonEvent(true, domCode(e), 'Key ' + domCode(e))) { e.preventDefault(); e.stopImmediatePropagation(); return; }
    if (sideArrow(e.keyCode)) return;
    if (modalOpen()) {
      if (ROW[e.keyCode]) kfMove(ROW[e.keyCode]);
      else if (NAV[e.keyCode]) kfSide(NAV[e.keyCode]);
      else if (e.keyCode === 13 || e.keyCode === 23) kfSelectDown();
      return;
    }
    if (NAV[e.keyCode]) sideKey(NAV[e.keyCode]);
    else if (ROW[e.keyCode]) moveRow(ROW[e.keyCode]);
    else if (e.keyCode === 13 || e.keyCode === 23) activate();
  }, true);
  // Never leave DOM focus (and the WebView's focus ring) on a radio-screen button; in dialogs, keep the highlight on the focused field.
  document.addEventListener('click', (e) => {
    const el = e.target;
    if (!N.editText || !el || el.tagName !== 'INPUT' || el.type === 'checkbox' || !el.closest('.modal')) return;
    e.preventDefault();
    el.blur(); kfShow(el); editField(el);
  }, true);
  document.addEventListener('focusin', (e) => {
    const t = e.target;
    if (!t || !t.closest) return;
    if (!t.closest('.modal')) { if (t.blur) t.blur(); } else if (t.matches && t.matches('input, select, button')) kfShow(t);
  }, true);
  // The on-screen keyboard shrinks the page; keep the field being typed in (and its label) visible above it.
  window.addEventListener('resize', () => {
    const a = document.activeElement;
    if (!a || !a.closest || !a.closest('.modal') || a.tagName !== 'INPUT') return;
    const lbl = a.previousElementSibling;
    (lbl && lbl.tagName === 'LABEL' ? lbl : a).scrollIntoView(true);
  });
  document.addEventListener('keyup', (e) => {
    delete keysDown[e.keyCode];
    if (typing(e)) return;
    if ((e.keyCode === 13 || e.keyCode === 23) && kfHold) { e.preventDefault(); kfSelectUp(); return; }
    if (buttonEvent(false, domCode(e))) { e.preventDefault(); e.stopImmediatePropagation(); }
  }, true);

  // ---------- floating PTT ----------
  const fp = Object.assign({ on: false, size: 's' }, load(K.fp, {}));
  if (Number(load('olht.fpVer', 1)) < 2) { fp.on = false; save(K.fp, fp); save('olht.fpVer', 2); }   // new default: off
  // Corner points [x, y, radius] to an SVG path with rounded corners.
  function roundPath(pts) {
    const n = pts.length;
    return pts.map((p, i) => {
      const to = (q) => { const dx = q[0] - p[0], dy = q[1] - p[1], len = Math.sqrt(dx * dx + dy * dy), k = Math.min(p[2], len / 2) / len; return (p[0] + dx * k).toFixed(1) + ' ' + (p[1] + dy * k).toFixed(1); };
      return (i ? 'L' : 'M') + to(pts[(i + n - 1) % n]) + 'Q' + p[0].toFixed(1) + ' ' + p[1].toFixed(1) + ' ' + to(pts[(i + 1) % n]);
    }).join('') + 'Z';
  }
  // Same key shapes as the bottom row: the small one like DISCONNECT, the wide ones with the angled outer corners.
  function shapeKey(el, w, h, u, wide) {
    const W = w / u, H = h / u, c = Math.min(13, H * 0.32), s = (pts) => roundPath(pts.map((p) => [p[0] * u, p[1] * u, p[2] * u]));
    const p = el.querySelectorAll('path');
    p[0].setAttribute('d', s(wide ? [[8, 1, 8], [W - 8, 1, 8], [W - 0.5, H - c, 6], [W - 10, H - 1, 9], [10, H - 1, 9], [0.5, H - c, 6]]
      : [[1, 1, 7], [W - 1, 1, 7], [W - 3, H - 1, 9], [3, H - 1, 9]]));
    p[1].setAttribute('d', s(wide ? [[11, 7, 6], [W - 11, 7, 6], [W - 5, H - c - 1, 5], [W - 12.5, H - 4.5, 6], [12.5, H - 4.5, 6], [5, H - c - 1, 5]]
      : [[5, 7, 5], [W - 5, 7, 5], [W - 7, H - 4.5, 6], [7, H - 4.5, 6]]));
  }
  let fpBox = '';
  function applyFp() {
    const el = $('fptt'), box = $('scope').parentNode, full = fp.on && fp.size === 'l';
    el.className = 'fptt ' + fp.size + (fp.on ? ' on' : '') + (pttHeld || S.radio.tx ? ' tx' : '');
    if (box.classList.contains('full') !== full) { box.classList.toggle('full', full); scopeIdle = false; }
    if (!fp.on) return;
    const w = box.clientWidth, h = box.clientHeight, u = Math.min(window.innerWidth / 240, window.innerHeight / 270), conn = $('conn');
    const key = [fp.size, w, h, u].join();
    if (key === fpBox) return;
    fpBox = key;
    const top = full ? 3 * u : Math.min(Math.round(h * SPLIT) + u, h - 31 * u), left = fp.size === 's' ? conn.offsetLeft : 3 * u;
    const kw = fp.size === 's' ? conn.offsetWidth : w - 6 * u, kh = h - top - u;
    el.style.left = left + 'px'; el.style.top = top + 'px'; el.style.width = kw + 'px'; el.style.height = kh + 'px';
    shapeKey(el, kw, kh, u, fp.size !== 's');
  }
  // Pointer Events need Chrome 55; Android 5.x radios ship WebView 49, so fall back to touch + mouse.
  function onPress(el, down, move, up) {
    if (window.PointerEvent) {
      el.addEventListener('pointerdown', (e) => { try { el.setPointerCapture(e.pointerId); } catch (x) { /* ok */ } down(e.clientX, e.clientY, e); });
      el.addEventListener('pointermove', (e) => move(e.clientX, e.clientY));
      ['pointerup', 'pointercancel', 'lostpointercapture'].forEach((t) => el.addEventListener(t, () => up()));
      return;
    }
    let touched = false;
    el.addEventListener('touchstart', (e) => { touched = true; const t = e.changedTouches[0]; down(t.clientX, t.clientY, e); });
    el.addEventListener('touchmove', (e) => { const t = e.changedTouches[0]; move(t.clientX, t.clientY); });
    ['touchend', 'touchcancel'].forEach((t) => el.addEventListener(t, () => up()));
    el.addEventListener('mousedown', (e) => { if (!touched) down(e.clientX, e.clientY, e); });
    el.addEventListener('mousemove', (e) => { if (!touched) move(e.clientX, e.clientY); });
    ['mouseup', 'mouseleave'].forEach((t) => el.addEventListener(t, () => { if (!touched) up(); }));
  }

  (function bindFp() {
    const el = $('fptt');
    onPress(el, (x, y, e) => { if (e.cancelable) e.preventDefault(); pttDown(); }, () => {}, pttUp);
    el.addEventListener('contextmenu', (e) => e.preventDefault());
  })();
  function bindLongPress(el, fn) {
    let timer = 0, x0 = 0, y0 = 0;
    onPress(el, (x, y) => { x0 = x; y0 = y; clearTimeout(timer); timer = setTimeout(fn, 650); },
      (x, y) => { if (Math.abs(x - x0) > 10 || Math.abs(y - y0) > 10) clearTimeout(timer); },
      () => clearTimeout(timer));
    el.addEventListener('contextmenu', (e) => e.preventDefault());
  }

  // ---------- settings ----------
  const VIEWS = { menu: 'Settings', acct: 'Accounts', nodes: 'Nodes & DTMF', bt: 'Buttons & Bluetooth', fptt: 'Floating PTT', rf: 'RF Settings', rfpwr: 'Power settings', rfrep: 'Repeat mode', rfdmr: 'DMR contacts', gps: 'GPS tracking', aprs: 'APRS', beacon: 'Beaconing', gpsrv: 'Private server', msgs: 'APRS messages', msg: 'Message' };
  let viewNow = 'menu';
  function showView(v) {
    viewNow = v;
    for (const k of Object.keys(VIEWS)) $('view-' + k).classList.toggle('on', k === v);
    $('setTitle').textContent = VIEWS[v];
    $('setBack').style.visibility = v === 'menu' ? 'hidden' : 'visible';
    if (v !== 'bt') { bt.learning = null; syncPtt(); }
    if (v === 'acct') paintAccts();
    if (v === 'nodes') paintNodes();
    if (v === 'bt') { paintBt(); $('btAudio').checked = N.isBtAudio(); }
    if (v === 'rf') paintRf();
    if (v === 'rfdmr') paintPeople();
    if (v === 'rfrep') paintRep();
    if (v === 'rfpwr') { $('rfPower').value = U.power; $('rfLimit').value = String(U.limit); $('rfSave').checked = U.save; }
    if (['gps', 'aprs', 'beacon', 'gpsrv'].indexOf(v) >= 0) { paintTrackConfig(); if (N.askTrack) N.askTrack(); }
    if (v === 'msgs' || v === 'msg') paintMail();
    if (v === 'fptt') { $('fpOn').checked = fp.on; $('fpSize').value = fp.size; }
    if (v === 'menu') {
      paintMailCount();
      $('verNote').textContent = 'OmniLink HT ' + N.getVersion();
      if (N.getPttTap) $('pttTap').checked = N.getPttTap();
      if (N.getMicGain) $('micGain').value = String(N.getMicGain());
      if (N.getMicSource) $('micSrc').value = N.getMicSource();
    }
    if ($('setModal').classList.contains('open')) kfReset();
  }
  // ---------- GPS tracking ----------
  let track = { running: false, fix: 0, sent: 0, waiting: 0, problem: '' };
  const trackConf = () => (N.trackConfig && N.trackConfig()) || null;
  // Page control -> [setting, default], shared by painting and saving.
  const TRACK = { apHost: ['ishost', 'noam.aprs2.net'], apPort: ['isport', 14580], apCall: ['call', ''], apSym: ['symbol', '/>'], apText: ['comment', ''], 
    apMice: ['mice', true], apStat: ['status', 'Off Duty'], bcSmart: ['smart', true], bcHigh: ['high', 60], bcFast: ['fast', 90], bcLow: ['low', 5],
    bcSlow: ['slow', 20], bcTurn: ['turn', 28], bcEvery: ['every', 180], bcPtt: ['pttBeacon', true] };
  // Send To is the APRS and private server switches in one; Off keeps the last choice for next time.
  const lastDest = (c) => c.aprs !== 'direct' ? 'private' : c.srv === false ? 'direct' : 'both';
  function destProblem(c, to) {
    if (to !== 'private' && !c.call) return 'Enter your ham call sign first';
    return to !== 'direct' && !(c.url && c.hasKey) ? 'Add the private server address and key first' : '';
  }
  function paintTrackConfig() {
    const c = trackConf() || {};
    $('gpMain').checked = !!c.gps; $('gpOn').checked = !!c.on && !!c.gps; $('gpUrl').value = c.url || '';
    $('gpKey').value = ''; $('gpKey').placeholder = c.hasKey ? 'Saved' : 'Not set'; $('apPass').value = ''; $('apPass').placeholder = c.hasPass ? 'Saved' : 'Not set';
    Object.keys(TRACK).forEach((id) => {
      const el = $(id), v = c[TRACK[id][0]] === undefined ? TRACK[id][1] : c[TRACK[id][0]];
      if (el.type === 'checkbox') el.checked = !!v; else el.value = String(v);
    });
    $('apOn').value = c.on ? lastDest(c) : 'off';
    paintBeaconKind(); paintTrack();
  }
  function paintBeaconKind() { $('bcSmartBox').hidden = !$('bcSmart').checked; $('bcFixedBox').hidden = $('bcSmart').checked; $('apStat').disabled = !$('apMice').checked;
    $('apDirect').hidden = $('apOn').value === 'private'; }
  const since = (t) => { const s = Math.max(0, (Date.now() - t) / 1000); return s < 90 ? 'just now' : s < 5400 ? Math.round(s / 60) + ' min ago' : Math.round(s / 3600) + ' hr ago'; };
  function paintTrack() {
    const c = trackConf() || {}, lines = [];
    if (!c.gps) lines.push(c.on ? 'GPS is off - sending resumes when it is on' : 'GPS is off');
    else if (!c.on) lines.push('GPS is on, not sending');
    else {
      if (track.problem) lines.push(track.problem);
      lines.push(track.fix ? 'GPS fix: ' + since(track.fix) : 'Looking for GPS - needs open sky');
      if (track.seen) lines.push('Satellites: ' + track.used + ' used, ' + track.seen + ' heard');
      const to = lastDest(c), mine = to !== 'direct';
      if (to !== 'private') lines.push('APRS.fi: ' + (track.aprsProblem || (track.aprsSent ? 'sent ' + since(track.aprsSent) : 'waiting for GPS')));
      if (mine && track.sent) lines.push('Private server: sent ' + since(track.sent));
      if (mine && track.waiting) lines.push('Waiting to send: ' + track.waiting);
    }
    $('gpState').textContent = lines.join('\n');
    paintAprsIcon();
  }
  // ---------- APRS messages ----------
  // The list comes from the radio's settings; the PC setup app edits it.
  function fillQuick() {
    const el = $('msQuick'), want = [''].concat((trackConf() || {}).quick || []), was = el.value;
    if (Array.from(el.options).map((o) => o.value).join('\n') !== want.join('\n')) {
      el.innerHTML = ''; want.forEach((q) => el.appendChild(new Option(q || 'Choose', q))); el.value = want.indexOf(was) >= 0 ? was : '';
    }
    $('msQuickBox').hidden = want.length < 2;
  }
  // A phone is kept as SMS@ and its digits, the same as in AprsChat.address.
  function toAddr(v) {
    const s = v.trim().toUpperCase(), m = CALL_TO.test(s) ? null : /^(?:SMS ?@? ?)?\+?([0-9(][0-9 ().-]*)$/.exec(s);
    if (!m) return s;
    const d = m[1].replace(/\D/g, '').replace(/^1(?=\d{10}$)/, '');
    return /^([2-9]\d{9}|\d{11,12})$/.test(d) ? 'SMS@' + d : s;
  }
  const isPhone = (call) => /^SMS@\d{10,12}$/.test(call);
  const CALL_TO = /^(?=.{3,9}$)[A-Z0-9]+(-[A-Z0-9]{1,2})?$/;
  const MARK = { wait: 'waiting', sent: 'sent', ok: 'received', no: 'refused', fail: 'no answer' };
  const mail = () => (N.mail && N.mail()) || null;
  let msSure = false, msSending = null, msTyping = false;
  function paintMsgBar() {
    const el = $('msgBtn'), m = mail(), n = m ? m.unread : 0;
    $('msgRow').hidden = !m;
    el.className = (n ? 'new' : '') + (ringItem() === '+msg' ? ' sel' : '');
    el.querySelector('span').textContent = n ? 'New message' + (n > 1 ? ' (' + n + ')' : '') : 'Message';
  }
  // ---------- APRS contacts ----------
  const contacts = () => (trackConf() || {}).contacts || [];
  const contact = (call) => contacts().find((c) => c.call === call);
  const shown = (call) => isPhone(call) ? call.slice(4).replace(/^(\d{3})(\d{3})(\d{4})$/, '$1-$2-$3') : call;
  const whoIs = (call) => (contact(call) || {}).name || shown(call);
  const fullName = (call) => { const n = whoIs(call); return n === shown(call) ? n : n + ' (' + shown(call) + ')'; };
  const saveContacts = (list) => setTrack({ contacts: list });
  let ctCall = '', ctFrom = '';
  // The dialogs take turns, so the settings page steps aside and comes back as it was.
  function backToMsg() { $('setModal').classList.add('open'); paintMail(); kfReset(); kfShow($('msPick')); }
  function openContacts(focus) {
    const box = $('ctList'); box.innerHTML = '';
    const add = (cls, title, right, go) => {
      const b = document.createElement('button'); b.type = 'button'; b.className = cls;
      [['t', title], ['id', right]].forEach((x) => { const s = document.createElement('span'); s.className = x[0]; s.textContent = x[1]; b.appendChild(s); });
      b.onclick = go; box.appendChild(b); return b;
    };
    add('chrow', '+ New', '', () => { closeContacts(); pickTo(''); kfReset(); kfShow($('msTo')); editField($('msTo')); });
    contacts().forEach((c) => {
      let held = false;
      const hold = () => askDelete(c.call, 'list');
      const b = add('chrow' + (c.call === $('msTo').value ? ' on' : ''), whoIs(c.call), c.name ? shown(c.call) : '', () => { if (held) { held = false; return; } closeContacts(); pickTo(c.call); });
      b._hold = hold;
      bindLongPress(b, () => { held = true; vibrate(25); hold(); });
    });
    $('setModal').classList.remove('open'); $('ctModal').classList.add('open');
    kfReset();
    const at = contacts().findIndex((c) => c.call === (focus || $('msTo').value));
    if (at >= 0) kfShow(box.children[at + 1]);
  }
  function closeContacts() { $('ctModal').classList.remove('open'); backToMsg(); }
  function pickTo(call) { $('msTo').value = call; msTyping = !call; paintMail(); }
  function askDelete(call, from) {
    ctCall = call; ctFrom = from; $('ctQ').textContent = 'Delete ' + fullName(call) + '? Messages stay.';
    $('ctModal').classList.remove('open'); $('setModal').classList.remove('open'); $('ctAsk').classList.add('open');
    kfReset(); kfShow($('ctNo'));   // safe default
  }
  function closeAsk() { $('ctAsk').classList.remove('open'); if (ctFrom === 'list') openContacts(ctCall); else backToMsg(); }
  function paintMailCount() { const n = mail() ? mail().unread : 0; $('msMenu').textContent = 'APRS messages' + (n ? ' (' + n + ')' : ''); }
  function mailRow(title, right, text, cls, go) {
    const b = document.createElement('button'); b.type = 'button'; b.className = 'chrow ' + cls;
    [['span', 't', title], ['span', 'id', right], ['p', '', text]].forEach((x) => { const e = document.createElement(x[0]); e.className = x[1]; e.textContent = x[2]; b.appendChild(e); });
    b.onclick = go;
    return b;
  }
  function openMsg(call) { $('msTo').value = call; $('msText').value = ''; $('msQuick').value = ''; msTyping = !call; showView('msg'); }
  function paintMail() {
    const m = mail();
    if (!m || !/\b(open|warm)\b/.test($('setModal').className)) return;
    if (viewNow === 'msgs') {
      $('msOn').checked = !!(trackConf() || {}).msgs;
      $('msState').textContent = !m.on ? 'Off' : m.up ? 'Connected as ' + m.call : m.problem || 'Connecting';
      const box = $('msList'), seen = {}; box.innerHTML = '';
      m.list.slice().reverse().forEach((x) => {
        if (seen[x.call]) return;
        seen[x.call] = true;
        const n = m.list.filter((y) => y.call === x.call && y.state === 'new').length;
        box.appendChild(mailRow(whoIs(x.call) + (n ? ' (' + n + ')' : ''), since(x.at).replace(' ago', ''), (x.out ? 'You: ' : '') + x.text, n ? 'new' : '', () => openMsg(x.call)));
      });
      if (!m.list.length) empty(box, 'No messages yet.');
    }
    if (viewNow === 'msg') {
      // Cleared only once the message is in the list, so a refused one can be corrected.
      if (msSending && m.list.some((x) => x.out && x.n > msSending.had && x.call === msSending.to)) { msSending = null; $('msText').value = ''; $('msQuick').value = ''; }
      $('msPick').textContent = msTyping ? 'New' : isPhone($('msTo').value) ? whoIs($('msTo').value) : fullName($('msTo').value);
      $('msToBox').hidden = !msTyping;
      $('msSaveRow').hidden = !CALL_TO.test($('msTo').value) && !isPhone($('msTo').value);
      $('msPhone').hidden = !isPhone($('msTo').value);
      $('msText').maxLength = isPhone($('msTo').value) ? 69 - $('msTo').value.length : 67; $('msText').placeholder = 'Up to ' + $('msText').maxLength + ' letters'; $('msSave').checked = !!contact($('msTo').value);
      const call = $('msTo').value, box = $('msThread'), mine = m.list.filter((x) => x.call === call).reverse(); box.innerHTML = '';
      mine.forEach((x) => {
        const bad = x.state === 'fail' || x.state === 'no';
        box.appendChild(mailRow(x.out ? 'You' : whoIs(x.call), (x.out ? MARK[x.state] + ', ' : '') + since(x.at), x.text + (bad ? ' (press to send again)' : ''), (x.out ? 'mine' : '') + (bad ? ' bad' : ''), () => { if (bad) N.askMail({ do: 'again', n: x.n }); }));
      });
      msSure = false; $('msDel').textContent = 'Delete messages'; $('msDel').hidden = !mine.length;
      if (mine.some((x) => x.state === 'new')) N.askMail({ do: 'read', call: call });
    }
  }
  let iconSent = null;
  function paintAprsIcon() {
    const el = $('aprsIcon'), c = trackConf();
    el.hidden = !c;
    if (!c) return;
    const news = mail() ? mail().unread : 0;
    const to = lastDest(c), aprs = to !== 'private', mine = to !== 'direct';
    const sent = Math.max(aprs ? track.aprsSent || 0 : 0, mine ? track.sent || 0 : 0);
    const state = !c.on ? 'off' : !c.gps || (aprs && track.aprsProblem) || (mine && track.problem) ? 'bad' : Date.now() - sent < 45 * 60000 ? 'ok' : 'wait';
    el.classList.remove('off', 'bad', 'ok', 'wait');
    el.classList.add(state);
    el.classList.toggle('mail', news > 0);
    el.querySelector('b').textContent = news ? 'MSG ' + news : c.on && !aprs ? 'GPS' : 'APRS';
    el.setAttribute('aria-label', 'Location sending: ' + { off: 'off', bad: 'problem', ok: 'sent', wait: 'waiting for GPS' }[state]);
    if (iconSent !== null && sent > iconSent && state === 'ok') { el.classList.add('now'); setTimeout(() => el.classList.remove('now'), 900); }
    iconSent = sent;
  }
  setInterval(() => { if ($('view-gps').classList.contains('on')) paintTrack(); }, 5000);

  // With so little memory Android puts unused parts of the app away, and the first press after a rest took over a second. When the
  // screen comes on, and now and then while it is on, the menus are drawn once, too faint to see, so they are back before a press.
  // Never 'msg': showing a conversation marks it as read.
  const WARM = ['msgs', 'nodes', 'menu'];
  let warming = 0;
  function warmUp() {
    if (warming || modalOpen() || onAir() || bt.learning) return;
    const turn = warming = Date.now(), views = WARM.slice();
    const step = () => {
      if (turn !== warming) return;
      if (modalOpen() || onAir() || !views.length) { coolDown(); return; }
      $('setModal').classList.add('warm'); showView(views.shift());
      requestAnimationFrame(() => requestAnimationFrame(step));
    };
    step();
  }
  function coolDown() { warming = 0; $('setModal').classList.remove('warm'); }
  function openSettings(v) { coolDown(); pttUp(); if ($('toast').classList.contains('mail')) $('toast').classList.remove('show'); showView(v || 'menu'); $('setModal').classList.add('open'); paintMail(); kfReset(); }
  function closeSettings() { bt.learning = null; syncPtt(); $('setModal').classList.remove('open'); }
  // Native keys the radio directly for the assigned PTT button(s); paused while learning a new button.
  function syncPtt() {
    if (!N.setPttCodes) return;
    const b = bt.map.ptt;
    N.setPttCodes(b && b.codes ? b.codes : null, !!bt.learning);
  }

  function row(title, sub, buttons) {
    const r = document.createElement('div'); r.className = 'acrow';
    const d = document.createElement('div');
    const b = document.createElement('b'); b.textContent = title;
    const sm = document.createElement('small'); sm.textContent = sub;
    d.appendChild(b); d.appendChild(sm); r.appendChild(d);
    buttons.forEach((spec) => {
      const btn = document.createElement('button'); btn.type = 'button'; btn.textContent = spec[0];
      if (spec[1]) btn.className = spec[1];
      btn.onclick = spec[2]; r.appendChild(btn);
    });
    return r;
  }
  function empty(box, text) { const p = document.createElement('div'); p.className = 'empty'; p.textContent = text; box.appendChild(p); }

  function paintAccts() {
    const box = $('acctList'); box.innerHTML = '';
    const cur = account();
    S.accounts.forEach((a, i) => {
      const live = a === cur && busy();
      const addrs = [a.host ? 'ext ' + a.host + ':' + (a.port || 4569) : '', a.intHost ? 'int ' + a.intHost + ':' + (a.intPort || a.port || 4569) : '']
        .filter(Boolean).join(' \u00b7 ');
      box.appendChild(row(acctLabel(a) + (a === cur ? '  \u25cf' : ''),
        (a.callerId ? a.callerId + ' \u00b7 ' : '') + a.username + ' \u00b7 node ' + a.node + ' \u00b7 ' + addrs
          + (Number(a.rxGain) ? ' \u00b7 vol ' + (a.rxGain > 0 ? '+' : '\u2212') + Math.abs(a.rxGain) : ''),
        [[a === cur ? (live ? 'Active' : 'Use') : 'Use', 'use', () => { if (repeating()) { toast('Repeat mode is on'); return; } S.idx = i; save(K.idx, i); connect(); paintAccts(); }],
         ['Edit', '', () => openCreds(i)]]));
    });
    if (!S.accounts.length) empty(box, 'No accounts yet - add your HamVoIP node.');
    $('acctConn').textContent = busy() ? 'Disconnect' : 'Connect';
    $('acctConn').hidden = !S.accounts.length;
  }

  function paintNodes() {
    const box = $('favList'); box.innerHTML = '';
    chans().forEach((f, i) => box.appendChild(row((i + 1) + '  ' + nodeName(f.id) + (S.links.indexOf(f.id) >= 0 ? '  \u25cf' : ''), 'Node ' + f.id,
      [['Link', 'use', () => { linkNode(f.id); paintNodes(); }],
       ['\u2715', '', () => removeFavorite(f.id)]])));
    if (!chans().length) empty(box, 'No channels yet for this account.');
    const mbox = $('macroList'); mbox.innerHTML = '';
    const macros = load(K.dtmf, []);
    macros.forEach((m, i) => mbox.appendChild(row(m.label || m.code, m.code,
      [['Send', 'use', () => sendDtmf(m.code, m.label)],
       ['\u2715', '', () => { macros.splice(i, 1); save(K.dtmf, macros); paintNodes(); }]])));
    if (!macros.length) empty(mbox, 'No saved codes yet.');
  }

  function paintBt() {
    syncPtt();
    const box = $('btMap'); box.innerHTML = '';
    ACTIONS.forEach((entry) => {
      const a = entry[0], label = entry[1];
      const learning = bt.learning === a;
      box.appendChild(row(label, learning ? 'Press that button now\u2026' : (bt.map[a] ? bt.map[a].label : 'not set'),
        [[learning ? 'Cancel' : 'Assign', learning ? 'use' : '', () => { bt.learning = learning ? null : a; paintBt(); }],
         ['\u2715', '', () => assign(a, null)]]));
    });
  }

  // ---------- account editor ----------
  function openCreds(i) {
    S.editIdx = i;
    const a = i >= 0 ? S.accounts[i] : {};
    $('cfName').value = a.name || '';
    $('cfHost').value = a.host || '';
    $('cfPort').value = a.port || '';
    $('cfIntHost').value = a.intHost || '';
    $('cfIntPort').value = a.intPort || '';
    $('cfNode').value = a.node || '';
    $('cfCall').value = a.callerId || '';
    $('cfUser').value = a.username || '';
    $('cfPass').value = '';
    $('cfPass').placeholder = i >= 0 ? 'leave blank to keep current' : '';
    $('cfPtt').value = a.pttMode || 'key';
    $('cfVol').value = String(a.rxGain || 0);
    $('cfDelete').hidden = i < 0;
    closeSettings();
    $('credModal').classList.add('open');
    kfReset();
  }
  function closeCreds() { $('cfPass').value = ''; $('credModal').classList.remove('open'); }
  function saveCreds(e) {
    e.preventDefault();
    const prev = S.editIdx >= 0 ? S.accounts[S.editIdx] : {};
    const host = $('cfHost').value.trim();
    const port = $('cfPort').value.trim() || '4569';
    const intHost = $('cfIntHost').value.trim();
    const intPort = $('cfIntPort').value.trim() || port;
    const node = $('cfNode').value.trim();
    const username = $('cfUser').value.trim();
    const password = $('cfPass').value || prev.password || '';
    const portOk = (p) => /^\d{1,5}$/.test(p) && Number(p) >= 1 && Number(p) <= 65535;
    if (!host && !intHost) { toast('Enter an external or internal IP address / hostname'); return; }
    if (host && !HOST_RE.test(host)) { toast('Enter a valid external IP address or hostname'); return; }
    if (intHost && !HOST_RE.test(intHost)) { toast('Enter a valid internal IP address or hostname'); return; }
    if (!portOk(port) || !portOk(intPort)) { toast('Port must be 1-65535'); return; }
    if (!CALLED_RE.test(node)) { toast('Enter the node number'); return; }
    if (!username) { toast('Enter the IAX username'); return; }
    if (!password) { toast('Enter the IAX password'); return; }
    const acct = { name: $('cfName').value.trim(), host: host, port: Number(port), intHost: intHost, intPort: intHost ? Number(intPort) : '',
      node: node, username: username, password: password, channels: Array.isArray(prev.channels) ? prev.channels : [],
      callerId: $('cfCall').value.trim().toUpperCase(), pttMode: $('cfPtt').value === 'dtmf' ? 'dtmf' : 'key',
      rxGain: Math.max(-2, Math.min(2, Number($('cfVol').value) || 0)) };
    if (S.editIdx >= 0) S.accounts[S.editIdx] = acct; else S.accounts.push(acct);
    S.idx = S.editIdx >= 0 ? S.editIdx : S.accounts.length - 1;
    save(K.acct, S.accounts); save(K.idx, S.idx);
    closeCreds();
    toast('Saved - connecting to ' + (host || intHost));
    connect();
    paint();
  }
  function deleteCreds() {
    const i = S.editIdx;
    if (i < 0) return;
    if (!confirm('Delete account ' + acctLabel(S.accounts[i]) + '?')) return;
    const wasCurrent = account() === S.accounts[i];
    S.accounts.splice(i, 1);
    if (S.idx >= S.accounts.length) S.idx = 0;
    save(K.acct, S.accounts); save(K.idx, S.idx);
    if (wasCurrent) disconnect();
    if (U.rep.acct >= i) { if (U.rep.acct === i) { setRepeat(false); U.rep.node = ''; } U.rep.acct = Math.max(0, U.rep.acct - 1); saveU(); }
    closeCreds(); openSettings('acct'); paint();
  }

  // ---------- wiring ----------
  $('gear').onclick = () => { selItem('+gear'); paint(); openSettings(); };
  $('acctBtn').onclick = () => {
    selItem('+acct');
    if (S.accounts.length || hasUhf) cycleAccount(1); else openSettings('acct');
    paint();
  };
  Array.prototype.forEach.call(document.querySelectorAll('#setForm [data-view]'), (el) => { el.onclick = () => showView(el.dataset.view); });
  $('advBtn').onclick = () => { closeSettings(); N.openAdvanced(); };
  $('pttTap').onchange = () => { if (N.setPttTap) N.setPttTap($('pttTap').checked); };
  $('micGain').onchange = () => {
    const db = Number($('micGain').value) || 0;
    if (N.setMicGain) N.setMicGain(db);
    toast('Mic gain ' + (db ? '+' + db : '0') + ' dB');
  };
  $('micSrc').onchange = () => {
    if (N.setMicSource) N.setMicSource($('micSrc').value);
    toast('Mic source: ' + $('micSrc').options[$('micSrc').selectedIndex].text);
  };
  $('btAdv').onclick = () => { closeSettings(); N.openAdvanced(); };
  $('setBack').onclick = () => showView({ rfdmr: 'rf', rfpwr: 'rf', rfrep: 'rf', aprs: 'gps', beacon: 'gps', gpsrv: 'gps', msg: 'msgs' }[viewNow] || 'menu');
  $('gpsMenu').hidden = !trackConf();
  $('msMenu').hidden = !mail();
  fillQuick();
  $('msOn').onchange = () => setTrack({ msgs: $('msOn').checked });
  $('msNew').onclick = () => openMsg('');
  $('msTo').onchange = () => { $('msTo').value = toAddr($('msTo').value); paintMail(); };
  $('msPick').onclick = () => openContacts();
  $('ctBack').onclick = closeContacts;
  $('ctModal').addEventListener('click', (e) => { if (e.target === $('ctModal')) closeContacts(); });
  $('ctForm').addEventListener('submit', (e) => e.preventDefault()); $('ctAskForm').addEventListener('submit', (e) => e.preventDefault());
  $('ctNo').onclick = closeAsk;
  $('ctYes').onclick = () => { saveContacts(contacts().filter((c) => c.call !== ctCall)); closeAsk(); };
  $('msSave').onchange = () => {
    const call = $('msTo').value;
    if ($('msSave').checked) { saveContacts(contacts().concat([{ call: call, name: '' }])); toast('Saved ' + call); }
    else { $('msSave').checked = true; askDelete(call, 'msg'); }
  };
  shapeKey($('msgBtn'), 234, 31, 1, true);
  $('msgBtn').onclick = () => { selItem('+msg'); paint(); openSettings('msgs'); };
  $('msQuick').onchange = () => { if ($('msQuick').value) $('msText').value = $('msQuick').value; };
  $('msSend').onclick = () => {
    const to = toAddr($('msTo').value), text = $('msText').value.trim(), had = mail().list.length ? mail().list[mail().list.length - 1].n : 0;
    msSending = { to: to, had: had };
    N.askMail({ do: 'send', call: to, text: text });
  };
  $('msDel').onclick = () => {
    if (!msSure) { msSure = true; $('msDel').textContent = 'Press again to delete'; return; }
    N.askMail({ do: 'delete', call: $('msTo').value }); showView('msgs');
  };
  $('aprsIcon').onclick = () => { if (mail() && mail().unread) openSettings('msgs'); };
  const setTrack = (c) => { if (N.setTrack) N.setTrack(c); };
  $('gpMain').onchange = () => { if (N.setGps) N.setGps($('gpMain').checked); };
  $('gpOn').onchange = () => {
    const c = trackConf() || {};
    const why = $('gpOn').checked && destProblem(c, lastDest(c));
    if (why) { $('gpOn').checked = false; toast(why); return; }
    setTrack({ on: $('gpOn').checked });
  };
  Object.keys(TRACK).forEach((id) => {
    const el = $(id), key = TRACK[id][0], number = typeof TRACK[id][1] === 'number';
    el.onchange = () => {
      const c = {};
      c[key] = el.type === 'checkbox' ? el.checked : number ? Number(el.value) : el.value.trim();
      paintBeaconKind(); setTrack(c);
    };
  });
  $('apOn').onchange = () => {
    const c = trackConf() || {}, to = $('apOn').value, why = to !== 'off' && destProblem(c, to);
    if (why) { $('apOn').value = c.on ? lastDest(c) : 'off'; toast(why); }
    else setTrack(to === 'off' ? { on: false } : { on: true, aprs: to === 'private' ? 'off' : 'direct', srv: to !== 'direct' });
    paintBeaconKind();
  };
  $('apPass').onchange = () => { const v = $('apPass').value.trim(); if (v) setTrack({ pass: v }); };
  $('gpNow').onclick = () => { if (N.beaconNow) N.beaconNow(); };
  $('gpUrl').onchange = () => setTrack({ url: $('gpUrl').value });
  $('gpKey').onchange = () => { if ($('gpKey').value) setTrack({ key: $('gpKey').value }); };
  $('rfMenu').hidden = !hasUhf;
  $('rfChans').onclick = () => { rfZoneIdx = zoneAt(); openRfChannels('set'); };
  $('rfMode').onclick = () => { closeSettings(); if (U.mode) leaveUhf(); else { enterUhf(); toast('UHF mode'); } };
  $('rfPower').onchange = () => { U.power = $('rfPower').value; saveU(); if (U.mode) sendUhf(); paint(); };
  $('rfLimit').onchange = () => { U.limit = Number($('rfLimit').value); saveU(); if (U.mode) sendUhf(); };
  $('rfSave').onchange = () => { U.save = $('rfSave').checked; saveU(); if (U.mode) sendUhf(); };
  $('rpOn').onchange = () => { setRepeat($('rpOn').checked); $('rpOn').checked = U.rep.on; };
  $('rpZone').onchange = () => changeRep('zone', $('rpZone'), true);
  $('rpChan').onchange = () => changeRep('chan', $('rpChan'), true);
  $('rpAcct').onchange = () => changeRep('acct', $('rpAcct'), true);
  $('rpNode').onchange = () => changeRep('node', $('rpNode'), false);
  // Takes effect at once, also in the middle of a relay.
  $('rpGain').onchange = () => { U.rep.gain = Number($('rpGain').value); saveU(); if (U.mode) sendUhfConfig(); };
  $('rpMon').onchange = () => { U.rep.mon = $('rpMon').checked; saveU(); if (U.mode) sendUhf(); };
  $('rfZone').onchange = () => { rfZoneIdx = Number($('rfZone').value); paintRfChannels(); };
  $('rfZoneName').onchange = () => { zoneList[rfZoneIdx].name = $('rfZoneName').value.trim().slice(0, 12) || 'Zone ' + (rfZoneIdx + 1); saveZones(); paintRfChannels(); };
  $('rfAdd').onclick = () => openRfEdit(-1);
  $('rfBack').onclick = closeRfChannels;
  $('rfForm').addEventListener('submit', (e) => e.preventDefault());
  $('rfModal').addEventListener('click', (e) => { if (e.target === $('rfModal')) closeRfChannels(); });
  $('rfEdForm').addEventListener('submit', saveRfEdit);
  $('rfEdModal').addEventListener('click', (e) => { if (e.target === $('rfEdModal')) closeRfEdit(rfEdit); });
  $('reKind').onchange = paintKind; $('reCall').onchange = paintKind;
  $('dcAdd').onclick = () => {
    const id = RF.dmrId($('dcId').value), name = $('dcName').value.trim();
    if (!name || !id) { toast('Enter a name and a DMR ID'); return; }
    people = RF.contacts([{ id: id, name: name }].concat(people)).sort((a, b) => a.name.localeCompare(b.name));
    savePeople(); $('dcName').value = ''; $('dcId').value = ''; paintPeople(); paint(); toast('Saved ' + name);
  };
  $('rfDmrId').onchange = () => {
    const v = $('rfDmrId').value.trim(), id = RF.dmrId(v);
    if (v && !id) { toast('That is not a DMR ID'); paintRf(); return; }
    U.dmrId = id; saveU(); if (U.mode) sendUhf(); toast(id ? 'DMR ID ' + id : 'DMR ID cleared');
  };
  $('reCancel').onclick = () => closeRfEdit(rfEdit);
  $('reDelete').onclick = deleteRf;
  $('reRxType').onchange = $('reTxType').onchange = paintToneInputs;
  $('setClose').onclick = closeSettings;
  $('setForm').addEventListener('submit', (e) => e.preventDefault());
  $('setModal').addEventListener('click', (e) => { if (e.target === $('setModal')) closeSettings(); });

  $('acctAdd').onclick = () => openCreds(-1);
  $('acctConn').onclick = () => { if (busy()) disconnect(); else connect(); setTimeout(paintAccts, 300); };
  $('credForm').addEventListener('submit', saveCreds);
  $('cfCancel').onclick = () => { closeCreds(); openSettings('acct'); };
  $('cfDelete').onclick = deleteCreds;
  $('credModal').addEventListener('click', (e) => { if (e.target === $('credModal')) closeCreds(); });

  $('nodeLink').onclick = () => { linkNode($('nodeIn').value); paintNodes(); };
  $('nodeUnlink').onclick = () => { unlinkNode($('nodeIn').value); paintNodes(); };
  $('nodeFav').onclick = () => addFavorite(($('nodeIn').value || S.links[0] || '').trim());
  $('nodeAll').onclick = () => { if (confirm('Unlink every node from your HamVoIP node (*76)?')) { unlinkAll(); paintNodes(); } };
  $('dtmfSend').onclick = () => {
    const code = $('dtmfIn').value.trim().toUpperCase();
    if (!DTMF_RE.test(code)) { toast('DTMF: 0-9 * # A-D, up to 32'); return; }
    if (sendDtmf(code)) $('dtmfIn').value = '';
  };
  $('mcAdd').onclick = () => {
    const code = $('mcCode').value.trim().toUpperCase();
    if (!DTMF_RE.test(code)) { toast('DTMF: 0-9 * # A-D, up to 32'); return; }
    const macros = load(K.dtmf, []);
    macros.push({ label: $('mcLabel').value.trim().slice(0, 30), code: code });
    save(K.dtmf, macros);
    $('mcLabel').value = ''; $('mcCode').value = '';
    paintNodes();
  };

  $('btClear').onclick = () => { if (confirm('Clear all button assignments?')) { bt.map = {}; save(K.map, bt.map); paintBt(); } };
  $('btAudio').onchange = () => N.setBtAudio($('btAudio').checked);

  $('fpOn').onchange = () => { fp.on = $('fpOn').checked; save(K.fp, fp); applyFp(); };
  $('fpSize').onchange = () => { fp.size = $('fpSize').value; save(K.fp, fp); applyFp(); };

  document.addEventListener('visibilitychange', () => { if (document.hidden) pttUp(); });

  // ---------- start ----------
  const freshInstall = localStorage.getItem(K.acct) === null;
  // Starter nodes, added once. Before channels moved onto accounts, saved nodes were one shared list.
  const legacyFavs = load(K.fav, []).map((f) => (typeof f === 'string' ? { id: f, name: '' } : f)).filter((f) => f && NODE_RE.test(f.id));
  if (Number(load('olht.nodeSeed', 0)) < 1) {
    [{ id: '27339', name: 'East Coast Ref' }, { id: '2439', name: '' }].forEach((f) => { if (!legacyFavs.some((x) => x.id === f.id)) legacyFavs.push(f); });
    save(K.fav, legacyFavs); save('olht.nodeSeed', 1);
  }
  // Accounts saved before per-account channels start with a copy of that shared list.
  if (S.accounts.some((a) => !Array.isArray(a.channels))) {
    S.accounts.forEach((a) => { if (!Array.isArray(a.channels)) a.channels = legacyFavs.map((f) => ({ id: f.id, name: f.name || '' })); });
    saveAccts();
  }
  const gmrsChannels = [
    { id: '101000', name: 'National' }, { id: '102000', name: 'National2' },
    { id: '151000', name: 'California' }, { id: '190000', name: 'Florida' },
    { id: '201000', name: 'Kentucky' }, { id: '221000', name: 'Idaho' },
    { id: '251000', name: 'Iowa' }, { id: '261000', name: 'Kansas' },
    { id: '281000', name: 'Louisiana' }, { id: '291000', name: 'Maine' },
    { id: '500000', name: 'NJersey' }, { id: '521000', name: 'New York' },
    { id: '531000', name: 'NCarolina' }, { id: '581000', name: 'Pennsyl' },
    { id: '631000', name: 'Texas' },
  ];
  const allstarChannels = [
    { id: '2039', name: 'SCR Austin' }, { id: '2439', name: 'SCR Houston' },
    { id: '2239', name: 'SCR Dallas' }, { id: '28528', name: 'Crossroads TX' },
    { id: '43136', name: 'HR 2.0' }, { id: '679210', name: 'Harris Aux' },
    { id: '49580', name: 'NWH - CYPR' }, { id: '529292', name: 'Tri-County SA' },
    { id: '27339', name: 'ECR Hub 1' }, { id: '45192', name: 'ECR Hub 2' },
    { id: '45225', name: 'ECR West' }, { id: '2560', name: 'WIN System' },
    { id: '2135', name: 'WAN System' }, { id: '2210', name: 'Kansas Super' },
    { id: '503680', name: 'US West Ref' }, { id: '503681', name: 'US Cent Ref' },
    { id: '503682', name: 'US East Ref' }, { id: '2248', name: 'Canada Hub' },
    { id: '2166', name: 'FreeSTAR USA' }, { id: '2002', name: 'ASL Parrot' },
  ];
  if (freshInstall) {
    const starter = (name, channels) => ({
      name, host: '', port: 4569, intHost: '', intPort: '', node: '',
      username: 'myphone-iax-rpt', password: 'password', callerId: '', pttMode: 'key', rxGain: 0,
      channels: channels.map((channel) => ({ ...channel })),
    });
    S.accounts = [starter('ALLSTAR', allstarChannels), starter('GMRSHUB', gmrsChannels), starter('FREEDOM NATION', [])];
    S.idx = 0;
    saveAccts(); save(K.idx, 0); save(K.auto, false);
  }
  $('conn').onclick = () => { selItem('+conn'); if (U.mode) stepZone(1); else toggleConnect(); paint(); };
  $('chPrev').onclick = () => { selItem('+line'); (U.mode ? stepUhf : stepChannel)(-1); };
  $('chNext').onclick = () => { selItem('+line'); (U.mode ? stepUhf : stepChannel)(1); };
  $('chanBtn').onclick = () => { selItem('+chan'); paint(); if (U.mode) showRfChannels(); else openChannels(); };
  $('chanBack').onclick = closeChannels;
  $('chanAdd').onclick = () => openChanEdit(-1, '', 'chan');
  $('chanForm').addEventListener('submit', (e) => e.preventDefault());
  $('chanModal').addEventListener('click', (e) => { if (e.target === $('chanModal')) closeChannels(); });
  $('cmEdit').onclick = () => openChanEdit(menuIdx, '', 'chan');
  $('cmDel').onclick = askDeleteChannel;
  $('cmCancel').onclick = closeChanMenu;
  $('cmYes').onclick = deleteChannel;
  $('cmNo').onclick = closeChanMenu;
  $('chanMenuForm').addEventListener('submit', (e) => e.preventDefault());
  $('chanMenu').addEventListener('click', (e) => { if (e.target === $('chanMenu')) closeChanMenu(); });
  $('chEdCancel').onclick = () => closeChanEdit();
  $('chEdForm').addEventListener('submit', saveChanEdit);
  $('chEdModal').addEventListener('click', (e) => { if (e.target === $('chEdModal')) closeChanEdit(); });
  try { S.radio = JSON.parse(N.radioState()) || S.radio; } catch (e) { /* idle */ }
  syncPtt();
  paint(); sizeScope();
  paintAprsIcon(); if (N.askTrack) N.askTrack();
  setInterval(() => { paintAprsIcon(); paintMail(); }, 60000);
  // The name must be measured in the display font, which can finish loading after document.fonts.ready first resolves.
  const refit = () => { fitName(); sizeScope(); };
  if (document.fonts) { document.fonts.addEventListener('loadingdone', refit); document.fonts.load('italic 900 20px OmniLinkDisplay').then(refit, refit); }
  if (hasUhf && N.uhfSeed && N.uhfSeed()) { if (load(K.zones, null) == null || RF.merge(zoneList, N.uhfSeed())) saveZones(); N.uhfSeedDone(); }
  if (N.dmrSeed && N.dmrSeed()) { savePeople(); N.uhfSeedDone(); }
  if (U.mode) { enterUhf(); return; }
  if (!S.accounts.length) setTimeout(() => openSettings('acct'), 400);
  else if (load(K.auto, false) && !busy()) connect();
})();
