'use strict';
const $ = (id) => document.getElementById(id);

const state = {
  pos: null,          // latest GeolocationPosition
  heading: null,      // degrees, kept while moving
  dem: null,          // terrain elevation (m) from Open-Meteo
  wxAt: null,         // {lat, lon, time} of last weather fetch
  cams: [],           // [lat, lon, limit, heading, address, section]
  near: [],           // cameras within 5 km, sorted by distance
  warned: new Map(),  // camera index -> last warning time
  wakeLock: null,
};

const WMO = {
  0: '晴', 1: '大致晴朗', 2: '多雲', 3: '陰', 45: '霧', 48: '霧淞',
  51: '毛毛雨', 53: '毛毛雨', 55: '毛毛雨', 56: '凍雨', 57: '凍雨',
  61: '小雨', 63: '雨', 65: '大雨', 66: '凍雨', 67: '凍雨',
  71: '小雪', 73: '雪', 75: '大雪', 77: '雪粒',
  80: '陣雨', 81: '陣雨', 82: '強陣雨', 85: '陣雪', 86: '陣雪',
  95: '雷雨', 96: '雷雨夾冰雹', 99: '雷雨夾冰雹',
};
const COMPASS = ['北', '東北', '東', '東南', '南', '西南', '西', '西北'];

// ---------- geometry ----------
const rad = (d) => d * Math.PI / 180;
function distance(lat1, lon1, lat2, lon2) {
  const dLat = rad(lat2 - lat1), dLon = rad(lon2 - lon1);
  const a = Math.sin(dLat / 2) ** 2 + Math.cos(rad(lat1)) * Math.cos(rad(lat2)) * Math.sin(dLon / 2) ** 2;
  return 6371000 * 2 * Math.asin(Math.sqrt(a));
}
function bearing(lat1, lon1, lat2, lon2) {
  const y = Math.sin(rad(lon2 - lon1)) * Math.cos(rad(lat2));
  const x = Math.cos(rad(lat1)) * Math.sin(rad(lat2)) - Math.sin(rad(lat1)) * Math.cos(rad(lat2)) * Math.cos(rad(lon2 - lon1));
  return (Math.atan2(y, x) * 180 / Math.PI + 360) % 360;
}
const angleDiff = (a, b) => Math.abs(((a - b + 540) % 360) - 180);
const fmtDist = (m) => m >= 1000 ? (m / 1000).toFixed(1) + ' 公里' : Math.round(m / 10) * 10 + ' 公尺';

// ---------- map ----------
let map, meMarker, camLayer;
function initMap() {
  map = L.map('map', { zoomControl: false, attributionControl: false }).setView([23.7, 121], 7);
  L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png', { maxZoom: 19 }).addTo(map);
  camLayer = L.layerGroup().addTo(map);
}
function drawMap(lat, lon) {
  if (!map) return;
  if (!meMarker) {
    meMarker = L.circleMarker([lat, lon], { radius: 8, color: '#fff', weight: 2, fillColor: '#4fd1c5', fillOpacity: 1 }).addTo(map);
    map.setView([lat, lon], 14);
  } else {
    meMarker.setLatLng([lat, lon]);
    map.panTo([lat, lon], { animate: false });
  }
  camLayer.clearLayers();
  if (state.target) {
    const c = state.target.cam;
    L.circleMarker([c[0], c[1]], { radius: 9, color: '#e0242b', weight: 4, fillColor: '#fff', fillOpacity: 1 }).addTo(camLayer);
  }
}

