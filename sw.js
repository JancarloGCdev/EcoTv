// TV Espejo: muestra los avisos que manda la TV (respuestas a tus mensajes),
// aunque la página esté cerrada. No guarda nada en caché.
self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', (e) => e.waitUntil(self.clients.claim()));

self.addEventListener('push', (e) => {
  let d = {};
  try { d = e.data ? e.data.json() : {}; } catch (_) { d = { body: e.data ? e.data.text() : '' }; }
  e.waitUntil(self.registration.showNotification(d.title || 'TV Espejo', {
    body: d.body || '',
    tag: d.tag || 'tvespejo',
    icon: 'icon-192.png',
    badge: 'icon-192.png',
    data: { url: './#replies' },
  }));
});

self.addEventListener('notificationclick', (e) => {
  e.notification.close();
  e.waitUntil((async () => {
    const wins = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
    for (const w of wins) {
      if ('focus' in w) { w.postMessage({ t: 'openReplies' }); return w.focus(); }
    }
    return self.clients.openWindow((e.notification.data && e.notification.data.url) || './');
  })());
});
