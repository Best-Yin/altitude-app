// Offline shell: the app's own files are cached; weather and map tiles always go to the network.
const CACHE = 'altimeter-v2';
const SHELL = ['./', 'index.html', 'style.css', 'app.js', 'cameras.json', 'manifest.webmanifest',
  'icon.svg', 'icon-192.png', 'vendor/leaflet.js', 'vendor/leaflet.css'];

self.addEventListener('install', (e) => {
  e.waitUntil(caches.open(CACHE).then((c) => c.addAll(SHELL)).then(() => self.skipWaiting()));
});
self.addEventListener('activate', (e) => {
  e.waitUntil(caches.keys().then((keys) => Promise.all(keys.filter((k) => k !== CACHE).map((k) => caches.delete(k))))
    .then(() => self.clients.claim()));
});
self.addEventListener('fetch', (e) => {
  const url = new URL(e.request.url);
  if (e.request.method !== 'GET' || url.origin !== location.origin) return;
  // Network first so updates show up; fall back to the cache when offline.
  // 'no-cache' makes the browser check with the server instead of reusing its 10-minute copy.
  e.respondWith(fetch(e.request, { cache: 'no-cache' }).then((r) => {
    if (r.ok) { const copy = r.clone(); caches.open(CACHE).then((c) => c.put(e.request, copy)); }
    return r;
  }).catch(() => caches.match(e.request, { ignoreSearch: true })));
});
