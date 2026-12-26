'use strict';

// node openwrt/tests/ui.js — no browser, router or third-party packages needed.
const assert = require('node:assert/strict');
const { test } = require('node:test');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const read = name => readFileSync(path.join(__dirname, '../root', name), 'utf8');
const view = new Function('view', 'rpc', 'poll', 'E', 'L', 'window', 'crypto',
	read('www/luci-static/resources/view/kakushi.js'));

async function page(overrides = {}, writable = true) {
	const state = {
		running: true, active: true, paused: false, enabled: true, device: 'br-lan',
		configured: true, panel: 'v1', busy: false, error: '', ...overrides
	};
	const calls = [], windows = [], nodes = [];
	const handlers = {
		status: () => ({ ...state }),
		action(op) {
			if (op === 'update') state.busy = true;
			else {
				state.running = op !== 'stop';
				state.paused = op === 'pause';
				state.active = state.running && !state.paused;
			}
			return { ok: true };
		},
		save(device, enabled) {
			Object.assign(state, { device, enabled });
			return { ok: true };
		},
		import() { state.busy = true; return { ok: true }; },
		upload(id, offset, data, last) {
			if (last) state.busy = true;
			return { ok: true };
		}
	};
	const rpc = {
		declare({ object, method, params, reject, nobatch }) {
			assert.equal(object, 'kakushi');
			assert.equal(reject, true);
			if (method === 'upload') assert.equal(nobatch, true);
			assert.deepEqual(params, {
				status: [], action: [ 'op' ], save: [ 'device', 'enabled' ],
				import: [ 'yaml', 'url' ], upload: [ 'id', 'offset', 'data', 'last' ], dashboard: []
			}[method]);
			return async (...args) => {
				if (method !== 'status') calls.push([ method, ...args ]);
				return handlers[method](...args);
			};
		}
	};
	function E(tag, attrs = {}, children = []) {
		const node = {
			...attrs, tag, style: {}, files: [], value: tag === 'select' ? children[0].value : '',
			textContent: children.filter(c => typeof c === 'string').join('')
		};
		nodes.push(node);
		return node;
	}
	let tick, sequence = 0;
	const crypto = {
		getRandomValues(bytes) {
			assert.ok(bytes instanceof Uint8Array);
			assert.equal(bytes.length, 16);
			return bytes.fill(0xab).fill(sequence++, 0, 1);
		}
	};
	const app = view({ extend: v => v }, rpc, { add: fn => { tick = fn; } }, E,
		{ hasViewPermission: () => writable }, { open: (...args) => windows.push(args) }, crypto);
	app.render(await app.load());
	const button = label => nodes.find(n => n.tag === 'button' && n.textContent === label);
	return {
		state, calls, windows, handlers, tick, button, click: name => button(name).click(),
		input: type => nodes.find(n => n.type === type),
		source: nodes.find(n => n.tag === 'select'),
		text: () => nodes.filter(n => n.style.display !== 'none').map(n => n.textContent).join(' ')
	};
}

test('服务菜单与最小权限 ACL', () => {
	const menu = JSON.parse(read('usr/share/luci/menu.d/luci-app-kakushi.json'))['admin/services/kakushi'];
	assert.deepEqual(menu.action, { type: 'view', path: 'kakushi' });
	assert.deepEqual(menu.depends.acl, [ 'luci-app-kakushi' ]);
	const acl = JSON.parse(read('usr/share/rpcd/acl.d/luci-app-kakushi.json'))['luci-app-kakushi'];
	assert.deepEqual(acl.read, { ubus: { kakushi: [ 'status' ] } });
	assert.deepEqual(acl.write, { ubus: { kakushi: [ 'action', 'save', 'import', 'upload', 'dashboard' ] } });
});

