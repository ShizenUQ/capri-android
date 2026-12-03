import { draw as drawTeleport, prepareTeleportMotion } from './avatar-teleport-motion.mjs';
import { playTeleportSound } from './avatar-teleport-sound.mjs';

const api = window.capri;

// Shared WebAudio UI Chime Synthesizer
let sharedAudioCtx = null;
function getAudioContext() {
  try {
    const AudioCtx = window.AudioContext || window.webkitAudioContext;
    if (!AudioCtx) return null;
    if (!sharedAudioCtx) sharedAudioCtx = new AudioCtx();
    if (sharedAudioCtx.state === 'suspended') {
      sharedAudioCtx.resume().catch(() => {});
    }
    return sharedAudioCtx;
  } catch {
    return null;
  }
}

function playUiSound(kind = 'click') {
  const ctx = getAudioContext();
  if (!ctx) return;
  try {
    if (kind === 'spark') {
      playTeleportSound(ctx, 'spark');
      return;
    }
    const now = ctx.currentTime;
    const notes =
      kind === 'headpat'
        ? [523.25, 659.25, 783.99]
        : kind === 'emote'
          ? [659.25, 880.0]
          : [587.33];
    notes.forEach((freq, idx) => {
      const osc = ctx.createOscillator();
      const gain = ctx.createGain();
      osc.type = kind === 'headpat' ? 'triangle' : 'sine';
      const t0 = now + idx * 0.055;
      osc.frequency.setValueAtTime(freq, t0);
      gain.gain.setValueAtTime(0.001, t0);
      gain.gain.exponentialRampToValueAtTime(0.06, t0 + 0.015);
      gain.gain.exponentialRampToValueAtTime(0.0001, t0 + 0.16);
      osc.connect(gain);
      gain.connect(ctx.destination);
      osc.start(t0);
      osc.stop(t0 + 0.18);
    });
  } catch {}
}

// 1. Keep CAPRI // PERSONAL LINK and PERCHED ON FRAME labels crisp
function syncHudIdentity() {
  const headerVersion = document.getElementById('capri-header-version');
  if (headerVersion && !headerVersion.dataset.mobileLocked) {
    headerVersion.innerHTML = 'CAPRI <span class="mobile-personal-link">// PERSONAL LINK</span>';
  }
  const portraitStatus = document.querySelector('#portrait-panel .portrait-status');
  if (portraitStatus && !portraitStatus.querySelector('.perched-prefix')) {
    const labelSpan = portraitStatus.querySelector('[data-signal-label]');
    portraitStatus.textContent = '';
    const prefix = document.createElement('span');
    prefix.className = 'perched-prefix';
    prefix.textContent = 'PERCHED ON FRAME // ';
    portraitStatus.append(prefix);
    if (labelSpan) portraitStatus.append(labelSpan);
  }
}

syncHudIdentity();
const headerObserver = new MutationObserver(() => {
  const headerVersion = document.getElementById('capri-header-version');
  if (headerVersion && !headerVersion.querySelector('.mobile-personal-link')) {
    headerVersion.innerHTML = 'CAPRI <span class="mobile-personal-link">// PERSONAL LINK</span>';
  }
});
const hvEl = document.getElementById('capri-header-version');
if (hvEl) headerObserver.observe(hvEl, { childList: true });

// 2. Heart (Headpat), ! (Emote), and Teleport FX Toolbar Reactions
function getSpriteHeadPoint() {
  const sprite = document.getElementById('sprite');
  if (!sprite) return { x: window.innerWidth * 0.5, y: window.innerHeight * 0.45 };
  const rect = sprite.getBoundingClientRect();
  return {
    x: rect.left + rect.width * 0.5,
    y: rect.top + rect.height * 0.24,
  };
}

const heartBtn = document.getElementById('support-author');
if (heartBtn) {
  heartBtn.title = 'Headpat Capri';
  heartBtn.setAttribute('aria-label', 'Headpat Capri');
  heartBtn.addEventListener(
    'click',
    (e) => {
      e.stopImmediatePropagation();
      e.preventDefault();
      playUiSound('headpat');
      const point = getSpriteHeadPoint();
      window.__capriDispatchNativeEvent?.({ type: 'avatar.headpat', point });
      api.triggerTapReaction?.({ part: 'head', headpat: true }).catch(() => {});
    },
    { capture: true },
  );
}

