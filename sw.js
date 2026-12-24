// Calco: muestra los avisos que manda la TV (respuestas a tus mensajes),
// aunque la página esté cerrada. No guarda nada en caché.
self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', (e) => e.waitUntil(self.clients.claim()));

self.addEventListener('push', (e) => {
  let d = {};
  try { d = e.data ? e.data.json() : {}; } catch (_) { d = { body: e.data ? e.data.text() : '' }; }
  e.waitUntil(suenaEnLaPagina().then((silent) => self.registration.showNotification(d.title || 'Calco', {
    body: d.body || '',
    silent,
    tag: d.tag || 'tvespejo',
    icon: 'icon-192.png',
    badge: 'icon-192.png',
    data: { url: './#replies' },
  })));
});

// Con Calco a la vista y listo para sonar, el timbre lo pone la página y este
// aviso va en silencio. Si la página no contesta enseguida, suena el del sistema.
async function suenaEnLaPagina() {
  try {
    const wins = await self.clients.matchAll({ type: 'window' });
    const w = wins.find((x) => x.visibilityState === 'visible');
    if (!w) return false;
    return await new Promise((ok) => {
      const ch = new MessageChannel();
      ch.port1.onmessage = (m) => ok(m.data === true);
      setTimeout(() => ok(false), 400);
      w.postMessage({ t: 'bell?' }, [ch.port2]);
    });
  } catch (_) { return false; }
}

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
