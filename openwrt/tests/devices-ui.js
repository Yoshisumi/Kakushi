'use strict';

// node --test openwrt/tests/devices-ui.js — synthetic LuCI/RPC only.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const read = file => readFileSync(path.join(__dirname, '..', file), 'utf8');
const source = read('full/www/luci-static/resources/view/kakushi/devices.js');
const ref = n => n.toString(16).repeat(64);
const incoming = { id: 'in:' + ref(1), name: 'Tablet', endpoint: '' };
const outgoing = { id: 'out:' + ref(2), name: 'Phone', endpoint: '192.168.1.2:42570' };
const offer = {
    link: `kakushi://pair/#${outgoing.endpoint}!${ref(2)}!${ref(3).slice(0, 32)}!${'0'.repeat(8)}`,
    code: '0'.repeat(8), seconds: 300, qr: 'aW1hZ2U='
};

function E(tag, attrs = {}, content = []) {
    const handlers = { ...attrs };
    return {
        tag, attrs, value: '', checked: false, children: [...content],
        get textContent() { return this.children.map(item => item.textContent ?? item).join(''); },
        set textContent(value) { this.children = [value]; },
        append(...items) { this.children.push(...items); },
        replaceChildren(...items) { this.children = items; },
        setAttribute(key, value) { attrs[key] = value; },
        addEventListener(key, fn) { handlers[key] = fn; },
        fire(event) { return handlers[event]?.(); },
        *visible() {
            if (this.hidden) return;
            yield this;
            for (const child of this.children) if (child.visible) yield* child.visible();
        }
    };
}

// Advance only the view's timers and drain its promise continuations between
// callbacks. The RPC mock can deliberately leave an individual read pending.
function clock() {
    let now = 0;
    const timers = new Map();
    const drain = () => new Promise(resolve => setImmediate(resolve));
    return {
        globals: {
            performance: { now: () => now },
            setTimeout(fn, ms) { timers.set(fn, now + ms); return fn; },
            clearTimeout(fn) { timers.delete(fn); }
        },
        count: () => timers.size,
        async advance(ms) {
            const end = now + ms;
            await drain();
            while (timers.size) {
                const [fn, due] = [...timers].sort((a, b) => a[1] - b[1])[0];
                if (due > end) break;
                now = due;
                timers.delete(fn);
                fn();
                await drain();
            }
            now = end;
        }
    };
}

async function page(peers = [], writable = true, offline = false) {
    const state = { ok: true, peers, enabled: false, port: 42570, public: '', local: '192.168.1.1:42570', name: 'Router', pin: ref(4) };
    const handlers = { status: () => offline ? { ok: false, error: 'offline' } : structuredClone(state) };
    const calls = [], messages = [];
    const rpc = { declare(spec) {
        assert.equal(spec.object, 'luci.kakushi');
        assert.equal(spec.method, 'pair');
        assert.deepEqual(spec.params, ['op', 'data']);
        assert.ok(spec.reject && spec.nobatch);
        return async (op, data) => {
            const args = JSON.parse(data);
            calls.push([op, args]);
            return handlers[op]?.(args) ?? { ok: true };
        };
    } };
    let tick, copied = false;
    const time = clock();
    const modules = {
        ...time.globals,
        E, rpc, _: s => s, view: { extend: v => v }, L: { hasViewPermission: () => writable },
        ui: { addNotification: (_, p) => messages.push(p.textContent) },
        poll: { add: fn => { tick = fn; } }, window: { confirm: () => false },
        navigator: { clipboard: { writeText: text => { copied = text === offer.link; } } }
    };
    const app = new Function(...Object.keys(modules), source)(...Object.values(modules));
    const root = await app.render();
    const find = (tag, label) => [...root.visible()].find(item =>
        item.tag === tag && (!label || (item.attrs['aria-label'] || item.textContent).trim() === label));
    const btn = label => find('button', label);
    const set = (label, value) => {
        const field = typeof value === 'boolean' ? find('label', label).children[0] : find('input', label);
        assert.ok(!field.disabled, label);
        if (typeof value === 'boolean') field.checked = value;
        else field.value = value;
        field.fire('input');
        return field.fire('change');
    };
    const click = label => {
        assert.ok(btn(label) && !btn(label).disabled, label);
        return btn(label).fire('click');
    };
    return {
        root, state, handlers, tick, find, btn, set, click, calls, messages, time, window: modules.window,
        copied: () => copied, writes: () => calls.filter(([op]) => op !== 'status'),
        requests: () => calls.filter(([op]) => op === 'control').map(([, args]) => args.request)
    };
}

