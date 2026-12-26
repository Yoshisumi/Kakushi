'use strict';
'require view';
'require rpc';
'require poll';

function declare(method, params) {
	return rpc.declare({ object: 'kakushi', method, params, reject: true });
}

const status = declare('status', []);
const action = declare('action', [ 'op' ]);
const save = declare('save', [ 'device', 'enabled' ]);
const importConfig = declare('import', [ 'yaml', 'url' ]);
const uploadChunk = rpc.declare({
	object: 'kakushi', method: 'upload', params: [ 'id', 'offset', 'data', 'last' ],
	reject: true, nobatch: true
});
const dashboard = declare('dashboard', []);
const maxBytes = 1024 * 1024;
const chunkBytes = 2048;
const maxUrlBytes = 2048;

function safeDashboard(address) {
	try {
		const url = new URL(address);
		return /^(?:10\.\d+|172\.(?:1[6-9]|2\d|3[01])|192\.168)\.\d+\.\d+$/.test(url.hostname) &&
			/^#\/setup\?.+/.test(url.hash) &&
			address === `http://${url.hostname}:9090/ui/${url.hash}`;
	}
	catch (_) {
		return false;
	}
}

function row(title, fields, hint, id) {
	return E('div', { class: 'cbi-value' }, [
		E('label', { class: 'cbi-value-title', for: id }, [ title ]),
		E('div', { class: 'cbi-value-field', style: 'max-width:100%' }, [
			E('div', { style: 'display:flex;align-items:center;flex-wrap:wrap;gap:.5em' }, fields),
			hint ? E('div', { class: 'cbi-value-description' }, [ hint ]) : ''
		])
	]);
}

