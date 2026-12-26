package com.glasscorridor.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * 玻璃长廊 · 后台保活服务
 *
 * 就是截图里那种：通知栏留两张卡——
 *   1) 媒体卡「玻璃长廊 / 正在后台运行 · 点击返回应用」带暂停按钮
 *   2) 常驻卡「玻璃长廊 正在后台运行 / 点击返回应用」
 *
 * 做法：前台服务(mediaPlayback) + MediaSession + 0 音量的静音音轨循环 + 唤醒锁。
 * 系统认为你在放音乐，就不会随手把进程清掉，网页里的定时发消息才能一直在。
 */
public class KeepAliveService extends Service {

    /** 每 15 分钟排一次自愈闹钟：服务被系统清掉时把它拉回来 */
    public static void scheduleNextWake(android.content.Context ctx) {
        try {
            android.app.AlarmManager am = (android.app.AlarmManager) ctx.getSystemService(android.content.Context.ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(ctx, AliveReceiver.class).setAction("com.glasscorridor.app.ALIVE");
            int f = android.app.PendingIntent.FLAG_UPDATE_CURRENT;
            if (android.os.Build.VERSION.SDK_INT >= 23) f |= android.app.PendingIntent.FLAG_IMMUTABLE;
            android.app.PendingIntent pi = android.app.PendingIntent.getBroadcast(ctx, 7701, i, f);
            long at = System.currentTimeMillis() + 5 * 60 * 1000L;
            if (android.os.Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi);
            else am.set(android.app.AlarmManager.RTC_WAKEUP, at, pi);
        } catch (Exception ignored) {
        }
    }

    public static final String CH_RUN = "glass_running";
    public static final int ID_RUN = 8801;
    public static final int ID_MEDIA = 8802;

    private MediaSession session;
    private AudioTrack track;
    private Thread audioThread;
    private volatile boolean playing = true;
    private PowerManager.WakeLock wake;
    private NotificationManager nm;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private String curName = "";
    private String curArtist = "";
    private boolean curPlaying = false;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        createChannels();
        try { nm.cancel(ID_MEDIA); } catch (Exception ignored) { }
        startMediaSession();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean fgOk = false;
        try {
            startForeground(ID_RUN, buildRunningNotification());
            scheduleNextWake(this);
            fgOk = true;
        } catch (Exception ignored) {
        }
        if (!fgOk && Build.VERSION.SDK_INT >= 26) {
            // 前台服务没起来就别硬撑，否则系统会判「前台服务启动超时」直接崩
            stopSelf();
            return START_NOT_STICKY;
        }
        boolean isToggle = intent != null && "toggle".equals(intent.getAction());
        if (isToggle) {
            playing = !playing;
            if (playing) {
                startSilentAudio();
            } else {
                stopSilentAudio();
            }
        } else {
            playing = true;
            startSilentAudio();
        }
        acquireWake();
        startAudioWatchdog();
        updatePlaybackState();
        if (intent != null && "cmd".equals(intent.getAction())) {
            String cmd = intent.getStringExtra("cmd");
            if (cmd != null && !cmd.isEmpty()) {
                android.widget.Toast.makeText(this, "", android.widget.Toast.LENGTH_SHORT);
                MainActivity.callWeb("(function(){try{if(window.__glassMusicCmd)window.__glassMusicCmd('"
                        + cmd + "');}catch(e){}})();");
            }
        }
        startSync();
        return START_STICKY;
    }

