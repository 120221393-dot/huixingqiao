/* 汇星桥 · SillyTavern Provider 扩展
 *
 * 把「汇星桥」（Android 本地 Gemini 多渠道网关）注册成 Chat Completion 源里的一个具名 Provider：
 * 端点、模型发现、鉴权方式都已预置，用户只需选它、填本地 API Key、点 Connect。
 *
 * 依赖 SillyTavern 1.20.0+ 的 customProviders API v1。
 */

const PROVIDER_ID = 'huixingqiao';
const DEFAULT_BASE_URL = 'http://127.0.0.1:18080/v1';

/** 模型 ID 末尾可追加的思考等级后缀（网关按后缀切换思考等级）。 */
const THINKING_SUFFIXES = ['-minimal', '-low', '-medium', '-high', '-xhigh'];
const THINKING_LEVELS = [
    { value: '', label: '默认（不加后缀）' },
    { value: 'minimal', label: 'minimal · 最低' },
    { value: 'low', label: 'low · 低' },
    { value: 'medium', label: 'medium · 中' },
    { value: 'high', label: 'high · 高' },
    { value: 'xhigh', label: 'xhigh · 最高' },
];

/** 网关不读取的采样参数：既从界面隐藏，也从请求体里剔除，避免用户调了没反应。 */
const UNSUPPORTED_CONTROLS = [
    'top_a', 'min_p', 'repetition_penalty', 'frequency_penalty', 'presence_penalty',
    'seed', 'n', 'logit_bias', 'reasoning_effort', 'verbosity', 'web_search',
    'inline_image_quality', 'request_images',
];
const EXCLUDE_BODY = UNSUPPORTED_CONTROLS
    .filter((name) => name !== 'web_search' && name !== 'inline_image_quality' && name !== 'request_images')
    .map((name) => `- ${name}`)
    .join('\n');

let registration = null;
let eventsBound = false;

/** @returns {any} SillyTavern 上下文 */
function context() {
    return SillyTavern.getContext();
}

function saveSettings() {
    const ctx = context();
    if (typeof ctx.saveSettingsDebounced === 'function') ctx.saveSettingsDebounced();
    else if (typeof window.saveSettingsDebounced === 'function') window.saveSettingsDebounced();
}

/** 读取（必要时初始化）本扩展自己的设置。 */
function settings() {
    const ctx = context();
    const store = ctx.extensionSettings ?? {};
    if (!store[PROVIDER_ID] || typeof store[PROVIDER_ID] !== 'object') {
        store[PROVIDER_ID] = { baseUrl: DEFAULT_BASE_URL, thinking: '' };
    }
    const current = store[PROVIDER_ID];
    if (typeof current.baseUrl !== 'string' || !current.baseUrl.trim()) current.baseUrl = DEFAULT_BASE_URL;
    if (typeof current.thinking !== 'string') current.thinking = '';
    return current;
}

/**
 * 把用户填的地址规整成 API 根（必须以 /v1 结尾，且不含凭据、查询串、片段、/chat/completions）。
 * @param {string} raw
 * @returns {string|null} 合法地址；不合法返回 null
 */