const EMOTE_TONES = ['curious', 'happy', 'boundary', 'neutral'];
let emoteIndex = 0;
const emoteBtn = document.getElementById('report-bug');
if (emoteBtn) {
  emoteBtn.title = 'Play Capri Emote';
  emoteBtn.setAttribute('aria-label', 'Play Capri Emote');
  emoteBtn.addEventListener(
    'click',
    (e) => {
      e.stopImmediatePropagation();
      e.preventDefault();
      playUiSound('emote');
      emoteIndex += 1;
      if (emoteIndex % 4 === 0) {
        window.__capriDispatchNativeEvent?.({ type: 'avatar.wave' });
      } else {
        const tone = EMOTE_TONES[(emoteIndex - 1) % EMOTE_TONES.length];
        window.__capriDispatchNativeEvent?.({
          type: 'avatar.tap',
          part: 'torso',
          count: ((emoteIndex - 1) % 3) + 1,
          tone,
          pulse: true,
        });
      }
    },
    { capture: true },
  );
}

document.getElementById('presence-toggle')?.addEventListener('click', () => {
  window.__capriPlayTeleportFx?.();
});

// 3. Font Size Cycler (Aa)
const FONT_SCALES = [
  { scale: 1, label: 'M' },
  { scale: 1.15, label: 'L' },
  { scale: 1.32, label: 'XL' },
  { scale: 0.88, label: 'S' },
];
let fontIndex = Number(localStorage.getItem('capri.mobile.fontIndex') || '0');
if (!Number.isInteger(fontIndex) || fontIndex < 0 || fontIndex >= FONT_SCALES.length) fontIndex = 0;

function applyFontScale() {
  const current = FONT_SCALES[fontIndex];
  document.documentElement.style.setProperty('--capri-font-scale', String(current.scale));
  const btn = document.getElementById('font-size-toggle');
  if (btn) btn.title = `Font size: ${current.label}`;
}
applyFontScale();

document.getElementById('font-size-toggle')?.addEventListener('click', () => {
  playUiSound('click');
  fontIndex = (fontIndex + 1) % FONT_SCALES.length;
  localStorage.setItem('capri.mobile.fontIndex', String(fontIndex));
  applyFontScale();
});

// 4. Avatar Gallery Grid Modal (loads immediately from runtime-sprite-set.json & runtime-poses.json)
const galleryPanel = document.getElementById('avatar-gallery-panel');
const galleryGrid = document.getElementById('avatar-gallery-grid');
let galleryLoaded = false;

async function populateAvatarGallery() {
  if (!galleryGrid) return;
  if (!galleryLoaded) {
    galleryLoaded = true;
    try {
      const [v1, poses] = await Promise.all([
        fetch('/assets/capri/sprites/v1/runtime-sprite-set.json').then((r) => r.json()),
        fetch('/assets/capri/sprites/poses-v2/runtime-poses.json').then((r) => r.json()).catch(() => ({ sprites: [] })),
      ]);
      const items = [
        ...(v1.sprites || [])
          .filter((s) => s.canPersist !== false)
          .map((s) => ({
            id: s.id,
            label: s.label || s.id,
            src: `/assets/capri/sprites/v1/${s.file}`,
          })),
        ...(poses.sprites || [])
          .filter((p) => p.anchor?.name === 'ground' && p.id !== 'pose-sleep')
          .map((p) => ({
            id: p.id,
            label: p.label || p.id,
            src: `/assets/capri/sprites/poses-v2/PNG/${p.file}`,
          })),
      ];
      galleryGrid.replaceChildren();
      for (const item of items) {
        const card = document.createElement('button');
        card.type = 'button';
        card.className = 'avatar-gallery-card';
        card.dataset.avatarId = item.id;
        const img = document.createElement('img');
        img.src = item.src;
        img.alt = item.label;
        img.loading = 'lazy';
        const span = document.createElement('span');
        span.textContent = item.label.replace(/^Standing\s*·\s*/i, '');
        card.append(img, span);
        card.onclick = async () => {
          playUiSound('click');
          galleryGrid.querySelectorAll('.avatar-gallery-card').forEach((el) => {
            el.dataset.active = String(el === card);
          });
          await api.selectAvatar(item.id);
          galleryPanel.hidden = true;
        };
        galleryGrid.append(card);
      }
    } catch (err) {
      galleryLoaded = false;
      console.error('Failed to populate avatar gallery:', err);
    }
  }
  const activeId = document.getElementById('sprite')?.dataset?.avatar;
  galleryGrid.querySelectorAll('.avatar-gallery-card').forEach((el) => {
    el.dataset.active = String(el.dataset.avatarId === activeId);
  });
}