return view.extend({
	handleSaveApply: null,
	handleSave: null,
	handleReset: null,

	load() {
		return status().catch(() => null);
	},

	render(initial) {
		const writable = L.hasViewPermission();
		let state, pending = false, dirty = false, revision = 0;
		let job = null, message = '';
		const runtime = E('strong');
		const takeover = E('strong');
		const version = E('span');
		const profile = E('span');
		const notice = E('div', { role: 'status' });
		const failure = E('div', { class: 'alert-message error', role: 'alert' });
		const device = E('input', {
			id: 'kakushi-device', class: 'cbi-input-text', type: 'text',
			maxlength: 15, placeholder: 'br-lan', input: () => { dirty = true; }
		});
		const enabled = E('input', {
			id: 'kakushi-enabled', class: 'cbi-input-checkbox', type: 'checkbox',
			change: () => { dirty = true; }
		});
		const file = E('input', {
			type: 'file', accept: '.yaml,.yml', 'aria-label': 'YAML 文件', style: 'max-width:100%'
		});
		const link = E('input', {
			class: 'cbi-input-text', type: 'password', autocomplete: 'off',
			placeholder: 'https://…', 'aria-label': 'HTTPS 订阅地址'
		});
		const source = E('select', {
			id: 'kakushi-source', class: 'cbi-input-select', change: () => {
				file.value = link.value = '';
				draw();
			}
		}, [
			E('option', { value: 'file' }, [ 'YAML 文件' ]),
			E('option', { value: 'url' }, [ 'HTTPS 订阅' ])
		]);

		function button(label, style, request) {
			const node = E('button', {
				type: 'button', class: 'btn cbi-button cbi-button-' + style,
				click: () => { if (!node.disabled) return run(node, request); }
			}, [ label ]);
			return node;
		}

		const start = button('启动', 'apply', () => action('start'));
		const stop = button('停止', 'negative', () => action('stop'));
		const restart = button('重启', 'action', () => action('restart'));
		const pause = button('暂停接管', 'action', () => action('pause'));
		const resume = button('恢复接管', 'apply', () => action('resume'));
		const open = button('选择节点', 'action', async () => {
			const reply = await dashboard();
			if (reply.ok) {
				if (!safeDashboard(reply.url))
					return { error: '面板地址异常，请检查局域网地址和端口。' };
				window.open(reply.url, '_blank', 'noopener,noreferrer');
			}
			return reply;
		});
		const update = button('更新面板', 'action', () => action('update'));
		const store = button('保存设置', 'save', () => {
			const name = device.value.trim();
			if (!/^[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,14}$/.test(name))
				return { error: '请填写有效的 LAN 设备名，例如 br-lan。' };
			return save(name, enabled.checked);
		});
		const upload = button('导入', 'apply', async () => {
			if (source.value === 'url') {
				const address = link.value.trim();
				link.value = '';
				try {
					if (new TextEncoder().encode(address).length > maxUrlBytes)
						return { error: '订阅地址不能超过 2048 字节。' };
					if (!/^https:\/\/[^\s\\]+$/i.test(address) || new URL(address).protocol !== 'https:')
						return { error: '请填写有效的 HTTPS 订阅地址。' };
				}
				catch (_) {
					return { error: '请填写有效的 HTTPS 订阅地址。' };
				}
				return importConfig('', address);
			}

			const selected = file.files[0];
			file.value = '';
			if (!selected || !selected.size || selected.size > maxBytes)
				return { error: '请选择非空的 YAML 文件，最大 1 MiB。' };
			let bytes, yaml;
			try {
				bytes = new Uint8Array(await selected.arrayBuffer());
				yaml = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
			}
			catch (_) {
				return { error: '无法读取文件，请选择 UTF-8 编码的 YAML 文件。' };
			}
			if (!yaml.trim() || yaml.includes('\0'))
				return { error: '文件内容无效，请检查 YAML 文件。' };
			const id = Array.from(crypto.getRandomValues(new Uint8Array(16)),
				byte => byte.toString(16).padStart(2, '0')).join('');
			const count = Math.ceil(bytes.length / chunkBytes);
			for (let i = 0; i < count; i++) {
				const offset = i * chunkBytes;
				const data = btoa(String.fromCharCode(...bytes.subarray(offset, offset + chunkBytes)));
				const last = i === count - 1;
				notice.textContent = `正在上传 ${i + 1}/${count}…`;
				const reply = await uploadChunk(id, offset, data, last);
				if (!reply.ok || last) return reply;
			}
		});

		function isLocked(node) {
			if (!writable || !state || pending) return true;
			if (node === stop || node === pause) {
				if (!state.running || (node === pause && state.paused)) return true;
				if (state.transferring === true) return false;
			}
			return !!state.busy;
		}

		function draw() {
			const locked = isLocked();
			const running = state?.running;
			const paused = state?.paused;
			const online = state?.active;
			runtime.textContent = !state ? '状态未知' : running ? '运行中' : '已停止';
			takeover.textContent = !state ? '状态未知' : paused ? '已暂停' : online ? '接管中' : '未接管';
			version.textContent = state ? state.panel || '未安装' : '未知';
			profile.textContent = !state ? '未知' : state.configured ? '已导入' : '未导入';
			start.style.display = running ? 'none' : '';
			stop.style.display = restart.style.display = running ? '' : 'none';
			pause.style.display = paused ? 'none' : '';
			resume.style.display = paused ? '' : 'none';
			start.disabled = locked || running || !state.configured;
			stop.disabled = isLocked(stop);
			restart.disabled = locked || !running || !state.configured;
			pause.disabled = isLocked(pause);
			resume.disabled = locked || !running || !paused;
			open.disabled = locked || !running || !state.panel;
			update.disabled = store.disabled = upload.disabled = locked;
			device.disabled = enabled.disabled = file.disabled = source.disabled = link.disabled = locked;
			link.style.display = source.value === 'url' ? '' : 'none';
			file.style.display = source.value === 'url' ? 'none' : '';
			const error = !state ? '无法读取 Kakushi 状态，正在重新连接。' : state.error;
			if (failure.textContent !== (error || '')) failure.textContent = error || '';
			failure.style.display = error ? '' : 'none';
			const progress = job === upload ? '正在导入配置…' : job === update ? '正在更新面板…' : '后台任务进行中…';
			const feedback = pending ? '正在提交…' : state?.busy ? progress : message;
			if (notice.textContent !== feedback) notice.textContent = feedback;
			notice.style.display = feedback ? '' : 'none';
		}

		function apply(next) {
			state = typeof next?.running === 'boolean' ? next : null;
			if (state && !dirty) {
				device.value = state.device || 'br-lan';
				enabled.checked = state.enabled;
			}
			if (state && !state.busy && job) {
				message = state.error ? '' : job === upload ?
					'已导入配置，请手动重启服务或启动内核。' : '面板更新完成。';
				job = null;
			}
			draw();
		}

		async function refresh() {
			if (pending) return;
			const id = ++revision;
			const next = await status().catch(() => null);
			if (id === revision) apply(next);
		}

		async function run(node, request) {
			if (isLocked(node)) return;
			pending = true;
			revision++;
			message = '';
			draw();
			try {
				const result = await request();
				if (!result.ok)
					message = result.error || '操作失败，请检查服务状态。';
				else if (node === upload || node === update)
					job = node;
				else if (node === store) {
					dirty = false;
					message = '设置已保存。';
				}
			}
			catch (_) {
				message = '请求失败，请检查连接和操作权限。';
			}
			pending = false;
			await refresh();
		}

		apply(initial);
		poll.add(refresh, 3);
		return E('div', { class: 'cbi-map' }, [
			E('h2', {}, [ 'Kakushi' ]),
			failure, notice,
			E('div', { class: 'cbi-section' }, [
				E('h3', {}, [ '运行状态' ]),
				row('内核', [ runtime, start, restart, stop ]),
				row('网络接管', [ takeover, pause, resume ], '暂停时内核继续运行，仅新连接改为直连。'),
				row('Zashboard', [ version, open, update ], '面板通过 HTTP 连接，仅在可信局域网中使用。')
			]),
			E('div', { class: 'cbi-section' }, [
				E('h3', {}, [ '服务设置' ]),
				row('开机自启', [ enabled ], null, enabled.id),
				row('LAN 设备', [ device, store ], '仅接管所选 LAN 设备的公网 IPv4 TCP/UDP 流量，不代理路由器本机。', device.id),
				row('导入配置', [ profile, source, file, link, upload ], '文件最大 1 MiB，订阅地址最多 2048 字节。导入后需手动重启服务才能生效。', source.id)
			])
		]);
	}
});
