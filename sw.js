// 只负责系统通知与离线兜底，不再缓存页面本体（避免"卡在旧版本"）
(function () {
  if (typeof window !== "undefined") return;
  if (typeof self === "undefined" || !self.addEventListener) return;

  var SHELL = "glass-shell-v1";
  self.addEventListener("install", function (event) {
    self.skipWaiting();
    /* 装上时先存一份页面本体：以后域名被拦、断网，老用户还能照常打开 */
    event.waitUntil((async function () {
      try {
        var c = await caches.open(SHELL);
        await c.addAll(["./index.html"]);
      } catch (e) {}
    })());
  });

  self.addEventListener("activate", function (event) {
    event.waitUntil((async function () {
      var keys = await caches.keys();
      await Promise.all(keys.filter(function (k) { return k !== SHELL; }).map(function (k) { return caches.delete(k); }));
      await self.clients.claim();
    })());
  });

  self.addEventListener("fetch", function (event) {
    var req = event.request;
    if (req.method !== "GET") return;
    var url;
    try { url = new URL(req.url); } catch (e) { return; }
    if (url.origin !== self.location.origin) return;
    var isDoc = req.mode === "navigate" || /([\\/]|^)index\.html?$/i.test(url.pathname) || /\/$/.test(url.pathname);
    if (!isDoc) return; // 其它资源还是走网络，避免卡在旧版本
    event.respondWith((async function () {
      var cache = await caches.open(SHELL);
      try {
        var ctrl = new AbortController();
        var timer = setTimeout(function () { try { ctrl.abort(); } catch (e) {} }, 12000);
        var res;
        try { res = await fetch(req, { signal: ctrl.signal }); }
        finally { clearTimeout(timer); }
        if (res && res.ok) { try { await cache.put(req, res.clone()); } catch (e) {} }
        return res;
      } catch (e) {
        var hit = await cache.match(req, { ignoreSearch: true });
        if (!hit) hit = await cache.match("index.html", { ignoreSearch: true });
        if (hit) return hit;
        return new Response("网络暂时连不上，稍后再试一次。", { status: 503, headers: { "Content-Type": "text/plain; charset=utf-8" } });
      }
    })());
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
