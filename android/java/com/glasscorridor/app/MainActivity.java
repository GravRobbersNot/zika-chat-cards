package com.glasscorridor.app;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.OutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import android.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 玻璃长廊 · 网页套壳 App (v1.2)
 * 每次启动先读线上 version.json：版本一变就清 HTTP 缓存并用 ?v=版本 加载，
 * 所以网站更新后 App 打开就是新版，不需要重新打包安装。
 */
public class MainActivity extends Activity {

    private static final String SITE = "https://gravrobbersnot.github.io/zika-chat-cards/";
    private static final String CHANNEL_ID = "glass_messages_v2";
    private static final int REQ_FILE = 1001;
    private static final int REQ_NOTIFY = 1002;
    private static final int REQ_MIC = 1003;
    private android.webkit.PermissionRequest pendingWebPermission;

    private WebView web;
    private ValueCallback<Uri[]> filePathCallback;
    private NotificationManager nm;
    private SharedPreferences sp;
    private long lastBackPress = 0L;
    private long apkDownloadId = -1L;
    private BroadcastReceiver apkReceiver;
    private final ArrayList<String> jsErrors = new ArrayList<>();
    // 网易云扫码：由 App 主动取 key / 轮询，再把结果推回网页，不依赖 JS 桥对象是否注入成功
    private final android.os.Handler neHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private volatile String neKey = "";
    private volatile boolean neWant = false;
    private boolean nePumpStarted = false;
    private int lastNeReqId = 0;
    // 供保活服务读取/驱动网页里的音乐播放器（酷狗那种系统播放卡）
    private static java.lang.ref.WeakReference<WebView> sWebRef;
    public static volatile String musicState = "";
    public static final String ACTION_MUSIC_CMD = "com.glasscorridor.app.MUSIC_CMD";

    /** 网页里的「补算」入口：后台被系统节流时靠它把该发的消息补出来 */
    public static final String WEB_TICK_JS =
            "(function(){try{if(window.__glassEnsureAudio)window.__glassEnsureAudio();}catch(e){}"
            + "try{if(window.__glassTick)window.__glassTick();}catch(e){}"
            + "try{if(window.__proactiveCatchUp)window.__proactiveCatchUp();}catch(e){}})();";

    /** 保活服务也会调这个，两条心跳（服务 + WebView）互为兜底 */
    public static void pumpTick() {
        final WebView w = sWebRef == null ? null : sWebRef.get();
        if (w == null) return;
        w.post(new Runnable() {
            @Override
            public void run() {
                try { w.resumeTimers(); } catch (Exception ignored) { }
                try { w.evaluateJavascript(WEB_TICK_JS, null); } catch (Exception ignored) { }
            }
        });
    }

