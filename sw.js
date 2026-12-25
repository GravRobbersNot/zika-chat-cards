// 既可作为 Service Worker 运行，也可被页面 <script> 直接引入（此时不执行任何逻辑）
(function () {
  if (typeof window !== "undefined") return;
  if (typeof self === "undefined" || !self.addEventListener) return;

  // 让浏览器把站点当成可安装的 App：只做网络直连，不缓存页面，避免版本更新后拿到旧页面
  self.addEventListener("fetch", function (event) {
    if (event.request.method !== "GET") return;
    if (event.request.mode === "navigate") return;
    event.respondWith(fetch(event.request).catch(function () {
      return caches.match(event.request).then(function (hit) {
        return hit || new Response("", { status: 504, statusText: "offline" });
      });
    }));
  });

  self.addEventListener("install", function (event) {
    self.skipWaiting();
  });

  self.addEventListener("activate", function (event) {
    event.waitUntil(self.clients.claim());
  });

  self.addEventListener("message", function (event) {
    var data = event.data || {};
    if (data.type !== "notify") return;
    var payload = {
      body: data.body || "",
      tag: "glass-chat-" + (data.chatId || "test"),
      renotify: true,
      data: { chatId: data.chatId || "" }
    };
    if (data.icon) payload.icon = data.icon;
    event.waitUntil(self.registration.showNotification(data.title || "猫咪社", payload));
  });

  self.addEventListener("notificationclick", function (event) {
    event.notification.close();
    var chatId = (event.notification.data && event.notification.data.chatId) || "";
    event.waitUntil((async function () {
      var all = await self.clients.matchAll({ type: "window", includeUncontrolled: true });
      for (var i = 0; i < all.length; i++) {
        var client = all[i];
        try { client.postMessage({ type: "openChat", chatId: chatId }); } catch (error) {}
        if ("focus" in client) return client.focus();
      }
      if (self.clients.openWindow) {
        return self.clients.openWindow("?chat=" + encodeURIComponent(chatId));
      }
    })());
  });
})();