    /** 每 3 秒把网页里的歌名/播放状态同步到通知栏（酷狗那种系统播放卡） */
    private void startSync() {
        if (syncing) return;
        syncing = true;
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                try { syncFromWeb(); } catch (Exception ignored) { }
                // 每 10 秒推一次网页补算：Activity 在前台/后台都管用，和 WebView 自己的心跳互为兜底
                beat++;
                if (beat % 4 == 1) {
                    try { MainActivity.pumpTick(); } catch (Exception ignored) { }
                }
                ui.postDelayed(this, 3000);
            }
        }, 1500);
    }

    private boolean syncing = false;
    private int beat = 0;

    private void syncFromWeb() {
        String raw = MainActivity.musicState;
        String name = "";
        String artist = "";
        boolean isPlaying = false;
        if (raw != null && raw.length() > 2) {
            try {
                org.json.JSONObject o = new org.json.JSONObject(raw);
                name = o.optString("name", "");
                artist = o.optString("artist", "");
                isPlaying = o.optBoolean("playing", false);
            } catch (Exception ignored) {
            }
        }
        boolean changed = !name.equals(curName) || !artist.equals(curArtist) || isPlaying != curPlaying;
        curName = name;
        curArtist = artist;
        curPlaying = isPlaying;
        try {
            // 只有真在放歌才占媒体会话；静音保活期间让位，别的音乐音量不受影响
            if (session != null) session.setActive(name != null && !name.isEmpty());
        } catch (Exception ignored) {
        }
        if (changed) updatePlaybackState();
    }

    private void createChannels() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel run = new NotificationChannel(
                CH_RUN, "后台运行", NotificationManager.IMPORTANCE_LOW);
        run.setDescription("告诉你回忆录还在后台帮你盯着消息");
        run.setShowBadge(false);
        run.setSound(null, null);
        nm.createNotificationChannel(run);
    }

    private int smallIcon() {
        return R.drawable.ic_stat_cat;
    }

    private PendingIntent openApp() {
        Intent i = new Intent(this, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int f = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) f |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(this, 0, i, f);
    }

    /** 常驻卡：玻璃长廊 正在后台运行 · 点击返回应用 */
    private Notification buildRunningNotification() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CH_RUN);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(smallIcon())
                .setContentTitle("回忆录 · 后台保活系统")
                .setContentText("点击返回应用")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(openApp());
        if (Build.VERSION.SDK_INT >= 21) {
            b.setVisibility(Notification.VISIBILITY_PUBLIC);
            b.setPriority(Notification.PRIORITY_LOW);
        }
        return b.build();
    }

    /** 媒体卡：带暂停/继续按钮，和截图里的 Media playback 那一张一样 */
    private Notification buildMediaNotification() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CH_RUN);
        } else {
            b = new Notification.Builder(this);
        }
        // 没在真正放歌就不顶着歌名，避免让人以为是"孤勇者"在后台跑
        boolean hasSong = curPlaying && curName != null && !curName.isEmpty();
        b.setSmallIcon(smallIcon())
                .setContentTitle(hasSong ? curName : "回忆录 · 后台保活系统")
                .setContentText(hasSong
                        ? (curArtist == null || curArtist.isEmpty() ? "正在播放" : curArtist)
                        : (hasSong ? "" : "点击返回应用"))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(openApp());

        if (Build.VERSION.SDK_INT >= 21 && session != null) {
            int f = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) f |= PendingIntent.FLAG_IMMUTABLE;
            boolean showPlaying = hasSong ? curPlaying : playing;

            Intent prevI = new Intent(this, KeepAliveService.class).setAction("cmd");
            prevI.putExtra("cmd", "prev");
            Intent tglI = new Intent(this, KeepAliveService.class).setAction("cmd");
            tglI.putExtra("cmd", "toggle");
            Intent nextI = new Intent(this, KeepAliveService.class).setAction("cmd");
            nextI.putExtra("cmd", "next");

            Notification.Action prevA = new Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_media_previous),
                    "上一首", PendingIntent.getService(this, 13, prevI, f)).build();
            Notification.Action tglA = new Notification.Action.Builder(
                    Icon.createWithResource(this, showPlaying
                            ? android.R.drawable.ic_media_pause
                            : android.R.drawable.ic_media_play),
                    showPlaying ? "暂停" : "播放",
                    PendingIntent.getService(this, 11, tglI, f)).build();
            Notification.Action nextA = new Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_media_next),
                    "下一首", PendingIntent.getService(this, 14, nextI, f)).build();

            if (hasSong) {
                b.addAction(prevA).addAction(tglA).addAction(nextA);
                b.setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2));
            } else {
                b.addAction(tglA);
                b.setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0));
            }
            b.setVisibility(Notification.VISIBILITY_PUBLIC);
            b.setPriority(Notification.PRIORITY_LOW);
        }
        return b.build();
    }

    private void startMediaSession() {
        if (Build.VERSION.SDK_INT < 21) return;
        try {
            session = new MediaSession(this, "GlassCorridor");
            session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                    | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
            session.setCallback(new MediaSession.Callback() {
                @Override
                public void onPlay() {
                    playing = true;
                    startSilentAudio();
                    if (curName != null && !curName.isEmpty()) {
                        MainActivity.callWeb("(function(){try{window.__glassMusicCmd&&window.__glassMusicCmd('play');}catch(e){}})();");
                    } else {
                        updatePlaybackState();
                    }
                }

                @Override
                public void onPause() {
                    playing = false;
                    if (curName != null && !curName.isEmpty()) {
                        MainActivity.callWeb("(function(){try{window.__glassMusicCmd&&window.__glassMusicCmd('pause');}catch(e){}})();");
                    } else {
                        stopSilentAudio();
                        updatePlaybackState();
                    }
                }

                @Override
                public void onSkipToNext() {
                    MainActivity.callWeb("(function(){try{window.__glassMusicCmd&&window.__glassMusicCmd('next');}catch(e){}})();");
                }

                @Override
                public void onSkipToPrevious() {
                    MainActivity.callWeb("(function(){try{window.__glassMusicCmd&&window.__glassMusicCmd('prev');}catch(e){}})();");
                }
            });
            session.setActive(false);
            updatePlaybackState();
        } catch (Exception ignored) {
        }
    }

    private void updatePlaybackState() {
        try {
            if (session == null || Build.VERSION.SDK_INT < 21) return;
            PlaybackState.Builder sb = new PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                            | PlaybackState.ACTION_PLAY_PAUSE
                            | PlaybackState.ACTION_SKIP_TO_NEXT
                            | PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                    .setState(curName != null && !curName.isEmpty()
                                    ? (curPlaying ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED)
                                    : PlaybackState.STATE_NONE,
                            PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f);
            session.setPlaybackState(sb.build());
        } catch (Exception ignored) {
        }
        // 只留一条：ID_RUN 就是前台服务真正持有的那条（系统认它才不会杀进程）
        // ID_MEDIA 那张仿播放器的卡已经去掉，这里顺手把旧版本留下的清掉
        try {
            nm.notify(ID_RUN, buildRunningNotification());
        } catch (Exception ignored) {
        }
        try {
            nm.cancel(ID_MEDIA);
        } catch (Exception ignored) {
        }
    }

    /** 0 音量的静音音轨：让系统认定有媒体在播，媒体卡才会常驻 */
    private void startSilentAudio() {
        if (track != null) return;
        try {
            int sr = 8000;
            int min = AudioTrack.getMinBufferSize(sr,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int buf = Math.max(min > 0 ? min : 4096, 4096);
            AudioTrack t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            // USAGE_UNKNOWN：系统知道有音频在走，但不当成“音乐播放”去抢焦点
                            .setUsage(AudioAttributes.USAGE_UNKNOWN)
                            .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sr)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(buf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            t.setVolume(0f);
            t.play();
            track = t;
            final int n = buf;
            audioThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] zeros = new byte[n];
                    while (track != null && playing) {
                        try {
                            track.write(zeros, 0, zeros.length);
                        } catch (Exception e) {
                            break;
                        }
                    }
                }
            });
            audioThread.start();
        } catch (Exception ignored) {
            track = null;
        }
    }

    private boolean audioWatchdog = false;

    /** 静音音轨被系统掐掉就重建，保证一直“像在后台放歌” */
    private void startAudioWatchdog() {
        if (audioWatchdog) return;
        audioWatchdog = true;
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    if (playing) {
                        boolean alive = false;
                        AudioTrack t = track;
                        if (t != null) {
                            try { alive = t.getPlayState() == AudioTrack.PLAYSTATE_PLAYING; } catch (Exception ignored) { }
                        }
                        if (!alive) {
                            stopSilentAudio();
                            startSilentAudio();
                        }
                    }
                } catch (Exception ignored) {
                }
                ui.postDelayed(this, 30000);
            }
        }, 30000);
    }

    private void stopSilentAudio() {
        try {
            AudioTrack t = track;
            track = null;
            if (t != null) {
                try {
                    t.pause();
                    t.flush();
                } catch (Exception ignored) {
                }
                t.release();
            }
        } catch (Exception ignored) {
        }
    }

    private void acquireWake() {
        try {
            if (wake != null) return;
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "glass:keepalive");
            wake.setReferenceCounted(false);
            wake.acquire();
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 划掉最近任务也不退出，继续当后台服务：立刻排下一次自愈闹钟，再试着把自己拉回来
        super.onTaskRemoved(rootIntent);
        try { scheduleNextWake(this); } catch (Exception ignored) { }
        try {
            Intent i = new Intent(this, KeepAliveService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Exception ignored) { }
    }

    @Override
    public void onDestroy() {
        try {
            stopSilentAudio();
            if (session != null) {
                session.setActive(false);
                session.release();
                session = null;
            }
            if (wake != null && wake.isHeld()) wake.release();
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }
}
