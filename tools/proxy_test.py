#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
局域网多设备组网 · 统一页面代理测试

模拟一台组网设备（UDP 47831 广播 + 本地 HTTP 服务），验证入口设备：
  · 通过 /api/peer/<id>/<rest> 反向代理目标设备接口（JSON / 下载 / 上传 / Range）
  · 代理请求自动附带 X-LanFiles-Mesh-From 标识头，供目标设备识别组网来源
  · 目标设备接口内容、状态码、响应头与请求体逐字节一致
  · 目标设备离线时返回清晰的 JSON 错误

用法（模拟器先执行 adb emu redir add tcp:18090:8080 与 udp:47831:47831）：
  python tools/proxy_test.py
  python tools/proxy_test.py --base http://192.168.1.23:8080 --udp-host 192.168.1.23 --fake-host 192.168.1.23
"""
import argparse
import base64
import http.server
import json
import socket
import socketserver
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

FAKE_ID = "proxypeer001"
FAKE_NAME = "代理测试设备"
FAKE_PORT = 19091

record = {"info": 0, "list": 0, "uploads": [], "ranges": [], "mesh_headers": []}


class FakePeerHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *a):
        pass

    def _json(self, code, obj):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)

    def _record_mesh(self):
        mh = self.headers.get("X-LanFiles-Mesh-From")
        if mh:
            record["mesh_headers"].append(mh)

    def do_GET(self):
        self._record_mesh()
        u = urllib.parse.urlparse(self.path)
        q = urllib.parse.parse_qs(u.query)
        if u.path == "/api/info":
            record["info"] += 1
            self._json(200, {
                "device": "FakePeer-PC",
                "roots": [{"name": "对方设备存储", "path": "/fake-root"}],
                "storage": {"total": 64 * 1024 ** 3, "free": 32 * 1024 ** 3},
                "battery": {"level": 66, "charging": False},
            })
        elif u.path == "/api/list":
            record["list"] += 1
            self._json(200, {
                "path": q.get("path", ["/fake-root"])[0],
                "parent": "",
                "items": [{"name": "来自对方设备的文件.txt", "dir": False, "size": 18, "mtime": 1700000000000,
                           "path": "/fake-root/来自对方设备的文件.txt"}],
            })
        elif u.path == "/api/download":
            if q.get("chunked"):
                parts = [b"chunk-one-" * 200, b"chunk-two-" * 300, b"end"]
                self.send_response(200)
                self.send_header("Content-Type", "application/octet-stream")
                self.send_header("Transfer-Encoding", "chunked")
                self.send_header("Connection", "close")
                self.end_headers()
                for part in parts:
                    self.wfile.write(("%x\r\n" % len(part)).encode("ascii") + part + b"\r\n")
                self.wfile.write(b"0\r\n\r\n")
                self.wfile.flush()
                return
            rng = self.headers.get("Range")
            record["ranges"].append(rng)
            data = b"FAKE-PEER-CONTENT-0123456789"
            if rng and rng.startswith("bytes="):
                start_s = rng[len("bytes="):].split("-")[0]
                start = int(start_s) if start_s else 0
                part = data[start:]
                self.send_response(206)
                self.send_header("Content-Type", "application/octet-stream")
                self.send_header("Content-Range", "bytes %d-%d/%d" % (start, len(data) - 1, len(data)))
                self.send_header("Content-Length", str(len(part)))
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Content-Disposition", "attachment; filename*=UTF-8''fake-peer.txt")
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(part)
            else:
                self.send_response(200)
                self.send_header("Content-Type", "application/octet-stream")
                self.send_header("Content-Length", str(len(data)))
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Content-Disposition", "attachment; filename=\"fake-peer.txt\"")
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(data)
        else:
            self._json(404, {"error": "fake peer 404"})

    def do_POST(self):
        self._record_mesh()
        u = urllib.parse.urlparse(self.path)
        q = urllib.parse.parse_qs(u.query)
        n = int(self.headers.get("Content-Length", "0"))
        body = self.rfile.read(n) if n > 0 else b""
        if u.path == "/api/upload":
            record["uploads"].append({"path": self.path, "size": len(body), "sha": hash(body), "body": body})
            self._json(200, {"ok": True, "done": True, "offset": len(body), "name": q.get("name", [""])[0]})
        else:
            self._json(200, {"ok": True, "path": u.path, "size": len(body)})


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://127.0.0.1:18090", help="入口设备 HTTP 地址")
    ap.add_argument("--udp-host", default="127.0.0.1", help="模拟 UDP 广播发送到哪个主机")
    ap.add_argument("--udp-port", type=int, default=47831)
    ap.add_argument("--fake-port", type=int, default=FAKE_PORT)
    ap.add_argument("--password", default="", help="入口设备访问密码（可选，用于验证密码保护与组网来源免密）")
    args = ap.parse_args()
    base = args.base.rstrip("/")
    auth_b64 = base64.b64encode(("lanfiles:" + args.password).encode("utf-8")).decode("ascii") if args.password else ""

    def request(method, path, data=None, headers=None, auth=True):
        h = dict(headers or {})
        if auth and auth_b64:
            h["Authorization"] = "Basic " + auth_b64
        req = urllib.request.Request(base + path, data=data, method=method, headers=h)
        try:
            with urllib.request.urlopen(req, timeout=15) as r:
                return r.status, dict(r.headers), r.read()
        except urllib.error.HTTPError as e:
            return e.code, dict(e.headers), e.read()

    class Srv(socketserver.ThreadingMixIn, http.server.HTTPServer):
        allow_reuse_address = True
        daemon_threads = True

    srv = Srv(("0.0.0.0", args.fake_port), FakePeerHandler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()

    stop = {"v": False}

    def beacon_loop():
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        pkt = ("LANFILES_MESH_V1|" + FAKE_ID + "|" + urllib.parse.quote(FAKE_NAME) + "|"
               + str(args.fake_port) + "|9.9.9|0").encode("utf-8")
        while not stop["v"]:
            try:
                s.sendto(pkt, (args.udp_host, args.udp_port))
            except Exception:
                pass
            time.sleep(1.0)
        bye = ("LANFILES_MESH_V1|" + FAKE_ID + "|" + urllib.parse.quote(FAKE_NAME) + "|"
               + str(args.fake_port) + "|9.9.9|1").encode("utf-8")
        for _ in range(2):
            try:
                s.sendto(bye, (args.udp_host, args.udp_port))
            except Exception:
                pass
        s.close()

    threading.Thread(target=beacon_loop, daemon=True).start()

    passed = 0
    failed = 0

    def check(name, cond, detail=""):
        nonlocal passed, failed
        if cond:
            passed += 1
            print("  [PASS] " + name)
        else:
            failed += 1
            print("  [FAIL] " + name + ("  " + str(detail) if detail else ""))

    print("=== 组网统一页面代理测试 ===")
    try:
        time.sleep(3.5)
        st, _, body = request("GET", "/api/peers")
        data = json.loads(body.decode("utf-8"))
        peer = next((p for p in data.get("peers", []) if p.get("id") == FAKE_ID), None)
        self_id = data.get("self", {}).get("id", "")
        print("  peer =", {k: peer.get(k) for k in ("id", "name", "ip", "port")} if peer else None)
        check("自动发现模拟组网设备", peer is not None)
        if not peer:
            raise RuntimeError("未发现模拟设备，无法继续代理测试")
        check("模拟设备地址可被入口访问", peer.get("ip", "").startswith("10.") or peer.get("ip") == "127.0.0.1")

        # 1) JSON 代理：/api/peer/<id>/info → fake /api/info
        st, _, body = request("GET", "/api/peer/%s/info" % FAKE_ID)
        info = json.loads(body.decode("utf-8")) if body else {}
        check("代理 GET /info 返回 200", st == 200, f"{st} {body[:120]}")
        check("代理返回对方设备信息", info.get("device") == "FakePeer-PC" and info.get("battery", {}).get("level") == 66, info)
        check("代理把对方存储/根目录原样返回", info.get("roots") and info.get("roots")[0].get("path") == "/fake-root", info)
        check("对方收到内部组网标识头", self_id in record["mesh_headers"], f"self={self_id} seen={set(record['mesh_headers'])}")

        # 2) 列表代理
        st, _, body = request("GET", "/api/peer/%s/list?path=%s" % (FAKE_ID, urllib.parse.quote("/fake-root")))
        lst = json.loads(body.decode("utf-8")) if body else {}
        check("代理列表返回对方的文件", st == 200 and lst.get("items", [{}])[0].get("name") == "来自对方设备的文件.txt", f"{st} {lst}")
        check("代理正确传递查询参数", lst.get("path") == "/fake-root", lst)

        # 3) 下载代理（含 Content-Disposition / 二进制）
        st, hd, body = request("GET", "/api/peer/%s/download?path=%s" % (FAKE_ID, urllib.parse.quote("/fake-root/a.txt")))
        check("代理下载返回 200 且内容完整", st == 200 and body == b"FAKE-PEER-CONTENT-0123456789", f"{st} {body[:40]!r}")
        cd = hd.get("Content-Disposition") or hd.get("content-disposition") or ""
        check("代理保留下载响应头", "attachment" in cd and "fake-peer.txt" in cd, cd)

        # 3.5) 流式 chunked 响应转发（大文件夹 ZIP 下载等场景）
        st, hd, body = request("GET", "/api/peer/%s/download?chunked=1&path=%s" % (FAKE_ID, urllib.parse.quote("/fake-root/dir")))
        want_chunked = b"chunk-one-" * 200 + b"chunk-two-" * 300 + b"end"
        check("代理完整流式转发 chunked 下载（ZIP 等）", st == 200 and body == want_chunked,
              f"{st} got={len(body)} want={len(want_chunked)}")

        # 4) Range 代理（视频拖动/断点续传的基础）
        st, hd, body = request("GET", "/api/peer/%s/download?path=%s" % (FAKE_ID, urllib.parse.quote("/fake-root/a.txt")),
                               headers={"Range": "bytes=5-"})
        cr = hd.get("Content-Range") or hd.get("content-range") or ""
        check("代理保留 Range 请求并返回 206", st == 206 and body == b"PEER-CONTENT-0123456789", f"{st} {body[:30]!r}")
        check("代理保留 Content-Range 响应头", cr == "bytes 5-27/28", cr)
        check("Range 头传给目标设备", "bytes=5-" in record["ranges"], record["ranges"])

        # 5) 上传代理（带 Content-Length，断点续传分片）
        payload = b"hello-peer-upload-" + b"x" * 4096
        st, _, body = request("POST", "/api/peer/%s/upload?path=%s&name=%s&offset=0&total=%d" % (
            FAKE_ID, urllib.parse.quote("/fake-root"), urllib.parse.quote("上传测试.bin"), len(payload)),
            data=payload, headers={"Content-Type": "application/octet-stream"})
        res = json.loads(body.decode("utf-8")) if body else {}
        up = record["uploads"][-1] if record["uploads"] else {}
        check("代理上传返回成功", st == 200 and res.get("done") is True and res.get("name") == "上传测试.bin", f"{st} {res}")
        check("目标设备收到完整请求体", up.get("size") == len(payload) and up.get("body") == payload,
              f"size={up.get('size')} want={len(payload)}")
        check("上传路径与查询参数完整", up.get("path", "").startswith("/api/upload?") and "total=" in up.get("path", ""), up.get("path"))

        # 5.5) 访问密码保护与组网来源免密（与目标设备收到的代理请求走同一校验逻辑）
        if args.password:
            st, _, _ = request("GET", "/api/info", auth=False)
            check("开启密码后浏览器无凭据访问返回 401", st == 401, st)
            st, _, body = request("GET", "/api/info", auth=False, headers={"X-LanFiles-Mesh-From": FAKE_ID})
            check("已组网设备来源携带内部标识头免密访问", st == 200, f"{st} {body[:100]}")
            st, _, _ = request("GET", "/api/info", auth=False, headers={"X-LanFiles-Mesh-From": "unknown-peer-id"})
            check("未知来源携带伪造标识头仍需密码", st == 401, st)
            st, _, body = request("GET", "/api/peer/%s/info" % FAKE_ID)
            info = json.loads(body.decode("utf-8")) if body else {}
            check("客户端登录入口设备后代理访问其他设备无需再次密码", st == 200 and info.get("device") == "FakePeer-PC", f"{st} {info}")

        # 6) 目标离线/不存在
        st, _, body = request("GET", "/api/peer/no-such-device/info")
        res = json.loads(body.decode("utf-8")) if body else {}
        check("不存在的组网设备返回 404 JSON", st == 404 and "error" in res, f"{st} {res}")

        stop["v"] = True
        time.sleep(1.3)
        st, _, body = request("GET", "/api/peers")
        data = json.loads(body.decode("utf-8"))
        check("模拟设备 goodbye 后从列表移除", all(p.get("id") != FAKE_ID for p in data.get("peers", [])))
        st, _, body = request("GET", "/api/peer/%s/info" % FAKE_ID)
        check("离线设备代理返回 404 JSON", st == 404 and b"error" in body, f"{st} {body[:100]}")
    finally:
        stop["v"] = True
        time.sleep(0.2)
        srv.shutdown()
    print(f"\n结果: {passed} 通过, {failed} 失败")
    raise SystemExit(1 if failed else 0)


if __name__ == "__main__":
    main()