package com.siluo.lanfiles;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 纯 Java 实现的极简 mDNS / DNS-SD 应答器（零依赖，不依赖 Android API，可在普通 JVM 上单测）。
 *
 * 对外广播：
 *   - PTR  _services._dns-sd._udp.local -> _http._tcp.local           （服务类型枚举）
 *   - PTR  _http._tcp.local            -> <实例名>._http._tcp.local    （服务发现）
 *   - SRV  <实例名>._http._tcp.local    -> <主机名>.local:端口
 *   - TXT  <实例名>._http._tcp.local    -> path=/、app=... 以及自定义 key=value
 *   - A    <主机名>.local               -> 当前局域网 IPv4
 *
 * 行为：启动后连发 3 次主动通告（RFC 6762），每 60 秒刷新一次（TTL 120），停止时发 TTL=0 的 goodbye；
 * 收到 PTR/SRV/TXT/A/ANY 查询时回应完整记录集；对来源端口不是 5353 的查询（legacy unicast）单播回复。
 */
public final class MdnsResponder {

    public static final String DEFAULT_GROUP = "224.0.0.251";
    public static final int DEFAULT_PORT = 5353;
    private static final String SERVICE_TYPE = "_http._tcp.local";
    private static final String SERVICES_META = "_services._dns-sd._udp.local";
    private static final int TTL = 120;
    private static final int META_TTL = 4500;
    private static final long REFRESH_MS = 60_000L;
    private static final int TYPE_A = 1, TYPE_PTR = 12, TYPE_TXT = 16, TYPE_SRV = 33, TYPE_ANY = 255;

    // ------------------------------------------------------------ 配置

    /** mDNS 配置；host/instance 会在构造时自动清洗为合法的 DNS-SD 名称。 */
    public static final class Config {
        public final String host;      // 主机名（不含 .local）
        public final String instance;  // 服务实例名（可中文）
        public final byte[] ip;        // IPv4 4 字节
        public final int port;
        public final List<String> txt; // 额外 TXT 条目

        public Config(String host, String instance, Inet4Address ip, int port, List<String> txt) {
            this.host = sanitizeHost(host);
            this.instance = sanitizeInstance(instance);
            this.ip = ip.getAddress();
            this.port = port;
            List<String> t = new ArrayList<>();
            if (txt != null) {
                for (String s : txt) {
                    if (s != null && !s.isEmpty()) {
                        t.add(s);
                    }
                    if (t.size() >= 20) {
                        break;
                    }
                }
            }
            this.txt = t;
        }

        public String hostFqdn() {
            return host + ".local";
        }

        public String instanceFqdn() {
            return instance + "." + SERVICE_TYPE;
        }

        public boolean sameAs(Config o) {
            return o != null && host.equals(o.host) && instance.equals(o.instance)
                    && port == o.port && Arrays.equals(ip, o.ip) && txt.equals(o.txt);
        }
    }

    /** 主机名清洗：小写字母/数字/连字符，最长 24 字符且不超过 63 字节，默认 lanfiles。 */
    public static String sanitizeHost(String raw) {
        if (raw == null) {
            return "lanfiles";
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        boolean lastDash = false;
        for (int i = 0; i < s.length() && sb.length() < 24; i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
                lastDash = false;
            } else if (c == '-' || c == '_' || c == ' ' || c == '.') {
                if (sb.length() > 0 && !lastDash) {
                    sb.append('-');
                    lastDash = true;
                }
            }
        }
        while (sb.length() > 0 && sb.charAt(sb.length() - 1) == '-') {
            sb.setLength(sb.length() - 1);
        }
        return sb.length() == 0 ? "lanfiles" : sb.toString();
    }

