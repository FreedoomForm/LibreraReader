import http from 'node:http';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';

const execFileAsync = promisify(execFile);

const PORT = Number(process.env.PORT || 8787);
const HOST = '0.0.0.0';
const REPO = 'FreedoomForm/LibreraReader';
const RELEASE_TAG = 'librera-ai-config';
const ASSET_NAME = 'ai-pool.enc';

const CACHE_DIR = path.resolve(process.cwd(), '.cache');
fs.mkdirSync(CACHE_DIR, { recursive: true });
const AUTH_FILE = path.join(CACHE_DIR, 'admin-auth.json');
const STATE_FILE = path.join(CACHE_DIR, 'ai-pool-state.json');

const KEY_MASK = 0x5a;
const EMBEDDED_ZAI_KEY_BYTES = [
  106, 62, 105, 107, 62, 107, 57, 109, 107, 105, 109, 57, 110, 111, 99, 59,
  59, 111, 109, 109, 56, 98, 56, 62, 107, 99, 110, 63, 57, 104, 59, 62,
  116, 23, 107, 25, 46, 54, 16, 32, 62, 15, 2, 44, 11, 109, 16, 12, 32
];
const EMBEDDED_GEMMA_KEY_BYTES = [
  27, 19, 32, 59, 9, 35, 30, 0, 12, 8, 105, 111, 18, 51, 29, 12, 27, 21, 50,
  19, 24, 31, 9, 5, 48, 49, 48, 46, 42, 20, 14, 0, 41, 18, 59, 53, 0, 55, 49
];
const EMBEDDED_POOL_CIPHER_SEED = [
  22, 51, 56, 40, 63, 40, 59, 9, 55, 59, 40, 46, 27, 51, 10, 53, 53, 54,
  25, 51, 42, 50, 63, 40, 12, 107, 96, 109, 56, 111, 110, 110, 62, 60, 57,
  96, 27, 31, 9, 104, 111, 108, 29, 25, 23
];

function decodeXor(bytes) {
  return Buffer.from(bytes.map((b) => (b ^ KEY_MASK) & 0xff)).toString('utf8').trim();
}

const AES_KEY = crypto
  .createHash('sha256')
  .update(decodeXor(EMBEDDED_POOL_CIPHER_SEED), 'utf8')
  .digest();

export function encryptPoolJson(obj) {
  const plain = Buffer.from(JSON.stringify(obj), 'utf8');
  const iv = crypto.randomBytes(12);
  const cipher = crypto.createCipheriv('aes-256-gcm', AES_KEY, iv);
  const ct = Buffer.concat([cipher.update(plain), cipher.final()]);
  const tag = cipher.getAuthTag();
  return 'LBR1.' + Buffer.concat([iv, ct, tag]).toString('base64');
}

export function decryptPoolEnvelope(envelope) {
  if (!envelope || typeof envelope !== 'string') return null;
  const trimmed = envelope.trim();
  if (!trimmed.startsWith('LBR1.')) return null;
  const raw = Buffer.from(trimmed.slice(5).trim(), 'base64');
  if (raw.length < 29) return null;
  const iv = raw.subarray(0, 12);
  const tag = raw.subarray(raw.length - 16);
  const ct = raw.subarray(12, raw.length - 16);
  const decipher = crypto.createDecipheriv('aes-256-gcm', AES_KEY, iv);
  decipher.setAuthTag(tag);
  const plain = Buffer.concat([decipher.update(ct), decipher.final()]).toString('utf8');
  return JSON.parse(plain);
}

function loadOrCreateAuth() {
  if (fs.existsSync(AUTH_FILE)) {
    try {
      return JSON.parse(fs.readFileSync(AUTH_FILE, 'utf8'));
    } catch {}
  }
  const username = process.env.ADMIN_USERNAME || 'admin';
  const password = process.env.ADMIN_PASSWORD || ('Lbr-' + crypto.randomBytes(6).toString('base64url'));
  const sessionSecret = crypto.randomBytes(32).toString('hex');
  const auth = { username, password, sessionSecret };
  fs.writeFileSync(AUTH_FILE, JSON.stringify(auth, null, 2), { mode: 0o600 });
  return auth;
}

const authConfig = loadOrCreateAuth();

function issueToken(username) {
  const exp = Date.now() + 7 * 24 * 3600 * 1000;
  const payload = `${username}.${exp}`;
  const sig = crypto.createHmac('sha256', authConfig.sessionSecret).update(payload).digest('base64url');
  return `${Buffer.from(payload).toString('base64url')}.${sig}`;
}

