package com.glasscorridor.app;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * App 内的网易云登录页：直接用系统 WebView 打开网易云官方登录页，
 * 用户在里面扫码或账号密码登录，成功后壳从 CookieManager 直接取 MUSIC_U。
 * 这样绕开「自绘二维码被风控返回 8821」的死路。
 */
public class NeteaseLoginActivity extends Activity {

    private WebView wv;
    private Handler h = new Handler();
    private boolean done = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        CookieManager.getInstance().setAcceptCookie(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#eef5fb"));

        TextView bar = new TextView(this);
        bar.setText("  返回        网易云登录（登录完自动回到回忆录）");
        bar.setTextColor(Color.parseColor("#2a3a48"));
        bar.setTextSize(13);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(18, 26, 18, 26);
        bar.setBackgroundColor(Color.parseColor("#dceaf7"));
        bar.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        wv = new WebView(this);
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportMultipleWindows(false);
        s.setUserAgentString(s.getUserAgentString().replace("; wv", ""));
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true);
        wv.setWebViewClient(new WebViewClient());
        wv.setWebChromeClient(new WebChromeClient());
        root.addView(wv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        FrameLayout wrap = new FrameLayout(this);
        wrap.addView(root, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(wrap);

        String url = "";
        try { url = getIntent().getStringExtra("url"); } catch (Exception ignored) {}
        boolean loginMode = !(url != null && url.startsWith("http")) || url.indexOf("/login") >= 0;
        wv.loadUrl(loginMode ? "https://music.163.com/#/login" : url);
        if (!loginMode) bar.setText("  返回        官方页面（点播放即可听，左上「返回」回回忆录）");
        // 只有登录页才自动收 Cookie 并自动关闭；打开歌曲/酷狗等页面时绝不能被自动关掉
        if (loginMode) h.postDelayed(poll, 700);
    }

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (done) return;
            try {
                String ck = CookieManager.getInstance().getCookie("https://music.163.com");
                if (ck != null && ck.contains("MUSIC_U=")) {
                    done = true;
                    SharedPreferences sp = getSharedPreferences("glass_app", MODE_PRIVATE);
                    sp.edit().putString("neCookie", ck).putBoolean("neLogged", true).apply();
                    Toast.makeText(NeteaseLoginActivity.this, "网易云登录成功，正在同步账号…", Toast.LENGTH_LONG).show();
                    h.postDelayed(new Runnable() {
                        @Override public void run() { finish(); }
                    }, 600);
                    return;
                }
            } catch (Exception ignored) {
            }
            h.postDelayed(this, 700);
        }
    };

    @Override
    protected void onDestroy() {
        done = true;
        h.removeCallbacksAndMessages(null);
        try {
            if (wv != null) {
                wv.loadUrl("about:blank");
                wv.destroy();
            }
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }
}
