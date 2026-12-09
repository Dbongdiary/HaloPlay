/* HaloPlay's local glass interface. All receiver state and actions come from Android. */
(() => {
  'use strict';
  const $ = (selector, scope = document) => scope.querySelector(selector);
  const $$ = (selector, scope = document) => [...scope.querySelectorAll(selector)];
  const esc = value => String(value ?? '').replace(/[&<>"']/g, char => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[char]));
  const icon = name => `<svg class="icon" viewBox="0 0 24 24" aria-hidden="true">${window.HaloIcons[name] || window.HaloIcons.info}</svg>`;
  const hydrate = (scope = document) => $$('[data-icon]', scope).forEach(node => { node.innerHTML = icon(node.dataset.icon); });
  const routes = new Set(['home', 'carplay', 'settings', 'device', 'help']);
  const media = window.matchMedia('(prefers-color-scheme: light)');
  const initialRoute = location.hash.slice(1);
  let initialSheet = ['picture','setup'].includes(initialRoute) ? initialRoute : null;
  let state = null, bridge = null, route = initialRoute === 'picture' ? 'carplay' : routes.has(initialRoute) ? initialRoute : 'home';
  let controlsVisible = initialRoute !== 'carplay', fullscreen = initialRoute === 'carplay', modal = null, wizardStep = 0, wizardTransport = 'wireless';
  let lastFocus = null, modalParent = null, requestId = 0, toastTimer = null, lastViewport = '', renderFingerprint = '', pointerDown = false, deferredRender = false;
  let networkForm = {mode:'manual', ssid:'', password:''};
  let expandedAdvanced = false, lastPhones = '', browserTheme = 'dark', pillExpanded = false, rainHoldTimer = null;
  const biker = () => state?.biker || {};
  const rearCam = () => state?.rearCam || {};
  const packRadar = () => state?.packRadar || {};
  const packIntercom = () => state?.packIntercom || {};
  const pending = new Map(), rangeTimers = new Map();
  const settings = () => state?.settings || {};
  const connected = () => state?.session?.active === true;
  const running = () => state?.session?.running === true;
  const sessionError = () => state?.session?.phase === 'error';
  const sessionLabel = () => !state ? 'Waiting for Android' : sessionError() ? 'Needs attention' : connected() ? 'Connected' : state.session?.status === 'connecting' ? 'Connecting' : 'Ready to connect';
  const phoneName = () => state?.phone?.name || (state?.phone?.selected ? 'Selected iPhone' : 'Choose your iPhone');
  const valueText = value => value === true ? 'On' : value === false ? 'Off' : value == null || value === '' ? 'Not available' : String(value);
  const button = (label, action, symbol = 'arrow', kind = 'secondary', disabled = false) => `<button class="${kind}-button" data-action="${action}" ${disabled ? 'disabled' : ''}>${symbol ? icon(symbol) : ''}<span>${label}</span></button>`;
  const disabled = () => !bridge || !state;
  const themeValue = () => settings().theme || browserTheme;
  const appearance = () => themeValue() === 'auto' ? (typeof state?.app?.darkAppearance === 'boolean' ? (state.app.darkAppearance ? 'dark' : 'light') : (media.matches ? 'light' : 'dark')) : themeValue();
  const transportLabel = () => state?.connection?.transport === 'usb' ? 'USB cable' : 'Wireless CarPlay';
  const modeLabel = () => ({wifi_p2p:'Wi-Fi Direct', manual:'Android hotspot', existing_wifi:'Existing Wi-Fi'})[state?.connection?.wirelessMode] || 'Wireless';
  function applyAppearance() {
    document.documentElement.dataset.theme = appearance() === 'light' ? 'light' : 'dark';
    document.documentElement.dataset.accent = settings().accent || 'aurora';
    document.documentElement.dataset.effects = settings().lightGlass === true ? 'light' : 'full';
    document.documentElement.dataset.glove = settings().gloveMode === true ? 'true' : 'false';
    document.documentElement.dataset.contrast = (settings().sunlightBoost === true || settings().gloveMode === true) ? 'high' : 'normal';
    const wp = settings().wallpaper;
    const customUrl = wp === 'custom' && state?.customWallpaper?.active && state?.customWallpaper?.dataUrl ? state.customWallpaper.dataUrl : '';
    document.documentElement.dataset.wallpaper = wp === 'maverick' ? 'maverick' : wp === 'stealth' ? 'stealth' : customUrl ? 'custom' : 'aurora';
    if (customUrl) document.documentElement.style.setProperty('--custom-wallpaper', `url("${customUrl}")`);
    else document.documentElement.style.removeProperty('--custom-wallpaper');
    document.documentElement.dataset.motion = mediaReduce.matches ? 'reduce' : 'full';
    const themeButton = $('[data-action="toggle-theme"]');
    if (themeButton) { themeButton.innerHTML = icon(appearance() === 'light' ? 'moon' : 'sun'); themeButton.setAttribute('aria-label', appearance() === 'light' ? 'Use night appearance' : 'Use day appearance'); }
  }
  const mediaReduce = window.matchMedia('(prefers-reduced-motion: reduce)');
  function post(action, payload = {}, options = {}) {
    if (!bridge) {
      if (!options.silent) toast('HaloPlay is still starting. Please try again in a moment.');
      return Promise.resolve({ok:false, error:{code:'NO_BRIDGE', message:'Android is not connected to this interface.'}});
    }
    const id = `halo-${++requestId}`;
    return new Promise(resolve => {
      const timer = setTimeout(() => {
        pending.delete(id);
        const reply = {ok:false, error:{code:'TIMEOUT', message:'Android has not replied yet. Check the current receiver state before trying again.'}};
        if (!options.silent) toast('Waiting for Android. Open Device to refresh the receiver status.');
        resolve(reply);
      }, ['requestPermission','connect','reconnect','disconnect'].includes(action) ? 60000 : 10000);
      pending.set(id, {resolve, timer, action, options});
      try { bridge.postMessage(JSON.stringify({id, action, payload})); }
      catch (_) { clearTimeout(timer); pending.delete(id); resolve({ok:false,error:{code:'BRIDGE_UNAVAILABLE',message:'The Android connection is unavailable.'}}); }
    });
  }
  async function command(action, payload = {}, options = {}) {
    const reply = await post(action, payload, options);
    if (reply.ok !== true) {
      if (!options.silent && reply.error?.code !== 'NO_BRIDGE' && reply.error?.code !== 'TIMEOUT') handleError(reply.error);
      return reply;
    }
    const result = reply.result;
    if (result?.state) acceptState(result.state);
    else if (action === 'getState' && result?.session) acceptState(result);
    if (action === 'listPhones') {
      const phones = Array.isArray(result) ? result : result?.phones;
      if (phones && state) { state = {...state, phones}; if (modal === 'phones') renderModal(); }
    }
    if (options.success) toast(options.success);
    return reply;
  }
  function handleError(error = {}) {
    const code = error.code;
    if (code === 'CHOOSE_PHONE') { openModal('phones'); command('listPhones', {}, {silent:true}); return; }
    if (code === 'CONFIRM_RECONNECT') { openModal('reconnect'); return; }
    if (code === 'NETWORK_SETUP_REQUIRED') { openModal('network'); return; }
    if (code === 'BLUETOOTH_OFF') { openModal('bluetooth'); return; }
    if (['BLUETOOTH_PERMISSION_REQUIRED','MICROPHONE_REQUIRED','PERMISSION_DENIED','LOCATION_REQUIRED'].includes(code)) { openModal('permissions'); return; }
    if (code === 'WIFI_OFF') { openModal({type:'wifi-off',title:'Turn on Wi-Fi.',message:error.message || 'Enable Wi-Fi for your local CarPlay connection.'}); return; }
    openModal({type:'message', title:code === 'PERMISSION_REQUIRED' ? 'One permission to go.' : 'Let’s try that again.', message:error.message || 'Android could not complete that action.'});
  }
  function acceptState(next) {
    if (!next || typeof next !== 'object' || Array.isArray(next) || !next.session) return;
    state = next;
    applyAppearance();
    $('#display-name').textContent = state.diagnostics?.model || state.diagnostics?.deviceModel || 'Android receiver';
    $('#runtime-label').textContent = connected() ? 'CARPLAY CONNECTED' : 'LOCAL RECEIVER';
    $('#header-status-dot').classList.toggle('muted', !connected());
    const fingerprint = JSON.stringify([state.app, state.session, state.phone, state.connection, state.permissions, state.settings, state.settingsSchema, state.onboarding, state.picture, state.safeArea, state.customWallpaper?.available, state.customWallpaper?.active, state.biker, state.rearCam, state.packRadar, state.packIntercom, route === 'device' ? state.diagnostics : null]);
    if (fingerprint !== renderFingerprint) {
      renderFingerprint = fingerprint;
      if (pointerDown || document.activeElement?.matches('input[type="text"],input[type="password"]')) deferredRender = true;
      else render();
    }
    if (modal === 'phones' && JSON.stringify(state.phones) !== lastPhones) renderModal();
    if (initialSheet) { const sheet = initialSheet; initialSheet = null; openModal(sheet); }
    const status = $('#wizard-native-status');
    if (status) status.textContent = state.session.message || sessionLabel();
    scheduleViewport();
  }
  function receive(envelope) {
    try { if (typeof envelope === 'string') envelope = JSON.parse(envelope); } catch (_) { return; }
    if (!envelope || typeof envelope !== 'object') return;
    if (envelope.type === 'back') { if (!back()) command('app.close',{}, {silent:true}); return; }
    if (envelope.type === 'navigate') { navigate(String(envelope.route || 'home')); return; }
    if (envelope.type === 'state') { acceptState(envelope.state); return; }
    const request = pending.get(String(envelope.id));
    if (!request) return;
    pending.delete(String(envelope.id)); clearTimeout(request.timer);
    request.resolve(envelope.ok === true ? envelope : {ok:false,error:envelope.error || {code:'NO_CONFIRMATION',message:'No confirmation was returned by Android.'}});
  }
  function bindBridge(port) {
    if (bridge) return;
    bridge = {postMessage:json => port.postMessage(json)};
    window.HaloNative = Object.freeze(bridge);
    port.onmessage = event => receive(event.data);
    port.start?.();
    command('getState', {}, {silent:true});
    scheduleViewport();
  }
  window.addEventListener('message', event => {
    if (event.data === 'haloplay.bridge.v1' && event.ports?.[0]) bindBridge(event.ports[0]);
  });

  function statePill() { return `<span class="state-pill ${sessionError() ? 'error' : connected() ? 'connected' : running() ? 'pending' : 'waiting'}"><span class="status-dot"></span>${esc(sessionLabel())}</span>`; }
  function heading(eyebrow, title, text, extra = '') { return `<div class="page-heading"><div><p class="eyebrow">${eyebrow}</p><h1>${title}</h1>${text ? `<p>${text}</p>` : ''}</div>${extra}</div>`; }
  function browserNote() { return !bridge ? `<div class="browser-note">${icon('info')}<span>Starting HaloPlay…</span></div>` : ''; }
  function heroScene() { return `<div class="hero-scene" aria-hidden="true"><div class="scene-halo"></div><div class="scene-arc"></div><div class="scene-arc two"></div><div class="scene-phone"><div class="scene-phone-screen">${icon('phone')}</div></div><div class="scene-link">${icon('link')}</div><div class="scene-display"><div class="scene-display-screen"><div class="scene-tile">${icon('navigation')}</div><div class="scene-tile small">${icon('music')}</div></div></div></div>`; }
  function homeView() {
    const isUsb = state?.connection?.transport === 'usb';
    const caption = state?.session?.message || (connected() ? 'Your iPhone is ready. Open your familiar CarPlay screen.' : state?.phone?.selected ? 'Keep Bluetooth and Wi-Fi on. Your saved setup stays on this device.' : 'Choose your iPhone and set up a local connection.');
    return `<section class="home-page" data-screen="home"><div class="hero-grid"><div class="hero-copy"><p class="eyebrow">YOUR DRIVE, UNINTERRUPTED.</p><h1>A familiar drive.<br><span class="soft">A little more glass.</span></h1><p>Your maps, music and conversations.<br>CarPlay, on the display you already have.</p>${heroScene()}</div><div class="connection-card glass"><div class="card-kicker"><span>YOUR CONNECTION</span><span class="status-dot ${connected() ? '' : 'muted'}"></span></div><div class="device-profile"><span class="device-symbol">${icon('phone')}</span><div><h2 class="phone-name">${esc(phoneName())}</h2><p>${esc(sessionLabel())}</p></div><button class="round-button" data-action="choose-phone" aria-label="Choose iPhone" ${disabled() ? 'disabled' : ''}>${icon('edit')}</button></div><div class="connection-method" aria-label="Connection method"><button class="method-button" data-action="method-wireless" aria-pressed="${!isUsb}" ${disabled() ? 'disabled' : ''}>${icon('wifi')}Wireless</button><button class="method-button" data-action="method-usb" aria-pressed="${isUsb}" ${disabled() ? 'disabled' : ''}>${icon('usb')}USB cable</button></div><p class="connection-caption status-description">${esc(caption)}</p>${button(connected() ? 'Open CarPlay' : running() ? 'View connection' : 'Connect iPhone', connected() ? 'open-carplay' : running() ? 'view-connection' : 'connect', connected() ? 'monitor' : 'arrow', 'primary', disabled())}<div class="button-row">${button('Connection setup','setup','sliders','secondary',disabled())}${connected() || running() ? `<button class="secondary-button" data-action="disconnect-confirm" aria-label="Disconnect iPhone">${icon('unplug')}</button>` : ''}</div><p class="card-footnote">No account. A local connection between your devices.</p></div></div><div class="home-bottom"><div class="preview-notice">${icon('shield')}<p><strong>Built around your drive.</strong><br>Settings stay here. CarPlay comes directly from your iPhone.</p></div><div class="quick-links"><button class="quick-link" data-route="settings">${icon('spark')}<span><strong>Make it yours</strong><small>Appearance &amp; controls</small></span></button><button class="quick-link" data-route="help">${icon('help')}<span><strong>A smooth start</strong><small>Connection help</small></span></button></div></div>${browserNote()}</section>`;
  }
  function themeControl() { return `<div class="segmented" aria-label="HaloPlay appearance">${[['auto','Auto'],['light','Day'],['dark','Night']].map(([value,label]) => `<button data-theme-value="${value}" aria-pressed="${themeValue() === value}">${label}</button>`).join('')}</div>`; }
  function rideHudView() {
    if (!fullscreen || route !== 'carplay' || (settings().telemetryHud === false && !packRadar().active && !packIntercom().running) || modal || biker().crashState === 'countdown') return '';
    const b = biker(), pr = packRadar(), pi = packIntercom();
    const parts = [];
    if (settings().telemetryHud !== false) {
      const speedText = b.hasGpsSpeed ? `${b.speed} ${b.speedUnit === 'mph' ? 'mph' : 'km/h'}` : `-- ${b.speedUnit === 'mph' ? 'mph' : 'km/h'}`;
      const lean = Number(b.leanAngle || 0);
      const leanText = lean < 0 ? `L ${Math.abs(lean)}°` : lean > 0 ? `R ${lean}°` : '0°';
      const battText = b.batteryPercent >= 0 ? `${b.batteryPercent}%${b.charging ? ' ⚡' : ''}` : '--%';
      const tempVal = Number(b.tempC || 0);
      const tempText = tempVal > 0 ? `${tempVal.toFixed(1)}°C` : '--°C';
      const thermalClass = b.thermalState === 'hot' ? 'hud-hot' : b.thermalState === 'warm' ? 'hud-warm' : '';
      const thermalTag = b.thermalState === 'hot' ? ' · DIMMED' : b.thermalState === 'warm' ? ' · WARM' : '';
      parts.push(`<span>${esc(speedText)}</span>`, `<span>${esc(leanText)}</span>`, `<span>${esc(battText)}</span>`, `<span class="${thermalClass}">${esc(tempText + thermalTag)}</span>`);
    }
    if (pr.active) {
      const packSummary = pr.peerCrashAlert
        ? 'PACK CRASH ALERT'
        : pr.peerCount > 0
          ? `Pack ${pr.peerCount} · ${pr.spreadMeters}m${pr.behindCount > 0 ? ` · ${pr.behindCount} behind` : ''}`
          : `Pack ${pr.packCode || 'HALO1'} · 0 peers`;
      parts.push(`<span class="${pr.peerCrashAlert ? 'hud-hot' : 'hud-pack'}">${esc(packSummary)}</span>`);
    }
    if (pi.running) {
      const micText = pi.muted ? 'Mic muted' : pi.transmitting ? 'TX LIVE' : pi.activeSpeakers > 0 ? `${pi.activeSpeakers} talking` : 'Intercom';
      parts.push(`<span class="${pi.transmitting ? 'hud-tx' : ''}">${esc(micText)}</span>`);
    }
    return `<div id="ride-hud-strip" class="ride-hud-strip" aria-label="Ride telemetry">${parts.join('<span class="hud-sep">·</span>')}</div>`;
  }
  function rearCamBadgeView() {
    if (!fullscreen || route !== 'carplay' || !rearCam().visible || modal || biker().rainLock) return '';
    const rc = rearCam();
    return `<div id="rearcam-controls" class="rearcam-controls glass"><button class="rearcam-btn ${rc.recording ? 'rec-active' : ''}" data-action="pill-rearcam-rec">${rc.recording ? `● REC ${rc.recordingSeconds}s` : '● REC'}</button><button class="rearcam-btn" data-action="pill-rearcam" aria-label="Hide rear-view camera">${icon('x')}</button></div>`;
  }
  function rainLockView() {
    if (!biker().rainLock) return '';
    return `<div id="rain-lock-banner" class="rain-lock-banner glass" role="status"><span class="rain-lock-title">Rain Lock active · Screen touches blocked</span><button id="rain-unlock-btn" class="primary-button rain-unlock-btn" data-action="rain-unlock-tap">Hold 1.5s to unlock (or 2× Vol−)</button></div>`;
  }
  function crashOverlayView() {
    const b = biker();
    if (b.crashState !== 'countdown' && b.crashState !== 'alerting') return '';
    const alerting = b.crashState === 'alerting';
    return `<div id="crash-overlay" class="crash-overlay" role="alertdialog" aria-modal="true"><div class="crash-card glass"><p class="eyebrow">OFFLINE CRASH ALERT</p><h2>${alerting ? 'Emergency alert triggered' : 'Possible impact detected'}</h2><div class="crash-countdown">${alerting ? '!' : Number(b.crashSecondsLeft || 0)}</div><p class="crash-copy">${alerting ? 'Opening your emergency contact dial/SMS screen.' : 'Tap below if you are okay to cancel the emergency alert.'}</p><button class="primary-button crash-cancel-btn" data-action="biker-crash-cancel">I’m OK — Cancel Alert</button>${!alerting ? `<button class="secondary-button crash-send-btn" data-action="biker-crash-send">Send Emergency Alert Now</button>` : ''}</div></div>`;
  }
  function floatingPillView() {
    if (!fullscreen || route !== 'carplay' || settings().floatingPill === false || modal || biker().rainLock || biker().crashState === 'countdown') return '';
    if (!pillExpanded) {
      return `<button id="floating-pill-handle" class="floating-pill-handle" data-action="pill-expand" aria-label="Open quick controls">${icon('sliders')}</button>`;
    }
    const brightness = Number(settings().brightness ?? 85);
    const navGain = Number(settings().navigationGain ?? 0);
    const sunlight = settings().sunlightBoost === true;
    const rc = rearCam(), pi = packIntercom();
    const packRow = pi.running ? `<div class="pill-actions"><button class="secondary-button pill-btn ${pi.ptt || pi.transmitting ? 'pill-active' : ''}" data-action="pill-pack-ptt">${icon('mic')}<span>${pi.ptt ? 'PTT On' : 'Pack PTT'}</span></button><button class="secondary-button pill-btn ${pi.muted ? 'pill-active' : ''}" data-action="pill-pack-mute"><span>${pi.muted ? 'Unmute' : 'Mute Mic'}</span></button></div>` : '';
    return `<aside id="floating-pill-drawer" class="floating-pill-drawer glass" aria-label="Quick controls overlay"><div class="pill-header"><span>Quick controls</span><button class="icon-button pill-close" data-action="pill-collapse" aria-label="Collapse quick controls">${icon('x')}</button></div><div class="pill-row"><span class="pill-label">Brightness</span><div class="pill-stepper"><button class="pill-step" data-action="pill-brightness-down" aria-label="Decrease brightness" ${brightness <= 10 ? 'disabled' : ''}>−</button><output>${brightness}%</output><button class="pill-step" data-action="pill-brightness-up" aria-label="Increase brightness" ${brightness >= 100 ? 'disabled' : ''}>+</button></div></div><div class="pill-row"><span class="pill-label">Nav volume</span><div class="pill-stepper"><button class="pill-step" data-action="pill-nav-down" aria-label="Lower navigation volume" ${navGain <= -20 ? 'disabled' : ''}>−</button><output>${navGain} dB</output><button class="pill-step" data-action="pill-nav-up" aria-label="Raise navigation volume" ${navGain >= 0 ? 'disabled' : ''}>+</button></div></div><div class="pill-block">${themeControl()}</div><div class="pill-actions"><button class="secondary-button pill-btn ${sunlight ? 'pill-active' : ''}" data-action="pill-sunlight">${icon('sun')}<span>${sunlight ? 'Sun On' : 'Sun Boost'}</span></button><button class="secondary-button pill-btn" data-action="pill-rain-lock">${icon('lock')}<span>Rain Lock</span></button></div><div class="pill-actions"><button class="secondary-button pill-btn ${rc.visible ? 'pill-active' : ''}" data-action="pill-rearcam">${icon('monitor')}<span>${rc.visible ? 'Rear On' : 'Rear Cam'}</span></button><button class="secondary-button pill-btn ${rc.recording ? 'pill-rec-active' : ''}" data-action="pill-rearcam-rec"><span>${rc.recording ? 'Stop REC' : '● REC'}</span></button></div>${packRow}<div class="pill-actions">${state?.capabilities?.siri && connected() ? `<button class="secondary-button pill-btn" data-action="siri">${icon('mic')}<span>Siri</span></button>` : ''}<button class="secondary-button pill-btn" data-action="pill-exit">${icon('layout')}<span>Controls</span></button>${connected() || running() ? `<button class="secondary-button pill-btn pill-disconnect" data-action="disconnect-confirm" aria-label="Disconnect iPhone">${icon('unplug')}</button>` : ''}</div></aside>`;
  }
  function carplayView() {
    const ready = state?.session?.videoReady === true;
    const title = sessionError() ? 'One quick check.' : connected() ? 'Your drive is ready.' : running() ? 'Bringing your iPhone closer.' : 'Your familiar CarPlay.';
    const message = state?.session?.message || (connected() ? 'Waiting for the iPhone’s video stream.' : 'Connect your iPhone to see Maps, music, calls and Siri here.');
    return `<section class="carplay-page" data-screen="carplay">${heading('YOUR DRIVE, UNINTERRUPTED.','A little less on screen.','Quick controls, only when you need them.',statePill())}<div class="session-screen ${controlsVisible ? '' : 'full-stream'}"><div class="stream-preview" data-hook="projection-area"><div id="video-viewport" class="video-aperture" aria-label="Live CarPlay display" data-hook="video-viewport"></div><span class="stream-label"><span class="status-dot"></span>${ready ? 'LIVE IPHONE CONTENT' : 'IPHONE CONTENT AREA'}</span><div class="stream-content"><span class="stream-mark">${icon(running() && !connected() ? 'link' : 'monitor')}</span><h2>${title}</h2><p>${esc(message)}</p><div class="stream-placeholder-actions">${!connected() && !running() ? button('Connect iPhone','connect','arrow','primary',disabled()) : ''}${!ready ? button('Connection setup','setup','sliders','secondary',disabled()) : ''}</div></div>${rideHudView()}${rearCamBadgeView()}${floatingPillView()}${rainLockView()}${crashOverlayView()}</div>${controlsVisible ? `<aside class="controls-panel" aria-label="Quick controls"><div class="controls-heading"><h3>Quick controls</h3><button class="icon-button" data-action="hide-controls" aria-label="Hide quick controls">${icon('x')}</button></div><div class="session-phone"><span class="status-dot"></span><span class="phone-name">${esc(state?.phone?.name || 'Your iPhone')}</span></div><div class="quick-control"><div class="range-heading"><label for="quick-brightness">Display brightness</label><output id="quick-brightness-value">${Number(settings().brightness ?? 75)}%</output></div><input id="quick-brightness" type="range" min="10" max="100" value="${Number(settings().brightness ?? 75)}" data-setting-range="brightness" ${disabled() ? 'disabled' : ''}></div><div class="quick-control"><span class="field-label">HaloPlay appearance</span>${themeControl()}</div><label class="toggle-row"><span>Lighter glass effects</span><input type="checkbox" role="switch" data-setting-toggle="lightGlass" ${settings().lightGlass ? 'checked' : ''} ${disabled() ? 'disabled' : ''}></label><div class="controls-actions">${button('Reconnect','reconnect-confirm','replay','secondary',disabled())}<button class="secondary-button disconnect-button" data-action="disconnect-confirm" aria-label="Disconnect iPhone" ${!running() && !connected() ? 'disabled' : ''}>${icon('unplug')}</button></div></aside>` : ''}</div><div class="session-toolbar"><span>${fullscreen ? 'HaloPlay · local receiver' : 'CarPlay’s own layout stays iPhone-controlled.'}</span><div>${!controlsVisible ? `<button class="text-button" data-action="show-controls">${icon('sliders')}Quick controls</button>` : ''}${state?.capabilities?.siri && connected() ? `<button class="text-button" data-action="siri">${icon('mic')}Siri</button>` : ''}<button class="text-button" data-action="fullscreen">${icon(fullscreen ? 'layout' : 'expand')}${fullscreen ? 'Exit full screen' : 'Full screen'}</button></div></div></section>`;
  }

  function schemaItems() { return (state?.settingsSchema || []).flatMap(group => group.items || []); }
  function itemFor(key) { return schemaItems().find(item => item.key === key); }
  function renderSetting(item) {
    const key = esc(item.key), val = settings()[item.key], isDisabled = disabled() || item.enabled === false;
    const disabledAttr = isDisabled ? 'disabled' : '';
    const label = `<span class="setting-title">${esc(item.label)}</span>${item.description ? `<span class="setting-description">${esc(item.description)}</span>` : ''}`;
    const title = `<label for="setting-${key}">${label}</label>`;
    if (item.type === 'toggle' || item.type === 'boolean') return `<div class="schema-row" data-setting-row="${key}"><label class="toggle-row multi" for="setting-${key}"><span>${label}</span><input id="setting-${key}" type="checkbox" role="switch" data-setting-toggle="${key}" ${val === true ? 'checked' : ''} ${disabledAttr}></label></div>`;
    if (item.type === 'select') {
      const extra = item.key === 'wallpaper' ? `<div class="wallpaper-actions"><button class="secondary-button" data-action="wallpaper-pick" ${disabledAttr}>${icon('spark')}<span>${state?.customWallpaper?.available ? 'Change custom photo' : 'Choose custom photo'}</span></button>${state?.customWallpaper?.available ? `<button class="secondary-button wallpaper-clear" data-action="wallpaper-clear" aria-label="Remove custom photo" ${disabledAttr}>${icon('x')}</button>` : ''}</div>` : '';
      return `<div class="schema-row" data-setting-row="${key}">${title}<select id="setting-${key}" data-setting-select="${key}" ${disabledAttr}>${(item.options || []).map(option => `<option value="${esc(JSON.stringify(option.value))}" ${String(val) === String(option.value) ? 'selected' : ''}>${esc(option.label)}</option>`).join('')}</select>${extra}</div>`;
    }
    if (item.type === 'range' && ['nightStart', 'nightEnd'].includes(item.key)) {
      const timeVal = formatSetting(item, val);
      const presets = item.key === 'nightStart' ? [[1110, '18:30'], [1170, '19:30'], [1230, '20:30']] : [[330, '05:30'], [390, '06:30'], [450, '07:30']];
      return `<div class="schema-row" data-setting-row="${key}">${title}<div class="time-picker-row"><input id="setting-${key}" class="time-input" type="time" value="${esc(timeVal)}" data-setting-time="${key}" ${disabledAttr}><div class="time-presets">${presets.map(([mins, text]) => `<button class="preset-chip ${Number(val) === mins ? 'active' : ''}" data-time-preset="${key}:${mins}" ${disabledAttr}>${text}</button>`).join('')}</div></div></div>`;
    }
    if (item.type === 'range') return `<div class="schema-row" data-setting-row="${key}">${title}<div class="range-heading"><span>${item.requiresReconnect ? 'Applies after reconnecting' : ''}</span><output id="setting-${key}-value">${esc(formatSetting(item,val))}</output></div><input id="setting-${key}" type="range" min="${Number(item.min ?? 0)}" max="${Number(item.max ?? 100)}" step="${Number(item.step ?? 1)}" value="${Number(val ?? item.min ?? 0)}" data-setting-range="${key}" ${disabledAttr}></div>`;
    return '';
  }
  function formatSetting(item, value) {
    if (['nightStart','nightEnd'].includes(item.key)) { const minutes = Number(value || 0); return `${String(Math.floor(minutes / 60)).padStart(2,'0')}:${String(minutes % 60).padStart(2,'0')}`; }
    const unit = item.unit || ({brightness:'%', resolution:'%', navigationGain:' dB', fps:' fps'})[item.key] || '';
    return `${value ?? '—'}${unit}`;
  }
  function settingsView() {
    const groups = state?.settingsSchema || [];
    const cards = groups.map(group => {
      const scheduleMode = settings().carPlayAppearance === 'schedule';
      const items = (group.items || []).filter(item => expandedAdvanced || !item.advanced || (scheduleMode && ['nightStart', 'nightEnd'].includes(item.key)));
      if (!items.length) return '';
      const bikerExtra = group.id === 'biker' ? `<div class="schema-row"><form id="emergency-contact-form"><label for="biker-emergency-input"><span class="setting-title">Emergency contact${biker().emergencyContactSet ? ` · Saved (${esc(biker().emergencyContactHint)})` : ''}</span><span class="setting-description">Phone number for offline crash alert SMS/dial. Kept locally on this device.</span></label><div class="wallpaper-actions"><input id="biker-emergency-input" class="text-input" name="phone" type="tel" maxlength="24" autocomplete="off" placeholder="${biker().emergencyContactSet ? 'Enter new number or leave blank to clear' : '+1 555 123 4567'}"><button type="submit" class="secondary-button biker-save-btn">Save</button></div></form></div><div class="schema-row"><div class="wallpaper-actions"><button class="secondary-button" data-action="biker-zero-lean" ${disabled() ? 'disabled' : ''}>${icon('replay')}<span>Zero lean sensor</span></button><button class="secondary-button" data-action="biker-crash-test" ${disabled() ? 'disabled' : ''}>${icon('shield')}<span>Test crash alert</span></button></div></div>` : '';
      const packExtra = group.id === 'pack' ? `<div class="schema-row"><form id="pack-code-form"><label for="pack-code-input"><span class="setting-title">Group Pack Code · ${esc(packRadar().packCode || 'HALO1')}</span><span class="setting-description">All bikes using the same Pack Code share offline BLE radar and local mesh intercom.</span></label><div class="wallpaper-actions"><input id="pack-code-input" class="text-input" name="code" type="text" maxlength="12" autocomplete="off" value="${esc(packRadar().packCode || 'HALO1')}" required><button type="submit" class="secondary-button biker-save-btn">Save</button></div></form></div><div class="schema-row"><form id="rearcam-url-form"><label for="rearcam-url-input"><span class="setting-title">Wi-Fi Action Cam URL (local network only)</span><span class="setting-description">GoPro (10.5.5.9) or Insta360 (192.168.42.1) local MJPEG/HTTP feed.</span></label><div class="wallpaper-actions"><input id="rearcam-url-input" class="text-input" name="url" type="url" maxlength="256" autocomplete="off" value="${esc(rearCam().streamUrl || '')}" placeholder="http://10.5.5.9:8080/live"><button type="submit" class="secondary-button biker-save-btn">Save</button></div></form></div><div class="schema-row"><div class="wallpaper-actions"><button class="secondary-button" data-action="pill-rearcam" ${disabled() ? 'disabled' : ''}>${icon('monitor')}<span>${rearCam().visible ? 'Hide Rear-View PiP' : 'Show Rear-View PiP'}</span></button></div></div>` : '';
      return `<section class="settings-card glass" data-settings-group="${esc(group.id)}"><h2 class="section-title">${icon(group.icon || ({appearance:'spark',biker:'navigation',pack:'wifi',connection:'wifi',display:'monitor',audio:'music',privacy:'shield'})[group.id] || 'sliders')}${esc(group.title)}</h2>${group.description ? `<p class="settings-intro">${esc(group.description)}</p>` : ''}${items.map(renderSetting).join('')}${bikerExtra}${packExtra}</section>`;
    }).join('');
    return `<section data-screen="settings">${heading('MAKE IT YOURS.','The details, considered.','Comfortable controls for your display and your drive.')}<div class="settings-grid">${cards || `<section class="settings-card glass"><h2 class="section-title">${icon('spark')}Appearance</h2><p class="settings-intro">Loading your settings from Android.</p>${themeControl()}</section>`}<section class="settings-card glass"><h2 class="section-title">${icon('monitor')}Fine-tune your display</h2><div class="schema-row"><button class="schema-action" data-action="picture" ${!state?.picture?.available ? 'disabled' : ''}><span><span class="setting-title">Picture adjustments</span><span class="setting-description">Brightness, contrast, colour and warmth.</span></span>${icon('arrow')}</button></div><div class="schema-row"><button class="schema-action" data-action="safe-area" ${!state?.safeArea?.available ? 'disabled' : ''}><span><span class="setting-title">Screen edges</span><span class="setting-description">Keep CarPlay clear of rounded corners.</span></span>${icon('arrow')}</button></div><div class="schema-row"><button class="schema-action" data-action="wallpaper"><span><span class="setting-title">CarPlay wallpaper</span><span class="setting-description">Choose a wallpaper on your iPhone’s CarPlay screen.</span></span>${icon('arrow')}</button></div></section></div><div class="setting-actions"><p>Changes stay on this Android device.</p><button class="text-button" data-action="advanced">${icon('sliders')}${expandedAdvanced ? 'Hide advanced settings' : 'Advanced settings'}</button></div>${state?.session?.reconnectRequired ? `<div class="browser-note">${icon('info')}<span>Your saved changes will apply after reconnecting.</span><button class="text-button" data-action="reconnect-confirm">Reconnect</button></div>` : ''}${browserNote()}</section>`;
  }
  function checkCard(symbol,title,description,value) { return `<div class="check-item glass-soft"><span class="check-symbol">${icon(symbol)}</span><div><h3>${title}</h3><p>${description}</p></div><span class="check-value">${esc(value)}</span></div>`; }
  function deviceView() {
    const d = state?.diagnostics || {}, c = state?.connection || {};
    return `<section data-screen="device">${heading('A CLEARER PICTURE.','Your display, at a glance.','Live information supplied by this Android device.',`<button class="text-button" data-action="refresh">${icon('replay')}Refresh</button>`)}<div class="device-summary glass"><span class="device-symbol">${icon('phone')}</span><div><h2>${esc(d.model || d.deviceModel || 'Android receiver')}</h2><p>${esc(d.androidVersion ? `Android ${d.androidVersion}` : state ? 'Local CarPlay receiver' : 'Waiting for Android')} · HaloPlay ${esc(state?.app?.version || '')}</p></div>${statePill()}</div><div class="check-grid">${checkCard('bluetooth','Bluetooth','Discovery and pairing',valueText(c.bluetoothEnabled))}${checkCard('wifi','Wi-Fi','Local phone connection',valueText(c.wifiEnabled))}${checkCard('link','Connection',transportLabel(),state ? modeLabel() : 'Not connected')}${checkCard('monitor','CarPlay video','iPhone display stream',state?.session?.videoReady === true ? 'Receiving video' : 'Not receiving')}${checkCard('mic','Microphone','Voice and Siri permission',valueText(state?.permissions?.microphone))}${checkCard('shield','Authentication','Receiver mode',state?.app?.localOnly === true ? 'Local only' : 'Not available')}</div><div class="diagnostic-actions"><button class="secondary-button" data-action="diagnostics" ${disabled() ? 'disabled' : ''}>${icon('pulse')}Connection details</button><button class="secondary-button" data-action="permissions" ${disabled() ? 'disabled' : ''}>${icon('lock')}Permissions</button></div><p class="local-note">${icon('shield')}These checks stay here. Nothing is uploaded by this screen.</p>${browserNote()}</section>`;
  }
  function helpView() {
    return `<section data-screen="help">${heading('A SMOOTHER START.','A little help, when you need it.','Simple steps for the devices you already have.')}<div class="help-grid"><button class="help-card glass" data-action="setup">${icon('link')}<h2>Connect your iPhone</h2><p>Choose wireless or USB, then follow the steps for your setup.</p><span class="text-button">Connection guide ${icon('arrow')}</span></button><button class="help-card glass" data-action="connection-help">${icon('replay')}<h2>Find your way back</h2><p>Check Bluetooth, Wi-Fi and permissions when a connection needs attention.</p><span class="text-button">Reconnect help ${icon('arrow')}</span></button><button class="help-card glass" data-action="wallpaper">${icon('spark')}<h2>Make CarPlay feel yours</h2><p>Choose its appearance and wallpaper from the CarPlay Settings app.</p><span class="text-button">Wallpaper guide ${icon('arrow')}</span></button><button class="help-card glass" data-action="about">${icon('shield')}<h2>Local, by design</h2><p>Your devices make the connection. HaloPlay has no account or hosted authentication service.</p><span class="text-button">About HaloPlay ${icon('arrow')}</span></button></div></section>`;
  }
  function render() {
    const scrollTop = $('#main-content').scrollTop, focusId = document.activeElement?.id;
    const views = {home:homeView,carplay:carplayView,settings:settingsView,device:deviceView,help:helpView};
    $('#main-content').innerHTML = views[route]() + (route !== 'carplay' ? crashOverlayView() : '');
    $('#main-content').scrollTop = scrollTop;
    $$('.nav-item').forEach(node => { if (node.dataset.route === route) node.setAttribute('aria-current','page'); else node.removeAttribute('aria-current'); });
    document.documentElement.dataset.route = route;
    document.documentElement.classList.toggle('video-fullscreen', fullscreen && route === 'carplay');
    if (focusId) document.getElementById(focusId)?.focus({preventScroll:true});
    applyAppearance(); scheduleViewport();
  }
  function navigate(next, updateHash = true) {
    const sheet = ['picture','setup'].includes(next) ? next : null;
    if (sheet) next = sheet === 'picture' ? 'carplay' : 'home';
    if (!routes.has(next)) next = 'home';
    if (modal) closeModal(false);
    route = next;
    if (route === 'carplay' && !sheet) { fullscreen = true; controlsVisible = false; }
    else if (route !== 'carplay' || sheet) fullscreen = false;
    if (updateHash && location.hash !== `#${route}`) history.replaceState(null,'',`#${route}`);
    render(); $('#main-content').scrollTop = 0; scheduleViewport();
    if (sheet) openModal(sheet);
  }
  let viewportFrame = 0;
  function scheduleViewport() { cancelAnimationFrame(viewportFrame); viewportFrame = requestAnimationFrame(updateViewport); }
  function updateViewport() {
    const node = $('#video-viewport');
    const rect = fullscreen && route === 'carplay' ? {left:0,top:0,width:innerWidth,height:innerHeight,right:innerWidth,bottom:innerHeight} : node?.getBoundingClientRect();
    const crashActive = biker().crashState === 'countdown' || biker().crashState === 'alerting';
    const visible = !!(bridge && route === 'carplay' && !modal && !crashActive && document.visibilityState === 'visible' && rect && rect.width > 0 && rect.height > 0);
    const videoVisible = visible && state?.session?.videoReady === true && state?.capabilities?.projectionHost === true;
    const overlayRects = [];
    if (visible && fullscreen && route === 'carplay') {
      const overlays = [$('#floating-pill-drawer') || $('#floating-pill-handle'), $('#rain-lock-banner'), $('#rearcam-controls')].filter(Boolean);
      overlays.forEach(el => {
        const pr = el.getBoundingClientRect();
        if (pr.width > 0 && pr.height > 0) overlayRects.push({x:pr.left, y:pr.top, width:pr.width, height:pr.height});
      });
    }
    const payload = {x:rect?.left || 0,y:rect?.top || 0,width:rect?.width || 0,height:rect?.height || 0,visible,viewportWidth:innerWidth,viewportHeight:innerHeight,devicePixelRatio,overlayRects};
    document.documentElement.classList.toggle('video-active', videoVisible);
    const ambient = $('#ambient');
    if (videoVisible) {
      const l = Math.max(0,rect.left),t = Math.max(0,rect.top),r = Math.min(innerWidth,rect.right),b = Math.min(innerHeight,rect.bottom);
      ambient.style.clipPath = `polygon(evenodd, 0 0, 100% 0, 100% 100%, 0 100%, 0 0, ${l}px ${t}px, ${l}px ${b}px, ${r}px ${b}px, ${r}px ${t}px, ${l}px ${t}px, 0 0)`;
    } else ambient.style.clipPath = '';
    const serialized = JSON.stringify(payload);
    if (bridge && serialized !== lastViewport) { lastViewport = serialized; bridge.postMessage(JSON.stringify({id:`viewport-${++requestId}`,action:'viewport',payload})); }
  }

  function modalFrame(eyebrow,title,body,progress = '') {
    return `<div class="modal-backdrop" data-backdrop><section class="modal" role="dialog" aria-modal="true" aria-labelledby="modal-title"><div class="modal-top"><span class="eyebrow">${eyebrow}</span><button class="icon-button" data-action="close-modal" aria-label="Close dialog">${icon('x')}</button></div>${progress}<h2 id="modal-title">${title}</h2>${body}</section></div>`;
  }
  function openModal(type) {
    modalParent = modal === 'setup' && ['phones','network','permissions'].includes(type) ? 'setup' : null;
    modal = type; lastFocus = document.activeElement; $('#app').inert = true; renderModal(); updateViewport();
    requestAnimationFrame(() => $('.modal button,.modal input,.modal select')?.focus({preventScroll:true}));
  }
  function closeModal(restore = true) {
    if (modal === 'picture') command('picture.original',{enabled:false},{silent:true});
    if (modal === 'network') networkForm.password = '';
    if (restore && modalParent) { modal = modalParent; modalParent = null; renderModal(); updateViewport(); return; }
    modalParent = null;
    modal = null; $('#modal-root').innerHTML = ''; $('#app').inert = false;
    lastFocus?.focus?.({preventScroll:true}); scheduleViewport();
  }
  function progressDots() { return `<div class="wizard-progress" aria-label="Step ${wizardStep+1} of 3">${[0,1,2].map(step => `<span class="${step <= wizardStep ? 'active' : ''}"></span>`).join('')}</div>`; }
  function wizardView() {
    if (wizardStep === 0) return modalFrame('YOUR FIRST CONNECTION','A familiar drive.<br>A simple start.',`<p class="modal-intro">Choose how your iPhone will connect to this Android display.</p><button class="wizard-option" data-wizard-transport="wireless" aria-pressed="${wizardTransport === 'wireless'}">${icon('wifi')}<span><strong>Wireless</strong><small>Bluetooth starts the connection. Wi-Fi carries CarPlay.</small></span><span class="option-check">${wizardTransport === 'wireless' ? icon('check') : ''}</span></button><button class="wizard-option" data-wizard-transport="usb" aria-pressed="${wizardTransport === 'usb'}">${icon('usb')}<span><strong>USB cable</strong><small>Use a data cable with a compatible USB connection.</small></span><span class="option-check">${wizardTransport === 'usb' ? icon('check') : ''}</span></button>${button('Continue','wizard-next','arrow','primary')}<p class="modal-note">Set this up while parked.</p>`,progressDots());
    if (wizardStep === 1) {
      const usb = wizardTransport === 'usb';
      return modalFrame('CONNECTION SETUP',usb ? 'One cable.<br>A clear connection.' : 'Your devices.<br>Working together.',`<ol class="steps">${(usb ? [['Use a data cable','Connect your unlocked iPhone to the Android device with a compatible data connection.'],['Allow the connection','Approve the USB request on Android and CarPlay on your iPhone, if prompted.'],['Keep your iPhone nearby','HaloPlay will show the receiver’s actual connection status.']] : [['Turn on Bluetooth and Wi-Fi','Keep both enabled on your iPhone and this Android device.'],['Pair, then choose your iPhone','Complete Bluetooth pairing in Android Settings, then choose the paired iPhone below.'],['Choose your local network','Wi-Fi Direct needs no saved hotspot. A hotspot or existing network can also be configured.']]).map(([title,body],index) => `<li><span class="step-number">${index+1}</span><div><strong>${title}</strong><p>${body}</p></div></li>`).join('')}</ol>${!usb ? `<div class="modal-actions">${button('Bluetooth settings','system-bluetooth','bluetooth','secondary',disabled())}${button('Choose iPhone','choose-phone','phone','secondary',disabled())}</div><p class="modal-note">${esc(state?.phone?.selected ? `Selected: ${phoneName()}` : 'No iPhone selected yet.')}</p>` : ''}<div class="modal-actions">${button('Back','wizard-back','','secondary')}${button('Continue','wizard-next','arrow','primary')}</div>`,progressDots());
    }
    return modalFrame('READY WHEN YOU ARE.','Let’s begin your drive.',`<p class="modal-intro">${wizardTransport === 'usb' ? 'Keep the data cable connected and your iPhone unlocked for the first connection.' : `${esc(phoneName())} · ${esc(modeLabel())}. HaloPlay will ask for any permissions the receiver needs.`}</p><div class="wizard-status">${icon('link')}<span id="wizard-native-status">${esc(state?.session?.message || sessionLabel())}</span></div>${wizardTransport === 'wireless' ? `<button class="text-button" data-action="network">${icon('wifi')}Review local network setup</button>` : ''}<div class="modal-actions">${button('Back','wizard-back','','secondary')}${button('Connect iPhone','wizard-connect','arrow','primary',disabled())}</div><p class="modal-note">Connection status comes directly from the receiver.</p>`,progressDots());
  }
  function networkView() {
    const mode = state?.connection?.wirelessMode || 'wifi_p2p';
    const modeItem = itemFor('wirelessMode');
    return modalFrame('LOCAL CONNECTION','A network for your drive.',`<p class="modal-intro">Wi-Fi carries CarPlay between your devices. Choose the mode that suits this Android display.</p>${modeItem ? renderSetting(modeItem) : `<p class="native-message">Current mode: ${esc(modeLabel())}</p>`}${mode === 'wifi_p2p' ? `<div class="wizard-status">${icon('wifi')}<span>Wi-Fi Direct uses a direct local connection. Keep Android Wi-Fi enabled.</span></div>${button('Done','close-modal','check','primary')}` : `<form id="network-form"><label class="field-label" for="network-ssid">${mode === 'manual' ? 'Android hotspot name' : 'Wi-Fi network name'}</label><input class="text-input" id="network-ssid" name="ssid" type="text" maxlength="32" autocomplete="off" value="${esc(networkForm.ssid || (mode === 'manual' ? state?.connection?.manualSsid : state?.connection?.existingSsid) || '')}" required><label class="field-label" for="network-password">Password</label><input class="text-input" id="network-password" name="password" type="password" maxlength="63" autocomplete="off" placeholder="${(mode === 'manual' ? state?.connection?.manualPasswordSet : state?.connection?.existingPasswordSet) ? 'Saved · leave blank to keep it' : 'Network password'}"><p class="modal-note">Saved passwords are never returned to this interface.</p><div class="modal-actions">${button(mode === 'manual' ? 'Hotspot settings' : 'Wi-Fi settings',mode === 'manual' ? 'system-hotspot' : 'system-wifi','wifi','secondary')}<button type="submit" class="primary-button">Save network${icon('check')}</button></div></form>`}`);
  }
  function permissionsView() {
    const labels = {bluetooth:['Bluetooth','Find and connect to your paired iPhone.'],microphone:['Microphone','Use Siri and voice calls through this receiver.'],notifications:['Notifications','Keep the receiver’s status visible.'],location:['Location','Required by some Android versions for wireless discovery.'],nearbyWifi:['Nearby Wi-Fi devices','Allow a local wireless connection.']};
    return modalFrame('YOU STAY IN CONTROL.','A clear view of access.',`<p class="modal-intro">Android manages these permissions. Only grant the access you want to use.</p><div class="detail-list">${Object.entries(labels).map(([key,[title,description]]) => `<div class="schema-row"><div class="setting-title">${title} · ${esc(valueText(state?.permissions?.[key]))}</div><p class="setting-description">${description}</p>${state?.permissions?.[key] !== true ? `<button class="text-button" data-permission="${key}">Review ${title.toLowerCase()} access ${icon('arrow')}</button>` : ''}</div>`).join('')}</div>${button('Android app settings','system-app','sliders','secondary',disabled())}`);
  }
  function pictureView() {
    const picture = state?.picture || {};
    const entries = [['brightness','Brightness',-50,50],['contrast','Contrast',0,200],['saturation','Colour',0,200],['warmth','Warmth',-100,100]];
    return modalFrame('THE PICTURE, REFINED.','Find your comfort zone.',`<p class="modal-intro">These controls adjust the received picture on this display.</p>${entries.map(([key,label,min,max]) => `<div class="schema-row"><div class="range-heading"><label for="picture-${key}">${label}</label><output id="picture-${key}-value">${esc(picture[key] ?? '—')}</output></div><input type="range" id="picture-${key}" data-picture="${key}" min="${min}" max="${max}" value="${Number(picture[key] ?? 0)}" ${!picture.available ? 'disabled' : ''}></div>`).join('')}<div class="modal-actions">${button('Reset picture','picture-reset','replay','secondary')}${button('Done','close-modal','check','primary')}</div><label class="toggle-row"><span>Show original picture</span><input type="checkbox" role="switch" data-original-picture></label>`);
  }
  function safeAreaView() {
    const area = state?.safeArea || {};
    return modalFrame('EVERY EDGE, CONSIDERED.','Give CarPlay some room.',`<p class="modal-intro">Adjust the picture margins for this display. Values are in pixels.</p>${['left','top','right','bottom'].map(side => `<div class="schema-row"><div class="range-heading"><label for="edge-${side}">${side[0].toUpperCase()+side.slice(1)}</label><output id="edge-${side}-value">${Number(area[side] || 0)} px</output></div><input id="edge-${side}" type="range" data-edge="${side}" min="0" max="${Math.floor(Number(['left','right'].includes(side) ? area.width : area.height) / 4) || 100}" value="${Number(area[side] || 0)}"></div>`).join('')}<div class="modal-actions">${button('Reset edges','safe-area-reset','replay','secondary')}${button('Done','close-modal','check','primary')}</div>`);
  }
  function renderModal() {
    let html = '';
    if (modal === 'setup') html = wizardView();
    if (modal === 'network') html = networkView();
    if (modal === 'permissions') html = permissionsView();
    if (modal === 'picture') html = pictureView();
    if (modal === 'safe-area') html = safeAreaView();
    if (modal === 'phones') {
      const phones = state?.phones || []; lastPhones = JSON.stringify(phones);
      html = modalFrame('YOUR IPHONE.','Choose a familiar name.',`<p class="modal-intro">Choose an iPhone paired in Android’s Bluetooth settings.</p>${phones.length ? phones.map(phone => `<button class="phone-option" data-phone-id="${esc(phone.id)}">${icon('phone')}<span><strong>${esc(phone.name || 'Paired iPhone')}</strong><small>${phone.selected ? 'Selected' : 'Paired device'}</small></span>${phone.selected ? icon('check') : ''}</button>`).join('') : `<div class="wizard-status">${icon('bluetooth')}<span>No paired iPhone is listed yet. Pair it in Bluetooth settings, then refresh.</span></div>`}<div class="modal-actions">${button('Bluetooth settings','system-bluetooth','bluetooth','secondary',disabled())}${button('Refresh list','refresh-phones','replay','secondary',disabled())}</div>`);
    }
    if (modal === 'reconnect') html = modalFrame('A FRESH CONNECTION.','Ready to reconnect?',`<p class="modal-intro">This will end the current CarPlay connection and start it again with your saved settings.</p><div class="modal-actions">${button('Keep connection','close-modal','','secondary')}${button('Reconnect','reconnect','replay','primary',disabled())}</div>`);
    if (modal === 'disconnect') html = modalFrame('UNTIL THE NEXT DRIVE.','Disconnect your iPhone?',`<p class="modal-intro">CarPlay will stop. Your phone selection and settings stay saved for next time.</p><div class="modal-actions">${button('Stay connected','close-modal','','secondary')}${button('Disconnect','disconnect','unplug','primary',disabled())}</div>`);
    if (modal === 'bluetooth') html = modalFrame('ONE QUICK CHECK.','Turn on Bluetooth.',`<p class="modal-intro">Bluetooth starts your wireless CarPlay connection. Enable it on both devices, then choose your iPhone in HaloPlay.</p>${button('Open Bluetooth settings','system-bluetooth','bluetooth','primary',disabled())}`);
    if (modal === 'connection-help') html = modalFrame('FIND YOUR WAY BACK.','Keep the connection simple.',`<ol class="steps"><li><span class="step-number">1</span><div><strong>Check both devices</strong><p>Keep your iPhone nearby and unlocked for setup. Turn on Bluetooth and Wi-Fi on both devices.</p></div></li><li><span class="step-number">2</span><div><strong>Review your local network</strong><p>Wi-Fi Direct, an Android hotspot and an existing network use different setup details. Keep your selected mode consistent.</p></div></li><li><span class="step-number">3</span><div><strong>Try a fresh connection</strong><p>Reconnect after saving changes. If needed, review permissions in Device.</p></div></li></ol><div class="modal-actions">${button('Network setup','network','wifi','secondary',disabled())}${button('Reconnect','reconnect-confirm','replay','primary',disabled())}</div>`);
    if (modal === 'wallpaper') html = modalFrame('MAKE CARPLAY YOURS.','A different view<br>for every drive.',`<p class="modal-intro">Your iPhone controls the CarPlay dashboard and its wallpaper. HaloPlay’s glass appearance belongs to the receiver interface.</p><ol class="steps"><li><span class="step-number">1</span><div><strong>Open CarPlay Settings</strong><p>While connected, open the Settings app on the CarPlay screen.</p></div></li><li><span class="step-number">2</span><div><strong>Choose Wallpaper</strong><p>Select an available Apple wallpaper, preview it, then set it.</p></div></li><li><span class="step-number">3</span><div><strong>Choose your appearance</strong><p>Use the CarPlay appearance controls for light or dark mode.</p></div></li></ol><p class="modal-note">HaloPlay cannot upload a custom photo as an iPhone CarPlay wallpaper.</p>${button('Got it','close-modal','check','primary')}`);
    if (modal === 'about') html = modalFrame('HALOPLAY.','Your drive.<br>Your devices.',`<p class="modal-intro">A local CarPlay receiver with a quieter, glass interface.</p><div class="info-list"><div>${icon('shield')}<span><strong>No account or hosted authentication</strong><p>${esc(state?.about?.privacy || 'Your Android device and iPhone make the connection locally. iPhone apps can still use their own internet connection.')}</p></span></div><div>${icon('monitor')}<span><strong>Two interfaces, one drive</strong><p>HaloPlay styles the receiver controls. Your iPhone supplies its own CarPlay apps and dashboard.</p></span></div></div><p class="modal-note">${esc(state?.about?.attribution || 'Private experimental receiver build.')} ${state?.app?.version ? `Version ${esc(state.app.version)}.` : ''}</p><p class="modal-note" title="https://newatlas.com/aircraft/lockheed-martin-top-gun-darkstar-hypersonic-jet-concept/">Optional Darkstar background: Lockheed Martin, via New Atlas · “Top Gun Darkstar hypersonic jet concept.”</p>${button('Back to your drive','close-modal','arrow','primary')}`);
    if (modal && typeof modal === 'object') {
      if (modal.type === 'diagnostics') html = modalFrame('LOCAL DIAGNOSTICS.','A clearer view.',`<div class="detail-list">${Object.entries(modal.data || {}).filter(([,value]) => value == null || typeof value !== 'object').map(([key,value]) => `<div class="detail-row"><span>${esc(key.replace(/([A-Z])/g,' $1'))}</span><span>${esc(valueText(value))}</span></div>`).join('')}</div><p class="modal-note">This report stays on your device.</p>`);
      else html = modalFrame('HALOPLAY.',esc(modal.title || 'A quick note.'),`<p class="modal-intro">${esc(modal.message || '')}</p>${modal.type === 'wifi-off' ? button('Open Wi-Fi settings','system-wifi','wifi','primary') : button('Got it','close-modal','check','primary')}${modal.message?.toLowerCase().includes('permission') ? button('Review permissions','permissions','lock','secondary') : ''}`);
    }
    $('#modal-root').innerHTML = html;
  }
  function toast(message) { clearTimeout(toastTimer); $('#toast-region').innerHTML = `<div class="toast">${icon('info')}<span>${esc(message)}</span></div>`; toastTimer = setTimeout(() => { $('#toast-region').innerHTML = ''; }, 4500); }
  async function setSetting(key,value) {
    if (!bridge && key === 'theme') { browserTheme = value; applyAppearance(); render(); return; }
    const result = await command('setSetting',{key,value});
    if (result.ok && result.result?.reconnectRequired) toast('Saved. This change applies after reconnecting.');
    if (result.ok && key === 'wirelessMode' && modal === 'network') renderModal();
  }
  async function connect(transport) {
    const reply = await command('connect',{transport:transport || state?.connection?.transport || 'wireless'});
    if (reply.ok) { closeModal(); navigate('carplay'); }
  }
  async function openCarPlay() {
    navigate('carplay');
    if ((connected() || running()) && state?.capabilities?.projectionHost !== true) await command('openProjection');
  }
  function finishPointer() {
    clearTimeout(rainHoldTimer); rainHoldTimer = null;
    pointerDown = false; if (deferredRender) { deferredRender = false; render(); }
  }
  document.addEventListener('pointerdown', event => {
    if (event.target.matches('input[type="range"]')) pointerDown = true;
    if (event.target.closest('#rain-unlock-btn')) {
      clearTimeout(rainHoldTimer);
      rainHoldTimer = setTimeout(() => {
        rainHoldTimer = null;
        command('biker.rainLock', {enabled:false}, {success:'Rain Lock off.'});
      }, 1500);
    }
  });
  document.addEventListener('pointerup',finishPointer);
  document.addEventListener('pointercancel',finishPointer);
  document.addEventListener('focusout', () => { if (deferredRender) setTimeout(() => { if (!document.activeElement?.matches('input[type="text"],input[type="password"]')) finishPointer(); },0); });
  document.addEventListener('click', async event => {
    if (event.target.matches('[data-backdrop]')) { closeModal(); return; }
    const target = event.target.closest('button'); if (!target || target.disabled) return;
    if (target.dataset.route) { if (target.dataset.route === 'carplay') await openCarPlay(); else navigate(target.dataset.route); return; }
    if (target.dataset.themeValue) { await setSetting('theme',target.dataset.themeValue); return; }
    if (target.dataset.wizardTransport) { wizardTransport = target.dataset.wizardTransport; renderModal(); return; }
    if (target.dataset.phoneId) {
      const result = await command('selectPhone',{id:target.dataset.phoneId});
      if (result.ok) { closeModal(); toast('iPhone selected.'); }
      return;
    }
    if (target.dataset.permission) { const reply = await command('requestPermission',{permission:target.dataset.permission}); if (reply.ok && modal === 'permissions') renderModal(); return; }
    if (target.dataset.timePreset) {
      const [key, raw] = target.dataset.timePreset.split(':');
      const mins = Number(raw);
      if (Number.isFinite(mins)) await setSetting(key, mins);
      return;
    }
    const action = target.dataset.action; if (!action) return;
    switch (action) {
      case 'close-modal': closeModal(); break;
      case 'about': case 'connection-help': case 'wallpaper': case 'permissions': case 'picture': case 'safe-area': openModal(action); break;
      case 'toggle-theme': await setSetting('theme',appearance() === 'dark' ? 'light' : 'dark'); break;
      case 'pill-expand': pillExpanded = true; render(); break;
      case 'pill-collapse': pillExpanded = false; render(); break;
      case 'pill-exit': pillExpanded = false; fullscreen = false; controlsVisible = true; render(); break;
      case 'pill-brightness-down': await setSetting('brightness', Math.max(10, Number(settings().brightness ?? 85) - 10)); break;
      case 'pill-brightness-up': await setSetting('brightness', Math.min(100, Number(settings().brightness ?? 85) + 10)); break;
      case 'pill-nav-down': await setSetting('navigationGain', Math.max(-20, Number(settings().navigationGain ?? 0) - 2)); break;
      case 'pill-nav-up': await setSetting('navigationGain', Math.min(0, Number(settings().navigationGain ?? 0) + 2)); break;
      case 'pill-sunlight': await setSetting('sunlightBoost', settings().sunlightBoost !== true); break;
      case 'pill-rain-lock': pillExpanded = false; await command('biker.rainLock', {enabled:true}, {success:'Rain Lock on. Hold unlock or press Vol− twice.'}); break;
      case 'pill-rearcam': await command('rearcam.toggle', {visible:!rearCam().visible}); break;
      case 'pill-rearcam-rec': await command('rearcam.record'); break;
      case 'pill-pack-ptt': await command('pack.ptt', {active:!packIntercom().ptt}); break;
      case 'pill-pack-mute': await command('pack.mute', {muted:!packIntercom().muted}); break;
      case 'rain-unlock-tap': toast('Hold for 1.5 seconds or press Volume Down twice to unlock.'); break;
      case 'biker-zero-lean': await command('biker.zeroLean', {}, {success:'Lean angle zeroed to current mount position.'}); break;
      case 'biker-crash-test': await command('biker.crashTest'); break;
      case 'biker-crash-cancel': await command('biker.crashCancel', {}, {success:'Crash alert cancelled.'}); break;
      case 'biker-crash-send': await command('biker.crashSendNow'); break;
      case 'wallpaper-pick': await command('wallpaper.pick', {}, {success:'Custom background saved.'}); break;
      case 'wallpaper-clear': await command('wallpaper.clear', {}, {success:'Custom background removed.'}); break;
      case 'fullscreen': fullscreen = true; controlsVisible = false; pillExpanded = false; if (route !== 'carplay') navigate('carplay'); render(); if ((running() || connected()) && state?.capabilities?.projectionHost !== true) await command('openProjection'); break;
      case 'show-controls': controlsVisible = true; render(); break;
      case 'hide-controls': controlsVisible = false; render(); break;
      case 'connect': await connect(); break;
      case 'view-connection': await openCarPlay(); break;
      case 'open-carplay': await openCarPlay(); break;
      case 'method-wireless': wizardTransport = 'wireless'; wizardStep = 0; openModal('setup'); break;
      case 'method-usb': wizardTransport = 'usb'; wizardStep = 0; openModal('setup'); break;
      case 'setup': wizardStep = 0; wizardTransport = state?.connection?.transport === 'usb' ? 'usb' : 'wireless'; openModal('setup'); break;
      case 'wizard-next': wizardStep = Math.min(2,wizardStep+1); renderModal(); break;
      case 'wizard-back': wizardStep = Math.max(0,wizardStep-1); renderModal(); break;
      case 'wizard-connect': { const result = await command('completeSetup',{}, {silent:true}); if (result.ok) await connect(wizardTransport); else handleError(result.error); break; }
      case 'network': networkForm = {mode:state?.connection?.wirelessMode === 'manual' ? 'manual' : 'existing',ssid:'',password:''}; openModal('network'); break;
      case 'choose-phone': openModal('phones'); await command('listPhones'); break;
      case 'refresh-phones': await command('listPhones'); break;
      case 'reconnect-confirm': openModal('reconnect'); break;
      case 'disconnect-confirm': openModal('disconnect'); break;
      case 'reconnect': { const result = await command('reconnect'); if (result.ok) { closeModal(); navigate('carplay'); } break; }
      case 'disconnect': { const result = await command('disconnect'); if (result.ok) { closeModal(); fullscreen = false; render(); } break; }
      case 'siri': await command('siri'); break;
      case 'refresh': await command('getState',{}, {success:'Receiver status refreshed.'}); break;
      case 'diagnostics': { const result = await command('getDiagnostics'); if (result.ok) openModal({type:'diagnostics',data:result.result?.diagnostics || result.result || state?.diagnostics}); break; }
      case 'advanced': expandedAdvanced = !expandedAdvanced; render(); break;
      case 'picture-reset': { const result = await command('picture.reset'); if (result.ok) renderModal(); break; }
      case 'safe-area-reset': { const result = await command('safeArea.reset'); if (result.ok) renderModal(); break; }
      default: if (action.startsWith('system-')) await command('openSystemSettings',{page:action.slice(7)});
    }
  });
  document.addEventListener('change', async event => {
    const node = event.target;
    if (node.dataset.settingToggle) await setSetting(node.dataset.settingToggle,node.checked);
    if (node.dataset.settingSelect) { let value; try { value = JSON.parse(node.value); } catch (_) { return; } await setSetting(node.dataset.settingSelect,value); }
    if (node.dataset.settingTime) {
      const parts = String(node.value || '').split(':');
      if (parts.length === 2) {
        const mins = Number(parts[0]) * 60 + Number(parts[1]);
        if (Number.isFinite(mins) && mins >= 0 && mins <= 1439) await setSetting(node.dataset.settingTime, mins);
      }
    }
    if (node.hasAttribute('data-original-picture')) await command('picture.original',{enabled:node.checked});
  });
  document.addEventListener('input', event => {
    const node = event.target, key = node.dataset.settingRange;
    if (key) {
      const value = Number(node.value), item = itemFor(key) || {key};
      const output = $(`#${node.id}-value`); if (output) output.textContent = formatSetting(item,value);
      clearTimeout(rangeTimers.get(key)); rangeTimers.set(key,setTimeout(() => setSetting(key,value),120));
    }
    if (node.dataset.picture) {
      const key = node.dataset.picture, value = Number(node.value); $(`#picture-${key}-value`).textContent = value;
      clearTimeout(rangeTimers.get(`picture-${key}`)); rangeTimers.set(`picture-${key}`,setTimeout(() => command('picture.set',{key,value}),120));
    }
    if (node.dataset.edge) {
      const side = node.dataset.edge; $(`#edge-${side}-value`).textContent = `${node.value} px`;
      clearTimeout(rangeTimers.get('edges')); rangeTimers.set('edges',setTimeout(() => command('safeArea.set',Object.fromEntries(['left','top','right','bottom'].map(name => [name,Number($(`#edge-${name}`)?.value || 0)]))),120));
    }
    if (node.id === 'network-ssid') networkForm.ssid = node.value;
  });
  document.addEventListener('submit', async event => {
    if (event.target.id === 'emergency-contact-form') {
      event.preventDefault();
      const phone = event.target.elements.phone.value.trim();
      const result = await command('biker.setEmergencyContact', {phone});
      if (result.ok) {
        event.target.elements.phone.value = '';
        toast(phone ? 'Emergency contact saved locally.' : 'Emergency contact cleared.');
      }
      return;
    }
    if (event.target.id === 'pack-code-form') {
      event.preventDefault();
      const code = event.target.elements.code.value.trim().toUpperCase();
      const result = await command('pack.setCode', {code});
      if (result.ok) toast(`Pack Code set to ${code}.`);
      return;
    }
    if (event.target.id === 'rearcam-url-form') {
      event.preventDefault();
      const url = event.target.elements.url.value.trim();
      const result = await command('rearcam.setUrl', {url});
      if (result.ok) toast('Local camera stream URL saved.');
      return;
    }
    if (event.target.id !== 'network-form') return;
    event.preventDefault();
    const form = event.target, payload = {mode:state?.connection?.wirelessMode === 'manual' ? 'manual' : 'existing',ssid:form.elements.ssid.value.trim()};
    if (form.elements.password.value) payload.password = form.elements.password.value;
    const result = await command('saveNetwork',payload); form.elements.password.value = '';
    if (result.ok) { closeModal(); toast('Local network details saved.'); }
  });
  document.addEventListener('keydown', event => {
    if (event.key === 'Escape') { if (back()) event.preventDefault(); return; }
    if (!modal || event.key !== 'Tab') return;
    const nodes = $$('button:not([disabled]),input:not([disabled]),select:not([disabled]),a[href]', $('.modal')).filter(node => node.getClientRects().length);
    const first = nodes[0], last = nodes[nodes.length-1];
    if (event.shiftKey && document.activeElement === first) { event.preventDefault(); last?.focus(); }
    if (!event.shiftKey && document.activeElement === last) { event.preventDefault(); first?.focus(); }
  });
  function back() {
    if (modal) { closeModal(); return true; }
    if (pillExpanded) { pillExpanded = false; render(); return true; }
    if (fullscreen) { fullscreen = false; controlsVisible = true; render(); return true; }
    if (route !== 'home') { navigate('home'); return true; }
    return false;
  }
  window.HaloPlay = Object.freeze({receive,back,navigate:next => navigate(next),getState:() => ({route,bridgeReady:!!bridge,videoVisible:document.documentElement.classList.contains('video-active'),controlsVisible,fullscreen,modal:typeof modal === 'string' ? modal : modal?.type || null,native:state})});
  window.addEventListener('hashchange', () => navigate(location.hash.slice(1),false));
  window.addEventListener('resize', scheduleViewport);
  window.addEventListener('orientationchange',scheduleViewport);
  document.addEventListener('scroll',scheduleViewport,true);
  document.addEventListener('visibilitychange', () => { scheduleViewport(); if (document.visibilityState === 'visible' && bridge) command('getState',{}, {silent:true}); });
  media.addEventListener?.('change',applyAppearance); mediaReduce.addEventListener?.('change',applyAppearance);
  new ResizeObserver(scheduleViewport).observe($('#main-content'));
  function clockTick() { $('#clock').textContent = new Date().toLocaleTimeString([],{hour:'2-digit',minute:'2-digit',hour12:false}); }
  hydrate(); render(); clockTick(); setInterval(clockTick,30000);
  // Some native hosts establish their port immediately before the scripts finish loading.
  if (window.HaloNative?.postMessage) { bridge = window.HaloNative; command('getState',{}, {silent:true}); }
  // On web hosts (e.g. Vercel preview), boot an interactive local preview bridge; never runs on Android's haloplay.local host.
  else if (location.hostname && location.hostname !== 'haloplay.local') {
    setTimeout(() => {
      if (bridge) return;
      const demo = {
        app:{name:'HaloPlay',version:'0.2.1-biker',localOnly:true,darkAppearance:true},
        session:{status:'active',running:true,active:true,videoReady:false,phase:'active',reconnectRequired:false,transport:'wireless',message:'Interactive web preview · Connect on Android for live CarPlay stream'},
        phone:{selected:true,name:'Rider iPhone'},
        phones:[{id:'p1',name:'Rider iPhone',selected:true}],
        permissions:{bluetooth:true,microphone:true,notifications:true,location:true,nearbyWifi:true,camera:true,blePack:true},
        connection:{transport:'wireless',wirelessMode:'wifi_p2p',bluetoothEnabled:true,wifiEnabled:true,manualSsid:'',manualPasswordSet:false,existingSsid:'',existingPasswordSet:false},
        settings:{theme:'dark',accent:'aurora',wallpaper:'aurora',floatingPill:true,lightGlass:false,keepAwake:true,brightness:85,gloveMode:false,sunlightBoost:false,thermalGuard:true,telemetryHud:true,speedUnit:'kmh',handlebarProfile:'wonderwheel',ignitionAutoStart:true,ignitionAutoStop:true,crashAlertEnabled:true,rearCamSource:'usb_uvc',rearCamMirror:true,packRadarEnabled:true,packIntercomEnabled:true,packIntercomMode:'ptt',packIntercomBtSco:true,carPlayAppearance:'schedule',nightStart:1170,nightEnd:390},
        settingsSchema:[
          {id:'interface',title:'HaloPlay',description:'',items:[
            {key:'theme',label:'Appearance',type:'select',options:[{value:'dark',label:'Dark'},{value:'light',label:'Light'},{value:'auto',label:'Automatic'}]},
            {key:'accent',label:'Glass accent tint',type:'select',options:[{value:'aurora',label:'Aurora mint'},{value:'cobalt',label:'Cobalt blue'},{value:'amber',label:'Amber glow'},{value:'crimson',label:'Night crimson'},{value:'emerald',label:'Emerald'}]},
            {key:'wallpaper',label:'HaloPlay background',type:'select',options:[{value:'aurora',label:'Aurora glass'},{value:'maverick',label:'Maverick'},{value:'stealth',label:'Stealth black (OLED)'}]},
            {key:'floatingPill',label:'Floating quick-control pill',type:'toggle'},
            {key:'lightGlass',label:'Lighter glass effects',type:'toggle'},
            {key:'brightness',label:'Screen brightness',type:'range',min:10,max:100,step:5}
          ]},
          {id:'biker',title:'Motorcycle & Ride',description:'',items:[
            {key:'gloveMode',label:'Glove mode',type:'toggle',description:'Oversized, high-contrast touch targets designed for riding gloves.'},
            {key:'sunlightBoost',label:'Sunlight boost',type:'toggle',description:'Max screen brightness and high-contrast borders for direct sun.'},
            {key:'thermalGuard',label:'Thermal guard',type:'toggle',description:'Warns at 42 °C and dims at 46 °C.'},
            {key:'telemetryHud',label:'Ride telemetry HUD strip',type:'toggle'},
            {key:'speedUnit',label:'Speed unit',type:'select',options:[{value:'kmh',label:'km/h'},{value:'mph',label:'mph'}]},
            {key:'handlebarProfile',label:'Handlebar & intercom controls',type:'select',options:[{value:'off',label:'Off'},{value:'wonderwheel',label:'WonderWheel / D-Pad'},{value:'media_remote',label:'Bluetooth handlebar remote'},{value:'intercom',label:'Helmet intercom (Cardo / Sena)'}]},
            {key:'ignitionAutoStart',label:'Auto-start on bike power',type:'toggle'},
            {key:'ignitionAutoStop',label:'Auto-disconnect on power off',type:'toggle'},
            {key:'crashAlertEnabled',label:'Offline crash alert',type:'toggle'}
          ]},
          {id:'pack',title:'Pack Radar & Camera',description:'',items:[
            {key:'rearCamSource',label:'Rear-view / dashcam source',type:'select',options:[{value:'usb_uvc',label:'USB-C UVC camera'},{value:'phone_rear',label:'Phone rear camera'},{value:'wifi_stream',label:'Wi-Fi action cam (GoPro / Insta360)'}]},
            {key:'rearCamMirror',label:'Mirror rear-view PiP',type:'toggle'},
            {key:'packRadarEnabled',label:'Offline Pack Radar (BLE)',type:'toggle'},
            {key:'packIntercomEnabled',label:'Pack Mesh Intercom',type:'toggle'},
            {key:'packIntercomMode',label:'Intercom mic mode',type:'select',options:[{value:'ptt',label:'Push-to-Talk (PTT)'},{value:'vox',label:'Hands-free voice (VOX)'},{value:'open',label:'Open mic'}]},
            {key:'packIntercomBtSco',label:'Route intercom to Bluetooth helmet',type:'toggle'}
          ]},
          {id:'display',title:'Display',description:'',items:[
            {key:'carPlayAppearance',label:'CarPlay appearance',type:'select',options:[{value:'system',label:'Follow Android'},{value:'day',label:'Day'},{value:'night',label:'Night'},{value:'schedule',label:'Schedule'}]},
            {key:'nightStart',label:'Night begins',type:'range',min:0,max:1439,step:1},
            {key:'nightEnd',label:'Day begins',type:'range',min:0,max:1439,step:1}
          ]}
        ],
        onboarding:{completed:true},
        capabilities:{nativeReceiver:false,projectionHost:true,siri:true},
        picture:{available:true,brightness:0,contrast:100,saturation:100,warmth:0},
        safeArea:{available:true,width:1280,height:720,left:0,top:0,right:0,bottom:0},
        customWallpaper:{available:false,active:false,dataUrl:null},
        biker:{rainLock:false,hasGpsSpeed:true,speed:78,speedUnit:'kmh',leanAngle:-18,maxLeanLeft:31,maxLeanRight:28,batteryPercent:86,charging:true,tempC:36.4,thermalState:'normal',crashState:'idle',crashSecondsLeft:0,emergencyContactSet:true,emergencyContactHint:'•••5309'},
        rearCam:{visible:false,recording:false,recordingSeconds:0,source:'usb_uvc',streamUrl:'http://10.5.5.9:8080/live',usbDetected:true,status:'Preview ready',lastClip:''},
        packRadar:{active:true,status:'Broadcasting BLE beacon',packCode:'ALPS26',peerCount:3,behindCount:1,aheadCount:2,spreadMeters:120,peerCrashAlert:false,peers:[]},
        packIntercom:{running:true,muted:false,ptt:false,transmitting:false,btHelmetRouted:true,mode:'ptt',activeSpeakers:0,status:'Pack intercom · BT helmet'},
        diagnostics:{version:'0.2.1-biker',androidVersion:'Web Preview',deviceModel:'HaloPlay Glass UI',localOnly:true,sessionRunning:true,sessionActive:true,videoReady:false,lastProblem:'No recent connection problem'}
      };
      let crashTimer = null;
      bridge = {
        postMessage(raw) {
          const req = JSON.parse(raw), p = req.payload || {};
          if (req.action === 'setSetting') {
            demo.settings[p.key] = p.value;
            if (p.key === 'speedUnit') demo.biker.speedUnit = p.value;
            if (p.key === 'packRadarEnabled') demo.packRadar.active = !!p.value;
            if (p.key === 'packIntercomEnabled') demo.packIntercom.running = !!p.value;
          } else if (req.action === 'biker.rainLock') demo.biker.rainLock = !!p.enabled;
          else if (req.action === 'biker.zeroLean') demo.biker.leanAngle = 0;
          else if (req.action === 'biker.crashTest') {
            clearInterval(crashTimer); demo.biker.crashState = 'countdown'; demo.biker.crashSecondsLeft = 15;
            crashTimer = setInterval(() => {
              demo.biker.crashSecondsLeft -= 1;
              if (demo.biker.crashSecondsLeft <= 0) { clearInterval(crashTimer); demo.biker.crashState = 'alerting'; }
              acceptState({...demo});
            }, 1000);
          } else if (req.action === 'biker.crashCancel') { clearInterval(crashTimer); demo.biker.crashState = 'idle'; demo.biker.crashSecondsLeft = 0; }
          else if (req.action === 'biker.crashSendNow') { clearInterval(crashTimer); demo.biker.crashState = 'alerting'; demo.biker.crashSecondsLeft = 0; }
          else if (req.action === 'rearcam.toggle') demo.rearCam.visible = p.visible !== undefined ? !!p.visible : !demo.rearCam.visible;
          else if (req.action === 'rearcam.record') demo.rearCam.recording = !demo.rearCam.recording;
          else if (req.action === 'rearcam.setUrl') demo.rearCam.streamUrl = String(p.url || '');
          else if (req.action === 'pack.setCode') demo.packRadar.packCode = String(p.code || 'HALO1').toUpperCase();
          else if (req.action === 'pack.ptt') { demo.packIntercom.ptt = !!p.active; demo.packIntercom.transmitting = !!p.active && !demo.packIntercom.muted; }
          else if (req.action === 'pack.mute') { demo.packIntercom.muted = !!p.muted; if (demo.packIntercom.muted) demo.packIntercom.transmitting = false; }
          else if (req.action === 'biker.setEmergencyContact') { const ph = String(p.phone || '').trim(); demo.biker.emergencyContactSet = !!ph; demo.biker.emergencyContactHint = ph ? `•••${ph.slice(-4)}` : ''; }
          receive({id:req.id, ok:true, result:{state:{...demo}}});
        }
      };
      command('getState', {}, {silent:true});
    }, 350);
  }
})();
