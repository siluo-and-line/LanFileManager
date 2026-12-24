package com.siluo.lanfiles;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 局域网多设备组网：UDP 广播发现。
 *
 * 开启组网模式后，本机在 UDP 47831 端口周期广播自己的设备信息（设备 ID、名称、HTTP 端口、版本），
 * 同时监听同端口收到的其他设备广播，自动记录在线设备；新设备首次出现时立即单播回应一次，加快组网速度。
 * 广播包为纯文本：
 *   LANFILES_MESH_V1|urlEncode(id)|urlEncode(name)|httpPort|urlEncode(version)|bye(0/1)
 *
 * 纯 Java 实现（不依赖 Android API），可在宿主 JVM 上直接测试。
 */
public final class MeshDiscovery {

    public static final String MAGIC = "LANFILES_MESH_V1";
    public static final int DEFAULT_DISCOVERY_PORT = 47831;
    public static final long BEACON_INTERVAL_MS = 2500L;
    /** 超过该时间没收到广播即视为离线（容忍约 3 次广播丢失）。 */
    public static final long PEER_TIMEOUT_MS = 9000L;
    private static final long REPLY_MIN_INTERVAL_MS = 300L;

    /** 在线设备信息。 */
    public static final class Peer {
        public final String id;
        public final String name;
        public final String ip;
        public final int port;
        public final String version;
        public final long lastSeen;

        public Peer(String id, String name, String ip, int port, String version, long lastSeen) {
            this.id = id;
            this.name = name;
            this.ip = ip;
            this.port = port;
            this.version = version;
            this.lastSeen = lastSeen;
        }

        public String url() {
            return "http://" + ip + ":" + port + "/";
        }
    }

    private final int discoveryPort;
    private final String selfId;
    private final String selfName;
    private final int httpPort;
    private final String version;
    private final ConcurrentHashMap<String, Peer> peers = new ConcurrentHashMap<>();

    private volatile boolean running = false;
    private DatagramSocket socket;
    private Thread recvThread;
    private Thread announceThread;
    private volatile String lastError = "";
    private volatile long lastUnicastReplyAt = 0L;

    public MeshDiscovery(String selfId, String selfName, int httpPort, String version) {
        this(DEFAULT_DISCOVERY_PORT, selfId, selfName, httpPort, version);
    }

    MeshDiscovery(int discoveryPort, String selfId, String selfName, int httpPort, String version) {
        this.discoveryPort = discoveryPort;
        this.selfId = selfId == null ? "" : selfId.trim();
        String n = selfName == null ? "" : selfName.trim();
        if (n.isEmpty()) {
            n = "Android";
        }
        if (n.length() > 48) {
            n = n.substring(0, 48);
        }
        this.selfName = n;
        this.httpPort = httpPort;
        this.version = version == null ? "" : version;
    }

    public String selfId() {
        return selfId;
    }

    public String selfName() {
        return selfName;
    }

    public int httpPort() {
        return httpPort;
    }

    public String version() {
        return version;
    }

    public int discoveryPort() {
        return discoveryPort;
    }

    public boolean isRunning() {
        return running;
    }

    public String lastError() {
        return lastError;
    }

    /** 启动广播与监听。重复调用无副作用。 */
    public synchronized void start() throws IOException {
        if (running) {
            return;
        }
        lastError = "";
        DatagramSocket s = new DatagramSocket(null);
        s.setReuseAddress(true);
        s.setBroadcast(true);
        s.bind(new InetSocketAddress(discoveryPort));
        s.setSoTimeout(1000);
        socket = s;
        running = true;
        recvThread = new Thread(this::receiveLoop, "lanfiles-mesh-rx");
        recvThread.setDaemon(true);
        recvThread.start();
        announceThread = new Thread(this::announceLoop, "lanfiles-mesh-tx");
        announceThread.setDaemon(true);
        announceThread.start();
    }

    /** 停止组网：广播两次 goodbye 后关闭套接字并清空设备列表。 */
    public synchronized void stop() {
        if (!running && socket == null) {
            peers.clear();
            return;
        }
        try {
            sendBeacon(true);
            sendBeacon(true);
        } catch (Exception ignored) {
        }
        running = false;
        DatagramSocket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
        Thread rt = recvThread;
        Thread at = announceThread;
        recvThread = null;
        announceThread = null;
        if (rt != null && rt != Thread.currentThread()) {
            try {
                rt.join(350);
            } catch (InterruptedException ignored) {
            }
        }
        if (at != null && at != Thread.currentThread()) {
            try {
                at.join(350);
            } catch (InterruptedException ignored) {
            }
        }
        peers.clear();
        lastError = "";
    }

    // ---------------------------------------------------------------- 线程

