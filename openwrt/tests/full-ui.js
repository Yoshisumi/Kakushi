'use strict';

// node openwrt/tests/full-ui.js — exercise the LuCI views without a router.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const read = file => readFileSync(path.join(__dirname, '../full', file), 'utf8');
const js = file => read(`www/luci-static/resources/${file}.js`);
const pages = ['app', 'profile', 'mixin', 'proxy', 'editor', 'log'];

async function page(name, writable = true) {
	const calls = [], buttons = [], messages = [], windows = [], polls = [], fields = [], tabs = [];
	const state = { running: true, active: true, paused: false };
	const handlers = {
		version: () => ({ app: 'test', core: 'Concord' }),
		state: () => ({ ...state }),
		init: (service, op) => {
			assert.equal(service, 'kakushi');
			state.running = state.active = op !== 'stop';
			state.paused = false;
		},
		exec: (file, [op]) => {
			assert.equal(file, '/etc/init.d/kakushi');
			if (op === 'pause' || op === 'resume') {
				state.paused = op === 'pause';
				state.active = !state.paused;
			}
			return { code: 0 };
		},
		get_identifiers: () => ({ users: ['lan-user'], groups: ['lan-group'], cgroups: ['services/test'] }),
		update_subscription: () => ({ success: true }),
		import_nikki: () => ({ success: true }),
		debug: () => ({ success: true }),
		write: () => ({}),
		edit_chunk: (file, data, id, offset) => ({ success: true, id: '123', offset: offset + Buffer.byteLength(data) }),
		read: () => ''
	};
	const rpc = {
		declare(spec) {
			const { method, object } = spec;
			assert.equal(object, method === 'init' ? 'rc' : method === 'write' ? 'file' : 'luci.kakushi');
			assert.equal(spec.reject, true);
			if (method === 'write') assert.equal(spec.nobatch, true);
			return async (...args) => {
				if (!['state', 'version', 'get_identifiers'].includes(method)) calls.push([method, ...args]);
				return handlers[method](...args);
			};
		}
	};
	const fs = {
		async exec(file, args) {
			calls.push(['exec', ...args]);
			return handlers.exec(file, args);
		},
		async list() {
			return [{ type: 'file', name: 'local.yaml' }, { type: 'directory', name: 'skip.yaml' }];
		},
		async read_direct(file) { return handlers.read(file); }
	};
	function E(tag, attrs, content = []) {
		const node = { tag, ...attrs, textContent: content.join(''), style: {} };
		if (tag === 'button') buttons.push(node);
		return node;
	}
	const window = {
		location: { hostname: 'router.lan' }, confirm: () => false,
		open: (...args) => windows.push(args)
	};
	const L = {
		bind: (fn, self) => fn.bind(self),
		hasViewPermission: () => writable,
		resolveDefault: (promise, fallback) => promise.catch(() => fallback)
	};
	const uci = {
		async load(pkg) { assert.equal(pkg, 'kakushi'); },
		sections(pkg, type) {
			assert.equal(pkg, 'kakushi');
			return type === 'subscription' ? [{ '.name': 'remote' }] : [];
		}
	};
	class Section {
		constructor(id) { this.id = id; }
		tab(id) { tabs.push(id); }
		taboption(tab, ...args) { return this.option(...args); }
		option(type, key, title, description) {
			const field = {
				section: this.id, title, description,
				key, type, choices: [], depends() {}, value(item) { this.choices.push(item); },
				getUIElement() { return this; }, setValue(value) { this.content = value; },
				formvalue() { return this.content; }
			};
			if (type === 'SectionValue') field.subsection = new Section();
			fields.push(field);
			return field;
		}
	}
	const field = key => fields.find(f => f.key === key);
	const form = { Map: class {
		constructor(pkg, title) {
			assert.equal(pkg, 'kakushi');
			this.title = title;
			this.readonly = !writable;
		}
		section(type, id) { return new Section(id); }
		lookupOption(key) { return [field(key)]; }
		async render() {
			for (const option of fields) option.renderWidget?.();
			return this;
		}
	} };
	for (const id of ['NamedSection', 'TableSection', 'GridSection', 'Flag', 'Value', 'ListValue',
		'SectionValue', 'DummyValue', 'DynamicList', 'TextValue', 'FileUpload', 'Button']) form[id] = id;
	const modules = {
		baseclass: { extend: obj => obj }, view: { extend: obj => obj },
		network: { getHostHints: () => ({ hosts: {} }), getNetworks: () => ['loopback', 'lan'].map(n => ({ getName: () => n })) },
		ui: { addNotification: (_, node, level) => messages.push([level, node.textContent]) },
		poll: { add: fn => polls.push(fn) }, rpc, fs, form, uci, L, E, window, _: text => text
	};
	const load = file => new Function(...Object.keys(modules), js(file))(...Object.values(modules));
	const tools = modules.kakushi = load('tools/kakushi');
	const app = load(`view/kakushi/${name}`);
	const map = await app.render(await app.load());
	const button = label => buttons.find(b => b.textContent === label);
	return {
		app, map, calls, handlers, state, windows, window, tools, tabs, field, messages, button,
		click: label => button(label).click(), tick: () => Promise.all(polls.map(fn => fn()))
	};
}

