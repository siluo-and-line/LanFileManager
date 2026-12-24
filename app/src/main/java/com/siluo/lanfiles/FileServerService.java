package com.siluo.lanfiles;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import java.net.BindException;
import java.net.Inet4Address;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 前台常驻服务：托管 HttpFileServer 与 mDNS 应答器；网络变化（Wi-Fi/热点切换、端口修改）时自动重启监听。
 *
 * 保活策略（SharedPreferences: keep_mode）：
 *   standard   标准：前台服务 + START_STICKY + WifiLock，不持有 CPU WakeLock（最省电，息屏深度休眠时响应可能延迟）
 *   smart      智能（默认）：在标准基础上，仅当最近 60 秒有局域网请求时持有 PARTIAL_WAKE_LOCK，空闲自动释放
 *   aggressive 强力：常驻 PARTIAL_WAKE_LOCK + 开机自启 + 每 5 分钟 AlarmManager 看门狗（进程被杀后自动拉起）
 */
public final class FileServerService extends Service {

    private static final String TAG = "lanfiles";

    public static final String ACTION_START = "com.siluo.lanfiles.action.START";
    public static final String ACTION_STOP = "com.siluo.lanfiles.action.STOP";
    public static final String PREFS = "lanfiles";
    public static final String KEY_PORT = "port";
    public static final int DEFAULT_PORT = 8080;

    // mDNS 设置
    public static final String KEY_MDNS_ENABLED = "mdns_enabled";
    public static final String KEY_MDNS_HOST = "mdns_host";
    public static final String KEY_MDNS_INSTANCE = "mdns_instance";
    public static final String KEY_MDNS_TXT = "mdns_txt";
    public static final String DEFAULT_MDNS_HOST = "lanfiles";

    // 局域网多设备组网
    public static final String KEY_MESH_ENABLED = "mesh_enabled";
    public static final String KEY_MESH_DEVICE_ID = "mesh_device_id";

    // 保活设置
    public static final String KEY_KEEP_MODE = "keep_mode";
    public static final String KEY_BOOT_START = "boot_start";
    /** 访问密码的 SHA-256 摘要（十六进制，空/不存在 = 不启用密码保护）。 */
    public static final String KEY_PASSWORD_HASH = "password_hash";
    public static final String KEY_WANT_RUNNING = "want_running";
    public static final String KEEP_STANDARD = "standard";
    public static final String KEEP_SMART = "smart";
    public static final String KEEP_AGGRESSIVE = "aggressive";
    /** 智能模式下，最后一次局域网请求后继续持有 WakeLock 的时长。 */
    private static final long SMART_IDLE_MS = 60_000L;

    private static final String CHANNEL_ID = "lanfiles_server";
    private static final int NOTIFICATION_ID = 2001;

    // 供 Activity 每秒轮询的实时状态
    public static volatile boolean running = false;
    public static volatile boolean serviceAlive = false;
    public static volatile String url = "";
    public static volatile String mdnsUrl = "";
    public static volatile String mdnsError = "";
    public static volatile String error = "";
    // 供 Activity 轮询的组网状态
    public static volatile boolean meshRunning = false;
    public static volatile String meshError = "";
    public static volatile List<MeshDiscovery.Peer> meshPeersSnap = Collections.emptyList();

    private final Object lock = new Object();
    private ScheduledExecutorService scheduler;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private WifiManager.MulticastLock multicastLock;
    private HttpFileServer server;
    private MdnsResponder mdns;
    private MdnsResponder.Config appliedMdns;
    private MeshDiscovery mesh;
    private Inet4Address boundAddress;
    private int boundPort = 0;
    private volatile boolean stopping = false;
    private String lastNotifText = "";

