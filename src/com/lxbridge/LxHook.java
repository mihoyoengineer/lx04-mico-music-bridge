package com.lxbridge;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.widget.Toast;

import com.whl.quickjs.wrapper.JSCallFunction;
import com.whl.quickjs.wrapper.QuickJSContext;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.Key;
import java.security.KeyFactory;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 基于 lx-music-mobile QuickJS 自定义源沙箱的小米触屏音箱音乐取链接管模块。
 * 参考 https://github.com/lyswhut/lx-music-mobile 的 userApi QuickJS 宿主契约实现。
 */
public final class LxHook {
    private static final String TAG = "LxBridge";
    private static final String BASE_DIR = "/system/app/MicoLauncher/lx";
    private static final String SO_PATH = "/system/app/MicoLauncher/lib/arm/libquickjs-android-wrapper.so";
    private static final String PRELOAD_PATH = BASE_DIR + "/preload.js";
    private static final String SOURCE_PATH = BASE_DIR + "/source_annie.js";
    private static final String STAR_DEFAULT = BASE_DIR + "/source_star.js";
    private static volatile String overrideScriptPath = null;
    private static volatile String qqSearchV4 = "116.128.171.220";
    private static volatile long qqSkipUntil = 0L;
    private static volatile String forceOnlySource = ""; // v8.8: 仅测试用（resolveTest 的 force 字段），限定只走指定音源通道；正常解析恒为空
    static {
        try { System.setProperty("java.net.preferIPv4Stack", "true"); } catch (Throwable ignored) {}
        Thread vt = new Thread(new Runnable() {
            @Override public void run() {
                while (true) {
                    try {
                        java.net.InetAddress[] ips = java.net.InetAddress.getAllByName("c.y.qq.com");
                        for (java.net.InetAddress a : ips) {
                            if (a instanceof java.net.Inet4Address) { qqSearchV4 = a.getHostAddress(); break; }
                        }
                    } catch (Throwable ignored) {}
                    try { Thread.sleep(1800000); } catch (InterruptedException ignored) {}
                }
            }
        });
        vt.setDaemon(true);
        vt.start();
    }
    private static String activeSourcePath() {
        if (overrideScriptPath != null && new java.io.File(overrideScriptPath).exists()) return overrideScriptPath;
        return new java.io.File(STAR_DEFAULT).exists() ? STAR_DEFAULT : SOURCE_PATH;
    }
    // v8.9.15: 缓存代际 + 上游指纹（标题/歌手/时长/来源）共同组成键；TTL 缩短到 10 分钟，
    // 超过 2 分钟先探测直链再播放，减少错误解析在重复点播中长时间“复读”。
    private static final String CACHE_GENERATION = "v8915";
    private static final long CACHE_TTL = 10L * 60L * 1000L;
    private static final long CACHE_TRUST_AGE = 2L * 60L * 1000L;
    private static final long RESOLVE_BUDGET_MS = 15000L; // 单次点播总预算，防止多音源顺序兜底无限拖长
    private static final long RESOLVE_TEST_BUDGET_MS = 20000L;
    private static final int URL_PROBE_TIMEOUT_MS = 4000;
    private static final long MIN_AUDIO_BYTES = 350L * 1024L; // 拦截 148KB 假音频等批量返回

    private static final Pattern AUDIO_ID_RE = Pattern.compile("[?&]audioId=([^&#]+)");