function verifyToken(token) {
  if (!token || typeof token !== 'string' || !token.includes('.')) return false;
  const [b64, sig] = token.split('.');
  if (!b64 || !sig) return false;
  const payload = Buffer.from(b64, 'base64url').toString('utf8');
  const expected = crypto.createHmac('sha256', authConfig.sessionSecret).update(payload).digest('base64url');
  if (sig.length !== expected.length) return false;
  if (!crypto.timingSafeEqual(Buffer.from(sig), Buffer.from(expected))) return false;
  const exp = Number(payload.split('.').pop() || 0);
  return exp > Date.now();
}

function defaultState() {
  return {
    version: 1,
    updatedAt: new Date().toISOString(),
    routingStrategy: '26b_then_31b',
    cfWorkerUrl: '',
    googleKeys: [decodeXor(EMBEDDED_GEMMA_KEY_BYTES)],
    zaiKeys: [decodeXor(EMBEDDED_ZAI_KEY_BYTES)],
    disabledKeys: [],
    lastGithubSyncAt: null,
    lastGithubSyncOk: false,
    lastGithubError: ''
  };
}

function loadLocalState() {
  if (fs.existsSync(STATE_FILE)) {
    try {
      const s = JSON.parse(fs.readFileSync(STATE_FILE, 'utf8'));
      if (Array.isArray(s.googleKeys) && Array.isArray(s.zaiKeys)) return s;
    } catch {}
  }
  const init = defaultState();
  fs.writeFileSync(STATE_FILE, JSON.stringify(init, null, 2), { mode: 0o600 });
  return init;
}

let poolState = loadLocalState();

function saveLocalState() {
  fs.writeFileSync(STATE_FILE, JSON.stringify(poolState, null, 2), { mode: 0o600 });
}

function maskKey(k) {
  if (!k) return '';
  if (k.length <= 12) return k.slice(0, 3) + '••••' + k.slice(-2);
  return k.slice(0, 8) + '••••••••••••' + k.slice(-4);
}

function publicPoolSummary() {
  const activeGoogle = poolState.googleKeys.filter((k) => !poolState.disabledKeys.includes(k));
  const activeZai = poolState.zaiKeys.filter((k) => !poolState.disabledKeys.includes(k));
  return {
    updatedAt: poolState.updatedAt,
    routingStrategy: poolState.routingStrategy,
    cfWorkerUrl: poolState.cfWorkerUrl || '',
    totalGemmaTpm: activeGoogle.length * 30000,
    totalGemmaRpm: activeGoogle.length * 60,
    totalGemmaRpd: activeGoogle.length * 28800,
    otaUrl: `https://api.github.com/repos/${REPO}/releases/tags/${RELEASE_TAG}`,
    lastGithubSyncAt: poolState.lastGithubSyncAt,
    lastGithubSyncOk: poolState.lastGithubSyncOk,
    lastGithubError: poolState.lastGithubError || '',
    googleKeys: poolState.googleKeys.map((k, idx) => ({
      id: crypto.createHash('sha1').update(k).digest('hex').slice(0, 10),
      index: idx + 1,
      masked: maskKey(k),
      disabled: poolState.disabledKeys.includes(k),
      isBuiltIn: k === decodeXor(EMBEDDED_GEMMA_KEY_BYTES),
      models: ['gemma-4-26b-a4b-it (15K TPM)', 'gemma-4-31b-it (15K TPM)']
    })),
    zaiKeys: poolState.zaiKeys.map((k, idx) => ({
      id: crypto.createHash('sha1').update(k).digest('hex').slice(0, 10),
      index: idx + 1,
      masked: maskKey(k),
      disabled: poolState.disabledKeys.includes(k),
      isBuiltIn: k === decodeXor(EMBEDDED_ZAI_KEY_BYTES),
      models: ['glm-4.6v-flash (Fallback)']
    }))
  };
}

async function pullFromGithubReleaseIfPresent() {
  try {
    const { stdout } = await execFileAsync('gh', [
      'api', `repos/${REPO}/releases/tags/${RELEASE_TAG}`,
      '--jq', '.body'
    ], { timeout: 15000 });
    const dec = decryptPoolEnvelope(stdout.trim());
    if (dec && Array.isArray(dec.googleKeys)) {
      poolState = {
        ...poolState,
        ...dec,
        lastGithubSyncAt: dec.updatedAt || new Date().toISOString(),
        lastGithubSyncOk: true,
        lastGithubError: ''
      };
      saveLocalState();
      return true;
    }
  } catch {}
  return false;
}