function normalizeBaseUrl(raw) {
    let text = String(raw ?? '').trim();
    if (!text) return DEFAULT_BASE_URL;
    if (!/^https?:\/\//i.test(text)) text = `http://${text}`;
    let url;
    try {
        url = new URL(text);
    } catch {
        return null;
    }
    if (url.protocol !== 'http:' && url.protocol !== 'https:') return null;
    if (url.username || url.password || url.search || url.hash) return null;
    let path = url.pathname.replace(/\/+$/, '');
    path = path.replace(/\/chat\/completions$/i, '');
    if (/\/v1beta$/i.test(path)) path = path.replace(/\/v1beta$/i, '/v1');
    else if (!/\/v1$/i.test(path)) path = `${path}/v1`;
    return `${url.origin}${path}`;
}

function definition() {
    return {
        label: '汇星桥',
        defaults: {
            custom_url: settings().baseUrl,
            custom_exclude_body: EXCLUDE_BODY,
        },
        models: { mode: 'discover' },
        auth: { mode: 'bearer', required: true },
        controls: { hide: UNSUPPORTED_CONTROLS, show: [] },
        note: '先在汇星桥 App 里启动本地服务，复制「本地 API Key」填到下方密钥框；跨设备使用请在 App 里开启「局域网访问」并改用局域网地址。',
    };
}

function isSelected() {
    const providers = context().customProviders;
    return Boolean(registration) && providers?.active?.() === registration.id;
}

/** 把输入框里的地址写进设置，并同步到当前连接与 Provider 默认值。 */
function applyBaseUrl(raw) {
    const normalized = normalizeBaseUrl(raw);
    if (!normalized) return null;
    const current = settings();
    current.baseUrl = normalized;
    saveSettings();

    if (isSelected()) {
        const chatSettings = context().chatCompletionSettings;
        if (chatSettings && typeof chatSettings === 'object') {
            chatSettings.custom_url = normalized;
            saveSettings();
        }
    }
    registration?.update(definition());
    return normalized;
}

/** 逐个请求调整：按所选思考等级给模型 ID 追加后缀。 */
function onRequestReady(request, requestContext) {
    if (!registration || requestContext?.customProviderId !== registration.id) return;
    const level = settings().thinking;
    if (!level || typeof request?.model !== 'string' || !request.model) return;
    const lower = request.model.toLowerCase();
    if (THINKING_SUFFIXES.some((suffix) => lower.endsWith(suffix))) return;
    request.model = `${request.model}-${level}`;
}

function onConnectionChanged() {
    renderInputs();
}

function bindEvents() {
    if (eventsBound) return;
    const ctx = context();
    const source = ctx.eventSource;
    const types = ctx.eventTypes ?? ctx.event_types;
    if (!source || !types) return;
    if (types.CHAT_COMPLETION_SETTINGS_READY) source.on(types.CHAT_COMPLETION_SETTINGS_READY, onRequestReady);
    if (types.CUSTOM_CONNECTION_CHANGED) source.on(types.CUSTOM_CONNECTION_CHANGED, onConnectionChanged);
    if (types.CHATCOMPLETION_SOURCE_CHANGED) source.on(types.CHATCOMPLETION_SOURCE_CHANGED, onConnectionChanged);
    eventsBound = true;
}

function element(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined) node.textContent = text;
    return node;
}

/** 不带密钥探测网关是否可达（扩展拿不到用户的 Key，只做连通性诊断）。 */
async function probeGateway(baseUrl, statusNode) {
    statusNode.textContent = '正在检测…';
    statusNode.dataset.tone = 'pending';
    try {
        const response = await fetch(`${baseUrl}/models`, { method: 'GET', headers: { Accept: 'application/json' } });
        if (response.ok) {
            let count = null;
            try {
                const body = await response.json();
                if (Array.isArray(body?.data)) count = body.data.length;
            } catch { /* 忽略解析失败 */ }
            statusNode.textContent = count === null
                ? '网关在线，且当前连接未要求密钥。'
                : `网关在线，未鉴权可读取 ${count} 个模型。`;
            statusNode.dataset.tone = 'ok';
        } else if (response.status === 401) {
            statusNode.textContent = '网关在线，需要 API Key（在汇星桥 App 概览页复制）。';
            statusNode.dataset.tone = 'warn';
        } else if (response.status === 403) {
            statusNode.textContent = '网关在线，但拒绝了这次跨域探测：未带 API Key 的跨域请求会被拒绝，填好密钥后即可正常连接。';
            statusNode.dataset.tone = 'warn';
        } else {
            statusNode.textContent = `网关返回 HTTP ${response.status}，请确认 App 内服务已启动。`;
            statusNode.dataset.tone = 'error';
        }
    } catch {
        statusNode.textContent = '无法连接：请确认汇星桥已启动本地服务、地址无误，跨设备时已开启「局域网访问」。';
        statusNode.dataset.tone = 'error';
    }
}

