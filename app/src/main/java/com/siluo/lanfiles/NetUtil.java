package com.siluo.lanfiles;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * 局域网地址探测：只挑出局域网（Wi-Fi / 热点 / 以太网 / USB 共享）上的 IPv4 私有地址，
 * 排除蜂窝数据、回环、链路本地地址。
 */
final class NetUtil {

    private NetUtil() {
    }

    static final class Candidate {
        final Inet4Address address;
        final String iface;
        final int score;

        Candidate(Inet4Address address, String iface, int score) {
            this.address = address;
            this.iface = iface;
            this.score = score;
        }
    }

    /** 返回按优先级排序的局域网候选地址，最合适的排在最前面。 */
    static List<Candidate> candidates() {
        List<Candidate> list = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            if (nis == null) {
                return list;
            }
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                try {
                    if (!ni.isUp() || ni.isLoopback()) {
                        continue;
                    }
                } catch (Exception e) {
                    continue;
                }
                String name = ni.getName() == null ? "" : ni.getName().toLowerCase();
                int score = scoreOf(name);
                if (score <= 0) {
                    continue;
                }
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!(a instanceof Inet4Address)) {
                        continue;
                    }
                    if (a.isLoopbackAddress() || a.isLinkLocalAddress()) {
                        continue;
                    }
                    if (!a.isSiteLocalAddress()) {
                        continue;
                    }
                    list.add(new Candidate((Inet4Address) a, ni.getName(), score));
                }
            }
        } catch (Exception ignored) {
        }
        Collections.sort(list, (x, y) -> Integer.compare(y.score, x.score));
        return list;
    }

    static Inet4Address best() {
        List<Candidate> list = candidates();
        return list.isEmpty() ? null : list.get(0).address;
    }

    /** 找到持有指定 IPv4 地址的网络接口（给 mDNS 组播使用）；找不到返回 null。 */
    static NetworkInterface ifaceFor(Inet4Address ip) {
        if (ip == null) {
            return null;
        }
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            if (nis == null) {
                return null;
            }
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                String want = ip.getHostAddress();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && (a.equals(ip) || want.equals(a.getHostAddress()))) {
                        return ni;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static int scoreOf(String name) {
        // 蜂窝数据网卡：一律排除，保证服务只在局域网可达
        if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp")
                || name.startsWith("wwan") || name.startsWith("dummy") || name.startsWith("tun")
                || name.startsWith("ppp") || name.startsWith("radio") || name.startsWith("clat")) {
            return 0;
        }
        if (name.startsWith("wlan") || name.startsWith("wifi")) {
            return 100;
        }
        if (name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap")) {
            return 90;
        }
        if (name.startsWith("eth") || name.startsWith("en")) {
            return 80;
        }
        if (name.startsWith("rndis") || name.startsWith("usb")) {
            return 60;
        }
        return 30;
    }
}