    private static final AtomicInteger playSeq = new AtomicInteger(0);
    private static final Set<String> bypassUrls = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private static final Set<String> resolvingKeys = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private static final Map<String, Meta> metaMap = Collections.synchronizedMap(new LinkedHashMap<String, Meta>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Meta> eldest) {
            return size() > 400;
        }
    });
    private static final Map<String, CacheItem> urlCache = Collections.synchronizedMap(new LinkedHashMap<String, CacheItem>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, CacheItem> eldest) {
            return size() > 150;
        }
    });
    private static final Map<String, FutureHolder> reqMap = new ConcurrentHashMap<String, FutureHolder>();

    private static Handler mainHandler;
    private static HandlerThread jsThread;
    private static Handler jsHandler;
    private static ExecutorService httpPool;
    private static ExecutorService workPool;
    private static ExecutorService cachePool;

    private static volatile int engineState = 0; // 0 未启动, 1 初始化中, 2 就绪, 3 上次失败可重试
    private static volatile long lastEngineFailAt = 0L;
    private static volatile boolean warmUpScheduled = false;
    private static volatile boolean apiReady = false;
    private static volatile QuickJSContext jsContext;
    private static String jsKey;
    private static final AtomicBoolean cacheSavePending = new AtomicBoolean(false);

    private LxHook() {}

    private static final class Meta {
        String audioId;
        String title;
        String artist;
        String cpId;
        String cpOrigin;
        String audioType;
        String duration;
        String vip;
        String unplayableCode;

        Meta copy() {
            Meta m = new Meta();
            m.audioId = audioId;
            m.title = title;
            m.artist = artist;
            m.cpId = cpId;
            m.cpOrigin = cpOrigin;
            m.audioType = audioType;
            m.duration = duration;
            m.vip = vip;
            m.unplayableCode = unplayableCode;
            return m;
        }
    }

    private static final class CacheItem {
        final String url;
        final long time;
        final String title;
        final String artist;
        final String via;
        final String songId;
        final String album;
        final String albumId;
        final String cover;
        CacheItem(String u) { this(u, System.currentTimeMillis(), "", "", "", "", "", "", ""); }
        CacheItem(String u, long t) { this(u, t, "", "", "", "", "", "", ""); }
        CacheItem(String u, String ti, String ar, String v, String sid, String al, String aid, String cv) { this(u, System.currentTimeMillis(), ti, ar, v, sid, al, aid, cv); }
        CacheItem(String u, long t, String ti, String ar, String v, String sid, String al, String aid, String cv) {
            url = u; time = t; title = ti == null ? "" : ti; artist = ar == null ? "" : ar; via = v == null ? "" : v;
            songId = sid == null ? "" : sid;
            album = al == null ? "" : al; albumId = aid == null ? "" : aid; cover = cv == null ? "" : cv;
        }
    }

    private static final class LyricRef {
        final String title;
        final String artist;
        final String via;
        final String songId;
        LyricRef(String t, String a, String v, String id) { title = t; artist = a; via = v; songId = id; }
    }

    // audioId -> 解析出的原唱信息；LrcCache 补丁会根据 audioId 向这里要同步 LRC 文本。
    private static final Map<String, LyricRef> lyricRefs = new ConcurrentHashMap<String, LyricRef>();
    private static final Map<String, String> lyricCache = new ConcurrentHashMap<String, String>();

    private static final class FutureHolder {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile String url;
        volatile String error;
    }

    public static void warmUp() {
        if (warmUpScheduled) return;
        synchronized (LxHook.class) {
            if (warmUpScheduled) return;
            warmUpScheduled = true;
        }
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Thread.sleep(800);
                    initIfNeeded();
                    startStatusThreadIfNeeded();
                } catch (Throwable ignored) {}
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private static ThreadFactory namedFactory(final String prefix) {
        return new ThreadFactory() {
            private final AtomicInteger seq = new AtomicInteger(0);
            @Override public Thread newThread(Runnable r) {
                Thread t = new Thread(r, prefix + "-" + seq.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        };
    }

    public static void initIfNeeded() {
        if (engineState == 2) return;
        synchronized (LxHook.class) {
            if (engineState == 2 || engineState == 1) return;
            long now = System.currentTimeMillis();
            if (engineState == 3 && now - lastEngineFailAt < 3000L) return;
            try {
                System.setProperty("java.net.preferIPv4Stack", "true");
                if (mainHandler == null) mainHandler = new Handler(Looper.getMainLooper());
                if (httpPool == null) {
                    ThreadPoolExecutor hp = new ThreadPoolExecutor(
                            12, 24, 30L, TimeUnit.SECONDS,
                            new LinkedBlockingQueue<Runnable>(64),
                            namedFactory("LxHttp"),
                            new ThreadPoolExecutor.AbortPolicy());
                    hp.allowCoreThreadTimeOut(true);
                    httpPool = hp;
                }
                // 两个解析槽 + 及时取消：避免连续切歌时旧任务把队列占满，也避免把音源并发推过其 INFLIGHT_MAX。
                if (workPool == null) workPool = Executors.newFixedThreadPool(2, namedFactory("LxWork"));
                if (cachePool == null) cachePool = Executors.newSingleThreadExecutor(namedFactory("LxCache"));
                if (jsThread == null) {
                    jsThread = new HandlerThread("LxQuickJS");
                    jsThread.start();
                    jsHandler = new Handler(jsThread.getLooper());
                }
                engineState = 1;
                boolean posted = jsHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        initJsEngineOnThread();
                    }
                });
                if (!posted) {
                    engineState = 3;
                    lastEngineFailAt = System.currentTimeMillis();
                }
                startTestWatcher();
                Log.i(TAG, "LxBridge init scheduled (state=" + engineState + ")");
            } catch (Throwable t) {
                engineState = 3;
                lastEngineFailAt = System.currentTimeMillis();
                Log.e(TAG, "initIfNeeded error", t);
            }
        }
    }

    /** 缓存 PlayingData 元数据（由 PlayingData.from(...) 中插入的调用触发）。 */
    public static void cacheMeta(Object pd) {
        if (pd == null) return;
        try {
            Meta m = metaFromObject(pd);
            if (m != null && m.audioId != null && m.title != null && m.title.length() > 0) {
                metaMap.put(m.audioId, m);
            }
        } catch (Throwable ignored) {}
    }

    private static Meta metaFromObject(Object obj) {
        try {
            Meta m = new Meta();
            m.audioId = strField(obj, "audioID");
            m.title = strField(obj, "title");
            m.artist = strField(obj, "artist");
            m.cpId = strField(obj, "cpID");
            m.cpOrigin = strField(obj, "cpOrigin");
            m.audioType = strField(obj, "audioType");
            m.duration = strField(obj, "duration");
            m.vip = strField(obj, "vip");
            m.unplayableCode = strField(obj, "unplayableCode");
            return m;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object getFieldVal(Object obj, String name) {
        if (obj == null) return null;
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                try {
                    return f.get(obj);
                } catch (Exception ex) {
                    return null;
                }
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    private static String strField(Object obj, String name) {
        Object v = getFieldVal(obj, name);
        return v == null ? null : String.valueOf(v);
    }

    /** 由 MusicAudioPlayer.play(String) 调用。返回 true 表示已接管本次播放。 */
    public static boolean onPlay(final Object player, final String url) {
        try {
            initIfNeeded();
            if (url == null) return false;
            if (bypassUrls.remove(url)) {
                Log.i(TAG, "Pass through our resolved url: " + shortUrl(url));
                return false;
            }
            if (!url.startsWith("http")) return false;
            if (!url.contains("xiaomi.com") && !url.contains("audioId=")) return false;

            String audioIdInUrl = null;
            Matcher m = AUDIO_ID_RE.matcher(url);
            if (m.find()) audioIdInUrl = m.group(1);
            final String fAudioId = audioIdInUrl;
            final String origUrl = url;
            final int seq = playSeq.incrementAndGet();
            sResolvedTitle = "";
            sResolvedArtist = "";
            sResolvedVia = "";
            sResolvedId = "";
            sResolvedAlbum = "";
            sResolvedAlbumId = "";
            sResolvedCover = "";

            // 立即暂停当前流，避免试听片段在元数据/音源解析期间播放
            try {
                Method pm = player.getClass().getMethod("pause");
                pm.invoke(player);
            } catch (Throwable ignored) {}

            workPool.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        Meta meta = null;
                        for (int i = 0; i < 20; i++) {
                            if (seq != playSeq.get()) {
                                Log.i(TAG, "Play cancelled before resolve #" + i);
                                return;
                            }
                            meta = findMetaForUrl(fAudioId, origUrl);
                            if (meta != null && meta.title != null && meta.title.trim().length() > 0) break;
                            try { Thread.sleep(250); } catch (InterruptedException ie) { break; }
                        }
                        if (seq != playSeq.get()) {
                            Log.i(TAG, "Stale resolve dropped before starting: seq=" + seq);
                            return;
                        }
                        if (meta == null || meta.title == null || meta.title.trim().length() == 0) {
                            Log.w(TAG, "No metadata after wait, fallback original: audioId=" + fAudioId);
                            mainHandler.post(new Runnable() {
                                @Override public void run() {
                                    if (seq == playSeq.get()) playOnPlayer(player, origUrl);
                                }
                            });
                            return;
                        }
                        if (meta.audioType != null && ("BOOKS".equalsIgnoreCase(meta.audioType) || "NEWS".equalsIgnoreCase(meta.audioType) || "STORY".equalsIgnoreCase(meta.audioType))) {
                            Log.i(TAG, "Skip non-MUSIC audioType=" + meta.audioType + " title=" + meta.title);
                            final Meta m2 = meta.copy();
                            mainHandler.post(new Runnable() {
                                @Override public void run() {
                                    if (seq == playSeq.get()) playOnPlayer(player, origUrl);
                                }
                            });
                            return;
                        }

                        final Meta targetMeta = meta.copy();
                        if ((targetMeta.cpOrigin == null || targetMeta.cpOrigin.length() == 0) && isNetEaseUrl(origUrl)) targetMeta.cpOrigin = "wangyiyun";
                        Log.i(TAG, "Intercept play: title=" + targetMeta.title + " artist=" + targetMeta.artist
                                + " cpId=" + targetMeta.cpId + " audioId=" + targetMeta.audioId);
                        String resolved = null;
                        String err = null;
                        try {
                            resolved = resolveWithCache(targetMeta, seq);
                        } catch (Throwable t) {
                            err = String.valueOf(t.getMessage());
                        }
                        final String resultUrl = resolved;
                        final String resultErr = err;
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    if (seq != playSeq.get()) {
                                        Log.i(TAG, "Stale resolve dropped (user switched song): " + targetMeta.title);
                                        return;
                                    }
                                    if (resultUrl != null && resultUrl.length() > 0) {
                                        Log.i(TAG, "Resolved full URL for " + targetMeta.title + ": " + shortUrl(resultUrl));
                                        playOnPlayer(player, resultUrl);
                                    } else {
                                        if (isTrialUrl(origUrl) || "2".equals(targetMeta.unplayableCode)) {
                                            Log.e(TAG, "Resolve failed, REFUSE trial fallback, keep paused. err=" + resultErr);
                                            toast("暂未找到该曲完整音源，请切下一首");
                                            updateStatus("resolve_failed_paused", targetMeta, "");
                                        } else {
                                            Log.e(TAG, "Resolve failed, fallback non-trial original. err=" + resultErr);
                                            toast("音源解析失败，暂用原音源播放");
                                            playOnPlayer(player, origUrl);
                                        }
                                    }
                                } catch (Throwable t) {
                                    Log.e(TAG, "Post-play error", t);
                                }
                            }
                        });
                    } catch (Throwable t) {
                        Log.e(TAG, "Async play resolve error", t);
                    }
                }
            });
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "onPlay error, fallback original", t);
            return false;
        }
    }

    private static Class<?> audioPlayerIf() throws ClassNotFoundException {
        return Class.forName("com.xiaomi.micolauncher.skills.music.controller.AudioPlayer");
    }

    private static Object findAudioPlayerObj(Object controller) {
        Class<?> c = controller.getClass();
        while (c != null) {
            try {
                for (Field f : c.getDeclaredFields()) {
                    if ("com.xiaomi.micolauncher.skills.music.controller.AudioPlayer".equals(f.getType().getName())) {
                        f.setAccessible(true);
                        Object o = f.get(controller);
                        if (o != null) return o;
                    }
                }
            } catch (Throwable ignored) {}
            c = c.getSuperclass();
        }
        return null;
    }

    private static void playOnPlayer(Object player, String url) {
        try {
            if (bypassUrls.size() > 100) bypassUrls.clear();
            bypassUrls.add(url);
            Method pm = audioPlayerIf().getMethod("play", String.class);
            pm.invoke(player, url);
        } catch (Throwable t) {
            Log.e(TAG, "playOnPlayer failed url=" + shortUrl(url), t);
            bypassUrls.remove(url);
        }
    }

    private static void toast(final String msg) {
        if (mainHandler == null) return;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    // 用 Toast 弹出轻提示
                    // 注意: Toast.makeText(Context, ...) 需要 Context，从 ActivityThread 反射取当前 Application
                    Object app = getApplicationContext();
                    if (app != null) {
                        Toast.makeText((android.content.Context) app, msg, Toast.LENGTH_SHORT).show();
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    private static Object getApplicationContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method m = at.getDeclaredMethod("currentApplication");
            m.setAccessible(true);
            return m.invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Meta findMetaForUrl(String audioIdInUrl, String url) {
        if (audioIdInUrl != null) {
            Meta cached = metaMap.get(audioIdInUrl);
            if (cached != null) return cached;
        }
        try {
            Class<?> lpmCls = Class.forName("com.xiaomi.micolauncher.skills.music.controller.LocalPlayerManager");
            Method gi = lpmCls.getMethod("getInstance");
            Object lpm = gi.invoke(null);
            Object pd = lpmCls.getMethod("getCurrentPlayingData").invoke(lpm);
            if (pd != null) {
                Meta m = metaFromObject(pd);
                if (m != null) {
                    if (m.audioId != null) metaMap.put(m.audioId, m.copy());
                    if (audioIdInUrl == null || m.audioId == null || m.audioId.equals(audioIdInUrl)) {
                        if (m.audioId == null) m.audioId = audioIdInUrl;
                        return m;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "getCurrentPlayingData reflect error: " + t.getMessage());
        }
        if (audioIdInUrl != null) return metaMap.get(audioIdInUrl);
        return null;
    }

    // ==================== LX 音源取链 ====================

    private static final class ResolveAbort extends Exception {
        ResolveAbort(String msg) { super(msg); }
    }

    private static void checkActive(int seq, long deadline) throws ResolveAbort {
        if (seq > 0 && seq != playSeq.get()) throw new ResolveAbort("已切歌，取消旧解析");
        if (deadline > 0 && System.currentTimeMillis() >= deadline) throw new ResolveAbort("解析超时，已停止等待慢源");
    }

    private static int remainingMs(long deadline) {
        if (deadline <= 0) return 1800;
        long rem = deadline - System.currentTimeMillis();
        if (rem > Integer.MAX_VALUE) return Integer.MAX_VALUE;
        return (int) rem;
    }

    // 供 resolveTest 使用：无播放序号，保留 20 秒测试预算。
    private static String resolveWithCache(Meta m) throws Exception {
        return resolveWithCache(m, -1, RESOLVE_TEST_BUDGET_MS);
    }

    /**
     * v8.9.15: 缓存键包含上游指纹：规范化标题 + 歌手 + 时长(秒) + 来源。
     * 同一标题/歌手的不同版本（例如整曲与现场/片段）时长或来源不同，不再共用一条解析结果。
     */
    private static String cacheKeyFor(Meta m) {
        String rawT = m == null || m.title == null ? "" : m.title.trim();
        String rawA = m == null || m.artist == null ? "" : m.artist.trim();
        long dur = parseDurSec(m == null ? null : m.duration);
        String origin = m == null || m.cpOrigin == null ? "" : m.cpOrigin.trim().toLowerCase();
        return CACHE_GENERATION + "|" + normalizeTitle(rawT) + "|" + normalizeTitle(rawA) + "|" + (dur > 0 ? dur : 0L) + "|" + origin;
    }

    // 正常点播入口：绑定 playSeq 与总预算，切歌后旧解析会尽快退出。
    private static String resolveWithCache(Meta m, int seq) throws Exception {
        return resolveWithCache(m, seq, RESOLVE_BUDGET_MS);
    }

    private static String resolveWithCache(Meta m, int seq, long budgetMs) throws Exception {
        String rawT = m.title == null ? "" : m.title.trim();
        String rawA = m.artist == null ? "" : m.artist.trim();
        String ck = cacheKeyFor(m);
        long now = System.currentTimeMillis();
        CacheItem ci = urlCache.get(ck);
        if (usableCachedUrl(ci, now)) {
            rememberCachedPick(ci, m.audioId, rawT, rawA);
            Log.i(TAG, "Cache hit: " + trimTts(rawT) + " - " + trimTts(rawA) + " -> " + trimTts(ci.title) + " - " + trimTts(ci.artist) + " age=" + ((now - ci.time) / 1000L) + "s");
            return ci.url;
        }
        if (ci != null) urlCache.remove(ck);
        loadDiskCache();
        ci = urlCache.get(ck);
        now = System.currentTimeMillis();
        if (usableCachedUrl(ci, now)) {
            rememberCachedPick(ci, m.audioId, rawT, rawA);
            Log.i(TAG, "Cache hit(disk): " + trimTts(rawT) + " - " + trimTts(rawA) + " -> " + trimTts(ci.title) + " - " + trimTts(ci.artist) + " age=" + ((now - ci.time) / 1000L) + "s");
            return ci.url;
        }
        if (ci != null) urlCache.remove(ck);

        long deadline = budgetMs > 0 ? System.currentTimeMillis() + budgetMs : 0L;
        long readyUntil = System.currentTimeMillis() + 8000L;
        while (!apiReady && System.currentTimeMillis() < readyUntil) {
            initIfNeeded();
            Thread.sleep(120);
        }
        if (!apiReady) throw new Exception("音源引擎未就绪，请稍后重试");
        checkActive(seq, deadline);

        long durSec = parseDurSec(m.duration);
        long tStart = System.currentTimeMillis();
        Exception lastErr = null;

        // 第 1 步：用极速稳定的酷我搜索做元数据纠偏，找出正主官方歌名和歌手（避免上游脏歌手/错版本标签）
        KwBest kwBest = findBestKuwo(m, durSec, seq, deadline);
        checkActive(seq, deadline);
        String cleanName = kwBest != null ? kwBest.name : rawT;
        String cleanArt = kwBest != null ? kwBest.art : rawA;

        // 测试钩子——forceOnlySource 指定音源时只走该通道（仅 resolveTest 用；正常解析恒为 ""）
        boolean onlyKg = "kg".equals(forceOnlySource);
        boolean onlyMg = "mg".equals(forceOnlySource);

        // 第 2 步：用干净的正主歌名+歌手去 QQ 精确搜 songmid
        QqCand qqCand = null;
        if (!onlyKg && !onlyMg && cleanName.length() > 0) {
            checkActive(seq, deadline);
            String qqTitle = cleanCoverSearchTitle(cleanName);
            qqCand = searchQqByClean(qqTitle, cleanArt, durSec > 0 ? durSec : (kwBest != null ? kwBest.dur : 0));
            checkActive(seq, deadline);
        }
        if (qqCand != null) {
            for (String q : new String[]{"320k", "128k"}) {
                checkActive(seq, deadline);
                try {
                    JSONObject mi = new JSONObject();
                    mi.put("id", qqCand.mid);
                    mi.put("songmid", qqCand.mid);
                    mi.put("name", qqCand.name);
                    mi.put("title", qqCand.name);
                    mi.put("singer", qqCand.artist);
                    mi.put("artist", qqCand.artist);
                    String u = callLx("tx", "musicUrl", q, mi, q.equals("320k") ? 7 : 5, seq, deadline);
                    if (isGoodHttpUrl(u) && probePlayableUrl(u, URL_PROBE_TIMEOUT_MS)) {
                        setResolvedAlbumFrom(kwBest);
                        rememberResolvedPick(m.audioId, qqCand.name, qqCand.artist, "qq", qqCand.mid);
                        cacheUrl(ck, u);
                        Log.i(TAG, "Resolved via QQ tx in " + (System.currentTimeMillis() - tStart) + "ms (" + qqCand.name + "-" + qqCand.artist + ")");
                        return u;
                    }
                } catch (ResolveAbort a) {
                    throw a;
                } catch (Throwable t) {
                    lastErr = new Exception("tx: " + t.getMessage());
                    Log.w(TAG, "QQ tx " + q + " failed: " + t.getMessage());
                }
            }
        }

        // 第 3 步：QQ 取链不可用，立即用已匹配的酷我 rid 走星尘 kw 秒出官方 320k 直链
        if (!onlyKg && !onlyMg && kwBest != null) {
            for (String q : new String[]{"320k", "128k"}) {
                checkActive(seq, deadline);
                try {
                    JSONObject mi = new JSONObject();
                    mi.put("id", kwBest.rid);
                    mi.put("songmid", kwBest.rid);
                    mi.put("name", kwBest.name);
                    mi.put("title", kwBest.name);
                    mi.put("singer", kwBest.art);
                    mi.put("artist", kwBest.art);
                    String u = callLx("kw", "musicUrl", q, mi, 5, seq, deadline);
                    if (isGoodHttpUrl(u) && probePlayableUrl(u, URL_PROBE_TIMEOUT_MS)) {
                        setResolvedAlbumFrom(kwBest);
                        rememberResolvedPick(m.audioId, kwBest.name, kwBest.art, "kuwo", kwBest.rid);
                        cacheUrl(ck, u);
                        Log.i(TAG, "Resolved via kw fallback in " + (System.currentTimeMillis() - tStart) + "ms (" + kwBest.name + "-" + kwBest.art + ")");
                        return u;
                    }
                } catch (ResolveAbort a) {
                    throw a;
                } catch (Throwable t) {
                    lastErr = new Exception("kw: " + t.getMessage());
                    Log.w(TAG, "kw " + q + " failed: " + t.getMessage());
                }
            }
        }

        // 第 3b 步：酷狗通道——用纠偏后的干净歌名+歌手搜酷狗 hash，走星尘 kg 取链
        if (!onlyMg) {
            checkActive(seq, deadline);
            KgCand kgCand = searchKugouByClean(cleanName, cleanArt, durSec, seq, deadline);
            checkActive(seq, deadline);
            if (kgCand != null) {
                List<String[]> kgTries = new ArrayList<String[]>();
                if (kgCand.hash320 != null && kgCand.hash320.length() >= 16) kgTries.add(new String[]{"320k", kgCand.hash320});
                kgTries.add(new String[]{"320k", kgCand.hash});
                kgTries.add(new String[]{"128k", kgCand.hash});
                Set<String> kgSeen = new HashSet<String>();
                for (String[] tr : kgTries) {
                    checkActive(seq, deadline);
                    String q = tr[0], h = tr[1];
                    if (!kgSeen.add(q + "|" + h)) continue;
                    try {
                        JSONObject mi = new JSONObject();
                        mi.put("hash", h);
                        mi.put("songmid", h);
                        mi.put("id", h);
                        mi.put("name", kgCand.name);
                        mi.put("title", kgCand.name);
                        mi.put("singer", kgCand.artist);
                        mi.put("artist", kgCand.artist);
                        String u = callLx("kg", "musicUrl", q, mi, q.equals("320k") ? 7 : 5, seq, deadline);
                        if (isGoodHttpUrl(u) && probePlayableUrl(u, URL_PROBE_TIMEOUT_MS)) {
                            setResolvedAlbumFrom(kwBest);
                            rememberResolvedPick(m.audioId, kgCand.name, kgCand.artist, "kugou", kgCand.hash);
                            cacheUrl(ck, u);
                            Log.i(TAG, "Resolved via kugou kg in " + (System.currentTimeMillis() - tStart) + "ms (" + kgCand.name + "-" + kgCand.artist + ")");
                            return u;
                        }
                    } catch (ResolveAbort a) {
                        throw a;
                    } catch (Throwable t) {
                        lastErr = new Exception("kg: " + t.getMessage());
                        Log.w(TAG, "kugou kg " + q + " failed: " + t.getMessage());
                    }
                }
            }
        }

        // 第 3c 步：咪咕通道——用纠偏后的干净歌名+歌手搜咪咕，走星尘 mg 取链
        if (!onlyKg) {
            checkActive(seq, deadline);
            MgCand mgCand = searchMiguByClean(cleanName, cleanArt, durSec, seq, deadline);
            checkActive(seq, deadline);
            if (mgCand != null) {
                for (String q : new String[]{"320k", "128k"}) {
                    checkActive(seq, deadline);
                    try {
                        JSONObject mi = new JSONObject();
                        mi.put("copyrightId", mgCand.copyrightId);
                        mi.put("songmid", mgCand.copyrightId);
                        mi.put("id", mgCand.copyrightId);
                        mi.put("name", mgCand.name);
                        mi.put("title", mgCand.name);
                        mi.put("singer", mgCand.artist);
                        mi.put("artist", mgCand.artist);
                        String u = callLx("mg", "musicUrl", q, mi, q.equals("320k") ? 7 : 5, seq, deadline);
                        if (isGoodHttpUrl(u) && probePlayableUrl(u, URL_PROBE_TIMEOUT_MS)) {
                            setResolvedAlbumFrom(kwBest);
                            rememberResolvedPick(m.audioId, mgCand.name, mgCand.artist, "migu", mgCand.copyrightId);
                            cacheUrl(ck, u);
                            Log.i(TAG, "Resolved via migu mg in " + (System.currentTimeMillis() - tStart) + "ms (" + mgCand.name + "-" + mgCand.artist + ")");
                            return u;
                        }
                    } catch (ResolveAbort a) {
                        throw a;
                    } catch (Throwable t) {
                        lastErr = new Exception("mg: " + t.getMessage());
                        Log.w(TAG, "migu mg " + q + " failed: " + t.getMessage());
                    }
                }
            }
        }

        // v8.9.2: 不再用网易做末位兜底。小米/网易曲库经常只给出翻唱，继续用网易只会返回翻唱链接；
        // 这里仅在 QQ/酷我/酷狗/咪咕中解析，全部失败就明确报告无完整音源。
        if (lastErr != null) Log.w(TAG, "resolve failed after QQ/kw/kg/mg: " + lastErr.getMessage());
        checkActive(seq, deadline);
        throw new Exception("未找到该曲完整音源（QQ/酷我/酷狗/咪咕均无可用结果）");
    }

    private static boolean usableCachedUrl(CacheItem ci, long now) {
        if (ci == null || now - ci.time >= CACHE_TTL || !isGoodHttpUrl(ci.url)) return false;
        if (now - ci.time < CACHE_TRUST_AGE) return true;
        return probePlayableUrl(ci.url, 3000);
    }

    private static void rememberCachedPick(CacheItem ci, String audioId, String fallbackTitle, String fallbackArtist) {
        if (ci == null) return;
        String ti = ci.title != null && ci.title.length() > 0 ? ci.title : fallbackTitle;
        String ar = ci.artist != null && ci.artist.length() > 0 ? ci.artist : fallbackArtist;
        String v = ci.via != null && ci.via.length() > 0 ? ci.via : "cache";
        sResolvedAlbum = ci.album == null ? "" : ci.album;
        sResolvedAlbumId = ci.albumId == null ? "" : ci.albumId;
        sResolvedCover = ci.cover == null ? "" : ci.cover;
        rememberResolvedPick(audioId, ti, ar, v, ci.songId);
    }

    private static String cleanCoverSearchTitle(String t) {
        if (t == null) return "";
        String s = t.replaceAll("(?i)\\s*\\(\\s*cover\\s*:[^)]*\\)", "").trim();
        return s.length() > 0 ? s : t.trim();
    }

    private static class KwBest { String rid, name, art; long dur; String album, albumId, cover; }

    private static String kuwoCoverFromShort(String shortPath) {
        if (shortPath == null) return "";
        String s = shortPath.trim();
        if (s.length() == 0) return "";
        if (s.startsWith("http://") || s.startsWith("https://")) return s;
        // Kuwo 搜索返回 web_albumpic_short 形如 120/s4s93/10/3496362064.jpg；换 500 尺寸得到清晰封面。
        s = s.replaceFirst("^/+", "");
        s = s.replaceFirst("^\\d+/", "500/");
        return "http://img1.kwcdn.kuwo.cn/star/albumcover/" + s;
    }

    private static KwBest findBestKuwo(Meta m, long durSec, int seq, long deadline) throws ResolveAbort {
        String tT = m.title == null ? "" : m.title.trim();
        String tA = m.artist == null ? "" : m.artist.trim();
        String bareT = bareTitleOf(tT);
        // v8.9.13: 阿拉伯数字标题再查一遍中文数字写法（按数字逐位转换），
        // 否则纯数字标题的搜索结果可能被翻奏占满，正主原唱进不了候选池。
        java.util.List<String> qlist = new ArrayList<String>();
        qlist.add(bareT);
        int plainQueryCount = 1;
        String cnDigitsT = toChineseDigits(bareT);
        if (cnDigitsT.length() > 0 && !cnDigitsT.equals(bareT)) {
            qlist.add(cnDigitsT);
            plainQueryCount = 2;
        }
        String titleArtistQuery = tT + (tA.length() > 0 ? " " + tA : "");
        if (!qlist.contains(titleArtistQuery)) qlist.add(titleArtistQuery);
        String[] queries = qlist.toArray(new String[0]);
        Map<String, Integer> plainRank = new HashMap<String, Integer>();
        Map<String, KwBest> pool = new LinkedHashMap<String, KwBest>();
        for (int qi = 0; qi < queries.length; qi++) {
            if (queries[qi].length() == 0) continue;
            checkActive(seq, deadline);
            try {
                int timeout = Math.min(1800, remainingMs(deadline));
                if (timeout < 250) throw new ResolveAbort("解析超时，已停止等待慢源");
                String url = "http://search.kuwo.cn/r.s?client=kt&all=" + URLEncoder.encode(queries[qi], "UTF-8")
                        + "&pn=0&rn=20&uid=794762570&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1&newver=1"
                        + "&ft=music&cluster=0&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1&issubtitle=1";
                Map<String, String> hd = new HashMap<String, String>();
                hd.put("User-Agent", "Mozilla/5.0");
                String txt = httpGetString(url, hd, timeout);
                checkActive(seq, deadline);
                JSONArray abs = new JSONObject(txt).optJSONArray("abslist");
                if (abs == null) continue;
                for (int i = 0; i < abs.length(); i++) {
                    JSONObject it = abs.optJSONObject(i);
                    if (it == null) continue;
                    String name = cleanHtmlText(it.optString("SONGNAME", ""));
                    String art = cleanHtmlText(it.optString("ARTIST", ""));
                    String album = cleanHtmlText(it.optString("ALBUM", ""));
                    String albumId = it.optString("ALBUMID", "").replace("MUSIC_", "").trim();
                    String cover = kuwoCoverFromShort(it.optString("web_albumpic_short", ""));
                    String rid = it.optString("MUSICRID", "").replace("MUSIC_", "");
                    if (rid.length() == 0 || rid.equals("0")) rid = it.optString("DC_TARGETID", "");
                    long dur = it.optLong("DURATION", 0);
                    if (rid.length() == 0) continue;
                    if (!pool.containsKey(rid)) {
                        KwBest kb = new KwBest();
                        kb.rid = rid; kb.name = name; kb.art = art; kb.dur = dur;
                        kb.album = album; kb.albumId = albumId.equals("0") ? "" : albumId; kb.cover = cover;
                        pool.put(rid, kb);
                    }
                    if (qi < plainQueryCount && !plainRank.containsKey(rid)) plainRank.put(rid, i);
                }
            } catch (ResolveAbort a) {
                throw a;
            } catch (Throwable t) {
                Log.w(TAG, "kw meta search q#" + qi + " err: " + t.getMessage());
            }
        }
        KwBest best = null; int bestSc = -9999;
        KwBest canonical = pickCanonicalOriginal(pool, plainRank, tT, durSec);
        int canonicalHits = canonicalArtistHits(pool, plainRank, canonical);
        // v8.9.14: 只有榜首歌手在前9名里同歌手同主标题条目>=4（真正霸榜）才算强 canonical。
        // 榜首的弱证据不应覆盖更合适的 best（例如用户点名了某个在纯歌名前列的版本时）；
        // 仅当 best 缺少 artistCleanTop 证据或本身是衍生版本时，才优先采用 canonical。
        boolean strongCanonical = canonicalHits >= 4;
        // v8.9.13: 上游常把“现场翻唱/钢琴曲”当成用户要的版本返回。
        // 这类衍生版本标记不应阻止回退到正主原唱；女生版/Remix/走心版仍尊重。
        boolean metaDerivative = isDerivativeVersionTitle(tT);
        boolean explicitVersion = hasExplicitVersion(tT) && !metaDerivative;
        for (KwBest kb : pool.values()) {
            boolean strictTitle = titleMatchOk(kb.name, tT);
            if (!strictTitle) {
                // 同一歌手的翻唱/Remix 有时标题只差一个括号版本标签。
                // 严格打分仍可用于 QQ/酷狗/咪咕/网易；纠偏阶段只在歌手匹配且主标题一致时放行。
                if (!(artOverlap(kb.art, tA) && rootTitleOf(kb.name).equals(rootTitleOf(tT)))) continue;
            }
            if (durSec >= 100 && kb.dur > 0 && (kb.dur < durSec * 0.65 || kb.dur > durSec * 1.5)) continue;
            if (kb.dur > 0 && kb.dur < 60) continue;
            int pr = plainRank.containsKey(kb.rid) ? plainRank.get(kb.rid) : 99;
            int sc = 40;
            boolean aliasExact = sameTitleAliasSet(kb.name, tT);
            boolean sameRoot = rootTitleOf(kb.name).equals(rootTitleOf(tT));
            // v8.9.12: 双语别名标题顺序和文字可能不同，但括号内外两个名字完全一致时视为精确同名。
            if (sameRoot || aliasExact) sc += 15;
            if (normalizeTitle(kb.name).equals(normalizeTitle(tT)) || aliasExact) sc += 30;
            Set<String> wantVer = versionSignature(tT);
            Set<String> candVer = versionSignature(kb.name);
            boolean missingVer = false, extraVer = false;
            for (String w : wantVer) if (!candVer.contains(w)) missingVer = true;
            for (String c : candVer) if (!wantVer.contains(c)) extraVer = true;
            if (missingVer) sc -= 25;
            if (extraVer) sc -= 5;
            if (tA.length() > 0) {
                int al = artistMatchLevel(kb.art, tA);
                sc += al == 3 ? 40 : (al == 2 ? 35 : (al == 1 ? 20 : -15));
            }
            if (durSec >= 100 && kb.dur > 0) {
                long df = Math.abs(kb.dur - durSec);
                // 时长只做辅助；但大于 5 秒的偏差必须明显压过“歌手同名”带来的虚高分，
                // 以免上游把同名的另一个条目错标后，被歌手匹配带来的虚高分带偏。
                sc += df <= 2 ? 25 : (df <= 5 ? 15 : (df <= 10 ? -20 : (df <= 15 ? -30 : (df <= 30 ? -45 : -60))));
            }
            // 只奖励纯标题搜索的排名：那是不带用户脏歌手标签的“大众原唱”信号。
            sc += pr == 0 ? 20 : (pr == 1 ? 12 : (pr == 2 ? 8 : (pr == 3 ? 5 : (pr == 4 ? 3 : (pr == 5 ? 2 : 0)))));
            if (sc > bestSc) { bestSc = sc; best = kb; }
        }
        if (canonical != null && !explicitVersion && (best == null || !sameMainArtist(canonical.art, best.art))) {
            boolean coverTarget = best != null && (looksLikeCoverArtist(best.art) || looksLikeCoverTitle(best.name) || metaDerivative);
            // v8.9.10: 不再因为 cpOrigin=wangyiyun 就无条件改用纯歌名榜首。
            // v8.9.10: 不再因为上游来源是特定平台就无条件改用纯歌名榜首。
            // v8.9.11: 不同同名场景需要区分：
            //   - best 本身在纯歌名前4的干净结果里 -> 保留 best；
            //   - best 不在纯歌名前4，canonical 是纯歌名榜首 -> 回到 canonical。
            // 只有 best 是纯歌名前列的干净正主 AND canonical 证据弱 AND 不是翻唱时，才抵抗 canonical。
            boolean artistCleanTop = best != null && artistInPlainCleanTop(pool, plainRank, tT, best.art, 4);
            if (strongCanonical || coverTarget || !artistCleanTop) {
                Log.i(TAG, "KW original override: " + canonical.name + " - " + canonical.art + " " + canonical.dur + "s (source="
                        + (m.cpOrigin == null ? "" : m.cpOrigin) + ", was " + (best == null ? "null" : best.name + " - " + best.art)
                        + ", canonicalHits=" + canonicalHits + ", coverTarget=" + coverTarget + ", artistCleanTop=" + artistCleanTop + ")");
                return canonical;
            }
            if (best != null) {
                Log.i(TAG, "KW keep best over weak canonical: best=" + best.name + " - " + best.art + " " + best.dur
                        + "s, canonical=" + canonical.name + " - " + canonical.art + " hits=" + canonicalHits + " source="
                        + (m.cpOrigin == null ? "" : m.cpOrigin) + " artistCleanTop=" + artistCleanTop);
            }
        }
        if (best != null) {
            Log.i(TAG, "KW meta unified (" + best.name + " - " + best.art + " " + best.dur + "s) sc=" + bestSc + " artistLevel=" + artistMatchLevel(best.art, tA));
            return best;
        }
        return canonical;
    }

    private static final String[] VERSION_MARKERS = new String[]{
        "remix", "version", "live", "现场", "演唱会", "伴奏", "纯音乐", "钢琴版", "吉他版", "钢琴", "吉他",
        "串烧", "混音", "加速", "降速", "降调", "升调", "烟嗓", "走心", "重制", "女生版", "女声版", "女生", "女声",
        "男生版", "男声版", "男生", "男声", "男版", "女版", "dj版", "dj", "cover", "翻唱", "片段", "试听",
        "demo", "清唱", "纯人声", "现场版", "改编", "填词", "乐器", "演奏", "慢摇", "电音"
    };

    private static boolean containsVersionMarker(String title) {
        String t = normalizeTitle(cleanHtmlText(title));
        for (String tok : VERSION_MARKERS) if (t.contains(tok)) return true;
        return false;
    }

    /** 歌名本身带明确的版本词（女生版/Remix/Live/走心版/DJ版等）时，尊重用户/原条目的版本选择。 */
    private static boolean hasExplicitVersion(String title) {
        return containsVersionMarker(title);
    }

    private static boolean hasUnwantedVersion(String candName, String wantTitle) {
        String c = normalizeTitle(cleanHtmlText(candName));
        String w = normalizeTitle(cleanHtmlText(wantTitle));
        for (String tok : VERSION_MARKERS) {
            if (c.contains(tok) && !w.contains(tok)) return true;
        }
        return false;
    }

    /** v8.9.13: 上游条目是否是明显衍生版本（Live/现场/演唱会/钢琴曲/纯音乐/伴奏/翻奏/翻唱/片段等）。 */
    private static boolean isDerivativeVersionTitle(String title) {
        String t = normalizeTitle(cleanHtmlText(title));
        String[] toks = {"(live", "live版", "现场", "演唱会", "钢琴", "纯音乐", "伴奏", "演奏", "翻唱", "cover",
                "片段", "试听", "串烧", "吉他", "电音", "烟嗓", "dj版"};
        for (String tok : toks) if (t.contains(tok)) return true;
        return false;
    }

    private static boolean isNetEaseMeta(Meta m) {
        if (m == null) return false;
        String s = m.cpOrigin == null ? "" : m.cpOrigin.toLowerCase();
        return s.contains("wangyiyun") || s.contains("netease") || s.contains("163") || s.contains("网易");
    }

    private static boolean isNetEaseUrl(String u) {
        if (u == null) return false;
        String l = u.toLowerCase();
        return l.contains("music.126.net") || l.contains("music.163.com");
    }

    private static boolean looksLikeCoverArtist(String art) {
        if (art == null) return false;
        String l = art.trim().toLowerCase();
        if (java.util.regex.Pattern.compile("^dj[\\u4e00-\\u9fff]").matcher(l).find()) return true;
        String[] words = {"翻唱", "cover", "伴奏", "纯音乐", "网络歌手", "热歌", "合集", "串烧", "烟嗓", "电音",
                "音乐台", "黑胶", "放映厅", "助眠", "白噪音", "八音盒", "钢琴版", "dj版"};
        for (String w : words) if (l.contains(w)) return true;
        return false;
    }

    private static boolean looksLikeCoverTitle(String title) {
        if (title == null) return false;
        String l = title.toLowerCase();
        return l.contains("cover") || l.contains("翻唱") || l.contains("伴奏") || l.contains("纯音乐")
                || l.contains("片段") || l.contains("remix") || l.contains("dj版") || l.contains(" (dj");
    }

    private static boolean sameMainArtist(String a, String b) {
        if (a == null || b == null) return false;
        String na = normArtPart(a), nb = normArtPart(b);
        if (na.length() == 0 || nb.length() == 0) return false;
        if (na.equals(nb) || na.contains(nb) || nb.contains(na)) return true;
        // v8.9.13: 对唱/组合歌手顺序不同视为同一组艺人。
        try {
            Set<String> sa = new HashSet<String>();
            Set<String> sb = new HashSet<String>();
            for (String x : a.split("[/、,，&;；]")) { String k = normArtPart(x); if (k.length() > 0) sa.add(k); }
            for (String x : b.split("[/、,，&;；]")) { String k = normArtPart(x); if (k.length() > 0) sb.add(k); }
            return sa.size() >= 2 && sa.equals(sb);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 仅从“纯歌名搜索”的酷我结果里挑正主原唱：排名靠前、标题严格一致、不带额外版本/翻唱标记。 */
    private static KwBest pickCanonicalOriginal(Map<String, KwBest> pool, Map<String, Integer> plainRank, String wantTitle, long durSec) {
        KwBest best = null; int bestSc = -9999;
        String nw = normalizeTitle(cleanHtmlText(wantTitle));
        for (KwBest kb : pool.values()) {
            Integer prBox = plainRank.get(kb.rid);
            if (prBox == null) continue;
            int pr = prBox;
            if (!titleMatchOk(kb.name, wantTitle)) continue;
            if (hasUnwantedVersion(kb.name, wantTitle)) continue;
            if (kb.dur > 0 && (kb.dur < 60 || kb.dur > 600)) continue;
            if (kb.art == null || kb.art.trim().length() == 0) continue;
            int sc = 0;
            String nc = normalizeTitle(cleanHtmlText(kb.name));
            boolean looseEq = looseTitleKey(kb.name).equals(looseTitleKey(wantTitle));
            if (nc.equals(nw) || sameTitleAliasSet(kb.name, wantTitle) || looseEq) sc += 30;
            sc += pr == 0 ? 100 : (pr == 1 ? 55 : (pr == 2 ? 30 : (pr == 3 ? 15 : (pr <= 5 ? 8 : 2))));
            if (kb.dur >= 100) sc += 15; else sc += 5;
            // 原唱歌手通常在纯歌名搜索里占据多个名次；同名翻唱堆里不会出现这个歌手。
            int artistHits = 0;
            for (KwBest other : pool.values()) {
                Integer opr = plainRank.get(other.rid);
                if (opr != null && opr <= 12 && sameMainArtist(other.art, kb.art)) artistHits++;
            }
            sc += Math.min(artistHits, 6) * 6;
            if (sc > bestSc) { bestSc = sc; best = kb; }
        }
        return best;
    }

    /**
     * v8.9.14: canonical 在纯歌名搜索里的“正主强度”：必须是榜首，且前 9 名里同主标题、同歌手的干净条目数。
     * 用于区分“该歌手确实是这个标题的大众正主”
     * 与“纯标题同名但其实是另一首歌”等情况。
     */
    private static int canonicalArtistHits(Map<String, KwBest> pool, Map<String, Integer> plainRank, KwBest canonical) {
        if (canonical == null) return 0;
        Integer pr = plainRank.get(canonical.rid);
        if (pr == null || pr.intValue() != 0) return 0;
        String root = rootTitleOf(canonical.name);
        int hits = 0;
        for (KwBest other : pool.values()) {
            Integer opr = plainRank.get(other.rid);
            if (opr == null || opr.intValue() > 8) continue;
            if (other.dur > 0 && other.dur < 60) continue;
            if (!rootTitleOf(other.name).equals(root)) continue;
            if (sameMainArtist(other.art, canonical.art)) hits++;
        }
        return hits;
    }

    /** 当前歌手是否在纯歌名搜索的前 maxRank 名里，以不带额外版本/翻唱词的干净标题出现。 */
    private static boolean artistInPlainCleanTop(Map<String, KwBest> pool, Map<String, Integer> plainRank,
                                                 String wantTitle, String artist, int maxRank) {
        if (artist == null || artist.trim().length() == 0) return false;
        for (KwBest kb : pool.values()) {
            Integer pr = plainRank.get(kb.rid);
            if (pr == null || pr > maxRank) continue;
            if (!titleMatchOk(kb.name, wantTitle)) continue;
            if (hasUnwantedVersion(kb.name, wantTitle)) continue;
            if (sameMainArtist(kb.art, artist)) return true;
        }
        return false;
    }

    private static String rootTitleOf(String title) {
        return looseTitleKey(title);
    }

    private static Set<String> versionSignature(String title) {
        Set<String> out = new HashSet<String>();
        String t = normalizeTitle(cleanHtmlText(title));
        String[] tokens = new String[]{"remix", "live", "dj", "cover", "karaoke", "伴奏", "纯音乐", "女生", "女声", "男声", "男版", "女版", "片段", "翻唱", "现场", "演唱会", "加速", "降调", "混音", "钢琴", "吉他", "串烧", "版"};
        for (String tok : tokens) if (t.contains(tok)) out.add(tok);
        return out;
    }

    private static int artistMatchLevel(String candArt, String wantArt) {
        if (wantArt == null || wantArt.trim().length() == 0) return 0;
        if (normArtPart(wantArt).equals(normArtPart(candArt))) return 3;
        String[] ws = wantArt.split("[/、,，&;；]");
        String[] cs = candArt == null ? new String[0] : candArt.split("[/、,，&;；]");
        boolean overlap = false;
        for (String w : ws) {
            String wk = normArtPart(w);
            if (wk.length() == 0) continue;
            for (String c : cs) {
                String ck = normArtPart(c);
                if (ck.length() == 0) continue;
                if (ck.equals(wk)) return 2;
                if (ck.contains(wk) || (wk.length() >= 2 && wk.contains(ck))) overlap = true;
            }
        }
        return overlap ? 1 : 0;
    }


    private static boolean isGoodHttpUrl(String u) {
        return u != null && (u.startsWith("http://") || u.startsWith("https://"));
    }

    /**
     * 探测直链是否真的是一个较完整的音频资源（Range 0-63）。
     * 目的不是做内容审查，而是拦住假链/网页/几十 KB 的占位音频；真正播放仍由系统播放器完成。
     */
    private static boolean probePlayableUrl(String u, int timeoutMs) {
        if (!isGoodHttpUrl(u)) return false;
        HttpURLConnection conn = null;
        InputStream is = null;
        try {
            Map<String, String> hd = new HashMap<String, String>();
            hd.put("User-Agent", "Mozilla/5.0 (Linux; Android 13)");
            hd.put("Range", "bytes=0-63");
            conn = openConn(u, "GET", hd, timeoutMs, false);
            int code = conn.getResponseCode();
            if (code != 200 && code != 206) {
                Log.w(TAG, "URL probe HTTP " + code + " " + shortUrl(u));
                return false;
            }
            String ct = conn.getContentType();
            ct = ct == null ? "" : ct.toLowerCase();
            long total = -1L;
            String cr = conn.getHeaderField("Content-Range");
            if (cr != null) {
                int slash = cr.lastIndexOf('/');
                if (slash >= 0) {
                    String s = cr.substring(slash + 1).trim();
                    if (!s.equals("*")) {
                        try { total = Long.parseLong(s); } catch (Throwable ignored) {}
                    }
                }
            }
            if (total < 0 && code == 200) {
                String cl = conn.getHeaderField("Content-Length");
                if (cl != null) {
                    try { total = Long.parseLong(cl.trim()); } catch (Throwable ignored) {}
                }
            }
            is = conn.getInputStream();
            byte[] head = new byte[16];
            int n = 0;
            while (n < head.length) {
                int r = is.read(head, n, head.length - n);
                if (r < 0) break;
                n += r;
            }
            boolean magic = isAudioMagic(head, n);
            boolean mimeOk = ct.startsWith("audio/") || ct.startsWith("video/") || ct.contains("octet-stream") || ct.contains("mpegurl");
            if (total >= 0 && total < MIN_AUDIO_BYTES) {
                Log.w(TAG, "URL probe too small " + total + " bytes " + shortUrl(u));
                return false;
            }
            if (!magic && !mimeOk) {
                Log.w(TAG, "URL probe not audio ct=" + ct + " " + shortUrl(u));
                return false;
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "URL probe failed: " + t.getMessage() + " " + shortUrl(u));
            return false;
        } finally {
            try { if (is != null) is.close(); } catch (Throwable ignored) {}
            try { if (conn != null) conn.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private static boolean isAudioMagic(byte[] h, int n) {
        if (n >= 3 && h[0] == 0x49 && h[1] == 0x44 && h[2] == 0x33) return true; // ID3
        if (n >= 2 && (h[0] & 0xff) == 0xff && (h[1] & 0xe0) == 0xe0) return true; // MPEG/AAC frame sync
        if (n >= 4) {
            if (h[0] == 'f' && h[1] == 'L' && h[2] == 'a' && h[3] == 'C') return true; // FLAC
            if (h[0] == 'O' && h[1] == 'g' && h[2] == 'g' && h[3] == 'S') return true; // Ogg
            if (h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F') return true; // WAV
        }
        if (n >= 8 && h[4] == 'f' && h[5] == 't' && h[6] == 'y' && h[7] == 'p') return true; // M4A/MP4
        return false;
    }

    private static long parseDurSec(String raw) {
        if (raw == null || raw.length() == 0) return 0;
        try {
            double d = Double.parseDouble(raw.trim());
            if (d > 2000) return Math.round(d / 1000.0);
            return Math.round(d);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static String cleanHtmlText(String s) {
        if (s == null) return "";
        String t = s.replace("&nbsp;", " ").replace("&amp;", "&").replace("\\u0026", "&")
                .replace("\\&", "&").replace("\\/", "/").replace("\\'", "'");
        return t.trim();
    }

    private static String bareTitleOf(String title) {
        if (title == null) return "";
        String t = title.trim();
        t = t.replaceAll("\\([^)]*\\)", "").replaceAll("（[^）]*）", "").replaceAll("【[^】]*】", "").trim();
        return t.length() > 0 ? t : title.trim();
    }

    private static String normArtPart(String s) {
        if (s == null) return "";
        String r = s.replaceAll("\\([^)]*\\)", "").replaceAll("（[^）]*）", "");
        r = r.replaceAll("[\\s\\.·・_\\-]", "").toLowerCase();
        return r.trim();
    }

    private static String firstArtistOf(String artist) {
        if (artist == null) return "";
        String a = artist.split("[/、,，&;；]")[0];
        return normArtPart(a);
    }

    private static boolean artOverlap(String candArtist, String wantArtist) {
        if (wantArtist == null || wantArtist.trim().length() == 0) return true;
        String[] ws = wantArtist.split("[/、,，&;；]");
        String[] cs = candArtist == null ? new String[0] : candArtist.split("[/、,，&;；]");
        for (String w : ws) {
            String wk = normArtPart(w);
            if (wk.length() == 0) continue;
            for (String c : cs) {
                String ck = normArtPart(c);
                if (ck.length() == 0) continue;
                if (ck.equals(wk) || ck.contains(wk) || (wk.length() >= 2 && wk.contains(ck))) return true;
            }
        }
        return false;
    }
    private static boolean titleMatchOk(String candTitle, String wantTitle) {
        String c = normalizeTitle(cleanHtmlText(candTitle));
        String w = normalizeTitle(cleanHtmlText(wantTitle));
        if (c.length() == 0 || w.length() == 0) return false;
        if (c.equals(w)) return true;
        // v8.9.12: 同一首歌的双语别名括号内外互换（英文名与本地译名换序）。
        // 要求去掉括号后的主标题 + 括号内别名集合完全一致（至少两个组成部分），不会把 Live 或带巡演/伴奏后缀的条目当成原版。
        if (sameTitleAliasSet(candTitle, wantTitle)) return true;
        // 主标题相同但带括号版本时：排除原标题没有的翻唱/伴奏/DJ 版本。
        // v8.9.13: 裸标题比较用 looseTitleKey（去括号 + 中文数字转阿拉伯数字 + 年份数字写法归一），
        // 这样不同数字写法能认出是同一首；同时保留下面 live/翻唱 等版本拦截。
        String bareC = looseTitleKey(candTitle);
        String bareW = looseTitleKey(wantTitle);
        if (bareC.equals(bareW) && bareW.length() > 0) {
            for (String bad : new String[]{"cover", "伴奏", "karaoke", "dj", "翻唱", "片段", "remix", "纯音乐"}) {
                if (c.contains(bad) && !w.contains(bad)) return false;
            }
            if (c.contains("(live") && !w.contains("(live")) return false;
            return true;
        }
        return false;
    }

    /**
     * v8.9.12: 把标题拆成（去掉括号的主标题 + 每个括号内别名）的规范化集合；
     * 集合完全相等且至少 2 个部分才算双语别名匹配，例如英文名与本地译名的括号内外换序。
     */
    private static boolean sameTitleAliasSet(String a, String b) {
        Set<String> sa = titleAliasParts(a);
        Set<String> sb = titleAliasParts(b);
        if (sa.size() < 2 || sb.size() < 2) return false;
        return sa.equals(sb);
    }

    private static Set<String> titleAliasParts(String title) {
        Set<String> out = new HashSet<String>();
        if (title == null) return out;
        String s = cleanHtmlText(title).replace('（', '(').replace('）', ')').replace('【', '(').replace('】', ')');
        StringBuilder base = new StringBuilder();
        int i = 0;
        while (i < s.length()) {
            char ch = s.charAt(i);
            if (ch == '(') {
                int j = s.indexOf(')', i + 1);
                if (j > i) {
                    String p = normAliasPart(s.substring(i + 1, j));
                    if (p.length() > 0) out.add(p);
                    i = j + 1;
                    continue;
                }
            }
            base.append(ch);
            i++;
        }
        String bp = normAliasPart(base.toString());
        if (bp.length() > 0) out.add(bp);
        return out;
    }

    private static String normAliasPart(String s) {
        if (s == null) return "";
        return s.trim().toLowerCase().replaceAll("[\\s\\.·・_\\-]+", "");
    }

    /** v8.9.13: 中文数字歌名统一成阿拉伯数字并归一常见年份/数字的不同写法。 */
    private static String looseTitleKey(String title) {
        String base = bareTitleOf(cleanHtmlText(title));
        String k = normalizeTitle(base);
        StringBuilder sb = new StringBuilder();
        String cn = "零一二三四五六七八九";
        for (int i = 0; i < k.length(); i++) {
            char ch = k.charAt(i);
            int d = cn.indexOf(ch);
            if (d >= 0) sb.append((char) ('0' + d)); else sb.append(ch);
        }
        k = sb.toString();
        Matcher m = Pattern.compile("^(.*\\D)(\\d{2})$").matcher(k);
        if (m.matches()) k = m.group(1) + "19" + m.group(2);
        return k;
    }

    private static String toChineseDigits(String s) {
        if (s == null) return "";
        char[] map = {'零', '一', '二', '三', '四', '五', '六', '七', '八', '九'};
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= '0' && ch <= '9') sb.append(map[ch - '0']); else sb.append(ch);
        }
        return sb.toString();
    }

    private static int scoreCandidate(String candTitle, String candArtist, long candDurSec, String wantTitle, String wantArtist, long wantDurSec) {
        if (!titleMatchOk(candTitle, wantTitle)) return -999;
        String fa = firstArtistOf(wantArtist);
        String ca = cleanHtmlText(candArtist).toLowerCase().replace(" ", "");
        if (fa.length() > 0) {
            boolean artHit = ca.contains(fa) || (ca.length() > 0 && fa.contains(ca.split("[/、,，&]")[0]));
            if (!artHit) return -999;
        }
        int score = 100;
        if (fa.length() > 0 && !ca.startsWith(fa)) score -= 15;
        String ct = normalizeTitle(cleanHtmlText(candTitle));
        String wt = normalizeTitle(cleanHtmlText(wantTitle));
        if (ct.equals(wt)) score += 20;
        if (wantDurSec > 0 && candDurSec > 0) {
            long diff = Math.abs(candDurSec - wantDurSec);
            if (diff <= 3) score += 40;
            else if (diff <= 8) score += 20;
            if (wantDurSec >= 110 && candDurSec < wantDurSec * 0.7) score -= 90;
        }
        return score;
    }

    private static final Map<String, String> midCache = new java.util.concurrent.ConcurrentHashMap<String, String>();
    private static volatile boolean diskCacheLoaded = false;
    private static final java.io.File URL_CACHE_FILE = new java.io.File("/data/data/com.xiaomi.micolauncher/files/lx_url_cache.json");
    private static final java.io.File MID_CACHE_FILE = new java.io.File("/data/data/com.xiaomi.micolauncher/files/lx_mid_cache.json");

    private static synchronized void loadDiskCache() {
        if (diskCacheLoaded) return;
        diskCacheLoaded = true;
        try {
            if (URL_CACHE_FILE.exists()) {
                String txt = new String(readAllBytes(new java.io.FileInputStream(URL_CACHE_FILE)), StandardCharsets.UTF_8);
                JSONObject root = new JSONObject(txt);
                long now = System.currentTimeMillis();
                java.util.Iterator<String> it = root.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (!k.startsWith(CACHE_GENERATION + "|")) continue;
                    JSONObject o = root.optJSONObject(k);
                    if (o == null) continue;
                    long t = o.optLong("t", 0);
                    String u = o.optString("u", "");
                    String ti = o.optString("n", "");
                    String ar = o.optString("a", "");
                    String via = o.optString("v", "");
                    // 必须保留磁盘里的原始时间戳；否则每次重启都会给过期直链“续命”。
                    if (t > 0 && t <= now + 60000L && u.startsWith("http") && now - t < CACHE_TTL) {
                        urlCache.put(k, new CacheItem(u, t, ti, ar, via, o.optString("i", ""),
                                o.optString("al", ""), o.optString("ai", ""), o.optString("cv", "")));
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "load url cache err: " + t.getMessage());
        }
        try {
            if (MID_CACHE_FILE.exists()) {
                String txt = new String(readAllBytes(new java.io.FileInputStream(MID_CACHE_FILE)), StandardCharsets.UTF_8);
                JSONObject root = new JSONObject(txt);
                java.util.Iterator<String> it = root.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    String v = root.optString(k, "");
                    if (v.length() > 0) midCache.put(k, v);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "load mid cache err: " + t.getMessage());
        }
    }

    private static synchronized void saveUrlCacheSync() {
        try {
            JSONObject root = new JSONObject();
            long now = System.currentTimeMillis();
            int count = 0;
            synchronized (urlCache) {
                for (Map.Entry<String, CacheItem> e : urlCache.entrySet()) {
                    if (now - e.getValue().time < CACHE_TTL) {
                        JSONObject o = new JSONObject();
                        o.put("u", e.getValue().url);
                        o.put("t", e.getValue().time);
                        o.put("n", e.getValue().title);
                        o.put("a", e.getValue().artist);
                        o.put("v", e.getValue().via);
                        o.put("i", e.getValue().songId);
                        o.put("al", e.getValue().album);
                        o.put("ai", e.getValue().albumId);
                        o.put("cv", e.getValue().cover);
                        root.put(e.getKey(), o);
                        count++;
                    }
                }
            }
            java.io.File tmp = new java.io.File(URL_CACHE_FILE.getAbsolutePath() + ".tmp");
            java.io.FileOutputStream fos = null;
            try {
                fos = new java.io.FileOutputStream(tmp);
                fos.write(root.toString().getBytes(StandardCharsets.UTF_8));
                fos.flush();
            } finally {
                if (fos != null) try { fos.close(); } catch (Throwable ignored) {}
            }
            if (!tmp.renameTo(URL_CACHE_FILE)) {
                URL_CACHE_FILE.delete();
                tmp.renameTo(URL_CACHE_FILE);
            }
            Log.d(TAG, "saved url cache entries=" + count);
        } catch (Throwable t) {
            Log.w(TAG, "save url cache err: " + t.getMessage());
        }
    }

    private static void scheduleUrlCacheSave() {
        // 多个解析几乎同时成功时只排一个写盘任务；若写盘期间又有新结果，则再补排一次。
        if (!cacheSavePending.compareAndSet(false, true)) return;
        try {
            cachePool.execute(new Runnable() {
                @Override public void run() {
                    cacheSavePending.set(false);
                    saveUrlCacheSync();
                }
            });
        } catch (Throwable t) {
            cacheSavePending.set(false);
            Log.w(TAG, "queue url cache save err: " + t.getMessage());
        }
    }

    private static void cacheUrl(String ck, String u) {
        loadDiskCache();
        urlCache.put(ck, new CacheItem(u, sResolvedTitle, sResolvedArtist, sResolvedVia, sResolvedId,
                sResolvedAlbum, sResolvedAlbumId, sResolvedCover));
        scheduleUrlCacheSave();
    }

    private static void saveMidCacheAsync() {
        try {
            cachePool.execute(new Runnable() {
                @Override public void run() {
                try {
                    JSONObject root = new JSONObject();
                    for (Map.Entry<String, String> e : midCache.entrySet()) {
                        root.put(e.getKey(), e.getValue());
                    }
                    java.io.File tmp = new java.io.File(MID_CACHE_FILE.getAbsolutePath() + ".tmp");
                    java.io.FileOutputStream fos = null;
                    try {
                        fos = new java.io.FileOutputStream(tmp);
                        fos.write(root.toString().getBytes(StandardCharsets.UTF_8));
                        fos.flush();
                    } finally {
                        if (fos != null) try { fos.close(); } catch (Throwable ignored) {}
                    }
                    if (!tmp.renameTo(MID_CACHE_FILE)) {
                        MID_CACHE_FILE.delete();
                        tmp.renameTo(MID_CACHE_FILE);
                    }
                } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "queue mid cache save err: " + t.getMessage());
        }
    }

    private static String findSongMidDeep(Object node) {
        if (node instanceof JSONObject) {
            JSONObject jo = (JSONObject) node;
            String mid = jo.optString("songmid", "");
            if (mid.length() >= 11) return mid;
            String strMediaMid = jo.optString("strMediaMid", "");
            if (strMediaMid.length() >= 11) return strMediaMid;
            java.util.Iterator<String> keys = jo.keys();
            while (keys.hasNext()) {
                Object v = jo.opt(keys.next());
                String r = findSongMidDeep(v);
                if (r != null) return r;
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                String r = findSongMidDeep(arr.opt(i));
                if (r != null) return r;
            }
        }
        return null;
    }

    private static String httpPostJson(String url, String jsonBody, int timeoutMs) throws Exception {
        Map<String, String> headers = new HashMap<String, String>();
        headers.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36");
        headers.put("Referer", "https://y.qq.com/");
        headers.put("Content-Type", "application/json");
        HttpURLConnection conn = null;
        try {
            conn = openConn(url, "POST", headers, timeoutMs, true);
            java.io.OutputStream os = null;
            try {
                os = conn.getOutputStream();
                os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
                os.flush();
            } finally {
                if (os != null) try { os.close(); } catch (Throwable ignored) {}
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String text = is != null ? new String(readAllBytes(is), StandardCharsets.UTF_8) : "";
            if (code >= 400) throw new Exception("HTTP POST " + code);
            return text;
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private static class QqCand { String mid, name, artist; long dur; }

    private static QqCand searchQqByClean(String cleanTitle, String cleanArt, long durSec) {
        // v8.7: 音箱 App 网络栈到 c.y.qq.com 基本都会读超时，失败一次后 10 分钟内直接跳过 QQ 搜索（省 0.8s+/首）
        if (qqSkipUntil > 0L && System.currentTimeMillis() < qqSkipUntil) return null;
        String path = "/soso/fcgi-bin/client_search_cp?format=json&n=20&w="
                + enc(cleanTitle + (cleanArt != null && cleanArt.length() > 0 ? " " + cleanArt : ""))
                + "&p=1&cr=1&aggr=1&lossless=0&flag_qc=0&loginUin=0&hostUin=0&inCharset=utf8&outCharset=utf-8&notice=0&platform=yqq.json&needNewCode=0";
        String[] ips = new String[] { "140.206.162.227" };
        for (String ip : ips) {
            try {
                String text = httpGetViaSocket(ip, 80, "c.y.qq.com", path, 800);
                if (text == null || text.length() < 10) { Log.w(TAG, "QQ socket raw short: " + text); continue; }
                JSONObject data = new JSONObject(text).optJSONObject("data");
                JSONObject song = data != null ? data.optJSONObject("song") : null;
                JSONArray list = song != null ? song.optJSONArray("list") : null;
                if (list == null || list.length() == 0) { Log.w(TAG, "QQ socket empty list: " + text.substring(0, Math.min(text.length(), 260))); continue; }
                Log.i(TAG, "QQ socket got " + list.length() + " items for " + cleanTitle + " " + cleanArt);
                QqCand best = null; int bestSc = 0;
                for (int i = 0; i < list.length(); i++) {
                    JSONObject item = list.optJSONObject(i);
                    if (item == null) continue;
                    String mid = item.optString("songmid", "");
                    if (mid.length() == 0) mid = item.optString("strMediaMid", "");
                    if (mid.length() < 10) continue;
                    String tName = cleanHtmlText(item.optString("songname", item.optString("name", "")));
                    JSONArray sArr = item.optJSONArray("singer");
                    StringBuilder sb = new StringBuilder();
                    if (sArr != null) {
                        for (int k = 0; k < sArr.length(); k++) {
                            JSONObject so = sArr.optJSONObject(k);
                            if (so != null) { if (sb.length() > 0) sb.append("/"); sb.append(so.optString("name", "")); }
                        }
                    }
                    long iv = item.optLong("interval", 0);
                    int sc = scoreCandEx(tName, sb.toString(), iv, cleanTitle, cleanArt, durSec, true, i);
                    if (sc > bestSc) {
                        bestSc = sc; best = new QqCand();
                        best.mid = mid; best.name = tName; best.artist = sb.toString(); best.dur = iv;
                    }
                }
                if (best != null && bestSc >= 125) {
                    Log.i(TAG, "QQ strict clean matched: " + best.name + " - " + best.artist + " mid=" + best.mid + " sc=" + bestSc);
                    return best;
                } else {
                    Log.w(TAG, "QQ socket low score: bestSc=" + bestSc);
                }
            } catch (Throwable t) {
                Log.w(TAG, "QQ socket search (" + ip + ") err: " + t.getMessage());
                if (qqSkipUntil == 0L) Log.i(TAG, "QQ socket unavailable, skip QQ search for 10min");
                qqSkipUntil = System.currentTimeMillis() + 600000L;
            }
        }
        return null;
    }

    private static String httpGetViaSocket(String ip, int port, String hostHdr, String path, int timeoutMs) throws Exception {
        java.net.Socket sk = new java.net.Socket();
        long deadline = System.currentTimeMillis() + timeoutMs;
        try {
            sk.connect(new java.net.InetSocketAddress(ip, port), timeoutMs);
            sk.setSoTimeout(Math.max(1, timeoutMs));
            String req = "GET " + path + " HTTP/1.0\r\nHost: " + hostHdr
                    + "\r\nUser-Agent: Mozilla/5.0 (Windows NT 10.0; WOW64) AppleWebKit/537.36"
                    + "\r\nReferer: https://y.qq.com/\r\nConnection: close\r\n\r\n";
            sk.getOutputStream().write(req.getBytes(StandardCharsets.UTF_8));
            sk.getOutputStream().flush();
            java.io.InputStream is = sk.getInputStream();
            byte[] hbuf = new byte[8192]; int hlen = 0, hdrEnd = -1;
            while (hlen < hbuf.length) {
                long rem = deadline - System.currentTimeMillis();
                if (rem <= 0) throw new java.net.SocketTimeoutException("QQ search total timeout");
                sk.setSoTimeout((int) Math.min(Integer.MAX_VALUE, Math.max(1L, rem)));
                int b = is.read(); if (b < 0) break; hbuf[hlen++] = (byte) b;
                if (hlen >= 4 && hbuf[hlen-4]==13 && hbuf[hlen-3]==10 && hbuf[hlen-2]==13 && hbuf[hlen-1]==10) { hdrEnd = hlen - 4; break; }
            }
            String hdr = hdrEnd > 0 ? new String(hbuf, 0, hdrEnd, StandardCharsets.ISO_8859_1) : "";
            int contentLen = -1;
            for (String line : hdr.split("\r\n")) {
                if (line.toLowerCase().startsWith("content-length:")) {
                    try { contentLen = Integer.parseInt(line.substring(15).trim()); } catch (Exception ignored) {}
                }
            }
            java.io.ByteArrayOutputStream bodyBos = new java.io.ByteArrayOutputStream(contentLen > 0 ? contentLen : 8192);
            int toRead = contentLen > 0 ? contentLen : 131072;
            byte[] buf = new byte[4096];
            try {
                while (bodyBos.size() < toRead) {
                    long rem = deadline - System.currentTimeMillis();
                    if (rem <= 0) break;
                    sk.setSoTimeout((int) Math.min(Integer.MAX_VALUE, Math.max(1L, rem)));
                    int r = is.read(buf, 0, (int) Math.min(buf.length, toRead - bodyBos.size()));
                    if (r < 0) break;
                    bodyBos.write(buf, 0, r);
                }
            } catch (java.net.SocketTimeoutException ignored) {}
            return bodyBos.size() > 0 ? new String(bodyBos.toByteArray(), StandardCharsets.UTF_8) : null;
        } finally {
            try { sk.close(); } catch (Exception ignored) {}
        }
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return s; }
    }

    private static int scoreCandEx(String candTitle, String candArtist, long candDurSec,
                                   String wantTitle, String wantArtist, long wantDurSec,
                                   boolean strictArtist, int rank) {
        if (!titleMatchOk(candTitle, wantTitle)) return -999;
        String fa = firstArtistOf(wantArtist);
        boolean artHit = strictArtist ? artOverlap(candArtist, wantArtist) : true;
        if (strictArtist && !artHit) return -999;
        if (wantDurSec >= 100 && candDurSec > 0) {
            if (candDurSec < wantDurSec * 0.65) return -999; // 拦截试听片段
            if (candDurSec > wantDurSec * 1.5) return -999;  // 拦截超长串烧/合集
        } else if (!strictArtist && candDurSec > 0 && candDurSec < 60) {
            return -999;
        }
        int score = 100;
        if (strictArtist && artHit) score += 30;
        if (!strictArtist) score += 20; // 宽松模式不给任何特定歌手偏置，只信正主排名+标题+时长
        String ct = normalizeTitle(cleanHtmlText(candTitle));
        String wt = normalizeTitle(cleanHtmlText(wantTitle));
        if (ct.equals(wt)) score += 25;
        if (wantDurSec > 0 && candDurSec > 0) {
            long diff = Math.abs(candDurSec - wantDurSec);
            if (diff <= 3) score += 40;
            else if (diff <= 8) score += 15;
            else if (diff <= 20) score += 4;
        }
        if (!strictArtist) {
            // 榜首原唱加成，防止同名冷门曲/错歌手压过官方原唱
            int[] rankBonus = new int[]{45, 30, 20, 14, 10, 6, 3, 0};
            if (rank >= 0 && rank < rankBonus.length) score += rankBonus[rank];
        }
        return score;
    }


    private static String httpPostJsonWithHeaders(String url, String jsonBody, Map<String, String> hd, int timeoutMs) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = openConn(url, "POST", hd, timeoutMs, true);
            java.io.OutputStream os = null;
            try {
                os = conn.getOutputStream();
                os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
                os.flush();
            } finally {
                if (os != null) try { os.close(); } catch (Throwable ignored) {}
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String text = is != null ? new String(readAllBytes(is), StandardCharsets.UTF_8) : "";
            if (code >= 400 || text.length() == 0) throw new Exception("HTTP POST " + code);
            return text;
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private static String resolveKuwo(Meta m, long wantDurSec) throws Exception {
        String tTitle = m.title == null ? "" : m.title.trim();
        String tArt = m.artist == null ? "" : m.artist.trim();
        String[] queries = new String[] {
            tTitle + (tArt.length() > 0 ? " " + tArt : ""),
            bareTitleOf(tTitle)
        };
        boolean[] strictArr = new boolean[] { true, false };
        String bestRid = null, bestName = null, bestArt = null;
        int bestScore = 0, bestScThreshold = 115;
        String bestDesc = "";
        for (int qi = 0; qi < queries.length; qi++) {
            String qstr = queries[qi];
            if (qstr.length() == 0) continue;
            if (qi == 1 && (tArt.length() == 0 && bareTitleOf(tTitle).equals(tTitle))) {
                // 纯歌名第一轮没搜到时，第二轮即使宽松模式也尝试一次换排序/刷新
            }
            try {
                String kw = URLEncoder.encode(qstr, "UTF-8");
                String url = "http://search.kuwo.cn/r.s?client=kt&all=" + kw
                        + "&pn=0&rn=20&uid=794762570&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1&newver=1"
                        + "&ft=music&cluster=0&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1&issubtitle=1";
                Map<String, String> hd = new HashMap<String, String>();
                hd.put("User-Agent", "Mozilla/5.0");
                hd.put("Cookie", "kw_token=1");
                String txt = httpGetString(url, hd, 4000);
                String trimmed = txt.trim();
                // 酷我接口偶尔返回单引号伪JSON，替换为双引号兼容解析（与原行为一致）
                JSONObject root = new JSONObject(trimmed);
                JSONArray abs = root.optJSONArray("abslist");
                if (abs == null || abs.length() == 0) continue;
                String qBestRid = null, qBestName = null, qBestArt = null;
                int qBestScore = 0;
                for (int i = 0; i < abs.length(); i++) {
                    JSONObject it = abs.optJSONObject(i);
                    if (it == null) continue;
                    String name = cleanHtmlText(it.optString("SONGNAME", ""));
                    String art = cleanHtmlText(it.optString("ARTIST", ""));
                    String rid = it.optString("MUSICRID", "").replace("MUSIC_", "");
                    if (rid.length() == 0 || rid.equals("0")) rid = it.optString("DC_TARGETID", "");
                    long dur = it.optLong("DURATION", 0);
                    if (rid.length() == 0) continue;
                    int sc = scoreCandEx(name, art, dur, tTitle, tArt, wantDurSec, strictArr[qi], i);
                    if (sc > qBestScore) {
                        qBestScore = sc; qBestRid = rid; qBestName = name; qBestArt = art;
                    }
                }
                if (qBestRid != null && qBestScore >= (strictArr[qi] ? 115 : 110)) {
                    bestRid = qBestRid; bestScore = qBestScore; bestName = qBestName; bestArt = qBestArt;
                    bestScThreshold = strictArr[qi] ? 115 : 110;
                    bestDesc = bestName + " - " + bestArt;
                    break;
                }
            } catch (Throwable t) {
                Log.w(TAG, "kw search q#" + qi + " err for " + m.title + ": " + t.getMessage());
            }
        }
        if (bestRid == null || bestScore < bestScThreshold) {
            throw new Exception("酷我未找到匹配原唱(score=" + bestScore + ")");
        }
        Log.i(TAG, "KW matched " + bestDesc + " rid=" + bestRid + " sc=" + bestScore);
        for (String q : new String[]{"320k", "128k"}) {
            try {
                JSONObject mi = new JSONObject();
                mi.put("id", bestRid);
                mi.put("songmid", bestRid);
                mi.put("name", bestName != null ? bestName : tTitle);
                mi.put("title", bestName != null ? bestName : tTitle);
                mi.put("singer", bestArt != null ? bestArt : tArt);
                mi.put("artist", bestArt != null ? bestArt : tArt);
                String u = callLx("kw", "musicUrl", q, mi, q.equals("320k") ? 6 : 5);
                if (isGoodHttpUrl(u)) return u;
            } catch (Throwable t) {
                Log.w(TAG, "kw " + q + " url err rid=" + bestRid + ": " + t.getMessage());
            }
        }
        throw new Exception("酷我取链失败 rid=" + bestRid);
    }


    // ===================== v8.8: 酷狗(kg) / 咪咕(mg) 搜索 =====================
    private static class KgCand { String hash, hash320, name, artist; long dur; }

    private static KgCand searchKugouByClean(String cleanTitle, String cleanArt, long durSec, int seq, long deadline) throws ResolveAbort {
        if (cleanTitle == null || cleanTitle.trim().length() == 0) return null;
        String title = cleanTitle.trim();
        String artist = cleanArt == null ? "" : cleanArt.trim();
        String[] queries = artist.length() > 0 ? new String[]{ title + " " + artist, title } : new String[]{ title };
        KgCand best = null; int bestSc = 0;
        for (int qi = 0; qi < queries.length; qi++) {
            checkActive(seq, deadline);
            try {
                int timeout = Math.min(2500, remainingMs(deadline));
                if (timeout < 250) throw new ResolveAbort("解析超时，已停止等待慢源");
                String url = "http://mobilecdn.kugou.com/api/v3/search/song?format=json&keyword=" + enc(queries[qi])
                        + "&page=1&pagesize=20&showtype=1";
                Map<String, String> hd = new HashMap<String, String>();
                hd.put("User-Agent", "Mozilla/5.0");
                String txt = httpGetString(url, hd, timeout);
                checkActive(seq, deadline);
                JSONObject root = new JSONObject(txt);
                JSONObject data = root.optJSONObject("data");
                JSONArray info = data != null ? data.optJSONArray("info") : null;
                if (info == null || info.length() == 0) { Log.w(TAG, "KG search empty q#" + qi); continue; }
                for (int i = 0; i < info.length(); i++) {
                    JSONObject it = info.optJSONObject(i);
                    if (it == null) continue;
                    String hash = it.optString("hash", "");
                    if (hash.length() < 16) continue;
                    String name = cleanHtmlText(it.optString("songname", ""));
                    String art = cleanHtmlText(it.optString("singername", ""));
                    if (art.length() == 0) {
                        String fn = cleanHtmlText(it.optString("filename", ""));
                        int p = fn.indexOf(" - ");
                        if (p > 0) art = fn.substring(0, p);
                    }
                    long dur = it.optLong("duration", 0);
                    int sc = scoreCandEx(name, art, dur, title, artist, durSec, true, i);
                    if (sc > bestSc) {
                        bestSc = sc;
                        KgCand kc = new KgCand();
                        kc.hash = hash;
                        kc.hash320 = it.optString("320hash", "");
                        kc.name = name; kc.artist = art; kc.dur = dur;
                        best = kc;
                    }
                }
                if (best != null && bestSc >= 125) break;
            } catch (ResolveAbort a) {
                throw a;
            } catch (Throwable t) {
                Log.w(TAG, "KG search q#" + qi + " err: " + t.getMessage());
            }
        }
        if (best != null && bestSc >= 125) {
            Log.i(TAG, "KG clean matched: " + best.name + " - " + best.artist + " hash=" + best.hash + " sc=" + bestSc);
            return best;
        }
        Log.w(TAG, "KG clean low score: bestSc=" + bestSc);
        return null;
    }

    private static class MgCand { String id, copyrightId, name, artist; }

    private static MgCand searchMiguByClean(String cleanTitle, String cleanArt, long durSec, int seq, long deadline) throws ResolveAbort {
        if (cleanTitle == null || cleanTitle.trim().length() == 0) return null;
        String title = cleanTitle.trim();
        String artist = cleanArt == null ? "" : cleanArt.trim();
        String[] queries = artist.length() > 0 ? new String[]{ title + " " + artist, title } : new String[]{ title };
        MgCand best = null; int bestSc = 0;
        for (int qi = 0; qi < queries.length; qi++) {
            checkActive(seq, deadline);
            try {
                int timeout = Math.min(4000, remainingMs(deadline));
                if (timeout < 250) throw new ResolveAbort("解析超时，已停止等待慢源");
                String url = "https://app.c.nf.migu.cn/MIGUM2.0/v1.0/content/search_all.do?text=" + enc(queries[qi])
                        + "&pageNo=1&pageSize=20&searchSwitch=%7B%22song%22%3A1%2C%22album%22%3A0%2C%22singer%22%3A0%2C%22tagSong%22%3A0%2C%22bestShow%22%3A1%2C%22mvSong%22%3A0%2C%22songlist%22%3A0%2C%22program%22%3A0%7D";
                Map<String, String> hd = new HashMap<String, String>();
                hd.put("User-Agent", "Mozilla/5.0");
                hd.put("Referer", "https://music.migu.cn/");
                String txt = httpGetString(url, hd, timeout);
                checkActive(seq, deadline);
                JSONObject root = new JSONObject(txt);
                JSONObject srd = root.optJSONObject("songResultData");
                JSONArray list = srd != null ? srd.optJSONArray("result") : null;
                if (list == null || list.length() == 0) { Log.w(TAG, "MG search empty q#" + qi); continue; }
                for (int i = 0; i < list.length(); i++) {
                    JSONObject it = list.optJSONObject(i);
                    if (it == null) continue;
                    String name = cleanHtmlText(it.optString("name", ""));
                    String cid = it.optString("copyrightId", "");
                    if (cid.length() == 0) cid = it.optString("id", "");
                    if (cid.length() == 0) continue;
                    StringBuilder sb = new StringBuilder();
                    JSONArray sArr = it.optJSONArray("singers");
                    if (sArr != null) {
                        for (int k = 0; k < sArr.length(); k++) {
                            JSONObject so = sArr.optJSONObject(k);
                            if (so != null) { if (sb.length() > 0) sb.append("/"); sb.append(so.optString("name", "")); }
                        }
                    } else {
                        JSONObject so = it.optJSONObject("singers");
                        if (so != null) sb.append(so.optString("name", ""));
                    }
                    // 咪咕搜索结果不带时长：candDur=0 时 scoreCandEx 自动跳过时长约束
                    int sc = scoreCandEx(name, sb.toString(), 0, title, artist, durSec, true, i);
                    if (sc > bestSc) {
                        bestSc = sc;
                        MgCand mc = new MgCand();
                        mc.copyrightId = cid;
                        mc.id = it.optString("id", cid);
                        mc.name = name; mc.artist = sb.toString();
                        best = mc;
                    }
                }
                if (best != null && bestSc >= 125) break;
            } catch (ResolveAbort a) {
                throw a;
            } catch (Throwable t) {
                Log.w(TAG, "MG search q#" + qi + " err: " + t.getMessage());
            }
        }
        if (best != null && bestSc >= 125) {
            Log.i(TAG, "MG clean matched: " + best.name + " - " + best.artist + " copyrightId=" + best.copyrightId + " sc=" + bestSc);
            return best;
        }
        Log.w(TAG, "MG clean low score: bestSc=" + bestSc);
        return null;
    }

    private static String resolveWangyi(Meta m, long wantDurSec, int seq, long deadline) throws Exception {
        String[] queries = new String[] {
            m.title + (m.artist != null && m.artist.length() > 0 ? " " + m.artist : ""),
            m.title
        };
        String bestId = null;
        int bestScore = 0;
        String bestDesc = "";
        for (int qi = 0; qi < queries.length; qi++) {
            checkActive(seq, deadline);
            try {
                int timeout = Math.min(4000, remainingMs(deadline));
                if (timeout < 250) throw new ResolveAbort("解析超时，已停止等待慢源");
                String kw = queries[qi];
                String url = "https://music.163.com/api/search/get/web?s=" + URLEncoder.encode(kw, "UTF-8")
                        + "&type=1&offset=0&limit=10";
                Map<String, String> hd = new HashMap<String, String>();
                hd.put("User-Agent", "Mozilla/5.0");
                hd.put("Referer", "https://music.163.com/");
                String text = httpGetString(url, hd, timeout);
                checkActive(seq, deadline);
                JSONObject root = new JSONObject(text);
                JSONObject res = root.optJSONObject("result");
                JSONArray songs = res != null ? res.optJSONArray("songs") : null;
                if (songs == null || songs.length() == 0) continue;
                for (int i = 0; i < songs.length(); i++) {
                    JSONObject s = songs.optJSONObject(i);
                    if (s == null) continue;
                    String name = s.optString("name", "");
                    JSONArray arts = s.optJSONArray("artists");
                    StringBuilder sb = new StringBuilder();
                    if (arts != null) {
                        for (int k = 0; k < arts.length(); k++) {
                            JSONObject a = arts.optJSONObject(k);
                            if (a != null) { if (sb.length() > 0) sb.append("/"); sb.append(a.optString("name", "")); }
                        }
                    }
                    long durSec = Math.round(s.optLong("duration", 0) / 1000.0);
                    int sc = scoreCandidate(name, sb.toString(), durSec, m.title, m.artist, wantDurSec);
                    if (sc > bestScore) { bestScore = sc; bestId = String.valueOf(s.optLong("id", 0)); bestDesc = name + " - " + sb; }
                }
                if (bestId != null && !bestId.equals("0") && bestScore >= 115) break;
            } catch (ResolveAbort a) {
                throw a;
            } catch (Throwable t) {
                Log.w(TAG, "wy search q#" + qi + " err for " + m.title + ": " + t.getMessage());
            }
        }
        if (bestId == null || bestId.equals("0") || bestScore < 115) {
            throw new Exception("网易未找到精确原唱(score=" + bestScore + ")");
        }
        Log.i(TAG, "WY matched " + bestDesc + " id=" + bestId + " score=" + bestScore);
        Exception lastE = null;
        for (String q : new String[]{"320k", "128k"}) {
            for (int retry = 0; retry < 2; retry++) {
                checkActive(seq, deadline);
                try {
                    JSONObject mi = new JSONObject();
                    mi.put("id", bestId);
                    mi.put("songmid", bestId);
                    mi.put("name", m.title);
                    mi.put("singer", m.artist == null ? "" : m.artist);
                    String u = callLx("wy", "musicUrl", q, mi, q.equals("320k") ? 7 : 5, seq, deadline);
                    if (isGoodHttpUrl(u) && probePlayableUrl(u, URL_PROBE_TIMEOUT_MS)) return u;
                } catch (ResolveAbort a) {
                    throw a;
                } catch (Throwable t) {
                    lastE = new Exception(t.getMessage());
                    Log.w(TAG, "wy " + q + " resolve err id=" + bestId + " r#" + retry + ": " + t.getMessage());
                    try { Thread.sleep(400); } catch (InterruptedException ignored) {}
                }
            }
        }
        if (lastE != null) throw new Exception(lastE.getMessage());
        return null;
    }

    /** 新增统一拦截入口：BasePlaylistController.a(String url, String audioId) 调用 */
    public static boolean onPlaylistPlay(final Object controller, final String url, final String audioId) {
        try {
            initIfNeeded();
            if (controller == null || url == null || !url.startsWith("http")) return false;
            startStatusThreadIfNeeded();
            final Object player = findAudioPlayerObj(controller);
            if (player == null) {
                Log.w(TAG, "Cannot find AudioPlayer field on controller " + controller.getClass().getSimpleName());
                return false;
            }

            // 立即静音暂停原试听流，防止解析期间试听片段外放或触发计时
            try { audioPlayerIf().getMethod("pause").invoke(player); } catch (Throwable ignored) {}

            final String origUrl = url;
            final int seq = playSeq.incrementAndGet();
            sResolvedTitle = "";
            sResolvedArtist = "";
            sResolvedVia = "";
            sResolvedId = "";
            sResolvedAlbum = "";
            sResolvedAlbumId = "";
            sResolvedCover = "";

            workPool.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        Meta meta = null;
                        for (int i = 0; i < 40; i++) {
                            if (seq != playSeq.get()) {
                                Log.i(TAG, "PlaylistPlay cancelled before resolve #" + i);
                                return;
                            }
                            meta = findMetaByAudioId(controller, audioId, origUrl);
                            if (meta != null && meta.title != null && meta.title.trim().length() > 0) break;
                            try { Thread.sleep(250); } catch (InterruptedException ie) { break; }
                        }
                        if (seq != playSeq.get()) return;

                        if (meta == null || meta.title == null || meta.title.trim().length() == 0) {
                            if (isTrialUrl(origUrl)) {
                                Log.e(TAG, "PlaylistPlay no metadata for audioId=" + audioId + ", REFUSE trial url, keep paused");
                                mainHandler.post(new Runnable() {
                                    @Override public void run() {
                                        if (seq == playSeq.get()) updateStatus("no_meta_paused", null, "");
                                    }
                                });
                            } else {
                                Log.w(TAG, "PlaylistPlay no metadata for audioId=" + audioId + ", fallback non-trial url");
                                mainHandler.post(new Runnable() {
                                    @Override public void run() {
                                        if (seq == playSeq.get()) finishControllerPlay(player, controller, origUrl, null, false);
                                    }
                                });
                            }
                            return;
                        }
                        if (meta.audioType != null && ("BOOKS".equalsIgnoreCase(meta.audioType) || "NEWS".equalsIgnoreCase(meta.audioType) || "STORY".equalsIgnoreCase(meta.audioType))) {
                            Log.i(TAG, "PlaylistPlay skip non-MUSIC type=" + meta.audioType + " title=" + meta.title);
                            final Meta nonMusicMeta = meta.copy();
                            mainHandler.post(new Runnable() {
                                @Override public void run() {
                                    if (seq == playSeq.get()) finishControllerPlay(player, controller, origUrl, nonMusicMeta, false);
                                }
                            });
                            return;
                        }

                        final Meta targetMeta = meta.copy();
                        if ((targetMeta.cpOrigin == null || targetMeta.cpOrigin.length() == 0) && isNetEaseUrl(origUrl)) targetMeta.cpOrigin = "wangyiyun";
                        Log.i(TAG, "Intercept playlist play: title=" + targetMeta.title + " artist=" + targetMeta.artist
                                + " cpId=" + targetMeta.cpId + " audioId=" + targetMeta.audioId + " origUrl=" + shortUrl(origUrl));
                        String resolved = null;
                        String err = null;
                        try {
                            resolved = resolveWithCache(targetMeta, seq);
                        } catch (Throwable t) {
                            err = String.valueOf(t.getMessage());
                        }
                        final String resultUrl = resolved;
                        final String resultErr = err;
                        mainHandler.post(new Runnable() {
                            @Override public void run() {
                                try {
                                    if (seq != playSeq.get()) {
                                        Log.i(TAG, "PlaylistPlay stale dropped: " + targetMeta.title);
                                        return;
                                    }
                                    if (resultUrl != null && resultUrl.length() > 0) {
                                        Log.i(TAG, "Resolved full URL for " + targetMeta.title + ": " + shortUrl(resultUrl));
                                        finishControllerPlay(player, controller, resultUrl, targetMeta, true);
                                    } else {
                                        if (isTrialUrl(origUrl) || "2".equals(targetMeta.unplayableCode)) {
                                            Log.e(TAG, "PlaylistPlay resolve failed, REFUSE trial url, keep paused. err=" + resultErr);
                                            toast("暂未找到该曲完整音源，请切下一首");
                                            updateStatus("resolve_failed_paused", targetMeta, "");
                                        } else {
                                            Log.e(TAG, "PlaylistPlay resolve failed, fallback non-trial url. err=" + resultErr);
                                            toast("音源解析失败，暂用原音源播放");
                                            finishControllerPlay(player, controller, origUrl, targetMeta, false);
                                        }
                                    }
                                } catch (Throwable t) {
                                    Log.e(TAG, "PlaylistPlay post error", t);
                                }
                            }
                        });
                    } catch (Throwable t) {
                        Log.e(TAG, "PlaylistPlay async error", t);
                    }
                }
            });
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "onPlaylistPlay outer error", t);
            return false;
        }
    }

    private static boolean isTrialUrl(String u) {
        if (u == null) return false;
        String s = u.toLowerCase();
        return s.contains(":9083") || s.contains("xiaomi.com") || s.contains("126.net") || s.contains("music.163.com")
                || s.contains("qqmusic.qq.com") || s.contains("tc.qq.com") || s.contains("qqmusic");
    }

    private static Meta findMetaByAudioId(Object controller, String audioId, String origUrl) {
        // 语音点播 AudioItemListController 优先从 b 列表(AudioItemV1)+d map(AudioInfo)+e map(PlayInfoItem) 毫秒级提取
        for (int t = 0; t < 25; t++) {
            try {
                Meta am = findMetaFromAudioItemList(controller, audioId, origUrl);
                if (am != null && am.title != null && am.title.trim().length() > 0) {
                    if (am.audioId == null || am.audioId.length() == 0) am.audioId = audioId;
                    if (audioId != null) metaMap.put(audioId, am.copy());
                    Log.i(TAG, "Found meta from AudioItemV1/AudioInfo aid=" + audioId + " title=" + am.title + " artist=" + am.artist + " cpId=" + am.cpId + " unplay=" + am.unplayableCode);
                    return am;
                }
                if (t == 0) Log.i(TAG, "meta not ready on first probe, audioId=" + audioId + ", will poll up to 5s");
            } catch (Throwable ignored) {}
            if (t > 0 || t < 24) {
                try {
                    Class<?> tdCls = Class.forName("com.xiaomi.micolauncher.api.model.Remote$Response$TrackData");
                    Field tf = findFieldInHierarchy(controller.getClass(), "trackDataList");
                    if (tf != null) {
                        tf.setAccessible(true);
                        java.util.List list = (java.util.List) tf.get(controller);
                        if (list != null) {
                            for (Object item : list) {
                                if (item == null) continue;
                                String itemAid = strField(item, "audioID");
                                if (audioId != null && audioId.equals(itemAid)) {
                                    Meta m = metaFromObject(item);
                                    if (m != null && m.title != null && m.title.trim().length() > 0) return m;
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
            if (t == 24) break;
            try { Thread.sleep(200); } catch (InterruptedException e) { break; }
        }
        if (audioId != null && audioId.length() > 0) {
            Meta cached = metaMap.get(audioId);
            if (cached != null && cached.title != null && cached.title.length() > 0) return cached.copy();
        }
        // 最后才考虑 LocalPlayerManager（放宽 audioId 强校验仅限 title 非空且 pds 非空）
        try {
            Class<?> lpmCls = Class.forName("com.xiaomi.micolauncher.skills.music.controller.LocalPlayerManager");
            Object lpm = lpmCls.getMethod("getInstance").invoke(null);
            Object pd = lpmCls.getMethod("getCurrentPlayingData").invoke(lpm);
            if (pd != null) {
                Meta m = metaFromObject(pd);
                if (m != null && m.title != null && m.title.trim().length() > 0) {
                    if (audioId == null || m.audioId == null || m.audioId.equals(audioId)) return m;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Field findFieldInHierarchy(Class<?> cls, String name) {
        Class<?> c = cls;
        while (c != null) {
            try { return c.getDeclaredField(name); } catch (NoSuchFieldException e) { c = c.getSuperclass(); }
        }
        return null;
    }

    private static String getAudioIdOfItem(Object item) {
        if (item == null) return null;
        try {
            Object iid = item.getClass().getMethod("getItemId").invoke(item);
            if (iid != null) {
                Object aid = iid.getClass().getMethod("getAudioId").invoke(iid);
                if (aid != null) return String.valueOf(aid);
            }
        } catch (Throwable ignored) {}
        try {
            Object iid = getFieldVal(item, "item_id");
            if (iid != null) return strField(iid, "audio_id");
        } catch (Throwable ignored) {}
        return strField(item, "audio_id");
    }

    private static Meta findMetaFromAudioItemList(Object controller, String audioId, String origUrl) {
        try {
            Field bf = findFieldInHierarchy(controller.getClass(), "b");
            if (bf == null) return null;
            bf.setAccessible(true);
            Object bObj = bf.get(controller);
            if (!(bObj instanceof java.util.List)) return null;
            java.util.List bList = (java.util.List) bObj;
            if (bList.isEmpty()) return null;

            Object matched = null;
            String matchedAid = null;
            for (Object it : bList) {
                String ia = getAudioIdOfItem(it);
                if (audioId != null && audioId.length() > 0 && audioId.equals(ia)) { matched = it; matchedAid = ia; break; }
            }
            if (matched == null && origUrl != null && origUrl.length() > 0) {
                for (Object it : bList) {
                    try {
                        Object st = it.getClass().getMethod("getStream").invoke(it);
                        String su = st == null ? null : strField(st, "url");
                        if (origUrl.equals(su)) { matched = it; matchedAid = getAudioIdOfItem(it); break; }
                    } catch (Throwable ignored) {}
                }
            }
            if (matched == null) {
                int idx = 0;
                try { idx = (Integer) controller.getClass().getMethod("getCurrentIndex").invoke(controller); } catch (Throwable ignored) {}
                if (idx < 0 || idx >= bList.size()) idx = 0;
                matched = bList.get(idx);
                matchedAid = getAudioIdOfItem(matched);
            }

            java.util.Map dMap = null, eMap = null;
            try { Object o = getFieldVal(controller, "d"); if (o instanceof java.util.Map) dMap = (java.util.Map) o; } catch (Throwable ignored) {}
            try { Object o = getFieldVal(controller, "e"); if (o instanceof java.util.Map) eMap = (java.util.Map) o; } catch (Throwable ignored) {}
            Object audioInfo = (dMap != null && matchedAid != null) ? dMap.get(matchedAid) : null;
            Object playInfoItem = (eMap != null && matchedAid != null) ? eMap.get(matchedAid) : null;

            Meta m = mergeMeta(metaFromAny(audioInfo), mergeMeta(metaFromAny(playInfoItem), metaFromAny(matched)));
            if (m != null && (m.artist == null || m.artist.length() == 0) && playInfoItem != null) {
                try {
                    String js = (String) Class.forName("com.xiaomi.ai.api.common.APIUtils").getMethod("toJsonString", Object.class).invoke(null, playInfoItem);
                    JSONObject jo = new JSONObject(js);
                    JSONObject to = jo.optJSONObject("title");
                    if (to != null) { String sub = to.optString("sub_title", ""); if (sub.length() > 0) m.artist = sub; }
                } catch (Throwable ignored) {}
            }
            if (m != null) {
                m.audioId = matchedAid != null ? matchedAid : audioId;
                if (m.cpOrigin == null || m.cpOrigin.length() == 0) m.cpOrigin = "voice";
                if (m.audioType == null || m.audioType.length() == 0) m.audioType = "MUSIC";
            }
            return m;
        } catch (Throwable t) {
            Log.w(TAG, "findMetaFromAudioItemList err: " + t);
            return null;
        }
    }

    private static Meta mergeMeta(Meta a, Meta b) {
        if (a == null) return b == null ? null : b.copy();
        Meta r = a.copy();
        if (b != null) {
            if ((r.title == null || r.title.length() == 0) && b.title != null) r.title = b.title;
            if ((r.artist == null || r.artist.length() == 0) && b.artist != null) r.artist = b.artist;
            if ((r.cpId == null || r.cpId.length() == 0) && b.cpId != null) r.cpId = b.cpId;
            if ((r.cpOrigin == null || r.cpOrigin.length() == 0) && b.cpOrigin != null) r.cpOrigin = b.cpOrigin;
            if ((r.duration == null || r.duration.length() == 0) && b.duration != null) r.duration = b.duration;
            if ((r.unplayableCode == null || r.unplayableCode.length() == 0) && b.unplayableCode != null) r.unplayableCode = b.unplayableCode;
            if (r.vip == null && b.vip != null) r.vip = b.vip;
        }
        return r;
    }

    private static String cleanKey(String k) {
        return k == null ? "" : k.toLowerCase().replace("_", "").replace("-", "");
    }

    private static Meta metaFromJsonRecursive(Object node, int depth) {
        if (node == null || depth > 5) return null;
        if (node instanceof org.json.JSONArray) {
            org.json.JSONArray arr = (org.json.JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                Meta r = metaFromJsonRecursive(arr.opt(i), depth + 1);
                if (r != null && (r.title != null || r.artist != null)) return r;
            }
            return null;
        }
        if (!(node instanceof JSONObject)) return null;
        JSONObject jo = (JSONObject) node;
        Meta m = new Meta();
        String artistNameCandidate = null;
        java.util.Iterator<String> keys = jo.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            String ck = cleanKey(k);
            Object val = jo.opt(k);
            if (val == null || JSONObject.NULL.equals(val)) continue;
            if (val instanceof String || val instanceof Number) {
                String sv = String.valueOf(val).trim();
                if (sv.length() == 0) continue;
                if (ck.equals("title") || ck.equals("songname") || ck.equals("audioname") || ck.equals("musicname")) {
                    if (m.title == null) m.title = sv;
                } else if (ck.equals("maintitle")) {
                    if (m.title == null) m.title = sv;
                } else if (ck.equals("subtitle")) {
                    if (m.artist == null) m.artist = sv;
                } else if (ck.equals("artist") || ck.equals("artistname") || ck.equals("singer") || ck.equals("singername")) {
                    if (m.artist == null) m.artist = sv;
                } else if (ck.equals("cpid") || ck.equals("cpidstr")) {
                    if (m.cpId == null) m.cpId = sv;
                } else if (ck.equals("cporigin")) {
                    if (m.cpOrigin == null) m.cpOrigin = sv;
                } else if (ck.equals("cpname") || ck.equals("cpdisplayname")) {
                    if (m.cpOrigin == null) m.cpOrigin = sv;
                } else if (ck.equals("duration") || ck.equals("durationinms") || ck.equals("interval")) {
                    if (m.duration == null) {
                        long v = val instanceof Number ? ((Number) val).longValue() : 0;
                        if (ck.equals("durationinms") || v > 5000) v = v / 1000;
                        if (v > 0) m.duration = String.valueOf(v);
                    }
                } else if (ck.equals("unplayablecode")) {
                    if (m.unplayableCode == null) m.unplayableCode = sv;
                } else if (ck.equals("vip") || ck.equals("isvip")) {
                    if (m.vip == null) m.vip = sv;
                } else if (ck.equals("audioid") && (m.audioId == null)) {
                    m.audioId = sv;
                }
            } else if (val instanceof JSONObject || val instanceof org.json.JSONArray) {
                if (ck.equals("artist") || ck.equals("artists") || ck.equals("singer")) {
                    Meta sub = metaFromJsonRecursive(val, depth + 1);
                    if (m.artist == null) {
                        if (sub != null && sub.title != null) m.artist = sub.title;
                        else if (val instanceof JSONObject) {
                            String nm = ((JSONObject) val).optString("name", "");
                            if (nm.length() > 0) m.artist = nm;
                        }
                    }
                } else if (ck.equals("title")) {
                    Meta sub = metaFromJsonRecursive(val, depth + 1);
                    if (sub != null) {
                        if (m.title == null && sub.title != null) m.title = sub.title;
                        if (m.artist == null && sub.artist != null) m.artist = sub.artist;
                    }
                } else if (ck.equals("text") || ck.equals("itemid") || ck.equals("cp") || ck.equals("provider")) {
                    if (ck.equals("itemid")) {
                        JSONObject ij = (JSONObject) val;
                        String ia = ij.optString("audio_id", ij.optString("audioId", ""));
                        if (m.audioId == null && ia.length() > 0) m.audioId = ia;
                        Object cp = ij.opt("cp");
                        if (cp instanceof JSONObject) {
                            String cid = ((JSONObject) cp).optString("id", "");
                            String cn = ((JSONObject) cp).optString("name", ((JSONObject) cp).optString("chinese_name", ""));
                            if (m.cpId == null && cid.length() > 0) m.cpId = cid;
                            if (m.cpOrigin == null && cn.length() > 0) m.cpOrigin = cn;
                        }
                    }
                    Meta sub = metaFromJsonRecursive(val, depth + 1);
                    if (sub != null) {
                        if (m.title == null && sub.title != null) m.title = sub.title;
                        if (m.artist == null && sub.artist != null) m.artist = sub.artist;
                    }
                }
            }
        }
        if (m.title == null) {
            // 没有明确 title 时，递归在常见子容器（如 result/song/data）里再找
            java.util.Iterator<String> it2 = jo.keys();
            while (it2.hasNext()) {
                Object v = jo.opt(it2.next());
                if (v instanceof JSONObject || v instanceof org.json.JSONArray) {
                    Meta sub = metaFromJsonRecursive(v, depth + 1);
                    if (sub != null && sub.title != null) { m = mergeMeta(sub, m); break; }
                }
            }
        }
        return m;
    }

    private static Field playCls_get() throws Exception {
        return Class.forName("com.xiaomi.ai.api.AudioPlayer$Play").getDeclaredField("audio_type");
    }

    private static Meta metaFromAny(Object obj) {
        if (obj == null) return null;
        Meta base = metaFromObject(obj);
        if (base != null) {
            if (base.title != null && (base.title.contains("@") || base.title.startsWith("com.xiaomi."))) base.title = null;
            if (base.artist != null && (base.artist.contains("@") || base.artist.startsWith("com.xiaomi."))) base.artist = null;
        }
        if (base != null && base.title != null && base.title.length() > 0 && base.artist != null && base.artist.length() > 0) {
            if (base.unplayableCode == null && obj.getClass().getName().contains("AudioInfo")) {
                // 保持 AudioInfo 原始 unplayableCode 字段（如有）
            }
            return base;
        }
        try {
            String js = (String) Class.forName("com.xiaomi.ai.api.common.APIUtils").getMethod("toJsonString", Object.class).invoke(null, obj);
            if (js != null && js.length() > 0) {
                JSONObject jo = new JSONObject(js);
                Meta jm = metaFromJsonRecursive(jo, 0);
                return mergeMeta(base, jm);
            }
        } catch (Throwable t) {
            Log.w(TAG, "metaFromAny json err: " + t.getMessage());
        }
        return base;
    }

    private static volatile Object sPlayer;
    private static volatile String sStage = "init";
    private static volatile String sResolvedUrl = "";
    private static volatile String sResolvedTitle = "";
    private static volatile String sResolvedArtist = "";
    private static volatile String sResolvedVia = "";
    private static volatile String sResolvedId = "";
    private static volatile String sResolvedAlbum = "";
    private static volatile String sResolvedAlbumId = "";
    private static volatile String sResolvedCover = "";
    private static volatile Meta sMeta;
    private static volatile boolean sStatusThreadStarted = false;
    private static volatile long sPosMs = -1;
    private static volatile long sDurMs = -1;

    private static void updateStatus(String stage, Meta m, String url) {
        sStage = stage;
        if (m != null) sMeta = m.copy();
        if (url != null) sResolvedUrl = url;
        startStatusThreadIfNeeded();
    }

    private static void rememberResolvedPick(String audioId, String title, String artist, String via, String songId) {
        sResolvedTitle = title == null ? "" : title;
        sResolvedArtist = artist == null ? "" : artist;
        sResolvedVia = via == null ? "" : via;
        sResolvedId = songId == null ? "" : songId;
        try {
            if (audioId != null && audioId.length() > 0) {
                if (lyricRefs.size() > 200) lyricRefs.clear();
                LyricRef ref = new LyricRef(sResolvedTitle, sResolvedArtist, sResolvedVia, sResolvedId);
                lyricRefs.put(audioId, ref);
                // 注意：rememberResolvedPick 只会在解析线程/工作线程调用；在这里预取歌词，
                // 避免 LrcCache.getLrcRow 在主线程发网络请求。
                prefetchLyrics(audioId, ref);
            }
        } catch (Throwable ignored) {}
    }

    private static void setResolvedAlbumFrom(KwBest kb) {
        if (kb == null) {
            sResolvedAlbum = "";
            sResolvedAlbumId = "";
            sResolvedCover = "";
        } else {
            sResolvedAlbum = kb.album == null ? "" : kb.album;
            sResolvedAlbumId = kb.albumId == null ? "" : kb.albumId;
            sResolvedCover = kb.cover == null ? "" : kb.cover;
        }
    }

    // ===================== v8.9.5+: 同步歌词（Kuwo 优先，Kugou 兜底） =====================
    // LrcCache.getLrcRow 会在主线程先被调用（RxJava 的 subscribeOn 还没生效），所以本方法只能读内存缓存；
    // 真正的歌词网络请求已在解析工作线程里由 prefetchLyrics 完成。
    public static String getLrcText(String audioId) {
        if (audioId == null || audioId.length() == 0) return null;
        try {
            String cached = lyricCache.get(audioId);
            if (cached == null) return null;
            return cached.length() == 0 ? null : cached;
        } catch (Throwable t) {
            Log.w(TAG, "getLrcText err: " + t);
            return null;
        }
    }

    private static void prefetchLyrics(String audioId, LyricRef ref) {
        try {
            if (audioId == null || audioId.length() == 0 || ref == null) return;
            String cached = lyricCache.get(audioId);
            if (cached != null) return;
            long deadline = System.currentTimeMillis() + 4500L;
            String lrc = fetchLyricsForRef(ref, deadline);
            if (lyricCache.size() > 200) lyricCache.clear();
            lyricCache.put(audioId, lrc == null ? "" : lrc);
            if (lrc != null) {
                Log.i(TAG, "Lyrics ready for " + audioId + ": " + ref.title + " - " + ref.artist + " via " + ref.via + " len=" + lrc.length());
            } else {
                Log.w(TAG, "Lyrics not found for " + ref.title + " - " + ref.artist + " via " + ref.via);
            }
        } catch (Throwable t) {
            Log.w(TAG, "prefetchLyrics err: " + t);
        }
    }

    private static String fetchLyricsForRef(LyricRef ref, long deadline) {
        if (ref == null) return null;
        String lrc = null;
        if ("kuwo".equals(ref.via) && ref.songId != null && ref.songId.length() > 0) {
            try {
                lrc = fetchKuwoLrc(ref.songId, deadline);
            } catch (Throwable t) {
                Log.w(TAG, "Kuwo lyric err: " + t.getMessage());
            }
            if (lrc != null) return lrc;
        }
        // Kuwo 歌词接口对部分歌曲返回空，用 Kugou 同曲 LRC 兜底。
        try {
            if (remainingMs(deadline) < 300) return null;
            String hash = null;
            if ("kugou".equals(ref.via) && ref.songId != null && ref.songId.length() >= 16) hash = ref.songId;
            if (hash == null) {
                long searchDeadline = Math.min(deadline, System.currentTimeMillis() + 2500L);
                KgCand kg = searchKugouByClean(ref.title, ref.artist, 0L, -1, searchDeadline);
                if (kg != null) hash = kg.hash;
            }
            if (hash != null) lrc = fetchKugouLrc(hash, deadline);
        } catch (Throwable t) {
            Log.w(TAG, "Kugou lyric err: " + t.getMessage());
        }
        return lrc;
    }

    private static String fetchKuwoLrc(String rid, long deadline) throws Exception {
        Map<String, String> hd = new HashMap<String, String>();
        hd.put("User-Agent", "Mozilla/5.0 (Linux; Android 12)");
        hd.put("Referer", "https://m.kuwo.cn/");
        String txt = null;
        Exception last = null;
        for (String scheme : new String[]{"https://", "http://"}) {
            try {
                int timeout = Math.min(1800, remainingMs(deadline));
                if (timeout < 250) break;
                txt = httpGetString(scheme + "m.kuwo.cn/newh5/singles/songinfoandlrc?musicId=" + enc(rid) + "&httpsStatus=1", hd, timeout);
                if (txt != null && txt.contains("\"lrclist\"")) break;
            } catch (Throwable t) {
                last = (t instanceof Exception) ? (Exception) t : new Exception(t.getMessage());
            }
        }
        if (txt == null || !txt.contains("\"lrclist\"")) {
            if (last != null) throw last;
            return null;
        }
        JSONObject root = new JSONObject(txt);
        JSONObject data = root.optJSONObject("data");
        JSONArray list = data == null ? null : data.optJSONArray("lrclist");
        if (list == null || list.length() == 0) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.optJSONObject(i);
            if (o == null) continue;
            String time = o.optString("time", "");
            String line = o.optString("lineLyric", "");
            double sec;
            try { sec = Double.parseDouble(time.trim()); } catch (Throwable t) { continue; }
            long ms = Math.round(sec * 1000.0);
            long mm = ms / 60000L, ss = (ms % 60000L) / 1000L, cs = (ms % 1000L) / 10L;
            sb.append('[').append(pad2(mm)).append(':').append(pad2(ss)).append('.').append(pad2(cs)).append(']').append(line).append('\n');
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    private static String pad2(long n) {
        return n < 10 ? ("0" + n) : String.valueOf(n);
    }

    private static String fetchKugouLrc(String hash, long deadline) throws Exception {
        Map<String, String> hd = new HashMap<String, String>();
        hd.put("User-Agent", "Mozilla/5.0 (Linux; Android 12)");
        int t1 = Math.min(1800, remainingMs(deadline));
        if (t1 < 250) return null;
        String stxt = httpGetString("https://krcs.kugou.com/search?ver=1&man=yes&client=mobi&keyword=&duration=&hash=" + enc(hash), hd, t1);
        JSONObject sroot = new JSONObject(stxt);
        JSONArray cands = sroot.optJSONArray("candidates");
        if (cands == null || cands.length() == 0) return null;
        JSONObject cand = cands.optJSONObject(0);
        if (cand == null) return null;
        String id = cand.optString("id", "");
        String access = cand.optString("accesskey", "");
        if (id.length() == 0 || access.length() == 0) return null;
        int t2 = Math.min(2200, remainingMs(deadline));
        if (t2 < 250) return null;
        String dtxt = httpGetString("http://lyrics.kugou.com/download?ver=1&client=pc&id=" + enc(id) + "&accesskey=" + enc(access) + "&fmt=lrc&charset=utf8", hd, t2);
        JSONObject droot = new JSONObject(dtxt);
        String content = droot.optString("content", "");
        if (content.length() == 0) return null;
        byte[] raw = Base64.decode(content, Base64.DEFAULT);
        String lrc = new String(raw, StandardCharsets.UTF_8);
        if (lrc.startsWith("\uFEFF")) lrc = lrc.substring(1);
        if (lrc.indexOf('[') < 0 || lrc.indexOf(']') < 0) return null;
        return lrc;
    }

    private static synchronized void startStatusThreadIfNeeded() {
        if (sStatusThreadStarted) return;
        sStatusThreadStarted = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (true) {
                    try {
                        final Object p0 = sPlayer;
                        mainHandler.post(new Runnable() {
                            @Override public void run() {
                                try {
                                    if (p0 != null) {
                                        sPosMs = ((Number) audioPlayerIf().getMethod("getCurrentPosition").invoke(p0)).longValue();
                                        sDurMs = ((Number) audioPlayerIf().getMethod("getDuration").invoke(p0)).longValue();
                                    }
                                } catch (Throwable ignored) {}
                            }
                        });
                        Thread.sleep(2000);
                        JSONObject o = new JSONObject();
                        o.put("ts", System.currentTimeMillis());
                        o.put("stage", sStage);
                        o.put("resolvedUrl", sResolvedUrl == null ? "" : sResolvedUrl);
                        Meta m = sMeta;
                        if (m != null) {
                            o.put("title", m.title == null ? "" : m.title);
                            o.put("artist", m.artist == null ? "" : m.artist);
                            o.put("audioId", m.audioId == null ? "" : m.audioId);
                            o.put("cpId", m.cpId == null ? "" : m.cpId);
                            o.put("cpOrigin", m.cpOrigin == null ? "" : m.cpOrigin);
                            o.put("metaDuration", m.duration == null ? "" : m.duration);
                            o.put("vip", m.vip == null ? "" : m.vip);
                            o.put("unplayableCode", m.unplayableCode == null ? "" : m.unplayableCode);
                        }
                        o.put("resolvedTitle", sResolvedTitle == null ? "" : sResolvedTitle);
                        o.put("resolvedArtist", sResolvedArtist == null ? "" : sResolvedArtist);
                        o.put("resolvedVia", sResolvedVia == null ? "" : sResolvedVia);
                        o.put("resolvedAlbum", sResolvedAlbum == null ? "" : sResolvedAlbum);
                        o.put("resolvedAlbumId", sResolvedAlbumId == null ? "" : sResolvedAlbumId);
                        o.put("resolvedCover", sResolvedCover == null ? "" : sResolvedCover);
                        Object p = sPlayer;
                        if (p != null) {
                            try { o.put("isPlaying", audioPlayerIf().getMethod("isPlaying").invoke(p)); } catch (Throwable ignored) {}
                            o.put("positionMs", sPosMs);
                            o.put("playerDurationMs", sDurMs);
                        }
                        Object ctx = getApplicationContext();
                        if (ctx != null) {
                            java.io.File dir = ((android.content.Context) ctx).getFilesDir();
                            java.io.File f = new java.io.File(dir, "lx_status.json");
                            java.io.FileOutputStream fos = new java.io.FileOutputStream(f, false);
                            fos.write(o.toString().getBytes("UTF-8"));
                            fos.close();
                        }
                    } catch (Throwable ignored) {}
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private static void finishControllerPlay(Object player, Object controller, String targetUrl, Meta m, boolean resolved) {
        sPlayer = player;
        if (resolved) applyResolvedDisplay(controller, m);
        updateStatus(resolved ? "playing_resolved" : "playing_fallback_orig", m, targetUrl);
        playOnPlayer(player, targetUrl);
        try {
            controller.getClass().getMethod("sendMetadata").invoke(controller);
        } catch (Throwable ignored) {}
        try {
            Method dm = findMethodInHierarchy(controller.getClass(), "d", new Class<?>[]{int.class});
            if (dm != null) { dm.setAccessible(true); dm.invoke(controller, 1); }
        } catch (Throwable ignored) {}
        try {
            Method nm = findMethodInHierarchy(controller.getClass(), "n", new Class<?>[0]);
            if (nm != null) { nm.setAccessible(true); nm.invoke(controller); }
        } catch (Throwable ignored) {}
    }

    private static void setField(Object obj, String name, String value) {
        if (obj == null || value == null) return;
        Field f = findFieldInHierarchy(obj.getClass(), name);
        if (f == null) return;
        try {
            f.setAccessible(true);
            f.set(obj, value);
        } catch (Throwable ignored) {}
    }

    /**
     * 把解析出的正主原唱歌名/歌手回写到当前 TrackData。
     * UI（PlayerMainFragment）的标题/歌手来自 controller.getPlayingData() → trackDataList.get(index)，
     * 只改 sResolved* 不够；必须在 sendMetadata() 之前把列表条目的 title/artist 改掉，界面才会显示原唱名字。
     */
    private static void applyResolvedDisplay(Object controller, Meta requested) {
        try {
            if (controller == null) return;
            String newTitle = sResolvedTitle == null ? "" : sResolvedTitle;
            String newArtist = sResolvedArtist == null ? "" : sResolvedArtist;
            if (newTitle.length() == 0 && newArtist.length() == 0) return;
            Field tf = findFieldInHierarchy(controller.getClass(), "trackDataList");
            if (tf == null) return;
            tf.setAccessible(true);
            Object o = tf.get(controller);
            if (!(o instanceof java.util.List)) return;
            java.util.List list = (java.util.List) o;
            Object target = null;
            if (requested != null && requested.audioId != null && requested.audioId.length() > 0) {
                for (int i = 0; i < list.size(); i++) {
                    Object it = list.get(i);
                    if (it != null && requested.audioId.equals(strField(it, "audioID"))) { target = it; break; }
                }
            }
            if (target == null && requested != null && requested.title != null) {
                for (int i = 0; i < list.size(); i++) {
                    Object it = list.get(i);
                    if (it == null) continue;
                    if (requested.title.equals(strField(it, "title"))) { target = it; break; }
                }
            }
            if (target == null) {
                int idx = -1;
                try { idx = ((Number) controller.getClass().getMethod("getCurrentIndex").invoke(controller)).intValue(); } catch (Throwable ignored) {}
                if (idx < 0 || idx >= list.size()) idx = 0;
                if (list.size() > 0) target = list.get(idx);
            }
            if (target == null) return;
            if (newTitle.length() > 0) setField(target, "title", newTitle);
            if (newArtist.length() > 0) setField(target, "artist", newArtist);
            String newAlbum = sResolvedAlbum == null ? "" : sResolvedAlbum;
            String newAlbumId = sResolvedAlbumId == null ? "" : sResolvedAlbumId;
            String newCover = sResolvedCover == null ? "" : sResolvedCover;
            if (newAlbum.length() > 0) {
                setField(target, "album", newAlbum);
                // PlayingData.from(TrackData) 用 cpAlbumId 作为 albumGlobalID
                if (newAlbumId.length() > 0) setField(target, "cpAlbumId", newAlbumId);
            }
            if (newAlbumId.length() > 0) setField(target, "albumId", newAlbumId);
            if (newCover.length() > 0) setField(target, "cover", newCover);
            Log.i(TAG, "Display metadata updated on TrackData: " + newTitle + " - " + newArtist
                    + " | album=" + newAlbum + " (" + newAlbumId + ") cover=" + shortUrl(newCover));
        } catch (Throwable t) {
            Log.w(TAG, "applyResolvedDisplay err: " + t);
        }
    }

    private static Method findMethodInHierarchy(Class<?> cls, String name, Class<?>[] params) {
        Class<?> c = cls;
        while (c != null) {
            try { return c.getDeclaredMethod(name, params); }
            catch (NoSuchMethodException e) { c = c.getSuperclass(); }
        }
        return null;
    }

    // 测试用命令触发器：仅当 shell/root 写入 /data/local/tmp/lx_play_cmd.json（{"audioIds":[...]}）时触发官方语音点播链
    private static volatile boolean testWatcherStarted = false;
    private static volatile String lastTriggerJson = "";
    private static Object testAilCtrl = null;
    private static Object testSharedPlayer = null;
    private static synchronized void startTestWatcher() {
        if (testWatcherStarted) return;
        testWatcherStarted = true;
        Thread th = new Thread(new Runnable() {
            @Override public void run() {
                java.io.File f = new java.io.File("/data/local/tmp/lx_play_cmd.json");
                while (true) {
                    try {
                        if (f.exists() && f.length() > 0) {
                            byte[] buf = new byte[(int) f.length()];
                            java.io.FileInputStream in = new java.io.FileInputStream(f);
                            int off = 0;
                            while (off < buf.length) {
                                int r = in.read(buf, off, buf.length - off);
                                if (r < 0) break;
                                off += r;
                            }
                            in.close();
                            final String json = new String(buf, 0, off, "UTF-8").trim();
                            if (json.length() > 0 && !json.equals(lastTriggerJson)) {
                                lastTriggerJson = json;
                                execOfficialPlayCmd(json, 0);
                            }
                        }
                    } catch (Throwable ignored) {}
                    try { Thread.sleep(1200); } catch (InterruptedException ignored) {}
                }
            }
        });
        th.setDaemon(true);
        th.start();
    }

    private static void execOfficialPlayCmd(final String json, final int retry) {
        mainHandler.post(new Runnable() {
            @Override public void run() {
                try {
                    org.json.JSONObject jo = new org.json.JSONObject(json);
                    if (jo.has("voicePlayTest")) {
                        org.json.JSONArray arr = jo.getJSONArray("voicePlayTest");
                        String dialogId = "voice-sim-" + System.currentTimeMillis();
                        org.json.JSONObject out = new org.json.JSONObject();
                        try {
                            Class<?> itemIdCls = Class.forName("com.xiaomi.ai.api.AudioPlayer$ItemId");
                            Class<?> streamCls = Class.forName("com.xiaomi.ai.api.AudioPlayer$Stream");
                            Class<?> aiV1Cls = Class.forName("com.xiaomi.ai.api.AudioPlayer$AudioItemV1");
                            java.lang.reflect.Constructor<?> aiCtor = aiV1Cls.getConstructor(itemIdCls, streamCls);
                            Class<?> pbCls = Class.forName("com.xiaomi.ai.api.AudioPlayer$PlayBehavior");
                            Object replaceAll = pbCls.getField("REPLACE_ALL").get(null);
                            java.util.List items = new java.util.ArrayList();
                            java.util.List piItems = new java.util.ArrayList();

                            Class<?> titleCls = Class.forName("com.xiaomi.ai.api.Template$Title");
                            java.lang.reflect.Constructor<?> titleCtor = titleCls.getDeclaredConstructor(); titleCtor.setAccessible(true);
                            Class<?> piiCls = Class.forName("com.xiaomi.ai.api.Template$PlayInfoItem");
                            java.lang.reflect.Constructor<?> piiCtor = piiCls.getDeclaredConstructor(); piiCtor.setAccessible(true);
                            Class<?> piCls = Class.forName("com.xiaomi.ai.api.Template$PlayInfo");
                            java.lang.reflect.Constructor<?> piCtor = piCls.getDeclaredConstructor(); piCtor.setAccessible(true);
                            Field piItemsF = piCls.getDeclaredField("items"); piItemsF.setAccessible(true);
                            Field piiAidF = piiCls.getDeclaredField("audio_id"); piiAidF.setAccessible(true);
                            Field piiTitleF = piiCls.getDeclaredField("title"); piiTitleF.setAccessible(true);
                            Field mtF = titleCls.getDeclaredField("main_title"); mtF.setAccessible(true);
                            Field stF = titleCls.getDeclaredField("sub_title"); stF.setAccessible(true);
                            Class<?> optCls = Class.forName("com.xiaomi.common.Optional");
                            Object musicOpt = optCls.getMethod("of", Object.class).invoke(null, Class.forName("com.xiaomi.ai.api.Common$AudioType").getField("MUSIC").get(null));
                            Field atOptF = playCls_get(); atOptF.setAccessible(true);

                            for (int i = 0; i < arr.length(); i++) {
                                org.json.JSONObject tj = arr.getJSONObject(i);
                                String aid = tj.optString("aid", "vs_" + (System.currentTimeMillis() + i));
                                String title = tj.getString("title");
                                String artist = tj.optString("artist", "");
                                String streamUrl = tj.optString("streamUrl", "https://resource.ai.xiaomi.com/cp_resource_locator/c/v3/aibox_content_internal?audioId=" + aid);
                                Object iid = itemIdCls.getConstructor(String.class).newInstance(aid);
                                Object streamObj = streamCls.getConstructor(String.class, boolean.class, int.class, int.class).newInstance(streamUrl, false, 0, 251000);
                                items.add(aiCtor.newInstance(iid, streamObj));

                                Object tobj = titleCtor.newInstance();
                                mtF.set(tobj, title);
                                if (artist.length() > 0) stF.set(tobj, artist);
                                Object pii = piiCtor.newInstance();
                                piiAidF.set(pii, aid);
                                piiTitleF.set(pii, tobj);
                                try {
                                    Field piiAtF = piiCls.getDeclaredField("audio_type"); piiAtF.setAccessible(true);
                                    piiAtF.set(pii, musicOpt);
                                } catch (Throwable ignored) {}
                                piItems.add(pii);
                            }
                            Class<?> playCls = Class.forName("com.xiaomi.ai.api.AudioPlayer$Play");
                            Object playObj = playCls.getConstructor(pbCls, java.util.List.class).newInstance(replaceAll, items);
                            atOptF.set(playObj, musicOpt);
                            Object piObj = piCtor.newInstance();
                            piItemsF.set(piObj, piItems);
                            Class<?> mscCls = Class.forName("com.xiaomi.micolauncher.skills.music.controller.MediaSessionController");
                            Object msc = mscCls.getMethod("getInstance").invoke(null);
                            Log.i(TAG, "VoicePlayTest invoking playAudioList size=" + items.size() + " dialogId=" + dialogId);
                            mscCls.getMethod("playAudioList", String.class, playCls, piCls, String.class, boolean.class, long.class)
                                  .invoke(msc, dialogId, playObj, piObj, "music", false, 0L);
                            out.put("ok", true);
                            out.put("count", items.size());
                            out.put("dialogId", dialogId);
                        } catch (Throwable e) {
                            out.put("ok", false);
                            out.put("err", String.valueOf(e));
                            Log.e(TAG, "VoicePlayTest err", e);
                        }
                        try {
                            android.content.Context c = (android.content.Context) getApplicationContext();
                            java.io.FileWriter fw = new java.io.FileWriter(new java.io.File(c.getFilesDir(), "lx_voice_test_result.json"));
                            fw.write(out.toString()); fw.close();
                        } catch (Throwable ignored) {}
                        return;
                    }
                    if (jo.has("resolveTest")) {
                        final String rtJson = json;
                        Thread t = new Thread(new Runnable() { @Override public void run() {
                            org.json.JSONArray out = new org.json.JSONArray();
                            try {
                                org.json.JSONArray arr = new org.json.JSONObject(rtJson).getJSONArray("resolveTest");

                                String spToLoad = new org.json.JSONObject(rtJson).optString("scriptPath", "");
                                if (spToLoad != null && spToLoad.trim().length() > 0) {
                                    urlCache.clear();
                                    midCache.clear();
                                    try { hotReloadJsAndWait(spToLoad.trim()); } catch (Throwable he) { Log.e(TAG, "hotReload err", he); }
                                }

                                for (int i = 0; i < arr.length(); i++) {
                                    org.json.JSONObject tj = arr.getJSONObject(i);
                                    Meta m = new Meta();
                                    m.title = tj.optString("title");
                                    m.artist = tj.optString("artist");
                                    m.cpId = tj.optString("cpId", "");
                                    m.cpOrigin = tj.optString("cpOrigin", "");
                                    m.duration = tj.optString("dur", "");
                                    m.unplayableCode = "2";
                                    long ts = System.currentTimeMillis();
                                    org.json.JSONObject row = new org.json.JSONObject();
                                    row.put("title", m.title); row.put("artist", m.artist);
                                    // v8.8: resolveTest 可带 force 字段（如 "kg"/"mg"）只验证指定通道，不影响正常解析
                                    forceOnlySource = tj.optString("force", "");
                                    try {
                                        String u = resolveWithCache(m);
                                        row.put("ok", u != null); row.put("url", u == null ? "" : u);
                                        row.put("pickedTitle", sResolvedTitle);
                                        row.put("pickedArtist", sResolvedArtist);
                                        row.put("via", sResolvedVia);
                                        row.put("pickedAlbum", sResolvedAlbum);
                                        row.put("pickedAlbumId", sResolvedAlbumId);
                                        row.put("pickedCover", sResolvedCover);
                                    } catch (Throwable e) {
                                        row.put("ok", false); row.put("err", String.valueOf(e.getMessage()));
                                    } finally {
                                        forceOnlySource = "";
                                    }
                                    row.put("ms", System.currentTimeMillis() - ts);
                                    out.put(row);
                                    Log.i(TAG, "ResolveTest row " + i + ": " + row.toString().substring(0, Math.min(160, row.toString().length())));
                                }
                            } catch (Throwable e) { Log.e(TAG, "resolveTest err: " + e); }
                            try {
                                android.content.Context c = (android.content.Context) getApplicationContext();
                                java.io.FileWriter fw = new java.io.FileWriter(new java.io.File(c.getFilesDir(), "lx_resolve_test_result.json"));
                                fw.write(out.toString()); fw.close();
                            } catch (Throwable e2) { Log.e(TAG, "write resolve result err: " + e2); }
                        }});
                        t.start();
                        return;
                    }
                    if (jo.has("ttsTest")) {
                        org.json.JSONArray arr = jo.getJSONArray("ttsTest");
                        org.json.JSONArray out = new org.json.JSONArray();
                        for (int i = 0; i < arr.length(); i++) {
                            String txt = arr.getJSONObject(i).optString("text");
                            String url = arr.getJSONObject(i).optString("url", "");
                            org.json.JSONObject row = new org.json.JSONObject();
                            try {
                                ClassLoader cl = LxHook.class.getClassLoader();
                                Class<?> speakCls = Class.forName("com.xiaomi.ai.api.SpeechSynthesizer$Speak", true, cl);
                                Object speak = speakCls.getConstructor(String.class).newInstance(txt);
                                if (url != null && url.length() > 0) {
                                    Class<?> optCls = Class.forName("com.xiaomi.common.Optional", true, cl);
                                    Object opt = optCls.getMethod("of", Object.class).invoke(null, url);
                                    java.lang.reflect.Field uf = speakCls.getDeclaredField("url");
                                    uf.setAccessible(true);
                                    uf.set(speak, opt);
                                }
                                Class<?> insCls = Class.forName("com.xiaomi.ai.api.common.Instruction", true, cl);
                                Class<?> ihCls = Class.forName("com.xiaomi.ai.api.common.InstructionHeader", true, cl);
                                Object ih = ihCls.getConstructor().newInstance();
                                ihCls.getMethod("setDialogId", String.class).invoke(ih, "tts-diag-" + System.currentTimeMillis() + "-" + i);
                                ihCls.getMethod("setId", String.class).invoke(ih, "lxdiag-tts-" + System.currentTimeMillis() + "-" + i);
                                Object ins = insCls.getConstructor(ihCls, Object.class).newInstance(ih, speak);
                                Class<?> opCls = Class.forName("com.xiaomi.micolauncher.instruciton.impl.SpeechSynthesizerSpeakOperation", true, cl);
                                Object op = opCls.getConstructor(insCls).newInstance(ins);
                                java.lang.reflect.Method mProc = opCls.getDeclaredMethod("onProcess", boolean.class);
                                mProc.setAccessible(true);
                                Object st = mProc.invoke(op, true);
                                java.lang.reflect.Field fc = opCls.getDeclaredField("c"); fc.setAccessible(true);
                                java.lang.reflect.Field fd = opCls.getDeclaredField("d"); fd.setAccessible(true);
                                row.put("ok", true);
                                row.put("orig", txt);
                                row.put("c", String.valueOf(fc.get(op)));
                                row.put("d", String.valueOf(fd.get(op)));
                                row.put("state", String.valueOf(st));
                                Log.i(TAG, "TtsTest row ok c=" + fc.get(op) + " d=" + fd.get(op));
                            } catch (Throwable e) {
                                row.put("ok", false);
                                row.put("err", String.valueOf(e));
                                Log.e(TAG, "TtsTest err", e);
                            }
                            out.put(row);
                        }
                        try {
                            android.content.Context c = (android.content.Context) getApplicationContext();
                            java.io.FileWriter fw = new java.io.FileWriter(new java.io.File(c.getFilesDir(), "lx_tts_test_result.json"));
                            fw.write(out.toString()); fw.close();
                        } catch (Throwable ignored) {}
                        return;
                    }
                    int startIndex = jo.optInt("startIndex", 0);
                    org.json.JSONArray tracks = jo.optJSONArray("tracks");
                    org.json.JSONArray ids = tracks == null ? jo.getJSONArray("audioIds") : null;

                    android.content.Context ctx = (android.content.Context) getApplicationContext();
                    Class<?> lpmCls = Class.forName("com.xiaomi.micolauncher.skills.music.controller.LocalPlayerManager");
                    Object lpm = lpmCls.getMethod("getInstance").invoke(null);
                    Object curCtrl = lpmCls.getMethod("getPlaylistController").invoke(lpm);
                    if (curCtrl == null) throw new RuntimeException("curCtrl null");

                    Class<?> pcCls = Class.forName("com.xiaomi.micolauncher.skills.music.controller.playlist.PlaylistController");
                    Object sharedPlayer = pcCls.getMethod("getPlayer").invoke(curCtrl);
                    if (sharedPlayer == null) throw new RuntimeException("sharedPlayer null");

                    Class<?> ailCls = Class.forName("com.xiaomi.micolauncher.skills.music.controller.playlist.impl.AudioItemListController");
                    Class<?> msCls = Class.forName("android.media.session.MediaSession");
                    Object msObj = msCls.getConstructor(android.content.Context.class, String.class).newInstance(ctx, "LXBridgeMusic");
                    Object targetCtrl;
                    if (testAilCtrl != null && testSharedPlayer == sharedPlayer) {
                        targetCtrl = testAilCtrl;
                    } else {
                        targetCtrl = ailCls.getConstructor(android.content.Context.class, msCls, Class.forName("com.xiaomi.micolauncher.skills.music.controller.AudioPlayer")).newInstance(ctx, msObj, sharedPlayer);
                        testAilCtrl = targetCtrl;
                        testSharedPlayer = sharedPlayer;
                    }

                    Class<?> tdCls = Class.forName("com.xiaomi.micolauncher.api.model.Remote$Response$TrackData");
                    Field tdf = Class.forName("com.xiaomi.micolauncher.skills.music.controller.playlist.impl.BasePlaylistController").getDeclaredField("trackDataList");
                    tdf.setAccessible(true);
                    java.util.List tdList = (java.util.List) tdf.get(targetCtrl);
                    Field bf = ailCls.getDeclaredField("b");
                    bf.setAccessible(true);
                    java.util.List bList = (java.util.List) bf.get(targetCtrl);
                    if (bList == null) {
                        bList = new java.util.ArrayList();
                        bf.set(targetCtrl, bList);
                    }

                    Class<?> itemIdCls = Class.forName("com.xiaomi.ai.api.AudioPlayer$ItemId");
                    Class<?> streamCls = Class.forName("com.xiaomi.ai.api.AudioPlayer$Stream");
                    Class<?> aiV1Cls = Class.forName("com.xiaomi.ai.api.AudioPlayer$AudioItemV1");
                    java.lang.reflect.Constructor<?> aiCtor = aiV1Cls.getConstructor(itemIdCls, streamCls);

                    tdList.clear();
                    bList.clear();
                    int n = tracks != null ? tracks.length() : ids.length();
                    for (int i = 0; i < n; i++) {
                        String aid, title, artist, cpId, cpOrigin;
                        if (tracks != null) {
                            org.json.JSONObject t = tracks.getJSONObject(i);
                            aid = t.getString("aid");
                            title = t.optString("title", "");
                            artist = t.optString("artist", "");
                            cpId = t.optString("cpId", "");
                            cpOrigin = t.optString("cpOrigin", "xiaowei");
                        } else {
                            aid = ids.getString(i); title = ""; artist = ""; cpId = ""; cpOrigin = "xiaowei";
                        }
                        Object td = tdCls.newInstance();
                        tdCls.getField("audioID").set(td, aid);
                        tdCls.getField("title").set(td, title);
                        tdCls.getField("artist").set(td, artist);
                        tdCls.getField("cpID").set(td, cpId);
                        tdCls.getField("cpOrigin").set(td, cpOrigin);
                        tdCls.getField("audioType").set(td, "MUSIC");
                        tdCls.getField("vip").setInt(td, 1);
                        tdCls.getField("unplayableCode").setInt(td, 2);
                        tdList.add(td);
                        Object iid = itemIdCls.getConstructor(String.class).newInstance(aid);
                        Object streamObj = streamCls.getConstructor(String.class, boolean.class, int.class, int.class).newInstance("https://resource.ai.xiaomi.com/cp_resource_locator/c/v3/aibox_content_internal?audioId=" + aid, false, 60000, 0);
                        bList.add(aiCtor.newInstance(iid, streamObj));
                        Meta cm = metaFromObject(td);
                        if (cm != null && aid != null) metaMap.put(aid, cm);
                    }

                    Class<?> playCls = Class.forName("com.xiaomi.ai.api.AudioPlayer$Play");
                    Object playObj = playCls.getConstructor(Class.forName("com.xiaomi.ai.api.AudioPlayer$PlayBehavior"), java.util.List.class).newInstance(null, bList);
                    Field atf = playCls.getDeclaredField("audio_type");
                    atf.setAccessible(true);
                    Class<?> optCls = Class.forName("com.xiaomi.common.Optional");
                    Object musicType = Class.forName("com.xiaomi.ai.api.Common$AudioType").getField("MUSIC").get(null);
                    atf.set(playObj, optCls.getMethod("of", Object.class).invoke(null, musicType));
                    Field aF = ailCls.getDeclaredField("a");
                    aF.setAccessible(true);
                    aF.set(targetCtrl, playObj);
                    Field audioItemsF = playCls.getDeclaredField("audio_items");
                    audioItemsF.setAccessible(true);
                    audioItemsF.set(playObj, bList);
                    Log.i(TAG, "TestCmd AudioItemListController.doPlay(" + startIndex + ") size=" + bList.size());
                    Method dm = ailCls.getMethod("doPlay", int.class);
                    dm.invoke(targetCtrl, startIndex);
                } catch (Throwable t) {
                    Log.e(TAG, "TestCmd exec error", t);
                }
            }
        });
    }

    private static String searchQqSongMid(String title, String artist, String cpId) {
        try {
            String kw = title + (artist != null && artist.length() > 0 ? " " + artist : "");
            String url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?format=json&n=20&w="
                    + URLEncoder.encode(kw, "UTF-8");
            Map<String, String> headers = new HashMap<String, String>();
            headers.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; WOW64) AppleWebKit/537.36");
            headers.put("Referer", "https://y.qq.com/");
            String text = httpGetString(url, headers, 8000);
            JSONObject root = new JSONObject(text);
            JSONObject data = root.optJSONObject("data");
            if (data == null) return null;
            JSONObject song = data.optJSONObject("song");
            if (song == null) return null;
            JSONArray list = song.optJSONArray("list");
            if (list == null || list.length() == 0) return null;

            String normTitle = normalizeTitle(title);
            String firstArt = artist != null ? artist.split("[/、,，&]")[0].trim() : "";
            String fallbackMid = null;

            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) continue;
                String mid = item.optString("songmid", "");
                if (mid.length() == 0) continue;
                long songId = item.optLong("songid", -1);
                // 1) cpId 纯数字时优先精确匹配 QQ songid
                if (cpId != null && cpId.matches("\\d+") && songId > 0 && String.valueOf(songId).equals(cpId)) {
                    Log.i(TAG, "Matched exact QQ songid " + cpId + " -> songmid=" + mid);
                    return mid;
                }
                String itemTitle = item.optString("songname", "");
                String singers = item.optString("singer", "");
                JSONArray sArr = item.optJSONArray("singer");
                if (sArr != null) {
                    StringBuilder sb = new StringBuilder();
                    for (int k = 0; k < sArr.length(); k++) {
                        JSONObject so = sArr.optJSONObject(k);
                        if (so != null) {
                            if (sb.length() > 0) sb.append("/");
                            sb.append(so.optString("name", ""));
                        }
                    }
                    singers = sb.toString();
                }
                boolean titleOk = normalizeTitle(itemTitle).equals(normTitle)
                        || itemTitle.equals(title) || title.equals(itemTitle);
                boolean artistOk = firstArt.length() == 0 || singers.contains(firstArt);
                if (titleOk && artistOk && fallbackMid == null) {
                    fallbackMid = mid;
                }
            }
            if (fallbackMid != null) {
                Log.i(TAG, "Matched QQ search by title+artist -> songmid=" + fallbackMid);
                return fallbackMid;
            }
            return null;
        } catch (Throwable t) {
            Log.e(TAG, "searchQqSongMid error: " + t.getMessage());
            return null;
        }
    }

    private static boolean isMemberPromptTts(String text) {
        if (text == null) return false;
        String[] keys = {"试听版", "听全曲", "试听片段", "开通音乐会员", "开通VIP", "开通vip", "黑胶会员", "暂无合适版本", "会员听"};
        for (String k : keys) {
            if (text.contains(k)) return true;
        }
        return false;
    }

    public static boolean isAdTts(String text) {
        if (text == null) return false;
        String t = text.trim().toLowerCase();
        if (t.length() == 0) return false;
        String[] keys = {
            "试听", "会员", "vip", "听全曲", "听完整版", "完整版请", "暂无合适版本", "暂无版权", "没有版权", "版权限制",
            "无版权", "付费歌曲", "购买单曲", "开通音乐", "音乐包", "黑胶", "豪华绿钻", "付费包", "超级会员",
            "小米音响app", "小米音箱app", "打开qq音乐", "打开网易云", "听完整", "升级vip", "开通vip"
        };
        for (String k : keys) {
            if (t.contains(k)) return true;
        }
        try { return isMemberPromptTts(text); } catch (Throwable ignored) {}
        return false;
    }

    public static String cleanTts(String text) {
        if (text == null) return null;
        try {
            if (isMemberPromptTts(text)) {
                String out = "好的";
                // try to extract song name after 一起听 / 为你播放
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("(一起听|为你播放)([^，,。；;]{1,40})").matcher(text);
                if (m.find()) {
                    String tail = m.group(2);
                    // cut at version markers
                    String[] stops = {" 试听版", "试听版", " 试听", "（", "（试听"};
                    int cut = tail.length();
                    for (String s : stops) {
                        int p = tail.indexOf(s);
                        if (p > 0 && p < cut) cut = p;
                    }
                    String song = tail.substring(0, cut).replaceAll("[\\s，,、]+$", "").trim();
                    if (song.length() > 0) out = "好，" + m.group(1) + song;
                } else {
                    // e.g. "好，一起听..." not matched? fallback cut before comma if short greeting
                    int comma = text.indexOf("，");
                    if (comma > 0 && comma < 25 && !text.substring(0, comma).contains("版本")) {
                        out = text.substring(0, comma);
                    }
                }
                Log.i(TAG, "cleanTts: '" + text + "' -> '" + out + "'");
                return out;
            }
        } catch (Throwable ignored) {}
        return text;
    }

    public static String cleanTtsUrl(String origText, String url) {
        try {
            if (isMemberPromptTts(origText)) {
                Log.i(TAG, "cleanTtsUrl: ignore cloud prompt url for member prompt");
                return "";
            }
        } catch (Throwable ignored) {}
        return url;
    }

    // ===================== v8.9.8: 云端语音回复（TTS）纠错/替换 =====================
    private static final Object ttsLock = new Object();
    private static String lastTtsHandledOriginal = "";
    private static long lastTtsHandledAt = 0L;
    private static int ttsGeneration = 0;

    /**
     * 清洗云端返回的语音回复文本：会员/试听话术改为简短正面回答；播放确认中的上游翻唱歌手名去掉。
     * 仅处理明显模式，无法判断的文本原样返回。
     */
    public static String sanitizeTtsText(String text) {
        if (text == null || text.length() == 0) return text;
        try {
            if (isAdTts(text)) {
                String cleaned = cleanTts(text);
                if (cleaned == null || cleaned.trim().length() == 0 || isAdTts(cleaned)) cleaned = "没问题";
                if (cleaned.length() > 36) cleaned = cleaned.substring(0, 36);
                return cleaned;
            }
            String s = text;
            // "没问题，<错误歌手>好听的<歌名>" -> "没问题，好听的可<歌名>"
            s = s.replaceAll("([，,])\\s*[^，,。；;\\s]{1,16}?好听的", "$1好听的");
            s = s.replaceAll("([，,])\\s*[^，,。；;\\s]{1,16}?好听(?!的)", "$1好听");
            // "好，<错误歌手>的可<歌名>" -> "好，可<歌名>"
            s = s.replaceAll("^((?:好呀?|好啊|好的|没问题)[，,]\\s*)DJ[\\u4e00-\\u9fffA-Za-z0-9]{1,8}?的", "$1");
            // v8.9.10: 去掉“听/聆听/播放/欣赏 + 歌手 + 的 + 歌名”里的歌手名：
            // “没问题，一起来听<错误歌手>的<歌名>吧” -> “没问题，一起来听<歌名>吧”
            // “没问题，小爱与你一起聆听<错误歌手>的<歌名>” -> “没问题，小爱与你一起聆听<歌名>”
            // 云端报幕里的歌手来自上游翻唱元数据，解析尚未完成时无法保证正确，因此统一只说歌名。
            // 保护以“我的/你的/我们的…”等代词开头的歌名，以及单字后接“的”的情况。
            Matcher vm = Pattern.compile("(一起聆听|一起听|来听|聆听|倾听|请听|收听|欣赏|播放|为你播放)([^，,。；;的]{1,24})的").matcher(s);
            StringBuffer vsb = new StringBuffer();
            while (vm.find()) {
                String who = vm.group(2).trim();
                boolean pronoun = who.matches("^(我|你|他|她|它|我们|你们|他们|她们|咱们|大家|自己|所有人|一切)$");
                boolean usable = !pronoun && who.length() >= 2 && !who.contains("好听");
                vm.appendReplacement(vsb, Matcher.quoteReplacement(usable ? vm.group(1) : vm.group(0)));
            }
            vm.appendTail(vsb);
            s = vsb.toString();
            return s;
        } catch (Throwable t) {
            return text;
        }
    }

    public static boolean needsTtsRewrite(String text) {
        if (text == null || text.length() == 0) return false;
        try {
            if (isAdTts(text)) return true;
            String cleaned = sanitizeTtsText(text);
            return cleaned != null && !cleaned.equals(text);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 由 InstructionCapabilityImpl 在云端 Speak 文本最早到达时调用（参数是 Instruction 对象）。 */
    public static void handleEarlyTts(Object instruction) {
        try {
            if (instruction == null) return;
            Object payload = instruction.getClass().getMethod("getPayload").invoke(instruction);
            if (payload == null) return;
            String text = null;
            try {
                Object t = payload.getClass().getMethod("getText").invoke(payload);
                if (t != null) text = String.valueOf(t);
            } catch (Throwable ignored) {}
            if (text != null) onSpeakTextArrived(text);
        } catch (Throwable t) {
            Log.w(TAG, "handleEarlyTts err: " + t);
        }
    }

    /** 由 SpeechSynthesizerSpeakOperation.onProcess 作为兜底调用（与早期钩子按文本去重）。 */
    public static void handleEarlyTtsText(String text) {
        onSpeakTextArrived(text);
    }

    private static void onSpeakTextArrived(final String text) {
        if (text == null || text.length() == 0) return;
        try {
            if (mainHandler == null) mainHandler = new Handler(Looper.getMainLooper());
        } catch (Throwable t) {
            return;
        }
        final boolean bad = needsTtsRewrite(text);
        final String cleanedRaw = bad ? sanitizeTtsText(text) : text;
        final String cleaned = (cleanedRaw == null || cleanedRaw.trim().length() == 0) ? "没问题" : cleanedRaw;
        final int gen;
        synchronized (ttsLock) {
            long now = System.currentTimeMillis();
            if (bad && text.equals(lastTtsHandledOriginal) && now - lastTtsHandledAt < 5000L) return;
            gen = ++ttsGeneration;
            if (!bad) return; // 新的正常 Speak 到达：递增 generation 即取消前一坏回复的待执行替换
            lastTtsHandledOriginal = text;
            lastTtsHandledAt = now;
        }
        Log.i(TAG, "TTS rewrite: '" + trimTts(text) + "' -> '" + cleaned + "'");
        // 先静音原云端 TTS（AudioTrack 可能稍后才创建，因此连续几次 mute）
        mainHandler.post(new Runnable() {
            @Override public void run() {
                synchronized (ttsLock) { if (gen != ttsGeneration) return; }
                ttsMuteOnce();
                try {
                    Class<?> c = Class.forName("com.xiaomi.micolauncher.common.speech.SpeechManager");
                    Object sm = c.getMethod("getInstance").invoke(null);
                    c.getMethod("setSpeakingTts", String.class).invoke(sm, cleaned);
                } catch (Throwable ignored) {}
            }
        });
        for (final long delay : new long[]{50L, 120L, 220L, 360L}) {
            mainHandler.postDelayed(new Runnable() {
                @Override public void run() {
                    synchronized (ttsLock) { if (gen != ttsGeneration) return; }
                    ttsMuteOnce();
                }
            }, delay);
        }
        // 再用小米自带云端 TTS 引擎朗读清洗后的短句（与原助手同音色）
        mainHandler.postDelayed(new Runnable() {
            @Override public void run() {
                synchronized (ttsLock) { if (gen != ttsGeneration) return; }
                try {
                    Class<?> c = Class.forName("com.xiaomi.micolauncher.common.speech.SpeechManager");
                    Object sm = c.getMethod("getInstance").invoke(null);
                    // 真正的 TTS 合成入口（nlpTtsRequest 会变成追问，不适合替换播报）
                    c.getMethod("ttsRequest", String.class).invoke(sm, cleaned);
                    Log.i(TAG, "TTS replacement requested: " + cleaned);
                } catch (Throwable t) {
                    Log.w(TAG, "TTS replacement request failed: " + t);
                }
            }
        }, 300L);
    }

    private static void ttsMuteOnce() {
        try {
            Class<?> c = Class.forName("com.xiaomi.micolauncher.common.speech.SpeechManager");
            Object sm = c.getMethod("getInstance").invoke(null);
            c.getMethod("muteTts").invoke(sm);
        } catch (Throwable ignored) {}
    }

    private static String trimTts(String s) {
        if (s == null) return "";
        return s.length() > 90 ? s.substring(0, 90) + "..." : s;
    }

    private static String normalizeTitle(String s) {
        if (s == null) return "";
        String r = s.replace("&nbsp;", "").replaceAll("\\s+", "").toLowerCase();
        // 保留括号版本差异判断交给 songid 优先，仅做基础空格/繁简无关清理
        r = r.replace("（", "(").replace("）", ")");
        return r;
    }

    private static String callLx(String source, String action, String type, JSONObject musicInfo) throws Exception {
        return callLx(source, action, type, musicInfo, 16);
    }

    private static String callLx(String source, String action, String type, JSONObject musicInfo, int timeoutSec) throws Exception {
        return callLx(source, action, type, musicInfo, timeoutSec, -1, 0L);
    }

    private static String callLx(String source, String action, String type, JSONObject musicInfo, int timeoutSec, int seq, long deadline) throws Exception {
        if (!apiReady || jsContext == null) throw new Exception("LX API not ready");
        long waitMs = TimeUnit.SECONDS.toMillis(Math.max(1, timeoutSec));
        if (deadline > 0) {
            int rem = remainingMs(deadline);
            if (rem < 150) throw new ResolveAbort("解析超时，已停止等待慢源");
            waitMs = Math.min(waitMs, rem);
        }
        String rk = "lxreq_" + UUID.randomUUID().toString();
        final FutureHolder fh = new FutureHolder();
        reqMap.put(rk, fh);

        final JSONObject outer = new JSONObject();
        outer.put("requestKey", rk);
        JSONObject data = new JSONObject();
        data.put("source", source);
        data.put("action", action);
        JSONObject info = new JSONObject();
        info.put("type", type);
        info.put("musicInfo", musicInfo);
        data.put("info", info);
        outer.put("data", data);

        boolean posted = jsHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    callJsNative("request", outer.toString());
                } catch (Throwable t) {
                    fh.error = String.valueOf(t.getMessage());
                    fh.latch.countDown();
                }
            }
        });
        if (!posted) {
            reqMap.remove(rk);
            throw new Exception("音源引擎线程不可用");
        }

        long endNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs);
        while (true) {
            long remNs = endNanos - System.nanoTime();
            if (remNs <= 0) {
                reqMap.remove(rk);
                throw new Exception("音源响应超时");
            }
            long slice = Math.min(remNs, TimeUnit.MILLISECONDS.toNanos(150));
            if (fh.latch.await(slice, TimeUnit.NANOSECONDS)) break;
            if (seq > 0 && seq != playSeq.get()) {
                reqMap.remove(rk);
                throw new ResolveAbort("已切歌，取消旧解析");
            }
            if (deadline > 0 && System.currentTimeMillis() >= deadline) {
                reqMap.remove(rk);
                throw new ResolveAbort("解析超时，已停止等待慢源");
            }
        }
        if (seq > 0 && seq != playSeq.get()) {
            throw new ResolveAbort("已切歌，取消旧解析");
        }
        if (fh.url == null) throw new Exception(fh.error != null ? fh.error : "取链失败");
        return fh.url;
    }

    private static String shortUrl(String u) {
        if (u == null) return "";
        return u.length() > 160 ? u.substring(0, 160) + "..." : u;
    }

    // ==================== QuickJS 沙箱 ====================

    private static volatile long lastReloadFinishTime = 0;

    private static void initJsEngineOnThread() {
        String sp = activeSourcePath();
        overrideScriptPath = sp;
        initJsEngineWithPath(sp);
    }

    private static synchronized void initJsEngineWithPath(String scriptPath) {
        try {
            engineState = 1;
            apiReady = false;
            try {
                java.util.Iterator<String> it = reqMap.keySet().iterator();
                while (it.hasNext()) {
                    try { reqMap.get(it.next()).latch.countDown(); } catch (Throwable ignored) {}
                    it.remove();
                }
            } catch (Throwable ignored) {}
            if (jsContext != null) {
                try { jsContext.destroy(); } catch (Throwable ignored) {}
            }
            loadQuickJsNative();
            QuickJSContext ctx = QuickJSContext.create();
            jsContext = ctx;
            jsKey = UUID.randomUUID().toString();
            ctx.setConsole(new QuickJSContext.Console() {
                @Override public void log(String s) { Log.i("LxJs", s); }
                @Override public void info(String s) { Log.i("LxJs", s); }
                @Override public void warn(String s) { Log.w("LxJs", s); }
                @Override public void error(String s) { Log.e("LxJs", s); }
            });

            registerNativeBridge(ctx);
            String preSrc = readFileUtf8(PRELOAD_PATH);
            ctx.evaluate(preSrc);
            Object lxSetup = ctx.getGlobalObject().getJSFunction("lx_setup");
            ((com.whl.quickjs.wrapper.JSFunction) lxSetup).call(jsKey, "lxsrc", "LX Music Source", "Custom", "1.0", "", "", "");

            String script = readFileUtf8(scriptPath);
            ctx.evaluate(script, new java.io.File(scriptPath).getName());
            Log.i(TAG, "LX script evaluated from " + scriptPath + ", waiting for inited event...");
            for (int i = 0; i < 80 && !apiReady; i++) {
                Thread.sleep(100);
            }
            Log.i(TAG, "LX script ready=" + apiReady + " for " + scriptPath);
            engineState = apiReady ? 2 : 3;
            if (!apiReady) lastEngineFailAt = System.currentTimeMillis();
        } catch (Throwable t) {
            engineState = 3;
            lastEngineFailAt = System.currentTimeMillis();
            Log.e(TAG, "initJsEngineWithPath failed for " + scriptPath, t);
        }
    }

    private static void hotReloadJsAndWait(final String path) throws Exception {
        overrideScriptPath = path;
        engineState = 1;
        final CountDownLatch latch = new CountDownLatch(1);
        boolean posted = jsHandler.post(new Runnable() {
            @Override public void run() {
                try {
                    initJsEngineWithPath(path);
                } finally {
                    latch.countDown();
                }
            }
        });
        if (!posted) {
            engineState = 3;
            lastEngineFailAt = System.currentTimeMillis();
            return;
        }
        if (!latch.await(20, TimeUnit.SECONDS)) {
            Log.w(TAG, "hot reload wait timeout for " + path);
            if (!apiReady) {
                engineState = 3;
                lastEngineFailAt = System.currentTimeMillis();
            }
        }
    }
    private static void loadQuickJsNative() throws Exception {
        try {
            System.load(SO_PATH);
            Log.i(TAG, "Loaded libquickjs-android-wrapper.so from " + SO_PATH);
        } catch (Throwable t1) {
            try {
                System.loadLibrary("quickjs-android-wrapper");
                Log.i(TAG, "Loaded libquickjs-android-wrapper via loadLibrary");
            } catch (Throwable t2) {
                throw new Exception("Cannot load quickjs .so: " + t1.getMessage() + " / " + t2.getMessage());
            }
        }
    }

    private static void registerNativeBridge(final QuickJSContext ctx) {
        ctx.getGlobalObject().setProperty("__lx_native_call__", new JSCallFunction() {
            @Override
            public Object call(Object... args) {
                try {
                    if (args.length >= 3 && jsKey.equals(String.valueOf(args[0]))) {
                        handleJsNativeCall(String.valueOf(args[1]), args[2] == null ? "{}" : String.valueOf(args[2]));
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "__lx_native_call__ error", t);
                }
                return null;
            }
        });

        ctx.getGlobalObject().setProperty("__lx_native_call__set_timeout", new JSCallFunction() {
            @Override
            public Object call(final Object... args) {
                if (args == null || args.length < 2) return null;
                final int id = toInt(args[0]);
                int delay = Math.max(0, toInt(args[1]));
                jsHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            callJsNative("__set_timeout__", String.valueOf(id));
                        } catch (Throwable ignored) {}
                    }
                }, delay);
                return null;
            }
        });

        ctx.getGlobalObject().setProperty("__lx_native_call__utils_str2b64", new JSCallFunction() {
            @Override
            public Object call(Object... args) {
                if (args.length == 0 || args[0] == null) return "";
                return new String(Base64.encode(String.valueOf(args[0]).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP), StandardCharsets.UTF_8);
            }
        });

        ctx.getGlobalObject().setProperty("__lx_native_call__utils_b642buf", new JSCallFunction() {
            @Override
            public Object call(Object... args) {
                try {
                    byte[] bytes = Base64.decode(String.valueOf(args[0]), Base64.NO_WRAP);
                    StringBuilder sb = new StringBuilder("[");
                    for (int i = 0; i < bytes.length; i++) {
                        if (i > 0) sb.append(",");
                        sb.append((int) bytes[i]);
                    }
                    return sb.append("]").toString();
                } catch (Exception e) {
                    return "[]";
                }
            }
        });

        ctx.getGlobalObject().setProperty("__lx_native_call__utils_str2md5", new JSCallFunction() {
            @Override
            public Object call(Object... args) {
                try {
                    String s = URLDecoder.decode(String.valueOf(args[0]), "UTF-8");
                    MessageDigest md = MessageDigest.getInstance("MD5");
                    byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
                    StringBuilder sb = new StringBuilder();
                    for (byte b : d) {
                        String h = Integer.toHexString(b & 0xff);
                        if (h.length() == 1) sb.append('0');
                        sb.append(h);
                    }
                    return sb.toString();
                } catch (Exception e) {
                    return "";
                }
            }
        });

        ctx.getGlobalObject().setProperty("__lx_native_call__utils_aes_encrypt", new JSCallFunction() {
            @Override
            public Object call(Object... args) {
                try {
                    return aesEncrypt(String.valueOf(args[0]), String.valueOf(args[1]), String.valueOf(args[2]), String.valueOf(args[3]));
                } catch (Exception e) {
                    return "";
                }
            }
        });

        ctx.getGlobalObject().setProperty("__lx_native_call__utils_rsa_encrypt", new JSCallFunction() {
            @Override
            public Object call(Object... args) {
                try {
                    return rsaEncrypt(String.valueOf(args[0]), String.valueOf(args[1]), String.valueOf(args[2]));
                } catch (Exception e) {
                    return "";
                }
            }
        });
    }

    private static int toInt(Object o) {
        if (o instanceof Number) return ((Number) o).intValue();
        try { return (int) Double.parseDouble(String.valueOf(o)); } catch (Exception e) { return 0; }
    }

    private static String aesEncrypt(String data, String key, String iv, String mode) throws Exception {
        byte[] d = Base64.decode(data, Base64.DEFAULT);
        byte[] k = Base64.decode(key, Base64.DEFAULT);
        Cipher cipher = Cipher.getInstance(mode);
        SecretKeySpec ks = new SecretKeySpec(k, "AES");
        if (iv == null || iv.length() == 0) {
            cipher.init(Cipher.ENCRYPT_MODE, ks);
        } else {
            byte[] ivBytes = Base64.decode(iv, Base64.DEFAULT);
            byte[] fullIv = new byte[16];
            System.arraycopy(ivBytes, 0, fullIv, 0, Math.min(16, ivBytes.length));
            cipher.init(Cipher.ENCRYPT_MODE, ks, new IvParameterSpec(fullIv));
        }
        return new String(Base64.encode(cipher.doFinal(d), Base64.NO_WRAP), StandardCharsets.UTF_8);
    }

    private static String rsaEncrypt(String dataB64, String pubKey, String padding) throws Exception {
        KeyFactory kf = KeyFactory.getInstance("RSA");
        Key key = kf.generatePublic(new X509EncodedKeySpec(Base64.decode(pubKey.trim(), Base64.DEFAULT)));
        Cipher cipher = Cipher.getInstance(padding);
        cipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] enc = cipher.doFinal(Base64.decode(dataB64, Base64.DEFAULT));
        return new String(Base64.encode(enc, Base64.NO_WRAP), StandardCharsets.UTF_8);
    }

    private static void handleJsNativeCall(String action, String dataStr) {
        try {
            JSONObject obj = new JSONObject(dataStr);
            if ("init".equals(action)) {
                apiReady = true;
                Log.i(TAG, "LX custom source inited OK: " + dataStr.substring(0, Math.min(200, dataStr.length())));
            } else if ("showUpdateAlert".equals(action) || "log".equals(action)) {
                Log.d(TAG, "script " + action + ": " + dataStr);
            } else if ("cancelRequest".equals(action)) {
                // 当前不需要强制取消底层 HttpURLConnection
            } else if ("request".equals(action)) {
                final String requestKey = obj.getString("requestKey");
                final String url = obj.getString("url");
                final JSONObject options = obj.optJSONObject("options");
                try {
                    httpPool.execute(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                JSONObject resp = doHttpForJs(url, options);
                                JSONObject cb = new JSONObject();
                                cb.put("requestKey", requestKey);
                                cb.put("error", JSONObject.NULL);
                                cb.put("response", resp);
                                postResponseToJs(cb);
                            } catch (final Throwable e) {
                                try {
                                    JSONObject cb = new JSONObject();
                                    cb.put("requestKey", requestKey);
                                    cb.put("error", String.valueOf(e.getMessage()));
                                    cb.put("response", JSONObject.NULL);
                                    postResponseToJs(cb);
                                } catch (Exception ignored) {}
                            }
                        }
                    });
                } catch (RejectedExecutionException rex) {
                    Log.w(TAG, "http pool busy, reject request " + shortUrl(url));
                    try {
                        JSONObject cb = new JSONObject();
                        cb.put("requestKey", requestKey);
                        cb.put("error", "HTTP 线程池繁忙，请稍后重试");
                        cb.put("response", JSONObject.NULL);
                        postResponseToJs(cb);
                    } catch (Exception ignored) {}
                }
            } else if ("response".equals(action)) {
                String rk = obj.getString("requestKey");
                FutureHolder fh = reqMap.remove(rk);
                if (fh != null) {
                    if (obj.optBoolean("status", false)) {
                        JSONObject result = obj.optJSONObject("result");
                        JSONObject data = result != null ? result.optJSONObject("data") : null;
                        fh.url = data != null ? data.optString("url", null) : null;
                    } else {
                        fh.error = obj.optString("errorMessage", "failed");
                    }
                    fh.latch.countDown();
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "handleJsNativeCall error for " + action, t);
        }
    }

    private static void postResponseToJs(final JSONObject cb) {
        jsHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    callJsNative("response", cb.toString());
                } catch (Throwable t) {
                    Log.e(TAG, "postResponseToJs error", t);
                }
            }
        });
    }

    private static void callJsNative(String action, String jsonStr) {
        QuickJSContext ctx = jsContext;
        if (ctx == null) return;
        com.whl.quickjs.wrapper.JSObject global = ctx.getGlobalObject();
        Object fnObj = global.getJSFunction("__lx_native__");
        if (fnObj instanceof com.whl.quickjs.wrapper.JSFunction) {
            if (jsonStr == null) {
                ((com.whl.quickjs.wrapper.JSFunction) fnObj).call(jsKey, action);
            } else {
                ((com.whl.quickjs.wrapper.JSFunction) fnObj).call(jsKey, action, jsonStr);
            }
        }
    }

    // ==================== HTTP ====================

    private static JSONObject doHttpForJs(String url, JSONObject options) throws Exception {
        String method = options != null ? options.optString("method", "get") : "get";
        method = method.toUpperCase();
        JSONObject headers = options != null ? options.optJSONObject("headers") : null;
        Map<String, String> hMap = new HashMap<String, String>();
        hMap.put("Accept", "application/json");
        hMap.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/69.0.3497.100 Safari/537.36");
        if (headers != null) {
            Iterator<String> keys = headers.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                hMap.put(k, String.valueOf(headers.opt(k)));
            }
        }

        int timeout = 12000;
        if (options != null && options.optInt("timeout", 0) > 0) {
            timeout = Math.min(options.optInt("timeout"), 30000);
        }

        byte[] bodyBytes = null;
        boolean hasBody = false;
        if ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method) || "DELETE".equals(method)) {
            if (options != null) {
                Object bodyObj = options.opt("body");
                if (bodyObj != null && bodyObj != JSONObject.NULL && String.valueOf(bodyObj).length() > 0) {
                    bodyBytes = bodyObj instanceof String ? ((String) bodyObj).getBytes(StandardCharsets.UTF_8)
                            : bodyObj.toString().getBytes(StandardCharsets.UTF_8);
                    hasBody = true;
                    if (!containsHeaderIgnoreCase(hMap, "Content-Type")) {
                        hMap.put("Content-Type", "application/json");
                    }
                } else {
                    JSONObject form = options.optJSONObject("form");
                    if (form != null && form.length() > 0) {
                        StringBuilder sb = new StringBuilder();
                        Iterator<String> keys = form.keys();
                        while (keys.hasNext()) {
                            String k = keys.next();
                            if (sb.length() > 0) sb.append("&");
                            sb.append(URLEncoder.encode(k, "UTF-8")).append("=")
                                    .append(URLEncoder.encode(String.valueOf(form.opt(k)), "UTF-8"));
                        }
                        bodyBytes = sb.toString().getBytes(StandardCharsets.UTF_8);
                        hasBody = true;
                        if (!containsHeaderIgnoreCase(hMap, "Content-Type")) {
                            hMap.put("Content-Type", "application/x-www-form-urlencoded");
                        }
                    }
                }
            }
        }

        HttpURLConnection conn = null;
        try {
            conn = openConn(url, method, hMap, timeout, hasBody);
            if (bodyBytes != null) {
                OutputStream os = null;
                try {
                    os = conn.getOutputStream();
                    os.write(bodyBytes);
                    os.flush();
                } finally {
                    if (os != null) try { os.close(); } catch (Throwable ignored) {}
                }
            }
            return readHttpResponse(conn);
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private static String httpGetString(String url, Map<String, String> headers, int timeoutMs) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = openConn(url, "GET", headers, timeoutMs, false);
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String text = is != null ? new String(readAllBytes(is), StandardCharsets.UTF_8) : "";
            if (code >= 400) throw new Exception("HTTP " + code);
            if (text == null || text.trim().length() == 0) throw new Exception("HTTP " + code + " empty body");
            return text;
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private static HttpURLConnection openConn(String u, String method, Map<String, String> headers, int timeoutMs, boolean doOutput) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(u).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setUseCaches(false);
        conn.setInstanceFollowRedirects(true);
        conn.setDoInput(true);
        if (doOutput) conn.setDoOutput(true);
        for (Map.Entry<String, String> e : headers.entrySet()) {
            conn.setRequestProperty(e.getKey(), e.getValue());
        }
        return conn;
    }

    private static JSONObject readHttpResponse(HttpURLConnection conn) throws Exception {
        int code = conn.getResponseCode();
        String msg = conn.getResponseMessage();
        String finalUrl = conn.getURL().toString();
        JSONObject headers = new JSONObject();
        Map<String, List<String>> hf = conn.getHeaderFields();
        if (hf != null) {
            for (Map.Entry<String, List<String>> e : hf.entrySet()) {
                if (e.getKey() != null && e.getValue() != null && !e.getValue().isEmpty()) {
                    headers.put(e.getKey(), e.getValue().get(0));
                }
            }
        }
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String text = is != null ? new String(readAllBytes(is), StandardCharsets.UTF_8) : "";
        conn.disconnect();

        Object bodyVal = text;
        String trimmed = text.trim();
        try {
            if (trimmed.startsWith("{")) {
                bodyVal = new JSONObject(text);
            } else if (trimmed.startsWith("[")) {
                bodyVal = new JSONArray(text);
            }
        } catch (Exception ignored) {}

        JSONObject out = new JSONObject();
        out.put("headers", headers);
        out.put("body", bodyVal);
        out.put("statusCode", code);
        out.put("statusMessage", msg == null ? "" : msg);
        out.put("url", finalUrl);
        out.put("ok", code >= 200 && code < 300);
        return out;
    }

    private static byte[] readAllBytes(InputStream is) throws Exception {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            return baos.toByteArray();
        } finally {
            try { is.close(); } catch (Throwable ignored) {}
        }
    }

    private static boolean containsHeaderIgnoreCase(Map<String, String> map, String key) {
        for (String k : map.keySet()) {
            if (k.equalsIgnoreCase(key)) return true;
        }
        return false;
    }

    private static String readFileUtf8(String path) throws Exception {
        InputStream is = new java.io.FileInputStream(path);
        return new String(readAllBytes(is), StandardCharsets.UTF_8);
    }

    // ===================== v8.7: 未登录状态下「喜欢 / 最近」入口兜底 =====================
    private interface LxRxNext { void onNext(Object o); }
    private interface LxRxErr { void onError(Object t); }

    private static void rxSubscribeIoMain(Object obs, final LxRxNext next, final LxRxErr err) {
        try {
            Class<?> schedulerCls = Class.forName("io.reactivex.Scheduler");
            Object ioSched = Class.forName("io.reactivex.schedulers.Schedulers").getMethod("io").invoke(null);
            Object mainSched = Class.forName("io.reactivex.android.schedulers.AndroidSchedulers").getMethod("mainThread").invoke(null);
            Object o = obs.getClass().getMethod("subscribeOn", schedulerCls).invoke(obs, ioSched);
            o = o.getClass().getMethod("observeOn", schedulerCls).invoke(o, mainSched);
            Class<?> consumerCls = Class.forName("io.reactivex.functions.Consumer");
            Object onNext = java.lang.reflect.Proxy.newProxyInstance(consumerCls.getClassLoader(), new Class<?>[]{consumerCls},
                    new java.lang.reflect.InvocationHandler() {
                        @Override public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
                            if ("accept".equals(method.getName()) && args != null && args.length == 1) {
                                try { next.onNext(args[0]); } catch (Throwable ignored) {}
                            }
                            return null;
                        }
                    });
            Object onErr = java.lang.reflect.Proxy.newProxyInstance(consumerCls.getClassLoader(), new Class<?>[]{consumerCls},
                    new java.lang.reflect.InvocationHandler() {
                        @Override public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
                            if ("accept".equals(method.getName()) && args != null && args.length == 1) {
                                try { if (err != null) err.onError(args[0]); } catch (Throwable ignored) {}
                            }
                            return null;
                        }
                    });
            o.getClass().getMethod("subscribe", consumerCls, consumerCls).invoke(o, onNext, onErr);
        } catch (Throwable t) {
            Log.w(TAG, "rxSubscribeIoMain err: " + t);
            if (err != null) { try { err.onError(t); } catch (Throwable ignored) {} }
        }
    }

    private static Object lxMinaService() throws Exception {
        Class<?> am = Class.forName("com.xiaomi.micolauncher.api.ApiManager");
        return am.getField("minaService").get(null);
    }

    private static void lxPlaySheet(Context ctx, long id) throws Exception {
        Class<?> loopCls = Class.forName("com.xiaomi.micolauncher.skills.music.controller.LoopType");
        Object shuffle = Enum.valueOf((Class) loopCls, "SHUFFLE");
        Class<?> playerApi = Class.forName("com.xiaomi.micolauncher.skills.music.PlayerApi");
        playerApi.getMethod("playSheet", Context.class, String.class, int.class, loopCls)
                .invoke(null, ctx, String.valueOf(id), 0, shuffle);
    }

    /** v8.7「喜欢」tab：先确认默认歌单是否有歌；空歌单只 Toast，绝不触发播放错误/打断当前歌曲。 */
    public static void onLikeTabClick(final Context ctx) {
        try {
            initIfNeeded();
            Object cm = Class.forName("com.xiaomi.micolauncher.skills.music.controller.ChannelManager")
                    .getMethod("getInstance").invoke(null);
            Object obs = cm.getClass().getMethod("loadDefaultChannelId").invoke(cm);
            rxSubscribeIoMain(obs, new LxRxNext() {
                @Override public void onNext(Object idObj) {
                    try {
                        final long id = ((Number) idObj).longValue();
                        Object mina = lxMinaService();
                        Object infoObs = mina.getClass().getMethod("getChannelInfo", long.class, int.class, int.class)
                                .invoke(mina, id, 0, 20);
                        rxSubscribeIoMain(infoObs, new LxRxNext() {
                            @Override public void onNext(Object ch) {
                                try {
                                    List<?> songs = null;
                                    try {
                                        Object sl = ch.getClass().getField("songList").get(ch);
                                        if (sl instanceof List) songs = (List<?>) sl;
                                    } catch (Throwable ignored) {}
                                    if (songs == null || songs.isEmpty()) {
                                        Log.i(TAG, "like tab: default sheet empty, toast only");
                                        toast("还没有喜欢的歌曲，可在播放页点 ♥ 收藏");
                                        return;
                                    }
                                    lxPlaySheet(ctx, id);
                                } catch (Throwable t) {
                                    Log.w(TAG, "like tab play err: " + t);
                                    toast("播放喜欢列表失败，请稍后重试");
                                }
                            }
                        }, new LxRxErr() {
                            @Override public void onError(Object t) {
                                Log.w(TAG, "like tab getChannelInfo err: " + t);
                                toast("加载喜欢列表失败，请稍后重试");
                            }
                        });
                    } catch (Throwable t) {
                        Log.w(TAG, "like tab id err: " + t);
                        toast("加载喜欢列表失败，请稍后重试");
                    }
                }
            }, new LxRxErr() {
                @Override public void onError(Object t) {
                    Log.w(TAG, "like tab loadDefaultChannelId err: " + t);
                    toast("加载喜欢列表失败，请稍后重试");
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "onLikeTabClick err: " + t);
            toast("加载喜欢列表失败，请稍后重试");
        }
    }

    /** v8.7「最近」tab：云端历史为空时只 Toast，不再走 RecentlyMusicController 的空列表 NPE。 */
    public static void onRecentTabClick(final Context ctx) {
        try {
            initIfNeeded();
            Object mina = lxMinaService();
            Object obs = mina.getClass().getMethod("audioHistory").invoke(mina);
            rxSubscribeIoMain(obs, new LxRxNext() {
                @Override public void onNext(Object o) {
                    try {
                        boolean empty = true;
                        if (o instanceof List) empty = ((List<?>) o).isEmpty();
                        if (empty) {
                            Log.i(TAG, "recent tab: empty history, toast only");
                            toast("暂无最近播放记录");
                            return;
                        }
                        Class.forName("com.xiaomi.micolauncher.skills.music.PlayerApi")
                                .getMethod("playRecently", Context.class).invoke(null, ctx);
                    } catch (Throwable t) {
                        Log.w(TAG, "recent tab next err: " + t);
                        toast("加载最近播放失败，请稍后重试");
                    }
                }
            }, new LxRxErr() {
                @Override public void onError(Object t) {
                    Log.w(TAG, "recent tab audioHistory err: " + t);
                    toast("加载最近播放失败，请稍后重试");
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "onRecentTabClick err: " + t);
            toast("加载最近播放失败，请稍后重试");
        }
    }

}