export async function publishEncryptedPoolToGithub() {
  poolState.updatedAt = new Date().toISOString();
  const payloadToEncrypt = {
    version: 1,
    updatedAt: poolState.updatedAt,
    routingStrategy: poolState.routingStrategy || '26b_then_31b',
    cfWorkerUrl: (poolState.cfWorkerUrl || '').trim(),
    googleKeys: poolState.googleKeys,
    zaiKeys: poolState.zaiKeys,
    disabledKeys: poolState.disabledKeys
  };
  const envelope = encryptPoolJson(payloadToEncrypt);
  const bodyJsonPath = path.join(CACHE_DIR, 'release-patch.json');

  let releaseId = null;
  try {
    const { stdout } = await execFileAsync('gh', [
      'api', `repos/${REPO}/releases/tags/${RELEASE_TAG}`,
      '--jq', '.id'
    ], { timeout: 15000 });
    releaseId = stdout.trim();
  } catch {}

  if (releaseId) {
    fs.writeFileSync(bodyJsonPath, JSON.stringify({
      name: 'Librera Encrypted Smart AI Pool (OTA)',
      body: envelope
    }), 'utf8');
    await execFileAsync('gh', [
      'api', '--method', 'PATCH',
      `repos/${REPO}/releases/${releaseId}`,
      '--input', bodyJsonPath
    ], { timeout: 20000 });
  } else {
    fs.writeFileSync(bodyJsonPath, JSON.stringify({
      tag_name: RELEASE_TAG,
      name: 'Librera Encrypted Smart AI Pool (OTA)',
      prerelease: true,
      body: envelope
    }), 'utf8');
    await execFileAsync('gh', [
      'api', '--method', 'POST',
      `repos/${REPO}/releases`,
      '--input', bodyJsonPath
    ], { timeout: 20000 });
  }

  poolState.lastGithubSyncAt = new Date().toISOString();
  poolState.lastGithubSyncOk = true;
  poolState.lastGithubError = '';
  saveLocalState();
}

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on('data', (chunk) => {
      total += chunk.length;
      if (total > 1024 * 1024) {
        reject(new Error('Body too large'));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      try {
        const raw = Buffer.concat(chunks).toString('utf8');
        resolve(raw ? JSON.parse(raw) : {});
      } catch (e) {
        reject(e);
      }
    });
    req.on('error', reject);
  });
}

function sendJson(res, status, data) {
  const body = JSON.stringify(data);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Access-Control-Allow-Origin': '*',
    'Access-Control-Allow-Headers': 'Content-Type, Authorization',
    'Access-Control-Allow-Methods': 'GET, POST, DELETE, OPTIONS',
    'Cache-Control': 'no-store'
  });
  res.end(body);
}

function findKeyById(list, id) {
  return list.find((k) => crypto.createHash('sha1').update(k).digest('hex').slice(0, 10) === id);
}

