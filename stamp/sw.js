/* 猫咪社 · 传讯 —— 只用来接收通知点击，不缓存任何页面，保证打开就是最新 */
self.addEventListener('install', function (e) { self.skipWaiting(); });
self.addEventListener('activate', function (e) { e.waitUntil(self.clients.claim()); });

self.addEventListener('notificationclick', function (e) {
  e.notification.close();
  e.waitUntil(
    self.clients.matchAll({ type: 'window', includeUncontrolled: true }).then(function (list) {
      for (var i = 0; i < list.length; i++) {
        var c = list[i];
        if (c.url.indexOf('/stamp/') !== -1 && 'focus' in c) return c.focus();
      }
      if (self.clients.openWindow) return self.clients.openWindow('./');
    })
  );
});

self.addEventListener('push', function (e) {
  var d = {};
  try { d = e.data ? e.data.json() : {}; } catch (err) { d = {}; }
  e.waitUntil(
    self.registration.showNotification(d.title || '猫咪社', {
      body: d.body || '有新消息',
      icon: './assets/icon-192.png',
      badge: './assets/icon-192.png',
      vibrate: [80, 50, 80],
      data: { url: './' }
    })
  );
});