test('device settings preserve direction and fingerprint while editing the outbound address', async () => {
    const p = await page([outgoing]);
    await p.click('Device settings');
    p.set('Name', 'Tablet');
    p.set('IP:port or public address', 'http://example.org');
    assert.equal(p.btn('Save').disabled, true);
    p.set('IP:port or public address', 'https://example.org/pair');
    await p.tick();
    await p.click('Save');
    assert.deepEqual(p.writes(), [['edit', { id: outgoing.id, name: 'Tablet', address: 'https://example.org/pair' }]]);
    assert.ok(!p.btn('Save'));
});

test('menu, four translation catalogs, read-only ACL and initial offline recovery', async () => {
    const menu = JSON.parse(read('full/usr/share/luci/menu.d/luci-app-kakushi.json'));
    const child = menu['admin/services/kakushi/devices'];
    assert.deepEqual(child.action, { type: 'view', path: 'kakushi/devices' });
    for (const lang of ['zh_Hans', 'zh_Hant', 'ru', 'es']) {
        const po = read(`po/${lang}.po`);
        const entries = [...po.matchAll(/^msgid "(.+)"\nmsgstr "(.+)"$/gm)];
        for (const key of new Set([child.title, ...Array.from(source.matchAll(/_\('([^']+)'\)/g), m => m[1])])) {
            const matches = entries.filter(m => m[1] === key);
            assert.equal(matches.length, 1, `${lang}: ${key}`);
            assert.equal(matches[0][2].split('%s').length, key.split('%s').length);
        }
    }
    assert.doesNotMatch(source, /innerHTML|console\.|localStorage|sessionStorage|indexedDB|fetch\(/);
    const p = await page([], false);
    assert.equal(p.calls.length, 0);
    assert.ok(!p.find('button'));
    const down = await page([], true, true);
    assert.ok(!down.find('button') && down.root.textContent.includes('Could not load or update pairing settings.'));
    down.handlers.status = () => down.state;
    await down.tick();
    assert.ok(down.btn('Create pairing code'));
});

test('LAN, HTTPS and TCP: preserve drafts and the QR across polls; clear it on cancel', async () => {
    for (const address of ['', 'https://example.com/pair', 'tcp://example.com:42570']) {
        const p = await page();
        p.set('Listening port', '43210');
        if (address) {
            p.set('Use a public address', true);
            p.set('Public address', address);
        }
        await p.tick();
        p.handlers.invite = args => { Object.assign(p.state, args, { invite: { ...offer } }); };
        p.handlers.cancel = () => { delete p.state.invite; };
        await p.click('Create pairing code');
        assert.deepEqual(p.writes(), [['invite', { port: 43210, public: address }]]);
        const img = p.find('img');
        assert.ok(img.src === 'data:image/png;base64,' + offer.qr);
        p.state.invite.seconds = 61;
        await p.tick();
        assert.ok(img === p.find('img'));
        assert.ok(p.root.textContent.includes('1:01 left'));
        assert.ok(!p.root.textContent.includes(offer.link));
        await p.click('Copy one-time link');
        assert.ok(p.copied());
        await p.click('Regenerate code');
        await p.click('Cancel');
        assert.ok(!p.find('img'));
    }
});

test('approval requires the current fingerprint; control switch and revocation target only the intended peer', async () => {
    const p = await page([incoming]);
    p.state.pending = { id: 'first', pin: ref(5), name: 'Requester' };
    await p.tick();
    assert.ok(p.btn('Allow').disabled && p.root.textContent.includes('private profiles and backups'));
    p.set('The fingerprints match.', true);
    await p.tick();
    assert.ok(!p.btn('Allow').disabled);
    p.state.pending.id = 'second';
    await p.tick();
    assert.ok(p.btn('Allow').disabled);
    await p.click('Reject');
    p.state.pending.id = 'third';
    await p.tick();
    p.set('The fingerprints match.', true);
    p.handlers.approve = () => { delete p.state.pending; p.state.enabled = true; };
    await p.click('Allow');
    p.handlers.disable = () => { p.state.enabled = false; };
    await p.set('Allow paired devices to control this device', false);
    await p.set('Allow paired devices to control this device', true);
    await p.click('Unpair');
    p.window.confirm = () => true;
    await p.click('Unpair');
    assert.deepEqual(p.writes(), [
        ['reject', { id: 'second' }], ['approve', { id: 'third' }], ['disable', {}],
        ['enable', { port: 42570, public: '' }], ['remove', { id: incoming.id }]
    ]);
});

test('active pairing validates the link, previews the target and clears submitted inputs', async () => {
    const p = await page();
    p.set('One-time link', offer.link.replace(outgoing.endpoint, 'http://example.com'));
    assert.ok(p.btn('Pair').disabled);
    p.set('One-time link', offer.link);
    const field = p.find('input', 'One-time link');
    await p.tick();
    assert.ok(field === p.find('input', 'One-time link') && field.value === offer.link);
    assert.ok(p.root.textContent.includes(outgoing.endpoint));
    p.handlers.join = () => { p.state.join = 'waiting'; };
    await p.click('Pair');
    assert.ok(p.writes()[0][1].link === offer.link && !field.value && !p.btn('Pair'));
    p.state.join = 'failed';
    await p.tick();
    p.set('Enter address and code', true);
    p.set('IP:port or public address', outgoing.endpoint);
    p.set('Device fingerprint', 'AAAA BBBB CCCC DDDD');
    p.set('Verification code', offer.code);
    await p.click('Pair');
    const args = p.writes()[1][1];
    assert.ok(args.address === outgoing.endpoint && args.pin === 'aaaabbbbccccdddd' && args.code === offer.code && !args.link);
    p.state.join = 'success';
    await p.tick();
    assert.ok(p.root.textContent.includes('Device paired'));
});

test('missing join receipt and host commit have independent messages; a new invite waits for the receipt', async () => {
    const p = await page();
    p.state.join = 'waiting';
    p.state.pending = { id: 'request', pin: ref(5), name: 'Tablet' };
    await p.tick();
    p.set('The fingerprints match.', true);
    p.handlers.approve = () => {
        delete p.state.pending;
        p.state.committing = true;
        p.state.join = 'unconfirmed';
    };
    await p.click('Allow');
    const create = p.btn('Create pairing code');
    assert.ok(create.disabled && !p.btn('Regenerate code') && !p.btn('Allow'));
    assert.ok(p.root.textContent.includes('Waiting for pairing confirmation'));
    assert.ok(p.root.textContent.includes('Check access on the other device') && p.btn('Pair'));
    await create.fire('click');
    await p.tick();
    assert.deepEqual(p.writes().map(([op]) => op), ['approve']);
    Object.assign(p.state, { committing: false, pairFailed: true, join: '' });
    await p.tick();
    assert.ok(!create.disabled && p.root.textContent.includes('Pairing did not finish.'));
    assert.ok(!p.root.textContent.includes('Check access on the other device'));
    p.handlers.invite = () => { p.state.pairFailed = false; p.state.invite = offer; };
    await p.click('Create pairing code');
    assert.ok(p.find('img') && !p.root.textContent.includes('Pairing did not finish.'));
});

test('ticketed status and node selection serialize with polling, preserve the picker and never resubmit', async () => {
    const p = await page([outgoing]);
    const view = ref(5), group = ref(6), target = ref(7), membership = ref(8);
    const status = { ok: true, phase: 'running', view };
    const row = (id, name) => ({ ok: true, offset: 0, total: 1, membership,
        rows: [{ id, name, checked: false, enabled: true }] });
    let index = 0, reads = 0;
    const results = [status, row(group, 'Group'), row(target, 'Node'), { ok: true }, status];
    p.handlers.control = () => ({ ok: true, ticket: ref(++index) });
    p.handlers.result = ({ id }) => {
        if (id !== ref(index)) return { ok: false, error: 'stale' };
        return ++reads % 2 ? { ok: true, pending: true } : results[index - 1];
    };
    for (const label of ['Remote control', 'Proxy groups', 'Group', 'Node']) {
        const op = p.click(label);
        const before = reads;
        await p.time.advance(299);
        assert.equal(reads, before);
        await p.time.advance(1);
        assert.equal(reads, before + 1);
        await p.tick();
        await p.click('Refresh');
        await p.click(label);
        await p.time.advance(label === 'Node' ? 900 : 300);
        await op;
        await p.tick();
    }
    assert.equal(reads, 10);
    assert.deepEqual(p.requests(), [{ op: 'status' }, { op: 'groups', view }, { op: 'nodes', view, group },
        { op: 'select', view, group, target, membership }, { op: 'status' }]);
    assert.equal(p.time.count(), 0);
});

test('an enabled host without a bound socket waits without offering a new code', async () => {
    const p = await page();
    Object.assign(p.state, { enabled: true, local: '' });
    await p.tick();
    assert.ok(p.root.textContent.includes('Waiting for the network or listening port.'));
    assert.ok(p.btn('Create pairing code').disabled);
    p.state.local = '192.168.1.9:42570';
    await p.tick();
    assert.ok(p.root.textContent.includes(p.state.local));
    assert.ok(!p.btn('Create pairing code').disabled);
    assert.equal(p.writes().length, 0);
});

test('remote status recovers after network loss without replaying writes or replacing a picker', async () => {
    const p = await page([outgoing]);
    let offline = false;
    p.handlers.control = ({ request }) => {
        if (request.op === 'stop') offline = true;
        if (offline) return { ok: false, error: 'offline' };
        if (request.op === 'groups') return { ok: true, membership: ref(6), offset: 0, total: 1,
            rows: [{ id: ref(7), name: 'Test group', checked: false, enabled: true }] };
        return { ok: true, phase: 'running', view: ref(5) };
    };
    const tick = async ms => { await p.time.advance(ms); await p.tick(); await p.time.advance(0); };
    await p.click('Remote control');
    await p.click('Disconnect');
    await tick(1999);
    assert.equal(p.requests().length, 2);
    await tick(1);
    offline = false;
    await tick(3999);
    assert.equal(p.requests().length, 3);
    await tick(1);
    assert.ok(p.btn('Disconnect'));
    await tick(8000);
    await p.click('Proxy groups');
    await tick(60000);
    assert.ok(p.btn('Test group'));
    await p.click('Close');
    await tick(60000);
    assert.deepEqual(p.requests().map(q => q.op), ['status', 'stop', 'status', 'status', 'status', 'groups']);
});

test('timeout bounds the entire command, including stalled submission or result; never retry stop', async () => {
    for (const stall of ['control', 'result', 'pending']) {
        const p = await page([outgoing]);
        const hanging = new Promise(() => {});
        p.handlers.control = ({ request }) => request.op === 'status' ?
            { ok: true, phase: 'running', view: ref(5) } :
            stall === 'control' ? hanging : { ok: true, ticket: ref(6) };
        p.handlers.result = () => stall === 'result' ? hanging : { ok: true, pending: true };
        await p.click('Remote control');
        const stop = p.click('Disconnect');
        await p.time.advance(14999);
        assert.ok(!p.root.textContent.includes('No confirmation received.'));
        await p.time.advance(1);
        await stop;
        assert.ok(p.root.textContent.includes('No confirmation received.'));
        await p.tick();
        await p.time.advance(30000);
        assert.equal(p.time.count(), 0);
        assert.equal(p.calls.filter(([op]) => op === 'result').length, { control: 0, result: 1, pending: 49 }[stall]);
        assert.deepEqual(p.requests().map(q => q.op), ['status', 'stop']);
    }
});

test('close or peer removal cancels the old ticket; reopening the same peer ignores the late reply', async () => {
    for (const remove of [false, true]) {
        const p = await page([outgoing]);
        let finish;
        p.handlers.control = () => ({ ok: true, ticket: ref(6) });
        p.handlers.result = () => new Promise(resolve => { finish = resolve; });
        const first = p.click('Remote control');
        await p.time.advance(300);
        if (remove) {
            p.state.peers = [];
            await p.tick();
            p.state.peers = [outgoing];
            await p.tick();
        }
        else await p.click('Close');
        p.handlers.control = () => ({ ok: true, phase: 'idle', view: ref(7), canStart: true });
        await p.click('Remote control');
        finish({ ok: true, phase: 'running', view: ref(8) });
        await first;
        await p.time.advance(15000);
        assert.ok(p.btn('Start proxy') && !p.btn('Disconnect'));
        assert.equal(p.time.count(), 0);
        assert.equal(p.calls.filter(([op]) => op === 'result').length, 1);
    }
});

test('invalid tickets and result errors stop immediately without disclosing server text', async () => {
    const p = await page([outgoing]);
    p.handlers.control = () => ({ ok: true, ticket: 'invalid-private-ticket' });
    await p.click('Remote control');
    assert.equal(p.writes().length, 1);
    assert.ok(!p.root.textContent.includes('invalid-private-ticket'));
    p.handlers.control = () => ({ ok: true, ticket: ref(5) });
    p.handlers.result = () => ({ ok: false, error: 'stale' });
    const op = p.click('Refresh');
    await p.time.advance(300);
    await op;
    assert.ok(p.root.textContent.includes('The session or list changed.'));
    p.handlers.result = () => ({ ok: false, error: 'expired' });
    const expired = p.click('Refresh');
    await p.time.advance(300);
    await expired;
    assert.ok(p.root.textContent.includes('No confirmation received.'));
    assert.ok(!p.root.textContent.includes('Pairing did not finish.'));
    assert.equal(p.time.count(), 0);
});

test('Android command shape, variable page offsets, selection stamps, pause, mode and stop', async () => {
    const p = await page([outgoing]);
    const state = { ok: true, phase: 'idle', view: ref(5), canStart: true };
    const rows = (n, name, offset = 0, total = 1) => ({
        ok: true, membership: ref(6), offset, total,
        rows: [{ name, id: ref(n), checked: false, enabled: true }]
    });
    p.handlers.control = ({ id, request }) => {
        if (id !== outgoing.id) return { ok: false };
        switch (request.op) {
        case 'status': return { ...state };
        case 'profiles': return rows(7, 'Test profile');
        case 'start': Object.assign(state, { phase: 'running', view: ref(8), mode: 'rule', paused: true }); break;
        case 'resume': state.paused = false; break;
        case 'groups': return rows(9, 'Group');
        case 'nodes': return request.offset ? rows(11, 'Second', 1, 2) : rows(10, 'First', 0, 2);
        }
    };
    await p.click('Remote control');
    const idle = ref(5), view = ref(8), group = ref(9), membership = ref(6);
    for (const label of ['Profile', 'Test profile', 'Start proxy', 'Resume', 'Global Mode',
        'Proxy groups', 'Group', 'Next page', 'Previous page', 'Next page']) await p.click(label);
    await p.tick();
    await p.click('Second');
    await p.click('Disconnect');
    const nodes = { op: 'nodes', view, group };
    assert.deepEqual(p.requests().filter(q => q.op !== 'status'), [
        { op: 'profiles', view: idle }, { op: 'profile', view: idle, target: ref(7) }, { op: 'start', view: idle },
        { op: 'resume', view }, { op: 'mode', view, mode: 'global' }, { op: 'groups', view },
        nodes, { ...nodes, offset: 1, membership }, { ...nodes, offset: 0, membership }, { ...nodes, offset: 1, membership },
        { op: 'select', view, group, target: ref(11), offset: 1, membership }, { op: 'stop', view }
    ]);
    p.state.peers = [];
    await p.tick();
    assert.ok(!p.btn('Disconnect'));
});

test('ignore late status, hide expired QR and suppress unknown error text; never replay a mutation', async () => {
    const p = await page([outgoing]);
    let resolve;
    p.handlers.status = () => new Promise(done => { resolve = done; });
    const delayed = p.tick();
    p.handlers.status = () => p.state;
    await p.click('Create pairing code');
    resolve({ ...p.state, invite: offer });
    await delayed;
    assert.ok(!p.find('img'));
    p.handlers.control = ({ request }) => request.op === 'status' ?
        { ok: true, phase: 'running', view: ref(5) } : { ok: false, error: 'private-error' };
    await p.click('Remote control');
    await Promise.all([p.click('Disconnect'), p.click('Disconnect')]);
    await p.tick();
    assert.equal(p.requests().filter(q => q.op === 'stop').length, 1);
    assert.ok(!p.root.textContent.includes('private-error'));
    p.state.invite = offer;
    await p.tick();
    assert.ok(p.find('img'));
    p.handlers.status = () => { throw Error('private-error'); };
    await p.tick();
    assert.ok(!p.find('img') && !p.root.textContent.includes('private-error'));
});