document.getElementById('avatar-gallery-toggle')?.addEventListener('click', async () => {
  if (!galleryPanel) return;
  playUiSound('click');
  const open = galleryPanel.hidden;
  if (visualFxPanel) visualFxPanel.hidden = true;
  if (open) await populateAvatarGallery();
  galleryPanel.hidden = !open;
});

document.getElementById('avatar-gallery-close')?.addEventListener('click', () => {
  if (galleryPanel) galleryPanel.hidden = true;
});

document.querySelectorAll('[data-gallery-action]').forEach((btn) => {
  btn.addEventListener('click', async () => {
    playUiSound('emote');
    const action = btn.dataset.galleryAction;
    if (action === 'wave') {
      window.__capriDispatchNativeEvent?.({ type: 'avatar.wave' });
    } else {
      await api.selectAvatar(action);
    }
    if (galleryPanel) galleryPanel.hidden = true;
  });
});

// 5. Visual FX (≈) Panel & Lightning Teleport Canvas Effect
const visualFxPanel = document.getElementById('visual-fx-panel');
const fxGlitchToggle = document.getElementById('fx-glitch-toggle');
const fxStrengthRange = document.getElementById('fx-glitch-strength');
const fxCrtToggle = document.getElementById('fx-crt-toggle');

function applyVisualFxPrefs() {
  const enabled = fxGlitchToggle ? fxGlitchToggle.checked : true;
  const strength = fxStrengthRange ? Number(fxStrengthRange.value) : 55;
  const crt = fxCrtToggle ? fxCrtToggle.checked : true;
  const crtCanvas = document.getElementById('crt-screen');
  if (crtCanvas) crtCanvas.style.display = crt ? '' : 'none';
  window.__capriDispatchNativeEvent?.({
    type: 'glitch.preview',
    settings: { glitchEnabled: enabled, glitchStrength: strength, glitchIntervalSeconds: 35, glitchEvents: enabled },
  });
}

document.getElementById('visual-fx-toggle')?.addEventListener('click', () => {
  if (!visualFxPanel) return;
  playUiSound('click');
  if (galleryPanel) galleryPanel.hidden = true;
  visualFxPanel.hidden = !visualFxPanel.hidden;
});

document.getElementById('visual-fx-close')?.addEventListener('click', () => {
  if (visualFxPanel) visualFxPanel.hidden = true;
});

fxGlitchToggle?.addEventListener('change', applyVisualFxPrefs);
fxStrengthRange?.addEventListener('input', applyVisualFxPrefs);
fxCrtToggle?.addEventListener('change', applyVisualFxPrefs);

document.getElementById('fx-burst-test')?.addEventListener('click', () => {
  playUiSound('emote');
  applyVisualFxPrefs();
});

document.getElementById('fx-teleport-test')?.addEventListener('click', () => {
  if (visualFxPanel) visualFxPanel.hidden = true;
  window.__capriPlayTeleportFx?.();
});

// Lightning teleport FX on #frame-fx
let teleportAnimId = 0;
window.__capriPlayTeleportFx = () => {
  const canvas = document.getElementById('frame-fx');
  const sprite = document.getElementById('sprite');
  if (!canvas || !sprite) return;
  const ctx = canvas.getContext('2d');
  if (!ctx) return;

  playUiSound('spark');

  const rect = sprite.getBoundingClientRect();
  const bounds = { width: window.innerWidth, height: window.innerHeight };
  const scale = Math.max(120, Math.min(rect.width || 240, 320));
  const from = { x: rect.left + rect.width * 0.5, y: rect.bottom - 12, scale };
  const to = { x: rect.left + rect.width * 0.5, y: rect.bottom - 12, scale };
  const motion = prepareTeleportMotion({
    from,
    to,
    seed: Math.floor(Math.random() * 100000),
    scale,
    bounds,
    effects: { teleportColor: '#ff3c68', teleportIntensity: 85, teleportJaggedness: 65, teleportBranches: 75 },
  });

  cancelAnimationFrame(teleportAnimId);
  let frame = 0;
  const started = performance.now();
  const renderStep = (now) => {
    frame = Math.floor((now - started) / 28);
    ctx.clearRect(0, 0, canvas.width, canvas.height);
    const phase = drawTeleport(ctx, {
      frame,
      from,
      to,
      seed: motion.profile.seed,
      scale,
      bounds,
      materialize: false,
      motion,
      drawCapri: () => {},
    });
    if (phase !== 'idle' && frame < 18) {
      teleportAnimId = requestAnimationFrame(renderStep);
    } else {
      ctx.clearRect(0, 0, canvas.width, canvas.height);
    }
  };
  teleportAnimId = requestAnimationFrame(renderStep);
};