const ADMIN_HTML = `<!doctype html>
<html lang="ru">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>Librera Smart AI — Админ-панель ключей и маршрутизации</title>
  <style>
    :root {
      --bg: #0f1218;
      --card: #171c26;
      --card-2: #1f2634;
      --border: #2c3548;
      --text: #f1f5f9;
      --muted: #94a3b8;
      --accent: #c96f7b;
      --accent-hover: #d9828e;
      --green: #34d399;
      --amber: #fbbf24;
      --danger: #f87171;
    }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Inter, sans-serif;
      background: radial-gradient(circle at top right, #1e2233 0%, var(--bg) 55%);
      color: var(--text);
      min-height: 100vh;
    }
    .wrap { max-width: 980px; margin: 0 auto; padding: 28px 18px 64px; }
    .login-card {
      max-width: 420px; margin: 72px auto; background: var(--card);
      border: 1px solid var(--border); border-radius: 18px; padding: 28px;
      box-shadow: 0 20px 50px rgba(0,0,0,0.45);
    }
    h1 { font-size: 22px; margin: 0 0 6px; letter-spacing: -0.01em; }
    h2 { font-size: 16.5px; margin: 0 0 12px; }
    p.sub { color: var(--muted); font-size: 13.5px; margin: 0 0 18px; line-height: 1.45; }
    .topbar {
      display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between;
      gap: 12px; margin-bottom: 22px;
    }
    .badge {
      display: inline-flex; align-items: center; gap: 6px;
      padding: 5px 11px; border-radius: 999px; font-size: 12px; font-weight: 600;
      background: rgba(52,211,153,0.13); color: var(--green); border: 1px solid rgba(52,211,153,0.3);
    }
    .badge.warn { background: rgba(251,191,36,0.13); color: var(--amber); border-color: rgba(251,191,36,0.3); }
    .stats {
      display: grid; grid-template-columns: repeat(auto-fit, minmax(200px, 1fr));
      gap: 12px; margin-bottom: 20px;
    }
    .stat {
      background: var(--card); border: 1px solid var(--border); border-radius: 14px; padding: 15px 16px;
    }
    .stat .lbl { color: var(--muted); font-size: 12px; margin-bottom: 4px; }
    .stat .val { font-size: 21px; font-weight: 700; }
    .stat .hint { color: var(--muted); font-size: 11.5px; margin-top: 3px; }
    .card {
      background: var(--card); border: 1px solid var(--border); border-radius: 16px;
      padding: 20px; margin-bottom: 18px;
    }
    label { display: block; font-size: 12.5px; color: var(--muted); margin-bottom: 6px; font-weight: 600; }
    input, textarea, select {
      width: 100%; background: var(--card-2); color: var(--text);
      border: 1px solid var(--border); border-radius: 10px; padding: 10px 12px;
      font-size: 13.5px; outline: none; font-family: inherit;
    }
    input:focus, textarea:focus, select:focus { border-color: var(--accent); }
    textarea { min-height: 74px; resize: vertical; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
    .btn {
      display: inline-flex; align-items: center; justify-content: center; gap: 6px;
      background: var(--accent); color: #fff; border: none; border-radius: 10px;
      padding: 10px 16px; font-size: 13.5px; font-weight: 600; cursor: pointer;
      transition: background 0.15s ease, opacity 0.15s ease;
    }
    .btn:hover { background: var(--accent-hover); }
    .btn:disabled { opacity: 0.55; cursor: default; }
    .btn.secondary { background: var(--card-2); border: 1px solid var(--border); color: var(--text); }
    .btn.danger { background: rgba(248,113,113,0.14); border: 1px solid rgba(248,113,113,0.35); color: var(--danger); padding: 6px 11px; font-size: 12px; }
    .btn.sm { padding: 6px 11px; font-size: 12px; }
    .key-list { display: flex; flex-direction: column; gap: 9px; margin-bottom: 14px; }
    .key-row {
      display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between;
      gap: 10px; padding: 11px 13px; border-radius: 11px;
      background: var(--card-2); border: 1px solid var(--border);
    }
    .key-row.disabled { opacity: 0.52; }
    .mono { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 13px; }
    .pills { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 4px; }
    .pill {
      font-size: 11px; padding: 2px 8px; border-radius: 999px;
      background: rgba(255,255,255,0.06); color: var(--muted);
    }
    .row-actions { display: flex; gap: 7px; align-items: center; }
    .grid-2 { display: grid; grid-template-columns: repeat(auto-fit, minmax(260px, 1fr)); gap: 14px; }
    .toast {
      position: fixed; right: 18px; bottom: 18px; background: #1e293b; color: #fff;
      border: 1px solid var(--border); border-radius: 12px; padding: 11px 16px;
      font-size: 13px; box-shadow: 0 12px 30px rgba(0,0,0,0.4); display: none; z-index: 99;
    }
    .err { color: var(--danger); font-size: 13px; margin-top: 8px; }
    .hidden { display: none !important; }
  </style>
</head>
<body>
  <div id="loginView" class="login-card">
    <h1>Librera Smart AI</h1>
    <p class="sub">Вход в панель управления пулом ключей (Gemma 4 26B + 31B → GLM-4.6V-Flash) и OTA-раздачей в APK</p>
    <div style="margin-bottom:12px">
      <label>Логин</label>
      <input id="loginUser" type="text" autocomplete="username" value="admin" />
    </div>
    <div style="margin-bottom:16px">
      <label>Пароль</label>
      <input id="loginPass" type="password" autocomplete="current-password" placeholder="Введите пароль администратора" />
    </div>
    <button id="loginBtn" class="btn" style="width:100%">Войти в панель</button>
    <div id="loginErr" class="err"></div>
  </div>

  <div id="appView" class="wrap hidden">
    <div class="topbar">
      <div>
        <h1>Librera Smart AI — Управление ключами (OTA)</h1>
        <p class="sub" style="margin:0">Новые ключи шифруются AES-256-GCM и автоматически подхватываются всеми установленными APK по воздуху — без пересборки приложения.</p>
      </div>
      <div style="display:flex;gap:8px;align-items:center">
        <span id="syncBadge" class="badge">OTA Облако активно</span>
        <button id="logoutBtn" class="btn secondary sm">Выйти</button>
      </div>
    </div>

    <div class="stats">
      <div class="stat">
        <div class="lbl">Суммарный лимит Gemma (TPM)</div>
        <div class="val" id="statTpm">30 000</div>
        <div class="hint">26B (15K) + 31B (15K) на каждый ключ Google</div>
      </div>
      <div class="stat">
        <div class="lbl">Запросов в минуту (RPM)</div>
        <div class="val" id="statRpm">60 RPM</div>
        <div class="hint">~84 текстовых или ~57 иллюстр. стр./мин на 1 ключ</div>
      </div>
      <div class="stat">
        <div class="lbl">Суточный запас (RPD)</div>
        <div class="val" id="statRpd">28 800</div>
        <div class="hint">+ безлимитный резерв Z.ai GLM-4.6V-Flash</div>
      </div>
    </div>

    <div class="card">
      <h2>1. Ключи Google AI Studio (Gemma 4 26B + Gemma 4 31B)</h2>
      <p class="sub">Каждый бесплатный ключ AIza... из Google AI Studio автоматически удваивает квоту: сначала работает быстрая gemma-4-26b-a4b-it (15K TPM), при заполнении окна — мгновенно подключается gemma-4-31b-it (+15K TPM).</p>
      <div id="googleKeyList" class="key-list"></div>
      <label>Добавить один или несколько ключей Google AI Studio (по одному на строку)</label>
      <textarea id="newGoogleKeys" placeholder="AIzaSy..."></textarea>
      <div style="margin-top:10px">
        <button id="addGoogleBtn" class="btn">+ Добавить в пул и раздать в APK</button>
      </div>
    </div>

    <div class="card">
      <h2>2. Резервные ключи Z.ai (GLM-4.6V-Flash)</h2>
      <p class="sub">Автоматически включаются только если абсолютно все ключи Google (26B и 31B) одновременно упёрлись в минутный лимит.</p>
      <div id="zaiKeyList" class="key-list"></div>
      <label>Добавить ключи Z.ai (по одному на строку)</label>
      <textarea id="newZaiKeys" placeholder="xxxxxxxx.yyyyyyyy"></textarea>
      <div style="margin-top:10px">
        <button id="addZaiBtn" class="btn">+ Добавить ключ Z.ai и синхронизировать</button>
      </div>
    </div>

    <div class="card">
      <h2>3. Стратегия каскада и (опционально) URL Cloudflare Worker</h2>
      <div class="grid-2">
        <div>
          <label>Порядок выбора моделей под капотом</label>
          <select id="routingStrategy">
            <option value="26b_then_31b">Приоритет Gemma 4 26B → Gemma 4 31B → GLM-4.6V-Flash (Рекомендуется)</option>
            <option value="balanced">Равномерная балансировка 26B + 31B → GLM-4.6V-Flash</option>
            <option value="31b_then_26b">Приоритет Gemma 4 31B → Gemma 4 26B → GLM-4.6V-Flash</option>
          </select>
        </div>
        <div>
          <label>Опциональный URL Cloudflare Worker (оставьте пустым для прямого OTA-каскада)</label>
          <input id="cfWorkerUrl" type="url" placeholder="https://librera-ai-router.<ваш-поддомен>.workers.dev" />
        </div>
      </div>
      <div style="margin-top:14px;display:flex;flex-wrap:wrap;gap:10px;align-items:center">
        <button id="saveSettingsBtn" class="btn">Сохранить настройки и опубликовать в облако APK</button>
        <span id="lastSyncInfo" style="color:var(--muted);font-size:12.5px"></span>
      </div>
    </div>
  </div>

  <div id="toast" class="toast"></div>

  <script>
    const TOKEN_KEY = 'librera_admin_bearer_v1';
    let token = localStorage.getItem(TOKEN_KEY) || '';

    function showToast(msg) {
      const el = document.getElementById('toast');
      el.textContent = msg;
      el.style.display = 'block';
      clearTimeout(window.__toastT);
      window.__toastT = setTimeout(() => { el.style.display = 'none'; }, 3400);
    }

    async function api(path, opts = {}) {
      const headers = Object.assign({ 'Content-Type': 'application/json' }, opts.headers || {});
      if (token) headers['Authorization'] = 'Bearer ' + token;
      const resp = await fetch(path, Object.assign({}, opts, { headers }));
      const data = await resp.json().catch(() => ({}));
      if (resp.status === 401) {
        token = '';
        localStorage.removeItem(TOKEN_KEY);
        document.getElementById('appView').classList.add('hidden');
        document.getElementById('loginView').classList.remove('hidden');
        throw new Error(data.error || 'Требуется вход');
      }
      if (!resp.ok) throw new Error(data.error || ('Ошибка HTTP ' + resp.status));
      return data;
    }

    function renderKeys(containerId, items, kind) {
      const box = document.getElementById(containerId);
      box.innerHTML = '';
      items.forEach((item) => {
        const row = document.createElement('div');
        row.className = 'key-row' + (item.disabled ? ' disabled' : '');
        const left = document.createElement('div');
        left.innerHTML =
          '<div class="mono">#' + item.index + ' · ' + item.masked +
          (item.isBuiltIn ? ' <span class="pill">встроенный</span>' : '') +
          (item.disabled ? ' <span class="pill" style="color:#f87171">отключён</span>' : '') +
          '</div>' +
          '<div class="pills">' + item.models.map((m) => '<span class="pill">' + m + '</span>').join('') + '</div>';
        const actions = document.createElement('div');
        actions.className = 'row-actions';

        const toggleBtn = document.createElement('button');
        toggleBtn.className = 'btn secondary sm';
        toggleBtn.textContent = item.disabled ? 'Включить' : 'Пауза';
        toggleBtn.onclick = async () => {
          toggleBtn.disabled = true;
          try {
            const st = await api('/api/keys/toggle', {
              method: 'POST',
              body: JSON.stringify({ kind, id: item.id })
            });
            renderState(st);
            showToast('Статус ключа обновлён и синхронизирован с облаком APK');
          } catch (e) { showToast(e.message); }
          finally { toggleBtn.disabled = false; }
        };
        actions.appendChild(toggleBtn);

        if (!item.isBuiltIn) {
          const delBtn = document.createElement('button');
          delBtn.className = 'btn danger';
          delBtn.textContent = 'Удалить';
          delBtn.onclick = async () => {
            delBtn.disabled = true;
            try {
              const st = await api('/api/keys/delete', {
                method: 'POST',
                body: JSON.stringify({ kind, id: item.id })
              });
              renderState(st);
              showToast('Ключ удалён из облачного пула');
            } catch (e) { showToast(e.message); }
            finally { delBtn.disabled = false; }
          };
          actions.appendChild(delBtn);
        }
        row.appendChild(left);
        row.appendChild(actions);
        box.appendChild(row);
      });
    }

    function renderState(st) {
      document.getElementById('loginView').classList.add('hidden');
      document.getElementById('appView').classList.remove('hidden');
      document.getElementById('statTpm').textContent = (st.totalGemmaTpm || 0).toLocaleString('ru-RU') + ' TPM';
      document.getElementById('statRpm').textContent = (st.totalGemmaRpm || 0) + ' RPM';
      document.getElementById('statRpd').textContent = (st.totalGemmaRpd || 0).toLocaleString('ru-RU') + ' / сут';
      document.getElementById('routingStrategy').value = st.routingStrategy || '26b_then_31b';
      document.getElementById('cfWorkerUrl').value = st.cfWorkerUrl || '';

      const badge = document.getElementById('syncBadge');
      if (st.lastGithubSyncOk) {
        badge.className = 'badge';
        badge.textContent = 'OTA синхронизировано (AES-256-GCM)';
      } else {
        badge.className = 'badge warn';
        badge.textContent = 'Локально сохранено';
      }
      document.getElementById('lastSyncInfo').textContent = st.lastGithubSyncAt
        ? ('Последняя OTA-раздача: ' + new Date(st.lastGithubSyncAt).toLocaleString('ru-RU'))
        : '';

      renderKeys('googleKeyList', st.googleKeys || [], 'google');
      renderKeys('zaiKeyList', st.zaiKeys || [], 'zai');
    }

    document.getElementById('loginBtn').onclick = async () => {
      const errEl = document.getElementById('loginErr');
      errEl.textContent = '';
      try {
        const res = await api('/api/login', {
          method: 'POST',
          body: JSON.stringify({
            username: document.getElementById('loginUser').value.trim(),
            password: document.getElementById('loginPass').value
          })
        });
        token = res.token;
        localStorage.setItem(TOKEN_KEY, token);
        renderState(res.state);
      } catch (e) {
        errEl.textContent = e.message;
      }
    };

    document.getElementById('loginPass').addEventListener('keydown', (e) => {
      if (e.key === 'Enter') document.getElementById('loginBtn').click();
    });

    document.getElementById('logoutBtn').onclick = () => {
      token = '';
      localStorage.removeItem(TOKEN_KEY);
      document.getElementById('appView').classList.add('hidden');
      document.getElementById('loginView').classList.remove('hidden');
    };

    document.getElementById('addGoogleBtn').onclick = async () => {
      const raw = document.getElementById('newGoogleKeys').value.trim();
      if (!raw) return;
      const btn = document.getElementById('addGoogleBtn');
      btn.disabled = true;
      try {
        const st = await api('/api/keys/add', {
          method: 'POST',
          body: JSON.stringify({ kind: 'google', rawKeys: raw })
        });
        document.getElementById('newGoogleKeys').value = '';
        renderState(st);
        showToast('Ключи Google добавлены и зашифрованно опубликованы для всех APK!');
      } catch (e) { showToast(e.message); }
      finally { btn.disabled = false; }
    };

    document.getElementById('addZaiBtn').onclick = async () => {
      const raw = document.getElementById('newZaiKeys').value.trim();
      if (!raw) return;
      const btn = document.getElementById('addZaiBtn');
      btn.disabled = true;
      try {
        const st = await api('/api/keys/add', {
          method: 'POST',
          body: JSON.stringify({ kind: 'zai', rawKeys: raw })
        });
        document.getElementById('newZaiKeys').value = '';
        renderState(st);
        showToast('Ключи Z.ai добавлены и синхронизированы!');
      } catch (e) { showToast(e.message); }
      finally { btn.disabled = false; }
    };

    document.getElementById('saveSettingsBtn').onclick = async () => {
      const btn = document.getElementById('saveSettingsBtn');
      btn.disabled = true;
      try {
        const st = await api('/api/settings', {
          method: 'POST',
          body: JSON.stringify({
            routingStrategy: document.getElementById('routingStrategy').value,
            cfWorkerUrl: document.getElementById('cfWorkerUrl').value.trim()
          })
        });
        renderState(st);
        showToast('Настройки сохранены и разданы в облако APK!');
      } catch (e) { showToast(e.message); }
      finally { btn.disabled = false; }
    };

    if (token) {
      api('/api/state').then(renderState).catch(() => {});
    }
  </script>
</body>
</html>`;

