// 既可作为 Service Worker 运行，也可被页面 <script> 直接引入（此时不执行任何逻辑）
(function () {
  if (typeof window !== "undefined") return;
  if (typeof self === "undefined" || !self.addEventListener) return;

  var SHELL = "glass-shell-v3";
  var KEY = new URL("__index__", self.registration.scope).toString();

  function putShell(resp) {
    try {
      if (!resp || !resp.ok) return resp;
      var copy = resp.clone();
      caches.open(SHELL).then(function (c) { c.put(KEY, copy); });
    } catch (e) {}
    return resp;
  }

  self.addEventListener("fetch", function (event) {
    var req = event.request;
    if (req.method !== "GET") return;

    try {
      var u0 = new URL(req.url);
      if (/reset\.html$/.test(u0.pathname)) return; // 救急页面永远直连网络
    } catch (e) {}

    if (req.mode === "navigate") {
      var url;
      try { url = new URL(req.url); } catch (e) { url = null; }
      var forced = !!(url && url.searchParams.get("v"));
      if (forced) {
        // 版本更新时强制走网络拿新页面，网络失败再退回缓存
        event.respondWith(fetch(req).then(putShell).catch(function () {
          return caches.open(SHELL).then(function (c) {
            return c.match(KEY).then(function (hit) {
              return hit || new Response("离线，请连上网再打开", { status: 504, headers: { "Content-Type": "text/plain;charset=utf-8" } });
            });
          });
        }));
        return;
      }
      // 平常打开：先用缓存秒开，同时后台悄悄更新
      event.respondWith(caches.open(SHELL).then(function (cache) {
        return cache.match(KEY).then(function (hit) {
          var net = fetch(req).then(function (resp) {
            if (resp && resp.ok) cache.put(KEY, resp.clone());
            return resp;
          }).catch(function () { return null; });
          if (hit) { event.waitUntil(net); return hit; }
          return net.then(function (resp) {
            return resp || new Response("离线，请连上网再打开", { status: 504, headers: { "Content-Type": "text/plain;charset=utf-8" } });
          });
        });
      }));
      return;
    }

    event.respondWith(fetch(req).catch(function () {
      return caches.match(req).then(function (hit) {
        return hit || new Response("", { status: 504, statusText: "offline" });
      });
    }));
  });

  self.addEventListener("install", function (event) {
    self.skipWaiting();
    event.waitUntil(caches.open(SHELL).then(function (cache) {
      return cache.add(new URL("index.html", self.registration.scope).toString()).catch(function () {});
    }));
  });

  self.addEventListener("activate", function (event) {
    event.waitUntil((async function () {
      var keys = await caches.keys();
      await Promise.all(keys.map(function (k) {
        if (k !== SHELL && k.indexOf("glass-shell") === 0) return caches.delete(k);
        return Promise.resolve();
      }));
      await self.clients.claim();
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
        return self.clients.openWindow("?chat=" + encodeURIComponent(chatId));
      }
    })());
  });
})();