test('启动、暂停、恢复、重启、停止；暂停保持内核和节点选择可用', async () => {
	const p = await page({ running: false, active: false });
	assert.ok(p.button('选择节点').disabled);
	await p.click('启动');
	await p.click('暂停接管');
	assert.match(p.text(), /运行中.*已暂停/);
	assert.equal(p.button('选择节点').disabled, false);
	await p.click('恢复接管');
	assert.match(p.text(), /接管中/);
	await p.click('重启');
	await p.click('停止');
	assert.match(p.text(), /已停止.*未接管/);
	assert.deepEqual(p.calls, [ 'start', 'pause', 'resume', 'restart', 'stop' ].map(op => [ 'action', op ]));
});

test('读权限、缺少配置、轮询中断与恢复', async () => {
	const ro = await page({}, false);
	ro.input('file').files = [ new Blob([ 'test: true' ]) ];
	assert.ok(ro.input('file').disabled && ro.button('导入').disabled);
	for (const label of [ '停止', '暂停接管', '更新面板', '选择节点', '保存设置', '导入' ])
		await ro.click(label);
	assert.deepEqual(ro.calls, []);
	const p = await page({ running: false, active: false, configured: false });
	assert.ok(p.button('启动').disabled);
	p.handlers.status = () => { throw Error('internal'); };
	await p.tick();
	assert.match(p.text(), /无法读取/);
	assert.ok(p.button('导入').disabled);
	p.handlers.status = () => ({ ...p.state, configured: true });
	await p.tick();
	assert.equal(p.button('启动').disabled, false);
});

test('轮询保留未保存设置，保存传递设备名与布尔值', async () => {
	const p = await page({ device: '' });
	const device = p.input('text'), enabled = p.input('checkbox');
	assert.equal(device.value, 'br-lan');
	device.value = 'bad/name';
	device.input();
	await p.click('保存设置');
	assert.deepEqual(p.calls, []);
	device.value = 'br-guest.5';
	enabled.checked = false;
	enabled.change();
	await p.tick();
	await p.click('保存设置');
	assert.deepEqual(p.calls, [ [ 'save', 'br-guest.5', false ] ]);
	assert.match(p.text(), /设置已保存/);
});

test('异步更新使用轮询，阻止并发提交并显示失败原因', async () => {
	const p = await page({ panel: '' });
	assert.ok(p.button('选择节点').disabled);
	await Promise.all([ p.click('更新面板'), p.click('更新面板') ]);
	await p.click('暂停接管');
	assert.deepEqual(p.calls, [ [ 'action', 'update' ] ]);
	assert.match(p.text(), /正在更新面板/);
	Object.assign(p.state, { busy: false, error: '下载失败' });
	await p.tick();
	assert.match(p.text(), /下载失败/);
	assert.doesNotMatch(p.text(), /面板更新完成/);
	await p.click('更新面板');
	Object.assign(p.state, { panel: 'v2', busy: false, error: '' });
	await p.tick();
	assert.match(p.text(), /面板更新完成/);
	assert.match(p.text(), /v2/);
	assert.equal(p.button('选择节点').disabled, false);
});

test('下载订阅或更新面板时只放行暂停和停止，提交中禁止重复操作', async () => {
	for (const job of [ '导入', '更新面板' ]) {
		const p = await page();
		if (job === '导入') {
			p.source.value = 'url';
			p.source.change();
			p.input('password').value = 'https://example.invalid/config';
		}
		await p.click(job);
		assert.ok(p.button('暂停接管').disabled && p.button('停止').disabled);
		p.state.transferring = true;
		await p.tick();
		for (const label of [ '启动', '重启', '恢复接管', '选择节点', '更新面板', '保存设置', '导入' ]) {
			assert.ok(p.button(label).disabled, label);
			await p.click(label);
		}
		assert.equal(p.calls.length, 1);
		assert.equal(p.button('暂停接管').disabled, false);
		assert.equal(p.button('停止').disabled, false);
		const pause = p.click('暂停接管');
		assert.ok(p.button('暂停接管').disabled && p.button('停止').disabled);
		await p.click('停止');
		await pause;
		assert.deepEqual(p.calls.slice(1), [ [ 'action', 'pause' ] ]);
		assert.ok(p.button('暂停接管').disabled && p.button('恢复接管').disabled);
		assert.equal(p.button('停止').disabled, false);
		await p.click('停止');
		assert.deepEqual(p.calls.slice(1), [ [ 'action', 'pause' ], [ 'action', 'stop' ] ]);
		assert.ok(p.button('暂停接管').disabled && p.button('停止').disabled);
		assert.match(p.text(), job === '导入' ? /正在导入配置/ : /正在更新面板/);
	}
});