const server = http.createServer(async (req, res) => {
  if (req.method === 'OPTIONS') {
    res.writeHead(204, {
      'Access-Control-Allow-Origin': '*',
      'Access-Control-Allow-Headers': 'Content-Type, Authorization',
      'Access-Control-Allow-Methods': 'GET, POST, DELETE, OPTIONS'
    });
    res.end();
    return;
  }

  const url = new URL(req.url || '/', 'http://localhost');

  if (req.method === 'GET' && url.pathname === '/health') {
    sendJson(res, 200, { ok: true, service: 'librera-smart-ai-admin', otaRelease: RELEASE_TAG });
    return;
  }

  if (req.method === 'GET' && (url.pathname === '/' || url.pathname === '/admin')) {
    res.writeHead(200, {
      'Content-Type': 'text/html; charset=utf-8',
      'Cache-Control': 'no-store'
    });
    res.end(ADMIN_HTML);
    return;
  }

  if (req.method === 'POST' && url.pathname === '/api/login') {
    try {
      const body = await readJsonBody(req);
      if (body.username === authConfig.username && body.password === authConfig.password) {
        sendJson(res, 200, { token: issueToken(authConfig.username), state: publicPoolSummary() });
      } else {
        sendJson(res, 401, { error: 'Неверный логин или пароль' });
      }
    } catch (e) {
      sendJson(res, 400, { error: e.message });
    }
    return;
  }

  // Protected endpoints below
  const authHdr = req.headers['authorization'] || '';
  const bearer = authHdr.startsWith('Bearer ') ? authHdr.slice(7).trim() : '';
  if (!verifyToken(bearer)) {
    sendJson(res, 401, { error: 'Сессия истекла, войдите снова' });
    return;
  }

  try {
    if (req.method === 'GET' && url.pathname === '/api/state') {
      sendJson(res, 200, publicPoolSummary());
      return;
    }

    if (req.method === 'POST' && url.pathname === '/api/keys/add') {
      const body = await readJsonBody(req);
      const lines = String(body.rawKeys || '')
        .split(/[\r\n,;]+/)
        .map((s) => s.trim())
        .filter(Boolean);
      if (body.kind === 'google') {
        const valid = lines.filter((k) => k.startsWith('AIza') && k.length >= 25);
        if (!valid.length) {
          sendJson(res, 400, { error: 'Укажите корректные ключи Google AI Studio (начинаются с AIza...)' });
          return;
        }
        for (const k of valid) {
          if (!poolState.googleKeys.includes(k)) poolState.googleKeys.push(k);
          poolState.disabledKeys = poolState.disabledKeys.filter((d) => d !== k);
        }
      } else {
        const valid = lines.filter((k) => !k.startsWith('AIza') && k.length >= 12);
        if (!valid.length) {
          sendJson(res, 400, { error: 'Укажите корректные ключи Z.ai' });
          return;
        }
        for (const k of valid) {
          if (!poolState.zaiKeys.includes(k)) poolState.zaiKeys.push(k);
          poolState.disabledKeys = poolState.disabledKeys.filter((d) => d !== k);
        }
      }
      await publishEncryptedPoolToGithub();
      sendJson(res, 200, publicPoolSummary());
      return;
    }

    if (req.method === 'POST' && url.pathname === '/api/keys/toggle') {
      const body = await readJsonBody(req);
      const list = body.kind === 'google' ? poolState.googleKeys : poolState.zaiKeys;
      const target = findKeyById(list, body.id);
      if (!target) {
        sendJson(res, 404, { error: 'Ключ не найден' });
        return;
      }
      if (poolState.disabledKeys.includes(target)) {
        poolState.disabledKeys = poolState.disabledKeys.filter((k) => k !== target);
      } else {
        poolState.disabledKeys.push(target);
      }
      await publishEncryptedPoolToGithub();
      sendJson(res, 200, publicPoolSummary());
      return;
    }

    if (req.method === 'POST' && url.pathname === '/api/keys/delete') {
      const body = await readJsonBody(req);
      if (body.kind === 'google') {
        const target = findKeyById(poolState.googleKeys, body.id);
        if (target) {
          poolState.googleKeys = poolState.googleKeys.filter((k) => k !== target);
          poolState.disabledKeys = poolState.disabledKeys.filter((k) => k !== target);
        }
      } else {
        const target = findKeyById(poolState.zaiKeys, body.id);
        if (target) {
          poolState.zaiKeys = poolState.zaiKeys.filter((k) => k !== target);
          poolState.disabledKeys = poolState.disabledKeys.filter((k) => k !== target);
        }
      }
      await publishEncryptedPoolToGithub();
      sendJson(res, 200, publicPoolSummary());
      return;
    }

    if (req.method === 'POST' && url.pathname === '/api/settings') {
      const body = await readJsonBody(req);
      if (body.routingStrategy) poolState.routingStrategy = String(body.routingStrategy);
      poolState.cfWorkerUrl = String(body.cfWorkerUrl || '').trim().replace(/\/+$/, '');
      await publishEncryptedPoolToGithub();
      sendJson(res, 200, publicPoolSummary());
      return;
    }

    sendJson(res, 404, { error: 'Not found' });
  } catch (e) {
    poolState.lastGithubSyncOk = false;
    poolState.lastGithubError = e.message;
    saveLocalState();
    sendJson(res, 500, { error: e.message });
  }
});

if (import.meta.url === `file://${process.argv[1]}`) {
  await pullFromGithubReleaseIfPresent();
  try {
    await publishEncryptedPoolToGithub();
  } catch (err) {
    console.error('Initial GitHub OTA sync warning:', err.message);
  }
  server.listen(PORT, HOST, () => {
    console.log(`Librera Smart AI Admin Dashboard listening on http://${HOST}:${PORT}`);
    console.log(`Admin credentials stored in ${AUTH_FILE} (username=${authConfig.username})`);
  });
}
