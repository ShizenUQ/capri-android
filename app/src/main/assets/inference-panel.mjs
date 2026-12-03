// SPDX-License-Identifier: GPL-3.0-only
import {
  inferenceEndpoint,
  isLemonadeNpuEndpoint,
  isLemonadePhiEndpoint,
  isLocalApiEndpoint,
} from './inference-endpoint.mjs';
import { normalizeApiKey, apiKeyProblem, MAX_API_KEY_LENGTH } from './api-key.mjs';
import { DesktopAiPanel } from './desktop-ai-panel.mjs';

const PROVIDER_URLS = new Map([
  ['openai', 'https://api.openai.com/v1'],
  ['claude', 'https://api.anthropic.com/v1'],
  ['openrouter', 'https://openrouter.ai/api/v1'],
  ['huggingface', 'https://router.huggingface.co/v1'],
  ['proxyapi', 'https://api.proxyapi.ru/v1'],
  ['deepseek', 'https://api.deepseek.com/v1'],
  ['gemini', 'https://generativelanguage.googleapis.com/v1beta/openai'],
  ['groq', 'https://api.groq.com/openai/v1'],
  ['lemonade', 'http://127.0.0.1:13305/api/v1'],
]);
function providerDisplayName(hostname) {
  if (hostname === 'api.openai.com') return 'OpenAI';
  if (hostname === 'api.anthropic.com') return 'Claude';
  if (hostname === new URL(PROVIDER_URLS.get('openrouter')).hostname) return 'OpenRouter';
  if (hostname === new URL(PROVIDER_URLS.get('huggingface')).hostname) return 'Hugging Face';
  if (hostname === new URL(PROVIDER_URLS.get('proxyapi')).hostname) return 'ProxyAPI';
  if (hostname === new URL(PROVIDER_URLS.get('deepseek')).hostname) return 'DeepSeek';
  if (hostname === new URL(PROVIDER_URLS.get('gemini')).hostname) return 'Google Gemini';
  if (hostname === new URL(PROVIDER_URLS.get('groq')).hostname) return 'Groq';
  return hostname;
}
export function renderInferenceLabel(value, ui) {
  if (!value) return;
  const label = document.getElementById('inference-label');
  const external = value.remote || value.setupRequired;
  const mode = external ? (value.authMode === 'chatgpt' ? 'ChatGPT' : 'API') : ui.text('Local');
  const detail = value.remote
    ? providerDisplayName(value.providerHost)
    : value.setupRequired
      ? ui.text('OFFLINE')
      : value.model;
  label.querySelector('#inference-mode').textContent = mode;
  label.querySelector('#inference-detail').textContent = detail ?? '';
  const model = label.querySelector('#inference-model');
  model.textContent = value.remote ? value.model : '';
  model.hidden = !model.textContent;
  label.dataset.mode = external ? 'api' : 'local';
  label.title = [mode, detail, model.textContent].filter(Boolean).join(' · ');
  label.setAttribute('aria-label', [ui.text('Current model'), label.title].join(' · '));
  label.hidden = false;
}
function origin(url) {
  return URL.parse(url)?.origin;
}
const DEFAULT_PROVIDER = 'gemini';
const DEFAULT_MODEL = 'gemini-3.5-flash-lite';
const FETCH_GUARD_MS = 10000;
/**
 * Mirrors CapriBrainClient.normalizeOpenAiBaseUrl: pasted endpoints (.../models, .../chat/completions)
 * are trimmed and /v1 is never duplicated or missing. Gemini always uses /v1beta/openai.
 */
