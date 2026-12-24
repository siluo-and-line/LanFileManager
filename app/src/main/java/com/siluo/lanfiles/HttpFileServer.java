package com.siluo.lanfiles;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 极简 HTTP/1.1 文件服务端（无第三方依赖）。
 *
 * 只绑定在探测到的局域网 IPv4 地址上，并在连接层再次校验对端必须是私有/回环地址，
 * 因此仅局域网设备可以访问。
 *
 * 网页接口：
 *   GET  /                      内置网页
 *   GET  /static/<file>         网页静态资源
 *   GET  /api/info              设备/存储/根目录信息
 *   GET  /api/list?path=        列出目录
 *   GET  /api/download?path=    下载文件（支持 Range）；path 为文件夹时流式打包成 ZIP 下载
 *   GET  /api/view?path=        内联预览（Content-Disposition: inline）
 *   GET  /api/text?path=&max=   读取文本文件内容（默认 512KB）
 *   POST /api/upload?path=&name=&overwrite=1   原始请求体上传
 *   GET  /api/upload?path=&uploadId=           查询续传进度（已收到的字节数）
 *   POST /api/upload?path=&name=&uploadId=&offset=&total=  分片/续传上传（可带 cancel=1 取消）
 *   POST /api/mkdir?path=&name=
 *   POST /api/rename?path=&name=
 *   POST /api/delete?path=
 *   POST /api/move?src=&dstDir=
 *   POST /api/copy?src=&dstDir=
 */
public final class HttpFileServer {

    private static final int MAX_HEADER = 64 * 1024;
    private static final int BUF_SIZE = 64 * 1024;
    private static final int WORKER_THREADS = 12;
    private static final int MAX_QUEUED = 128;
    /** 续传上传的临时分片目录（位于目标目录下，隐藏且不出现在文件列表中）。 */
    private static final String TMP_DIR_NAME = ".lanfiles-tmp";

    private final Context appContext;
    private final InetAddress bindAddress;
    private final int port;
    private final File primaryRoot;
    /** 当前启用的局域网多设备组网发现实例（未开启时为 null）。 */
    private volatile MeshDiscovery mesh;

    private volatile boolean running = false;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private ThreadPoolExecutor pool;
    /** 最近一次收到 HTTP 请求的时间（0 表示启动后还没有任何请求），用于“智能保活”按需持有 WakeLock。 */
    private volatile long lastActivityAt = 0;

    public long lastActivityAt() {
        return lastActivityAt;
    }

    /** 由 FileServerService 在组网启动 / 停止时注入。 */
    public void setMesh(MeshDiscovery m) {
        this.mesh = m;
    }

    public HttpFileServer(Context context, InetAddress bindAddress, int port) {
        this.appContext = context.getApplicationContext();
        this.bindAddress = bindAddress;
        this.port = port;
        this.primaryRoot = Environment.getExternalStorageDirectory();
    }

