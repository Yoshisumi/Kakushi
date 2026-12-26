'use strict';
'require form';
'require view';
'require uci';
'require ui';
'require tools.kakushi as kakushi';

/* SPDX-License-Identifier: GPL-3.0-only
 * Adapted from luci-app-nikki 1.27.0 by Joseph Mory and OpenWrt-nikki contributors.
 * https://github.com/nikkinikki-org/OpenWrt-nikki/blob/2f47af550bc2562f103b4966f494e456b0e0b931/luci-app-nikki/htdocs/luci-static/resources/view/nikki/profile.js
 * Modified for Kakushi / Concord by 吉住あお, 2026-12-23.
 */

return view.extend({
    load: function () {
        return Promise.all([
            uci.load('kakushi')
        ]);
    },
    render: function (data) {
        let m, s, o, so;

        m = new form.Map('kakushi');

        s = m.section(form.NamedSection, 'config', 'config', _('Profile'),
            _('Upload the original Mihomo YAML or add a subscription. Kakushi converts it automatically. Select the profile in App Config before starting or hot reloading Concord.'));

        o = s.option(form.FileUpload, '_upload_profile', _('Upload Profile'));
        o.browser = true;
        o.enable_download = true;
        o.root_directory = kakushi.profilesDir;
        o.write = function (section_id, formvalue) {
            return true;
        };

        if (L.hasViewPermission()) {
            o = s.option(form.Button, '_import_nikki');
            o.inputstyle = 'action';
            o.inputtitle = _('Import from Nikki');
            o.onclick = async function () {
                if (!L.hasViewPermission() || !window.confirm(_('Copy the original profile selected in local Nikki to nikki-import.yaml? This replaces any previous copy in Kakushi.')))
                    return;
                try {
                    await kakushi.importNikki();
                    ui.addNotification(null, E('p', {}, [_('Profile imported. Select nikki-import.yaml in App Config.')]), 'info');
                }
                catch {
                    ui.addNotification(null, E('p', {}, [_('Import failed. Check that Nikki has a local profile selected.')]), 'error');
                }
            };
        }

        s = m.section(form.GridSection, 'subscription', _('Subscription'));
        s.addremove = true;
        s.anonymous = false;
        s.sortable = true;
        s.modaltitle = _('Edit Subscription');
        s.handleRemove = function (section_id, ev) {
            for (const header of uci.sections('kakushi', 'subscription_header')) {
                if (header.subscription === section_id) {
                    uci.remove('kakushi', header['.name']);
                }
            }
            return this.super('handleRemove', [section_id, ev]);
        };

        o = s.option(form.Value, 'used', _('Used'));
        o.modalonly = false;
        o.optional = true;
        o.readonly = true;

        o = s.option(form.Value, 'total', _('Total'));
        o.modalonly = false;
        o.optional = true;
        o.readonly = true;

        o = s.option(form.Value, 'expire', _('Expire At'));
        o.modalonly = false;
        o.optional = true;
        o.readonly = true;

        o = s.option(form.Value, 'update', _('Update At'));
        o.modalonly = false;
        o.optional = true;
        o.readonly = true;

        o = s.option(form.Button, 'update_subscription');
        o.editable = true;
        o.inputstyle = 'positive';
        o.inputtitle = _('Update');
        o.modalonly = false;
        o.onclick = function (_, section_id) {
            return kakushi.updateSubscription(section_id);
        };

        o = s.option(form.Value, 'info_url', _('Subscription Info Url'));
        o.password = true;
        o.modalonly = true;

        o = s.option(form.Value, 'url', _('Subscription Url'));
        o.password = true;
        o.modalonly = true;
        o.rmempty = false;

        o = s.option(form.Value, 'user_agent', _('User Agent'));
        o.default = 'clash';
        o.modalonly = true;
        o.rmempty = false;
        o.value('clash');
        o.value('clash.meta');
        o.value('mihomo');

        o = s.option(form.ListValue, 'prefer', _('Prefer'));
        o.default = 'remote';
        o.modalonly = true;
        o.rmempty = false;
        o.value('remote', _('Remote'));
        o.value('local', _('Local'));

        o = s.option(form.SectionValue, '_headers', form.TableSection, 'subscription_header', _('Headers'));
        o.modalonly = true;
        o.subsection.addremove = true;
        o.subsection.anonymous = true;
        o.subsection.sortable = true;
        o.subsection.filter = function (section_id) {
            const subscription = uci.get('kakushi', section_id, 'subscription');
            return !subscription || subscription === this.parentoption.section.section;
        };
        o.parse = function (section_id) {
            for (const header_section of this.subsection.cfgsections()) {
                uci.set('kakushi', header_section, 'subscription', section_id);
            }
            return this.subsection.parse(section_id);
        };

        so = o.subsection.option(form.Value, 'name', _('Header Name'));
        so.rmempty = false;

        so = o.subsection.option(form.Value, 'value', _('Header Value'));
        so.password = true;
        so.rmempty = false;

        so = o.subsection.option(form.Flag, 'for_info', _('Use for Subscription Info'));
        so.default = '1';
        so.rmempty = false;

        so = o.subsection.option(form.Flag, 'for_content', _('Use for Subscription Content'));
        so.default = '1';
        so.rmempty = false;

        return m.render();
    }
});
