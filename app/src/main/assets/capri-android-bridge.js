(() => {
  'use strict';

  const native = window.CapriAndroidBridge || null;
  const listeners = new Set();
  const channel = typeof BroadcastChannel !== 'undefined' ? new BroadcastChannel('capri-android-events') : null;

  document.documentElement.classList.add('capri-android');
  if (document.body) document.body.classList.add('capri-android');
  else document.addEventListener('DOMContentLoaded', () => document.body.classList.add('capri-android'));

  function emitLocal(event) {
    for (const fn of listeners) {
      try {
        fn(event);
      } catch (err) {
        console.error('capri event listener error:', err);
      }
    }
  }

  function dispatchEvent(event, broadcast = true) {
    emitLocal(event);
    if (broadcast && channel) {
      try {
        channel.postMessage(event);
      } catch {}
    }
  }

  if (channel) {
    channel.onmessage = (msg) => {
      if (msg && msg.data && typeof msg.data === 'object') {
        emitLocal(msg.data);
      }
    };
  }

  window.__capriDispatchNativeEvent = (payload) => {
    try {
      const event = typeof payload === 'string' ? JSON.parse(payload) : payload;
      if (!event || typeof event !== 'object') return;
      if (event.type === 'android.back') {
        if (window.__capriHandleBack && window.__capriHandleBack()) return;
        if (native && native.minimizeApp) native.minimizeApp();
        return;
      }
      dispatchEvent(event, false);
    } catch (err) {
      console.error('__capriDispatchNativeEvent failed:', err);
    }
  };

  function callNative(method, arg) {
    if (!native || typeof native[method] !== 'function') return null;
    try {
      const res = arg === undefined ? native[method]() : native[method](typeof arg === 'string' ? arg : JSON.stringify(arg));
      if (res === undefined || res === null || res === '') return null;
      try {
        return JSON.parse(res);
      } catch {
        return res;
      }
    } catch (err) {
      console.error(`Native bridge error (${method}):`, err);
      return { error: err?.message || String(err) };
    }
  }

  async function callNativeAsync(method, arg) {
    const res = callNative(method, arg);
    if (res && res.error) throw new Error(res.error);
    return res;
  }

  // Pending native async callbacks keyed by requestId
  const pendingRequests = new Map();
  window.__capriResolveAsync = (requestId, ok, jsonPayload) => {
    const entry = pendingRequests.get(requestId);
    if (!entry) return;
    pendingRequests.delete(requestId);
    try {
      const data = typeof jsonPayload === 'string' && jsonPayload ? JSON.parse(jsonPayload) : jsonPayload;
      if (ok) entry.resolve(data);
      else entry.reject(new Error(data?.error || data?.message || String(data || 'Request failed')));
    } catch (err) {
      entry.reject(err);
    }
  };

  function invokeNativeAsync(method, payload) {
    if (!native || typeof native[method] !== 'function') {
      return Promise.reject(new Error(`Android bridge method ${method} unavailable`));
    }
    const requestId = 'req_' + Math.random().toString(36).slice(2) + '_' + Date.now();
    return new Promise((resolve, reject) => {
      pendingRequests.set(requestId, { resolve, reject });
      try {
        native[method](requestId, payload === undefined ? '' : JSON.stringify(payload));
      } catch (err) {
        pendingRequests.delete(requestId);
        reject(err);
      }
    });
  }

  // Sprite & Pose Catalog Loader (replicates avatar-catalog.mjs for browser/WebView)
  let catalogCache = null;
  async function loadCapriCatalog() {
    if (catalogCache) return catalogCache;
    const PORTRAIT_KINDS = new Set(['expression', 'micro_frame', 'gaze_frame', 'reaction_expression']);
    const WINK_FRAMES = new Set(['idle-wink_half', 'idle-wink_closed']);

    const [spriteManifest, poseManifest, introManifest, musicManifest] = await Promise.all([
      fetch('/assets/capri/sprites/v1/runtime-sprite-set.json').then((r) => r.json()),
      fetch('/assets/capri/sprites/poses-v2/runtime-poses.json').then((r) => r.json()).catch(() => null),
      fetch('/assets/capri/intro-v1/runtime-intro.json').then((r) => r.json()).catch(() => null),
      fetch('/assets/default/capri-music-v1/runtime-music.json').then((r) => r.json()).catch(() => null),
    ]);

    const frames = (spriteManifest.sprites || []).map((item) => ({
      id: item.id,
      frameId: item.id,
      pose: item.pose,
      expression: item.expression,
      label: item.label || item.id,
      description: item.description || '',
      kind: item.kind,
      canPersist: item.canPersist,
      anchor: item.anchor,
      visibleBounds: item.visibleBounds,
      url: `capri://desktop/sprites/${item.id}.png`,
    }));

    const poseAnchors = new Set(['pose-ceiling', 'pose-ceiling-upside-down', 'pose-dock-left', 'pose-dock-right', 'pose-sit-edge', 'pose-sit-floor', 'pose-crouch', 'pose-sleep']);
    if (poseManifest?.sprites) {
      for (const item of poseManifest.sprites) {
        if (!poseAnchors.has(item.id)) continue;
        frames.push({
          id: item.id,
          frameId: item.id,
          kind: 'reviewed_pose',
          pose: item.pose,
          canPersist: item.anchor?.name === 'ground' && item.id !== 'pose-sleep',
          expression: 'neutral_small_smile',
          label: item.label,
          description: item.description,
          anchor: item.anchor,
          visibleBounds: item.visibleBounds,
          url: `capri://desktop/sprites/${item.id}.png`,
        });
      }
    }

    const musicFrames = (musicManifest?.frames || []).map((item) => ({
      ...item,
      frameId: item.id,
      kind: 'reviewed_music',
      canPersist: false,
      expression: 'happy',
      url: `capri://desktop/sprites/${item.id}.png`,
    }));

    const musicNotes = (musicManifest?.notes || []).map((item) => ({
      ...item,
      url: `capri://desktop/music/${item.file}`,
    }));

    const allFrames = [...frames, ...musicFrames];
    const byId = new Map(allFrames.map((f) => [f.id, f]));
    const sprites = allFrames.filter((f) => f.canPersist !== false);

    for (const action of spriteManifest.actions || []) {
      const frame = byId.get(action.frame);
      if (!frame) continue;
      sprites.push({
        ...frame,
        id: action.id,
        frameId: frame.id,
        animation: action.animation,
        returnTo: action.returnTo,
        canPersist: false,
        label: action.label,
        description: action.description,
      });
    }

    const portraitFrames = allFrames.filter(
      (f) =>
        (f.pose === 'idle' && (PORTRAIT_KINDS.has(f.kind) || WINK_FRAMES.has(f.id))) ||
        (f.kind === 'reviewed_pose' && f.anchor?.name === 'ground'),
    );
    const portraitIds = new Set(portraitFrames.map((f) => f.id));
    const portraitClips = (spriteManifest.clips || []).filter((clip) =>
      clip.frames.every(({ id }) => portraitIds.has(id)),
    );
    const portraitClipIds = new Set(portraitClips.map((c) => c.id));
    const portraitSprites = sprites.filter(
      (s) => portraitIds.has(s.frameId) && (!s.animation || (portraitClipIds.has(s.animation) && portraitIds.has(s.returnTo))),
    );

    const startupIntro = introManifest
      ? {
          canvas: introManifest.canvas || { width: 1254, height: 1254 },
          anchor: introManifest.anchor || { name: 'ground', x: 627, y: 1166 },
          fps: introManifest.fps || 24,
          durationMs: (introManifest.frames || []).reduce((acc, f) => acc + (f.ms || 0), 0),
          frames: (introManifest.frames || []).map((f) => ({
            id: f.id,
            url: `capri://desktop/intro/${f.id}.png`,
            ms: f.ms,
            visibleBounds: f.visibleBounds,
          })),
        }
      : null;

    catalogCache = {
      canvas: spriteManifest.canvas || { width: 1254, height: 1254 },
      avatars: portraitSprites,
      animation: {
        frames: portraitFrames,
        clips: portraitClips,
        autonomy: spriteManifest.autonomy || { enabled: true, startExpanded: true, firstActivityMs: 18000, activityGapMs: 12000 },
        canonicalAnchor: spriteManifest.canonicalAnchor || { name: 'ground', x: 627, y: 1166 },
      },
      musicArtwork: { frames: musicFrames, notes: musicNotes },
      startupIntro,
    };
    return catalogCache;
  }

  // Tap classification & pixel opacity test for authentic CapriCore headpat & tap reactions
  let bodyRegionsPromise = null;
  function loadBodyRegions() {
    if (!bodyRegionsPromise) bodyRegionsPromise = import('./avatar-body-regions.mjs').catch(() => null);
    return bodyRegionsPromise;
  }

  let activeDrag = null;
  let tapStreak = { part: null, count: 0, at: 0 };
  const opacityCanvas = document.createElement('canvas');
  opacityCanvas.width = 128;
  opacityCanvas.height = 128;
  const opacityCtx = opacityCanvas.getContext('2d', { willReadFrequently: true });
  let cachedOpacitySrc = '';
  let cachedOpacityData = null;

  function ensureOpacityMap(spriteEl) {
    if (!spriteEl || !spriteEl.complete || !spriteEl.naturalWidth) return null;
    if (cachedOpacitySrc === spriteEl.src && cachedOpacityData) return cachedOpacityData;
    try {
      opacityCtx.clearRect(0, 0, 128, 128);
      opacityCtx.drawImage(spriteEl, 0, 0, 128, 128);
      cachedOpacityData = opacityCtx.getImageData(0, 0, 128, 128).data;
      cachedOpacitySrc = spriteEl.src;
      return cachedOpacityData;
    } catch {
      return null;
    }
  }

  function classifySpriteTap(frameId, spriteRect, point) {
    if (!spriteRect || !point) return { part: 'head', u: 0.5, v: 0.3 };
    const u = Math.max(0, Math.min(1, (point.x - spriteRect.x) / Math.max(1, spriteRect.width)));
    const v = Math.max(0, Math.min(1, (point.y - spriteRect.y) / Math.max(1, spriteRect.height)));
    const spriteEl = document.getElementById('sprite');
    const alphaData = ensureOpacityMap(spriteEl);
    const opaque = (nu, nv) => {
      if (!alphaData) return true;
      const px = Math.max(0, Math.min(127, Math.floor(nu * 127)));
      const py = Math.max(0, Math.min(127, Math.floor(nv * 127)));
      return alphaData[(py * 128 + px) * 4 + 3] > 24;
    };
    return loadBodyRegions().then((mod) => {
      let part = null;
      if (mod?.avatarBodyPartAt) {
        part = mod.avatarBodyPartAt(u, v, opaque, { dock: 'ground', poseId: frameId || 'neutral' });
      }
      if (!part) {
        part = v < 0.42 ? 'head' : v < 0.68 ? 'torso' : 'legs';
      }
      return { part, u, v };
    });
  }

  // Inline Settings Modal Host inside index.html
  let settingsModal = null;
  let settingsFrame = null;
  function ensureSettingsModal() {
    if (settingsModal) return settingsModal;
    settingsModal = document.getElementById('capri-settings-modal');
    if (!settingsModal) {
      settingsModal = document.createElement('div');
      settingsModal.id = 'capri-settings-modal';
      settingsModal.hidden = true;
      settingsFrame = document.createElement('iframe');
      settingsFrame.id = 'capri-settings-frame';
      settingsFrame.title = 'Capri Settings';
      settingsModal.appendChild(settingsFrame);
      document.body.appendChild(settingsModal);
    } else {
      settingsFrame = document.getElementById('capri-settings-frame');
    }
    return settingsModal;
  }

  // Current avatar revision tracker
  let avatarRevision = 1;
  let currentAvatarId = 'neutral';
  let overlayActive = false;

  const capriApi = Object.freeze({
    isAndroid: true,
    bootstrap: async () => {
      const [catalog, nativeState] = await Promise.all([
        loadCapriCatalog(),
        Promise.resolve(callNative('getBootstrapState') || {}),
      ]);

      currentAvatarId = nativeState.avatar?.id || 'neutral';
      avatarRevision = nativeState.avatar?.revision || 1;
      overlayActive = Boolean(nativeState.overlayActive);

      return {
        attachmentVision: Boolean(nativeState.inference?.vision),
        skills: nativeState.skills || {
          'capri.avatar-interaction': { enabled: true, showButton: true },
          'capri.attachment-viewer': { enabled: false, showButton: false },
          'capri.microphone': { enabled: true, showButton: true },
          'capri.voice-output': { enabled: true, showButton: true },
          'capri.reasoning': { enabled: false, showButton: true, showComposer: true, effort: 'medium' },
          'capri.web-search': { enabled: false, showButton: true, showComposer: true },
          'capri.timers': { enabled: true, showButton: true },
          'capri.owner-memory': { enabled: true, showButton: false, automatic: true },
        },
        thinking: nativeState.thinking || { enabled: false },
        coding: { enabled: false },
        internet: nativeState.internet || { enabled: false },
        time: Array.isArray(nativeState.time) ? nativeState.time : [],
        inference: nativeState.inference || {
          remote: true,
          vision: false,
          setupRequired: true,
          model: 'gemini-3.5-flash-lite',
          providerHost: 'generativelanguage.googleapis.com',
        },
        windowSettings: { alwaysOnTop: true, focusMode: false, avatarOnly: false },
        callCamera: { enabled: false },
        settingsVersions: nativeState.settingsVersions || {},
        screenSettings: { enabled: false },
        spotify: { enabled: false, supported: false },
        models: { installed: [], active: null, supported: false },
        updates: { current: '2.0.0-android', available: false },
        messages: nativeState.messages || [],
        portraitFallback: false,
        offerBeginnerGuide: false,
        companion: nativeState.companion || {
          windowLayout: 'vertical',
          expandOnReply: true,
          replyAutoHide: false,
          replyAutoHideSeconds: 18,
          glitchEnabled: true,
          glitchStrength: 55,
          glitchIntervalSeconds: 35,
          glitchEvents: true,
          floatEnabled: true,
          floatAmplitude: 2.4,
          floatPeriodSeconds: 11,
          teleportStyle: 'lightning',
          teleportColor: '#ff3c68',
          teleportSound: 'spark',
          interfaceTheme: { preset: 'capri', backgroundBrightness: 100, backgroundHue: 192, backgroundSaturation: 45 },
          memoryMonitor: false,
          processGraphs: false,
        },
        startup: { phase: 'ready', progress: 100 },
        backend: nativeState.backend || { phase: 'ready', message: 'Connected' },
        power: { phase: 'awake' },
        warning: null,
        artwork: { mode: 'capri', animated: true, frames: catalog.avatars.length },
        activeTurnId: null,
        language: nativeState.language || 'English',
        sprite: catalog.canvas,
        avatars: catalog.avatars,
        animation: catalog.animation,
        musicArtwork: catalog.musicArtwork,
        musicListening: { enabled: false, supported: false, settings: { enabled: false, notes: true, motion: true } },
        audioRouting: { routes: { speaker: '' }, devices: [] },
        startupIntro: null,
        avatar: { id: currentAvatarId, revision: avatarRevision },
        avatarLayout: nativeState.avatarLayout || { x: 0.5, y: 0.5, zoom: 1, framing: 'face' },
        dimming: nativeState.dimming || { enabled: false, level: 35, softness: 140 },
        voice: nativeState.voice || { enabled: true, volume: 100, ready: true, language: 'en', error: null },
        speech: nativeState.speech || { pauseSeconds: 1.0, microphoneGain: 100 },
        microphone: nativeState.microphone || {
          enabled: false,
          status: 'idle',
          available: true,
          language: 'en',
          wakeState: 'disabled',
          microphoneGain: 100,
        },
        presence: { pinned: nativeState.presencePinned !== false },
        voiceEffects: nativeState.voiceEffects || { enabled: false, preset: 'clean', intensity: 40, mix: 25, reverb: 0, delay: 0, filter: 0, glitch: 0, electronicMix: 0, carrierHz: 60 },
        allowModelCallAudio: false,
        callVoiceVolume: 50,
        languages: nativeState.languages || {
          interface: 'en',
          conversation: 'en',
          customConversation: '',
          recognition: 'follow',
          speech: 'follow',
          autoDetect: false,
        },
        languagePacks: [],
        recognitionAvailability: { ready: true },
        speechAvailability: { en: true },
        speechInstallation: { phase: 'idle' },
        fileAccess: { folders: [] },
        applications: { enabled: false, apps: [] },
        applicationAccess: { enabled: false },
        initiative: nativeState.initiative || { level: 'off' },
        awareness: { enabled: false },
        screen: { enabled: false },
        screenObservation: { active: false },
        lastScreenshot: null,
      };
    },

    send: async (message) => invokeNativeAsync('sendChat', message),
    cancel: async (id) => callNativeAsync('cancelTurn', { id }) || true,
    responsePainted: async () => true,
    thinkingMode: async (enabled) => {
      callNative('setSkillConfig', { id: 'capri.reasoning', enabled });
      return { enabled: Boolean(enabled) };
    },
    internetMode: async (enabled) => {
      callNative('setSkillConfig', { id: 'capri.web-search', enabled });
      return { enabled: Boolean(enabled) };
    },
    setThinkingMode: async (enabled) => ({ enabled: Boolean(enabled) }),
    setInternetMode: async (enabled) => ({ enabled: Boolean(enabled) }),
    coding: async () => ({ enabled: false }),

    // Avatar drag & tap reactions (headpat + body taps)
    startAvatarDrag: async (value) => {
      activeDrag = value;
      return true;
    },
    endAvatarDrag: async ({ click, point } = {}) => {
      const drag = activeDrag;
      activeDrag = null;
      if (!click || !drag) return true;
      const info = await classifySpriteTap(drag.frameId, drag.sprite, point);
      const now = performance.now();
      if (tapStreak.part === info.part && now - tapStreak.at < 3000) {
        tapStreak.count = Math.min(5, tapStreak.count + 1);
      } else {
        tapStreak = { part: info.part, count: 1, at: now };
      }
      if (info.part === 'head') {
        dispatchEvent({ type: 'avatar.headpat', point: point || { x: 200, y: 200 } });
      } else {
        const tone = tapStreak.count >= 3 ? 'boundary' : info.part === 'torso' ? 'curious' : 'neutral';
        dispatchEvent({ type: 'avatar.tap', part: info.part, count: tapStreak.count, tone, pulse: true });
      }
      if (tapStreak.count === 3 && native?.triggerTapReaction) {
        native.triggerTapReaction(JSON.stringify({ part: info.part, headpat: info.part === 'head' }));
      }
      return true;
    },

    selectAvatar: async (id) => {
      currentAvatarId = id;
      avatarRevision++;
      const selection = { id, revision: avatarRevision };
      callNative('savePreference', { key: 'avatarId', value: id });
      dispatchEvent({ type: 'avatar.selection', selection });
      return selection;
    },
    avatarReady: async (selection) => {
      if (selection?.id) callNative('setOverlayFrame', selection.id);
      return true;
    },
    avatarFrameReady: async (frame) => {
      if (frame?.id) callNative('setOverlayFrame', frame.id);
      return true;
    },
    avatarMouth: async (shape) => {
      if (native?.setOverlayMouth) native.setOverlayMouth(String(shape || 'closed'));
      return true;
    },
    avatarReply: async (payload) => {
      if (native?.setOverlaySpeech && payload?.text) native.setOverlaySpeech(String(payload.text));
      return true;
    },
    avatarStatus: async () => true,
    avatarFailed: async () => true,
    setAvatarLayout: async (layout) => {
      callNative('savePreference', { key: 'avatarLayout', value: layout });
      return layout;
    },
    setPresencePinned: async (pinned) => {
      callNative('savePreference', { key: 'presencePinned', value: Boolean(pinned) });
      return { pinned: Boolean(pinned) };
    },

    // Floating Overlay Mode via Teleport / Leave Frame
    windowAction: async (action, value) => {
      if (action === 'leave-frame' || action === 'return-to-frame') {
        const enable = action === 'leave-frame';
        const res = await invokeNativeAsync('toggleFloatingOverlay', { enabled: enable });
        overlayActive = Boolean(res?.active);
        if (window.__capriPlayTeleportFx) window.__capriPlayTeleportFx();
        if (res?.needsPermission) {
          return false;
        }
        return true;
      }
      if (action === 'reset-avatar') {
        const def = { x: 0.5, y: 0.5, zoom: 1, framing: 'face' };
        callNative('savePreference', { key: 'avatarLayout', value: def });
        dispatchEvent({ type: 'avatar.layout', layout: def, reset: true });
        return true;
      }
      if (action === 'reconnect') {
        dispatchEvent({ type: 'backend', phase: 'ready', message: 'Connected' });
        return true;
      }
      if (action === 'sleep') {
        dispatchEvent({ type: 'power.state', phase: 'asleep' });
        return true;
      }
      if (action === 'hide' && native?.minimizeApp) {
        native.minimizeApp();
        return true;
      }
      return true;
    },

    // Overlay settings helpers for CompanionPanel
    overlayStatus: async () => callNative('getOverlayStatus') || { active: overlayActive, hasPermission: false, locked: false, edgeDock: true },
    setOverlayConfig: async (cfg) => callNativeAsync('setOverlayConfig', cfg),
    requestOverlayPermission: async () => callNativeAsync('requestOverlayPermission', {}),

    // Settings Modal (hosts settings.html inside index.html without native tabs)
    openSettings: async (section = 'api') => {
      if (window !== window.top) return true;
      const modal = ensureSettingsModal();
      const targetUrl = `settings.html#${encodeURIComponent(section || 'api')}`;
      if (settingsFrame.getAttribute('src') !== targetUrl) {
        settingsFrame.src = targetUrl;
      } else if (settingsFrame.contentWindow) {
        settingsFrame.contentWindow.location.hash = '#' + encodeURIComponent(section || 'api');
      }
      modal.hidden = false;
      return true;
    },
    closeSettings: async () => {
      if (window !== window.top && window.parent) {
        const modal = window.parent.document.getElementById('capri-settings-modal');
        if (modal) modal.hidden = true;
      } else {
        const modal = document.getElementById('capri-settings-modal');
        if (modal) modal.hidden = true;
      }
      return true;
    },
    settingsReady: async () => true,
    settingsLoading: async () => true,
    settingsRendered: async () => true,
    settingsPreview: async () => true,
    settingsHelp: async () => true,
    settingsVersions: async () => ({}),
    resetSettings: async () => {
      const res = await callNativeAsync('resetSettings', {});
      if (res?.companion) dispatchEvent({ type: 'companion.settings', settings: res.companion, reset: true });
      return res;
    },

    // Brain API (Cloud LLM + EncryptedSharedPreferences + <1s /models fetch)
    inferenceApiStatus: async () => callNativeAsync('getInferenceStatus', {}),
    saveInferenceApi: async (payload) => {
      const res = await invokeNativeAsync('saveInferenceProfile', payload);
      if (res?.inference) dispatchEvent({ type: 'inference.updated', inference: res.inference });
      return res;
    },
    useInferenceApi: async (id) => {
      const res = await invokeNativeAsync('useInferenceProfile', { id });
      if (res?.inference) dispatchEvent({ type: 'inference.updated', inference: res.inference });
      return res;
    },
    removeInferenceApi: async (id) => invokeNativeAsync('removeInferenceProfile', { id }),
    testInferenceApi: async (id) => invokeNativeAsync('testInferenceProfile', { id }),
    fetchInferenceModels: async (payload) => invokeNativeAsync('fetchInferenceModels', payload),
    setInferenceStartup: async (payload) => callNativeAsync('savePreference', { key: 'inferenceStartup', value: payload }) || { startup: payload },

    // Voice API (ElevenLabs, Fish Audio, OpenAI-Compatible TTS, Android System TTS)
    voiceApiStatus: async () => callNativeAsync('getVoiceApiStatus', {}),
    saveVoiceApi: async (payload) => {
      const res = await invokeNativeAsync('saveVoiceApi', payload);
      dispatchEvent({ type: 'voice.settings', ...(res.voice || { enabled: true, volume: 100, ready: true, language: 'en' }) });
      return res;
    },
    testVoiceApi: async () => invokeNativeAsync('testVoiceApi', {}),
    removeVoiceApi: async () => invokeNativeAsync('removeVoiceApi', {}),
    androidTtsVoices: async () => callNativeAsync('getAndroidTtsVoices', {}) || { voices: [] },
    setVoiceEnabled: async (enabled) => {
      const res = await callNativeAsync('setVoiceEnabled', { enabled: Boolean(enabled) });
      dispatchEvent({ type: 'voice.settings', ...res });
      return res;
    },
    setVoiceVolume: async (volume) => {
      const res = await callNativeAsync('setVoiceVolume', { volume: Number(volume) });
      dispatchEvent({ type: 'voice.settings', ...res });
      return res;
    },
    stopVoice: async () => callNativeAsync('stopVoice', {}) || true,
    setVoiceEffects: async (value) => callNativeAsync('savePreference', { key: 'voiceEffects', value }) || value,
    previewVoice: async () => true,

    // Microphone (Android SpeechRecognizer)
    startMicrophone: async () => invokeNativeAsync('startSpeechRecognition', {}),
    listenNow: async () => invokeNativeAsync('startSpeechRecognition', { immediate: true }),
    stopMicrophone: async () => callNativeAsync('stopSpeechRecognition', {}) || true,
    microphoneDevices: async () => [{ id: 'android-mic', label: 'Android Microphone', default: true }],
    setMicrophoneDevice: async () => true,
    setMicrophoneMonitor: async () => true,
    microphoneReady: async () => true,
    microphoneAudio: async () => true,
    microphonePlayback: async () => true,
    speechAvailability: async () => ({ ready: true }),
    speechInstallStatus: async () => ({ phase: 'idle' }),
    setSpeechSettings: async (value) => {
      const saved = await callNativeAsync('savePreference', { key: 'speech', value });
      dispatchEvent({ type: 'speech.settings', settings: value });
      return { settings: value, revision: saved?.revision || '1' };
    },

    // Companion Settings, Personality, Saved Memory & Languages
    setCompanionSettings: async (value) => {
      const res = await callNativeAsync('saveCompanionSettings', value);
      dispatchEvent({ type: 'companion.settings', settings: value });
      return { settings: value, revision: res?.revision || '1' };
    },
    getPersonality: async () => callNativeAsync('getPersonality', {}) || { text: '', communicationStyle: 'neutral' },
    savePersonality: async (text) => {
      const res = await callNativeAsync('savePersonality', { text });
      return res?.text ?? text;
    },
    setCommunicationStyle: async (style) => callNativeAsync('savePreference', { key: 'communicationStyle', value: style }),
    setLanguages: async (value) => {
      await callNativeAsync('savePreference', { key: 'languages', value });
      dispatchEvent({ type: 'languages', settings: value });
      return { settings: value, revision: '1' };
    },
    readSavedMemory: async () => callNativeAsync('getSavedMemory', {}) || { items: [] },
    changeSavedMemory: async (change) => callNativeAsync('changeSavedMemory', change) || { items: [] },
    saveMemory: async (text) => callNativeAsync('changeSavedMemory', { op: 'add', text }),
    resetContext: async () => {
      await callNativeAsync('resetContext', {});
      dispatchEvent({ type: 'conversation.cleared' });
      return true;
    },
    resetMemory: async () => {
      await callNativeAsync('resetMemory', {});
      return true;
    },

    // Timers & Reminders
    timeAction: async (action, payload) => callNativeAsync('timeAction', { action, payload }) || { objects: [] },
    timeStatus: async () => callNativeAsync('timeAction', { action: 'list' }) || { objects: [] },

    // Dimming & Interface state
    setDimming: async (value) => {
      await callNativeAsync('savePreference', { key: 'dimming', value });
      dispatchEvent({ type: 'dimming', settings: value });
      return value;
    },
    glitchFrame: async () => true,
    glitchPreview: async (value) => {
      dispatchEvent({ type: 'glitch.preview', settings: value });
      return true;
    },
    setRegions: async () => true,
    startDrag: async () => true,
    endDrag: async () => true,
    activity: async () => true,
    playbackState: async () => true,
    interfaceBusy: async () => true,
    draftState: async () => true,
    copyMessage: async (id) => {
      const msgs = callNative('getMessages') || [];
      const found = msgs.find((m) => m.id === id);
      if (found?.text && navigator.clipboard?.writeText) await navigator.clipboard.writeText(found.text).catch(() => {});
      return true;
    },
    communityLink: async (id) => {
      const urls = {
        github: 'https://github.com/CapriChooms/CapriCore',
        issues: 'https://github.com/CapriChooms/CapriCore/issues',
        website: 'https://capri-core.com/',
        discord: 'https://discord.gg/capricore',
        boosty: 'https://boosty.to/overyx',
        lava: 'https://app.lava.top/overyx',
      };
      if (urls[id] && native?.openExternalUrl) native.openExternalUrl(urls[id]);
      return true;
    },
    openDonation: async () => {
      if (native?.openExternalUrl) native.openExternalUrl('https://boosty.to/overyx/donate');
      return true;
    },
    confirmAction: async () => true,
    setSkill: async (value) => {
      await callNativeAsync('setSkillConfig', value);
      return value;
    },
    setInitiative: async (value) => {
      await callNativeAsync('savePreference', { key: 'initiative', value });
      return { settings: value, revision: '1' };
    },
    dismissInitiative: async () => true,
    restoreInitiative: async () => true,
    testInitiative: async () => true,
    wakeAudio: async () => null,
    audioRouting: async () => ({ routes: { speaker: '' }, devices: [] }),
    setAudioRoute: async () => true,
    setAudioMicrophone: async () => true,
    callAudioDevices: async () => [],
    callAudioSetup: async () => ({}),
    callAudioCommand: async () => true,
    callCamera: async () => ({ enabled: false }),
    setCallCameraBackground: async () => ({}),
    callCameraBackgroundImage: async () => null,
    publishCameraFrame: async () => true,
    setCameraPreview: async () => true,
    publishCameraPreview: async () => true,
    publishCallAudio: async () => true,
    speakInCall: async () => true,
    screenSources: async () => [],
    applicationAccess: async () => ({ enabled: false }),
    setApplications: async () => ({ enabled: false }),
    setFileFolderWrite: async () => ({}),
    addFileFolder: async () => ({}),
    revokeFileFolder: async () => ({}),
    clearFileFolders: async () => ({}),
    startupIntro: async () => ({ claimed: false }),
    hide: async () => {
      if (native?.minimizeApp) native.minimizeApp();
      return true;
    },
    quit: async () => {
      if (native?.minimizeApp) native.minimizeApp();
      return true;
    },
    reconnect: async () => {
      dispatchEvent({ type: 'backend', phase: 'ready', message: 'Connected' });
      return true;
    },
    desktopAiStatus: async () => ({ installed: [], servers: [] }),
    scanDesktopAi: async () => ({ installed: [], servers: [] }),
    chatGPTPlan: async () => ({ accounts: [] }),
    listModels: async () => ({ installed: [], active: null, supported: false }),
    checkUpdates: async () => ({ current: '2.0.0-android', available: false }),
    knowledgeStatus: async () => ({ folders: [], files: [], totalChunks: 0 }),
    privateMemoryStatus: async () => ({ enabled: false, items: [] }),
    workflowsStatus: async () => ({ workflows: [] }),
    userToolsStatus: async () => ({ tools: [] }),
    codingStatus: async () => ({ enabled: false }),
    chessStatus: async () => ({ enabled: false }),
    discordStatus: async () => ({ enabled: false }),
    developerStatus: async () => ({ enabled: false }),
    openDataFolder: async () => true,
    openLogsFolder: async () => true,
    publishAvatarComposer: async () => true,
    acknowledgeAvatarComposer: async () => true,
    onEvent: (callback) => {
      if (typeof callback !== 'function') throw new TypeError('Expected callback');
      listeners.add(callback);
      return () => listeners.delete(callback);
    },
  });

  window.capri = capriApi;
})();
