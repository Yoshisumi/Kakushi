'use strict';
'require form';
'require view';
'require uci';
'require fs';
'require tools.kakushi as kakushi';

/* SPDX-License-Identifier: GPL-3.0-only
 * Adapted from luci-app-nikki 1.27.0 by Joseph Mory and OpenWrt-nikki contributors.
 * https://github.com/nikkinikki-org/OpenWrt-nikki/blob/2f47af550bc2562f103b4966f494e456b0e0b931/luci-app-nikki/htdocs/luci-static/resources/view/nikki/editor.js
 * Modified for Kakushi / Concord by 吉住あお, 2026-12-23.
 */

return view.extend({
    load: function () {
        return Promise.all([
            uci.load('kakushi'),
            kakushi.listProfiles(),
            kakushi.listRuleProviders(),
            kakushi.listProxyProviders(),
        ]);
    },
    render: function (data) {
        const subscriptions = uci.sections('kakushi', 'subscription');
        const profiles = data[1];
        const ruleProviders = data[2];
        const proxyProviders = data[3];

        let m, s, o, loaded, revision = 0;

        m = new form.Map('kakushi');

        s = m.section(form.NamedSection, 'editor', 'editor', _('Editor'),
            _('Save writes the file only. Save & Apply hot reloads the selected profile after a successful write.'));

        o = s.option(form.ListValue, '_file', _('Choose File'));
        o.optional = true;

        for (const profile of profiles) {
            o.value(kakushi.profilesDir + '/' + profile.name, _('File:') + profile.name);
        };

        for (const subscription of subscriptions) {
            o.value(kakushi.subscriptionsDir + '/' + subscription['.name'] + '.yaml', _('Subscription:') + subscription['.name']);
        };

        for (const ruleProvider of ruleProviders) {
            o.value(kakushi.ruleProvidersDir + '/' + ruleProvider.name, _('Rule Provider:') + ruleProvider.name);
        };

        for (const proxyProvider of proxyProviders) {
            o.value(kakushi.proxyProvidersDir + '/' + proxyProvider.name, _('Proxy Provider:') + proxyProvider.name);
        };

        o.value(kakushi.mixinFilePath, _('File for Mixin'));
        o.value(kakushi.runProfilePath, _('Profile for Startup'));

        o.write = function (section_id, formvalue) {
            return true;
        };
        o.onchange = async function (event, section_id, value) {
            const id = ++revision;
            const editor = m.lookupOption('_file_content', section_id)[0].getUIElement(section_id);
            loaded = null;
            editor.setValue('');
            if (!value) return;
            const content = await fs.read_direct(value);
            if (id !== revision) return;
            editor.setValue(content);
            loaded = value;
        };

        o = s.option(form.TextValue, '_file_content');
        o.rows = 25;
        o.wrap = false;
        o.monospace = true;
        o.forcewrite = true;
        o.write = function (section_id, formvalue) {
            const path = m.lookupOption('_file', section_id)[0].formvalue(section_id);
            if (!loaded || loaded !== path)
                return Promise.reject(new Error(_('Select a file and wait for it to load.')));
            return kakushi.writefile(path, formvalue);
        };
        o.remove = function (section_id) {
            return this.write(section_id, '');
        };

        return m.render();
    },
    handleSaveApply: function (ev, mode) {
        return this.handleSave(ev).then(function () {
            return mode === '1' ? kakushi.restart() : kakushi.hotReload();
        });
    },
    handleReset: null
});