    @Override
    public void onCreate() {
        super.onCreate();
        serviceAlive = true;
        createChannel();
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LanFiles:server");
                wakeLock.setReferenceCounted(false);
            }
        } catch (Exception ignored) {
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                //noinspection deprecation
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "LanFiles:wifi");
                wifiLock.setReferenceCounted(false);
                multicastLock = wm.createMulticastLock("LanFiles:mdns");
                multicastLock.setReferenceCounted(false);
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopping = true;
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_WANT_RUNNING, false).apply();
            KeepAliveReceiver.cancel(this);
            synchronized (lock) {
                stopServerLocked();
            }
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        stopping = false;
        Prefs prefs = new Prefs(getSharedPreferences(PREFS, MODE_PRIVATE));
        prefs.wantRunning(true);
        if (KEEP_AGGRESSIVE.equals(prefs.keepMode())) {
            KeepAliveReceiver.schedule(this);
        }
        foregroundNow();
        try {
            if (wifiLock != null && !wifiLock.isHeld()) {
                wifiLock.acquire();
            }
        } catch (Exception ignored) {
        }
        syncWakeLockLocked();
        startScheduler();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopping = true;
        serviceAlive = false;
        synchronized (lock) {
            stopServerLocked();
        }
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        releaseWakeLock();
        releaseMulticastLock();
        try {
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------------------------------------------------------------- 设置读取

    /** SharedPreferences 小封装，统一默认值。 */
    static final class Prefs {
        final SharedPreferences sp;

        Prefs(SharedPreferences sp) {
            this.sp = sp;
        }

        int port() {
            int p = sp.getInt(KEY_PORT, DEFAULT_PORT);
            return (p < 1024 || p > 65535) ? DEFAULT_PORT : p;
        }

        boolean mdnsEnabled() {
            return sp.getBoolean(KEY_MDNS_ENABLED, true);
        }

        String mdnsHost() {
            return MdnsResponder.sanitizeHost(sp.getString(KEY_MDNS_HOST, DEFAULT_MDNS_HOST));
        }

        String mdnsInstance() {
            String d = sp.getString(KEY_MDNS_INSTANCE, null);
            if (d == null || d.trim().isEmpty()) {
                String model = Build.MODEL == null ? "" : Build.MODEL.trim();
                d = model.isEmpty() ? "LanFiles" : model;
            }
            return MdnsResponder.sanitizeInstance(d);
        }

        List<String> mdnsTxt() {
            List<String> list = new ArrayList<>();
            list.add("path=/");
            list.add("app=LanFileManager");
            list.add("version=1.0.0");
            String extra = sp.getString(KEY_MDNS_TXT, "");
            if (extra != null) {
                for (String line : extra.split("\\r?\\n")) {
                    String s = line.trim();
                    if (!s.isEmpty() && list.size() < 18) {
                        list.add(s);
                    }
                }
            }
            return list;
        }

        String keepMode() {
            String m = sp.getString(KEY_KEEP_MODE, KEEP_SMART);
            if (!KEEP_STANDARD.equals(m) && !KEEP_AGGRESSIVE.equals(m)) {
                m = KEEP_SMART;
            }
            return m;
        }

        boolean bootStart() {
            return sp.getBoolean(KEY_BOOT_START, false);
        }

        boolean meshEnabled() {
            return sp.getBoolean(KEY_MESH_ENABLED, false);
        }

        /** 稳定的本机设备 ID（首次生成 UUID，之后持久化）。 */
        String meshDeviceId() {
            String id = sp.getString(KEY_MESH_DEVICE_ID, "");
            if (id == null || id.trim().isEmpty()) {
                id = UUID.randomUUID().toString().replace("-", "");
                sp.edit().putString(KEY_MESH_DEVICE_ID, id).apply();
            }
            return id;
        }

        void wantRunning(boolean v) {
            sp.edit().putBoolean(KEY_WANT_RUNNING, v).apply();
        }
    }

    // ---------------------------------------------------------------- scheduler

    private void startScheduler() {
        synchronized (lock) {
            if (scheduler != null && !scheduler.isShutdown()) {
                return;
            }
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "lanfiles-tick");
                t.setDaemon(true);
                return t;
            });
            scheduler.scheduleWithFixedDelay(this::tick, 0L, 2L, TimeUnit.SECONDS);
        }
    }

    private void tick() {
        if (stopping) {
            return;
        }
        try {
            synchronized (lock) {
                Prefs prefs = new Prefs(getSharedPreferences(PREFS, MODE_PRIVATE));
                Inet4Address best = NetUtil.best();
                int wantPort = prefs.port();
                boolean unchanged = running && server != null && best != null
                        && best.equals(boundAddress) && wantPort == boundPort;
                if (!unchanged) {
                    stopServerLocked();
                    if (best == null) {
                        setError("未检测到局域网：请连接 Wi-Fi 或开启手机热点");
                    } else {
                        startServerLocked(best, wantPort);
                    }
                }
                syncMdnsLocked(prefs);
                syncMeshLocked(prefs);
                syncWakeLockLocked();
            }
        } catch (Throwable t) {
            setError("服务异常：" + t.getMessage());
        }
    }

    private void startServerLocked(Inet4Address ip, int port) {
        try {
            HttpFileServer s = new HttpFileServer(this, ip, port);
            s.setMesh(mesh);
            s.start();
            server = s;
            boundAddress = ip;
            boundPort = port;
            url = "http://" + ip.getHostAddress() + ":" + port;
            running = true;
            error = "";
            updateNotification(false);
        } catch (BindException e) {
            setError("端口 " + port + " 被占用，请换一个端口");
        } catch (Exception e) {
            setError("启动失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    private void stopServerLocked() {
        stopMeshLocked();
        stopMdnsLocked();
        if (server != null) {
            try {
                server.stop();
            } catch (Exception ignored) {
            }
            server = null;
        }
        running = false;
        url = "";
        boundAddress = null;
        boundPort = 0;
    }

    // ---------------------------------------------------------------- mDNS

    private void syncMdnsLocked(Prefs prefs) {
        MdnsResponder.Config wantCfg = null;
        if (prefs.mdnsEnabled() && running && boundAddress != null && boundPort > 0) {
            wantCfg = new MdnsResponder.Config(prefs.mdnsHost(), prefs.mdnsInstance(),
                    boundAddress, boundPort, prefs.mdnsTxt());
        }
        if (wantCfg == null) {
            stopMdnsLocked();
            if (mdnsError != null && !mdnsError.isEmpty()) {
                mdnsError = "";
                updateNotification(false);
            }
            return;
        }
        if (mdns != null && appliedMdns != null && appliedMdns.sameAs(wantCfg) && mdns.isRunning()) {
            return;
        }
        stopMdnsLocked();
        try {
            acquireMulticastLock();
            MdnsResponder r = new MdnsResponder(wantCfg, NetUtil.ifaceFor(boundAddress));
            r.start();
            mdns = r;
            appliedMdns = wantCfg;
            mdnsUrl = "http://" + wantCfg.host + ".local:" + boundPort;
            mdnsError = "";
            Log.i(TAG, "mDNS started: " + wantCfg.instanceFqdn() + " -> " + wantCfg.hostFqdn() + " " + boundAddress.getHostAddress() + ":" + boundPort);
            updateNotification(false);
        } catch (Exception e) {
            mdnsUrl = "";
            mdnsError = "mDNS 启动失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            Log.w(TAG, "mDNS start failed: " + e);
            updateNotification(false);
        }
    }

    private void stopMdnsLocked() {
        if (mdns != null) {
            try {
                mdns.stop();
            } catch (Exception ignored) {
            }
            mdns = null;
        }
        appliedMdns = null;
        if (mdnsUrl != null && !mdnsUrl.isEmpty()) {
            mdnsUrl = "";
            updateNotification(false);
        }
        if (mesh == null) {
            releaseMulticastLock();
        }
    }

    // ---------------------------------------------------------------- 局域网多设备组网

    /** 组网模式：服务运行时启用 UDP 广播发现；关闭或服务停止时广播 goodbye 并释放。 */
    private void syncMeshLocked(Prefs prefs) {
        boolean want = prefs.meshEnabled() && running && boundAddress != null && boundPort > 0;
        if (!want) {
            stopMeshLocked();
            if (meshError != null && !meshError.isEmpty()) {
                meshError = "";
            }
            return;
        }
        String name = prefs.mdnsInstance();
        if (mesh != null && mesh.isRunning() && mesh.httpPort() == boundPort && name.equals(mesh.selfName())) {
            publishMeshState();
            return;
        }
        stopMeshLocked();
        try {
            acquireMulticastLock();
            MeshDiscovery m = new MeshDiscovery(prefs.meshDeviceId(), name, boundPort, appVersionName());
            m.start();
            mesh = m;
            if (server != null) {
                server.setMesh(m);
            }
            meshError = "";
            Log.i(TAG, "mesh started: id=" + m.selfId() + " name=" + name + " http=" + boundAddress.getHostAddress() + ":" + boundPort + " udp=" + m.discoveryPort());
        } catch (Exception e) {
            mesh = null;
            meshError = "组网启动失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            Log.w(TAG, "mesh start failed: " + e);
            if (mdns == null) {
                releaseMulticastLock();
            }
        }
        publishMeshState();
    }

    private void stopMeshLocked() {
        if (mesh != null) {
            try {
                mesh.stop();
            } catch (Exception ignored) {
            }
            mesh = null;
        }
        if (server != null) {
            server.setMesh(null);
        }
        if (mdns == null) {
            releaseMulticastLock();
        }
        meshRunning = false;
        meshPeersSnap = Collections.emptyList();
    }

    private void publishMeshState() {
        MeshDiscovery m = mesh;
        if (m != null && m.isRunning()) {
            meshRunning = true;
            meshPeersSnap = Collections.unmodifiableList(new ArrayList<>(m.peers()));
            String err = m.lastError();
            if (err != null && !err.isEmpty()) {
                meshError = err;
            }
        } else {
            meshRunning = false;
            meshPeersSnap = Collections.emptyList();
        }
    }

    private String appVersionName() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return v == null ? "" : v;
        } catch (Exception e) {
            return "";
        }
    }

    private void acquireMulticastLock() {
        try {
            if (multicastLock != null && !multicastLock.isHeld()) {
                multicastLock.acquire();
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseMulticastLock() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) {
                multicastLock.release();
            }
        } catch (Exception ignored) {
        }
    }

    // ---------------------------------------------------------------- 保活（WakeLock 策略）

    private void syncWakeLockLocked() {
        if (wakeLock == null) {
            return;
        }
        String mode;
        try {
            mode = new Prefs(getSharedPreferences(PREFS, MODE_PRIVATE)).keepMode();
        } catch (Exception e) {
            mode = KEEP_SMART;
        }
        boolean hold;
        if (KEEP_AGGRESSIVE.equals(mode)) {
            hold = true; // 强力：只要服务活着就一直持有 CPU 锁
        } else if (KEEP_STANDARD.equals(mode)) {
            hold = false; // 标准：不持有 CPU 锁，最省电
        } else {
            // 智能：仅当服务在监听且最近 60 秒内收到过局域网请求时持有
            HttpFileServer s = server;
            long last = s == null ? 0 : s.lastActivityAt();
            hold = running && s != null && last > 0 && (System.currentTimeMillis() - last < SMART_IDLE_MS);
        }
        try {
            if (hold && !wakeLock.isHeld()) {
                wakeLock.acquire();
            } else if (!hold && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {
        }
    }

    private void setError(String msg) {
        running = false;
        url = "";
        error = msg;
        updateNotification(false);
    }

    // ---------------------------------------------------------------- notification

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "文件服务", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("局域网文件服务运行状态");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification() {
        int port = boundPort > 0 ? boundPort : new Prefs(getSharedPreferences(PREFS, MODE_PRIVATE)).port();
        String text;
        if (running && !url.isEmpty()) {
            text = "运行中 · " + url + (mdnsUrl.isEmpty() ? "" : "\n" + mdnsUrl);
            if (mdnsUrl.isEmpty() && mdnsError != null && !mdnsError.isEmpty()) {
                text = "运行中 · " + url + "\n" + mdnsError;
            }
        } else if (error != null && !error.isEmpty()) {
            text = error;
        } else {
            text = "正在启动…（端口 " + port + "）";
        }
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent contentPi = PendingIntent.getActivity(this, 0, open, piFlags);
        Intent stop = new Intent(this, FileServerService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop, piFlags);

        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(contentPi)
                .addAction(0, "停止服务", stopPi);
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return b.build();
    }

    /** force=true 时强制刷新；否则内容变化才 notify。 */
    private void updateNotification(boolean force) {
        try {
            String text = running && !url.isEmpty() ? ("运行中 · " + url + " | " + mdnsUrl)
                    : (error == null || error.isEmpty() ? "" : error);
            if (!force && text.equals(lastNotifText)) {
                return;
            }
            lastNotifText = text;
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIFICATION_ID, buildNotification());
            }
        } catch (Exception ignored) {
            // 没有通知权限时静默失败，不影响服务
        }
    }

    private void foregroundNow() {
        try {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
        } catch (Exception e) {
            // 某些 ROM 可能拒绝特殊前台服务类型；退化为普通前台服务再试一次
            try {
                startForeground(NOTIFICATION_ID, buildNotification());
            } catch (Exception ignored) {
            }
        }
    }
}