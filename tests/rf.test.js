// UHF channel plan rules (rf.js): only values the radio's module accepts get through.
const assert = require('assert');
require('../app/src/main/assets/olht/rf.js');
const R = globalThis.OLRF;

assert.strictEqual(R.freq('462.5875'), '462.58750');
assert.strictEqual(R.freq('470'), '470.00000');
['399.99999', '470.00001', '46.25', '462.123456', '', null, 'abc', '462.'].forEach((v) => assert.strictEqual(R.freq(v), '', String(v)));
assert.strictEqual(R.show('462.58750'), '462.5875');
assert.strictEqual(R.show('462.55000'), '462.550');
assert.strictEqual(R.show('470.00000'), '470.000');

assert.strictEqual(R.tone('none', '9'), '');
assert.strictEqual(R.tone('ctcss', '141.3'), '141.3');
assert.strictEqual(R.tone('ctcss', '100.0'), '100');
assert.strictEqual(R.tone('ctcss', '141.4'), null);
assert.strictEqual(R.tone('dcsn', '132'), 'D132N');
assert.strictEqual(R.tone('dcsi', '23'), 'D023I');
assert.strictEqual(R.tone('dcsn', '999'), null);
['', '225.7', 'D132N', 'D023I'].forEach((t) => { const p = R.toneParts(t); assert.strictEqual(R.tone(p.type, p.value), t); });

const good = { name: 'GMRS 2', rx: '462.5875', tx: '462.5875', sq: 2, high: true };
assert.deepStrictEqual(R.channel(good), { name: 'GMRS 2', rx: '462.58750', tx: '462.58750', rxTone: '', txTone: '', wide: true, sq: 2, high: true });
assert.strictEqual(R.channel(Object.assign({}, good, { txTone: '141.4' })), null);
assert.strictEqual(R.channel(Object.assign({}, good, { rx: '150.000' })), null);

const z = R.zones([{ name: 'GMRS', channels: Array(40).fill(good).concat([{ rx: 'x' }]) }]);
assert.strictEqual(z.length, 6);
assert.strictEqual(z[0].channels.length, 32);
assert.deepStrictEqual(z[5], { name: 'Zone 6', channels: [] });
assert.strictEqual(R.zones(null).length, 6);

assert.strictEqual(R.wire(z[0].channels[0], 'low').high, false);
assert.strictEqual(R.wire(z[0].channels[0], 'chan').high, true);
// DMR channels
const D = { name: 'DMR TEST', rx: '433.5', tx: '433.5', dmr: { cc: 4, slot: 1, call: 'group', to: 99, groups: ['3100', 99, 3100] } };
const dc = R.channel(D);
assert.deepStrictEqual(dc.dmr, { cc: 4, slot: 1, call: 'group', to: 99, groups: [3100] });
assert.deepStrictEqual(R.channel(dc), dc);
assert.deepStrictEqual(R.wire(dc, 'chan').dmr, dc.dmr);
assert.strictEqual('dmr' in R.wire(z[0].channels[0], 'chan'), false);
[{ cc: 16 }, { cc: 'x' }, { slot: 3 }, { to: 0 }, { to: 16776416 }, { to: 'abc' }, { groups: ['x'] }, { groups: Array.from({ length: 32 }, (x, i) => i + 200) }]
  .forEach((b) => assert.strictEqual(R.channel(Object.assign({}, D, { dmr: Object.assign({}, D.dmr, b) })), null, JSON.stringify(b)));
assert.strictEqual(R.dmr({ cc: 1, slot: 2, call: 'all' }).to, 0);
// A pushed zone fills an empty place, once, and never replaces a zone of the same name.
const mz = R.zones([{ name: 'GMRS', channels: [{ rx: '462.55', tx: '462.55' }] }]), before = JSON.stringify(mz[0]);
assert.strictEqual(R.merge(mz, [{ name: 'gmrs', channels: [D] }, { name: 'DMR', channels: [D] }]), 1);
assert.strictEqual(JSON.stringify(mz[0]), before);
assert.strictEqual(mz[1].name, 'DMR');
assert.strictEqual(R.merge(mz, [{ name: 'DMR', channels: [D] }]), 0);
assert.strictEqual(mz.length, 6);
assert.deepStrictEqual(R.contacts([{ id: '3100001', name: ' Ann ' }, { id: 3100001, name: 'Old' }, { id: 0, name: 'x' }, { id: 5, name: '' }, null]), [{ id: 3100001, name: 'Ann' }]);
assert.deepStrictEqual(R.contacts(null), []);
assert.strictEqual(R.contactName([{ id: 3100001, name: 'Ann' }], 3100001), 'Ann');
assert.strictEqual(R.contactName([{ id: 3100001, name: 'Ann' }], 0), '');
// Every settings page that a menu opens has to be registered, or it shows up blank.
const fs = require('fs'), olht = __dirname + '/../app/src/main/assets/olht/';
const page = fs.readFileSync(olht + 'index.html', 'utf8'), views = /const VIEWS = \{(.*?)\};/.exec(fs.readFileSync(olht + 'app.js', 'utf8'))[1];
page.match(/(?:data-view="|id="view-)\w+/g).forEach((v) => { const k = v.replace(/.*["-]/, ''); assert(new RegExp('\\b' + k + ':').test(views), k); });
console.log('UHF channel plan tests passed.');