    private void receiveLoop() {
        byte[] buf = new byte[2048];
        while (running) {
            DatagramSocket s = socket;
            if (s == null) {
                break;
            }
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                byte[] data = Arrays.copyOf(p.getData(), p.getLength());
                handlePacket(data, p.getAddress(), p.getPort());
            } catch (SocketTimeoutException ignored) {
            } catch (SocketException e) {
                if (!running) {
                    break;
                }
                lastError = "组网监听异常：" + e.getMessage();
            } catch (Exception e) {
                lastError = "组网数据处理异常：" + e.getMessage();
            }
        }
    }

    private void announceLoop() {
        sendBeacon(false);
        long lastSend = System.currentTimeMillis();
        while (running) {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                break;
            }
            long now = System.currentTimeMillis();
            if (now - lastSend >= BEACON_INTERVAL_MS) {
                sendBeacon(false);
                lastSend = now;
            }
        }
    }

    // ---------------------------------------------------------------- 协议

    static final class Packet {
        final String id;
        final String name;
        final int port;
        final String version;
        final boolean bye;

        Packet(String id, String name, int port, String version, boolean bye) {
            this.id = id;
            this.name = name;
            this.port = port;
            this.version = version;
            this.bye = bye;
        }
    }

    static String buildPacket(String id, String name, int port, String version, boolean bye) {
        try {
            return MAGIC + "|" + URLEncoder.encode(id == null ? "" : id, "UTF-8")
                    + "|" + URLEncoder.encode(name == null ? "" : name, "UTF-8")
                    + "|" + port
                    + "|" + URLEncoder.encode(version == null ? "" : version, "UTF-8")
                    + "|" + (bye ? "1" : "0");
        } catch (Exception e) {
            return "";
        }
    }

    static Packet parsePacket(byte[] data) {
        try {
            String text = new String(data, StandardCharsets.UTF_8).trim();
            String[] parts = text.split("\\|", -1);
            if (parts.length < 6 || !MAGIC.equals(parts[0])) {
                return null;
            }
            String id = URLDecoder.decode(parts[1], "UTF-8").trim();
            String name = URLDecoder.decode(parts[2], "UTF-8").trim();
            int port;
            try {
                port = Integer.parseInt(parts[3].trim());
            } catch (Exception e) {
                return null;
            }
            String ver = URLDecoder.decode(parts[4], "UTF-8").trim();
            boolean bye = "1".equals(parts[5].trim());
            if (id.isEmpty() || id.length() > 80 || port < 1024 || port > 65535) {
                return null;
            }
            if (name.isEmpty()) {
                name = "Android";
            }
            if (name.length() > 48) {
                name = name.substring(0, 48);
            }
            if (ver.length() > 24) {
                ver = ver.substring(0, 24);
            }
            return new Packet(id, name, port, ver, bye);
        } catch (Exception e) {
            return null;
        }
    }

    /** 收到一个广播包时的处理（包级可见，便于宿主 JVM 单元测试）。 */
    void handlePacket(byte[] data, InetAddress src, int srcPort) {
        Packet p = parsePacket(data);
        if (p == null || selfId.equals(p.id) || src == null) {
            return;
        }
        if (p.bye) {
            peers.remove(p.id);
            return;
        }
        String ip = src.getHostAddress();
        if (ip == null || ip.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        Peer prev = peers.get(p.id);
        peers.put(p.id, new Peer(p.id, p.name, ip, p.port, p.version, now));
        // 新设备首次出现（或长时间未刷新）时，立即单播回应一次，加快双向组网
        if (prev == null || now - prev.lastSeen > BEACON_INTERVAL_MS) {
            if (now - lastUnicastReplyAt >= REPLY_MIN_INTERVAL_MS) {
                lastUnicastReplyAt = now;
                sendBeaconTo(src, srcPort > 0 ? srcPort : discoveryPort);
            }
        }
    }

    private void sendBeacon(boolean bye) {
        DatagramSocket s = socket;
        if (s == null) {
            return;
        }
        byte[] bytes = buildPacket(selfId, selfName, httpPort, version, bye).getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0) {
            return;
        }
        Set<InetAddress> targets = new LinkedHashSet<>();
        try {
            targets.add(InetAddress.getByName("255.255.255.255"));
        } catch (Exception ignored) {
        }
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (ni == null || !ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (ia == null || !(ia.getAddress() instanceof Inet4Address)) {
                        continue;
                    }
                    InetAddress b = ia.getBroadcast();
                    if (b != null) {
                        targets.add(b);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        for (InetAddress addr : targets) {
            try {
                s.send(new DatagramPacket(bytes, bytes.length, addr, discoveryPort));
            } catch (Exception e) {
                lastError = "组网广播失败：" + e.getMessage();
            }
        }
    }

    private void sendBeaconTo(InetAddress addr, int port) {
        DatagramSocket s = socket;
        if (s == null || addr == null) {
            return;
        }
        try {
            byte[] bytes = buildPacket(selfId, selfName, httpPort, version, false).getBytes(StandardCharsets.UTF_8);
            s.send(new DatagramPacket(bytes, bytes.length, addr, port));
        } catch (Exception ignored) {
        }
    }

    // ---------------------------------------------------------------- 设备列表

    private void prune(long now) {
        for (String id : new ArrayList<>(peers.keySet())) {
            Peer p = peers.get(id);
            if (p == null || now - p.lastSeen > PEER_TIMEOUT_MS) {
                peers.remove(id);
            }
        }
    }

    /** 当前在线设备（不含本机），按名称排序。 */
    public List<Peer> peers() {
        long now = System.currentTimeMillis();
        prune(now);
        List<Peer> list = new ArrayList<>(peers.values());
        list.sort(Comparator.comparing((Peer p) -> p.name == null ? "" : p.name.toLowerCase(Locale.ROOT))
                .thenComparing(p -> p.id));
        return list;
    }

    public int peerCount() {
        prune(System.currentTimeMillis());
        return peers.size();
    }

    /** 按设备 ID 查找在线设备；不存在或已离线返回 null。 */
    public Peer find(String id) {
        if (id == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        Peer p = peers.get(id.trim());
        if (p == null) {
            return null;
        }
        if (now - p.lastSeen > PEER_TIMEOUT_MS) {
            peers.remove(id.trim());
            return null;
        }
        return p;
    }

    /** 判断某个 IP 是否属于当前在线组网设备（用于接收端校验来源）。 */
    public boolean isKnownPeerIp(String ip) {
        if (ip == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        prune(now);
        for (Peer p : peers.values()) {
            if (ip.equals(p.ip)) {
                return true;
            }
        }
        return false;
    }

    public boolean knowsPeer(String id) {
        return find(id) != null;
    }
}