/** 在 Provider 卡片的扩展输入区渲染本扩展自己的控件。 */
function renderInputs() {
    const slot = document.getElementById('custom_provider_extension_settings');
    if (!slot || !isSelected() || slot.childElementCount) return;

    const current = settings();
    const panel = element('div', 'hxq-panel');

    const urlRow = element('div', 'hxq-row');
    urlRow.append(element('label', 'hxq-label', '网关地址'));
    const urlInput = element('input', 'hxq-input');
    urlInput.type = 'text';
    urlInput.value = current.baseUrl;
    urlInput.placeholder = DEFAULT_BASE_URL;
    urlInput.spellcheck = false;
    urlRow.append(urlInput);
    panel.append(urlRow);

    const hint = element('div', 'hxq-hint', '本机用 127.0.0.1；手机与电脑不在同一台设备时，先在 App 开启「局域网访问」，再填 App 概览页显示的局域网地址（形如 http://192.168.x.x:18080/v1）。');
    panel.append(hint);

    const thinkingRow = element('div', 'hxq-row');
    thinkingRow.append(element('label', 'hxq-label', '思考等级'));
    const thinkingSelect = element('select', 'hxq-input');
    for (const level of THINKING_LEVELS) {
        const option = element('option', null, level.label);
        option.value = level.value;
        if (level.value === current.thinking) option.selected = true;
        thinkingSelect.append(option);
    }
    thinkingRow.append(thinkingSelect);
    panel.append(thinkingRow);
    panel.append(element('div', 'hxq-hint', '会在模型 ID 末尾追加 -minimal / -low / -medium / -high / -xhigh。仅对支持思考等级的模型有效，不支持的模型会返回「Unknown model」。'));

    const actions = element('div', 'hxq-actions');
    const saveButton = element('button', 'hxq-button', '保存地址');
    saveButton.type = 'button';
    const probeButton = element('button', 'hxq-button', '检测网关');
    probeButton.type = 'button';
    actions.append(saveButton, probeButton);
    panel.append(actions);

    const status = element('div', 'hxq-status');
    panel.append(status);

    const commit = () => {
        const applied = applyBaseUrl(urlInput.value);
        if (!applied) {
            status.textContent = '地址不合法：需为 http(s)，且不能包含账号密码、查询参数或 /chat/completions。';
            status.dataset.tone = 'error';
            return;
        }
        urlInput.value = applied;
        status.textContent = `已保存：${applied}`;
        status.dataset.tone = 'ok';
    };

    saveButton.addEventListener('click', commit);
    urlInput.addEventListener('keydown', (event) => {
        if (event.key === 'Enter') {
            event.preventDefault();
            commit();
        }
    });
    thinkingSelect.addEventListener('change', () => {
        settings().thinking = thinkingSelect.value;
        saveSettings();
        status.textContent = thinkingSelect.value
            ? `思考等级已设为 ${thinkingSelect.value}（下次请求生效）。`
            : '已恢复默认，不追加思考后缀。';
        status.dataset.tone = 'ok';
    });
    probeButton.addEventListener('click', () => {
        const applied = applyBaseUrl(urlInput.value);
        if (!applied) {
            status.textContent = '地址不合法，请先修正。';
            status.dataset.tone = 'error';
            return;
        }
        urlInput.value = applied;
        probeGateway(applied, status);
    });

    slot.append(panel);
}

export function onActivate() {
    if (registration) return; // activate 与 enable 都可能触发

    const providers = context().customProviders;
    if (!providers || providers.apiVersion !== 1) {
        console.warn('[汇星桥] 需要 SillyTavern 1.20.0 及以上（customProviders API v1），当前版本不支持，扩展未启用。');
        return;
    }

    registration = providers.register(PROVIDER_ID, definition());
    bindEvents();
    renderInputs();
}

export function onDisable() {
    registration?.unregister();
    registration = null;
}
