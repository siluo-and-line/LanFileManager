package com.siluo.lanfiles;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 局域网多设备组网 · 协议与设备表宿主 JVM 自测（不依赖 Android）。
 *
 * 编译运行：
 *   & "$jbr\javac.exe" -encoding UTF-8 -d out app\src\main\java\com\siluo\lanfiles\MeshDiscovery.java tools\MeshSelfTest.java
 *   & "$jbr\java.exe" -cp out com.siluo.lanfiles.MeshSelfTest
 */
public final class MeshSelfTest {
    private static int pass = 0;
    private static int fail = 0;

    private static void check(String name, boolean cond) {
        check(name, cond, null);
    }

    private static void check(String name, boolean cond, String detail) {
        if (cond) {
            pass++;
            System.out.println("  [PASS] " + name);
        } else {
            fail++;
            System.out.println("  [FAIL] " + name + (detail == null ? "" : "  " + detail));
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== MeshDiscovery 自测 ===");

        // 1) 广播包编解码
        String pkt = MeshDiscovery.buildPacket("dev-a1", "书房 手机 | 测试", 8080, "1.4.0", false);
        check("广播包以魔数开头", pkt.startsWith("LANFILES_MESH_V1|"), pkt);
        MeshDiscovery.Packet p = MeshDiscovery.parsePacket(pkt.getBytes(StandardCharsets.UTF_8));
        check("解析成功", p != null);
        check("设备 ID 一致", p != null && "dev-a1".equals(p.id));
        check("中文/空格/竖线名称往返一致", p != null && "书房 手机 | 测试".equals(p.name), p == null ? "null" : p.name);
        check("HTTP 端口一致", p != null && p.port == 8080);
        check("版本一致", p != null && "1.4.0".equals(p.version));
        check("bye=false", p != null && !p.bye);

        String byePkt = MeshDiscovery.buildPacket("dev-b2", "客厅平板", 9090, "1.4.0", true);
        MeshDiscovery.Packet bp = MeshDiscovery.parsePacket(byePkt.getBytes(StandardCharsets.UTF_8));
        check("goodbye 包解析 bye=true", bp != null && bp.bye && bp.port == 9090);

        check("错误魔数被拒", MeshDiscovery.parsePacket("XXXX|a|b|8080|1.0|0".getBytes(StandardCharsets.UTF_8)) == null);
        check("非法端口被拒", MeshDiscovery.parsePacket("LANFILES_MESH_V1|a|b|80|1.0|0".getBytes(StandardCharsets.UTF_8)) == null);
        check("空设备 ID 被拒", MeshDiscovery.parsePacket("LANFILES_MESH_V1||b|8080|1.0|0".getBytes(StandardCharsets.UTF_8)) == null);
        check("字段不足被拒", MeshDiscovery.parsePacket("LANFILES_MESH_V1|a|b|8080".getBytes(StandardCharsets.UTF_8)) == null);
        check("随意文本被拒", MeshDiscovery.parsePacket("hello world".getBytes(StandardCharsets.UTF_8)) == null);

        // 2) 设备表
        MeshDiscovery mesh = new MeshDiscovery(47831, "self-id", "本机 Pixel", 8080, "1.4.0");
        InetAddress ipA = InetAddress.getByName("192.168.1.50");
        InetAddress ipB = InetAddress.getByName("192.168.1.77");

        mesh.handlePacket(pkt.getBytes(StandardCharsets.UTF_8), ipA, 47831);
        check("发现一台设备", mesh.peerCount() == 1);
        MeshDiscovery.Peer a = mesh.find("dev-a1");
        check("按 ID 查找成功", a != null);
        check("记录来源 IP", a != null && "192.168.1.50".equals(a.ip));
        check("记录 HTTP 端口", a != null && a.port == 8080);
        check("生成访问 URL", a != null && "http://192.168.1.50:8080/".equals(a.url()));
        check("isKnownPeerIp 命中", mesh.isKnownPeerIp("192.168.1.50"));
        check("isKnownPeerIp 不误判", !mesh.isKnownPeerIp("192.168.1.99"));
        check("knowsPeer 命中", mesh.knowsPeer("dev-a1"));
        check("knowsPeer 不误判", !mesh.knowsPeer("none"));

        // 3) 本机自己的包忽略
        String selfPkt = MeshDiscovery.buildPacket("self-id", "本机 Pixel", 8080, "1.4.0", false);
        mesh.handlePacket(selfPkt.getBytes(StandardCharsets.UTF_8), ipA, 47831);
        check("忽略自己的广播", mesh.peerCount() == 1);

        // 4) 第二台设备 & 名称排序 & 更新
        String pktB = MeshDiscovery.buildPacket("dev-b2", "Alpha 平板", 9090, "1.4.1", false);
        mesh.handlePacket(pktB.getBytes(StandardCharsets.UTF_8), ipB, 47831);
        check("发现第二台设备", mesh.peerCount() == 2);
        List<MeshDiscovery.Peer> list = mesh.peers();
        check("设备列表按名称排序", list.size() == 2 && list.get(0).id.equals("dev-b2"), list.toString());
        // 同一设备换了 IP / 端口：更新而不是新增
        String pktA2 = MeshDiscovery.buildPacket("dev-a1", "书房 手机 | 测试", 8181, "1.4.1", false);
        mesh.handlePacket(pktA2.getBytes(StandardCharsets.UTF_8), ipB, 47831);
        check("同 ID 更新不新增", mesh.peerCount() == 2);
        MeshDiscovery.Peer a2 = mesh.find("dev-a1");
        check("更新后端口/版本/IP 生效", a2 != null && a2.port == 8181 && "1.4.1".equals(a2.version) && "192.168.1.77".equals(a2.ip));

        // 5) goodbye 立即移除
        mesh.handlePacket(byePkt.getBytes(StandardCharsets.UTF_8), ipB, 47831);
        check("收到 goodbye 后移除设备", mesh.find("dev-b2") == null && mesh.peerCount() == 1);
        check("其他设备不受影响", mesh.find("dev-a1") != null);

        // 6) 非法包不会破坏设备表
        mesh.handlePacket("garbage".getBytes(StandardCharsets.UTF_8), ipA, 47831);
        mesh.handlePacket(new byte[0], ipA, 47831);
        check("非法包被忽略", mesh.peerCount() == 1);

        System.out.println("\n结果: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) {
            System.exit(1);
        }
    }
}