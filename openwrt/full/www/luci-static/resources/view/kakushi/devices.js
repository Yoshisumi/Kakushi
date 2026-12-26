'use strict';
'require view';
'require rpc';
'require poll';
'require ui';

// SPDX-License-Identifier: GPL-3.0-only

const callPair = rpc.declare({
    object: 'luci.kakushi', method: 'pair', params: ['op', 'data'],
    nobatch: true, reject: true, expect: { '': {} }
});

// Neither transport exceptions nor peer-supplied error strings are UI text.
async function pair(op, args = {}) {
    let reply;
    try {
        reply = await callPair(op, JSON.stringify(args));
    }
    catch {
        throw 'timeout';
    }
    if (reply?.ok !== true) throw reply?.error || 'failed';
    return reply;
}

function failure(code, remote = false) {
    switch (code) {
    case 'busy': return _('The device is busy. Try again shortly.');
    case 'denied': return _('Access denied.');
    case 'expired': return remote ? _('No confirmation received. Refresh to check the current status.') :
        _('Pairing did not finish. Create a new pairing code and try again.');
    case 'stale': return _('The session or list changed. Refresh and choose again.');
    case 'offline': if (remote) return _('Check the address, network connection and remote control setting on the other device.');
        break;
    case 'timeout': return _('No confirmation received. Refresh to check the current status.');
    case 'local': return _('Start the proxy on the other device. Root routing and system permissions require local action.');
    case 'profile': return _('Select a usable profile on the other device.');
    case 'invalid': if (!remote) return _('Could not pair. Check the address, fingerprint and code, then try again.');
    }
    return remote ? _('Operation failed. Check Kakushi on the other device.') : _('Could not load or update pairing settings.');
}

function button(label, click, style = 'action') {
    return E('button', { type: 'button', class: 'cbi-button cbi-button-' + style, click }, [label]);
}

function flow(...items) {
    return E('div', { class: 'kp-flow' }, items);
}

function note(text) {
    return E('p', { class: 'cbi-value-description' }, [text]);
}

function section(title, ...items) {
    return E('div', { class: 'cbi-section' }, [E('h3', {}, [title]), ...items]);
}

function input(label, limit, numeric = false) {
    return E('input', {
        type: 'text', class: 'cbi-input-text', 'aria-label': label, maxlength: limit,
        autocomplete: 'off', autocapitalize: 'off', autocorrect: 'off', spellcheck: 'false',
        inputmode: numeric ? 'numeric' : 'text', dir: 'ltr'
    });
}

function field(title, control) {
    return E('label', { class: 'kp-field' }, [E('span', {}, [title]), control]);
}

function fingerprint(pin) {
    return String(pin).slice(0, 16).toUpperCase().replace(/(.{4})(?=.)/g, '$1 ');
}

function addressOK(value, published = false) {
    if (value.length < 9 || value.length > 400) return false;
    const local = value.match(/^((?:\d{1,3}\.){3}\d{1,3}):([1-9]\d{3,4})$/);
    if (local)
        return !published && /^(10|192\.168|172\.(1[6-9]|2\d|3[01]))\./.test(local[1]) &&
            local[1].split('.').every(n => String(+n) === n && +n <= 255) &&
            +local[2] >= 1024 && +local[2] <= 65535;
    const uri = value.match(/^(https|tcp):\/\/([a-zA-Z0-9.-]+|\[[a-fA-F0-9:.]+\])(?::([1-9]\d{0,4}))?(\/[a-zA-Z0-9._~/-]*)?$/);
    return !!uri && (!uri[3] || +uri[3] <= 65535) && (uri[1] === 'https' || (!!uri[3] && !uri[4])) &&
        !/\/\/|\/\.{1,2}(?:\/|$)/.test(uri[4] || '');
}