// 6. Keep Teleport / Leave Frame button (#avatar-detach) enabled for Floating Overlay pop-out
const detachBtn = document.getElementById('avatar-detach');
if (detachBtn) {
  const detachObserver = new MutationObserver(() => {
    if (detachBtn.disabled) detachBtn.disabled = false;
  });
  detachObserver.observe(detachBtn, { attributes: true, attributeFilter: ['disabled'] });
  detachBtn.disabled = false;
  detachBtn.addEventListener('click', () => {
    window.__capriPlayTeleportFx?.();
  });
}

// 7. Pinch-to-Zoom on Sprite Region
const spriteRegion = document.getElementById('sprite-region');
let pinchStartDist = 0;
if (spriteRegion) {
  const dist = (t1, t2) => Math.hypot(t2.clientX - t1.clientX, t2.clientY - t1.clientY);
  spriteRegion.addEventListener(
    'touchstart',
    (e) => {
      if (e.touches.length === 2) {
        pinchStartDist = dist(e.touches[0], e.touches[1]);
      }
    },
    { passive: true },
  );
  spriteRegion.addEventListener(
    'touchmove',
    (e) => {
      if (e.touches.length === 2 && pinchStartDist > 0) {
        const currentDist = dist(e.touches[0], e.touches[1]);
        const delta = (pinchStartDist - currentDist) * 1.4;
        pinchStartDist = currentDist;
        const cx = (e.touches[0].clientX + e.touches[1].clientX) / 2;
        const cy = (e.touches[0].clientY + e.touches[1].clientY) / 2;
        spriteRegion.dispatchEvent(new WheelEvent('wheel', { deltaY: delta, clientX: cx, clientY: cy, bubbles: true, cancelable: true }));
      }
    },
    { passive: true },
  );
}

// 8. Soft-Keyboard / VisualViewport Reflow
function syncViewportHeight() {
  const h = window.visualViewport?.height || window.innerHeight;
  if (h > 0) {
    document.documentElement.style.setProperty('--capri-vvh', `${Math.round(h)}px`);
  }
  window.dispatchEvent(new Event('resize'));
}
if (window.visualViewport) {
  window.visualViewport.addEventListener('resize', syncViewportHeight);
  syncViewportHeight();
}

// 9. Hardware Back Button Handler
window.__capriHandleBack = () => {
  const settingsModal = document.getElementById('capri-settings-modal');
  if (settingsModal && !settingsModal.hidden) {
    settingsModal.hidden = true;
    return true;
  }
  if (galleryPanel && !galleryPanel.hidden) {
    galleryPanel.hidden = true;
    return true;
  }
  if (visualFxPanel && !visualFxPanel.hidden) {
    visualFxPanel.hidden = true;
    return true;
  }
  const languagePanel = document.getElementById('language-panel');
  if (languagePanel && !languagePanel.hidden) {
    languagePanel.querySelector('button[data-close], .preferences-close')?.click();
    languagePanel.hidden = true;
    return true;
  }
  const historyPanel = document.getElementById('history-panel');
  if (historyPanel && !historyPanel.hidden) {
    document.getElementById('history-close')?.click();
    return true;
  }
  const guide = document.getElementById('capri-guide');
  if (guide && !guide.hidden) {
    document.getElementById('guide-close')?.click();
    return true;
  }
  return false;
};

// 10. Refresh header model label when Inference changes in Settings
api.onEvent((event) => {
  if (event.type === 'inference.updated' && event.inference) {
    const label = document.getElementById('inference-label');
    if (label) {
      const mode = label.querySelector('#inference-mode');
      const detail = label.querySelector('#inference-detail');
      const model = label.querySelector('#inference-model');
      if (mode) mode.textContent = 'API';
      if (detail) detail.textContent = event.inference.providerHost || 'Cloud';
      if (model) {
        model.textContent = event.inference.model || '';
        model.hidden = !model.textContent;
      }
      label.dataset.mode = 'api';
      label.hidden = false;
    }
  }
});