export function normalizeBaseUrl(raw) {
  let text = String(raw ?? '')
    .trim()
    .replace(/^["']+|["']+$/g, '')
    .replace(/\/+$/, '');
  if (!text) return '';
  if (!/^[a-z][a-z0-9+.-]*:\/\//i.test(text)) text = 'https://' + text;
  for (;;) {
    const next = text
      .replace(/\/(?:chat\/completions|completions|models|messages)\/*$/i, '')
      .replace(/\/+$/, '');
    if (next === text) break;
    text = next;
  }
  text = text.replace(/\/v1(?:\/v1)+/gi, '/v1');
  const url = URL.parse(text);
  if (!url) return text;
  let path = url.pathname.replace(/\/+$/, '');
  const host = url.hostname.toLowerCase();
  if (host === 'generativelanguage.googleapis.com') path = '/v1beta/openai';
  else if (host === 'api.groq.com') {
    if (!path || path === '/v1' || path === '/openai') path = '/openai/v1';
  } else if (host === 'openrouter.ai') {
    if (!path || path === '/v1' || path === '/api') path = '/api/v1';
  } else if (!path) path = '/v1';
  return url.origin + path;
}
const withTimeout = (promise, ms, message) =>
  new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(message)), ms);
    promise.then(
      (value) => {
        clearTimeout(timer);
        resolve(value);
      },
      (error) => {
        clearTimeout(timer);
        reject(error);
      },
    );
  });
const cleanModelIds = (list) =>
  [...new Set((Array.isArray(list) ? list : []).map((m) => String(m ?? '').trim().replace(/^models\//, '')).filter(Boolean))].sort(
    (a, b) => a.localeCompare(b),
  );

export class InferencePanel {
  constructor({ api, ui, onError }) {
    Object.assign(this, { api, ui, onError });
    this.panel = document.createElement('section');
    this.panel.id = 'inference-panel';
    this.panel.className = 'preferences-panel';
    this.panel.hidden = true;
    this.panel.dataset.panelCut = '12';
    this.health = new Map();
    this.rows = new Map();
    this.skipLocalModelOnApi = true;
    this.startupRevision = 0;
    this.panel.innerHTML = `<h2>API connections</h2><div class="preferences-content">
      <div class="settings-card">
      <button id="api-add" type="button" aria-controls="api-form" aria-expanded="false">Add an API connection</button>
      <p id="api-status" role="status"></p>
      <div id="api-form" hidden>
      <h3 class="api-edit-heading"><span id="api-form-title">Add an API connection</span><span id="api-editing-name" data-untranslated></span></h3>
      <label for="api-provider">API provider</label><select id="api-provider" disabled>
        <option value="gemini" data-untranslated>Google Gemini</option>
        <option value="groq" data-untranslated>Groq</option>
        <option value="openrouter" data-untranslated>OpenRouter</option>
        <option value="openai" data-untranslated>OpenAI</option>
        <option value="deepseek" data-untranslated>DeepSeek</option>
        <option value="claude" data-untranslated>Claude API</option>
        <option value="huggingface" data-untranslated>Hugging Face</option>
        <option value="proxyapi" data-untranslated>ProxyAPI</option>
        <option value="lemonade">Lemonade (local)</option>
        <option value="custom">Custom</option>
      </select>
      <label for="api-url">Base URL</label><input id="api-url" type="url" inputmode="url" maxlength="512" autocomplete="off" autocapitalize="off" spellcheck="false" data-untranslated disabled>
      <label for="api-key">API key</label><input id="api-key" type="password" maxlength="${MAX_API_KEY_LENGTH}" autocomplete="new-password" spellcheck="false" data-untranslated disabled>
      <p class="settings-help" id="api-key-help">Each connection has its own encrypted key. Keys are never shown again or included in diagnostic reports.</p>
      <div class="api-model-fetch-row">
        <button id="api-fetch-models" type="button" disabled>Connect &amp; Load Models</button>
      </div>
      <p id="api-fetch-status" class="api-model-fetch-status" role="status" aria-live="polite"></p>
      <div class="api-model-picker-row" id="api-model-picker">
        <label for="api-model-list">Model</label>
        <input id="api-model-search" type="search" placeholder="Filter models…" autocomplete="off" spellcheck="false" data-untranslated hidden disabled>
        <select id="api-model-list" data-untranslated hidden></select>
      </div>
      <details id="api-custom-model" class="api-collapsible"><summary>Custom Model ID (optional)</summary>
        <input id="api-model" type="text" maxlength="128" autocomplete="off" autocapitalize="off" spellcheck="false" data-untranslated disabled>
      </details>
      <details id="api-advanced" class="api-collapsible"><summary>Connection options</summary>
        <label for="api-name">Connection name (optional)</label><input id="api-name" type="text" maxlength="64" autocomplete="off" data-untranslated disabled>
        <label><input id="api-tools" type="checkbox" disabled> This API model supports tool calls</label>
        <label><input id="api-vision" type="checkbox" disabled> This API model supports images</label>
        <label for="api-context">Provider context limit (tokens)</label><input id="api-context" type="number" min="32768" max="262144" step="1024" data-untranslated disabled>
        <p class="settings-help">Image support is required for screen questions. Set the same context limit as the server. Leave tool calls off for chat-only models.</p>
      </details>
      <div class="settings-actions"><button id="api-save" type="button" disabled>Save connection</button><button id="api-cancel" type="button">Cancel</button></div>
      </div></div>
      <div class="settings-card">
      <h3>Saved API connections</h3>
      <p class="settings-help">A connection test sends a short sample message without conversation history. Provider charges may apply.</p>
      <div class="settings-actions"><button id="api-test-all" type="button" disabled>Test all connections</button></div>
      <div id="api-connections"></div>
      </div>
      <div class="settings-card">
      <div class="api-current"><span>Current model</span><strong id="api-mode" data-untranslated></strong></div>
      <p class="settings-help" data-inline-help>Optional alternative to the local language model. Your messages, personality, relevant memory and tool results are sent to your chosen provider. Screen images are sent only when you enable vision and use screen features. Provider charges and privacy terms apply. Speech recognition remains local. Voice stays local unless you enable Voice API separately.</p>
      <label><input id="api-skip-local-model" type="checkbox" checked> Skip local language model when using an API</label>
      <p class="settings-help">Recommended for API users. Frees the local language model at startup and skips its warmup. Local mode, voice and speech recognition keep their own settings.</p>
      <p id="api-startup-status" role="status"></p>
      </div></div>`;
    document.getElementById('companion').append(this.panel);
    this.get = (id) => this.panel.querySelector('#api-' + id);
    this.ai = new DesktopAiPanel({
      api,
      ui,
      host: this.panel.querySelector('.preferences-content'),
      onError,
      onConnections: (value) => this.show(value),
      onUseConnection: (id) => this.use(id),
      onConfigure: (provider, baseUrl) => {
        this.resetForm();
        this.setFormOpen(true);
        this.get('provider').value = provider;
        this.get('provider').dispatchEvent(new Event('change'));
        if (baseUrl) {
          this.get('url').value = baseUrl;
          this.syncProvider();
        }
        this.get('form').scrollIntoView({ block: 'start', behavior: 'smooth' });
        this.get('model').focus();
      },
    });
    this.get('skip-local-model').onchange = () => this.saveStartup();
    this.get('add').onclick = () => {
      if (!this.get('form').hidden && !this.editingProfile) {
        // Toggle closed but KEEP what was typed (Cancel is the explicit way to discard).
        this.setFormOpen(false);
        this.flushDraft();
        return;
      }
      if (this.get('form').hidden && !this.editingProfile && this.hasDraftContent()) {
        this.setFormOpen(true);
        this.flushDraft();
        return;
      }
      this.resetForm();
      this.get('status').textContent = '';
      this.setFormOpen(true);
      this.get('provider').focus();
    };
    this.get('cancel').onclick = () => {
      this.resetForm();
      this.get('add').focus();
    };
    this.get('test-all').onclick = () => this.testAll();
    this.get('provider').onchange = (event) => {
      const baseUrl = PROVIDER_URLS.get(event.target.value);
      if (baseUrl && baseUrl !== this.get('url').value) {
        this.get('url').value = baseUrl;
        this.get('model').value =
          event.target.value === 'gemini'
            ? DEFAULT_MODEL
            : event.target.value === 'lemonade'
              ? 'Phi-4-mini-instruct-NPU'
              : '';
        this.get('vision').checked = event.target.value === 'gemini';
        this.clearFetchedModels();
        this.syncProvider();
      } else if (!baseUrl) this.get('url').focus();
    };
    this.get('url').oninput = () => this.syncProvider();
    this.get('url').onchange = () => {
      const fixed = normalizeBaseUrl(this.get('url').value);
      if (fixed && fixed !== this.get('url').value) this.get('url').value = fixed;
      this.syncProvider();
    };
    this.get('model').oninput = () => this.syncProvider();
    this.get('key').oninput = () => this.syncEnabled();
    this.loadedModels = [];
    this.fetchGeneration = 0;
    this.get('fetch-models').onclick = () => void this.fetchModels();
    this.get('model-search').oninput = () => this.renderModelOptions(this.get('model-search').value);
    // Tapping a model in the dropdown selects it AND saves the connection immediately.
    this.get('model-list').onchange = () => {
      const chosen = this.get('model-list').value;
      if (!chosen) return;
      this.get('model').value = chosen;
      this.syncProvider();
      this.flushDraft();
      void this.saveConnection({ auto: true });
    };
    // Auto-persist every edit so closing Settings (X) or the app never wipes typed input.
    for (const type of ['input', 'change'])
      this.get('form').addEventListener(type, () => this.persistDraft());
    window.addEventListener('pagehide', () => this.flushDraft());
    document.addEventListener('visibilitychange', () => {
      if (document.hidden) this.flushDraft();
    });
    this.get('key').addEventListener('paste', (event) => {
      if (!event.clipboardData) return;
      event.preventDefault();
      const field = this.get('key');
      const start = field.selectionStart ?? field.value.length;
      const end = field.selectionEnd ?? start;
      // Password inputs remove newlines and enforce maxlength before input.
      // Validate the full clipboard candidate first; never silently crop a key
      // or turn two pasted lines into a different, apparently valid credential.
      const value = normalizeApiKey(
        field.value.slice(0, start) +
          event.clipboardData.getData('text/plain') +
          field.value.slice(end),
      );
      const problem = this.keyProblem(value);
      if (problem) {
        this.onError(problem);
        return;
      }
      field.value = value;
      field.setSelectionRange(value.length, value.length);
      field.dispatchEvent(new Event('input', { bubbles: true }));
    });
    this.get('save').onclick = () => void this.saveConnection();
    this.resetForm({ keepDraft: true });
  }
  async saveConnection({ auto = false } = {}) {
    if (this.get('form').hidden || this.saving) return;
    const { api, ui, onError } = this;
    const key = normalizeApiKey(this.get('key').value);
    const problem = this.keyProblem(key);
    if (problem) {
      onError(problem);
      this.get('key').focus();
      return; // Retain invalid input for correction without invoking IPC.
    }
    this.get('key').value = key;
    const url = normalizeBaseUrl(this.get('url').value);
    if (!url) {
      this.setFetchStatus('Enter a Base URL first.', 'error');
      return;
    }
    this.get('url').value = url;
    this.saving = true;
    this.syncEnabled();
    try {
      if (!this.get('model').value.trim() && key && this.editingProfile?.authMode !== 'chatgpt')
        await this.fetchModels({ silentFallback: true });
      const model = this.get('model').value.trim();
      if (!model) {
        this.setFetchStatus(
          'Pick a model with Connect & Load Models, or enter a Custom Model ID.',
          'error',
        );
        return;
      }
      const editingId = this.editingProfile?.id;
      const saved = await api.saveInferenceApi({
        ...(editingId ? { id: editingId } : {}),
        name: this.get('name').value,
        key,
        settings: {
          enabled: true,
          ...(this.editingProfile?.authMode === 'chatgpt'
            ? {
                authMode: 'chatgpt',
                accountId: this.editingProfile.accountId,
                visionMode: 'manual',
              }
            : {}),
          baseUrl: url,
          model,
          vision: this.get('vision').checked,
          tools: this.get('tools').checked,
          contextTokens: Number(this.get('context').value),
        },
      });
      if (saved === false) return;
      if (editingId) this.health.delete(editingId);
      this.resetForm(); // explicit success: the draft has been committed, so discard it
      this.show(await api.inferenceApiStatus());
      this.get('status').textContent = auto
        ? ui.text('Model selected and connection saved.')
        : ui.text('Connection saved.');
    } catch (error) {
      onError(error.message);
    } finally {
      this.saving = false;
      this.syncEnabled();
    }
  }
  setFetchStatus(text, tone) {
    const status = this.get('fetch-status');
    status.textContent = text;
    if (tone) status.dataset.tone = tone;
    else delete status.dataset.tone;
  }
  // ---- Draft persistence (encrypted on the Kotlin side) -----------------------------------
  hasDraftContent() {
    return Boolean(
      normalizeApiKey(this.get('key').value) ||
        this.get('name').value.trim() ||
        this.get('model').value.trim() !== (this.editingProfile ? this.editingProfile.model : DEFAULT_MODEL) ||
        this.loadedModels.length ||
        this.get('url').value.trim() !== (this.editingProfile?.baseUrl ?? PROVIDER_URLS.get(DEFAULT_PROVIDER)),
    );
  }
  persistDraft() {
    if (this.restoring) return;
    clearTimeout(this.draftTimer);
    this.draftTimer = setTimeout(() => this.flushDraft(), 300);
  }
  flushDraft() {
    clearTimeout(this.draftTimer);
    if (this.restoring || this.saving || !this.api.saveInferenceDraft) return;
    if (!this.hasDraftContent() && this.get('form').hidden) return;
    const draft = {
      open: !this.get('form').hidden,
      editingId: this.editingProfile?.id ?? '',
      name: this.get('name').value,
      url: this.get('url').value,
      key: this.get('key').value,
      model: this.get('model').value,
      tools: this.get('tools').checked,
      vision: this.get('vision').checked,
      context: this.get('context').value,
      models: this.loadedModels.slice(0, 1000),
    };
    this.api.saveInferenceDraft(draft).catch(() => {});
  }
  discardDraft() {
    clearTimeout(this.draftTimer);
    this.api.clearInferenceDraft?.().catch(() => {});
  }
  async restoreDraft() {
    if (this.restored || this.saving) return;
    this.restored = true;
    let draft;
    try {
      draft = await this.api.inferenceDraft?.();
    } catch {
      return;
    }
    if (!draft || typeof draft !== 'object' || (!draft.key && !draft.model && !draft.name && !draft.url)) return;
    this.restoring = true;
    try {
      const profile = draft.editingId ? this.profiles?.find(({ id }) => id === draft.editingId) : null;
      if (profile) this.edit(profile);
      else {
        this.resetForm({ keepDraft: true });
        this.get('status').textContent = '';
      }
      if (draft.url) this.get('url').value = draft.url;
      this.get('model').value = draft.model ?? '';
      this.get('name').value = draft.name ?? '';
      this.providerOrigin = origin(this.get('url').value.trim());
      this.syncProvider();
      this.get('key').value = typeof draft.key === 'string' ? draft.key : '';
      if (typeof draft.tools === 'boolean') this.get('tools').checked = draft.tools;
      if (typeof draft.vision === 'boolean') this.get('vision').checked = draft.vision;
      if (draft.context) this.get('context').value = draft.context;
      const models = cleanModelIds(draft.models);
      if (models.length) this.showModels(models);
      if (draft.model && !models.includes(draft.model)) this.get('custom-model').open = true;
      this.setFormOpen(Boolean(draft.open));
      this.syncEnabled();
    } finally {
      this.restoring = false;
    }
    this.flushDraft(); // edit() discards the stored copy; write the restored one back
  }
  async open() {
    void this.ai.open();
    const startupRevision = this.startupRevision;
    try {
      this.show(await this.api.inferenceApiStatus(), {
        startup: startupRevision === this.startupRevision,
      });
      await this.restoreDraft();
    } catch (error) {
      this.onError(error.message);
    }
  }
  async saveStartup() {
    if (this.startupSaving) return;
    const checkbox = this.get('skip-local-model');
    const enabled = checkbox.checked;
    this.startupRevision++;
    this.startupSaving = true;
    checkbox.disabled = true;
    this.get('startup-status').textContent = '';
    try {
      const value = await this.api.setInferenceStartup({ skipLocalModelOnApi: enabled });
      this.skipLocalModelOnApi = value.startup?.skipLocalModelOnApi !== false;
      checkbox.checked = this.skipLocalModelOnApi;
      this.show(value, { startup: false });
      this.get('startup-status').textContent = this.ui.text(
        'Applies on next startup or reconnect.',
      );
    } catch (error) {
      checkbox.checked = this.skipLocalModelOnApi;
      this.onError(error.message);
    } finally {
      this.startupRevision++;
      this.startupSaving = false;
      checkbox.disabled = false;
    }
  }
  show(value, { startup = true } = {}) {
    const { activeId = '', profiles = [], setupRequired, secureStorage, localModel } = value ?? {};
    this.profiles = profiles;
    if (startup && !this.startupSaving) {
      this.skipLocalModelOnApi = value.startup?.skipLocalModelOnApi !== false;
      this.get('skip-local-model').checked = this.skipLocalModelOnApi;
    }
    this.secureStorage = secureStorage;
    this.syncEnabled();
    const selected = profiles.find((profile) => profile.id === activeId);
    const mode = this.get('mode');
    mode.textContent = selected
      ? [selected.model, providerDisplayName(new URL(selected.baseUrl).hostname)].join(' · ')
      : activeId || setupRequired
        ? this.ui.text('OFFLINE')
        : [localModel, this.ui.text('Local')].filter(Boolean).join(' · ');
    const list = this.get('connections');
    list.replaceChildren();
    this.rows.clear();
    const ids = new Set(profiles.map(({ id }) => id));
    if (this.editingProfile && !ids.has(this.editingProfile.id)) this.resetForm();
    for (const id of this.health.keys()) if (!ids.has(id)) this.health.delete(id);
    if (!profiles.length) {
      list.textContent = this.ui.text('No saved API connections.');
    }
    for (const profile of [...profiles].sort(
      (a, b) => Number(b.id === activeId) - Number(a.id === activeId),
    )) {
      const active = profile.id === activeId;
      const card = document.createElement('article');
      card.className = 'api-connection';
      card.dataset.active = String(active);
      card.toggleAttribute('data-editing', profile.id === this.editingProfile?.id);
      const title = document.createElement('strong');
      title.dataset.untranslated = 'true';
      const host = providerDisplayName(new URL(profile.baseUrl).hostname);
      title.textContent = profile.name || host;
      const header = document.createElement('div');
      header.className = 'api-connection-header';
      header.append(title);
      if (active) {
        const badge = document.createElement('span');
        badge.className = 'api-active-badge';
        badge.textContent = this.ui.text('Active');
        header.append(badge);
      }
      const detail = document.createElement('p');
      detail.className = 'settings-help';
      detail.dataset.untranslated = 'true';
      detail.textContent = [profile.name && host, profile.model].filter(Boolean).join(' · ');
      const status = document.createElement('p');
      status.setAttribute('role', 'status');
      status.className = 'api-connection-health';
      const actions = document.createElement('div');
      actions.className = 'settings-actions';
      const button = (label, action, disabled) => {
        const element = document.createElement('button');
        element.type = 'button';
        element.textContent = this.ui.text(label);
        element.onclick = action;
        element.disabled = disabled;
        actions.append(element);
        return element;
      };
      const test = button('Test connection', () => this.test(profile.id), !profile.canConnect);
      const use = button(
        'Use connection',
        () => this.use(profile.id),
        active || !profile.canConnect,
      );
      const edit = button('Edit', () => this.edit(profile), Boolean(this.saving));
      const remove = button(
        'Remove',
        async () => {
          try {
            this.show(await this.api.removeInferenceApi(profile.id));
          } catch (error) {
            this.onError(error.message);
          }
        },
        active,
      );
      remove.classList.add('danger-action');
      card.append(header, detail);
      if (profile.hasKey) {
        const keyState = document.createElement('input');
        keyState.className = 'api-key-state';
        keyState.type = 'text';
        keyState.readOnly = true;
        keyState.placeholder = 'Encrypted';
        keyState.dataset.untranslated = 'true';
        keyState.setAttribute('aria-label', this.ui.text('API key'));
        keyState.title = this.ui.text('An encrypted API key is saved.');
        card.append(keyState);
      }
      card.append(status, actions);
      list.append(card);
      this.rows.set(profile.id, {
        card,
        status,
        test,
        edit,
        use,
        remove,
        active,
        canConnect: profile.canConnect,
        authMode: profile.authMode,
      });
      this.renderHealth(profile.id);
    }
    this.syncEnabled();
  }
  renderHealth(id) {
    const row = this.rows.get(id);
    if (!row) return;
    const health = this.health.get(id);
    const state = row.canConnect ? (health?.state ?? 'unknown') : 'unavailable';
    row.card.dataset.health = state;
    row.test.disabled =
      !row.canConnect || state === 'testing' || Boolean(this.bulkTesting) || Boolean(this.saving);
    row.status.textContent = this.ui.text(
      !row.canConnect
        ? row.authMode === 'chatgpt'
          ? 'Sign in to ChatGPT and allow plan usage first.'
          : 'No API key is saved.'
        : state === 'available'
          ? 'Connection works'
          : state === 'unavailable'
            ? 'Unavailable'
            : state === 'testing'
              ? 'Testing connection…'
              : 'Not tested',
    );
    if (state === 'available')
      row.status.textContent +=
        ' · ' +
        (health.elapsedMs / 1000).toLocaleString(this.ui.language, { maximumFractionDigits: 1 }) +
        ' s';
    if (row.canConnect && state === 'unavailable')
      row.status.textContent += ' · ' + this.ui.text(health.error);
  }
  syncTestAll() {
    this.get('test-all').disabled =
      Boolean(this.bulkTesting) ||
      Boolean(this.saving) ||
      [...this.health.values()].some(({ state }) => state === 'testing') ||
      ![...this.rows.values()].some((row) => row.canConnect);
  }
  async test(id) {
    if (this.saving) return;
    if (!this.rows.get(id)?.canConnect || this.health.get(id)?.state === 'testing') return;
    this.health.set(id, { state: 'testing' });
    this.renderHealth(id);
    this.syncTestAll();
    try {
      const { elapsedMs } = await this.api.testInferenceApi(id);
      if (this.rows.has(id)) this.health.set(id, { state: 'available', elapsedMs });
    } catch (error) {
      if (this.rows.has(id))
        this.health.set(id, {
          state: 'unavailable',
          error: error.message.replace(/^Error invoking remote method '[^']+': Error: /u, ''),
        });
    }
    this.renderHealth(id);
    this.syncTestAll();
  }
  async testAll() {
    if (this.bulkTesting || this.saving) return;
    const pending = [...this.rows.keys()];
    this.bulkTesting = true;
    this.syncTestAll();
    for (const id of pending) this.renderHealth(id);
    const worker = async () => {
      while (pending.length) await this.test(pending.shift());
    };
    try {
      await Promise.all([worker(), worker()]);
    } finally {
      this.bulkTesting = false;
      for (const id of this.rows.keys()) this.renderHealth(id);
      this.syncTestAll();
    }
  }
  async use(id) {
    if (this.saving) return;
    try {
      await this.api.useInferenceApi(id);
    } catch (error) {
      this.onError(error.message);
    }
  }
  resetForm({ keepDraft = false } = {}) {
    this.editingProfile = null;
    for (const { card } of this.rows.values()) card.removeAttribute('data-editing');
    this.get('form-title').textContent = this.ui.text('Add an API connection');
    this.get('editing-name').textContent = '';
    this.get('save').textContent = this.ui.text('Save connection');
    this.setFormOpen(false);
    this.get('name').value = '';
    this.get('url').value = PROVIDER_URLS.get(DEFAULT_PROVIDER);
    this.get('model').value = DEFAULT_MODEL;
    this.get('context').value = 32768;
    this.get('tools').checked = true;
    this.get('vision').checked = true;
    this.get('key').value = '';
    this.get('custom-model').open = false;
    this.get('advanced').open = false;
    this.clearFetchedModels();
    this.providerOrigin = origin(this.get('url').value);
    this.syncProvider();
    this.syncEnabled();
    if (!keepDraft) this.discardDraft();
  }
  edit(profile) {
    if (this.saving) return;
    this.resetForm();
    this.editingProfile = { ...profile };
    for (const [id, { card }] of this.rows) card.toggleAttribute('data-editing', id === profile.id);
    this.get('status').textContent = '';
    this.get('name').value = profile.name ?? '';
    this.get('url').value = profile.baseUrl;
    this.get('model').value = profile.model;
    this.get('custom-model').open = Boolean(profile.model);
    this.providerOrigin = origin(profile.baseUrl);
    this.syncProvider();
    this.get('tools').checked = profile.tools !== false;
    this.get('vision').checked = profile.vision === true;
    this.get('context').value = profile.contextTokens;
    this.get('form-title').textContent = this.ui.text('Edit');
    this.get('editing-name').textContent =
      profile.name || providerDisplayName(new URL(profile.baseUrl).hostname);
    this.get('save').textContent = this.ui.text('Save changes');
    this.setFormOpen(true);
    this.get('form').scrollIntoView({ block: 'nearest', behavior: 'smooth' });
    this.get('name').focus({ preventScroll: true });
  }
  keepsKey() {
    return (
      this.editingProfile?.hasKey === true &&
      origin(this.get('url').value.trim()) === origin(this.editingProfile.baseUrl)
    );
  }
  keyProblem(key) {
    if (this.editingProfile?.authMode === 'chatgpt')
      return key ? 'Use ChatGPT sign-in instead of an API key for this connection.' : null;
    if (!key && this.keepsKey()) return null;
    if (!key && this.editingProfile?.hasKey && !this.keepsKey())
      return 'Enter a new API key when changing the provider address.';
    return !key && this.localEndpoint ? null : apiKeyProblem(key);
  }
  syncProvider() {
    const baseUrl = this.get('url').value.trim().replace(/\/+$/, '');
    const preset = [...PROVIDER_URLS].find(([, url]) => url === baseUrl)?.[0];
    this.get('provider').value = preset ?? 'custom';
    const nextOrigin = origin(baseUrl);
    if (nextOrigin !== this.providerOrigin) this.clearFetchedModels();
    this.providerOrigin = nextOrigin;
    const local = isLocalApiEndpoint(inferenceEndpoint(baseUrl, this.get('model').value.trim()));
    const context = this.get('context');
    context.min = local ? '8192' : '32768';
    if (local !== this.localEndpoint) {
      this.get('tools').checked = !local;
      context.value = context.min;
    }
    this.localEndpoint = local;
    this.get('key-help').textContent = this.ui.text(
      this.editingProfile?.authMode === 'chatgpt'
        ? 'Using your authorized ChatGPT plan. No API key is needed. Manage the account in AI apps and ChatGPT plan.'
        : this.editingProfile?.hasKey
          ? this.keepsKey()
            ? 'The key is encrypted in your device keystore. Leave the field empty to keep the saved key. It is never shown again or included in diagnostic reports.'
            : 'Enter a new API key when changing the provider address.'
          : local
            ? 'Leave the key blank unless your local server requires one. HTTP is limited to this PC.'
            : 'Each connection has its own encrypted key. Keys are never shown again or included in diagnostic reports.',
    );
    this.refreshExamples(preset);
    this.get('key').setAttribute(
      'aria-required',
      String(!local && !this.keepsKey() && this.editingProfile?.authMode !== 'chatgpt'),
    );
    this.syncEnabled();
  }
  refreshExamples(preset) {
    preset ??= [...PROVIDER_URLS].find(
      ([, url]) => url === this.get('url').value.trim().replace(/\/+$/, ''),
    )?.[0];
    const example = (value) => this.ui.text('Example: {value}', { value });
    this.get('name').placeholder = example(
      preset === 'lemonade'
        ? 'Lemonade'
        : PROVIDER_URLS.has(preset)
          ? providerDisplayName(new URL(PROVIDER_URLS.get(preset)).hostname)
          : 'API',
    );
    this.get('url').placeholder = example(
      PROVIDER_URLS.get(preset) ?? 'https://api.example.com/v1',
    );
    this.get('model').placeholder = example(
      preset === 'lemonade'
        ? 'Phi-4-mini-instruct-NPU'
        : preset === 'huggingface'
          ? 'organization/model-name'
          : ['openrouter', 'proxyapi'].includes(preset)
            ? 'provider/model-name'
            : 'model-id',
    );
    this.get('key').placeholder =
      this.editingProfile?.authMode === 'chatgpt'
        ? this.ui.text('Using ChatGPT plan')
        : this.keepsKey()
          ? this.ui.text('Encrypted')
          : example(
              preset === 'gemini'
                ? 'AIza…'
                : preset === 'huggingface'
                  ? 'hf_…'
                  : preset === 'openrouter'
                    ? 'sk-or-v1-…'
                    : 'API_KEY_FROM_PROVIDER',
            );
    this.get('context').placeholder = '32768';
  }
  syncEnabled() {
    const enabled = !this.get('form').hidden && !this.saving;
    for (const id of ['name', 'provider', 'url', 'model', 'key', 'context', 'fetch-models', 'model-search', 'model-list'])
      this.get(id).disabled = !enabled;
    if (this.editingProfile?.authMode === 'chatgpt')
      for (const id of ['provider', 'url', 'key']) this.get(id).disabled = true;
    const model = this.get('model').value.trim();
    const endpoint = inferenceEndpoint(this.get('url').value.trim(), model);
    const textOnly = isLemonadePhiEndpoint(endpoint, model);
    for (const id of ['tools', 'vision']) {
      const unsupported = textOnly || (id === 'tools' && isLemonadeNpuEndpoint(endpoint, model));
      if (unsupported) this.get(id).checked = false;
      this.get(id).disabled = !enabled || unsupported;
    }
    const needsStorage = !this.localEndpoint || Boolean(normalizeApiKey(this.get('key').value));
    this.get('save').disabled = !enabled || (needsStorage && this.secureStorage === false);
    this.get('add').disabled = Boolean(this.saving);
    this.get('cancel').disabled = Boolean(this.saving);
    for (const [id, row] of this.rows) {
      row.edit.disabled = Boolean(this.saving);
      row.use.disabled = Boolean(this.saving) || row.active || !row.canConnect;
      row.remove.disabled = Boolean(this.saving) || row.active;
      this.renderHealth(id);
    }
    this.syncTestAll();
  }
  setFormOpen(open) {
    this.get('form').hidden = !open;
    this.get('add').setAttribute('aria-expanded', String(open));
    this.syncEnabled();
  }
  clearFetchedModels() {
    this.loadedModels = [];
    this.fetchGeneration = (this.fetchGeneration ?? 0) + 1;
    const list = this.get('model-list');
    const search = this.get('model-search');
    if (list) {
      list.replaceChildren();
      list.hidden = true;
    }
    this.panel.querySelector('label[for="api-model-list"]').hidden = true;
    if (search) {
      search.value = '';
      search.hidden = true;
    }
    this.setFetchStatus('');
  }
  renderModelOptions(filterText = '') {
    const list = this.get('model-list');
    if (!list) return;
    const models = this.loadedModels || [];
    const q = filterText.trim().toLowerCase();
    const filtered = q ? models.filter((m) => m.toLowerCase().includes(q)) : models;
    list.replaceChildren();
    const placeholder = document.createElement('option');
    placeholder.value = '';
    placeholder.textContent = filtered.length
      ? `Tap to choose a model (${filtered.length}${q ? ` of ${models.length}` : ' available'})…`
      : `No models matching "${filterText.trim()}"`;
    list.append(placeholder);
    for (const m of filtered) {
      const opt = document.createElement('option');
      opt.value = m;
      opt.textContent = m;
      list.append(opt);
    }
    const current = this.get('model').value.trim();
    if (current && filtered.includes(current)) list.value = current;
  }
  /** Shows ALL loaded models in the primary dropdown. */
  showModels(models) {
    this.loadedModels = models;
    const list = this.get('model-list');
    const search = this.get('model-search');
    search.value = '';
    search.hidden = models.length < 8;
    list.hidden = false;
    this.panel.querySelector('label[for="api-model-list"]').hidden = false;
    this.renderModelOptions('');
  }
  async fetchModels({ silentFallback = false } = {}) {
    if (!this.api.fetchInferenceModels) return false;
    const btn = this.get('fetch-models');
    const baseUrl = normalizeBaseUrl(this.get('url').value);
    const key = normalizeApiKey(this.get('key').value);
    if (!baseUrl) {
      this.setFetchStatus('Enter a Base URL first.', 'error');
      return false;
    }
    if (!key && !this.keepsKey() && !isLocalApiEndpoint(inferenceEndpoint(baseUrl, ''))) {
      this.setFetchStatus('Enter your API key first.', 'error');
      this.get('key').focus();
      return false;
    }
    this.get('url').value = baseUrl;
    this.syncProvider();
    const generation = (this.fetchGeneration = (this.fetchGeneration ?? 0) + 1);
    btn.disabled = true;
    this.setFetchStatus('Connecting…', 'busy');
    try {
      // 10 s JS guard on top of Kotlin's strict 8 s OkHttp timeouts: never spin forever.
      const res = await withTimeout(
        this.api.fetchInferenceModels({
          baseUrl,
          apiKey: key,
          profileId: this.editingProfile?.id || '',
        }),
        FETCH_GUARD_MS,
        'Timed out after 10 s. Check your internet connection, Base URL and API key.',
      );
      if (generation !== this.fetchGeneration) return false; // provider changed meanwhile
      const models = cleanModelIds(res?.models);
      if (!models.length) {
        this.clearFetchedModels();
        this.fetchGeneration = generation + 1;
        this.setFetchStatus(
          'Connected, but the provider returned no models. Open "Custom Model ID" and type one.',
          'error',
        );
        this.get('custom-model').open = true;
        return false;
      }
      this.showModels(models);
      const current = this.get('model').value.trim();
      if (current && models.includes(current)) this.get('model-list').value = current;
      else if (!current || !silentFallback) {
        this.get('model-list').value = '';
      }
      this.setFetchStatus(`Connected! Loaded ${models.length} models`, 'success');
      this.persistDraft();
      return true;
    } catch (err) {
      if (generation !== this.fetchGeneration) return false;
      this.setFetchStatus(
        String(err?.message || 'Could not connect.').replace(/^Error: /, ''),
        'error',
      );
      return false;
    } finally {
      this.syncEnabled();
    }
  }
  /** Called when Settings closes or another section opens. Never erases what the user typed. */
  clear() {
    this.flushDraft();
  }
}
