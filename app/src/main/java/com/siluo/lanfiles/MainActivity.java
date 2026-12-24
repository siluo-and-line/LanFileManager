package com.siluo.lanfiles;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class MainActivity extends Activity {

    private static final int REQ_PERMS = 1001;
    private static final String LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK";

    private TextView tvDot, tvStatus, tvUrl, tvMdnsUrl, tvHint, tvKeepDesc, tvMdnsCheck, tvVersion, tvUpdate, tvMesh;
    private EditText etPort, etMdnsHost, etMdnsInstance, etMdnsTxt, etPassword;
    private CheckBox cbPwd;
    private Button btnToggle, btnGrant, btnBattery, btnSave, btnMdnsCheck, btnCheckUpdate;
    private CheckBox cbMdns, cbBoot, cbMesh;
    private RadioGroup rgKeep;
    private RadioButton rbStandard, rbSmart, rbAggressive;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean pendingStart = false;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refreshUi();
            handler.postDelayed(this, 1000L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        tvDot = findViewById(R.id.tvDot);
        tvStatus = findViewById(R.id.tvStatus);
        tvUrl = findViewById(R.id.tvUrl);
        tvMdnsUrl = findViewById(R.id.tvMdnsUrl);
        tvHint = findViewById(R.id.tvHint);
        etPort = findViewById(R.id.etPort);
        btnToggle = findViewById(R.id.btnToggle);
        btnGrant = findViewById(R.id.btnGrant);

        cbMdns = findViewById(R.id.cbMdns);
        etMdnsHost = findViewById(R.id.etMdnsHost);
        etMdnsInstance = findViewById(R.id.etMdnsInstance);
        etMdnsTxt = findViewById(R.id.etMdnsTxt);
        etPassword = findViewById(R.id.etPassword);
        cbPwd = findViewById(R.id.cbPwd);
        cbMesh = findViewById(R.id.cbMesh);
        tvMesh = findViewById(R.id.tvMesh);
        rgKeep = findViewById(R.id.rgKeep);
        rbStandard = findViewById(R.id.rbStandard);
        rbSmart = findViewById(R.id.rbSmart);
        rbAggressive = findViewById(R.id.rbAggressive);
        tvKeepDesc = findViewById(R.id.tvKeepDesc);
        cbBoot = findViewById(R.id.cbBoot);
        btnBattery = findViewById(R.id.btnBattery);
        btnSave = findViewById(R.id.btnSave);
        btnMdnsCheck = findViewById(R.id.btnMdnsCheck);
        tvMdnsCheck = findViewById(R.id.tvMdnsCheck);
        tvVersion = findViewById(R.id.tvVersion);
        tvUpdate = findViewById(R.id.tvUpdate);
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate);
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            long vc = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            tvVersion.setText("当前版本：v" + pi.versionName + "（versionCode " + vc + "）");
        } catch (Exception ignored) {
            tvVersion.setText("当前版本：v1.4.2");
        }

        SharedPreferences sp = getSharedPreferences(FileServerService.PREFS, MODE_PRIVATE);
        etPort.setText(String.valueOf(sp.getInt(FileServerService.KEY_PORT, FileServerService.DEFAULT_PORT)));

        btnToggle.setOnClickListener(v -> onToggleClick());
        btnGrant.setOnClickListener(v -> openAllFilesSettings());
        tvUrl.setOnClickListener(v -> copyUrl(tvUrl, FileServerService.url));
        tvMdnsUrl.setOnClickListener(v -> copyUrl(tvMdnsUrl, FileServerService.mdnsUrl));

        rgKeep.setOnCheckedChangeListener((group, checkedId) -> updateKeepDesc());
        btnSave.setOnClickListener(v -> saveSettings());
        btnBattery.setOnClickListener(v -> onBatteryClick());
        btnMdnsCheck.setOnClickListener(v -> runMdnsSelfCheck());
        btnCheckUpdate.setOnClickListener(v -> checkForUpdates());

        loadSettings(sp);
        refreshUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.removeCallbacks(ticker);
        handler.post(ticker);
        if (pendingStart && hasFileAccess()) {
            pendingStart = false;
            startFlow();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(ticker);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 启动 / 停止

    private void onToggleClick() {
        if (FileServerService.running) {
            Intent stop = new Intent(this, FileServerService.class).setAction(FileServerService.ACTION_STOP);
            startService(stop);
            toast("服务已停止");
            handler.postDelayed(this::refreshUi, 300);
            return;
        }
        int port = parsePort();
        if (port <= 0) {
            toast("端口无效：请输入 1024–65535 之间的数字");
            return;
        }
        getSharedPreferences(FileServerService.PREFS, MODE_PRIVATE)
                .edit().putInt(FileServerService.KEY_PORT, port).apply();
        startFlow();
    }

    private void startFlow() {
        if (!hasFileAccess()) {
            pendingStart = true;
            openAllFilesSettings();
            return;
        }
        List<String> missing = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (Build.VERSION.SDK_INT >= 37
                && checkSelfPermission(LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
            missing.add(LOCAL_NETWORK);
        }
        if (Build.VERSION.SDK_INT < 30) {
            if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                missing.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            }
            if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                missing.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            }
        }
        if (!missing.isEmpty()) {
            pendingStart = true;
            requestPermissions(missing.toArray(new String[0]), REQ_PERMS);
            return;
        }
        doStartService();
    }

    private void doStartService() {
        int port = parsePort();
        if (port <= 0) {
            toast("端口无效：请输入 1024–65535 之间的数字");
            return;
        }
        getSharedPreferences(FileServerService.PREFS, MODE_PRIVATE)
                .edit().putInt(FileServerService.KEY_PORT, port).apply();
        Intent i = new Intent(this, FileServerService.class).setAction(FileServerService.ACTION_START);
        try {
            startForegroundService(i);
        } catch (Exception e) {
            toast("启动服务失败：" + e.getMessage());
            return;
        }
        handler.postDelayed(this::refreshUi, 400);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMS) {
            return;
        }
        boolean allGranted = true;
        for (int r : grantResults) {
            if (r != PackageManager.PERMISSION_GRANTED) {
                allGranted = false;
                break;
            }
        }
        boolean shouldStart = pendingStart;
        pendingStart = false;
        if (shouldStart && allGranted && hasFileAccess()) {
            doStartService();
        } else if (shouldStart) {
            toast("部分权限未授予，可能影响网页访问文件或后台常驻");
            doStartService();
        }
        refreshUi();
    }

    private int parsePort() {
        try {
            int p = Integer.parseInt(etPort.getText().toString().trim());
            if (p < 1024 || p > 65535) {
                return -1;
            }
            return p;
        } catch (Exception e) {
            return -1;
        }
    }

    // ---------------------------------------------------------------- 权限

    private boolean hasFileAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            return Environment.isExternalStorageManager();
        }
        return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void openAllFilesSettings() {
        Intent i;
        if (Build.VERSION.SDK_INT >= 30) {
            i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            if (i.resolveActivity(getPackageManager()) == null) {
                i = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
            }
            toast("请打开“允许访问所有文件”，返回后即可启动");
        } else {
            i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
            toast("请在应用信息中授予存储权限");
        }
        try {
            startActivity(i);
        } catch (Exception e) {
            toast("无法打开系统设置，请手动授予文件访问权限");
        }
    }

    // ---------------------------------------------------------------- 界面刷新

    private void refreshUi() {
        boolean running = FileServerService.running;
        String url = FileServerService.url;
        String error = FileServerService.error == null ? "" : FileServerService.error;

        if (running && !url.isEmpty()) {
            tvDot.setTextColor(0xff37c27a);
            tvStatus.setText("服务运行中");
            tvUrl.setText(url);
            tvUrl.setTextColor(0xff4fd18b);
            String murl = FileServerService.mdnsUrl == null ? "" : FileServerService.mdnsUrl;
            if (running && !murl.isEmpty()) {
                tvMdnsUrl.setText("mDNS：" + murl);
                tvMdnsUrl.setTextColor(0xff6fd3ff);
            } else if (FileServerService.mdnsError != null && !FileServerService.mdnsError.isEmpty()) {
                tvMdnsUrl.setText(FileServerService.mdnsError);
                tvMdnsUrl.setTextColor(0xffff8c87);
            } else {
                tvMdnsUrl.setText("mDNS：未启用或启动失败");
                tvMdnsUrl.setTextColor(0xff8a93a3);
            }
            tvHint.setText("同一局域网（Wi-Fi / 手机热点）内的设备，在浏览器打开上面的地址即可管理本机文件。点击地址可复制。");
            btnToggle.setText("停止服务");
            btnToggle.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xffb3453f));
        } else {
            tvDot.setTextColor(0xff5a6577);
            tvStatus.setText(error.isEmpty() ? "服务未启动" : "未运行：" + error);
            String ip = "";
            Inet4Address best = NetUtil.best();
            if (best != null) {
                ip = best.getHostAddress();
            }
            int port = parsePort();
            if (port <= 0) {
                port = FileServerService.DEFAULT_PORT;
            }
            tvUrl.setText(ip.isEmpty() ? "未连接局域网" : ("http://" + ip + ":" + port));
            tvUrl.setTextColor(ip.isEmpty() ? 0xff8a93a3 : 0xff9fb2c8);
            SharedPreferences sp = getSharedPreferences(FileServerService.PREFS, MODE_PRIVATE);
            if (sp.getBoolean(FileServerService.KEY_MDNS_ENABLED, true)) {
                String host = MdnsResponder.sanitizeHost(sp.getString(FileServerService.KEY_MDNS_HOST, FileServerService.DEFAULT_MDNS_HOST));
                tvMdnsUrl.setText("mDNS：http://" + host + ".local:" + port + "（启动后生效）");
                tvMdnsUrl.setTextColor(0xff8a93a3);
            } else {
                tvMdnsUrl.setText("mDNS：已关闭");
                tvMdnsUrl.setTextColor(0xff8a93a3);
            }
            tvHint.setText(ip.isEmpty()
                    ? "请先连接 Wi-Fi 或开启手机热点，然后点击“启动服务”。"
                    : "点击“启动服务”后即可在局域网内用浏览器访问上面的地址。");
            btnToggle.setText("启动服务");
            btnToggle.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xff2ea062));
        }

        boolean granted = hasFileAccess();
        if (granted) {
            btnGrant.setText("文件访问权限：已授权 ✓");
            btnGrant.setEnabled(false);
            btnGrant.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xff24323f));
        } else {
            btnGrant.setText("授予“所有文件访问权限”");
            btnGrant.setEnabled(true);
            btnGrant.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xff2f6fed));
        }
        updateBatteryButton();
        updateMeshStatus();
    }

    private void updateMeshStatus() {
        SharedPreferences sp = getSharedPreferences(FileServerService.PREFS, MODE_PRIVATE);
        boolean enabled = sp.getBoolean(FileServerService.KEY_MESH_ENABLED, false);
        if (!enabled) {
            tvMesh.setText("组网状态：未启用");
            tvMesh.setTextColor(0xff8a93a3);
            return;
        }
        if (FileServerService.meshRunning) {
            List<MeshDiscovery.Peer> peers = FileServerService.meshPeersSnap;
            StringBuilder sb = new StringBuilder("组网运行中 · 已发现 ").append(peers.size()).append(" 台设备");
            if (peers.isEmpty()) {
                sb.append("\n等待同一局域网内其他开启组网的设备…");
            } else {
                sb.append("：\n");
                int n = 0;
                for (MeshDiscovery.Peer p : peers) {
                    if (n++ > 0) {
                        sb.append("\n");
                    }
                    sb.append("• ").append(p.name).append("  ").append(p.ip).append(":").append(p.port);
                }
            }
            tvMesh.setText(sb.toString());
            tvMesh.setTextColor(0xff4fd18b);
        } else if (FileServerService.meshError != null && !FileServerService.meshError.isEmpty()) {
            tvMesh.setText(FileServerService.meshError);
            tvMesh.setTextColor(0xffff8c87);
        } else {
            tvMesh.setText("组网已启用：启动服务后自动广播并扫描同网设备（UDP 47831）");
            tvMesh.setTextColor(0xff9fb2c8);
        }
    }
    // ---------------------------------------------------------------- 高级设置（mDNS / 保活）

    private void loadSettings(SharedPreferences sp) {
        cbPwd.setChecked(hasPassword(sp));
        etPassword.setText("");
        cbMesh.setChecked(sp.getBoolean(FileServerService.KEY_MESH_ENABLED, false));
        cbMdns.setChecked(sp.getBoolean(FileServerService.KEY_MDNS_ENABLED, true));
        etMdnsHost.setText(sp.getString(FileServerService.KEY_MDNS_HOST, FileServerService.DEFAULT_MDNS_HOST));
        String inst = sp.getString(FileServerService.KEY_MDNS_INSTANCE, null);
        if (inst == null || inst.trim().isEmpty()) {
            inst = Build.MODEL == null || Build.MODEL.trim().isEmpty() ? "LanFiles" : Build.MODEL.trim();
        }
        etMdnsInstance.setText(inst);
        etMdnsTxt.setText(sp.getString(FileServerService.KEY_MDNS_TXT, ""));
        String mode = sp.getString(FileServerService.KEY_KEEP_MODE, FileServerService.KEEP_SMART);
        if (FileServerService.KEEP_STANDARD.equals(mode)) {
            rbStandard.setChecked(true);
        } else if (FileServerService.KEEP_AGGRESSIVE.equals(mode)) {
            rbAggressive.setChecked(true);
        } else {
            rbSmart.setChecked(true);
        }
        cbBoot.setChecked(sp.getBoolean(FileServerService.KEY_BOOT_START, false));
        updateKeepDesc();
    }

    private String selectedKeepMode() {
        int id = rgKeep.getCheckedRadioButtonId();
        if (id == R.id.rbStandard) {
            return FileServerService.KEEP_STANDARD;
        }
        if (id == R.id.rbAggressive) {
            return FileServerService.KEEP_AGGRESSIVE;
        }
        return FileServerService.KEEP_SMART;
    }

    private void updateKeepDesc() {
        String mode = selectedKeepMode();
        if (FileServerService.KEEP_STANDARD.equals(mode)) {
            tvKeepDesc.setText("标准：前台服务 + START_STICKY + Wi-Fi 锁，不持有 CPU 锁，最省电；息屏进入深度休眠后响应可能延迟。");
        } else if (FileServerService.KEEP_AGGRESSIVE.equals(mode)) {
            tvKeepDesc.setText("强力：常驻 CPU WakeLock + 忽略电池优化引导 + 每 5 分钟看门狗检查（进程被杀自动拉起）+ 开机自启；耗电略高。");
        } else {
            tvKeepDesc.setText("智能（默认）：仅当最近 60 秒有局域网请求时持有 CPU WakeLock，空闲自动释放，兼顾响应速度与省电。");
        }
    }

    private boolean hasPassword(SharedPreferences sp) {
        String h = sp.getString(FileServerService.KEY_PASSWORD_HASH, "");
        return h != null && !h.trim().isEmpty();
    }

    private void saveSettings() {
        SharedPreferences sp = getSharedPreferences(FileServerService.PREFS, MODE_PRIVATE);
        boolean pwdWasSet = hasPassword(sp);
        boolean pwdWant = cbPwd.isChecked();
        String newPwd = etPassword.getText().toString();
        SharedPreferences.Editor ed = sp.edit();
        String pwdNote = "";
        if (!pwdWant) {
            ed.remove(FileServerService.KEY_PASSWORD_HASH);
            if (pwdWasSet) {
                pwdNote = "；访问密码已关闭";
            }
        } else {
            if (newPwd.isEmpty()) {
                if (!pwdWasSet) {
                    toast("请先输入访问密码（至少 4 位）");
                    return;
                }
                // 已设置过且本次留空：保持原密码不变
            } else {
                if (newPwd.length() < 4) {
                    toast("访问密码至少 4 位");
                    return;
                }
                ed.putString(FileServerService.KEY_PASSWORD_HASH, HttpFileServer.sha256Hex(newPwd));
                pwdNote = pwdWasSet ? "；访问密码已更新" : "；访问密码已启用";
            }
        }
        etPassword.setText("");
        ed.putBoolean(FileServerService.KEY_MDNS_ENABLED, cbMdns.isChecked());
        ed.putBoolean(FileServerService.KEY_MESH_ENABLED, cbMesh.isChecked());
        ed.putString(FileServerService.KEY_MDNS_HOST, MdnsResponder.sanitizeHost(etMdnsHost.getText().toString()));
        ed.putString(FileServerService.KEY_MDNS_INSTANCE, MdnsResponder.sanitizeInstance(etMdnsInstance.getText().toString()));
        ed.putString(FileServerService.KEY_MDNS_TXT, etMdnsTxt.getText().toString());
        ed.putString(FileServerService.KEY_KEEP_MODE, selectedKeepMode());
        ed.putBoolean(FileServerService.KEY_BOOT_START, cbBoot.isChecked());
        ed.apply();
        loadSettings(sp);
        cbPwd.setChecked(pwdWant && (pwdWasSet || !newPwd.isEmpty()));
        String host = MdnsResponder.sanitizeHost(etMdnsHost.getText().toString());
        String inst = MdnsResponder.sanitizeInstance(etMdnsInstance.getText().toString());
        etMdnsHost.setText(host);
        etMdnsInstance.setText(inst);
        String mode = selectedKeepMode();
        if (FileServerService.KEEP_AGGRESSIVE.equals(mode)) {
            KeepAliveReceiver.schedule(this);
            if (!isIgnoringBattery()) {
                toast("已保存" + pwdNote + "；强力模式建议再点“忽略电池优化”");
            } else {
                toast("设置已保存" + pwdNote + "，约 2 秒内生效");
            }
        } else {
            KeepAliveReceiver.cancel(this);
            toast("设置已保存" + pwdNote + "，约 2 秒内生效");
        }
        updateBatteryButton();
        refreshUi();
    }

    // ---------------------------------------------------------------- mDNS 自检

    /** 在本机向 224.0.0.251:5353 发一条真实的 PTR 查询，验证组播收发与应答器是否正常。 */
    private void runMdnsSelfCheck() {
        if (!FileServerService.running) {
            toast("请先启动服务再自检");
            return;
        }
        if (!getSharedPreferences(FileServerService.PREFS, MODE_PRIVATE)
                .getBoolean(FileServerService.KEY_MDNS_ENABLED, true)) {
            toast("mDNS 已关闭，请先勾选启用并保存");
            return;
        }
        btnMdnsCheck.setEnabled(false);
        tvMdnsCheck.setText("正在自检：向 224.0.0.251:5353 发送查询并等待应答…");
        tvMdnsCheck.setTextColor(0xff9aa3b2);
        final Inet4Address ip = NetUtil.best();
        new Thread(() -> {
            final boolean ok = ip != null && MdnsResponder.probe(NetUtil.ifaceFor(ip), 2500);
            runOnUiThread(() -> {
                btnMdnsCheck.setEnabled(true);
                if (ok) {
                    tvMdnsCheck.setText("✓ 自检通过：本机应答器与组播收发正常。若电脑仍无法访问 主机名.local，请检查：\n① 路由器是否开启 AP 隔离/访客网络（需在同一局域网）\n② 电脑防火墙是否放行 UDP 5353\n③ Windows 是否启用 mDNS（Win10 1703+ 默认支持；可先 ping 主机名.local 验证）");
                    tvMdnsCheck.setTextColor(0xff4fd18b);
                    toast("mDNS 自检通过");
                } else {
                    tvMdnsCheck.setText("✗ 自检失败：本机发出的组播查询没有收到应答。可能原因：当前网络/ROM 禁止组播（部分品牌 Wi-Fi 省电策略、随身 Wi-Fi 或路由器组播过滤）、未授予本地网络权限，或 5353 端口被占用；可查看 logcat 中 lanfiles 标签的 mDNS 日志。");
                    tvMdnsCheck.setTextColor(0xffff8c87);
                    toast("mDNS 自检失败");
                }
            });
        }, "lanfiles-mdns-check").start();
    }

    private boolean isIgnoringBattery() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    private void updateBatteryButton() {
        if (btnBattery == null) {
            return;
        }
        if (isIgnoringBattery()) {
            btnBattery.setText("电池优化：已忽略 ✓");
            btnBattery.setEnabled(false);
        } else {
            btnBattery.setText("忽略电池优化（强力保活推荐）");
            btnBattery.setEnabled(true);
        }
    }

    private void onBatteryClick() {
        if (isIgnoringBattery()) {
            toast("已忽略电池优化");
            return;
        }
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception e2) {
                toast("无法打开电池优化设置，请手动在系统设置中允许后台运行");
            }
        }
    }

    private void copyUrl(TextView view, String url) {
        if (url == null || url.isEmpty()) {
            toast(view == tvMdnsUrl ? "mDNS 地址尚未生效（请先启动服务）" : "服务尚未启动");
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("url", url));
            toast("已复制：" + url);
        }
    }

    // ---------------------------------------------------------------- 检查更新（GitHub）

    private static final String UPDATE_API = "https://api.github.com/repos/siluo-and-line/LanFileManager/releases/latest";
    private static final String RELEASES_PAGE = "https://github.com/siluo-and-line/LanFileManager/releases";

    private String currentVersionName() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return pi.versionName == null ? "0.0.0" : pi.versionName;
        } catch (Exception e) {
            return "0.0.0";
        }
    }

    private static int compareVersion(String a, String b) {
        String[] pa = a.replaceFirst("^[vV]", "").split("[^0-9]+");
        String[] pb = b.replaceFirst("^[vV]", "").split("[^0-9]+");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int x = 0;
            int y = 0;
            try {
                if (i < pa.length && !pa[i].isEmpty()) x = Integer.parseInt(pa[i]);
            } catch (Exception ignored) {
            }
            try {
                if (i < pb.length && !pb[i].isEmpty()) y = Integer.parseInt(pb[i]);
            } catch (Exception ignored) {
            }
            if (x != y) {
                return x < y ? -1 : 1;
            }
        }
        return 0;
    }

    private void checkForUpdates() {
        final String cur = currentVersionName();
        btnCheckUpdate.setEnabled(false);
        btnCheckUpdate.setText("正在检查…");
        tvUpdate.setText("正在连接 GitHub 检查最新版本…");
        tvUpdate.setTextColor(0xff9aa3b2);
        new Thread(() -> {
            String tag = "";
            String htmlUrl = RELEASES_PAGE;
            String apkUrl = "";
            String body = "";
            String error = "";
            HttpURLConnection conn = null;
            try {
                URL url = new URL(UPDATE_API);
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(12000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("User-Agent", "LanFileManager/" + cur);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                int code = conn.getResponseCode();
                if (code != 200) {
                    throw new IllegalStateException("GitHub 返回 HTTP " + code);
                }
                StringBuilder sb = new StringBuilder();
                try (InputStream is = conn.getInputStream();
                     BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    char[] buf = new char[4096];
                    int len;
                    while ((len = br.read(buf)) > 0 && sb.length() < 512 * 1024) {
                        sb.append(buf, 0, len);
                    }
                }
                JSONObject rel = new JSONObject(sb.toString());
                tag = rel.optString("tag_name", "").trim();
                String h = rel.optString("html_url", "").trim();
                if (!h.isEmpty()) {
                    htmlUrl = h;
                }
                body = rel.optString("body", "");
                JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.optJSONObject(i);
                        if (a == null) {
                            continue;
                        }
                        String nm = a.optString("name", "");
                        if (nm.toLowerCase().endsWith(".apk")) {
                            String dl = a.optString("browser_download_url", "");
                            if (!dl.isEmpty()) {
                                apkUrl = dl;
                                break;
                            }
                        }
                    }
                }
                if (tag.isEmpty()) {
                    throw new IllegalStateException("未找到版本信息");
                }
            } catch (Exception e) {
                String m = e.getMessage();
                error = (m == null || m.trim().isEmpty()) ? e.getClass().getSimpleName() : m;
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
            final String ftag = tag;
            final String fhtml = htmlUrl;
            final String fapk = apkUrl;
            final String fbody = body;
            final String ferr = error;
            runOnUiThread(() -> {
                btnCheckUpdate.setEnabled(true);
                btnCheckUpdate.setText("检查更新（GitHub）");
                if (!ferr.isEmpty()) {
                    tvUpdate.setText("检查更新失败：" + ferr + "\n请确认手机已联网，或直接访问 " + RELEASES_PAGE);
                    tvUpdate.setTextColor(0xffff8c87);
                    toast("检查更新失败：" + ferr);
                    return;
                }
                if (compareVersion(ftag, cur) > 0) {
                    tvUpdate.setText("发现新版本 " + ftag + "（当前 v" + cur + "）");
                    tvUpdate.setTextColor(0xff4fd18b);
                    String notes = fbody == null ? "" : fbody.trim();
                    if (notes.length() > 600) {
                        notes = notes.substring(0, 600) + "…";
                    }
                    String msg = "当前版本：v" + cur + "\n最新版本：" + ftag + "\n"
                            + (notes.isEmpty() ? "" : "\n更新内容：\n" + notes + "\n")
                            + "\n是否前往 GitHub 下载新版本？";
                    final String target = fapk.isEmpty() ? fhtml : fapk;
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("发现新版本 " + ftag)
                            .setMessage(msg)
                            .setPositiveButton("前往下载", (d, w) -> {
                                try {
                                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(target)));
                                } catch (Exception ex) {
                                    toast("无法打开浏览器，请手动访问 " + fhtml);
                                }
                            })
                            .setNegativeButton("稍后", null)
                            .show();
                } else {
                    tvUpdate.setText("已是最新版本（v" + cur + "）");
                    tvUpdate.setTextColor(0xff4fd18b);
                    toast("已是最新版本");
                }
            });
        }, "lanfiles-update-check").start();
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}