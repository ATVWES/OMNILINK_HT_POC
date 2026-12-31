// UHF channel plan: 6 zones of up to 32 channels, with the same fields and limits the radio's UHF module uses.
// The module only ever holds the one channel in use, so the whole list lives in the app.
(function (root) {
  'use strict';
  const ZONES = 6, MAX_CH = 32, MIN = 400, MAX = 470;
  const CTCSS = ('63.0 67.0 69.3 71.9 74.4 77.0 79.7 82.5 85.4 88.5 91.5 94.8 97.4 100 103.5 107.2 110.9 114.8 118.8 123 127.3 131.8 136.5 141.3 ' +
    '146.2 151.4 156.7 159.8 162.2 165.5 167.9 171.3 173.8 177.3 179.9 183.5 186.2 189.9 192.8 196.6 199.5 203.5 206.5 210.7 218.1 225.7 229.1 233.6 241.8 250.3 254.1').split(' ');
  const DCS = ('017 023 025 026 031 032 036 043 047 050 051 053 054 065 071 072 073 074 114 115 116 122 125 131 132 134 143 145 152 155 156 162 165 172 174 ' +
    '205 212 223 225 226 243 244 245 246 251 252 255 261 263 265 266 271 274 306 311 315 325 331 332 343 346 351 356 364 365 371 411 412 413 423 431 432 445 446 ' +
    '452 454 455 462 464 465 466 503 506 516 523 526 532 546 565 606 612 624 627 631 632 646 654 662 664 703 712 723 731 732 734 743 754').split(' ');

  // '462.5875' or '462' to the module's five decimals; '' when it is not a frequency in range.
  function freq(v) {
    const m = /^(\d{3})(?:\.(\d{1,5}))?$/.exec(String(v == null ? '' : v).trim());
    if (!m) return '';
    const f = m[1] + '.' + ((m[2] || '') + '00000').slice(0, 5);
    return Number(f) >= MIN && Number(f) <= MAX ? f : '';
  }
  // For the screen: at least three decimals, no needless zeros.
  const show = (f) => String(f || '').replace(/0{1,2}$/, '');

  // Tone as stored: '' none, '141.3' CTCSS, 'D132N' / 'D132I' DCS. Returns null when the module has no such tone.
  function tone(type, value) {
    if (type === 'none') return '';
    const v = String(value == null ? '' : value).trim();
    if (type === 'ctcss') return CTCSS.find((c) => /^\d+(\.\d*)?$/.test(v) && Number(c) === Number(v)) || null;
    const d = /^\d{1,3}$/.test(v) ? ('00' + v).slice(-3) : '';
    return DCS.indexOf(d) >= 0 ? 'D' + d + (type === 'dcsi' ? 'I' : 'N') : null;
  }
  function toneParts(t) {
    const m = /^D(\d{3})([NI])$/.exec(t || '');
    return m ? { type: m[2] === 'I' ? 'dcsi' : 'dcsn', value: m[1] } : { type: t ? 'ctcss' : 'none', value: t || '' };
  }
  const toneOk = (t) => { const p = toneParts(t); return tone(p.type, p.value) === t; };

  function channel(c) {
    if (!c || typeof c !== 'object') return null;
    const rx = freq(c.rx), tx = freq(c.tx), sq = Number(c.sq);
    if (!rx || !tx || !toneOk(c.rxTone || '') || !toneOk(c.txTone || '')) return null;
    return { name: String(c.name || '').trim().slice(0, 16), rx: rx, tx: tx, rxTone: c.rxTone || '', txTone: c.txTone || '',
      wide: c.wide !== false, sq: sq >= 0 && sq <= 9 ? Math.floor(sq) : 2, high: !!c.high };
  }
  // Always returns six zones; anything unusable in stored data is left out.
  function zones(list) {
    const out = [];
    for (let i = 0; i < ZONES; i++) {
      const z = (Array.isArray(list) && list[i]) || {};
      out.push({ name: String(z.name || '').trim().slice(0, 12) || 'Zone ' + (i + 1),
        channels: (Array.isArray(z.channels) ? z.channels : []).map(channel).filter(Boolean).slice(0, MAX_CH) });
    }
    return out;
  }
  // What goes to the module, after the power setting: 'chan' (each channel's own), 'low' or 'high'.
  const wire = (c, power) => ({ wide: c.wide, rx: c.rx, tx: c.tx, rxTone: c.rxTone, txTone: c.txTone, sq: c.sq,
    high: power === 'low' ? false : power === 'high' ? true : c.high });

  root.OLRF = { ZONES: ZONES, MAX_CH: MAX_CH, MIN: MIN, MAX: MAX, freq: freq, show: show, tone: tone, toneParts: toneParts, channel: channel, zones: zones, wire: wire };
})(typeof window !== 'undefined' ? window : globalThis);
