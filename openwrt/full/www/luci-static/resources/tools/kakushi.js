'use strict';
'require baseclass';
'require fs';
'require rpc';

/* SPDX-License-Identifier: GPL-3.0-only
 * Adapted from luci-app-nikki 1.27.0 by Joseph Mory and OpenWrt-nikki contributors.
 * https://github.com/nikkinikki-org/OpenWrt-nikki/blob/2f47af550bc2562f103b4966f494e456b0e0b931/luci-app-nikki/htdocs/luci-static/resources/tools/nikki.js
 * Modified for Kakushi / Concord by 吉住あお, 2026-12-23.
 */

const callRCInit = rpc.declare({
    object: 'rc',
    method: 'init',
    params: ['name', 'action'],
    reject: true,
    expect: { '': {} }
});

const callFileWrite = rpc.declare({
    object: 'file',
    method: 'write',
    params: ['path', 'data', 'append', 'mode'],
    nobatch: true,
    reject: true
});

function declare(method, params = []) {
    return rpc.declare({ object: 'luci.kakushi', method, params, reject: true, expect: { '': {} } });
}

const callKakushiVersion = declare('version');
const callKakushiState = declare('state');
const callKakushiDashboard = declare('dashboard');
const callKakushiImportNikki = declare('import_nikki');
const callKakushiUpdateSubscription = declare('update_subscription', ['section_id']);
const callKakushiGetIdentifiers = declare('get_identifiers');
const callKakushiDebug = declare('debug');
const callEdit = declare('edit_chunk', ['path', 'data', 'id', 'offset', 'last']);

// rpcd rc.init accepts only standard init actions. Use fixed argv for extras.
async function service(command) {
    const result = await fs.exec('/etc/init.d/kakushi', [command]);
    if (result.code !== 0)
        throw new Error(_('Service command failed. Check the app log.'));
}

function checked(result) {
    if (!result.success)
        throw new Error(_('Operation failed. Check the app log.'));
    return result;
}

const homeDir = '/etc/kakushi';
const profilesDir = `${homeDir}/profiles`;
const subscriptionsDir = `${homeDir}/subscriptions`;
const mixinFilePath = `${homeDir}/mixin.yaml`;
const runDir = `${homeDir}/run`;
const runProfilePath = `${runDir}/config.yaml`;
const providersDir = `${runDir}/providers`;
const ruleProvidersDir = `${providersDir}/rule`;
const proxyProvidersDir = `${providersDir}/proxy`;
const logDir = `/var/log/kakushi`;
const appLogPath = `${logDir}/app.log`;
const coreLogPath = `${logDir}/core.log`;
const debugLogPath = `${logDir}/debug.log`;

return baseclass.extend({
    homeDir: homeDir,
    profilesDir: profilesDir,
    subscriptionsDir: subscriptionsDir,
    mixinFilePath: mixinFilePath,
    runDir: runDir,
    runProfilePath: runProfilePath,
    ruleProvidersDir: ruleProvidersDir,
    proxyProvidersDir: proxyProvidersDir,
    appLogPath: appLogPath,
    coreLogPath: coreLogPath,
    debugLogPath: debugLogPath,

    status: function () {
        return callKakushiState();
    },

    start: function () {
        return callRCInit('kakushi', 'start');
    },

    stop: function () {
        return callRCInit('kakushi', 'stop');
    },

    pause: function () {
        return service('pause');
    },

    resume: function () {
        return service('resume');
    },

    hotReload: function () {
        return service('hot_reload');
    },

    reload: function () {
        return callRCInit('kakushi', 'reload');
    },

    restart: function () {
        return callRCInit('kakushi', 'restart');
    },

    writefile: async function (path, data) {
        data = (data != null) ? String(data) : '';
        if (path === coreLogPath || path === appLogPath)
            return callFileWrite(path, data, false, 0o600);
        const encoder = new TextEncoder();
        const decoder = new TextDecoder('utf-8', { ignoreBOM: true });
        const chunkSize = 8192;

        const bytes = encoder.encode(data);

        let id = '', position = 0;
        for(let offset = 0; offset < Math.max(1, bytes.length); offset += chunkSize) {
            const chunkStart = offset;
            const chunkEnd = Math.min(offset + chunkSize, bytes.length);
            const isLastChunk = chunkEnd === bytes.length;
            const chunkBytes = bytes.slice(chunkStart, chunkEnd);
            const chunk = decoder.decode(chunkBytes, { stream: !isLastChunk });
            const result = checked(await callEdit(path, chunk, id, position, isLastChunk));
            position += encoder.encode(chunk).length;
            if (result.offset !== position || !result.id)
                throw new Error(_('Operation failed. Check the app log.'));
            id = result.id;
        }
    },

    version: function () {
        return callKakushiVersion();
    },

    importNikki: function () {
        return callKakushiImportNikki().then(checked);
    },

    updateSubscription: function (section_id) {
        return callKakushiUpdateSubscription(section_id).then(checked);
    },

    updateDashboard: function () {
        return service('update_panel');
    },

    openDashboard: async function () {
        const reply = await callKakushiDashboard();
        let url;
        try {
            url = new URL(reply.url);
            const lan = /^(?:10\.\d+|172\.(?:1[6-9]|2\d|3[01])|192\.168)\.\d+\.\d+$/;
            if (!lan.test(url.hostname) || !/^#\/setup\?.+/.test(url.hash) ||
                reply.url !== `http://${url.hostname}:9090/ui/${url.hash}`)
                throw new Error();
        }
        catch {
            throw new Error(_('Dashboard unavailable.'));
        }
        window.open(url.href, '_blank', 'noopener,noreferrer');
    },

    getIdentifiers: function () {
        return callKakushiGetIdentifiers();
    },

    listProfiles: function () {
        return L.resolveDefault(fs.list(this.profilesDir), []).then(files =>
            files.filter(f => f.type === 'file' && /\.ya?ml$/i.test(f.name)));
    },

    listRuleProviders: function () {
        return L.resolveDefault(fs.list(this.ruleProvidersDir), []);
    },

    listProxyProviders: function () {
        return L.resolveDefault(fs.list(this.proxyProvidersDir), []);
    },

    getAppLog: function () {
        return L.resolveDefault(fs.read_direct(this.appLogPath));
    },

    getCoreLog: function () {
        return L.resolveDefault(fs.read_direct(this.coreLogPath));
    },

    clearAppLog: function () {
        return this.writefile(this.appLogPath, '');
    },

    clearCoreLog: function () {
        return this.writefile(this.coreLogPath, '');
    },

    debug: function () {
        return callKakushiDebug().then(checked);
    },
})