test('Kakushi 菜单挂载上游六页、保留 GPL 和固定源码出处', () => {
	const menu = JSON.parse(read('usr/share/luci/menu.d/luci-app-kakushi.json'));
	const base = 'admin/services/kakushi';
	assert.equal(menu[base].title, 'Kakushi');
	assert.equal(menu[`${base}/config`].title, 'App Config');
	assert.equal(menu[base].action.type, 'firstchild');
	assert.deepEqual(menu[base].depends, { acl: ['luci-app-kakushi'], uci: { kakushi: true } });
	for (const [i, name] of pages.entries()) {
		const child = menu[`${base}/${i ? name : 'config'}`];
		assert.equal(child.order, (i + 1) * 10);
		assert.deepEqual(child.action, { type: 'view', path: `kakushi/${name}` });
	}
	for (const file of ['tools/kakushi', ...pages.map(p => `view/kakushi/${p}`)]) {
		const code = js(file);
		assert.match(code, /GPL-3\.0-only[\s\S]+Joseph Mory[\s\S]+OpenWrt-nikki\/blob\/2f47af55/);
		assert.doesNotMatch(code, /luci\.nikki|tools\.nikki|\/etc\/nikki|console\.log|GOMAXPROCS|GOMEMLIMIT|env_disable_quic_go/);
	}
});

test('URL Test 手选为全局开关，默认关闭且明确保存关闭值', async () => {
	const pin = (await page('app')).field('urltest_pin');
	assert.ok(pin);
	assert.equal(pin.section, 'config');
	assert.equal(pin.type, 'Flag');
	assert.equal(pin.default, '0');
	assert.equal(pin.rmempty, false);
	const config = read('etc/config/kakushi').split(/^config /m).find(s => s.startsWith("config 'config'"));
	assert.match(config, /^\s*option 'urltest_pin' '0'$/m);
	for (const lang of ['zh_Hans', 'zh_Hant', 'ru', 'es']) {
		const po = read(`../po/${lang}.po`);
		for (const text of [pin.title, pin.description])
			assert.ok(po.includes(`msgid "${text}"\nmsgstr "`) && !po.includes(`msgid "${text}"\nmsgstr ""`), lang);
	}
});

