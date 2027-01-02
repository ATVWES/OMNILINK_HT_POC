const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

const src = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/olht/app.js'), 'utf8');
const cut = (a, b) => { const i = src.indexOf(a), j = src.indexOf(b, i); assert(i >= 0 && j > i, a); return src.slice(i, j); };
const code = cut('  function sendDtmf(code)', '  // ---------- main screen navigation') + cut('  function pickChannel(i)', '  let menuIdx') +
  cut('    onText(t) {', '    // The PC setup app reads the settings').replace('onText(t)', 'function onText(t)').replace(/\},\s*$/, '}');

function radio(state, links, stored) {
  const sent = [], store = { links: stored || links };
  const list = [{ id: '27339', name: 'A' }, { id: '2439', name: 'B' }, { id: '55553', name: 'C' }];
  const c = { S: { links, radio: { state }, pendingLink: '', users: 0, linkAt: 0, switchUntil: 0 }, K: { links: 'links' }, NODE_RE: /^\d{3,7}$/,
    N: { radioDtmf: (d) => { sent.push(d); return ''; } }, load: (k, d) => store[k] || d, saveLinks: () => { store.links = c.S.links; },
    connected: () => state === 'connected', busy: () => state !== 'idle', connect: () => sent.push('CONNECT'), account: () => ({ node: '1' }),
    chans: () => list, paint() {}, toast() {}, closeChannels() {}, clearTimeout() {}, tuneTimer: 0, Date };
  vm.createContext(c); vm.runInContext(code, c);
  return { c, sent };
}
const same = (a, b) => assert.deepEqual(Array.from(a), b);

let r = radio('connected', ['27339']); r.c.pickChannel(1); same(r.sent, ['*127339', '*32439']); same(r.c.S.links, ['2439']);
r = radio('connected', ['27339']); r.c.pickChannel(0); same(r.sent, ['*327339']);                    // shown as linked: reconnect, not unlink
r = radio('connected', [], ['27339']); r.c.pickChannel(2); same(r.sent, ['*127339', '*355553']);      // link left from before a restart
r = radio('idle', []); r.c.pickChannel(1); same(r.sent, ['CONNECT']); assert.equal(r.c.S.pendingLink, '2439');
r = radio('connected', ['27339']); r.c.onText('L \0'); same(r.c.S.links, []);                         // node reports no links
r = radio('connected', ['27339']); r.c.S.linkAt = Date.now(); r.c.onText('L \0'); same(r.c.S.links, ['27339']);
r = radio('connected', ['27339']); r.c.onText('L T27339,R2000'); same(r.c.S.links, ['27339']); assert.equal(r.c.S.users, 2);
console.log('Channel switch tests passed.');