// ---------- weather + terrain elevation ----------
async function refreshWeather(lat, lon) {
  const now = Date.now();
  const w = state.wxAt;
  if (w && now - w.time < 10 * 60e3 && distance(lat, lon, w.lat, w.lon) < 1000) return;
  state.wxAt = { lat, lon, time: now };
  try {
    const url = 'https://api.open-meteo.com/v1/forecast?latitude=' + lat.toFixed(4) + '&longitude=' + lon.toFixed(4) +
      '&current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m&timezone=auto';
    const r = await fetch(url);
    if (!r.ok) throw new Error(r.status);
    const d = await r.json();
    const c = d.current;
    $('temp').textContent = c.temperature_2m.toFixed(1);
    $('wxDesc').textContent = WMO[c.weather_code] || '--';
    $('wxMore').innerHTML = `體感 <b>${Math.round(c.apparent_temperature)}°</b>　濕度 <b>${c.relative_humidity_2m}%</b>　風 <b>${Math.round(c.wind_speed_10m)}</b> km/h`;
    $('wxTime').textContent = '氣象更新 ' + new Date().toLocaleTimeString('zh-TW', { hour: '2-digit', minute: '2-digit' });
  } catch (e) {
    state.wxAt = null; // retry on next fix
    if ($('temp').textContent === '--') $('wxDesc').textContent = '氣象暫時無法取得';
  }
  // Terrain height comes from its own endpoint (90 m DEM at the exact point; the forecast's is a grid-cell value).
  try {
    const r = await fetch('https://api.open-meteo.com/v1/elevation?latitude=' + lat.toFixed(5) + '&longitude=' + lon.toFixed(5));
    if (!r.ok) throw new Error(r.status);
    const e = (await r.json()).elevation;
    if (Array.isArray(e) && Number.isFinite(e[0])) state.dem = e[0];
  } catch (e) { /* keep the previous value */ }
  renderAltitude();
}

// ---------- altitude ----------
function renderAltitude() {
  const c = state.pos && state.pos.coords;
  const gps = c && Number.isFinite(c.altitude) ? c.altitude : null;
  const main = gps != null ? gps : state.dem;
  $('alt').textContent = main != null ? Math.round(main) : '--';
  $('altGps').textContent = gps != null ? Math.round(gps) + ' m' : '無';
  $('altDem').textContent = state.dem != null ? Math.round(state.dem) + ' m' : '--';
  $('altAcc').textContent = gps != null && Number.isFinite(c.altitudeAccuracy) ? '±' + Math.round(c.altitudeAccuracy) + ' m' : '';
}

// ---------- speed cameras ----------
async function loadCameras() {
  try {
    const d = await (await fetch('cameras.json')).json();
    state.cams = d.cams;
    $('camUpdated').textContent = `共 ${d.count} 處，資料日期 ${d.updated.slice(0, 10)}`;
    if (state.pos) onPosition(state.pos);
  } catch (e) {
    $('camUpdated').textContent = '測速資料載入失敗';
  }
}

function updateCameras(lat, lon, speedKmh) {
  const near = [];
  const dLat = 5000 / 111000, dLon = dLat / Math.cos(rad(lat));
  state.cams.forEach((cam, i) => {
    if (Math.abs(cam[0] - lat) > dLat || Math.abs(cam[1] - lon) > dLon) return;
    const dist = distance(lat, lon, cam[0], cam[1]);
    if (dist <= 5000) near.push({ i, cam, dist, brg: bearing(lat, lon, cam[0], cam[1]) });
  });
  near.sort((a, b) => a.dist - b.dist);
  state.near = near;

  // A camera counts as "ahead" when we are moving toward it and (if known) travelling the direction it watches.
  const limitDist = +$('optDist').value;
  const moving = speedKmh != null && speedKmh >= 15 && state.heading != null;
  const target = near.find((n) => {
    if (n.dist > limitDist) return false;
    if (!moving) return false; // only warn while driving toward it
    if (angleDiff(state.heading, n.brg) > 50) return false;
    return n.cam[3] == null || angleDiff(state.heading, n.cam[3]) <= 60;
  });

  state.target = target || null;
  const box = $('alert');
  if (!target) { box.hidden = true; $('speedBox').classList.remove('over'); return; }
  const over = speedKmh != null && speedKmh > target.cam[2];
  box.hidden = false;
  box.classList.toggle('over', over);
  $('speedBox').classList.toggle('over', over);
  $('alertLimit').textContent = target.cam[2];
  $('alertTitle').textContent = over ? '超速！前方測速照相' : (target.cam[5] ? '前方區間測速' : '前方測速照相');
  $('alertDist').textContent = fmtDist(target.dist);
  $('alertAddr').textContent = target.cam[4];

  const last = state.warned.get(target.i) || 0;
  if (Date.now() - last > 3 * 60e3) {
    state.warned.set(target.i, Date.now());
    announce(`前方${fmtDist(target.dist)}${target.cam[5] ? '區間測速' : '測速照相'}，速限${target.cam[2]}`);
  }
}

