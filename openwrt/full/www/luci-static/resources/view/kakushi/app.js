'use strict';
'require form';
'require view';
'require uci';
'require poll';
'require ui';
'require tools.kakushi as kakushi';

/* SPDX-License-Identifier: GPL-3.0-only
 * Adapted from luci-app-nikki 1.27.0 by Joseph Mory and OpenWrt-nikki contributors.
 * https://github.com/nikkinikki-org/OpenWrt-nikki/blob/2f47af550bc2562f103b4966f494e456b0e0b931/luci-app-nikki/htdocs/luci-static/resources/view/nikki/app.js
 * Modified for Kakushi / Concord by 吉住あお, 2026-12-23.
 */

function updateStatus(element, state) {
    element.textContent = !state ? _('Unknown') : !state.running ? _('Not Running') :
        state.paused ? _('Running') + ' · ' + _('Paused') :
        state.active ? _('Running') + ' · ' + _('Proxy active') :
        _('Running') + ' · ' + _('Core Only');
}

return view.extend({
    load: function () {
        return Promise.all([
            uci.load('kakushi'),
            kakushi.version(),
            L.resolveDefault(kakushi.status(), null),
            kakushi.listProfiles()
        ]);
    },
    render: function (data) {
        const subscriptions = uci.sections('kakushi', 'subscription');
        const appVersion = data[1].app ?? '';
        const coreVersion = data[1].core ?? '';
        let state = typeof data[2]?.running === 'boolean' ? data[2] : null;
        let busy = false, revision = 0;
        const profiles = data[3];

        let m, s, o;

        m = new form.Map('kakushi', 'Kakushi for OpenWrt', _('Enable the service, select a profile and use Save & Apply. After replacing the selected YAML, use Hot Reload to convert and apply it without restarting Concord.'));

        s = m.section(form.TableSection, 'status', _('Status'));
        s.anonymous = true;

        o = s.option(form.DummyValue, '_app_version', _('App Version'));
        o.readonly = true;
        o.load = function () {
            return appVersion;
        };
        o.write = function () { };

        o = s.option(form.DummyValue, '_core_version', _('Core Version'));
        o.readonly = true;
        o.load = function () {
            return coreVersion;
        };
        o.write = function () { };

        const status = E('strong', { id: 'core_status', role: 'status' });
        const controls = [];
        function draw() {
            updateStatus(status, state);
            for (const { button, visible } of controls) {
                const show = !!visible(state);
                button.style.display = show ? '' : 'none';
                button.disabled = !show || busy || !L.hasViewPermission() || !!m.readonly;
            }
        }
        async function refresh() {
            if (busy) return;
            const id = ++revision;
            const next = await L.resolveDefault(kakushi.status(), null);
            if (id !== revision) return;
            state = typeof next?.running === 'boolean' ? next : null;
            draw();
        }
        function action(label, style, request, visible, success) {
            const button = E('button', {
                type: 'button', class: 'cbi-button cbi-button-' + style,
                click: async function () {
                    if (button.disabled || busy || !L.hasViewPermission()) return;
                    busy = true;
                    revision++;
                    draw();
                    try {
                        await request();
                        if (success) ui.addNotification(null, E('p', {}, [success]), 'info');
                    }
                    catch {
                        ui.addNotification(null, E('p', {}, [_('Operation failed. Check the app log.')]), 'error');
                    }
                    finally {
                        busy = false;
                        await refresh();
                    }
                }
            }, [label]);
            controls.push({ button, visible });
            return button;
        }
        function group(name, title, items) {
            const option = s.option(form.DummyValue, name, title);
            option.renderWidget = () => E('div', {
                style: 'display:flex;flex-wrap:wrap;align-items:center;gap:.4em'
            }, items);
        }
        const running = st => st?.running;
        const available = st => st != null;
        group('_core_status', _('Core Status'), [
            status,
            action(_('Start'), 'positive', kakushi.start, st => st?.running === false),
            action(_('Pause'), 'action', kakushi.pause, st => st?.running && st.active && !st.paused),
            action(_('Resume'), 'positive', kakushi.resume, st => st?.running && st.paused),
            action(_('Stop'), 'negative', kakushi.stop, running)
        ]);
        group('_service', _('Service'), [
            action(_('Hot Reload'), 'positive', kakushi.hotReload, running, _('Profile reloaded.')),
            action(_('Reload Service'), 'action', kakushi.reload, available),
            action(_('Restart Service'), 'negative', kakushi.restart, available)
        ]);
        group('_dashboard', _('Dashboard'), [
            action(_('Update Dashboard'), 'positive', kakushi.updateDashboard, available, _('Dashboard updated.')),
            action(_('Open Dashboard'), 'action', kakushi.openDashboard, running)
        ]);

        s = m.section(form.NamedSection, 'config', 'config', _('App Config'));

        o = s.option(form.Flag, 'enabled', _('Enable'));
        o.rmempty = false;

        o = s.option(form.ListValue, 'profile', _('Choose Profile'));
        o.optional = true;

        for (const profile of profiles) {
            o.value('file:' + profile.name, _('File:') + profile.name);
        };

        for (const subscription of subscriptions) {
            o.value('subscription:' + subscription['.name'], _('Subscription:') + subscription['.name']);
        };

        o = s.option(form.Value, 'start_delay', _('Start Delay'));
        o.datatype = 'uinteger';
        o.placeholder = _('Start Immidiately');

        o = s.option(form.Flag, 'scheduled_restart', _('Scheduled Restart'));
        o.rmempty = false;

        o = s.option(form.Value, 'scheduled_restart_cron', _('Scheduled Restart Cron'));
        o.retain = true;
        o.rmempty = false;
        o.depends('scheduled_restart', '1');

        o = s.option(form.Flag, 'test_profile', _('Test Profile'));
        o.rmempty = false;

        o = s.option(form.Flag, 'urltest_pin', _('Allow manual node selection in URL Test groups'),
            _('Changing this setting restarts Kakushi on Save & Apply. Disabling this option restores automatic selection.'));
        o.default = '0';
        o.rmempty = false;

        o = s.option(form.Flag, 'core_only', _('Core Only'));
        o.rmempty = false;

        s = m.section(form.NamedSection, 'main', 'main', _('Dashboard'));
        o = s.option(form.Value, 'device', _('LAN Device'), _('Use a trusted LAN with a private IPv4 address. Restart the service after changing the dashboard device.'));
        o.placeholder = 'br-lan';
        o.rmempty = false;
        o.validate = function (section_id, value) {
            return /^[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,14}$/.test(value) || _('Invalid device name.');
        };

        s = m.section(form.NamedSection, 'procd', 'procd', _('procd Config'));

        s.tab('general', _('General Config'));

        o = s.taboption('general', form.Flag, 'fast_reload', _('Fast Reload'));
        o.rmempty = false;

        s.tab('rlimit', _('RLIMIT Config'));

        o = s.taboption('rlimit', form.Value, 'rlimit_nproc_soft', _('Number of Processes Soft Limit'));
        o.datatype = 'uinteger';

        o = s.taboption('rlimit', form.Value, 'rlimit_nproc_hard', _('Number of Processes Hard Limit'));
        o.datatype = 'uinteger';

        o = s.taboption('rlimit', form.Value, 'rlimit_address_space_soft', _('Address Space Size Soft Limit'));
        o.datatype = 'uinteger';
        o.placeholder = _('Unlimited');

        o = s.taboption('rlimit', form.Value, 'rlimit_address_space_hard', _('Address Space Size Hard Limit'));
        o.datatype = 'uinteger';
        o.placeholder = _('Unlimited');

        o = s.taboption('rlimit', form.Value, 'rlimit_data_soft', _('Heap Size Soft Limit'));
        o.datatype = 'uinteger';
        o.placeholder = _('Unlimited');

        o = s.taboption('rlimit', form.Value, 'rlimit_data_hard', _('Heap Size Hard Limit'));
        o.datatype = 'uinteger';
        o.placeholder = _('Unlimited');

        o = s.taboption('rlimit', form.Value, 'rlimit_stack_soft', _('Stack Size Soft Limit'));
        o.datatype = 'uinteger';
        o.placeholder = _('Unlimited');

        o = s.taboption('rlimit', form.Value, 'rlimit_stack_hard', _('Stack Size Hard Limit'));
        o.datatype = 'uinteger';
        o.placeholder = _('Unlimited');

        o = s.taboption('rlimit', form.Value, 'rlimit_nofile_soft', _('Number of Open Files Soft Limit'));
        o.datatype = 'uinteger';

        o = s.taboption('rlimit', form.Value, 'rlimit_nofile_hard', _('Number of Open Files Hard Limit'));
        o.datatype = 'uinteger';

        return m.render().then(function (node) {
            draw();
            poll.add(refresh, 3);
            return node;
        });
    }
});
