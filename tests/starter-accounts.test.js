const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

const source = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/olht/app.js'), 'utf8');
const start = source.indexOf('  const gmrsChannels = [');
const end = source.indexOf("  $('conn').onclick", start);
assert(start >= 0 && end > start, 'Starter account code must be present');
const snippet = source.slice(start, end);

function initialize(freshInstall, accounts) {
  const saved = {};
  const S = { accounts, idx: 0 };
  const K = { idx: 'index', auto: 'auto' };
  const context = {
    freshInstall, S, K, N: {},
    saveAccts: () => { saved.accounts = JSON.parse(JSON.stringify(S.accounts)); },
    save: (key, value) => { saved[key] = value; },
  };
  vm.runInNewContext(snippet, context);
  return { accounts: S.accounts, saved };
}

const fresh = initialize(true, []);
assert.deepEqual(Array.from(fresh.accounts, account => account.name), ['ALLSTAR', 'GMRSHUB', 'FREEDOM NATION']);
assert.deepEqual(Array.from(fresh.accounts, account => account.channels.length), [20, 15, 0]);
assert(fresh.accounts.every(account => account.host === '' && account.intHost === '' && account.node === ''));
assert(fresh.accounts.every(account => account.username === 'myphone-iax-rpt' && account.password === 'password'));
assert.equal(fresh.saved.auto, false);

const existing = [{ name: 'Existing', node: '12345', channels: [{ id: '1111', name: 'Keep' }] }];
const before = JSON.stringify(existing);
const upgrade = initialize(false, existing);
assert.equal(JSON.stringify(upgrade.accounts), before);
assert.equal(Object.keys(upgrade.saved).length, 0);
console.log('Starter account and upgrade preservation tests passed.');