const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));

function announce(text) {
  if (navigator.vibrate) navigator.vibrate([200, 100, 200]);
  if (!$('optVoice').checked || !('speechSynthesis' in window)) return;
  const u = new SpeechSynthesisUtterance(text);
  u.lang = 'zh-TW';
  speechSynthesis.cancel();
  speechSynthesis.speak(u);
}

// ---------- position ----------
function onPosition(pos) {
  state.pos = pos;
  const c = pos.coords;
  let speedKmh = Number.isFinite(c.speed) && c.speed !== null ? c.speed * 3.6 : null;
  let hdg = Number.isFinite(c.heading) && c.heading !== null ? c.heading : null;
  // Some phones report no speed or heading; work them out from the previous fix.
  const prev = state.prevFix;
  if (prev) {
    const dt = (pos.timestamp - prev.t) / 1000;
    const d = distance(prev.lat, prev.lon, c.latitude, c.longitude);
    if (dt >= 0.5 && dt <= 10) {
      if (speedKmh == null) speedKmh = d > Math.max(3, c.accuracy / 4) ? d / dt * 3.6 : 0;
      if (hdg == null && d > 5) hdg = bearing(prev.lat, prev.lon, c.latitude, c.longitude);
    }
  }
  if (!prev || pos.timestamp - prev.t >= 900) state.prevFix = { lat: c.latitude, lon: c.longitude, t: pos.timestamp };
  state.speedKmh = speedKmh;
  if (hdg != null && speedKmh >= 5) state.heading = hdg;

  $('status').textContent = '定位中';
  $('status').className = 'pill ok';
  $('coords').textContent = c.latitude.toFixed(6) + ', ' + c.longitude.toFixed(6);
  $('gmapLink').href = 'https://www.google.com/maps/search/?api=1&query=' + c.latitude.toFixed(6) + ',' + c.longitude.toFixed(6);
  $('acc').textContent = '精度 ±' + Math.round(c.accuracy) + ' 公尺';
  $('speed').textContent = speedKmh != null ? Math.round(speedKmh) : '--';
  $('heading').textContent = state.heading != null ? COMPASS[Math.round(state.heading / 45) % 8] + ' ' + Math.round(state.heading) + '°' : '--';

  renderAltitude();
  updateCameras(c.latitude, c.longitude, speedKmh);
  drawMap(c.latitude, c.longitude);
  refreshWeather(c.latitude, c.longitude);
}

function onError(err) {
  const msg = err.code === 1 ? '定位權限被拒絕，請到瀏覽器設定允許此網站使用位置。'
    : err.code === 2 ? '目前無法取得位置，請確認已開啟定位並移到空曠處。' : '定位逾時，持續嘗試中。';
  $('status').textContent = '定位失敗';
  $('status').className = 'pill bad';
  if (!state.pos) { $('start').hidden = false; $('startErr').hidden = false; $('startErr').textContent = msg; }
}

function start() {
  if (!('geolocation' in navigator)) {
    $('startErr').hidden = false;
    $('startErr').textContent = '這個瀏覽器不支援定位。';
    return;
  }
  $('start').hidden = true;
  $('status').textContent = '取得位置中';
  navigator.geolocation.watchPosition(onPosition, onError, { enableHighAccuracy: true, maximumAge: 2000, timeout: 20000 });
  keepAwake();
  if ('speechSynthesis' in window) speechSynthesis.speak(new SpeechSynthesisUtterance('')); // unlock voice on iOS
}

async function keepAwake() {
  if (!('wakeLock' in navigator)) return;
  try {
    if ($('optAwake').checked && document.visibilityState === 'visible') {
      state.wakeLock = await navigator.wakeLock.request('screen');
    } else if (state.wakeLock) {
      await state.wakeLock.release();
      state.wakeLock = null;
    }
  } catch (e) { /* not granted; ignore */ }
}