test('普通忙碌或只读时禁止暂停和停止', async () => {
	for (const p of [
		await page({ busy: true }),
		await page({ busy: true, transferring: false }),
		await page({ busy: true, transferring: true }, false)
	]) {
		for (const label of [ '暂停接管', '停止' ]) {
			assert.ok(p.button(label).disabled);
			await p.click(label);
		}
		assert.deepEqual(p.calls, []);
	}
});

test('空文件、空白、NUL、非法 UTF-8 和超过 1 MiB 的文件均不上传', async () => {
	const p = await page();
	for (const contents of [ '', ' \n', 'a\0b', Uint8Array.of(0xc3, 0x28), 'a'.repeat(1024 * 1024 + 1) ]) {
		p.input('file').files = [ new Blob([ contents ]) ];
		await p.click('导入');
		assert.equal(p.calls.length, 0);
	}
});

test('所有文件按原始字节分块，跨块 UTF-8 和 BOM 可完整重组，每次上传使用新 ID', async () => {
	const p = await page();
	for (const [ index, yaml ] of [ 'x', 'a'.repeat(2048), '\ufeff' + 'a'.repeat(2044) + '字' ].entries()) {
		const bytes = Buffer.from(yaml);
		p.input('file').files = [ new Blob([ bytes ]) ];
		await p.click('导入');
		assert.equal(p.calls.length, Math.ceil(bytes.length / 2048));
		const chunks = p.calls.map(([ method, id, offset, data, last ], i) => {
			assert.equal(method, 'upload');
			assert.equal(id, `0${index}` + 'ab'.repeat(15));
			assert.equal(offset, i * 2048);
			assert.equal(last, i === p.calls.length - 1);
			const chunk = bytes.subarray(offset, offset + 2048);
			assert.equal(data, chunk.toString('base64'));
			return Buffer.from(data, 'base64');
		});
		assert.deepEqual(Buffer.concat(chunks), bytes);
		p.calls.length = 0;
		p.state.busy = false;
		await p.tick();
	}
});

test('1 MiB 分为 512 块，配置不回显，导入成功后不自动重启', async () => {
	const p = await page();
	const file = p.input('file');
	const yaml = 'name: ' + 'a'.repeat(1024 * 1024 - 6);
	file.files = [ new Blob([ yaml ]) ];
	await p.click('导入');
	assert.equal(p.calls.length, 512);
	assert.ok(p.calls.every(([ method, , offset, , last ], i) =>
		method === 'upload' && offset === i * 2048 && last === (i === 511)));
	assert.match(p.text(), /正在导入配置/);
	p.state.busy = false;
	await p.tick();
	assert.match(p.text(), /已导入配置，请手动重启/);
	assert.doesNotMatch(p.text(), /name: /);
	assert.equal(p.calls.length, 512);
});

test('串行等待每块确认，显示进度，拒绝或断线后立即中止', async () => {
	for (const disconnect of [ false, true ]) {
		const p = await page();
		p.input('file').files = [ new Blob([ 'a'.repeat(4097) ]) ];
		let started;
		const first = new Promise(resolve => { started = resolve; });
		p.handlers.upload = (id, offset) => {
			if (!offset) return new Promise(resolve => { started(resolve); });
			if (disconnect) throw Error('private');
			return { ok: false, error: '分块被拒绝' };
		};
		const task = p.click('导入');
		const confirm = await first;
		await p.tick();
		await p.click('导入');
		assert.equal(p.calls.length, 1);
		assert.match(p.text(), /正在上传.*1\/3/);
		confirm({ ok: true });
		await task;
		assert.equal(p.calls.length, 2);
		assert.match(p.text(), disconnect ? /请求失败/ : /分块被拒绝/);
		assert.doesNotMatch(p.text(), /private|正在上传|正在导入|已导入配置/);
		assert.equal(p.button('导入').disabled, false);
	}
});