    /** 实例名清洗：去首尾空白，点号/控制字符替换为连字符，按 UTF-8 截到 63 字节以内。 */
    public static String sanitizeInstance(String raw) {
        if (raw == null) {
            return "LanFiles";
        }
        String s = raw.trim();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == '.' || c == '\\' || c == 0x7f) {
                sb.append('-');
            } else {
                sb.append(c);
            }
        }
        String r = sb.toString().trim();
        if (r.isEmpty()) {
            r = "LanFiles";
        }
        // 按 UTF-8 字节数截断到 63 字节（不截断半个字符）
        while (r.getBytes(StandardCharsets.UTF_8).length > 63) {
            r = r.substring(0, r.length() - 1);
        }
        return r;
    }

    // ------------------------------------------------------------ 状态

    private final Config cfg;
    private final NetworkInterface iface; // 可为 null（默认路由接口）
    private final String groupAddr;
    private final int port;

    private volatile boolean running = false;
    private MulticastSocket socket;
    private InetAddress group;
    private Thread thread;

    public MdnsResponder(Config cfg, NetworkInterface iface) {
        this(cfg, iface, DEFAULT_GROUP, DEFAULT_PORT);
    }

    /** 供宿主 JVM 自测使用的构造器：可指定组播地址与端口。 */
    MdnsResponder(Config cfg, NetworkInterface iface, String groupAddr, int port) {
        this.cfg = cfg;
        this.iface = iface;
        this.groupAddr = groupAddr;
        this.port = port;
    }

    public boolean isRunning() {
        return running;
    }

    public synchronized void start() throws IOException {
        if (running) {
            return;
        }
        InetAddress grp = InetAddress.getByName(groupAddr);
        MulticastSocket s = new MulticastSocket(null);
        s.setReuseAddress(true);
        s.bind(new InetSocketAddress(port));
        s.setTimeToLive(255);
        s.setSoTimeout(250);
        InetSocketAddress sa = new InetSocketAddress(grp, port);
        if (iface != null) {
            s.setNetworkInterface(iface);
        }
        s.joinGroup(sa, iface);
        socket = s;
        group = grp;
        running = true;
        Thread t = new Thread(this::loop, "lanfiles-mdns");
        t.setDaemon(true);
        thread = t;
        t.start();
    }

    public synchronized void stop() {
        if (!running && socket == null) {
            return;
        }
        // 发两次 goodbye（TTL=0），让局域网内的设备立即把服务从列表移除
        try {
            if (socket != null && group != null) {
                send(buildResponse(true, 0, null, 0, 0), null, 2);
            }
        } catch (Exception ignored) {
        }
        running = false;
        try {
            if (socket != null) {
                if (group != null) {
                    try {
                        socket.leaveGroup(new InetSocketAddress(group, port), iface);
                    } catch (Exception ignored) {
                    }
                }
                socket.close();
            }
        } catch (Exception ignored) {
        }
        socket = null;
        Thread t = thread;
        thread = null;
        if (t != null) {
            try {
                t.join(800);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public Config config() {
        return cfg;
    }

    // ------------------------------------------------------------ 收发循环

    private void loop() {
        long startAt = System.currentTimeMillis();
        int burst = 0;
        long nextBurst = startAt;
        long nextRefresh = startAt + REFRESH_MS;
        byte[] buf = new byte[9000];
        while (running) {
            try {
                long now = System.currentTimeMillis();
                if (burst < 3 && now >= nextBurst) {
                    // 启动时连发 3 次：0ms、250ms、1250ms
                    send(buildResponse(false, 0, null, TTL, META_TTL), null, 1);
                    burst++;
                    nextBurst = now + (burst == 1 ? 250 : 1000);
                } else if (burst >= 3 && now >= nextRefresh) {
                    send(buildResponse(false, 0, null, TTL, META_TTL), null, 1);
                    nextRefresh = now + REFRESH_MS;
                }
                MulticastSocket s = socket;
                if (s == null) {
                    break;
                }
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                byte[] data = Arrays.copyOfRange(p.getData(), p.getOffset(), p.getOffset() + p.getLength());
                QueryInfo qi = analyze(data);
                if (qi == null || !qi.match) {
                    continue;
                }
                InetSocketAddress src = new InetSocketAddress(p.getAddress(), p.getPort());
                if (p.getPort() != port) {
                    // legacy unicast 查询（来源端口不是 5353）：按普通 DNS 风格单播回复——
                    // 回显查询 ID 与问题区，TTL 截断为 10 秒，否则 dig / 部分存根解析器会丢弃应答
                    byte[] question = Arrays.copyOfRange(data, 12, Math.min(qi.questionsEnd, data.length));
                    send(buildResponse(false, u16(data, 0), question, 10, 10), src, 1);
                    // 同时多播一份，兼容只监听组播的客户端
                    send(buildResponse(false, 0, null, TTL, META_TTL), null, 1);
                } else if (qi.unicast) {
                    // 查询带 QU 位：单播回复给查询方（同时多播一份作为兜底）
                    byte[] resp = buildResponse(false, 0, null, TTL, META_TTL);
                    send(resp, src, 1);
                    send(resp, null, 1);
                } else {
                    send(buildResponse(false, 0, null, TTL, META_TTL), null, 1);
                }
            } catch (SocketTimeoutException te) {
                // 用于驱动上面的定时通告/刷新
            } catch (IOException e) {
                if (!running || socket == null || socket.isClosed()) {
                    break;
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void send(byte[] data, InetSocketAddress unicast, int times) {
        try {
            MulticastSocket s = socket;
            if (s == null || s.isClosed()) {
                return;
            }
            for (int i = 0; i < times; i++) {
                DatagramPacket out;
                if (unicast != null) {
                    out = new DatagramPacket(data, data.length, unicast);
                } else {
                    out = new DatagramPacket(data, data.length, group, port);
                }
                s.send(out);
            }
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------ 报文解析

    /** 查询解析结果。 */
    private static final class QueryInfo {
        boolean match;        // 是否在问我们的服务/主机
        boolean unicast;      // 问题带 QU 位（期望单播回复）
        int questionsEnd;     // 问题区结束偏移（用于 legacy unicast 回显问题区）
    }

    /** 解析问题区，判断这个查询是否在问我们的服务/主机。 */
    private QueryInfo analyze(byte[] d) {
        if (d.length < 12) {
            return null;
        }
        int flags = u16(d, 2);
        if ((flags & 0x8000) != 0) {
            return null; // 响应包，忽略（包括自己发的）
        }
        int qd = u16(d, 4);
        if (qd <= 0) {
            return null;
        }
        String typeName = SERVICE_TYPE.toLowerCase(Locale.ROOT);
        String instName = cfg.instanceFqdn().toLowerCase(Locale.ROOT);
        String hostName = cfg.hostFqdn().toLowerCase(Locale.ROOT);
        String metaName = SERVICES_META.toLowerCase(Locale.ROOT);
        QueryInfo qi = new QueryInfo();
        int off = 12;
        for (int i = 0; i < qd; i++) {
            int[] offRef = {off};
            String name = readName(d, offRef);
            if (name == null) {
                return null;
            }
            off = offRef[0];
            if (off + 4 > d.length) {
                return null;
            }
            int qtype = u16(d, off);
            int qclass = u16(d, off + 2);
            off += 4;
            if ((qclass & 0x8000) != 0) {
                qi.unicast = true;
            }
            String n = name.toLowerCase(Locale.ROOT);
            boolean any = qtype == TYPE_ANY;
            if (n.equals(metaName) && (any || qtype == TYPE_PTR)) {
                qi.match = true;
            } else if (n.equals(typeName) && (any || qtype == TYPE_PTR)) {
                qi.match = true;
            } else if (n.equals(instName) && (any || qtype == TYPE_SRV || qtype == TYPE_TXT)) {
                qi.match = true;
            } else if (n.equals(hostName) && (any || qtype == TYPE_A)) {
                qi.match = true;
            }
        }
        qi.questionsEnd = off;
        return qi;
    }

    // ------------------------------------------------------------ 自检探针

    /**
     * 主动向组播组发一条查询并等待应答，用于检查本机 mDNS 栈是否正常（收发组播 + 应答器是否工作）。
     *
     * @param groupAddr 组播地址（默认 224.0.0.251）
     * @param port      组播端口（默认 5353）
     * @param iface     发送所用的网络接口（null 使用默认接口）
     * @param queryName 查询名，如 "_http._tcp.local"
     * @param qtype     查询类型：12=PTR、1=A、255=ANY
     * @param timeoutMs 等待应答的最长时间
     * @return 收到包含该服务名的应答返回 true
     */
    public static boolean probe(String groupAddr, int port, NetworkInterface iface,
                                String queryName, int qtype, int timeoutMs) {
        MulticastSocket s = null;
        try {
            s = new MulticastSocket(null);
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(0));
            s.setSoTimeout(300);
            if (iface != null) {
                s.setNetworkInterface(iface);
            }
            byte[] q = buildQuery(queryName, qtype);
            s.send(new DatagramPacket(q, q.length, InetAddress.getByName(groupAddr), port));
            String firstLabel = queryName.split("\\.")[0];
            byte[] needle = firstLabel.getBytes(StandardCharsets.UTF_8);
            long deadline = System.currentTimeMillis() + timeoutMs;
            byte[] buf = new byte[9000];
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    s.receive(p);
                } catch (SocketTimeoutException te) {
                    continue;
                }
                byte[] d = Arrays.copyOfRange(p.getData(), p.getOffset(), p.getOffset() + p.getLength());
                if (d.length >= 12 && (u16(d, 2) & 0x8000) != 0 && u16(d, 6) > 0 && contains(d, needle)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (s != null) {
                s.close();
            }
        }
        return false;
    }

    /** 发查询的便捷版本：默认组播组/端口。 */
    public static boolean probe(NetworkInterface iface, int timeoutMs) {
        return probe(DEFAULT_GROUP, DEFAULT_PORT, iface, SERVICE_TYPE, TYPE_PTR, timeoutMs);
    }

    private static boolean contains(byte[] haystack, byte[] needle) {
        if (needle.length == 0 || haystack.length < needle.length) {
            return false;
        }
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    private static byte[] buildQuery(String name, int qtype) {
        ByteArrayOutputStream b = new ByteArrayOutputStream(64);
        u16(b, 0x6d2d); // 任意 ID；探测走 legacy unicast 时服务端会回显
        u16(b, 0);
        u16(b, 1);
        u16(b, 0);
        u16(b, 0);
        u16(b, 0);
        writeName(b, name);
        u16(b, qtype);
        u16(b, 1);
        return b.toByteArray();
    }

    /** 读取（可能带压缩指针的）DNS 名称，offRef[0] 更新为名称之后的偏移；非法返回 null。 */
    private static String readName(byte[] d, int[] offRef) {
        StringBuilder sb = new StringBuilder();
        int off = offRef[0];
        int next = -1;
        int jumps = 0;
        while (true) {
            if (off < 0 || off >= d.length) {
                return null;
            }
            int l = d[off] & 0xff;
            if (l == 0) {
                off += 1;
                if (next < 0) {
                    next = off;
                }
                break;
            }
            if ((l & 0xc0) == 0xc0) {
                if (off + 1 >= d.length) {
                    return null;
                }
                int ptr = ((l & 0x3f) << 8) | (d[off + 1] & 0xff);
                if (next < 0) {
                    next = off + 2;
                }
                off = ptr;
                if (++jumps > 16) {
                    return null;
                }
                continue;
            }
            if ((l & 0xc0) != 0) {
                return null;
            }
            off++;
            if (off + l > d.length) {
                return null;
            }
            if (sb.length() > 0) {
                sb.append('.');
            }
            sb.append(new String(d, off, l, StandardCharsets.UTF_8));
            off += l;
        }
        offRef[0] = next;
        return sb.toString();
    }

    // ------------------------------------------------------------ 报文构造

    private byte[] buildResponse(boolean goodbye, int id, byte[] question, int ttl, int metaTtl) {
        ByteArrayOutputStream b = new ByteArrayOutputStream(512);
        String inst = cfg.instanceFqdn();
        String hostFqdn = cfg.hostFqdn();
        int qd = question == null ? 0 : 1;

        // Header：flags=0x8400 (QR+AA)，an=5
        u16(b, id & 0xffff);
        u16(b, 0x8400);
        u16(b, qd);
        u16(b, 5);
        u16(b, 0);
        u16(b, 0);
        if (question != null) {
            b.write(question, 0, question.length);
        }

        // 1) 服务类型枚举 PTR
        ByteArrayOutputStream r1 = new ByteArrayOutputStream();
        writeName(r1, SERVICE_TYPE);
        record(b, SERVICES_META, TYPE_PTR, 1, metaTtl, r1.toByteArray());

        // 2) 服务发现 PTR
        ByteArrayOutputStream r2 = new ByteArrayOutputStream();
        writeName(r2, inst);
        record(b, SERVICE_TYPE, TYPE_PTR, 1, ttl, r2.toByteArray());

        // 3) SRV：优先级 0、权重 0、端口、目标主机
        ByteArrayOutputStream r3 = new ByteArrayOutputStream();
        u16(r3, 0);
        u16(r3, 0);
        u16(r3, cfg.port & 0xffff);
        writeName(r3, hostFqdn);
        record(b, inst, TYPE_SRV, 0x8001, ttl, r3.toByteArray());

        // 4) TXT
        ByteArrayOutputStream r4 = new ByteArrayOutputStream();
        if (cfg.txt.isEmpty()) {
            r4.write(0);
        } else {
            for (String s : cfg.txt) {
                byte[] tb = s.getBytes(StandardCharsets.UTF_8);
                int len = Math.min(tb.length, 255);
                r4.write(len);
                r4.write(tb, 0, len);
            }
        }
        record(b, inst, TYPE_TXT, 0x8001, ttl, r4.toByteArray());

        // 5) A
        record(b, hostFqdn, TYPE_A, 0x8001, ttl, cfg.ip);

        return b.toByteArray();
    }

    private static void record(ByteArrayOutputStream b, String name, int type, int clazz, int ttl, byte[] rdata) {
        writeName(b, name);
        u16(b, type);
        u16(b, clazz);
        u32(b, ttl & 0xffffffffL);
        u16(b, rdata.length);
        b.write(rdata, 0, rdata.length);
    }

    /** 把域名按标签写入（不做压缩）；UTF-8 标签超过 63 字节时截断到字符边界。 */
    private static void writeName(ByteArrayOutputStream b, String name) {
        if (name == null || name.isEmpty()) {
            b.write(0);
            return;
        }
        for (String label : name.split("\\.")) {
            if (label.isEmpty()) {
                continue;
            }
            while (label.getBytes(StandardCharsets.UTF_8).length > 63) {
                label = label.substring(0, label.length() - 1);
            }
            byte[] lb = label.getBytes(StandardCharsets.UTF_8);
            b.write(lb.length);
            b.write(lb, 0, lb.length);
        }
        b.write(0);
    }

    private static void u16(ByteArrayOutputStream b, int v) {
        b.write((v >>> 8) & 0xff);
        b.write(v & 0xff);
    }

    private static void u32(ByteArrayOutputStream b, long v) {
        b.write((int) ((v >>> 24) & 0xff));
        b.write((int) ((v >>> 16) & 0xff));
        b.write((int) ((v >>> 8) & 0xff));
        b.write((int) (v & 0xff));
    }

    private static int u16(byte[] d, int off) {
        return ((d[off] & 0xff) << 8) | (d[off + 1] & 0xff);
    }
}