// ---------- step counter ----------
// Counts steps from the phone's motion sensor while the page is open. Paused above 12 km/h so a car ride adds nothing.
const STRIDE_M = 0.7;
const pedo = { on: false, day: '', count: 0, grav: 9.8, smooth: 0, above: false, lastStep: 0 };
const today = () => new Date().toLocaleDateString('sv');

function loadSteps() {
  pedo.day = today();
  try {
    const s = JSON.parse(localStorage.getItem('steps') || 'null');
    pedo.count = s && s.day === pedo.day ? s.count : 0;
  } catch (e) { pedo.count = 0; }
  renderSteps();
}
function renderSteps() {
  $('steps').textContent = pedo.count.toLocaleString();
  $('stepMore').textContent = '約 ' + fmtDist(pedo.count * STRIDE_M) + (pedo.on ? '　計步中' : '');
}
function onMotion(e) {
  const g = e.accelerationIncludingGravity;
  if (!g || g.x == null) return;
  const mag = Math.hypot(g.x, g.y, g.z);
  pedo.grav += (mag - pedo.grav) * 0.02;            // slow average = gravity
  pedo.smooth += (mag - pedo.grav - pedo.smooth) * 0.3; // light smoothing of the rest
  if (state.speedKmh > 12) { pedo.above = false; return; }
  const now = e.timeStamp || performance.now();
  if (!pedo.above && pedo.smooth > 1.2 && now - pedo.lastStep > 280) {
    pedo.above = true;
    pedo.lastStep = now;
    if (today() !== pedo.day) { pedo.day = today(); pedo.count = 0; }
    pedo.count++;
    try { localStorage.setItem('steps', JSON.stringify({ day: pedo.day, count: pedo.count })); } catch (err) { /* private mode */ }
    renderSteps();
  } else if (pedo.above && pedo.smooth < 0.4) {
    pedo.above = false;
  }
}
async function startSteps() {
  if (pedo.on) return;
  if (!('DeviceMotionEvent' in window)) { $('stepBtn').textContent = '此裝置不支援'; $('stepBtn').disabled = true; return; }
  try {
    // iOS asks for motion access and only from a tap.
    if (typeof DeviceMotionEvent.requestPermission === 'function' && await DeviceMotionEvent.requestPermission() !== 'granted') {
      $('stepBtn').textContent = '未取得動作感測權限';
      return;
    }
  } catch (e) { return; } // not called from a tap; the button stays for the user to press
  window.addEventListener('devicemotion', onMotion);
  pedo.on = true;
  $('stepBtn').hidden = true;
  try { localStorage.setItem('stepsOn', '1'); } catch (e) { /* ignore */ }
  renderSteps();
}

// ---------- wiring ----------
$('stepBtn').addEventListener('click', startSteps);
$('startBtn').addEventListener('click', start);
$('optAwake').addEventListener('change', keepAwake);
document.addEventListener('visibilitychange', () => { if (state.pos) keepAwake(); });
$('copyBtn').addEventListener('click', async () => {
  if (!state.pos) return;
  const c = state.pos.coords;
  try {
    await navigator.clipboard.writeText(c.latitude.toFixed(6) + ',' + c.longitude.toFixed(6));
    $('copyBtn').textContent = '已複製';
  } catch (e) { $('copyBtn').textContent = '無法複製'; }
  setTimeout(() => { $('copyBtn').textContent = '複製座標'; }, 1500);
});

initMap();
loadCameras();
loadSteps();
try { if (localStorage.getItem('stepsOn')) startSteps(); } catch (e) { /* ignore */ }
if ('serviceWorker' in navigator) {
  // When a new version takes over, reload once so the screen shows it.
  const hadController = !!navigator.serviceWorker.controller;
  let reloaded = false;
  navigator.serviceWorker.addEventListener('controllerchange', () => {
    if (hadController && !reloaded) { reloaded = true; location.reload(); }
  });
  navigator.serviceWorker.register('sw.js', { updateViaCache: 'none' }).then((reg) => reg.update()).catch(() => {});
}
// Resume without a tap when permission was already granted.
if (navigator.permissions) {
  navigator.permissions.query({ name: 'geolocation' }).then((p) => { if (p.state === 'granted') start(); }).catch(() => {});
}