test('末块被拒绝时不进入后台导入状态', async () => {
	const p = await page();
	p.handlers.upload = () => ({ ok: false, error: '提交失败' });
	p.input('file').files = [ new Blob([ 'test: true' ]) ];
	await p.click('导入');
	await p.tick();
	assert.match(p.text(), /提交失败/);
	assert.doesNotMatch(p.text(), /正在导入|已导入配置/);
});

test('异步导入错误不误报成功；服务拒绝操作时显示原因', async () => {
	const p = await page();
	p.input('file').files = [ new Blob([ 'test: true' ]) ];
	await p.click('导入');
	Object.assign(p.state, { busy: false, error: '配置校验失败' });
	await p.tick();
	assert.match(p.text(), /配置校验失败/);
	assert.doesNotMatch(p.text(), /已导入配置，请手动重启/);
	p.handlers.action = () => ({ ok: false, error: '暂停失败' });
	await p.click('暂停接管');
	assert.match(p.text(), /暂停失败/);
});

test('订阅按 UTF-8 限制为 2048 字节，继续使用 import', async () => {
	const p = await page();
	p.source.value = 'url';
	p.source.change();
	const prefix = 'https://example.invalid/';
	const address = prefix + 'a'.repeat(2048 - prefix.length - 3) + '字';
	const link = p.input('password');
	link.value = address + 'a';
	await p.click('导入');
	assert.deepEqual(p.calls, []);
	assert.equal(link.value, '');
	link.value = address;
	await p.click('导入');
	assert.deepEqual(p.calls, [ [ 'import', '', address ] ]);
	assert.match(p.text(), /正在导入配置/);
});

test('订阅只接受 HTTPS，提交后清空输入，异常不回显', async () => {
	const p = await page();
	p.source.value = 'url';
	p.source.change();
	const link = p.input('password');
	link.value = 'http://example.invalid/config';
	await p.click('导入');
	assert.deepEqual(p.calls, []);
	const address = 'https://example.invalid/config';
	link.value = address;
	p.handlers.import = () => { throw Error(address); };
	await p.click('导入');
	assert.deepEqual(p.calls, [ [ 'import', '', address ] ]);
	assert.equal(link.value, '');
	assert.doesNotMatch(p.text(), /example\.invalid/);
	assert.match(p.text(), /请求失败/);
});

test('面板仅允许指定私网地址、端口、路径和片段，隔离新标签页', async () => {
	const p = await page();
	const url = 'http://192.168.1.1:9090/ui/#/setup?test=1';
	for (const bad of [
		'javascript:void(0)', 'http://[::1', url.replace('192.168.1.1', '192.168.1.1.invalid'),
		url.replace('192.168.1.1', '172.32.0.1'), url.replace('192.168.1.1', 'x@10.0.0.1'),
		url.replace(':9090', ':19876'), url.replace(':9090', ':80'),
		url.replace('/ui/', '/'), url.replace('#', '?q=1#'),
		url.split('#')[0]
	]) {
		p.handlers.dashboard = () => ({ ok: true, url: bad });
		await p.click('选择节点');
	}
	assert.deepEqual(p.windows, []);
	p.handlers.dashboard = () => ({ ok: true, url });
	await p.click('选择节点');
	assert.deepEqual(p.windows, [ [ url, '_blank', 'noopener,noreferrer' ] ]);
	assert.doesNotMatch(p.text(), /setup\?/);
});

test('操作前发出的旧轮询响应不会覆盖新状态', async () => {
	const p = await page();
	const original = p.handlers.status;
	let finish;
	p.handlers.status = () => new Promise(resolve => { finish = resolve; });
	const old = p.tick();
	p.handlers.status = original;
	await p.click('暂停接管');
	finish({ ...p.state, paused: false, active: true });
	await old;
	assert.match(p.text(), /已暂停/);
});