    public void start() throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(bindAddress, port), 64);
        serverSocket = ss;
        running = true;
        AtomicInteger num = new AtomicInteger();
        pool = new ThreadPoolExecutor(
                WORKER_THREADS, WORKER_THREADS, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(MAX_QUEUED),
                r -> {
                    Thread t = new Thread(r, "lanfiles-http-" + num.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                });
        acceptThread = new Thread(this::acceptLoop, "lanfiles-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public void stop() {
        running = false;
        ServerSocket ss = serverSocket;
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
        if (pool != null) {
            pool.shutdownNow();
        }
        if (acceptThread != null) {
            acceptThread.interrupt();
        }
    }

    public boolean isRunning() {
        return running;
    }

    // ---------------------------------------------------------------- socket

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                try {
                    pool.execute(() -> handle(client));
                } catch (RejectedExecutionException e) {
                    closeQuietly(client);
                }
            } catch (IOException e) {
                if (running) {
                    // 单个 accept 异常不退出，继续监听
                    continue;
                }
                break;
            }
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    private void handle(Socket socket) {
        lastActivityAt = System.currentTimeMillis();
        try (Socket client = socket) {
            client.setSoTimeout(30000);
            client.setTcpNoDelay(true);
            InetAddress remote = client.getInetAddress();
            boolean allowed = remote != null && (remote.isLoopbackAddress()
                    || remote.isSiteLocalAddress() || remote.isLinkLocalAddress());
            InputStream in = new BufferedInputStream(client.getInputStream(), 8192);
            OutputStream out = new BufferedOutputStream(client.getOutputStream(), BUF_SIZE);
            if (!allowed) {
                sendJson(out, 403, errorJson("仅允许局域网内的设备访问"));
                return;
            }
            byte[] rawHead = readHead(in);
            if (rawHead == null) {
                return;
            }
            String head = new String(rawHead, StandardCharsets.ISO_8859_1);
            String[] lines = head.split("\r\n");
            if (lines.length == 0 || lines[0].trim().isEmpty()) {
                sendJson(out, 400, errorJson("请求格式错误"));
                return;
            }
            String[] parts = lines[0].trim().split(" ");
            if (parts.length < 3) {
                sendJson(out, 400, errorJson("请求格式错误"));
                return;
            }
            String method = parts[0].toUpperCase(Locale.ROOT);
            String target = parts[1];
            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) {
                    headers.put(lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT),
                            lines[i].substring(c + 1).trim());
                }
            }
            String rawPath = target;
            String query = "";
            int qi = target.indexOf('?');
            if (qi >= 0) {
                rawPath = target.substring(0, qi);
                query = target.substring(qi + 1);
            }
            // 访问密码（HTTP Basic）：在 App 内设置后保存的是 SHA-256(UTF-8 密码) 十六进制摘要；为空表示不启用
            // 组网设备之间的代理与投递请求携带内部标识头，来源 IP 与在线组网设备匹配时免密；
            // 浏览器直连仍按访问密码校验，组网内客户端只需登录入口设备即可统一操作所有设备。
            boolean meshPeer = meshAllowsPeerRequest(remote, headers, rawPath);
            if (!meshPeer && !checkAuth(headers, out)) {
                return;
            }
            try {
                route(method, rawPath, query, parseQuery(query), headers, in, out, remote);
            } catch (SecurityException se) {
                sendJson(out, 403, errorJson(msg(se, "禁止访问该路径")));
            } catch (Exception e) {
                try {
                    sendJson(out, 500, errorJson("服务器错误：" + msg(e, "未知错误")));
                } catch (IOException ignored) {
                }
            }
        } catch (IOException ignored) {
            // 客户端断开等
        } catch (Exception e) {
            // 兜底，避免线程池里抛出未捕获异常
        }
    }

    // ---------------------------------------------------------------- 访问密码（HTTP Basic）

    /**
     * 校验 Authorization: Basic。未设置密码时直接放行；校验失败返回 401 + WWW-Authenticate，
     * 浏览器会自动弹出登录框（用户名任意，只校验密码）；XHR/fetch 则收到 JSON 错误信息。
     */
    private boolean checkAuth(Map<String, String> headers, OutputStream out) throws IOException {
        String want = passwordHash();
        if (want.isEmpty()) {
            return true;
        }
        String auth = headers.get("authorization");
        if (auth != null) {
            String v = auth.trim();
            if (v.length() > 6 && v.substring(0, 6).equalsIgnoreCase("basic ")) {
                try {
                    byte[] dec = Base64.decode(v.substring(6).trim(), Base64.DEFAULT);
                    String s = new String(dec, StandardCharsets.UTF_8);
                    int c = s.indexOf(':');
                    if (c >= 0) {
                        String pass = s.substring(c + 1);
                        if (MessageDigest.isEqual(sha256Hex(pass).getBytes(StandardCharsets.US_ASCII),
                                want.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII))) {
                            return true;
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }
        // 延迟 250ms，增加暴力猜测成本
        try {
            Thread.sleep(250);
        } catch (InterruptedException ignored) {
        }
        byte[] body = errorJson("需要访问密码，请在登录框中输入密码（用户名任意）").getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(256);
        sb.append("HTTP/1.1 401 Unauthorized\r\n");
        sb.append("Content-Type: application/json; charset=utf-8\r\n");
        sb.append("WWW-Authenticate: Basic realm=\"LanFileManager\", charset=\"UTF-8\"\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Cache-Control: no-store\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
        return false;
    }

    private String passwordHash() {
        try {
            String h = appContext.getSharedPreferences("lanfiles", Context.MODE_PRIVATE)
                    .getString("password_hash", "");
            return h == null ? "" : h.trim();
        } catch (Exception e) {
            return "";
        }
    }

    /** SHA-256 → 小写十六进制。 */
    public static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String msg(Throwable t, String fallback) {
        String m = t.getMessage();
        return (m == null || m.isEmpty()) ? fallback : m;
    }

    /** 读取到 \r\n\r\n 为止的请求头字节（不含结尾空行），超限或 EOF 返回 null。 */
    private static byte[] readHead(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(1024);
        int state = 0;
        while (true) {
            int c = in.read();
            if (c < 0) {
                return null;
            }
            bos.write(c);
            if (bos.size() > MAX_HEADER) {
                throw new IOException("请求头过大");
            }
            switch (state) {
                case 0:
                    state = (c == '\r') ? 1 : 0;
                    break;
                case 1:
                    state = (c == '\n') ? 2 : (c == '\r' ? 1 : 0);
                    break;
                case 2:
                    state = (c == '\r') ? 3 : (c == '\n' ? 2 : 0);
                    break;
                case 3:
                    if (c == '\n') {
                        byte[] all = bos.toByteArray();
                        return Arrays.copyOf(all, all.length - 4);
                    }
                    state = (c == '\r') ? 1 : 0;
                    break;
                default:
                    state = 0;
            }
        }
    }

    // ---------------------------------------------------------------- routing

    private void route(String method, String rawPath, String rawQuery, Map<String, String> q,
                       Map<String, String> headers, InputStream in, OutputStream out,
                       InetAddress remote) throws Exception {
        if (rawPath.equals("/") || rawPath.equals("/index.html")) {
            requireGet(method, out);
            serveAsset(out, "www/index.html", "text/html; charset=utf-8");
            return;
        }
        if (rawPath.equals("/favicon.ico")) {
            requireGet(method, out);
            serveAsset(out, "www/favicon.svg", "image/svg+xml");
            return;
        }
        if (rawPath.startsWith("/static/")) {
            requireGet(method, out);
            String name = rawPath.substring("/static/".length());
            if (name.isEmpty() || name.contains("..") || name.contains("\\")) {
                sendJson(out, 404, errorJson("资源不存在"));
                return;
            }
            serveAsset(out, "www/" + name, contentType(name));
            return;
        }
        if (!rawPath.startsWith("/api/")) {
            sendJson(out, 404, errorJson("页面不存在"));
            return;
        }
        String api = rawPath.substring("/api/".length());
        if (api.startsWith("peer/")) {
            handlePeerProxy(method, api.substring("peer/".length()), rawQuery, headers, in, out);
            return;
        }
        switch (api) {
            case "info":
                requireGet(method, out);
                handleInfo(out);
                break;
            case "list":
                requireGet(method, out);
                handleList(out, q);
                break;
            case "search":
                requireGet(method, out);
                handleSearch(out, q);
                break;
            case "download":
                requireGet(method, out);
                handleDownload(out, q, headers, false);
                break;
            case "view":
                requireGet(method, out);
                handleDownload(out, q, headers, true);
                break;
            case "text":
                requireGet(method, out);
                handleText(out, q);
                break;
            case "upload":
                if ("GET".equals(method) || "HEAD".equals(method)) {
                    handleUploadStatus(out, q);
                } else {
                    requirePost(method, out);
                    handleUpload(out, q, headers, in);
                }
                break;
            case "mkdir":
                requirePost(method, out);
                handleMkdir(out, q);
                break;
            case "rename":
                requirePost(method, out);
                handleRename(out, q);
                break;
            case "delete":
                requirePost(method, out);
                handleDelete(out, q);
                break;
            case "move":
                requirePost(method, out);
                handleTransfer(out, q, true);
                break;
            case "copy":
                requirePost(method, out);
                handleTransfer(out, q, false);
                break;
            case "peers":
                requireGet(method, out);
                handlePeers(out);
                break;
            case "group/receive":
                requirePost(method, out);
                handleGroupReceive(out, q, headers, in, remote);
                break;
            default:
                sendJson(out, 404, errorJson("接口不存在"));
        }
    }

    private boolean requireGet(String method, OutputStream out) throws IOException {
        if (!"GET".equals(method) && !"HEAD".equals(method)) {
            sendJson(out, 405, errorJson("仅支持 GET"));
            return false;
        }
        return true;
    }

    private boolean requirePost(String method, OutputStream out) throws IOException {
        if (!"POST".equals(method)) {
            sendJson(out, 405, errorJson("仅支持 POST"));
            return false;
        }
        return true;
    }

    // ---------------------------------------------------------------- API: info

    private void handleInfo(OutputStream out) throws Exception {
        JSONObject o = new JSONObject();
        o.put("device", (Build.MANUFACTURER + " " + Build.MODEL).trim());
        o.put("android", Build.VERSION.RELEASE);
        o.put("ip", bindAddress.getHostAddress());
        o.put("port", port);
        JSONArray rootsArr = new JSONArray();
        List<File> rs = canonicalRoots();
        for (File r : rs) {
            JSONObject ro = new JSONObject();
            ro.put("name", labelForRoot(r));
            ro.put("path", r.getAbsolutePath());
            rootsArr.put(ro);
        }
        o.put("roots", rootsArr);
        JSONObject st = new JSONObject();
        try {
            StatFs sf = new StatFs(primaryRoot.getAbsolutePath());
            st.put("total", sf.getTotalBytes());
            st.put("free", sf.getAvailableBytes());
        } catch (Exception ignored) {
            st.put("total", 0);
            st.put("free", 0);
        }
        o.put("storage", st);
        // 设备电量（粘性广播 ACTION_BATTERY_CHANGED，无需注册接收器、无额外权限）
        JSONObject bat = new JSONObject();
        try {
            IntentFilter f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent bi = appContext.registerReceiver(null, f);
            int level = bi == null ? -1 : bi.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = bi == null ? -1 : bi.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            int status = bi == null ? BatteryManager.BATTERY_STATUS_UNKNOWN
                    : bi.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
            int pct = (level >= 0 && scale > 0) ? Math.round(level * 100f / scale) : -1;
            boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
            bat.put("level", pct);
            bat.put("charging", charging);
        } catch (Exception e) {
            bat.put("level", -1);
            bat.put("charging", false);
        }
        o.put("battery", bat);
        sendJson(out, 200, o.toString());
    }

    private String labelForRoot(File root) {
        try {
            if (root.getCanonicalPath().equals(primaryRoot.getCanonicalPath())) {
                return "内部存储";
            }
        } catch (Exception ignored) {
        }
        return root.getName();
    }

    // ---------------------------------------------------------------- API: list

    private void handleList(OutputStream out, Map<String, String> q) throws Exception {
        File dir = resolve(q.get("path"));
        if (!dir.exists()) {
            sendJson(out, 404, errorJson("目录不存在"));
            return;
        }
        if (!dir.isDirectory()) {
            sendJson(out, 400, errorJson("不是文件夹"));
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            sendJson(out, 403, errorJson("无法读取该目录，请确认已授予“所有文件访问权限”"));
            return;
        }
        JSONArray arr = new JSONArray();
        for (File c : children) {
            try {
                String cn = c.getName();
                // 上传/续传的临时分片不对用户展示
                if (cn.equals(TMP_DIR_NAME) || (cn.startsWith(".lanfiles-upload-") && cn.endsWith(".part"))) {
                    continue;
                }
                JSONObject o = new JSONObject();
                o.put("name", c.getName());
                o.put("path", c.getAbsolutePath());
                o.put("dir", c.isDirectory());
                o.put("size", c.isDirectory() ? 0 : c.length());
                o.put("mtime", c.lastModified());
                arr.put(o);
            } catch (Exception ignored) {
            }
        }
        JSONObject res = new JSONObject();
        res.put("path", dir.getAbsolutePath());
        res.put("parent", parentOf(dir));
        res.put("items", arr);
        sendJson(out, 200, res.toString());
    }

    private String parentOf(File dir) {
        File p = dir.getParentFile();
        if (p == null) {
            return "";
        }
        try {
            return isInsideRoots(p) ? p.getAbsolutePath() : "";
        } catch (Exception e) {
            return "";
        }
    }

    // ---------------------------------------------------------------- API: search

    private static final int SEARCH_LIMIT = 200;
    private static final int SEARCH_MAX_SCAN = 20000;
    private static final int SEARCH_MAX_DEPTH = 12;

    private static final class SearchHit {
        final JSONObject json;
        final int score;
        final int depth;

        SearchHit(JSONObject json, int score, int depth) {
            this.json = json;
            this.score = score;
            this.depth = depth;
        }
    }

    /** 递归搜索当前文件夹（含子目录），文件名支持子串与模糊（子序列）匹配。 */
    private void handleSearch(OutputStream out, Map<String, String> q) throws Exception {
        String raw = q.get("q");
        if (raw == null || raw.trim().isEmpty()) {
            sendJson(out, 400, errorJson("请输入搜索关键词"));
            return;
        }
        final String needle = raw.trim().toLowerCase(Locale.ROOT);
        final String[] tokens = needle.split("\\s+");
        final boolean includeHidden = "1".equals(q.get("hidden"));
        File start = resolve(q.get("path"));
        if (!start.exists()) {
            sendJson(out, 404, errorJson("目录不存在"));
            return;
        }
        if (!start.isDirectory()) {
            sendJson(out, 400, errorJson("不是文件夹"));
            return;
        }

        List<SearchHit> hits = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        int[] scanned = new int[]{0};
        ArrayDeque<File> queue = new ArrayDeque<>();
        ArrayDeque<Integer> depths = new ArrayDeque<>();
        queue.add(start);
        depths.add(0);
        String rootAbs = start.getAbsolutePath();
        visited.add(start.getCanonicalPath());

        while (!queue.isEmpty() && scanned[0] < SEARCH_MAX_SCAN) {
            File dir = queue.poll();
            int depth = depths.poll();
            File[] children = dir.listFiles();
            if (children == null) {
                continue;
            }
            for (File c : children) {
                if (scanned[0] >= SEARCH_MAX_SCAN) {
                    break;
                }
                scanned[0]++;
                String name = c.getName();
                if (name.equals(TMP_DIR_NAME) || (name.startsWith(".lanfiles-upload-") && name.endsWith(".part"))) {
                    continue;
                }
                if (!includeHidden && name.startsWith(".")) {
                    continue;
                }
                boolean isDir = c.isDirectory();
                int score = fuzzyScore(name, needle, tokens);
                if (score >= 0) {
                    try {
                        JSONObject o = new JSONObject();
                        o.put("name", name);
                        o.put("path", c.getAbsolutePath());
                        o.put("dir", isDir);
                        o.put("size", isDir ? 0 : c.length());
                        o.put("mtime", c.lastModified());
                        String p = c.getAbsolutePath();
                        o.put("rel", p.startsWith(rootAbs + File.separator) ? p.substring(rootAbs.length() + 1) : name);
                        hits.add(new SearchHit(o, score, depth));
                    } catch (Exception ignored) {
                    }
                }
                if (isDir && depth < SEARCH_MAX_DEPTH) {
                    try {
                        String canon = c.getCanonicalPath();
                        if (visited.add(canon)) {
                            queue.add(c);
                            depths.add(depth + 1);
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        hits.sort((a, b) -> {
            if (a.score != b.score) {
                return b.score - a.score;
            }
            if (a.depth != b.depth) {
                return a.depth - b.depth;
            }
            return String.valueOf(a.json.optString("name")).compareToIgnoreCase(String.valueOf(b.json.optString("name")));
        });

        JSONArray arr = new JSONArray();
        for (int i = 0; i < hits.size() && i < SEARCH_LIMIT; i++) {
            arr.put(hits.get(i).json);
        }
        JSONObject res = new JSONObject();
        res.put("root", rootAbs);
        res.put("q", raw.trim());
        res.put("count", arr.length());
        res.put("total", hits.size());
        res.put("truncated", hits.size() > SEARCH_LIMIT || scanned[0] >= SEARCH_MAX_SCAN);
        res.put("scanned", scanned[0]);
        res.put("items", arr);
        sendJson(out, 200, res.toString());
    }

    /** 子串命中得分最高；否则按字符顺序子序列模糊匹配；多关键词需全部命中。 */
    private static int fuzzyScore(String name, String needle, String[] tokens) {
        int s = fuzzyOne(name, needle);
        if (s >= 0) {
            return s + 100;
        }
        if (tokens.length <= 1) {
            return -1;
        }
        int sum = 0;
        for (String t : tokens) {
            int one = fuzzyOne(name, t);
            if (one < 0) {
                return -1;
            }
            sum += one;
        }
        return sum / tokens.length;
    }

    private static int fuzzyOne(String name, String needle) {
        String n = name.toLowerCase(Locale.ROOT);
        int idx = n.indexOf(needle);
        if (idx >= 0) {
            int base = n.equals(needle) ? 1200 : 1000;
            return base - Math.min(idx, 200);
        }
        // 模糊匹配：needle 的每个字符按顺序出现在文件名中即可（子序列匹配）
        int pos = 0;
        int gaps = 0;
        int first = -1;
        for (int i = 0; i < needle.length(); i++) {
            char ch = needle.charAt(i);
            int found = n.indexOf(ch, pos);
            if (found < 0) {
                return -1;
            }
            if (first < 0) {
                first = found;
            }
            gaps += found - pos;
            pos = found + 1;
        }
        return 600 - Math.min(gaps * 4, 300) - Math.min(first * 2, 120);
    }

    // ---------------------------------------------------------------- API: text

    private void handleText(OutputStream out, Map<String, String> q) throws Exception {
        File f = resolve(q.get("path"));
        if (!f.exists()) {
            sendJson(out, 404, errorJson("文件不存在"));
            return;
        }
        if (!f.isFile()) {
            sendJson(out, 400, errorJson("不是文件"));
            return;
        }
        if (!f.canRead()) {
            sendJson(out, 403, errorJson("文件不可读"));
            return;
        }
        int max = 512 * 1024;
        String ms = q.get("max");
        if (ms != null) {
            try {
                max = Math.max(1024, Math.min(2 * 1024 * 1024, Integer.parseInt(ms)));
            } catch (NumberFormatException ignored) {
            }
        }
        long size = f.length();
        boolean truncated = size > max;
        int want = (int) Math.min(size, max);
        byte[] buf = new byte[want];
        int got = 0;
        try (FileInputStream fis = new FileInputStream(f)) {
            while (got < want) {
                int r = fis.read(buf, got, want - got);
                if (r < 0) {
                    break;
                }
                got += r;
            }
        }
        if (got < want) {
            buf = Arrays.copyOf(buf, got);
        }
        int checkLen = Math.min(buf.length, 8192);
        for (int i = 0; i < checkLen; i++) {
            if (buf[i] == 0) {
                sendJson(out, 415, errorJson("这不是文本文件"));
                return;
            }
        }
        JSONObject res = new JSONObject();
        res.put("content", new String(buf, StandardCharsets.UTF_8));
        res.put("truncated", truncated);
        res.put("size", size);
        sendJson(out, 200, res.toString());
    }

    // ---------------------------------------------------------------- API: download / view

    private void handleDownload(OutputStream out, Map<String, String> q,
                                Map<String, String> headers, boolean inline) throws Exception {
        File f = resolve(q.get("path"));
        if (!f.exists()) {
            sendJson(out, 404, errorJson("文件不存在"));
            return;
        }
        if (f.isDirectory()) {
            handleDownloadZip(out, f);
            return;
        }
        if (!f.canRead()) {
            sendJson(out, 403, errorJson("文件不可读"));
            return;
        }
        long size = f.length();
        long start = 0;
        long end = size - 1;
        boolean partial = false;
        String range = headers.get("range");
        if (range != null && range.startsWith("bytes=") && size > 0) {
            String r = range.substring(6).trim();
            int comma = r.indexOf(',');
            if (comma >= 0) {
                r = r.substring(0, comma);
            }
            int dash = r.indexOf('-');
            if (dash >= 0) {
                String s1 = r.substring(0, dash).trim();
                String s2 = r.substring(dash + 1).trim();
                try {
                    if (s1.isEmpty()) {
                        long suffix = Long.parseLong(s2);
                        start = Math.max(0, size - suffix);
                        end = size - 1;
                    } else {
                        start = Long.parseLong(s1);
                        if (!s2.isEmpty()) {
                            end = Math.min(size - 1, Long.parseLong(s2));
                        }
                    }
                    partial = true;
                } catch (NumberFormatException ignored) {
                    start = 0;
                    end = size - 1;
                    partial = false;
                }
                if (partial && (start < 0 || start >= size || start > end)) {
                    String h = "HTTP/1.1 416 Range Not Satisfiable\r\n"
                            + "Content-Range: bytes */" + size + "\r\n"
                            + "Content-Length: 0\r\nConnection: close\r\n\r\n";
                    out.write(h.getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    return;
                }
            }
        }
        long len = end - start + 1;
        StringBuilder sb = new StringBuilder(512);
        sb.append("HTTP/1.1 ").append(partial ? "206 Partial Content" : "200 OK").append("\r\n");
        sb.append("Content-Type: ").append(contentType(f.getName())).append("\r\n");
        sb.append("Content-Length: ").append(len).append("\r\n");
        sb.append("Accept-Ranges: bytes\r\n");
        if (partial) {
            sb.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(size).append("\r\n");
        }
        sb.append("Content-Disposition: ").append(inline ? "inline" : "attachment")
                .append("; filename=\"").append(asciiName(f.getName()))
                .append("\"; filename*=UTF-8''").append(rfc5987(f.getName())).append("\r\n");
        sb.append("Cache-Control: no-store\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        try (FileInputStream fis = new FileInputStream(f)) {
            long skipped = 0;
            while (skipped < start) {
                long n = fis.skip(start - skipped);
                if (n <= 0) {
                    break;
                }
                skipped += n;
            }
            byte[] buf = new byte[BUF_SIZE];
            long remain = len;
            while (remain > 0) {
                int r = fis.read(buf, 0, (int) Math.min(buf.length, remain));
                if (r < 0) {
                    break;
                }
                out.write(buf, 0, r);
                remain -= r;
            }
        } catch (IOException ignored) {
            // 客户端中断下载：正常现象
        }
        out.flush();
    }

    /**
     * 文件夹打包下载：边遍历边压缩，以 Transfer-Encoding: chunked 流式发送 ZIP，不占用额外存储、无大小上限（自动 ZIP64）。
     * 压缩包内顶层目录名 = 文件夹名（根目录为“内部存储”），条目名使用 UTF-8 编码。
     */
    private void handleDownloadZip(OutputStream out, File dir) throws Exception {
        if (!dir.canRead()) {
            sendJson(out, 403, errorJson("文件夹不可读"));
            return;
        }
        String rootName = zipBaseName(dir);
        String zipFile = rootName + ".zip";
        StringBuilder sb = new StringBuilder(512);
        sb.append("HTTP/1.1 200 OK\r\n");
        sb.append("Content-Type: application/zip\r\n");
        sb.append("Transfer-Encoding: chunked\r\n");
        sb.append("Accept-Ranges: none\r\n");
        sb.append("Content-Disposition: attachment; filename=\"").append(asciiName(zipFile))
                .append("\"; filename*=UTF-8''").append(rfc5987(zipFile)).append("\r\n");
        sb.append("Cache-Control: no-store\r\nConnection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));

        ChunkedOutputStream chunk = new ChunkedOutputStream(out);
        try (ZipOutputStream zos = new ZipOutputStream(chunk, StandardCharsets.UTF_8)) {
            ZipEntry rootEntry = new ZipEntry(rootName + "/");
            long rootMtime = dir.lastModified();
            if (rootMtime > 0) {
                rootEntry.setTime(rootMtime);
            }
            zos.putNextEntry(rootEntry);
            zos.closeEntry();
            zipWalk(zos, dir, rootName);
            zos.finish();
        } catch (Exception e) {
            // 客户端取消下载 / 源文件读取失败：直接关闭连接即可
        }
    }

    /** 压缩包名：存储根目录用中文标签（如“内部存储”），其余取文件夹名。 */
    private String zipBaseName(File dir) {
        try {
            if (dir.getCanonicalPath().equals(primaryRoot.getCanonicalPath())) {
                return "内部存储";
            }
        } catch (Exception ignored) {
        }
        String n = dir.getName();
        return (n == null || n.isEmpty()) ? "folder" : n;
    }

    /** 递归写入 ZIP 条目（目录条目以 / 结尾，空目录也会保留）。跳过上传临时分片。 */
    private static void zipWalk(ZipOutputStream zos, File dir, String prefix) throws IOException {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        Arrays.sort(children, Comparator.comparing(File::getName, String.CASE_INSENSITIVE_ORDER));
        byte[] buf = new byte[BUF_SIZE];
        for (File c : children) {
            String name = c.getName();
            if (name.equals(TMP_DIR_NAME) || (name.startsWith(".lanfiles-upload-") && name.endsWith(".part"))) {
                continue;
            }
            String rel = prefix + "/" + name;
            long lm = c.lastModified();
            if (c.isDirectory()) {
                ZipEntry de = new ZipEntry(rel + "/");
                if (lm > 0) {
                    de.setTime(lm);
                }
                zos.putNextEntry(de);
                zos.closeEntry();
                zipWalk(zos, c, rel);
            } else if (c.isFile()) {
                FileInputStream fis;
                try {
                    fis = new FileInputStream(c);
                } catch (IOException e) {
                    continue; // 单个文件打不开（权限等）：跳过
                }
                try (InputStream in = fis) {
                    ZipEntry ze = new ZipEntry(rel);
                    if (lm > 0) {
                        ze.setTime(lm);
                    }
                    zos.putNextEntry(ze);
                    int r;
                    while ((r = in.read(buf)) > 0) {
                        zos.write(buf, 0, r);
                    }
                    zos.closeEntry();
                }
            }
        }
    }

    /** 极简 chunked 输出流：攒满 64KB 发一个 chunk，close() 写终止块（不关闭底层流）。 */
    private static final class ChunkedOutputStream extends OutputStream {
        private static final byte[] CRLF = {'\r', '\n'};
        private static final byte[] LAST_CHUNK = {'0', '\r', '\n', '\r', '\n'};

        private final OutputStream out;
        private final byte[] buf = new byte[BUF_SIZE];
        private int pos = 0;

        ChunkedOutputStream(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) throws IOException {
            if (pos == buf.length) {
                flush();
            }
            buf[pos++] = (byte) b;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            while (len > 0) {
                int n = Math.min(len, buf.length - pos);
                System.arraycopy(b, off, buf, pos, n);
                pos += n;
                off += n;
                len -= n;
                if (pos == buf.length) {
                    flush();
                }
            }
        }

        @Override
        public void flush() throws IOException {
            if (pos > 0) {
                out.write((Integer.toHexString(pos) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(buf, 0, pos);
                out.write(CRLF);
                out.flush();
                pos = 0;
            }
        }

        @Override
        public void close() throws IOException {
            flush();
            out.write(LAST_CHUNK);
            out.flush();
        }
    }

    // ---------------------------------------------------------------- API: upload

    /** 查询续传进度：返回服务端已收到的字节数。 */
    private void handleUploadStatus(OutputStream out, Map<String, String> q) throws Exception {
        String uploadId = q.get("uploadId");
        if (uploadId == null) {
            sendJson(out, 400, errorJson("缺少 uploadId"));
            return;
        }
        if (!isValidUploadId(uploadId)) {
            sendJson(out, 400, errorJson("uploadId 不合法"));
            return;
        }
        File dir = resolve(q.get("path"));
        if (!dir.isDirectory()) {
            sendJson(out, 400, errorJson("目标文件夹不存在"));
            return;
        }
        File part = partFile(dir, uploadId);
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("offset", part.isFile() ? part.length() : 0L);
        sendJson(out, 200, res.toString());
    }

    /**
     * 上传。带 uploadId 时走可续传协议：
     *   - offset 必须等于服务端已收到的字节数（不一致返回 409 并告知实际 offset）；
     *   - 本次请求体追加到 <目标目录>/.lanfiles-tmp/<uploadId>.part；
     *   - 收满 total 字节（或未声明 total）后原子落盘为正式文件；
     *   - 客户端中途断开时已写入的字节保留，下次用相同 uploadId 从该位置继续；
     *   - cancel=1 删除临时分片。
     * 不带 uploadId 时保持原来的单请求直传行为。
     */
    private void handleUpload(OutputStream out, Map<String, String> q,
                              Map<String, String> headers, InputStream in) throws Exception {
        String name = q.get("name");
        if (name == null) {
            String h = headers.get("x-file-name");
            if (h != null) {
                name = decode(h);
            }
        }
        try {
            name = validName(name);
        } catch (IllegalArgumentException e) {
            sendJson(out, 400, errorJson(e.getMessage()));
            return;
        }
        File dir = resolve(q.get("path"));
        if (!dir.isDirectory()) {
            sendJson(out, 400, errorJson("目标文件夹不存在"));
            return;
        }
        if (!dir.canWrite()) {
            sendJson(out, 403, errorJson("目标文件夹没有写入权限"));
            return;
        }
        boolean overwrite = "1".equals(q.get("overwrite"));
        File dest = new File(dir, name);
        if (dest.exists()) {
            if (dest.isDirectory()) {
                sendJson(out, 409, errorJson("存在同名文件夹"));
                return;
            }
            if (!overwrite) {
                sendJson(out, 409, errorJson("已存在同名文件"));
                return;
            }
        }
        String uploadId = q.get("uploadId");
        if (uploadId != null) {
            handleResumableUpload(out, q, headers, in, dir, dest, name, overwrite, uploadId);
            return;
        }
        File tmp = new File(dir, ".lanfiles-upload-" + System.nanoTime() + ".part");
        long total = 0;
        boolean ok = false;
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                total = readBodyTo(headers, in, fos);
                fos.getFD().sync();
            }
            if (dest.exists() && !dest.delete()) {
                throw new IOException("无法覆盖已存在的文件");
            }
            if (!tmp.renameTo(dest)) {
                try (InputStream is = new FileInputStream(tmp);
                     OutputStream os = new FileOutputStream(dest)) {
                    copyAll(is, os);
                }
                if (!tmp.delete()) {
                    tmp.deleteOnExit();
                }
            }
            ok = true;
        } finally {
            if (!ok && tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("name", name);
        res.put("size", total);
        sendJson(out, 200, res.toString());
    }

    private void handleResumableUpload(OutputStream out, Map<String, String> q,
                                       Map<String, String> headers, InputStream in,
                                       File dir, File dest, String name, boolean overwrite,
                                       String uploadId) throws Exception {
        if (!isValidUploadId(uploadId)) {
            sendJson(out, 400, errorJson("uploadId 不合法"));
            return;
        }
        File part = partFile(dir, uploadId);
        if ("1".equals(q.get("cancel"))) {
            deleteWithRetry(part);
            cleanupTmpDir(dir);
            sendJson(out, 200, okJson());
            return;
        }
        long offset = parseLong(q.get("offset"), 0);
        long total = parseLong(q.get("total"), -1);
        long cur = part.isFile() ? part.length() : 0;
        // 残留分片比目标文件还大：丢弃重来
        if (total >= 0 && cur > total) {
            deleteWithRetry(part);
            cur = 0;
        }
        if (offset < 0 || offset != cur) {
            JSONObject res = new JSONObject();
            res.put("error", "上传偏移不一致，请从服务端记录的位置继续");
            res.put("offset", cur);
            sendJson(out, 409, res.toString());
            return;
        }
        File tmpDir = part.getParentFile();
        if (tmpDir != null && !tmpDir.isDirectory() && !tmpDir.mkdirs()) {
            sendJson(out, 500, errorJson("无法创建临时目录"));
            return;
        }
        long written;
        try (FileOutputStream fos = new FileOutputStream(part, true)) {
            written = cur + readBodyTo(headers, in, fos);
            fos.getFD().sync();
        } catch (IOException e) {
            // 客户端中断（关页面 / 断网 / 暂停）：已写入的字节保留在分片里，等待续传
            long saved = part.isFile() ? part.length() : 0;
            JSONObject res = new JSONObject();
            res.put("error", "上传中断");
            res.put("offset", saved);
            try {
                sendJson(out, 400, res.toString());
            } catch (IOException ignored) {
                // 对端已断开，无法回包
            }
            return;
        }
        if (total >= 0 && written > total) {
            deleteWithRetry(part);
            cleanupTmpDir(dir);
            sendJson(out, 400, errorJson("上传数据超出声明的文件大小"));
            return;
        }
        JSONObject res = new JSONObject();
        if (total >= 0 && written < total) {
            // 本轮只收到部分数据（分片上传），等待后续请求
            res.put("ok", true);
            res.put("done", false);
            res.put("offset", written);
            res.put("size", written);
            sendJson(out, 200, res.toString());
            return;
        }
        // 已收满：原子落盘为正式文件
        try {
            if (dest.exists() && !dest.delete()) {
                throw new IOException("无法覆盖已存在的文件");
            }
            if (!part.renameTo(dest)) {
                try (InputStream is = new FileInputStream(part);
                     OutputStream os = new FileOutputStream(dest)) {
                    copyAll(is, os);
                }
                if (!deleteWithRetry(part)) {
                    part.deleteOnExit();
                }
            }
            cleanupTmpDir(dir);
        } catch (IOException e) {
            sendJson(out, 500, errorJson("保存文件失败：" + msg(e, "写入出错")));
            return;
        }
        res.put("ok", true);
        res.put("done", true);
        res.put("name", name);
        res.put("size", written);
        sendJson(out, 200, res.toString());
    }

    private static File partFile(File dir, String uploadId) {
        return new File(new File(dir, TMP_DIR_NAME), uploadId + ".part");
    }

    private static void cleanupTmpDir(File dir) {
        File t = new File(dir, TMP_DIR_NAME);
        String[] ls = t.list();
        if (ls != null && ls.length == 0) {
            //noinspection ResultOfMethodCallIgnored
            t.delete();
        }
    }

    private static boolean isValidUploadId(String id) {
        if (id == null || id.isEmpty() || id.length() > 80) {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static long parseLong(String s, long def) {
        if (s == null) {
            return def;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /** 把本次请求体（Content-Length 或 chunked）写入 out，返回写入字节数。 */
    private static long readBodyTo(Map<String, String> headers, InputStream in, OutputStream out) throws IOException {
        String te = headers.get("transfer-encoding");
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
            return copyChunked(in, out);
        }
        long len = -1;
        String cl = headers.get("content-length");
        if (cl != null) {
            try {
                len = Long.parseLong(cl.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        if (len < 0) {
            throw new IOException("缺少 Content-Length");
        }
        return copyFixed(in, out, len);
    }

    private static long copyFixed(InputStream in, OutputStream out, long count) throws IOException {
        byte[] buf = new byte[BUF_SIZE];
        long remain = count;
        while (remain > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, remain));
            if (r < 0) {
                throw new EOFException("上传数据不完整");
            }
            out.write(buf, 0, r);
            remain -= r;
        }
        return count;
    }

    private static long copyChunked(InputStream in, OutputStream out) throws IOException {
        long total = 0;
        byte[] buf = new byte[BUF_SIZE];
        while (true) {
            String line = readAsciiLine(in);
            if (line == null) {
                throw new EOFException("分块数据不完整");
            }
            int semi = line.indexOf(';');
            if (semi >= 0) {
                line = line.substring(0, semi);
            }
            long size;
            try {
                size = Long.parseLong(line.trim(), 16);
            } catch (NumberFormatException e) {
                throw new IOException("分块长度无效");
            }
            if (size == 0) {
                // 读取并丢弃 trailer，直到空行
                while (true) {
                    String t = readAsciiLine(in);
                    if (t == null || t.isEmpty()) {
                        break;
                    }
                }
                break;
            }
            long remain = size;
            while (remain > 0) {
                int r = in.read(buf, 0, (int) Math.min(buf.length, remain));
                if (r < 0) {
                    throw new EOFException("分块数据不完整");
                }
                out.write(buf, 0, r);
                remain -= r;
            }
            total += size;
            readAsciiLine(in); // 块结束的 CRLF
        }
        return total;
    }

    private static String readAsciiLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(16);
        while (true) {
            int c = in.read();
            if (c < 0) {
                return bos.size() == 0 ? null : new String(bos.toByteArray(), StandardCharsets.US_ASCII);
            }
            if (c == '\n') {
                byte[] b = bos.toByteArray();
                int len = b.length;
                if (len > 0 && b[len - 1] == '\r') {
                    len--;
                }
                return new String(b, 0, len, StandardCharsets.US_ASCII);
            }
            bos.write(c);
            if (bos.size() > 8192) {
                throw new IOException("行过长");
            }
        }
    }

    // ---------------------------------------------------------------- API: mkdir / rename / delete / move / copy

    // ---------------------------------------------------------------- API: 局域网多设备组网

    /**
     * 组网内部免密判定：请求必须来自当前在线组网设备的 IP，并携带与该设备 ID 一致的
     * X-LanFiles-Mesh-From 头（由入口设备的代理自动添加）；本机回环仍允许投递到 receive。
     * 这样组网设备之间互访不需要密码，同时局域网内未加入组网的陌生设备仍需密码。
     */
    private boolean meshAllowsPeerRequest(InetAddress remote, Map<String, String> headers, String rawPath) {
        MeshDiscovery m = mesh;
        if (m == null || !m.isRunning() || remote == null) {
            return false;
        }
        if (rawPath != null && rawPath.equals("/api/group/receive") && remote.isLoopbackAddress()) {
            return true;
        }
        String from = headers == null ? null : headers.get("x-lanfiles-mesh-from");
        if (from == null || from.trim().isEmpty()) {
            return false;
        }
        from = from.trim();
        MeshDiscovery.Peer p = m.find(from);
        if (p == null) {
            return false;
        }
        String rip = remote.getHostAddress();
        if (rip == null) {
            return false;
        }
        if (rip.equals(p.ip)) {
            return true;
        }
        return remote.isLoopbackAddress() && from.equals(m.selfId());
    }

    /**
     * 入口设备反向代理：把 /api/peer/&lt;id&gt;/&lt;rest&gt; 原样流式转发给目标组网设备的 /api/&lt;rest&gt;。
     * 采用原始 Socket 转发，完整保留 Range、流式下载、ZIP 打包、上传与 JSON 响应；
     * 读取请求/响应不做整包缓冲，大文件也不占内存。
     */
    private void handlePeerProxy(String method, String peerAndRest, String rawQuery,
                                 Map<String, String> headers, InputStream in, OutputStream out) {
        int slash = peerAndRest.indexOf('/');
        if (slash <= 0 || slash >= peerAndRest.length() - 1) {
            try {
                sendJson(out, 400, errorJson("代理请求格式错误"));
            } catch (IOException ignored) {
            }
            return;
        }
        String rest;
        String peerId;
        try {
            peerId = URLDecoder.decode(peerAndRest.substring(0, slash), "UTF-8").trim();
            rest = peerAndRest.substring(slash + 1);
        } catch (Exception e) {
            try {
                sendJson(out, 400, errorJson("代理请求格式错误"));
            } catch (IOException ignored) {
            }
            return;
        }
        if (rest.isEmpty() || rest.contains("..") || rest.startsWith("/")) {
            try {
                sendJson(out, 400, errorJson("代理请求格式错误"));
            } catch (IOException ignored) {
            }
            return;
        }
        MeshDiscovery m = mesh;
        MeshDiscovery.Peer p = m == null ? null : m.find(peerId);
        if (p == null) {
            try {
                sendJson(out, 404, errorJson("目标设备不在线或未加入组网"));
            } catch (IOException ignored) {
            }
            return;
        }
        Socket sock = new Socket();
        boolean sentHead = false;
        try {
            sock.connect(new InetSocketAddress(p.ip, p.port), 5000);
            sock.setSoTimeout(600000);
            sock.setTcpNoDelay(true);
            InputStream pin = new BufferedInputStream(sock.getInputStream(), BUF_SIZE);
            OutputStream pout = new BufferedOutputStream(sock.getOutputStream(), BUF_SIZE);

            StringBuilder req = new StringBuilder();
            req.append(method).append(" /api/").append(rest);
            if (rawQuery != null && !rawQuery.isEmpty()) {
                req.append('?').append(rawQuery);
            }
            req.append(" HTTP/1.1\r\n");
            req.append("Host: ").append(p.ip).append(':').append(p.port).append("\r\n");
            req.append("Connection: close\r\n");
            req.append("X-LanFiles-Mesh-From: ").append(m.selfId()).append("\r\n");
            String[] forward = {"content-type", "content-length", "transfer-encoding", "range", "if-range", "accept"};
            for (String h : forward) {
                String v = headers.get(h);
                if (v == null || v.isEmpty()) {
                    continue;
                }
                req.append(canonicalHeaderName(h)).append(": ").append(v).append("\r\n");
            }
            req.append("\r\n");
            pout.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));

            String te = headers.get("transfer-encoding");
            long cl = parseLong(headers.get("content-length"), -1);
            if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
                relayChunkedRaw(in, pout);
            } else if (cl > 0) {
                copyFixed(in, pout, cl);
            }
            pout.flush();

            String status = readAsciiLine(pin);
            if (status == null || status.isEmpty()) {
                throw new IOException("目标设备未返回响应");
            }
            StringBuilder resp = new StringBuilder();
            resp.append(status).append("\r\n");
            String line;
            while ((line = readAsciiLine(pin)) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c <= 0) {
                    continue;
                }
                String name = line.substring(0, c).trim();
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.equals("connection") || lower.equals("keep-alive")) {
                    continue;
                }
                resp.append(name).append(": ").append(line.substring(c + 1).trim()).append("\r\n");
            }
            resp.append("Connection: close\r\n\r\n");
            out.write(resp.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            sentHead = true;

            byte[] buf = new byte[BUF_SIZE];
            int n;
            while ((n = pin.read(buf)) >= 0) {
                if (n > 0) {
                    out.write(buf, 0, n);
                }
            }
            out.flush();
        } catch (Exception e) {
            if (!sentHead) {
                try {
                    sendJson(out, 502, errorJson("无法访问该设备：" + msg(e, "请确认对方在线且已启动服务")));
                } catch (IOException ignored) {
                }
            }
        } finally {
            try {
                sock.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static String canonicalHeaderName(String lower) {
        switch (lower) {
            case "content-type": return "Content-Type";
            case "content-length": return "Content-Length";
            case "transfer-encoding": return "Transfer-Encoding";
            case "range": return "Range";
            case "if-range": return "If-Range";
            case "accept": return "Accept";
            default: return lower;
        }
    }

    /** 原样转发 chunked 请求体（保留分块格式供目标设备解码）。 */
    private static void relayChunkedRaw(InputStream in, OutputStream out) throws IOException {
        while (true) {
            String line = readAsciiLine(in);
            if (line == null) {
                return;
            }
            out.write((line + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            int semi = line.indexOf(';');
            String hex = (semi >= 0 ? line.substring(0, semi) : line).trim();
            long size;
            try {
                size = Long.parseLong(hex, 16);
            } catch (Exception e) {
                throw new IOException("分块格式错误");
            }
            if (size == 0) {
                while (true) {
                    String tr = readAsciiLine(in);
                    if (tr == null) {
                        return;
                    }
                    out.write((tr + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    if (tr.isEmpty()) {
                        return;
                    }
                }
            }
            copyFixed(in, out, size);
            int c1 = in.read();
            int c2 = in.read();
            if (c1 >= 0) {
                out.write(c1);
            }
            if (c2 >= 0) {
                out.write(c2);
            }
        }
    }

    /** GET /api/peers：返回本机信息与当前在线的组网设备列表。 */
    private void handlePeers(OutputStream out) throws Exception {
        MeshDiscovery m = mesh;
        boolean enabled = m != null && m.isRunning();
        JSONObject self = new JSONObject();
        self.put("id", enabled ? m.selfId() : "");
        self.put("name", enabled ? m.selfName() : (Build.MANUFACTURER + " " + Build.MODEL).trim());
        self.put("ip", bindAddress.getHostAddress());
        self.put("port", port);
        self.put("url", "http://" + bindAddress.getHostAddress() + ":" + port + "/");
        JSONArray arr = new JSONArray();
        if (enabled) {
            long now = System.currentTimeMillis();
            for (MeshDiscovery.Peer p : m.peers()) {
                JSONObject o = new JSONObject();
                o.put("id", p.id);
                o.put("name", p.name);
                o.put("ip", p.ip);
                o.put("port", p.port);
                o.put("url", p.url());
                o.put("version", p.version == null ? "" : p.version);
                o.put("lastSeen", p.lastSeen);
                o.put("ageMs", Math.max(0, now - p.lastSeen));
                arr.put(o);
            }
        }
        JSONObject res = new JSONObject();
        res.put("enabled", enabled);
        res.put("self", self);
        res.put("peers", arr);
        res.put("count", arr.length());
        sendJson(out, 200, res.toString());
    }

    private static final class PeerHttpException extends IOException {
        final int code;

        PeerHttpException(int code, String detail) {
            super(detail == null || detail.isEmpty() ? ("HTTP " + code) : detail);
            this.code = code;
        }
    }

    private static final class TransferStats {
        int files;
        int dirs;
        long bytes;
    }

    /**
     * 把本机文件 / 文件夹递归复制或移动到组网内目标设备的指定文件夹。
     * 目标设备上的同名冲突：复制自动改名 name (1)，移动返回 409；全部成功后才删除源（move）。
     * 任何中途失败都会清理目标设备上本次创建的顶层目录，源文件保持不动。
     */
    private void transferToPeer(OutputStream out, MeshDiscovery m, MeshDiscovery.Peer peer,
                                File src, String dstDirPath, boolean move) throws Exception {
        String mode = move ? "move" : "copy";
        String destTopPath = null;
        boolean topCreated = false;
        int files = 0;
        int dirs = 0;
        long bytes = 0;
        try {
            if (src.isDirectory()) {
                JSONObject r = peerReceive(m, peer, dstDirPath, src.getName(), "dir", mode, null, 0);
                destTopPath = r.optString("path", "");
                if (destTopPath.isEmpty()) {
                    throw new IOException("目标设备未返回保存路径");
                }
                topCreated = true;
                dirs++;
                TransferStats st = new TransferStats();
                pushDirToPeer(m, peer, src, destTopPath, mode, st);
                files += st.files;
                dirs += st.dirs;
                bytes += st.bytes;
            } else {
                if (!src.canRead()) {
                    sendJson(out, 403, errorJson("源文件不可读"));
                    return;
                }
                long len = src.length();
                JSONObject r = peerReceive(m, peer, dstDirPath, src.getName(), "file", mode, src, len);
                destTopPath = r.optString("path", "");
                if (destTopPath.isEmpty()) {
                    throw new IOException("目标设备未返回保存路径");
                }
                topCreated = true;
                files = 1;
                bytes = len;
            }
            if (move && !deleteRecursive(src)) {
                sendJson(out, 500, errorJson("已复制到目标设备，但删除源失败：" + src.getName()));
                return;
            }
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("op", move ? "move" : "copy");
            res.put("peer", peer.name);
            res.put("peerId", peer.id);
            res.put("name", new File(destTopPath).getName());
            res.put("path", destTopPath);
            res.put("files", files);
            res.put("dirs", dirs);
            res.put("size", bytes);
            sendJson(out, 200, res.toString());
        } catch (PeerHttpException pe) {
            if (topCreated && destTopPath != null) {
                cleanupPeerPath(m, peer, destTopPath);
            }
            int code = pe.code == 409 ? 409 : 502;
            sendJson(out, code, errorJson((move ? "移动" : "复制") + "失败：" + pe.getMessage()));
        } catch (Exception e) {
            if (topCreated && destTopPath != null) {
                cleanupPeerPath(m, peer, destTopPath);
            }
            sendJson(out, 502, errorJson((move ? "移动" : "复制") + "失败：" + msg(e, "无法连接目标设备")));
        }
    }

    /** 递归把源文件夹的子目录与文件逐个流式推送到目标设备对应目录。 */
    private void pushDirToPeer(MeshDiscovery m, MeshDiscovery.Peer peer, File dir,
                               String remoteDirPath, String mode, TransferStats st) throws Exception {
        File[] cs = dir.listFiles();
        if (cs == null) {
            throw new IOException("无法读取文件夹：" + dir.getName());
        }
        Arrays.sort(cs, Comparator.comparing(File::getName));
        for (File c : cs) {
            if (c.isDirectory()) {
                JSONObject r = peerReceive(m, peer, remoteDirPath, c.getName(), "dir", mode, null, 0);
                String childRemote = r.optString("path", "");
                if (childRemote.isEmpty()) {
                    throw new IOException("目标设备未返回文件夹路径：" + c.getName());
                }
                st.dirs++;
                pushDirToPeer(m, peer, c, childRemote, mode, st);
            } else {
                if (!c.canRead()) {
                    throw new IOException("文件不可读：" + c.getName());
                }
                long len = c.length();
                peerReceive(m, peer, remoteDirPath, c.getName(), "file", mode, c, len);
                st.files++;
                st.bytes += len;
            }
        }
    }

    /**
     * 调用目标设备的组网接收接口：kind=dir 创建文件夹；kind=file 固定长度流式上传文件。
     * 自动附带 X-LanFiles-Mesh-From（组网来源免密），返回目标设备 JSON。
     */
    private JSONObject peerReceive(MeshDiscovery m, MeshDiscovery.Peer peer,
                                   String dir, String name, String kind, String mode,
                                   File file, long len) throws Exception {
        String target = "http://" + peer.ip + ":" + peer.port + "/api/group/receive?dir="
                + URLEncoder.encode(dir, "UTF-8")
                + "&name=" + URLEncoder.encode(name, "UTF-8")
                + "&kind=" + URLEncoder.encode(kind, "UTF-8")
                + "&mode=" + URLEncoder.encode(mode, "UTF-8")
                + "&from=" + URLEncoder.encode(m.selfId(), "UTF-8")
                + "&fromName=" + URLEncoder.encode(m.selfName(), "UTF-8");
        HttpURLConnection conn = null;
        try {
            URL url = new URL(target);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(120000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Content-Type", "application/octet-stream");
            conn.setRequestProperty("User-Agent", "LanFileManager-Mesh/" + m.version());
            conn.setRequestProperty("X-LanFiles-Mesh-From", m.selfId());
            if ("file".equals(kind)) {
                conn.setFixedLengthStreamingMode(len);
                try (OutputStream os = conn.getOutputStream(); InputStream is = new FileInputStream(file)) {
                    copyAll(is, os);
                }
            } else {
                conn.setFixedLengthStreamingMode(0);
                try (OutputStream os = conn.getOutputStream()) {
                    // 0 字节请求体
                }
            }
            int code = conn.getResponseCode();
            InputStream rs = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            String body = "";
            if (rs != null) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                try (InputStream r = rs) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = r.read(buf)) > 0 && bos.size() < 32768) {
                        bos.write(buf, 0, n);
                    }
                }
                body = bos.toString("UTF-8");
            }
            JSONObject j = null;
            try {
                j = new JSONObject(body);
            } catch (Exception ignored) {
            }
            if (code == 200 && j != null && j.optBoolean("ok", false)) {
                return j;
            }
            String detail = (j != null && j.has("error")) ? j.optString("error") : ("目标设备返回 HTTP " + code);
            throw new PeerHttpException(code, detail);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /** 跨设备复制 / 移动中途失败时，清理目标设备上本次创建的顶层项。 */
    private void cleanupPeerPath(MeshDiscovery m, MeshDiscovery.Peer peer, String remotePath) {
        HttpURLConnection conn = null;
        try {
            URL u = new URL("http://" + peer.ip + ":" + peer.port + "/api/delete?path="
                    + URLEncoder.encode(remotePath, "UTF-8"));
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(8000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(0);
            conn.setRequestProperty("X-LanFiles-Mesh-From", m.selfId());
            try (OutputStream os = conn.getOutputStream()) {
                // 0 字节请求体
            }
            conn.getResponseCode();
        } catch (Exception ignored) {
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * POST /api/group/receive?dir=&name=&kind=file|dir&mode=copy|move&from=&fromName=
     * 接收组网设备复制 / 移动过来的文件或文件夹（存入 dir 指定的目标文件夹；未指定时兼容旧行为存入 Download）。
     * copy：重名自动改名 name (1).ext；move：目标已存在同名项目返回 409。
     */
    private void handleGroupReceive(OutputStream out, Map<String, String> q, Map<String, String> headers,
                                    InputStream in, InetAddress remote) throws Exception {
        MeshDiscovery m = mesh;
        if (m == null || !m.isRunning()) {
            sendJson(out, 403, errorJson("未开启局域网多设备组网模式"));
            return;
        }
        boolean fromPeer = remote != null && (remote.isLoopbackAddress() || m.isKnownPeerIp(remote.getHostAddress()));
        if (!fromPeer) {
            sendJson(out, 403, errorJson("来源设备未加入组网"));
            return;
        }
        String kind = q.get("kind");
        kind = (kind == null || kind.trim().isEmpty()) ? "file" : kind.trim();
        if (!"file".equals(kind) && !"dir".equals(kind)) {
            sendJson(out, 400, errorJson("不支持的接收类型"));
            return;
        }
        String mode = q.get("mode");
        mode = (mode == null || mode.trim().isEmpty()) ? "copy" : mode.trim();
        if (!"copy".equals(mode) && !"move".equals(mode)) {
            sendJson(out, 400, errorJson("不支持的操作类型"));
            return;
        }
        String name;
        try {
            name = validName(q.get("name"));
        } catch (IllegalArgumentException e) {
            sendJson(out, 400, errorJson(e.getMessage()));
            return;
        }
        String dirParam = q.get("dir");
        File base;
        if (dirParam == null || dirParam.trim().isEmpty()) {
            base = new File(primaryRoot, "Download");
            if (!base.isDirectory() && !base.mkdirs()) {
                base = primaryRoot;
            }
        } else {
            try {
                base = resolve(dirParam.trim());
            } catch (SecurityException se) {
                sendJson(out, 403, errorJson(msg(se, "禁止访问该路径")));
                return;
            } catch (Exception e) {
                sendJson(out, 400, errorJson("目标文件夹不存在"));
                return;
            }
        }
        if (base == null || !base.isDirectory()) {
            sendJson(out, 400, errorJson("目标文件夹不存在"));
            return;
        }
        if (!base.canWrite() || !isInsideRoots(base)) {
            sendJson(out, 403, errorJson("目标文件夹不可写"));
            return;
        }
        File dest;
        if ("move".equals(mode)) {
            dest = new File(base, name);
            if (dest.exists()) {
                sendJson(out, 409, errorJson("目标位置已存在同名项目"));
                return;
            }
        } else {
            dest = uniqueDest(base, name);
        }
        String fromName = q.get("fromName") == null ? "" : q.get("fromName");
        if ("dir".equals(kind)) {
            if (!dest.mkdirs()) {
                sendJson(out, 500, errorJson("创建文件夹失败，可能没有写入权限"));
                return;
            }
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("name", dest.getName());
            res.put("size", 0);
            res.put("path", dest.getAbsolutePath());
            res.put("kind", "dir");
            res.put("fromName", fromName);
            sendJson(out, 200, res.toString());
            return;
        }
        File tmp = new File(base, ".lanfiles-upload-" + System.nanoTime() + ".part");
        long total = 0;
        boolean ok = false;
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                total = readBodyTo(headers, in, fos);
                fos.getFD().sync();
            }
            if (!tmp.renameTo(dest)) {
                try (InputStream is = new FileInputStream(tmp);
                     OutputStream os = new FileOutputStream(dest)) {
                    copyAll(is, os);
                }
                if (!tmp.delete()) {
                    tmp.deleteOnExit();
                }
            }
            ok = true;
        } finally {
            if (!ok && tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("name", dest.getName());
        res.put("size", total);
        res.put("path", dest.getAbsolutePath());
        res.put("kind", "file");
        res.put("fromName", fromName);
        sendJson(out, 200, res.toString());
    }
    private void handleMkdir(OutputStream out, Map<String, String> q) throws Exception {
        File dir = resolve(q.get("path"));
        String name;
        try {
            name = validName(q.get("name"));
        } catch (IllegalArgumentException e) {
            sendJson(out, 400, errorJson(e.getMessage()));
            return;
        }
        if (!dir.isDirectory()) {
            sendJson(out, 400, errorJson("父文件夹不存在"));
            return;
        }
        File target = new File(dir, name);
        if (target.exists()) {
            sendJson(out, 409, errorJson("已存在同名文件或文件夹"));
            return;
        }
        if (!target.mkdirs()) {
            sendJson(out, 500, errorJson("创建失败，可能没有写入权限"));
            return;
        }
        sendJson(out, 200, okJson());
    }

    private void handleRename(OutputStream out, Map<String, String> q) throws Exception {
        File f = resolve(q.get("path"));
        if (!f.exists()) {
            sendJson(out, 404, errorJson("文件或文件夹不存在"));
            return;
        }
        if (isRootPath(f)) {
            sendJson(out, 400, errorJson("不能重命名存储根目录"));
            return;
        }
        String name;
        try {
            name = validName(q.get("name"));
        } catch (IllegalArgumentException e) {
            sendJson(out, 400, errorJson(e.getMessage()));
            return;
        }
        if (name.equals(f.getName())) {
            sendJson(out, 200, okJson());
            return;
        }
        File dest = new File(f.getParentFile(), name);
        if (dest.exists()) {
            sendJson(out, 409, errorJson("已存在同名文件或文件夹"));
            return;
        }
        if (!f.renameTo(dest)) {
            sendJson(out, 500, errorJson("重命名失败"));
            return;
        }
        sendJson(out, 200, okJson());
    }

    private void handleDelete(OutputStream out, Map<String, String> q) throws Exception {
        File f = resolve(q.get("path"));
        if (!f.exists()) {
            sendJson(out, 404, errorJson("文件或文件夹不存在"));
            return;
        }
        if (isRootPath(f)) {
            sendJson(out, 400, errorJson("不能删除存储根目录"));
            return;
        }
        if (!deleteRecursive(f) && f.exists()) {
            sendJson(out, 500, errorJson("删除失败，可能没有权限或文件被占用"));
            return;
        }
        sendJson(out, 200, okJson());
    }

    private void handleTransfer(OutputStream out, Map<String, String> q, boolean move) throws Exception {
        File src = resolve(q.get("src"));
        if (!src.exists()) {
            sendJson(out, 404, errorJson("源文件或文件夹不存在"));
            return;
        }
        if (isRootPath(src)) {
            sendJson(out, 400, errorJson("不能移动或复制存储根目录"));
            return;
        }
        // 跨设备复制 / 移动到组网内其他设备指定文件夹：dstPeer 为目标设备 ID，dstDir 为目标设备上的文件夹路径
        String dstPeer = q.get("dstPeer");
        if (dstPeer != null && !dstPeer.trim().isEmpty()) {
            dstPeer = dstPeer.trim();
            MeshDiscovery m = mesh;
            if (m == null || !m.isRunning()) {
                sendJson(out, 403, errorJson("未开启局域网多设备组网模式"));
                return;
            }
            if (!dstPeer.equals(m.selfId())) {
                MeshDiscovery.Peer peer = m.find(dstPeer);
                if (peer == null) {
                    sendJson(out, 404, errorJson("目标设备不在线或未加入组网"));
                    return;
                }
                String targetDir = q.get("dstDir");
                if (targetDir == null || targetDir.trim().isEmpty()) {
                    sendJson(out, 400, errorJson("请选择目标设备上的文件夹"));
                    return;
                }
                transferToPeer(out, m, peer, src, targetDir.trim(), move);
                return;
            }
        }
        File dstDir = resolve(q.get("dstDir"));
        if (!dstDir.isDirectory()) {
            sendJson(out, 400, errorJson("目标文件夹不存在"));
            return;
        }
        String srcCanon = src.getCanonicalPath();
        String dstCanon = dstDir.getCanonicalPath();
        if (dstCanon.equals(srcCanon) || dstCanon.startsWith(srcCanon + File.separator)) {
            sendJson(out, 400, errorJson("不能移动或复制到自身或其子文件夹"));
            return;
        }
        File dest = new File(dstDir, src.getName());
        if (move) {
            if (dest.getCanonicalPath().equals(srcCanon)) {
                sendJson(out, 200, okJson());
                return;
            }
            if (dest.exists()) {
                sendJson(out, 409, errorJson("目标位置已存在同名项目"));
                return;
            }
            boolean moved = src.renameTo(dest);
            if (!moved) {
                // 跨存储卷：复制后删除源
                try {
                    copyRecursive(src, dest);
                } catch (IOException e) {
                    deleteRecursive(dest);
                    sendJson(out, 500, errorJson("移动失败：" + msg(e, "复制过程出错")));
                    return;
                }
                if (!deleteRecursive(src)) {
                    sendJson(out, 500, errorJson("已复制到目标位置，但删除源失败"));
                    return;
                }
            }
            sendJson(out, 200, okJson());
            return;
        }
        // copy：若目标已存在则自动重命名 name (1).ext（包括复制到同一目录的情况）
        dest = uniqueDest(dstDir, src.getName());
        try {
            copyRecursive(src, dest);
        } catch (IOException e) {
            deleteRecursive(dest);
            sendJson(out, 500, errorJson("复制失败：" + msg(e, "复制过程出错")));
            return;
        }
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("name", dest.getName());
        sendJson(out, 200, res.toString());
    }

    private static File uniqueDest(File dir, String name) {
        File dest = new File(dir, name);
        if (!dest.exists()) {
            return dest;
        }
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        for (int i = 1; i < 10000; i++) {
            File cand = new File(dir, base + " (" + i + ")" + ext);
            if (!cand.exists()) {
                return cand;
            }
        }
        return new File(dir, base + " (" + System.currentTimeMillis() + ")" + ext);
    }

    private static boolean deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) {
                for (File c : cs) {
                    if (!deleteRecursive(c)) {
                        return false;
                    }
                }
            }
        }
        return deleteWithRetry(f);
    }

    /** Android 的 FUSE/MediaProvider 偶尔会让删除短暂失败，这里做几次重试。 */
    private static boolean deleteWithRetry(File f) {
        for (int i = 0; i < 5; i++) {
            if (f.delete() || !f.exists()) {
                return true;
            }
            try {
                Thread.sleep(120L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return !f.exists();
    }

    private static void copyRecursive(File src, File dst) throws IOException {
        if (src.isDirectory()) {
            if (!dst.isDirectory() && !dst.mkdirs()) {
                throw new IOException("无法创建文件夹：" + dst.getName());
            }
            File[] cs = src.listFiles();
            if (cs != null) {
                for (File c : cs) {
                    copyRecursive(c, new File(dst, c.getName()));
                }
            }
        } else {
            File parent = dst.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("无法创建上级文件夹");
            }
            try (InputStream is = new FileInputStream(src);
                 OutputStream os = new FileOutputStream(dst)) {
                copyAll(is, os);
            }
            //noinspection ResultOfMethodCallIgnored
            dst.setLastModified(src.lastModified());
        }
    }

    private static void copyAll(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[BUF_SIZE];
        int r;
        while ((r = in.read(buf)) > 0) {
            out.write(buf, 0, r);
        }
    }

    // ---------------------------------------------------------------- paths

    private List<File> canonicalRoots() {
        List<File> out = new ArrayList<>();
        try {
            if (primaryRoot != null && primaryRoot.exists()) {
                out.add(new File(primaryRoot.getCanonicalPath()));
            }
            if (Build.VERSION.SDK_INT >= 30) {
                StorageManager sm = (StorageManager) appContext.getSystemService(Context.STORAGE_SERVICE);
                if (sm != null) {
                    for (StorageVolume v : sm.getStorageVolumes()) {
                        try {
                            File d = v.getDirectory();
                            if (d == null || !d.exists()) {
                                continue;
                            }
                            File canon = new File(d.getCanonicalPath());
                            boolean dup = false;
                            for (File e : out) {
                                if (e.equals(canon)) {
                                    dup = true;
                                    break;
                                }
                            }
                            if (!dup) {
                                out.add(canon);
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private boolean isInsideRoots(File f) throws IOException {
        String canon = f.getCanonicalPath();
        for (File r : canonicalRoots()) {
            String rp = r.getCanonicalPath();
            if (canon.equals(rp) || canon.startsWith(rp + File.separator)) {
                return true;
            }
        }
        return false;
    }

    private boolean isRootPath(File f) throws IOException {
        String canon = f.getCanonicalPath();
        for (File r : canonicalRoots()) {
            if (canon.equals(r.getCanonicalPath())) {
                return true;
            }
        }
        return false;
    }

    /** 把请求里的 path 解析成受限于存储根目录的规范 File，越界抛 SecurityException。 */
    private File resolve(String path) throws IOException {
        if (path == null || path.trim().isEmpty()) {
            path = primaryRoot.getAbsolutePath();
        }
        File f = new File(path);
        String canon = f.getCanonicalPath();
        boolean inside = false;
        for (File r : canonicalRoots()) {
            String rp = r.getCanonicalPath();
            if (canon.equals(rp) || canon.startsWith(rp + File.separator)) {
                inside = true;
                break;
            }
        }
        if (!inside) {
            throw new SecurityException("路径不在可访问的存储范围内");
        }
        return new File(canon);
    }

    private static String validName(String name) {
        if (name == null) {
            throw new IllegalArgumentException("缺少名称");
        }
        name = name.trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("名称不能为空");
        }
        if (name.equals(".") || name.equals("..")) {
            throw new IllegalArgumentException("名称不合法");
        }
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("名称不能包含 / 或 \\");
        }
        if (name.length() > 240) {
            throw new IllegalArgumentException("名称过长");
        }
        return name;
    }

    // ---------------------------------------------------------------- helpers

    private void serveAsset(OutputStream out, String assetPath, String type) throws IOException {
        try (InputStream is = appContext.getAssets().open(assetPath)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(16 * 1024);
            copyAll(is, bos);
            byte[] data = bos.toByteArray();
            String head = "HTTP/1.1 200 OK\r\nContent-Type: " + type
                    + "\r\nContent-Length: " + data.length
                    + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.ISO_8859_1));
            out.write(data);
            out.flush();
        } catch (IOException e) {
            sendJson(out, 404, errorJson("资源不存在"));
        }
    }

    private void sendJson(OutputStream out, int code, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " " + reason(code)
                + "\r\nContent-Type: application/json; charset=utf-8"
                + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    private static String okJson() {
        return "{\"ok\":true}";
    }

    private static String errorJson(String message) {
        try {
            return new JSONObject().put("error", message == null ? "未知错误" : message).toString();
        } catch (Exception e) {
            return "{\"error\":\"未知错误\"}";
        }
    }

    private static String reason(int code) {
        switch (code) {
            case 200:
                return "OK";
            case 206:
                return "Partial Content";
            case 400:
                return "Bad Request";
            case 403:
                return "Forbidden";
            case 404:
                return "Not Found";
            case 405:
                return "Method Not Allowed";
            case 409:
                return "Conflict";
            case 415:
                return "Unsupported Media Type";
            case 416:
                return "Range Not Satisfiable";
            case 502:
                return "Bad Gateway";
            default:
                return "Internal Server Error";
        }
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> map = new HashMap<>();
        if (query == null || query.isEmpty()) {
            return map;
        }
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String k;
            String v;
            if (eq >= 0) {
                k = decode(pair.substring(0, eq));
                v = decode(pair.substring(eq + 1));
            } else {
                k = decode(pair);
                v = "";
            }
            map.put(k, v);
        }
        return map;
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String asciiName(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c >= 0x20 && c < 0x7f && c != '"' && c != '\\' && c != ';') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        if (sb.length() == 0) {
            sb.append("file");
        }
        return sb.toString();
    }

    private static String rfc5987(String name) {
        StringBuilder sb = new StringBuilder();
        for (byte b : name.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~') {
                sb.append((char) c);
            } else {
                sb.append('%').append(String.format(Locale.ROOT, "%02X", c));
            }
        }
        return sb.toString();
    }

    private static String contentType(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        int dot = n.lastIndexOf('.');
        String ext = dot >= 0 ? n.substring(dot + 1) : "";
        switch (ext) {
            case "html":
            case "htm":
                return "text/html; charset=utf-8";
            case "css":
                return "text/css; charset=utf-8";
            case "js":
                return "application/javascript; charset=utf-8";
            case "json":
                return "application/json; charset=utf-8";
            case "txt":
            case "md":
            case "log":
            case "csv":
            case "ini":
            case "conf":
            case "yml":
            case "yaml":
            case "xml":
            case "java":
            case "kt":
            case "py":
            case "c":
            case "cpp":
            case "h":
            case "sh":
                return "text/plain; charset=utf-8";
            case "jpg":
            case "jpeg":
                return "image/jpeg";
            case "png":
                return "image/png";
            case "gif":
                return "image/gif";
            case "webp":
                return "image/webp";
            case "bmp":
                return "image/bmp";
            case "svg":
                return "image/svg+xml";
            case "ico":
                return "image/x-icon";
            case "mp4":
            case "m4v":
                return "video/mp4";
            case "webm":
                return "video/webm";
            case "mkv":
                return "video/x-matroska";
            case "mov":
                return "video/quicktime";
            case "3gp":
                return "video/3gpp";
            case "mp3":
                return "audio/mpeg";
            case "wav":
                return "audio/wav";
            case "ogg":
                return "audio/ogg";
            case "flac":
                return "audio/flac";
            case "m4a":
                return "audio/mp4";
            case "aac":
                return "audio/aac";
            case "pdf":
                return "application/pdf";
            case "zip":
                return "application/zip";
            case "rar":
                return "application/vnd.rar";
            case "7z":
                return "application/x-7z-compressed";
            case "apk":
                return "application/vnd.android.package-archive";
            default:
                return "application/octet-stream";
        }
    }
}