test('实际 RPC、ACL 和 init 命令与界面一致', () => {
	const acl = JSON.parse(read('usr/share/rpcd/acl.d/luci-app-kakushi.json'))['luci-app-kakushi'];
	const rpc = read('usr/share/rpcd/ucode/luci.kakushi');
	const service = read('etc/init.d/kakushi');
	for (const [, method] of js('tools/kakushi').matchAll(/= declare\('(\w+)'/g)) {
		const scope = ['version', 'state', 'get_identifiers'].includes(method) ? 'read' : 'write';
		assert.ok(acl[scope].ubus['luci.kakushi'].includes(method), method);
		assert.match(rpc, new RegExp(`^\\s*${method}:\\s*\\{`, 'm'));
	}
	assert.ok(acl.write.ubus.rc.includes('init') && acl.write.ubus.file.includes('exec'));
	for (const action of ['pause', 'resume', 'hot_reload', 'update_panel']) {
		assert.ok(acl.write.file[`/etc/init.d/kakushi ${action}`].includes('exec'));
		assert.match(service, new RegExp(`^extra_command ['"]?${action}['"]? `, 'm'));
	}
});

test('应用页加载本地文件、订阅与 procd 限制，区分暂停、热重载、服务重载和重启', async () => {
	const p = await page('app');
	assert.equal(p.map.title, 'Kakushi for OpenWrt');
	assert.deepEqual(p.field('profile').choices, ['file:local.yaml', 'subscription:remote']);
	assert.ok(p.field('rlimit_nofile_soft') && p.field('scheduled_restart') && p.field('core_only'));
	assert.equal(p.field('device').validate('main', 'br-lan.3'), true);
	assert.notEqual(p.field('device').validate('main', 'bad/name'), true);
	assert.ok(p.button('Resume').disabled);
	await p.click('Pause');
	assert.ok(p.state.running && p.state.paused && p.button('Pause').disabled);
	await p.click('Hot Reload');
	assert.ok(p.state.paused);
	await p.click('Resume');
	await p.click('Reload Service');
	await p.click('Restart Service');
	await p.click('Stop');
	assert.ok(p.button('Hot Reload').disabled && p.button('Open Dashboard').disabled);
	await p.click('Start');
	await p.click('Update Dashboard');
	assert.deepEqual(p.calls, [
		['exec', 'pause'], ['exec', 'hot_reload'], ['exec', 'resume'],
		['init', 'kakushi', 'reload'], ['init', 'kakushi', 'restart'],
		['init', 'kakushi', 'stop'], ['init', 'kakushi', 'start'], ['exec', 'update_panel']
	]);
});

test('只读、状态断线和重复点击均阻止服务操作，失败消息不含命令输出', async () => {
	const ro = await page('app', false);
	for (const label of ['Hot Reload', 'Pause', 'Update Dashboard', 'Stop', 'Open Dashboard'])
		await ro.click(label);
	assert.deepEqual(ro.calls, []);
	const p = await page('app');
	p.handlers.state = () => { throw Error('offline'); };
	await p.tick();
	await p.click('Stop');
	assert.deepEqual(p.calls, []);
	p.handlers.state = () => p.state;
	await p.tick();
	p.handlers.exec = () => ({ code: 1, stderr: 'private' });
	await Promise.all([p.click('Hot Reload'), p.click('Stop')]);
	assert.deepEqual(p.calls, [['exec', 'hot_reload']]);
	assert.equal(p.messages[0][0], 'error');
	assert.doesNotMatch(JSON.stringify(p.messages), /private/);
});

test('面板由 dashboard RPC 提供，隔离窗口并拒绝可疑地址', async () => {
	const p = await page('app');
	const url = 'http://192.168.1.1:9090/ui/#/setup?test=1';
	for (const bad of ['', 'javascript:void(0)', 'https://outside.invalid/ui/', 'http://router.lan/ui/?key=x',
		'http://user@router.lan/ui/', 'http://router.lan/admin/', url.replace(':9090', ':19876')]) {
		p.handlers.dashboard = () => ({ url: bad });
		await p.click('Open Dashboard');
	}
	assert.deepEqual(p.windows, []);
	p.handlers.dashboard = () => ({ url });
	await p.click('Open Dashboard');
	assert.deepEqual(p.windows, [[url, '_blank', 'noopener,noreferrer']]);
	assert.ok(p.calls.every(([method]) => method === 'dashboard'));
	assert.doesNotMatch(JSON.stringify(p.messages), /setup|outside\.invalid/);
});

test('原始 YAML 文件管理、订阅更新及带确认的本机 Nikki 导入', async () => {
	assert.equal((await page('profile', false)).field('_import_nikki'), undefined);
	const p = await page('profile');
	const browser = p.field('_upload_profile');
	assert.ok(browser.browser && browser.enable_download);
	assert.equal(browser.root_directory, '/etc/kakushi/profiles');
	for (const key of ['url', 'info_url', 'value']) assert.ok(p.field(key).password);
	assert.ok(p.field('user_agent').choices.includes('mihomo'));
	const copy = p.field('_import_nikki');
	await copy.onclick();
	assert.equal(p.calls.length, 0);
	p.window.confirm = () => true;
	await copy.onclick();
	assert.match(p.messages[0][1], /nikki-import\.yaml/);
	await p.field('update_subscription').onclick(null, 'remote');
	assert.deepEqual(p.calls, [['import_nikki'], ['update_subscription', 'remote']]);
	p.handlers.import_nikki = () => ({ success: false });
	await copy.onclick();
	assert.equal(p.messages.at(-1)[0], 'error');
	p.handlers.update_subscription = () => ({ success: false });
	await assert.rejects(p.tools.updateSubscription('remote'));
});

test('混入和代理设置保留上游各标签、模式、访问控制和动态选项', async () => {
	const m = await page('mixin');
	assert.deepEqual(m.tabs, ['general', 'external_control', 'inbound', 'tun', 'dns', 'sniffer', 'rule', 'geox', 'mixin_file_content']);
	assert.ok(m.field('api_secret').password && m.field('password').password);
	assert.equal(m.field('file_path').root_directory, '/etc/kakushi/run/providers/rule');
	const p = await page('proxy');
	assert.deepEqual(p.tabs, ['proxy', 'router', 'lan', 'bypass', 'misc']);
	assert.deepEqual(p.field('tcp_mode').choices, ['redirect', 'tproxy', 'tun']);
	assert.deepEqual(p.field('udp_mode').choices, ['tproxy', 'tun']);
	assert.deepEqual(p.field('lan_inbound_interface').choices, ['lan']);
	assert.deepEqual(p.field('cgroup').choices, ['services/test']);
	assert.ok(p.field('_router_access_control').subsection.sortable && p.field('_lan_access_control').subsection.sortable);
});

test('编辑器仅写已加载文件，分块保留 UTF-8 与 BOM；保存失败不重载', async () => {
	const p = await page('editor');
	const file = p.field('_file'), text = p.field('_file_content');
	const name = '/etc/kakushi/profiles/local.yaml';
	assert.ok(file.choices.includes(name) && file.choices.includes('/etc/kakushi/run/config.yaml'));
	file.content = name;
	await assert.rejects(text.remove('editor'));
	await file.onchange(null, 'editor', name);
	const yaml = '\ufeff' + 'a'.repeat(8188) + '文\n';
	await text.write('editor', yaml);
	assert.equal(p.calls.length, 2);
	assert.equal(p.calls.map(([method, target, chunk, id, offset, last], i) => {
		assert.deepEqual([method, target, id, offset, last], ['edit_chunk', name, i ? '123' : '', i ? 8191 : 0, !!i]);
		return chunk;
	}).join(''), yaml);
	p.calls.length = 0;
	p.app.handleSave = () => Promise.reject(Error('failed'));
	await assert.rejects(p.app.handleSaveApply(null, '0'));
	assert.deepEqual(p.calls, []);
	p.app.handleSave = () => Promise.resolve();
	await p.app.handleSaveApply(null, '0');
	assert.deepEqual(p.calls, [['exec', 'hot_reload']]);
});

test('日志标签、轮询、清除和诊断下载确认', async () => {
	const p = await page('log');
	assert.deepEqual(p.tabs, ['log_config', 'app_log', 'core_log', 'debug_log']);
	p.handlers.read = file => path.basename(file);
	await p.tick();
	assert.equal(p.field('_app_log').content, 'app.log');
	assert.equal(p.field('_core_log').content, 'core.log');
	await p.field('_generate_download_debug_log').onclick();
	assert.deepEqual(p.calls, []);
	await p.field('clear_core_log').onclick(null, 'log');
	assert.deepEqual(p.calls, [['write', '/var/log/kakushi/core.log', '', false, 0o600]]);
});