    public static void callWeb(final String js) {
        final WebView w = sWebRef == null ? null : sWebRef.get();
        if (w == null) return;
        w.post(new Runnable() {
            @Override
            public void run() {
                try { w.evaluateJavascript(js, null); } catch (Exception ignored) { }
            }
        });
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sp = getSharedPreferences("glass_app", MODE_PRIVATE);
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        createChannel();
        askNotifyPermission();
        checkWebViewEngine();

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#eef5fb"));

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(true);
        // WebView 默认会跟随手机「系统字体大小」，一调大网页字/气泡全都变大 —— 固定 100%
        try { s.setTextZoom(100); } catch (Exception ignored) {}
        // 嵌官方播放器需要第三方 cookie（登录态）+ 媒体自动播放
        try { android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(web, true); } catch (Exception ignored) {}
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        if (Build.VERSION.SDK_INT >= 21) {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        }

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                String host = u.getHost() == null ? "" : u.getHost();
                if (host.endsWith("gravrobbersnot.github.io")) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception ignored) {
                }
                return true;
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request != null && request.isForMainFrame()) {
                    String desc = "";
                    if (Build.VERSION.SDK_INT >= 23 && error != null) {
                        desc = String.valueOf(error.getDescription());
                    }
                    showOfflinePage(desc);
                }
            }

            @Override
            public void onPageCommitVisible(WebView view, String url) {
                super.onPageCommitVisible(view, url);
                // 尽早在页面可交互前把通知桥接进去，页面初始化时就能认出"这是 App"
                view.evaluateJavascript(NOTIFY_BRIDGE_JS, null);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                view.evaluateJavascript(NOTIFY_BRIDGE_JS, null);
                view.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (web == null) return;
                        try {
                            web.evaluateJavascript(
                                    "(function(){try{if(window.__refreshNotify)window.__refreshNotify();}catch(e){}})()",
                                    null);
                        } catch (Exception ignored) {
                        }
                    }
                }, 500);
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage cm) {
                if (cm != null && cm.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    jsErrors.add(cm.message() + " @" + cm.lineNumber());
                    if (jsErrors.size() > 10) jsErrors.remove(0);
                }
                return true;
            }

            @Override
            public void onPermissionRequest(final android.webkit.PermissionRequest request) {
                if (request == null) return;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            boolean needMic = false;
                            for (String res : request.getResources()) {
                                String r = res == null ? "" : res.toUpperCase();
                                if (r.contains("MICROPHONE") || r.contains("AUDIO_CAPTURE")) needMic = true;
                            }
                            if (needMic
                                    && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                                if (pendingWebPermission != null) {
                                    try { pendingWebPermission.deny(); } catch (Exception ignored) { }
                                }
                                pendingWebPermission = request;
                                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                                return;
                            }
                            request.grant(request.getResources());
                        } catch (Exception e) {
                            try { request.deny(); } catch (Exception ignored) { }
                        }
                    }
                });
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                try {
                    Intent intent = params.createIntent();
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    startActivityForResult(intent, REQ_FILE);
                    return true;
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
            }
        });

        sWebRef = new java.lang.ref.WeakReference<>(web);
        web.addJavascriptInterface(new NotifyBridge(), "AndroidNotify");
        web.addJavascriptInterface(new NeteaseBridge(), "AndroidNetease");
        try { web.addJavascriptInterface(new MusicBridge(), "AndroidMusic"); } catch (Exception ignored) {}
        web.addJavascriptInterface(new SaveBridge(), "AndroidSave");
        try { web.addJavascriptInterface(new SkinBridge(), "AndroidSkin"); } catch (Exception ignored) {}
        web.postDelayed(new Runnable() {
            @Override
            public void run() { askIgnoreBattery(); }
        }, 2500);

        setContentView(web, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        startKeepAlive();
        startWebHeartbeat();
        startNeteasePump();
        loadLatest();
    }

    /** 起后台保活服务：通知栏常驻「正在后台运行」+ 媒体卡，系统不会随手清进程 */
    private void startKeepAlive() {
        try {
            Intent i = new Intent(this, KeepAliveService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(i);
            } else {
                startService(i);
            }
        } catch (Exception e) {
            try {
                startService(new Intent(this, KeepAliveService.class));
            } catch (Exception ignored) {
            }
        }
    }

    /** 每 10 秒叫一下网页里的补算函数，避免 WebView 在后台被节流后「该发不发」 */
    private void startWebHeartbeat() {
        final Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (web != null) {
                    try {
                        web.evaluateJavascript(WEB_TICK_JS, null);
                    } catch (Exception ignored) {
                    }
                }
                if (web != null) web.postDelayed(this, 10000);
            }
        };
        web.postDelayed(tick, 4000);
    }

    private String get(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setRequestMethod("GET");
            c.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
            c.setRequestProperty("Referer", "https://music.163.com/");
            String ck = sp.getString("neCookie", "");
            if (ck != null && !ck.isEmpty()) c.setRequestProperty("Cookie", ck);
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) return "{}";
            BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            return sb.toString();
        } catch (Exception e) {
            return "{}";
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 网页发来的网易云请求（搜索 / 我的歌单 / 歌单歌曲），结果推回 window.__neResp */
    private void handleNeReq(final String rid, final String fn, final String arg) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                String out = "{}";
                try {
                    if ("search".equals(fn)) {
                        String q = Uri.encode(arg == null ? "" : arg);
                        String csrf = csrfToken();
                        out = post("https://music.163.com/api/search/get/web?csrf_token=" + csrf
                                + "&s=" + q + "&type=1&offset=0&total=true&limit=30", "");
                        if (out == null || out.indexOf("songs") < 0) {
                            String o2 = post("https://music.163.com/api/cloudsearch/pc?csrf_token=" + csrf
                                    + "&s=" + q + "&type=1&offset=0&limit=30", "");
                            if (o2 != null && o2.indexOf("songs") >= 0) out = o2;
                        }
                    } else if ("account".equals(fn)) {
                        out = get("https://music.163.com/api/user/account");
                    } else if ("playlists".equals(fn)) {
                        String uid = arg == null ? "" : arg.trim();
                        if (uid.isEmpty() || "0".equals(uid) || "undefined".equals(uid)) {
                            String a2 = psAccountJson();
                            try {
                                uid = new org.json.JSONObject(a2).optString("userId", "");
                            } catch (Exception ignored) {
                            }
                        }
                        out = get("https://music.163.com/api/user/playlist?uid=" + Uri.encode(uid)
                                + "&limit=1000&offset=0&includeVideo=true&csrf_token=" + csrfToken());
                        if (out == null || out.indexOf("playlist") < 0) {
                            String out2 = get("https://music.163.com/api/user/playlist/?uid=" + Uri.encode(uid)
                                    + "&limit=1000&offset=0");
                            if (out2 != null && out2.indexOf("playlist") >= 0) out = out2;
                        }
                    } else if ("playlist".equals(fn)) {
                        out = get("https://music.163.com/api/playlist/detail?id=" + Uri.encode(arg));
                    } else if ("songurl".equals(fn)) {
                        out = songApiUrl(arg);
                    } else if ("playable".equals(fn)) {
                        out = playableIds(arg);
                    }
                } catch (Exception ignored) {
                }
                jsCall("window.__neResp&&window.__neResp(" + jsQuote(rid) + "," + jsQuote(out) + ")");
            }
        }).start();
    }

    /** 探测 outer 外链：免费曲会 302 到 CDN 音频，返回最终直链；受限曲返回空 */
    private String outerProbe(String sid, String ck, String ua) {
        HttpURLConnection c = null;
        try {
            String u = "https://music.163.com/song/media/outer/url?id=" + Uri.encode(sid) + ".mp3";
            c = (HttpURLConnection) new URL(u).openConnection();
            c.setConnectTimeout(6000);
            c.setReadTimeout(8000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", ua);
            c.setRequestProperty("Referer", "https://music.163.com/");
            if (ck != null && !ck.isEmpty()) c.setRequestProperty("Cookie", ck);
            int code = c.getResponseCode();
            String finalUrl = c.getURL() == null ? "" : c.getURL().toString();
            String ctype = c.getContentType();
            long len = -1;
            try { len = c.getContentLengthLong(); } catch (Exception ignored) {}
            boolean audioType = ctype != null && ctype.toLowerCase().startsWith("audio");
            if (code == 200 && !finalUrl.isEmpty() && finalUrl.indexOf("music.163.com") < 0 && (audioType || len > 40000)) {
                return finalUrl;
            }
            return "";
        } catch (Exception e) {
            return "";
        } finally {
            try { if (c != null) c.disconnect(); } catch (Exception ignored) {}
        }
    }

    /** 批量判定哪些歌能拿到直链：返回 {"play":[能播],"checked":[已判定],"unknown":[没测到]} */
    private String playableIds(String arg) {
        String raw = arg == null ? "" : arg.trim();
        if (raw.isEmpty()) return "{\"play\":[],\"checked\":[],\"unknown\":[]}";
        java.util.LinkedHashSet<String> want = new java.util.LinkedHashSet<>();
        for (String one : raw.split(",")) {
            String id = one.trim();
            if (id.isEmpty() || !id.matches("\\d+")) continue;
            want.add(id);
            if (want.size() >= 100) break;
        }
        if (want.isEmpty()) return "{\"play\":[],\"checked\":[],\"unknown\":[]}";
        StringBuilder ids = new StringBuilder("[");
        for (String id : want) {
            if (ids.length() > 1) ids.append(",");
            ids.append(id);
        }
        ids.append("]");
        String ck = sp.getString("neCookie", "");
        final String ua = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36";
        final java.util.LinkedHashSet<String> playSet = new java.util.LinkedHashSet<>();
        final java.util.LinkedHashSet<String> checkedSet = new java.util.LinkedHashSet<>();
        final java.util.LinkedHashSet<String> needProbe = new java.util.LinkedHashSet<>();
        String[] urls = new String[]{
                "https://music.163.com/api/song/enhance/player/url?ids=" + Uri.encode(ids.toString()) + "&br=128000",
                "https://music.163.com/api/song/enhance/player/url/v1?ids=" + Uri.encode(ids.toString()) + "&level=standard&encodeType=mp3"
        };
        boolean gotAny = false;
        for (String u : urls) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(15000);
                c.setRequestProperty("User-Agent", ua);
                c.setRequestProperty("Referer", "https://music.163.com/");
                if (ck != null && !ck.isEmpty()) c.setRequestProperty("Cookie", ck);
                if (c.getResponseCode() >= 400) continue;
                java.io.InputStream in = c.getInputStream();
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0 && bo.size() < 1048576) bo.write(buf, 0, n);
                in.close();
                org.json.JSONObject o = new org.json.JSONObject(new String(bo.toByteArray(), "UTF-8"));
                org.json.JSONArray d = o.optJSONArray("data");
                if (d != null) {
                    for (int i = 0; i < d.length(); i++) {
                        org.json.JSONObject it = d.optJSONObject(i);
                        if (it == null) continue;
                        String sid = String.valueOf(it.optLong("id", 0));
                        if (sid.isEmpty() || "0".equals(sid)) continue;
                        checkedSet.add(sid);
                        String link = it.optString("url", "");
                        if (link != null && !link.isEmpty() && !"null".equals(link)) playSet.add(sid);
                        else needProbe.add(sid);
                    }
                    gotAny = true;
                }
                if (gotAny) break;
            } catch (Exception ignored) {
            }
        }
        if (!gotAny) return "{\"play\":[],\"checked\":[],\"unknown\":[],\"code\":-1}";
        // enhance 没给直链的，再并发用外链探测一遍（免费曲会 302 到音频）
        if (!needProbe.isEmpty()) {
            final String ckF = ck;
            int threads = Math.min(3, Math.max(1, needProbe.size()));
            java.util.concurrent.ExecutorService ex = java.util.concurrent.Executors.newFixedThreadPool(threads);
            java.util.List<String> order = new java.util.ArrayList<>(needProbe);
            java.util.List<java.util.concurrent.Future<String>> fs = new java.util.ArrayList<>();
            for (final String pid : order) {
                fs.add(ex.submit(new java.util.concurrent.Callable<String>() {
                    @Override public String call() {
                        String u = outerProbe(pid, ckF, ua);
                        return (u == null || u.isEmpty()) ? "" : pid;
                    }
                }));
            }
            long deadline = System.currentTimeMillis() + 22000L;
            for (int i = 0; i < fs.size(); i++) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                try {
                    String got = fs.get(i).get(left, java.util.concurrent.TimeUnit.MILLISECONDS);
                    if (got != null && !got.isEmpty()) playSet.add(got);
                } catch (Exception ignored) {
                }
            }
            try { ex.shutdownNow(); } catch (Exception ignored) {}
        }
        org.json.JSONArray play = new org.json.JSONArray();
        for (String id : want) if (playSet.contains(id)) play.put(id);
        org.json.JSONArray checked = new org.json.JSONArray();
        for (String id : want) if (checkedSet.contains(id)) checked.put(id);
        org.json.JSONArray unknown = new org.json.JSONArray();
        for (String id : want) if (!checkedSet.contains(id)) unknown.put(id);
        try {
            org.json.JSONObject res = new org.json.JSONObject();
            res.put("play", play);
            res.put("checked", checked);
            res.put("unknown", unknown);
            res.put("code", 200);
            return res.toString();
        } catch (Exception e) {
            return "{\"play\":[],\"checked\":[],\"unknown\":[]}";
        }
    }

    /** 取一首歌的播放直链：拿得到就返回 url（公开/免费曲），拿不到 url 为空表示版权或会员限制 */
    private String songApiUrl(String id) {
        String sid = id == null ? "" : id.trim();
        if (sid.isEmpty()) return "{\"code\":-2,\"url\":\"\"}";
        String ck = sp.getString("neCookie", "");
        String ua = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36";
        String[] urls = new String[]{
                "https://music.163.com/api/song/enhance/player/url?ids=%5B" + Uri.encode(sid) + "%5D&br=128000",
                "https://music.163.com/api/song/enhance/player/url/v1?ids=%5B" + Uri.encode(sid) + "%5D&level=standard&encodeType=mp3"
        };
        for (String u : urls) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(12000);
                c.setRequestProperty("User-Agent", ua);
                c.setRequestProperty("Referer", "https://music.163.com/");
                if (ck != null && !ck.isEmpty()) c.setRequestProperty("Cookie", ck);
                int code = c.getResponseCode();
                if (code >= 400) continue;
                java.io.InputStream in = c.getInputStream();
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0 && bo.size() < 262144) bo.write(buf, 0, n);
                in.close();
                String body = new String(bo.toByteArray(), "UTF-8");
                org.json.JSONObject o = new org.json.JSONObject(body);
                org.json.JSONObject res = new org.json.JSONObject();
                res.put("code", o.optInt("code", 0));
                String link = "";
                boolean trial = false;
                org.json.JSONArray d = o.optJSONArray("data");
                if (d != null && d.length() > 0) {
                    org.json.JSONObject it = d.optJSONObject(0);
                    if (it != null) {
                        link = it.optString("url", "");
                        if ("null".equals(link)) link = "";
                        trial = it.opt("freeTrialInfo") != null && !(it.opt("freeTrialInfo") instanceof org.json.JSONObject);
                        res.put("fee", it.optInt("fee", 0));
                        res.put("br", it.optInt("br", 0));
                    }
                }
                res.put("url", link == null ? "" : link);
                res.put("trial", trial);
                if (!(link == null ? "" : link).isEmpty()) return res.toString();
                // enhance 没给直链时，用外链探测兜底：网易云上标记免费的曲子会 302 到 CDN 音频
                String probe = outerProbe(sid, ck, ua);
                if (!probe.isEmpty()) {
                    res.put("url", probe);
                    res.put("probe", 1);
                    return res.toString();
                }
                return res.toString();
            } catch (Exception ignored) {
            }
        }
        return "{\"code\":-1,\"url\":\"\"}";
    }

    /** 网易云通道：每 2.5 秒问一次网页"要不要二维码"，要就取 key，再轮询登录状态 */
    private void startNeteasePump() {
        if (nePumpStarted) return;
        nePumpStarted = true;
        neHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                try { tickNetease(); } catch (Exception ignored) { }
                neHandler.postDelayed(this, 3000);
            }
        }, 2500);
    }

    private void jsCall(final String js) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (web == null) return;
                try { web.evaluateJavascript(js, null); } catch (Exception ignored) { }
            }
        });
    }

    private static String jsQuote(String raw) {
        if (raw == null) raw = "";
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.append("\"").toString();
    }

    private static String pickUnikey(String json) {
        if (json == null) return "";
        int i = json.indexOf("\"unikey\"");
        if (i < 0) return "";
        int c = json.indexOf(':', i);
        if (c < 0) return "";
        int q1 = json.indexOf('"', c);
        if (q1 < 0) return "";
        int q2 = json.indexOf('"', q1 + 1);
        if (q2 < 0) return "";
        return json.substring(q1 + 1, q2);
    }

    private void pollNeRequest() {
        if (web == null) return;
        try {
            web.evaluateJavascript("JSON.stringify([window.__neReqId||0, window.__neReqArg||''] )",
                new ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        try {
                            String raw = value;
                            Object first = new org.json.JSONTokener(value).nextValue();
                            if (first instanceof String) raw = (String) first;
                            org.json.JSONArray arr = new org.json.JSONArray(raw);
                            int rid = arr.optInt(0);
                            String argJson = arr.optString(1, "");
                            if (rid <= 0 || rid == lastNeReqId || argJson.length() < 5) return;
                            lastNeReqId = rid;
                            org.json.JSONObject o = new org.json.JSONObject(argJson);
                            handleNeReq(o.optString("rid"), o.optString("fn"), o.optString("arg"));
                        } catch (Exception ignored) {
                        }
                    }
                });
        } catch (Exception ignored) {
        }
    }

    private void tickNetease() {
        if (web == null) return;
        try {
            web.evaluateJavascript("(window.__musicState||'')", new ValueCallback<String>() {
                @Override
                public void onReceiveValue(String value) {
                    try {
                        Object o = new org.json.JSONTokener(value).nextValue();
                        if (o instanceof String) musicState = (String) o;
                    } catch (Exception ignored) {
                    }
                }
            });
        } catch (Exception ignored) {
        }
        try {
            pollNeRequest();
        } catch (Exception ignored) {
        }
        // 扫码过程中兜底：只要 cookie 里已经有 MUSIC_U，就直接问「我是谁」，拿到昵称头像即算登录成功
        try {
            neTick++;
            boolean idleLogged = sp.getBoolean("neLogged", false) && (neKey == null || neKey.isEmpty());
            boolean needProbe = (neKey != null && !neKey.isEmpty() && neTick % 3 == 0)
                    || (idleLogged && neTick % 2 == 0)
                    || (neWantAccount && neTick % 2 == 0);
            if (needProbe) {
                String ck = sp.getString("neCookie", "");
                if (ck != null && ck.contains("MUSIC_U")) {
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            String a = psAccountJson();
                            if (!a.isEmpty()) jsCall("window.__neLoginState&&window.__neLoginState(" + jsQuote(a) + ")");
                        }
                    }).start();
                }
            }
        } catch (Exception ignored) {
        }
        try {
            web.evaluateJavascript("((window.__neQrWanted?1:0)+(window.__neNeedAccount?2:0))", new ValueCallback<String>() {
                @Override
                public void onReceiveValue(String value) {
                    int flag = 0;
                    try { flag = Integer.parseInt(String.valueOf(value).replaceAll("[^0-9]", "")); } catch (Exception ignored) {}
                    boolean want = (flag & 1) != 0;
                    neWantAccount = (flag & 2) != 0;
                    neWant = want;
                    if (!want) { neKey = ""; return; }
                    if (neKey == null || neKey.isEmpty()) {
                        try {
                            web.evaluateJavascript("(window.__neKey||'')", new ValueCallback<String>() {
                                @Override
                                public void onReceiveValue(String v) {
                                    try {
                                        Object o = new org.json.JSONTokener(v).nextValue();
                                        String k = o instanceof String ? (String) o : "";
                                        if (k != null && !k.isEmpty()) neKey = k;
                                    } catch (Exception ignored) {
                                    }
                                }
                            });
                        } catch (Exception ignored) {
                        }
                    }
                    if (neKey == null || neKey.isEmpty()) {
                        new Thread(new Runnable() {
                            @Override
                            public void run() {
                                String r = post("https://music.163.com/api/login/qrcode/unikey", "type=1");
                                String k = pickUnikey(r);
                                if (k.isEmpty()) {
                                    jsCall("window.__neQrFail&&window.__neQrFail()");
                                    return;
                                }
                                neKey = k;
                                jsCall("window.__neQrReady&&window.__neQrReady(" + jsQuote(k) + ")");
                            }
                        }).start();
                    } else {
                        final String k2 = neKey;
                        new Thread(new Runnable() {
                            @Override
                            public void run() {
                                String r = post("https://music.163.com/api/login/qrcode/client/login?key="
                                        + Uri.encode(k2) + "&type=1", "");
                                if (r != null && r.contains("803")) {
                                    mergeCookie(cookieFromBody(r));
                                    try { sp.edit().putBoolean("neLogged", true).apply(); } catch (Exception ignored) {}
                                    try {
                                        android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
                                        String ck = cm.getCookie("https://music.163.com");
                                        if (ck != null && !ck.isEmpty()) sp.edit().putString("neCookie", ck).apply();
                                    } catch (Exception ignored) {
                                    }
                                }
                                mergeCookie(cookieFromBody(r));
                                jsCall("window.__neRaw&&window.__neRaw(" + jsQuote(r == null ? "" : r) + ")");
                                String out = r != null && r.contains("803") ? psAccountJson() : "";
                                jsCall("window.__neLoginState&&window.__neLoginState("
                                        + jsQuote(out.isEmpty() ? r : out) + ")");
                            }
                        }).start();
                    }
                }
            });
        } catch (Exception ignored) {
        }
    }

    /** 第一次启动就问一句：允许后台不被限制（这是长期保活的关键一环） */
    private void askIgnoreBattery() {
        try {
            if (Build.VERSION.SDK_INT < 23) return;
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null || pm.isIgnoringBatteryOptimizations(getPackageName())) return;
            if (sp.getBoolean("askedBattery", false)) return;
            sp.edit().putBoolean("askedBattery", true).apply();
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception ignored) {
        }
    }

    /** 引导用户把本应用从电池优化里放出来（华为/荣耀尤其关键） */
    private void openBatterySettings() {
        boolean already = false;
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
                already = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
            }
        } catch (Exception ignored) {
        }
        // 还没允许：先弹系统的「允许后台运行」对话框
        if (!already) {
            try {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
                Toast.makeText(this, "在这页点「允许」，后台才不会被系统清掉", Toast.LENGTH_LONG).show();
                return;
            } catch (Exception ignored) {
            }
        }
        // 已经允许过（或系统不给弹窗）：直接去华为/荣耀的启动管理页，方便允许自启动
        String[] huaweiPages = new String[]{
                "com.huawei.systemmanager/.startupmgr.ui.StartupNormalAppListActivity",
                "com.huawei.systemmanager/.appcontrol.activity.StartupAppControlActivity",
                "com.hihonor.systemmanager/.startupmgr.ui.StartupNormalAppListActivity"
        };
        for (String page : huaweiPages) {
            try {
                Intent i = new Intent();
                i.setComponent(android.content.ComponentName.unflattenFromString(page));
                startActivity(i);
                Toast.makeText(this, "在这里把「回忆录」设为允许自启动 / 允许后台活动", Toast.LENGTH_LONG).show();
                return;
            } catch (Exception ignored) {
            }
        }
        try {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            Toast.makeText(this, "找到「回忆录」，设为「不允许优化」", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "请到「设置 → 应用 → 回忆录 → 耗电管理」里允许后台运行", Toast.LENGTH_LONG).show();
        }
    }

    /** 先取线上版本号，再带着版本号加载，保证网站一更新 App 就跟着新 */
    private void loadLatest() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String v = fetchVersion();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (web == null) return;
                        if (v.isEmpty()) {
                            // 版本号没取到（弱网）也要绕过旧缓存，否则会停在老页面
                            web.loadUrl(SITE + "index.html?t=" + System.currentTimeMillis());
                        } else {
                            String last = sp.getString("lastVersion", "");
                            if (!v.equals(last)) {
                                // 只让 HTML 换新（URL 里带版本号即可），不要整库清缓存：
                                // 一清缓存，几 MB 的手写体和图片每次更新都要重下，页面就特别慢
                                sp.edit().putString("lastVersion", v).apply();
                            }
                            web.loadUrl(SITE + "index.html?v=" + v);
                        }
                        startStuckWatch();
                        maybeUpdateApk(false);
                    }
                });
            }
        }).start();
    }

    private int fetchedApkCode = 0;

    private String fetchVersion() {
        HttpURLConnection c = null;
        try {
            URL u = new URL(SITE + "version.json?t=" + System.currentTimeMillis());
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(7000);
            c.setReadTimeout(7000);
            c.setRequestProperty("Cache-Control", "no-cache");
            if (c.getResponseCode() != 200) return "";
            InputStream in = c.getInputStream();
            BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            String json = sb.toString();
            Matcher m = Pattern.compile("\"v\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
            Matcher mc = Pattern.compile("\"apkCode\"\\s*:\\s*(\\d+)").matcher(json);
            if (mc.find()) {
                try { fetchedApkCode = Integer.parseInt(mc.group(1)); } catch (Exception ignored) {}
            }
            return m.find() ? m.group(1) : "";
        } catch (Exception e) {
            return "";
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static final String SP_APK_DL_CODE = "apk_dl_code";
    private static final String SP_APK_DONE_CODE = "apk_done_code";
    private static final String SP_APK_DL_ID = "apk_dl_id";

    private boolean apkFileReady(long id) {
        try {
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            return dm != null && dm.getUriForDownloadedFile(id) != null;
        } catch (Exception e) {
            return false;
        }
    }

    /** 从下载地址里解析 ?code= 版本号；没有就返回 0（手动下载等场景） */
    private int parseApkCode(String url) {
        try {
            if (url == null) return 0;
            int q = url.indexOf('?');
            if (q < 0) return 0;
            for (String kv : url.substring(q + 1).split("&")) {
                int eq = kv.indexOf('=');
                if (eq > 0 && kv.substring(0, eq).equals("code")) {
                    return Integer.parseInt(kv.substring(eq + 1));
                }
            }
        } catch (Exception ignored) {}
        return 0;
    }

    /** 系统下载器里是否已有该版本正在下载/暂停的任务（跨进程、重启后也能识别） */
    private boolean hasActiveApkDownload(int code) {
        try {
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) return false;
            android.database.Cursor c = dm.query(new DownloadManager.Query());
            if (c == null) return false;
            try {
                int ui = c.getColumnIndex(DownloadManager.COLUMN_URI);
                int si = c.getColumnIndex(DownloadManager.COLUMN_STATUS);
                String key = "code=" + code;
                while (c.moveToNext()) {
                    String u = ui >= 0 ? c.getString(ui) : null;
                    int st = si >= 0 ? c.getInt(si) : -1;
                    if (u != null && u.contains(key)
                            && (st == DownloadManager.STATUS_PENDING
                                || st == DownloadManager.STATUS_RUNNING
                                || st == DownloadManager.STATUS_PAUSED)) {
                        return true;
                    }
                }
            } finally {
                c.close();
            }
        } catch (Exception ignored) {}
        return false;
    }

    /** 服务端 apkCode 比本机大就下载并拉起安装。
     *  manual=true 为用户主动检查：已下载好直接安装、失败可重试；
     *  自动模式同一版本只下载一次、不反复弹窗，避免一直更新/不停安装。 */
    private void maybeUpdateApk(boolean manual) {
        try {
            int mine = getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
            if (fetchedApkCode <= mine) {
                sp.edit().remove(SP_APK_DL_CODE).remove(SP_APK_DONE_CODE).remove(SP_APK_DL_ID).apply();
                return;
            }
            int dlCode = sp.getInt(SP_APK_DL_CODE, 0);
            int doneCode = sp.getInt(SP_APK_DONE_CODE, 0);
            long savedId = sp.getLong(SP_APK_DL_ID, -1L);

            // 已下载完成：手动检查直接唤起安装；自动模式不反复弹
            if (doneCode == fetchedApkCode && savedId > 0) {
                if (manual) {
                    if (apkFileReady(savedId)) {
                        installDownloadedApk(savedId);
                    } else {
                        sp.edit().remove(SP_APK_DONE_CODE).remove(SP_APK_DL_CODE).remove(SP_APK_DL_ID).apply();
                    }
                }
                return;
            }
            // 同一版本已发起过下载：自动模式不重复下载；手动模式若系统里仍在下载也不重复
            if (apkDownloadId > 0) return;
            if (dlCode == fetchedApkCode) {
                if (!manual) return;
                if (hasActiveApkDownload(fetchedApkCode)) return;
            }

            Toast.makeText(this, "发现新版本，正在后台下载安装包…", Toast.LENGTH_SHORT).show();
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) return;
            String apkUrl = SITE + "apk/glass-corridor-latest.apk?code=" + fetchedApkCode;
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(apkUrl));
            req.setTitle("回忆录 新版本");
            req.setDescription("下载完成后点「安装」即可");
            req.setMimeType("application/vnd.android.package-archive");
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE);
            try {
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "glass-corridor-update.apk");
            } catch (Exception ignored) {}
            long id = dm.enqueue(req);
            apkDownloadId = id;
            sp.edit().putInt(SP_APK_DL_CODE, fetchedApkCode).putLong(SP_APK_DL_ID, id).apply();
            registerApkReceiver();
        } catch (Exception ignored) {
        }
    }

    private void registerApkReceiver() {
        if (apkReceiver != null) return;
        apkReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                try {
                    long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L);
                    long savedId = sp.getLong(SP_APK_DL_ID, -1L);
                    if (id != apkDownloadId && id != savedId) return;
                    apkDownloadId = -1L;
                    DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
                    int status = -1;
                    if (dm != null) {
                        android.database.Cursor c = dm.query(new DownloadManager.Query().setFilterById(id));
                        if (c != null) {
                            try {
                                if (c.moveToFirst()) {
                                    status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                                }
                            } finally {
                                c.close();
                            }
                        }
                    }
                    if (status == DownloadManager.STATUS_SUCCESSFUL) {
                        int code = sp.getInt(SP_APK_DL_CODE, fetchedApkCode);
                        sp.edit().putInt(SP_APK_DONE_CODE, code).putLong(SP_APK_DL_ID, id).apply();
                        installDownloadedApk(id);
                    } else {
                        sp.edit().remove(SP_APK_DL_ID).apply();
                        Toast.makeText(MainActivity.this, "安装包下载失败，可在检查更新里重试", Toast.LENGTH_LONG).show();
                    }
                } catch (Exception ignored) {
                }
            }
        };
        IntentFilter f = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(apkReceiver, f, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(apkReceiver, f);
        }
    }

    private long pendingApkId = -1L;

    private void installDownloadedApk(long id) {
        pendingApkId = id;
        try {
            if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
                Toast.makeText(this, "请在接下来的页面里允许「安装未知应用」", Toast.LENGTH_LONG).show();
                Intent s1 = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                s1.setData(Uri.parse("package:" + getPackageName()));
                startActivity(s1);
                return;
            }
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            Uri uri = dm.getUriForDownloadedFile(id);
            if (uri == null) return;
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "安装包已下载到「下载」文件夹，点开手动安装", Toast.LENGTH_LONG).show();
        }
    }

    /** 页面启动页如果一直不消失，兜底帮你跳过它 */
    private void startStuckWatch() {
        web.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (web == null) return;
                web.evaluateJavascript(
                        "(function(){var s=document.getElementById('bootSplash');"
                                + "if(!s)return 'none';"
                                + "if(s.style.display==='none'||s.classList.contains('hide'))return 'ok';"
                                + "s.classList.add('hide');s.style.display='none';return 'stuck';})()",
                        new ValueCallback<String>() {
                            @Override
                            public void onReceiveValue(String value) {
                                if (value != null && value.contains("stuck")) {
                                    String tip = "启动页卡住了，已帮你跳过";
                                    if (!jsErrors.isEmpty()) {
                                        String e = jsErrors.get(jsErrors.size() - 1);
                                        if (e.length() > 70) e = e.substring(0, 70) + "…";
                                        tip = tip + "：" + e;
                                    }
                                    Toast.makeText(MainActivity.this, tip, Toast.LENGTH_LONG).show();
                                }
                            }
                        });
            }
        }, 15000);
    }

    private void showOfflinePage(String desc) {
        String safe = desc == null ? "" : desc.replace("<", "&lt;");
        String html = "<!doctype html><meta name=viewport content='width=device-width,initial-scale=1'>"
                + "<body style='margin:0;height:100vh;display:flex;align-items:center;justify-content:center;"
                + "background:#f4f8fc;color:#33506a;font:15px/1.8 -apple-system,sans-serif'>"
                + "<div style='padding:28px;text-align:center;max-width:420px'>"
                + "<div style='font-size:34px'>📶</div><b>网络没连上</b>"
                + "<p style='font-size:13px;color:#7c8fa3'>" + safe + "</p>"
                + "<button onclick=\"location.href='" + SITE + "index.html?v=" + System.currentTimeMillis()
                + "'\" style='padding:11px 20px;border-radius:18px;border:1px solid #9ec3e0;"
                + "background:#dcecf9;font-size:14px'>重新加载</button></div></body>";
        try {
            web.loadDataWithBaseURL(SITE, html, "text/html", "UTF-8", null);
        } catch (Exception ignored) {
        }
    }

    private void checkWebViewEngine() {
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                PackageInfo pi = WebView.getCurrentWebViewPackage();
                if (pi == null) {
                    Toast.makeText(this, "这台手机没有 Android WebView 内核，网页可能打不开", Toast.LENGTH_LONG).show();
                }
            } catch (Exception ignored) {
            }
        }
    }

    /** 网易云音乐扫码登录：网页受跨域限制，这里由 App 直接请求 */
    /** 网易云歌曲：壳先把音频下到本地缓存，网页再用 file:// 播放（跨站外链在 WebView 里没 cookie 放不出来） */
    public class MusicBridge {
        private final java.util.HashMap<String, String> ready = new java.util.HashMap<>();
        private final java.util.HashSet<String> busy = new java.util.HashSet<>();

        @JavascriptInterface
        public String startCache(final String id) {
            if (id == null || id.isEmpty()) return "0";
            if (ready.containsKey(id) || busy.contains(id)) return "1";
            busy.add(id);
            new Thread(new Runnable() {
                @Override
                public void run() {
                    String url = "https://music.163.com/song/media/outer/url?id=" + Uri.encode(id) + ".mp3";
                    try {
                        java.io.File f = new java.io.File(getCacheDir(), "ne_" + id + ".mp3");
                        if (f.exists() && f.length() > 20000) {
                            ready.put(id, "file://" + f.getAbsolutePath());
                            return;
                        }
                        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                        c.setConnectTimeout(8000);
                        c.setReadTimeout(20000);
                        c.setInstanceFollowRedirects(true);
                        c.setRequestProperty("User-Agent",
                                "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
                        c.setRequestProperty("Referer", "https://music.163.com/");
                        String ck = sp.getString("neCookie", "");
                        if (ck != null && !ck.isEmpty()) c.setRequestProperty("Cookie", ck);
                        int code = c.getResponseCode();
                        if (code >= 400) { ready.put(id, "FAIL"); return; }
                        InputStream in = c.getInputStream();
                        java.io.FileOutputStream out = new java.io.FileOutputStream(f);
                        byte[] buf = new byte[16384];
                        int n, total = 0;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            total += n;
                            if (total > 20 * 1024 * 1024) break;
                        }
                        out.flush();
                        out.close();
                        in.close();
                        c.disconnect();
                        if (f.length() > 20000) ready.put(id, "file://" + f.getAbsolutePath());
                        else { f.delete(); ready.put(id, "FAIL"); }
                    } catch (Exception e) {
                        ready.put(id, "FAIL");
                    } finally {
                        busy.remove(id);
                    }
                }
            }).start();
            return "1";
        }

        private android.media.MediaPlayer mp;
        private volatile String mState = "idle";

        /** 用系统播放器出声：网页 audio 加载本地文件在 https 页面里会被挡，直接交给原生播放器最稳 */
        @JavascriptInterface
        public String play(final String src) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (mp != null) {
                            try { mp.stop(); } catch (Exception ignored) {}
                            try { mp.release(); } catch (Exception ignored) {}
                            mp = null;
                        }
                        mp = new android.media.MediaPlayer();
                        mp.setAudioAttributes(new android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build());
                        String path = (src != null && src.startsWith("file://")) ? src.substring(7) : src;
                        mp.setDataSource(path);
                        mp.setOnPreparedListener(new android.media.MediaPlayer.OnPreparedListener() {
                            @Override public void onPrepared(android.media.MediaPlayer p) {
                                try { p.start(); mState = "playing"; } catch (Exception e) { mState = "error"; }
                            }
                        });
                        mp.setOnCompletionListener(new android.media.MediaPlayer.OnCompletionListener() {
                            @Override public void onCompletion(android.media.MediaPlayer p) { mState = "finished"; }
                        });
                        mp.setOnErrorListener(new android.media.MediaPlayer.OnErrorListener() {
                            @Override public boolean onError(android.media.MediaPlayer p, int w, int e) { mState = "error"; return true; }
                        });
                        mState = "loading";
                        mp.prepareAsync();
                    } catch (Exception e) {
                        mState = "error";
                    }
                }
            });
            return "1";
        }

        @JavascriptInterface
        public String pause() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try { if (mp != null && mp.isPlaying()) { mp.pause(); mState = "paused"; } } catch (Exception ignored) {}
                }
            });
            return "1";
        }

        @JavascriptInterface
        public String resume() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try { if (mp != null) { mp.start(); mState = "playing"; } } catch (Exception ignored) {}
                }
            });
            return "1";
        }

        @JavascriptInterface
        public String stopPlayer() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try { if (mp != null) { mp.stop(); mp.release(); mp = null; } mState = "idle"; } catch (Exception ignored) {}
                }
            });
            return "1";
        }

        @JavascriptInterface
        public String state() { return mState; }

        @JavascriptInterface
        public String pos() {
            try { return mp == null ? "0" : String.valueOf(mp.getCurrentPosition()); } catch (Exception e) { return "0"; }
        }

        @JavascriptInterface
        public String dur() {
            try { return mp == null ? "0" : String.valueOf(mp.getDuration()); } catch (Exception e) { return "0"; }
        }

        @JavascriptInterface
        public String path(String id) {
            if (id == null) return "";
            String v = ready.get(id);
            return v == null ? "" : v;
        }
    }

    public class NeteaseBridge {
        @JavascriptInterface
        public String unikey() {
            return post("https://music.163.com/api/login/qrcode/unikey", "type=1");
        }

        @JavascriptInterface
        public String check(String key) {
            if (key == null || key.isEmpty()) return "{}";
            return post("https://music.163.com/api/login/qrcode/client/login?key="
                    + Uri.encode(key) + "&type=1", "");
        }

        @JavascriptInterface
        public String login() {
            try {
                final Intent it = new Intent(MainActivity.this, NeteaseLoginActivity.class);
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        try {
                            startActivity(it);
                            Toast.makeText(MainActivity.this, "正在打开网易云登录页…", Toast.LENGTH_SHORT).show();
                        } catch (Exception e) {
                            Toast.makeText(MainActivity.this, "打不开登录页：" + e, Toast.LENGTH_LONG).show();
                        }
                    }
                });
                return "1";
            } catch (Exception e) {
                return "0";
            }
        }

        /** 让网易云自己的播放页出声（官方播放器，版权/会员由它处理） */
        @JavascriptInterface
        public String openSong(final String id) {
            try {
                final Intent it = new Intent(MainActivity.this, NeteaseLoginActivity.class);
                it.putExtra("url", "https://music.163.com/#/song?id=" + Uri.encode(id == null ? "" : id));
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        try { startActivity(it); } catch (Exception ignored) {}
                    }
                });
                return "1";
            } catch (Exception e) {
                return "0";
            }
        }

        /** 通用：在 App 内打开任意音乐网站（酷狗 / QQ音乐等），账号和播放都由它自己处理 */
        @JavascriptInterface
        public String openWeb(final String url) {
            try {
                if (url == null || !url.startsWith("http")) return "0";
                final Intent it = new Intent(MainActivity.this, NeteaseLoginActivity.class);
                it.putExtra("url", url);
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        try { startActivity(it); } catch (Exception ignored) {}
                    }
                });
                return "1";
            } catch (Exception e) {
                return "0";
            }
        }

        /** 手动检查 App 更新：立刻去线上看版本，需要更新就直接下载并弹安装 */
        @JavascriptInterface
        public String checkUpdate() {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    String v = fetchVersion();
                    int mine = 0;
                    try { mine = getPackageManager().getPackageInfo(getPackageName(), 0).versionCode; } catch (Exception ignored) {}
                    final String info = "{\"mine\":" + mine + ",\"server\":" + fetchedApkCode + ",\"v\":\"" + (v == null ? "" : v) + "\"}";
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            try { jsCall("window.__updateInfo&&window.__updateInfo(" + jsQuote(info) + ")"); } catch (Exception ignored) {}
                            maybeUpdateApk(true);
                        }
                    });
                }
            }).start();
            return "1";
        }

        @JavascriptInterface
        public String appCode() {
            try {
                return String.valueOf(getPackageManager().getPackageInfo(getPackageName(), 0).versionCode);
            } catch (Exception e) {
                return "0";
            }
        }

        @JavascriptInterface
        public String logged() {
            return sp.getBoolean("neLogged", false) ? "1" : "0";
        }

        @JavascriptInterface
        public String account() {
            String a = psAccountJson();
            return a.isEmpty() ? post("https://music.163.com/api/nuser/account/get", "") : a;
        }
    }

    private int neTick = 0;
    private boolean neWantAccount = false;

    /** 把 "a=1; b=2" 合并进已存的 neCookie */
    private void mergeCookie(String add) {
        if (add == null || add.trim().isEmpty()) return;
        try {
            java.util.LinkedHashMap<String, String> map = new java.util.LinkedHashMap<String, String>();
            String old = sp.getString("neCookie", "");
            if (old != null && !old.isEmpty()) {
                for (String part : old.split(";")) {
                    int i = part.indexOf('=');
                    if (i > 0) map.put(part.substring(0, i).trim(), part.substring(i + 1).trim());
                }
            }
            for (String part : add.split(";")) {
                int i = part.indexOf('=');
                if (i > 0) map.put(part.substring(0, i).trim(), part.substring(i + 1).trim());
            }
            StringBuilder sb = new StringBuilder();
            for (java.util.Map.Entry<String, String> e : map.entrySet()) {
                if (sb.length() > 0) sb.append("; ");
                sb.append(e.getKey()).append('=').append(e.getValue());
            }
            sp.edit().putString("neCookie", sb.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** 网易云扫码 803 时会把登录 cookie 直接放在响应体的 cookie 字段里 */
    private String cookieFromBody(String body) {
        try {
            if (body == null || body.indexOf('{') < 0) return "";
            org.json.JSONObject o = new org.json.JSONObject(body);
            String ck = o.optString("cookie", "");
            return ck == null ? "" : ck;
        } catch (Exception e) {
            return "";
        }
    }

    /** 用已保存的 cookie 问一次「我是谁」：拿到昵称头像才说明真登录上了 */
    private String psAccountJson() {
        try {
            String ck0 = sp.getString("neCookie", "");
            if (ck0 == null || !ck0.contains("MUSIC_U")) return "";
            String r = post("https://music.163.com/api/nuser/account/get", "");
            if (r == null || r.length() < 10) return "";
            org.json.JSONObject o = new org.json.JSONObject(r);
            org.json.JSONObject prof = o.optJSONObject("profile");
            if (prof == null) return "";
            String nick = prof.optString("nickname", "");
            if (nick == null || nick.isEmpty()) return "";
            org.json.JSONObject out = new org.json.JSONObject();
            out.put("code", 803);
            out.put("nickname", nick);
            out.put("avatar", prof.optString("avatarUrl", ""));
            out.put("userId", prof.optString("userId", ""));
            try { sp.edit().putBoolean("neLogged", true).apply(); } catch (Exception ignored) {}
            return out.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 从已存 cookie 里取 __csrf，网易云搜索/歌单接口需要它 */
    private String csrfToken() {
        try {
            String ck = sp.getString("neCookie", "");
            if (ck == null) return "";
            for (String part : ck.split(";")) {
                String q = part.trim();
                if (q.startsWith("__csrf=")) return q.substring(7).trim();
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    /** 把响应里的 Set-Cookie 合并进 neCookie（name=value，按名去重） */
    private void collectCookies(HttpURLConnection c) {
        try {
            java.util.Map<String, java.util.List<String>> hs = c.getHeaderFields();
            if (hs == null) return;
            java.util.List<String> sets = null;
            for (java.util.Map.Entry<String, java.util.List<String>> e : hs.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase("Set-Cookie")) sets = e.getValue();
            }
            if (sets == null || sets.isEmpty()) return;
            java.util.LinkedHashMap<String, String> map = new java.util.LinkedHashMap<String, String>();
            String old = sp.getString("neCookie", "");
            if (old != null && old.length() > 0) {
                for (String part : old.split(";")) {
                    String q = part.trim();
                    int i = q.indexOf('=');
                    if (i > 0) map.put(q.substring(0, i), q.substring(i + 1));
                }
            }
            for (String line : sets) {
                if (line == null) continue;
                String first = line.split(";")[0].trim();
                int i = first.indexOf('=');
                if (i > 0) map.put(first.substring(0, i), first.substring(i + 1));
            }
            StringBuilder sb = new StringBuilder();
            for (java.util.Map.Entry<String, String> en : map.entrySet()) {
                if (sb.length() > 0) sb.append("; ");
                sb.append(en.getKey()).append('=').append(en.getValue());
            }
            sp.edit().putString("neCookie", sb.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    private String post(String url, String body) {
        HttpURLConnection c = null;
        try {
            URL u = new URL(url);
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
            c.setRequestProperty("Referer", "https://music.163.com/");
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            String ck = sp.getString("neCookie", "");
            if (ck != null && !ck.isEmpty()) c.setRequestProperty("Cookie", ck);
            if (body != null && !body.isEmpty()) {
                OutputStream os = c.getOutputStream();
                os.write(body.getBytes("UTF-8"));
                os.flush();
                os.close();
            }
            int code = c.getResponseCode();
            collectCookies(c);   // 登录成功后网易云靠 Set-Cookie 下发 MUSIC_U，必须自己存下来
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) return "{}";
            BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            return sb.toString();
        } catch (Exception e) {
            return "{}";
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 网页把 Blob 交给 App 存到手机「下载」文件夹（WebView 里 a.download 是没反应的） */
    public class SaveBridge {
        @JavascriptInterface
        public String save(String name, String mime, String b64) {
            String fileName = safeName(name);
            String type = (mime == null || mime.isEmpty()) ? "application/octet-stream" : mime;
            try {
                byte[] data = Base64.decode(b64, Base64.DEFAULT);
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
                    cv.put(MediaStore.MediaColumns.MIME_TYPE, type);
                    cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                    Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) return "err:insert";
                    OutputStream os = getContentResolver().openOutputStream(uri);
                    if (os == null) return "err:stream";
                    os.write(data);
                    os.flush();
                    os.close();
                    return "ok:" + fileName;
                }
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, fileName);
                FileOutputStream fo = new FileOutputStream(f);
                fo.write(data);
                fo.flush();
                fo.close();
                return "ok:" + f.getAbsolutePath();
            } catch (Exception e) {
                return "err:" + e.getMessage();
            }
        }

        @JavascriptInterface
        public void toast(String text) {
            try { Toast.makeText(MainActivity.this, text, Toast.LENGTH_SHORT).show(); } catch (Exception ignored) {}
        }

        /** 网页点「安装到桌面 / 下载安装包」时，交给系统下载器存到「下载」 */
        @JavascriptInterface
        public boolean downloadApk(String url) {
            try {
                DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
                if (dm == null) return false;
                int code = parseApkCode(url);
                if (code > 0) {
                    int doneCode = sp.getInt(SP_APK_DONE_CODE, 0);
                    long savedId = sp.getLong(SP_APK_DL_ID, -1L);
                    // 已下载完成：直接唤起安装，不重复下载
                    if (doneCode == code && savedId > 0 && apkFileReady(savedId)) {
                        installDownloadedApk(savedId);
                        return true;
                    }
                    // 本进程或系统下载器里已经在下同一版本：不重复入队
                    if (apkDownloadId > 0 || hasActiveApkDownload(code)) {
                        Toast.makeText(MainActivity.this, "安装包已在下载中，可在通知栏查看进度", Toast.LENGTH_SHORT).show();
                        return true;
                    }
                }
                DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
                req.setTitle("回忆录 安装包");
                req.setMimeType("application/vnd.android.package-archive");
                req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                try {
                    req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "glass-corridor.apk");
                } catch (Exception ignored) {}
                long id = dm.enqueue(req);
                if (code > 0) {
                    apkDownloadId = id;
                    sp.edit().putInt(SP_APK_DL_CODE, code).putLong(SP_APK_DL_ID, id).apply();
                    registerApkReceiver();
                }
                Toast.makeText(MainActivity.this, "正在下载安装包，完成后在通知栏点一下即可安装", Toast.LENGTH_LONG).show();
                return true;
            } catch (Exception e) {
                return false;
            }
        }
    }

    private static String safeName(String name) {
        String n = (name == null || name.trim().isEmpty()) ? "glass-corridor-file" : name.trim();
        n = n.replace("/", "_").replace("\\", "_").replace(":", "_");
        if (n.length() > 90) n = n.substring(n.length() - 90);
        return n;
    }


    /** 桌面外观：换图标和名字（四套预置），只影响桌面显示，不影响 App 里的数据 */
    public class SkinBridge {
        private final String[] keys = { "glass", "cards", "diary", "quiet" };
        private final String[] comps = { ".SkinGlass", ".SkinCards", ".SkinDiary", ".SkinQuiet" };

        private int indexOf(String key) {
            for (int i = 0; i < keys.length; i++) {
                if (keys[i].equalsIgnoreCase(String.valueOf(key).trim())) return i;
            }
            return -1;
        }

        @JavascriptInterface
        public String current() {
            return sp.getString("skin", "glass");
        }

        /** 用自己选的图 + 自己起的名字，在桌面生成一个能进 App 的图标 */
        @JavascriptInterface
        public String customIcon(String dataUrl, String label) {
            try {
                if (Build.VERSION.SDK_INT < 26) return "too-old";
                String b64 = dataUrl == null ? "" : dataUrl;
                int comma = b64.indexOf(",");
                if (comma >= 0) b64 = b64.substring(comma + 1);
                if (b64.isEmpty()) return "no-image";
                byte[] raw = Base64.decode(b64, Base64.DEFAULT);
                Bitmap src = BitmapFactory.decodeByteArray(raw, 0, raw.length);
                if (src == null) return "bad-image";
                int side = Math.min(src.getWidth(), src.getHeight());
                Bitmap square = Bitmap.createBitmap(src, (src.getWidth() - side) / 2, (src.getHeight() - side) / 2, side, side);
                Bitmap big = Bitmap.createScaledBitmap(square, 432, 432, true);
                ShortcutManager sm = (ShortcutManager) getSystemService(SHORTCUT_SERVICE);
                if (sm == null) return "no-service";
                String name = (label == null || label.trim().isEmpty()) ? "回忆录" : label.trim();
                if (name.length() > 10) name = name.substring(0, 10);
                Intent target = new Intent(MainActivity.this, MainActivity.class);
                target.setAction(Intent.ACTION_MAIN);
                target.addCategory(Intent.CATEGORY_LAUNCHER);
                ShortcutInfo info = new ShortcutInfo.Builder(MainActivity.this, "glass_custom")
                        .setShortLabel(name)
                        .setLongLabel(name)
                        .setIcon(Icon.createWithBitmap(big))
                        .setIntent(target)
                        .build();
                boolean pinned = false;
                try {
                    for (ShortcutInfo s : sm.getPinnedShortcuts()) {
                        if ("glass_custom".equals(s.getId())) { pinned = true; break; }
                    }
                } catch (Exception ignored) { }
                sp.edit().putString("customIconName", name).apply();
                if (pinned) {
                    sm.updateShortcuts(java.util.Collections.singletonList(info));
                    return "updated";
                }
                if (!sm.isRequestPinShortcutSupported()) return "unsupported";
                sm.requestPinShortcut(info, null);
                return "pinned";
            } catch (Exception e) {
                return "error";
            }
        }

        @JavascriptInterface
        public String customName() {
            return sp.getString("customIconName", "");
        }

        @JavascriptInterface
        public String apply(String key) {
            final int idx = indexOf(key);
            if (idx < 0) return "bad-key";
            try {
                final PackageManager pm = getPackageManager();
                // 先启用目标，再关掉其它：中途出意外也不会让桌面图标彻底消失
                pm.setComponentEnabledSetting(
                        new ComponentName(MainActivity.this, getPackageName() + comps[idx]),
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        PackageManager.DONT_KILL_APP);
                for (int i = 0; i < comps.length; i++) {
                    if (i == idx) continue;
                    try {
                        pm.setComponentEnabledSetting(
                                new ComponentName(MainActivity.this, getPackageName() + comps[i]),
                                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                                PackageManager.DONT_KILL_APP);
                    } catch (Exception ignored) { }
                }
                sp.edit().putString("skin", keys[idx]).apply();
                return "ok";
            } catch (Exception e) {
                return "error";
            }
        }
    }
    /** 网页里的 new Notification(...) 与 ServiceWorker.showNotification 转到系统通知栏 */
    public class NotifyBridge {
        @JavascriptInterface
        public void notify(String title, String body) {
            showNotification(title, body);
        }

        /** 带会话 id 的通知：点一下直接进这个聊天 */
        @JavascriptInterface
        public void notifyChat(String title, String body, String chatId) {
            showNotification(title, body, chatId);
        }

        /** 来电：固定编号，接听/挂断后可以撤掉，不会在通知栏堆一串 */
        /** 麦克风：网页上能直接看状态、直接弹系统授权框 */
        @JavascriptInterface
        public String micStatus() {
            return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED ? "granted" : "denied";
        }

        @JavascriptInterface
        public void askMic() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        Toast.makeText(MainActivity.this, "麦克风已经允许了", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                }
            });
        }

        @JavascriptInterface
        public void notifyCall(String title, String body, String chatId) {
            showNotificationFixed(title, body, chatId, 9901);
        }

        @JavascriptInterface
        public void cancelCall() {
            try { nm.cancel(9901); } catch (Exception ignored) { }
        }

        /** 网页排队了一条「X 毫秒后要发」的消息：到点用精确闹钟把进程叫醒补算，别等 5 分钟自愈闹钟 */
        @JavascriptInterface
        public void scheduleWake(long atMs) {
            try {
                long now = System.currentTimeMillis();
                long at = Math.max(now + 8000L, atMs);
                android.app.AlarmManager am = (android.app.AlarmManager) getSystemService(ALARM_SERVICE);
                if (am == null) return;
                Intent i = new Intent(MainActivity.this, AliveReceiver.class).setAction("com.glasscorridor.app.ALIVE");
                int f = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 23) f |= PendingIntent.FLAG_IMMUTABLE;
                PendingIntent pi = PendingIntent.getBroadcast(MainActivity.this, 7702, i, f);
                if (Build.VERSION.SDK_INT >= 23
                        && (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms())) {
                    am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi);
                } else if (Build.VERSION.SDK_INT >= 23) {
                    am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi);
                } else {
                    am.set(android.app.AlarmManager.RTC_WAKEUP, at, pi);
                }
            } catch (Exception ignored) { }
        }

        @JavascriptInterface
        public void toast(String text) {
            try {
                Toast.makeText(MainActivity.this, text, Toast.LENGTH_SHORT).show();
            } catch (Exception ignored) {
            }
        }

        /** 网页可以主动要求开/关后台保活 */
        @JavascriptInterface
        public void neReset() {
            neKey = "";
        }

        @JavascriptInterface
        public void keepAlive(boolean on) {
            if (on) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        startKeepAlive();
                    }
                });
            }
        }

        /** 打开系统的电池优化白名单申请 */
        @JavascriptInterface
        public void batteryWhitelist() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    openBatterySettings();
                }
            });
        }

        /** 告诉网页：这是 App，通知和保活都由系统层面负责 */
        @JavascriptInterface
        public String mode() {
            return "app";
        }
    }

    private static final String NOTIFY_BRIDGE_JS =
            "(function(){"
            + "try{window.__glassApp='1';}catch(e){}"
            + "if(window.__anBridgeReady){return;}window.__anBridgeReady=1;"
            + "var A=window.AndroidNotify;if(!A){return;}"
            + "function push(t,o){try{A.notify(String(t==null?'回忆录':t),String((o&&o.body)||''));}catch(e){}}"
            + "function FakeNotice(t,o){this.title=t;this.body=(o&&o.body)||'';push(t,o);}"
            + "FakeNotice.permission='granted';"
            + "FakeNotice.maxActions=0;"
            + "FakeNotice.requestPermission=function(cb){if(typeof cb==='function'){cb('granted');}return Promise.resolve('granted');};"
            + "FakeNotice.prototype.close=function(){};"
            + "FakeNotice.prototype.addEventListener=function(){};"
            + "try{window.Notification=FakeNotice;}catch(e){}"
            + "try{Object.defineProperty(window.Notification,'permission',{get:function(){return 'granted';}});}catch(e){}"
            + "try{var P=ServiceWorkerRegistration.prototype;if(P&&P.showNotification){P.showNotification=function(t,o){push(t,o);return Promise.resolve();};}}catch(e){}"
            + "})();";

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "消息提醒", NotificationManager.IMPORTANCE_HIGH);
            try { nm.deleteNotificationChannel("glass_messages"); } catch (Exception ignoredOld) {}
            ch.setDescription("联系人发来消息时的提醒");
            ch.enableVibration(true);
            ch.setShowBadge(true);
            nm.createNotificationChannel(ch);
        }
    }

    private void askNotifyPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_MIC || pendingWebPermission == null) return;
        final android.webkit.PermissionRequest req = pendingWebPermission;
        pendingWebPermission = null;
        boolean ok = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        try {
            if (ok) {
                req.grant(req.getResources());
            } else {
                req.deny();
                Toast.makeText(this, "没给麦克风权限，语音用不了；去系统设置里打开「麦克风」就行", Toast.LENGTH_LONG).show();
            }
        } catch (Exception ignored) { }
    }

    /** 通知带过来的 chatId → 让网页直接进这个聊天 */
    private void openChatFromIntent(Intent intent) {
        try {
            if (intent == null) return;
            final String chatId = intent.getStringExtra("glass_chat");
            if (chatId == null || chatId.isEmpty()) return;
            intent.removeExtra("glass_chat");
            final WebView w = web;
            if (w == null) return;
            w.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        w.evaluateJavascript("(function(){try{if(window.__glassOpenChatFromNotice)window.__glassOpenChatFromNotice('" + chatId.replace("'", "") + "');}catch(e){}})();", null);
                    } catch (Exception ignored) { }
                }
            }, 900);
        } catch (Exception ignored) { }
    }

    private void showNotification(String title, String body) {
        showNotification(title, body, "");
    }

    private void showNotificationFixed(String title, String body, String chatId, int id) {
        showNotificationTo(title, body, chatId, id);
    }

    private void showNotification(String title, String body, String chatId) {
        showNotificationTo(title, body, chatId, (int) (System.currentTimeMillis() % 100000));
    }

    /** chatId 非空时，点通知会直接跳进那个聊天 */
    private void showNotificationTo(String title, String body, String chatId, int notifyId) {
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            if (chatId != null && chatId.length() > 0) i.putExtra("glass_chat", chatId);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(this, 0, i, flags);

            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                b = new Notification.Builder(this, CHANNEL_ID);
            } else {
                b = new Notification.Builder(this);
            }
            b.setSmallIcon(R.drawable.ic_stat_cat)
                    .setContentTitle(title == null || title.isEmpty() ? "回忆录" : title)
                    .setContentText(body == null ? "" : body)
                    .setAutoCancel(true)
                    .setWhen(System.currentTimeMillis())
                    .setContentIntent(pi);
            if (Build.VERSION.SDK_INT >= 16) {
                b.setStyle(new Notification.BigTextStyle().bigText(body == null ? "" : body));
            }
            if (Build.VERSION.SDK_INT >= 21) {
                b.setVisibility(Notification.VISIBILITY_PUBLIC);
            }
            if (Build.VERSION.SDK_INT >= 21) {
                b.setPriority(Notification.PRIORITY_HIGH);
                b.setDefaults(Notification.DEFAULT_ALL);
            }
            nm.notify(notifyId, b.build());
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE) {
            if (filePathCallback != null) {
                Uri[] results = null;
                if (resultCode == RESULT_OK && data != null) {
                    if (data.getClipData() != null) {
                        int count = data.getClipData().getItemCount();
                        results = new Uri[count];
                        for (int i = 0; i < count; i++) {
                            results[i] = data.getClipData().getItemAt(i).getUri();
                        }
                    } else if (data.getData() != null) {
                        results = new Uri[]{data.getData()};
                    }
                }
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (web != null && web.canGoBack()) {
                web.goBack();
                return true;
            }
            long now = System.currentTimeMillis();
            if (now - lastBackPress < 1800) {
                finish();
            } else {
                lastBackPress = now;
                Toast.makeText(this, "再按一次退出", Toast.LENGTH_SHORT).show();
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (web != null) web.saveState(outState);
    }

    private long lastApkCheckAt = 0L;

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        openChatFromIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 回到前台再确认一次有没有新版 App（网站一更新，壳也跟着更新）
        if (System.currentTimeMillis() - lastApkCheckAt > 10 * 60 * 1000L) {
            lastApkCheckAt = System.currentTimeMillis();
            new Thread(new Runnable() {
                @Override
                public void run() {
                    fetchVersion();
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() { maybeUpdateApk(false); }
                    });
                }
            }).start();
        }
        // 上次因为「安装未知应用」被拦下的安装包，现在允许了就接着装
        if (pendingApkId > 0 && Build.VERSION.SDK_INT >= 26 && getPackageManager().canRequestPackageInstalls()) {
            long id = pendingApkId;
            pendingApkId = -1L;
            installDownloadedApk(id);
        }
        try { openChatFromIntent(getIntent()); } catch (Exception ignored) { }
        if (web != null) {
            web.onResume();
            try {
                web.evaluateJavascript("(function(){window.__appForeground=true;})();", null);
                web.evaluateJavascript(
                        "(function(){try{if(window.__glassTick)window.__glassTick();}catch(e){}})();", null);
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 刻意不调 web.onPause()：一暂停，网页里的定时器全冻住，
        // 表现就是"切回 App 才收到通知"。保活服务会兜住电量。
        // 但要显式告诉网页"已经到后台了"：WebView 没暂停，document.hidden 一直是 false，
        // 网页会以为用户还在看聊天，于是跳过系统通知。
        if (web != null) {
            try { web.evaluateJavascript("(function(){window.__appForeground=false;})();", null); } catch (Exception ignored) { }
        }
    }

    @Override
    protected void onDestroy() {
        try {
            if (apkReceiver != null) unregisterReceiver(apkReceiver);
            apkReceiver = null;
        } catch (Exception ignored) {
        }
        if (web != null) {
            web.setVisibility(View.GONE);
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
