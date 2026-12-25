// 只负责系统通知与离线兜底，不再缓存页面本体（避免"卡在旧版本"）
(function () {
  if (typeof window !== "undefined") return;
  if (typeof self === "undefined" || !self.addEventListener) return;

  self.addEventListener("install", function () { self.skipWaiting(); });

  self.addEventListener("activate", function (event) {
    event.waitUntil((async function () {
      var keys = await caches.keys();
      await Promise.all(keys.map(function (k) { return caches.delete(k); }));
      await self.clients.claim();
    })());
  });

  self.addEventListener("fetch", function (event) {
    // 页面与数据一律走网络，浏览器自己的缓存已经够用
    return;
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
        return self.clients.openWindow("index.html?chat=" + encodeURIComponent(chatId));
      }
    })());
  });
})();
