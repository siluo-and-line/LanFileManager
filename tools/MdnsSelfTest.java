package com.siluo.lanfiles;

import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * MdnsResponder 宿主 JVM 自测（不依赖安卓设备）：
 * 在回环接口的私有组播地址/端口上启动应答器，用普通 UDP socket 发真实 mDNS 查询并解析应答。
 */
public class MdnsSelfTest {
    static int pass = 0, fail = 0;

    static void check(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
            System.out.println("  [PASS] " + name);
        } else {
            fail++;
            System.out.println("  [FAIL] " + name + "  " + detail);
        }
    }

    static final class Rec {
        String name;
        int type, clazz, ttl;
        byte[] rdata;
    }

    static final class Resp {
        int id, flags, qd, ancount;
        List<Rec> records = new ArrayList<>();
    }

    // ------------------------------------------------------------ DNS 编解码

    static void u16(ByteArrayOutputStream b, int v) {
        b.write((v >> 8) & 0xff);
        b.write(v & 0xff);
    }

    static void writeName(ByteArrayOutputStream b, String name) {
        for (String l : name.split("\\.")) {
            byte[] lb = l.getBytes(StandardCharsets.UTF_8);
            b.write(lb.length);
            b.write(lb, 0, lb.length);
        }
        b.write(0);
    }

    static byte[] buildQuery(String name, int type) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        u16(b, 0x1234);
        u16(b, 0);
        u16(b, 1);
        u16(b, 0);
        u16(b, 0);
        u16(b, 0);
        writeName(b, name);
        u16(b, type);
        u16(b, 1);
        return b.toByteArray();
    }

    static int u16(byte[] d, int o) {
        return ((d[o] & 0xff) << 8) | (d[o + 1] & 0xff);
    }

    static long u32(byte[] d, int o) {
        return ((long) (d[o] & 0xff) << 24) | ((d[o + 1] & 0xff) << 16) | ((d[o + 2] & 0xff) << 8) | (d[o + 3] & 0xff);
    }

    static String readName(byte[] d, int[] offRef) {
        StringBuilder sb = new StringBuilder();
        int off = offRef[0], next = -1, jumps = 0;
        while (true) {
            int l = d[off] & 0xff;
            if (l == 0) {
                off++;
                if (next < 0) next = off;
                break;
            }
            if ((l & 0xc0) == 0xc0) {
                int ptr = ((l & 0x3f) << 8) | (d[off + 1] & 0xff);
                if (next < 0) next = off + 2;
                off = ptr;
                if (++jumps > 16) throw new RuntimeException("too many jumps");
                continue;
            }
            off++;
            if (sb.length() > 0) sb.append('.');
            sb.append(new String(d, off, l, StandardCharsets.UTF_8));
            off += l;
        }
        offRef[0] = next;
        return sb.toString();
    }

    static Resp parse(byte[] d) {
        Resp r = new Resp();
        r.id = u16(d, 0);
        r.flags = u16(d, 2);
        int qd = u16(d, 4);
        r.qd = qd;
        r.ancount = u16(d, 6);
        int off = 12;
        for (int i = 0; i < qd; i++) {
            int[] ref = {off};
            readName(d, ref);
            off = ref[0] + 4;
        }
        for (int i = 0; i < r.ancount; i++) {
            int[] ref = {off};
            Rec rec = new Rec();
            rec.name = readName(d, ref);
            off = ref[0];
            rec.type = u16(d, off);
            rec.clazz = u16(d, off + 2);
            rec.ttl = (int) u32(d, off + 4);
            int rdlen = u16(d, off + 8);
            off += 10;
            rec.rdata = Arrays.copyOfRange(d, off, off + rdlen);
            off += rdlen;
            r.records.add(rec);
        }
        return r;
    }

    // ------------------------------------------------------------ 网络交互

    static Resp ask(DatagramSocket client, InetAddress grp, int port, byte[] query, int timeoutMs) throws Exception {
        client.setSoTimeout(timeoutMs);
        client.send(new DatagramPacket(query, query.length, grp, port));
        byte[] buf = new byte[9000];
        DatagramPacket p = new DatagramPacket(buf, buf.length);
        try {
            client.receive(p);
            return parse(Arrays.copyOf(p.getData(), p.getLength()));
        } catch (SocketTimeoutException te) {
            return null;
        }
    }

    static Rec find(Resp r, int type, String name) {
        if (r == null) return null;
        for (Rec x : r.records) {
            if (x.type == type && x.name.equalsIgnoreCase(name)) return x;
        }
        return null;
    }

    static String srvTarget(Rec srv) {
        int[] ref = {6};
        return readName(srv.rdata, ref);
    }

    static int srvPort(Rec srv) {
        return u16(srv.rdata, 4);
    }

    static List<String> txtEntries(Rec txt) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < txt.rdata.length) {
            int l = txt.rdata[i] & 0xff;
            out.add(new String(txt.rdata, i + 1, l, StandardCharsets.UTF_8));
            i += 1 + l;
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== 名称清洗 ==");
        check("sanitizeHost 常规", "my-phone".equals(MdnsResponder.sanitizeHost(" My_Phone! ")), MdnsResponder.sanitizeHost(" My_Phone! "));
        check("sanitizeHost 空值默认 lanfiles", "lanfiles".equals(MdnsResponder.sanitizeHost("   ")), MdnsResponder.sanitizeHost("   "));
        check("sanitizeHost 截断 24 字符", MdnsResponder.sanitizeHost("a".repeat(40)).length() == 24, MdnsResponder.sanitizeHost("a".repeat(40)));
        check("sanitizeInstance 点号替换", "a-b".equals(MdnsResponder.sanitizeInstance("a.b")), MdnsResponder.sanitizeInstance("a.b"));

        String group = "239.255.42.99";
        int port = 15353;
        InetAddress grp = InetAddress.getByName(group);
        NetworkInterface iface = null;
        try {
            iface = NetworkInterface.getByInetAddress(InetAddress.getByName("127.0.0.1"));
        } catch (Exception ignored) {
        }
        System.out.println("== 应答器（iface=" + (iface == null ? "default" : iface.getName()) + "，组播 " + group + ":" + port + "） ==");

        Inet4Address ip = (Inet4Address) InetAddress.getByName("192.168.1.88");
        MdnsResponder.Config cfg = new MdnsResponder.Config("Test_Box!", "测试 文件服务", ip, 18080,
                Arrays.asList("path=/", "app=LanFileManager", "note=书房"));
        MdnsResponder r = new MdnsResponder(cfg, iface, group, port);

        MulticastSocket client = new MulticastSocket(null);
        client.setReuseAddress(true);
        client.bind(new InetSocketAddress(0));
        if (iface != null) {
            client.setNetworkInterface(iface);
        }
        r.start();
        Thread.sleep(150);

        // 1) PTR 服务发现（测试客户端用临时端口 → 走 legacy unicast：回显 ID + 问题区，TTL 截断为 10）
        Resp resp = ask(client, grp, port, buildQuery("_http._tcp.local", 12), 2000);
        check("PTR 查询有应答且 QR=1 AA=1", resp != null && (resp.flags & 0x8400) == 0x8400 && resp.ancount == 5,
                "resp=" + (resp == null ? "null" : ("flags=" + Integer.toHexString(resp.flags) + " an=" + resp.ancount)));
        check("legacy 单播回显查询 ID 与问题区(QD=1)", resp != null && resp.id == 0x1234 && resp.qd == 1,
                resp == null ? "null" : ("id=" + Integer.toHexString(resp.id) + " qd=" + resp.qd));

        Rec ptr = find(resp, 12, "_http._tcp.local");
        String ptrTarget = ptr == null ? "" : readName(ptr.rdata, new int[]{0});
        check("PTR -> 实例全名（含中文）", "测试 文件服务._http._tcp.local".equals(ptrTarget), ptrTarget);
        check("legacy 单播 PTR TTL=10", ptr != null && ptr.ttl == 10, ptr == null ? "null" : ("ttl=" + ptr.ttl));

        Rec srv = find(resp, 33, "测试 文件服务._http._tcp.local");
        check("SRV 端口 18080", srv != null && srv.ttl == 10 && srvPort(srv) == 18080, srv == null ? "null" : ("port=" + srvPort(srv)));
        check("SRV 目标 test-box.local", srv != null && "test-box.local".equals(srvTarget(srv)), srv == null ? "null" : srvTarget(srv));

        Rec txt = find(resp, 16, "测试 文件服务._http._tcp.local");
        List<String> entries = txt == null ? new ArrayList<>() : txtEntries(txt);
        check("TXT 包含 path=/ 与自定义 note=书房", entries.contains("path=/") && entries.contains("note=书房") && entries.contains("app=LanFileManager"), String.valueOf(entries));

        Rec arec = find(resp, 1, "test-box.local");
        check("A 记录为 192.168.1.88", arec != null && Arrays.equals(arec.rdata, new byte[]{(byte) 192, (byte) 168, 1, 88}), arec == null ? "null" : Arrays.toString(arec.rdata));

        Rec meta = find(resp, 12, "_services._dns-sd._udp.local");
        check("服务枚举 PTR -> _http._tcp.local", meta != null && "_http._tcp.local".equals(readName(meta.rdata, new int[]{0})), meta == null ? "null" : readName(meta.rdata, new int[]{0}));

        // 2) 直接查 A 记录
        Resp a2 = ask(client, grp, port, buildQuery("Test-Box.local", 1), 2000);
        check("A 查询（大小写不敏感）有应答", find(a2, 1, "test-box.local") != null, String.valueOf(a2 == null ? null : a2.ancount));

        // 3) 查服务实例的 SRV/TXT
        Resp s2 = ask(client, grp, port, buildQuery("测试 文件服务._http._tcp.local", 33), 2000);
        check("SRV 单查有应答", find(s2, 33, "测试 文件服务._http._tcp.local") != null, String.valueOf(s2 == null ? null : s2.ancount));

        // 4) 无关名字不回应
        Resp n = ask(client, grp, port, buildQuery("other-device.local", 1), 700);
        check("无关名字不回应", n == null, n == null ? "" : ("records=" + n.ancount));

        // 5) 响应包（QR=1）不会被当成查询回环回应
        byte[] fakeResp = buildQuery("_http._tcp.local", 12);
        fakeResp[2] = (byte) 0x84;
        Resp loop = ask(client, grp, port, fakeResp, 600);
        check("忽略 QR=1 的响应包", loop == null, loop == null ? "" : ("records=" + loop.ancount));

        // 5.1) 自检探针：服务运行时应探测成功，停止后失败
        check("probe() 服务运行时探测成功", MdnsResponder.probe(group, port, iface, "_http._tcp.local", 12, 2000), "probe=false");

        // 6) 停止后不再应答（并发送 goodbye）
        r.stop();
        Thread.sleep(250);
        Resp after = ask(client, grp, port, buildQuery("_http._tcp.local", 12), 800);
        check("stop() 后不再应答", after == null, after == null ? "" : ("records=" + after.ancount));
        check("stop() 后 isRunning=false", !r.isRunning(), "");
        check("stop() 后 probe() 探测失败", !MdnsResponder.probe(group, port, iface, "_http._tcp.local", 12, 500), "probe=true");

        // 7) sameAs：同一配置不重启，改动任意字段视为不同
        MdnsResponder.Config c2 = new MdnsResponder.Config("Test_Box!", "测试 文件服务", ip, 18080,
                Arrays.asList("path=/", "app=LanFileManager", "note=书房"));
        check("sameAs 相同配置", cfg.sameAs(c2), "");
        MdnsResponder.Config c3 = new MdnsResponder.Config("test-box", "测试 文件服务", ip, 18081,
                Arrays.asList("path=/", "app=LanFileManager", "note=书房"));
        check("sameAs 端口不同", !cfg.sameAs(c3), "");

        client.close();
        System.out.println("\n结果: " + pass + " 通过, " + fail + " 失败");
        System.exit(fail == 0 ? 0 : 1);
    }
}