async function copyLink(link) {
    try {
        if (navigator.clipboard?.writeText) await navigator.clipboard.writeText(link);
        else {
            // LuCI on LAN HTTP often lacks the secure-context clipboard API.
            const temp = E('textarea', { readonly: '', autocomplete: 'off', style: 'position:fixed;opacity:0' });
            const focus = document.activeElement;
            document.body.appendChild(temp);
            try {
                temp.value = link;
                temp.select();
                if (!document.execCommand('copy')) throw 'failed';
            }
            finally {
                temp.value = '';
                temp.remove();
                focus?.focus();
            }
        }
        ui.addNotification(null, E('p', {}, [_('Link copied')]), 'info');
    }
    catch {
        ui.addNotification(null, E('p', {}, [_('Could not copy the link. Use the verification code instead.')]), 'error');
    }
}

function joinForm(submit) {
    const link = input(_('One-time link'), 540);
    const address = input(_('IP:port or public address'), 400);
    const pin = input(_('Device fingerprint'), 19);
    const code = input(_('Verification code'), 8, true);
    const manual = E('input', { type: 'checkbox' });
    const byLink = field(_('One-time link'), link);
    const byCode = E('div', {}, [
        field(_('IP:port or public address'), address),
        field(_('Device fingerprint'), pin), field(_('Verification code'), code)
    ]);
    const preview = E('div', { role: 'status' });
    const result = E('div', { role: 'status' });
    const join = button(_('Pair'), () => {
        const target = check();
        if (target && !join.disabled)
            return submit('join', target, () => {
                for (const item of [link, address, pin, code]) item.value = '';
                check();
            });
    }, 'apply');
    function check() {
        const raw = link.value.trim();
        const match = raw.match(/^kakushi:\/\/pair\/#([^!]+)!([0-9a-f]{64})![0-9a-f]{32}!\d{8}$/);
        const host = manual.checked ? address.value.trim() : match?.[1];
        const short = manual.checked ? pin.value.replace(/ /g, '').toLowerCase() : match?.[2].slice(0, 16);
        const valid = host && addressOK(host) && /^[0-9a-f]{16}$/.test(short) &&
            (!manual.checked || /^\d{8}$/.test(code.value));
        byLink.hidden = manual.checked;
        byCode.hidden = !manual.checked;
        join.disabled = !valid;
        preview.replaceChildren();
        if (valid) {
            preview.append(E('strong', { dir: 'ltr' }, [host + ' · ' + fingerprint(short)]),
                note(_('Check the address and fingerprint before pairing.')));
            return manual.checked ? { address: host, pin: short, code: code.value } : { link: raw };
        }
        if (!manual.checked && raw)
            preview.append(note(_('Invalid pairing link. Get a new code on the other device.')));
    }
    for (const item of [link, address, pin, code, manual]) item.addEventListener('input', check);
    check();
    const entry = E('div', {}, [
        note(_('On the other device, select “Control this device” and create a code. Codes and links expire in 5 minutes.')),
        E('label', {}, [manual, ' ', _('Enter address and code')]), byLink, byCode, preview, join
    ]);
    let last = '';
    return {
        node: E('div', {}, [result, entry]),
        update(state) {
            const status = state.join || '';
            if (status === last) return;
            last = status;
            entry.hidden = status === 'waiting';
            result.replaceChildren();
            if (entry.hidden)
                result.append(note(_('Compare this fingerprint and approve on the other device within 60 seconds.')),
                    E('strong', { dir: 'ltr' }, [fingerprint(state.pin)]));
            else if (status === 'success') result.append(note(_('Device paired')));
            else if (status === 'unconfirmed')
                result.append(note(_('Pairing could not be confirmed. Check access on the other device, then pair again or revoke access there.')));
            else if (status === 'failed')
                result.append(note(_('Could not pair. Check the address, fingerprint and code, then try again.')));
        }
    };
}

function hostForm(submit) {
    const port = input(_('Listening port'), 5, true);
    const usePublic = E('input', { type: 'checkbox' });
    const published = input(_('Public address'), 400);
    const publicField = E('div', {}, [
        field(_('Public address'), published),
        note(_('HTTPS reverse proxy: https://example.com/kakushi · TCP passthrough: tcp://example.com:42570'))
    ]);
    const config = E('div', {}, [
        field(_('Listening port'), port),
        E('label', {}, [usePublic, ' ', _('Use a public address')]), publicField
    ]);
    const enabled = E('input', { type: 'checkbox' });
    const current = E('div', { dir: 'ltr' });
    const temporary = note(_('Waiting for a pairing request. Paired devices cannot control this device yet. Listening stops if you cancel the invitation or the code expires.'));
    const invitation = E('div');
    const countdown = E('strong');
    const pending = E('div', { role: 'alert' });
    const receipt = E('div', { role: 'status' });
    const create = button(_('Create pairing code'), () => start('invite'), 'apply');
    let state, dirty = false, link = '', approval = '', deadline = 0;
    for (const item of [port, usePublic, published]) item.addEventListener('input', () => {
        dirty = true;
        publicField.hidden = !usePublic.checked;
    });
    function start(op) {
        if (!state || state.committing) return;
        if (state.enabled || state.invite)
            return submit(op, { port: state.port, public: state.public || '' });
        const address = usePublic.checked ? published.value.trim() : '';
        if (!/^\d{4,5}$/.test(port.value) || +port.value < 1024 || +port.value > 65535 ||
            (usePublic.checked && !addressOK(address, true))) {
            ui.addNotification(null, E('p', {}, [_('Check the public address and port (1024–65535).')]), 'error');
            return;
        }
        return submit(op, { port: +port.value, public: address }, () => { dirty = false; });
    }
    enabled.addEventListener('change', () => {
        enabled.checked = state.enabled;
        return state.enabled ? submit('disable') : start('enable');
    });
    function showInvite(offer) {
        if (link !== (offer?.link || '')) {
            link = offer?.link || '';
            invitation.replaceChildren();
            if (link) {
                const image = E('img', { alt: _('Create pairing code'), class: 'kp-qr' });
                if (offer.qr) image.src = 'data:image/png;base64,' + offer.qr;
                else image.hidden = true;
                invitation.append(note(_('Keep this page open. When a request appears, compare its fingerprint with the one on the other device.')),
                    flow(image, E('div', { class: 'kp-grow' }, [
                        countdown, E('p', { dir: 'ltr' }, [state.public || state.local]),
                        E('p', {}, [_('Device fingerprint'), ' · ', E('bdi', { dir: 'ltr' }, [fingerprint(state.pin)])]),
                        E('p', {}, [_('Verification code'), ' · ', E('strong', { dir: 'ltr' }, [offer.code])]),
                        flow(button(_('Copy one-time link'), () => {
                            if (link && Date.now() < deadline) return copyLink(link);
                        }), button(_('Regenerate code'), () => start('invite')),
                        button(_('Cancel'), () => submit('cancel'), 'reset'))
                    ])));
            }
        }
        if (link) {
            const seconds = Math.max(0, Math.min(300, Math.ceil(offer.seconds)));
            deadline = Date.now() + seconds * 1000;
            countdown.textContent = _('Single use · %s left').replace('%s',
                Math.floor(seconds / 60) + ':' + String(seconds % 60).padStart(2, '0'));
        }
    }
    function showApproval(request) {
        const key = request ? JSON.stringify([request.id, request.name, request.pin]) : '';
        if (key === approval) return;
        approval = key;
        pending.replaceChildren();
        if (!request) return;
        const checked = E('input', { type: 'checkbox' });
        const allow = button(_('Allow'), () => {
            if (checked.checked && approval === key) return submit('approve', { id: request.id });
        }, 'apply');
        allow.disabled = true;
        checked.addEventListener('change', () => { allow.disabled = !checked.checked; });
        pending.append(E('h4', {}, [_('A device wants to pair')]),
            E('strong', {}, [request.name, ' · ', E('bdi', { dir: 'ltr' }, [fingerprint(request.pin)])]),
            note(_('Check the fingerprint on the requesting device. Allow full control of Kakushi, including access to private profiles and backups?')));
        if (!state.enabled && state.peers.some(p => p.id.startsWith('in:')))
            pending.append(note(_('Pairing will also allow all previously paired devices to control this device.')));
        pending.append(E('label', {}, [checked, ' ', _('The fingerprints match.')]),
            flow(button(_('Reject'), () => submit('reject', { id: request.id }), 'reset'), allow));
    }
    return {
        node: E('div', {}, [
            pending, E('label', {}, [enabled, ' ', _('Allow paired devices to control this device')]),
            current, config, note(_('Only approve trusted devices.')), receipt, create, temporary, invitation
        ]),
        clear() {
            showInvite(null);
            showApproval(null);
            temporary.hidden = true;
            receipt.textContent = '';
            current.textContent = '';
            state = null;
        },
        update(next) {
            state = next;
            const committing = state.committing === true;
            const active = state.enabled || !!state.invite || !!state.pending || committing;
            enabled.checked = state.enabled;
            enabled.disabled = committing || !!state.pending || (!state.enabled && !state.peers.some(p => p.id.startsWith('in:')));
            temporary.hidden = committing || state.enabled || !state.invite || !!state.pending;
            config.hidden = active;
            const local = state.local ? 'LAN · ' + state.local : '';
            const waiting = state.enabled && !state.local;
            const summary = [state.name, active ? local : '', active && !waiting ? state.public : ''].filter(Boolean).join(' · ');
            if (current.textContent !== summary) current.textContent = summary;
            if (!dirty && (port.value !== String(state.port) || published.value !== (state.public || ''))) {
                port.value = String(state.port);
                published.value = state.public || '';
                usePublic.checked = !!state.public;
                publicField.hidden = !usePublic.checked;
            }
            const message = waiting ? _('Waiting for the network or listening port.') :
                committing ? _('Waiting for pairing confirmation from the other device.') :
                state.pairFailed ? _('Pairing did not finish. Create a new pairing code and try again.') : '';
            if (receipt.textContent !== message) receipt.textContent = message;
            create.hidden = !committing && (!!state.invite || !!state.pending);
            create.disabled = committing || waiting;
            showApproval(committing ? null : state.pending);
            showInvite(committing || state.pending ? null : state.invite);
        }
    };
}

// Keep view, membership and byte-budget-dependent page boundaries together.
// A picker is a snapshot: only an explicit action may replace it.
function remoteControl() {
    const node = E('div');
    const panel = E('fieldset', { class: 'kp-panel' });
    const list = E('div');
    const ref = value => typeof value === 'string' && /^[0-9a-f]{64}$/.test(value);
    let peer, cancelRequest, busy = false, nextRead = Infinity, retry = 2000;

    // One deadline covers submission and every result read, including a stalled
    // RPC. Never replay a command after losing its receipt.
    async function send(request) {
        const owner = peer;
        const deadline = performance.now() + 15000;
        let timeout, delay;
        const stopped = new Promise((_, reject) => {
            cancelRequest = () => reject('stale');
            timeout = setTimeout(() => reject('timeout'), 15000);
        });
        async function wait(work) {
            const result = await Promise.race([work, stopped]);
            if (peer !== owner) throw 'stale';
            if (performance.now() >= deadline) throw 'timeout';
            return result;
        }
        try {
            const reply = await wait(pair('control', { id: owner.id, request }));
            if (reply.ticket === undefined) return reply;
            if (typeof reply.ticket !== 'string' || !/^[0-9a-f]{64}$/i.test(reply.ticket)) throw 'failed';
            for (;;) {
                await wait(new Promise(resolve => { delay = setTimeout(resolve, 300); }));
                const result = await wait(pair('result', { id: reply.ticket }));
                if (result.pending !== true) return result;
            }
        }
        finally {
            clearTimeout(timeout);
            clearTimeout(delay);
            if (peer === owner) cancelRequest = null;
        }
    }

    async function run(task) {
        if (!peer || busy || !L.hasViewPermission()) return;
        const owner = peer;
        busy = panel.disabled = true;
        try {
            await task();
        }
        catch (code) {
            if (peer === owner) {
                // The existing LuCI poll may re-read status, never the command.
                const lost = ['offline', 'timeout', 'expired', 'busy', 'failed'].includes(code);
                nextRead = lost ? performance.now() + retry : Infinity;
                if (lost) retry = Math.min(retry * 2, 30000);
                panel.replaceChildren(note(failure(code, true)));
                list.replaceChildren();
            }
        }
        finally {
            if (peer === owner) busy = panel.disabled = false;
        }
    }

    function apply(request) {
        return run(async () => {
            const owner = peer;
            await send(request);
            if (owner === peer) await refresh();
        });
    }

    async function page(request, title, previous = [], back = null) {
        const owner = peer;
        const response = await send(request);
        if (owner !== peer) return;
        const { rows, offset, total, membership } = response;
        if (!ref(membership) || (request.membership && request.membership !== membership) ||
            offset !== (request.offset || 0) || !Number.isInteger(total) || !Array.isArray(rows) ||
            rows.length > 256 || offset + rows.length > total || (!rows.length && total !== 0) ||
            rows.some(row => !ref(row.id) || typeof row.name !== 'string'))
            throw 'stale';

        const { op, view } = request;
        const next = offset + rows.length;
        const controls = [E('strong', {}, [title]), `${rows.length ? offset + 1 : 0}–${next} / ${total}`];
        if (back) controls.push(button(_('Back'), () => run(back)));
        if (previous.length) controls.push(button(_('Previous page'), () => run(() =>
            page({ ...request, offset: previous[previous.length - 1], membership }, title, previous.slice(0, -1), back))));
        if (next < total) controls.push(button(_('Next page'), () => run(() =>
            page({ ...request, offset: next, membership }, title, previous.concat(offset), back))));
        const choices = rows.map(row => {
            const choice = button(row.name, () => {
                if (choice.disabled) return;
                if (op === 'groups')
                    return run(() => page({ op: 'nodes', view, group: row.id }, row.name, [],
                        () => page(request, title, previous)));
                return apply(op === 'profiles' ? { op: 'profile', view, target: row.id } :
                    { ...request, op: 'select', membership, target: row.id });
            }, row.checked ? 'positive' : 'action');
            choice.disabled = row.enabled !== true || row.checked !== false;
            return flow(choice, E('span', {}, [row.checked ? _('Selected') : row.detail || '']));
        });
        nextRead = Infinity; // keep the picker snapshot until an explicit action
        list.replaceChildren(flow(...controls), E('div', { class: 'kp-choices' }, choices));
    }

    async function refresh() {
        const owner = peer;
        const state = await send({ op: 'status' });
        if (owner !== peer) return;
        const { phase, view } = state;
        const phases = { idle: _('Disconnected'), starting: _('Starting'), running: _('Running'), stopping: _('Disconnecting') };
        if (!ref(view) || !Object.prototype.hasOwnProperty.call(phases, phase)) throw 'failed';
        const paused = phase === 'running' && state.paused;
        const actions = [];
        retry = 2000;
        const transient = state.busy || phase === 'starting' || phase === 'stopping';
        nextRead = performance.now() + (transient ? 0 : 8000);
        if (state.busy) actions.push(note(failure('busy')));
        else {
            if (phase === 'idle') {
                if (state.canStart) actions.push(button(_('Start proxy'), () => apply({ op: 'start', view }), 'apply'));
                else actions.push(note(failure('profile')));
                actions.push(button(_('Profile'), () => run(() => page({ op: 'profiles', view }, _('Profile')))));
            }
            if (paused) actions.push(button(_('Resume'), () => apply({ op: 'resume', view }), 'apply'));
            if (phase === 'running' || phase === 'starting')
                actions.push(button(_('Disconnect'), () => apply({ op: 'stop', view }), 'reset'));
            if (phase === 'running') {
                actions.push(button(_('Proxy groups'), () => run(() => page({ op: 'groups', view }, _('Proxy groups')))));
                const modes = { rule: _('Rule Mode'), global: _('Global Mode'), direct: _('Direct Mode') };
                actions.push(flow(...Object.keys(modes).map(mode => {
                    const btn = button(modes[mode], () => apply({ op: 'mode', view, mode }));
                    btn.disabled = mode === state.mode;
                    btn.setAttribute('aria-pressed', String(btn.disabled));
                    return btn;
                })));
            }
        }
        list.replaceChildren();
        const status = flow(E('strong', {}, [paused ? _('Paused') : phases[phase]]), E('span', {}, [state.profile || '']));
        if (phase === 'running') {
            const speed = value => (Math.max(0, Number(value) || 0) / 1024).toFixed(1) + ' KiB/s';
            status.append(E('span', {}, [_('Upload'), ' ', speed(state.up), ' · ', _('Download'), ' ', speed(state.down)]));
        }
        panel.replaceChildren(status, flow(...actions), list);
    }

    function close() {
        cancelRequest?.();
        cancelRequest = null;
        peer = null;
        nextRead = Infinity;
        busy = panel.disabled = false;
        node.replaceChildren();
        panel.replaceChildren();
        list.replaceChildren();
    }
    return {
        node,
        open(target) {
            if (busy) return;
            // A reopened panel owns a fresh session, even for the same row.
            peer = { ...target };
            retry = 2000;
            panel.replaceChildren(note(_('Checking')));
            node.replaceChildren(flow(E('h4', {}, [peer.name, ' · ', peer.endpoint]),
                button(_('Refresh'), () => run(refresh)), button(_('Close'), close)), panel);
            return run(refresh);
        },
        update(peers) {
            if (peer && !peers.some(p => p.id === peer.id && p.endpoint === peer.endpoint)) close();
            if (peer && !busy && performance.now() >= nextRead) return run(refresh);
        }
    };
}

return view.extend({
    handleSaveApply: null,
    handleSave: null,
    handleReset: null,

    render: async function () {
        const title = E('h2', {}, [_('Paired devices')]);
        if (!L.hasViewPermission()) return E('div', {}, [title, note(_('Access denied.'))]);
        const notice = E('div', { role: 'alert' });
        const incoming = E('div'), outgoing = E('div');
        const remote = remoteControl();
        const host = hostForm(submit), join = joinForm(submit);
        const body = E('fieldset', { class: 'kp-panel' }, [
            section(_('Control this device'), host.node, incoming),
            section(_('Control another device'), outgoing, remote.node, join.node)
        ]);
        body.hidden = true;
        let revision = 0, writing = false, online = false, peerKey = '';

        function devices(peers) {
            const key = JSON.stringify(peers);
            if (key === peerKey) return;
            peerKey = key;
            incoming.replaceChildren();
            outgoing.replaceChildren();
            for (const peer of peers) {
                const out = peer.id.startsWith('out:');
                const label = E('div', { class: 'kp-grow' }, [
                    E('strong', {}, [peer.name]),
                    E('div', {}, [out ? peer.endpoint : _('Full control'), ' · ',
                        E('bdi', { dir: 'ltr' }, [fingerprint(peer.id.split(':')[1])])])
                ]);
                const row = flow(label);
                if (out) row.append(button(_('Remote control'), () => remote.open(peer)));
                const editor = E('div');
                editor.hidden = true;
                row.append(button(_('Device settings'), () => {
                    if (!editor.hidden) {
                        editor.hidden = true;
                        return;
                    }
                    const name = input(_('Name'), 48);
                    name.value = peer.name;
                    const address = input(_('IP:port or public address'), 400);
                    address.value = peer.endpoint || '';
                    const save = button(_('Save'), () => submit('edit', {
                        id: peer.id, name: name.value.trim(), address: address.value.trim()
                    }, () => { editor.hidden = true; }), 'apply');
                    const validate = () => {
                        save.disabled = !name.value.trim() || (out && !addressOK(address.value.trim()));
                    };
                    name.addEventListener('input', validate);
                    address.addEventListener('input', validate);
                    editor.replaceChildren(field(_('Name'), name));
                    if (out) editor.append(field(_('IP:port or public address'), address));
                    editor.append(flow(button(_('Cancel'), () => { editor.hidden = true; }), save));
                    editor.hidden = false;
                }));
                row.append(button(_('Unpair'), () => {
                    const question = out ? _('Remove %s from this list? To revoke access, also unpair on that device.') :
                        _('Revoke access to this device for %s?');
                    if (window.confirm(question.replace('%s', () => peer.name)))
                        return submit('remove', { id: peer.id });
                }, 'remove'));
                (out ? outgoing : incoming).append(row, editor);
            }
        }

        async function refresh() {
            if (writing) return;
            const id = ++revision;
            try {
                const state = await pair('status');
                if (revision !== id) return;
                if (!Array.isArray(state.peers) || typeof state.enabled !== 'boolean') throw 'failed';
                host.update(state);
                join.update(state);
                devices(state.peers);
                remote.update(state.peers);
                online = true;
                body.hidden = false;
                body.disabled = false;
                notice.textContent = '';
            }
            catch (code) {
                if (revision !== id) return;
                host.clear();
                online = false;
                body.disabled = true;
                notice.textContent = failure(code);
            }
        }

        async function submit(op, args, success) {
            if (writing || !online || !L.hasViewPermission()) return;
            writing = body.disabled = true;
            revision++;
            try {
                await pair(op, args);
                if (success) success();
            }
            catch (code) {
                const message = code === 'invalid' && (op === 'enable' || op === 'invite') ?
                    _('Check the public address and port (1024–65535).') : failure(code);
                ui.addNotification(null, E('p', {}, [message]), 'error');
            }
            finally {
                writing = false;
                await refresh();
            }
        }

        await refresh();
        poll.add(refresh, 2);
        return E('div', { class: 'cbi-map kp' }, [
            E('style', {}, [`
                .kp [hidden]{display:none!important}
                .kp,.kp .kp-panel,.kp .kp-flow>*{min-width:0;overflow-wrap:anywhere}
                .kp .kp-flow>*,.kp .cbi-value-description,.kp [dir=ltr]{white-space:normal;overflow-wrap:anywhere}
                .kp .kp-panel{border:0;margin:0;padding:0}
                .kp .kp-flow,.kp .kp-field{display:flex;align-items:center;flex-wrap:wrap;gap:.6em;margin:.7em 0}
                .kp .kp-field>span{flex:0 1 13em}
                .kp .kp-field>input,.kp .kp-grow{flex:1 1 16em;min-width:0;max-width:100%;box-sizing:border-box}
                .kp .cbi-button{max-width:100%;white-space:normal;height:auto;min-height:2.5em;overflow-wrap:anywhere}
                .kp .kp-qr{width:244px;max-width:100%;background:white;border-radius:.7em;padding:8px;box-sizing:border-box;margin:auto;image-rendering:pixelated}
                .kp .kp-choices{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,18em),1fr));gap:0 .75em}
                @media(max-width:600px){.kp .kp-field>span{flex-basis:100%}.kp .cbi-button{min-height:40px}}
            `]), title, notice, body
        ]);
    }
});
