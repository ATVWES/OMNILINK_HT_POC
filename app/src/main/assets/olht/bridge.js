// GeckoView replacement for the WebView window.AndroidHT bridge: async native messaging behind the same API.
(function () {
  'use strict';
  const st = { state: '{"state":"idle"}', bt: false, version: '', micGain: 0, micSource: 'auto', pttTap: false };
  const port = browser.runtime.connectNative('olht');
  const send = (m) => { try { port.postMessage(m); } catch (e) { /* port closed */ } };
  const ht = () => window.HT;

  // Calls return '' immediately; native errors arrive later as an 'error' message.
  window.AndroidHT = {
    radioConnect: (json) => { send({ t: 'connect', json: String(json) }); return ''; },
    radioDisconnect: () => send({ t: 'disconnect' }),
    radioPtt: (on) => { send({ t: 'ptt', on: !!on }); return ''; },
    askKeyed: (node) => send({ t: 'askKeyed', node: String(node) }),
    radioDtmf: (digits) => { send({ t: 'dtmf', digits: String(digits) }); return ''; },
    radioState: () => st.state,
    describeNode: () => '',
    isBtAudio: () => st.bt,
    setBtAudio: (on) => { st.bt = !!on; send({ t: 'btAudio', on: !!on }); },
    openAdvanced: () => send({ t: 'advanced' }),
    releaseAll: () => send({ t: 'releaseAll' }),
    getVersion: () => st.version,
    getMicGain: () => st.micGain,
    getPttTap: () => st.pttTap,
    setPttTap: (on) => { st.pttTap = !!on; send({ t: 'pttTap', on: st.pttTap }); },
    setMicGain: (db) => { st.micGain = Number(db) || 0; send({ t: 'micGain', db: st.micGain }); },
    getMicSource: () => st.micSource,
    setMicSource: (src) => { st.micSource = String(src); send({ t: 'micSource', src: st.micSource }); },
    hasUhf: () => st.uhf,
    hasDmr: () => st.dmr,
    uhfSeed: () => st.uhfZones,
    dmrSeed: () => st.dmrContacts,
    uhfSeedDone: () => send({ t: 'uhfSeedDone' }),
    uhfOn: (on) => send({ t: 'uhfOn', on: !!on }),
    uhfChannel: (ch) => send({ t: 'uhfChannel', ch: ch || null }),
    uhfConfig: (c) => send(Object.assign({ t: 'uhfConfig' }, c)),
    uhfRelay: (on) => send({ t: 'uhfRelay', on: !!on }),
    trackConfig: () => st.track,
    setTrack: (c) => send(Object.assign({ t: 'trackConfig' }, c)),
    setGps: (on) => send({ t: 'gpsPower', on: !!on }),
    mail: () => st.mail,
    askMail: (m) => send(Object.assign({ t: 'mail' }, m)),
    beaconNow: () => send({ t: 'beacon' }),
    askTrack: () => send({ t: 'trackState' }),
    editText: (field) => send({ t: 'edit', field: field }),
    setPttCodes: (codes, learning) => send({ t: 'pttCodes', codes: codes || null, learning: !!learning }),
    pcDone: (id, error, data, reload) => send({ t: 'pcDone', id: id, error: error, data: data, reload: !!reload }),
    reportChannelImport: (status, count) => send({ t: 'channelImportStatus', status: status, count: count }),
    reportAllstarImport: (status, count) => send({ t: 'allstarImportStatus', status: status, count: count }),
  };

  // The page's own script may still be loading when the request arrives.
  function toPc(m) { const h = ht(); if (h && h.pc) h.pc(m); else setTimeout(() => toPc(m), 200); }

  let started = false;
  function start(m) {
    st.state = m.state || st.state; st.bt = !!m.bt; st.version = m.version || ''; st.micGain = Number(m.micGain) || 0; st.pttTap = !!m.pttTap; st.micSource = m.micSource || 'auto';
    st.uhf = !!m.uhf; st.dmr = !!m.dmr; st.uhfZones = m.uhfZones || null; st.dmrContacts = m.dmrContacts || null; st.track = m.track || null; st.mail = m.mail || null;
    if (started) return;
    started = true;
    // Seed the account configured natively so the page's placeholder preset is never used.
    if (m.seed && localStorage.getItem('olht.accounts') === null) {
      localStorage.setItem('olht.accounts', JSON.stringify([m.seed]));
      localStorage.setItem('olht.account', '0');
      localStorage.setItem('olht.auto', 'true');
      localStorage.setItem('olht.presetVer', '2');
    }
    // Extra accounts pushed once by native; skip any already present (same node + user).
    if (Array.isArray(m.merge) && m.merge.length) {
      let list = [];
      try { list = JSON.parse(localStorage.getItem('olht.accounts')) || []; } catch (e) { list = []; }
      m.merge.forEach((a) => {
        if (!list.some((x) => String(x.node) === String(a.node) && x.username === a.username)) list.push(a);
      });
      localStorage.setItem('olht.accounts', JSON.stringify(list));
      send({ t: 'mergeDone' });
    }
    const s = document.createElement('script');
    s.src = 'app.js';
    document.body.appendChild(s);
  }

  port.onMessage.addListener((m) => {
    const h = ht();
    switch (m && m.t) {
      case 'init': start(m); break;
      case 'state': st.state = JSON.stringify(m.s); if (h) h.onState(m.s); break;
      case 'uhf': if (h) h.onUhf(m.s); break;
      case 'track': if (h) h.onTrack(m.s); break;
      case 'trackConfig': st.track = m.c; if (h) h.onTrackConfig(); break;
      case 'mail': st.mail = m.s; if (h) h.onMail(); break;
      case 'mailNew': if (h) h.onNewMail(m.call, m.text); break;
      case 'wake': if (h) h.warmUp(); break;
      case 'level': if (h) h.onLevel(m.rx, m.tx); break;
      case 'pc': toPc(m.m); break;
      case 'text': if (h) h.onText(m.text); break;
      case 'button': if (h) h.onButton(m.state, m.code, m.key); break;
      case 'openSettings': if (h) h.openSettings(); break;
      case 'back': send({ t: 'backResult', handled: !!(h && h.back()) }); break;
      case 'error': if (h) h.toast(m.msg); break;
      case 'editResult': {
        const el = document.getElementById(m.id);
        if (!el) break;
        el.value = String(m.value);
        el.dispatchEvent(new Event('input', { bubbles: true }));
        el.dispatchEvent(new Event('change', { bubbles: true }));
        break;
      }
    }
  });
  port.onDisconnect.addListener(() => {
    const el = document.getElementById('statusText');
    if (el) el.textContent = 'Native bridge disconnected';
  });
  setTimeout(() => {
    if (started) return;
    const el = document.getElementById('statusText');
    if (el) el.textContent = 'Native bridge unavailable';
  }, 5000);
})();
