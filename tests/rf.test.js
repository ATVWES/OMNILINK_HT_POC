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
console.log('UHF channel plan tests passed.');
