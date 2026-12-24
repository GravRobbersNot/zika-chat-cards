// 既可作为 Service Worker 运行，也可被页面 <script> 直接引入（此时不执行任何逻辑）
(function () {
  if (typeof window !== "undefined") return;
  if (typeof self === "undefined" || !self.addEventListener) return;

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
