#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
局域网多设备组网 · 跨设备复制 / 移动到指定文件夹 集成测试

前置条件：
  1. 安卓端已开启「局域网多设备组网模式」并启动服务；
  2. 模拟器等场景已把 UDP 47831 转发到设备，且 TCP 端口（默认 18090）已转发到设备 HTTP 8080：
       adb emu redir add tcp:18090:8080
       adb emu redir add udp:47831:47831
     （真机 / 可直接访问时用 --base http://设备IP:8080 --udp-host 设备IP 即可）

脚本会启动一台模拟组网设备（UDP 47831 广播 + 本地 HTTP 接收服务），验证：
  · 自动发现模拟设备；
  · 复制单个文件到目标设备指定文件夹（不是 Downloads 默认目录），内容逐字节一致；
  · 复制同名冲突自动改名 name (1).ext；
  · 复制整个文件夹（递归子目录、空目录、二进制文件）到指定文件夹；
  · 移动文件 / 文件夹到指定文件夹，成功后删除源；
  · 移动目标已存在同名项目时返回 409，源文件保留、目标原文件不被覆盖；
  · goodbye 后设备从列表移除。

用法：
  python tools/mesh_peer_test.py
  python tools/mesh_peer_test.py --base http://192.168.1.23:8080 --udp-host 192.168.1.23
"""
import argparse
import http.server
import json
import socket
import socketserver
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

FAKE_ID = "fakepeer0001"
FAKE_NAME = "测试设备-PC"
FAKE_PORT = 19090
WORK = "/storage/emulated/0/Download"
FAKE_ROOT = "/fake-store"
FAKE_TARGET = FAKE_ROOT + "/目标文件夹"
FAKE_FOLDER_TARGET = FAKE_ROOT + "/资料目标"
FAKE_MOVE_TARGET = FAKE_ROOT + "/移动目标"

lock = threading.Lock()
fake_files = {}
fake_dirs = {FAKE_ROOT, FAKE_TARGET, FAKE_FOLDER_TARGET, FAKE_MOVE_TARGET}


def _unique_path(base_dir, name, existing):
    full = base_dir.rstrip("/") + "/" + name
    if full not in existing:
        return full
    stem, ext = name, ""
    dot = name.rfind(".")
    if dot > 0:
        stem, ext = name[:dot], name[dot:]
    for i in range(1, 1000):
        cand = base_dir.rstrip("/") + "/" + stem + " (%d)" % i + ext
        if cand not in existing:
            return cand
    return base_dir.rstrip("/") + "/" + stem + " (%d)" % int(time.time() * 1000) + ext


class FakePeerHandler(http.server.BaseHTTPRequestHandler):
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

    def do_POST(self):
        u = urllib.parse.urlparse(self.path)
        q = urllib.parse.parse_qs(u.query)
        n = int(self.headers.get("Content-Length", "0"))
        body = self.rfile.read(n) if n > 0 else b""
        if u.path == "/api/group/receive":
            name = q.get("name", [""])[0]
            base = q.get("dir", [FAKE_ROOT])[0].rstrip("/") or "/"
            kind = q.get("kind", ["file"])[0]
            mode = q.get("mode", ["copy"])[0]
            with lock:
                if base not in fake_dirs:
                    self._json(400, {"error": "目标文件夹不存在"})
                    return
                full = base.rstrip("/") + "/" + name
                if mode == "move" and (full in fake_files or full in fake_dirs):
                    self._json(409, {"error": "目标位置已存在同名项目"})
                    return
                if kind == "dir":
                    if full in fake_files or full in fake_dirs:
                        full = _unique_path(base, name, fake_files | fake_dirs)
                    fake_dirs.add(full)
                    self._json(200, {"ok": True, "name": full.rsplit("/", 1)[-1], "size": 0, "path": full, "kind": "dir"})
                    return
                if full in fake_files:
                    full = _unique_path(base, name, fake_files)
                elif full in fake_dirs:
                    self._json(409, {"error": "存在同名文件夹"})
                    return
                fake_files[full] = body
                self._json(200, {"ok": True, "name": full.rsplit("/", 1)[-1], "size": len(body), "path": full, "kind": "file"})
            return
        if u.path == "/api/delete":
            p = q.get("path", [""])[0].rstrip("/")
            with lock:
                for k in list(fake_files):
                    if k == p or k.startswith(p + "/"):
                        fake_files.pop(k, None)
                for d in list(fake_dirs):
                    if d == p or d.startswith(p + "/"):
                        fake_dirs.discard(d)
            self._json(200, {"ok": True})
            return
        self._json(404, {"error": "fake peer 404"})

    def do_GET(self):
        self._json(404, {"error": "fake peer 404"})


class Srv(socketserver.ThreadingMixIn, http.server.HTTPServer):
    allow_reuse_address = True
    daemon_threads = True


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://127.0.0.1:18090", help="设备 HTTP 地址")
    ap.add_argument("--udp-host", default="127.0.0.1", help="向哪个主机发送模拟 UDP 广播目标")
    ap.add_argument("--udp-target-port", type=int, default=47831)
    ap.add_argument("--fake-port", type=int, default=FAKE_PORT)
    args = ap.parse_args()
    base = args.base.rstrip("/")

    srv = Srv(("0.0.0.0", args.fake_port), FakePeerHandler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()

    stop = {"v": False}

    def beacon_loop():
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        pkt = ("LANFILES_MESH_V1|" + FAKE_ID + "|" + urllib.parse.quote(FAKE_NAME) + "|"
               + str(args.fake_port) + "|9.9.9|0").encode("utf-8")
        while not stop["v"]:
            try:
                s.sendto(pkt, (args.udp_host, args.udp_target_port))
            except Exception:
                pass
            time.sleep(1.0)
        bye = ("LANFILES_MESH_V1|" + FAKE_ID + "|" + urllib.parse.quote(FAKE_NAME) + "|"
               + str(args.fake_port) + "|9.9.9|1").encode("utf-8")
        for _ in range(2):
            try:
                s.sendto(bye, (args.udp_host, args.udp_target_port))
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

    def req(method, path, data=None, headers=None):
        h = dict(headers or {})
        r = urllib.request.Request(base + path, data=data, method=method, headers=h)
        try:
            with urllib.request.urlopen(r, timeout=30) as resp:
                return resp.status, resp.read()
        except urllib.error.HTTPError as e:
            return e.code, e.read()

    def post(path, data=b"", headers=None):
        if "Content-Length" not in (headers or {}):
            headers = dict(headers or {})
            headers["Content-Length"] = str(len(data))
        return req("POST", path, data=data, headers=headers)

    def upload(path_dir, name, data):
        st, body = post("/api/upload?" + urllib.parse.urlencode({"path": path_dir, "name": name, "overwrite": "1"}),
                        data=data, headers={"Content-Type": "application/octet-stream"})
        js = json.loads(body.decode("utf-8")) if body else {}
        return st == 200 and js.get("ok") is True, js

    def download(path):
        return req("GET", "/api/download?path=" + urllib.parse.quote(path, safe=""))

    def mkdir(path_dir, name):
        st, body = post("/api/mkdir?" + urllib.parse.urlencode({"path": path_dir, "name": name}), b"")
        return st == 200

    def del_path(path):
        post("/api/delete?path=" + urllib.parse.quote(path, safe=""), b"")

    print("=== 局域网多设备组网 · 跨设备复制 / 移动测试 ===")
    cleanup_a = []
    try:
        time.sleep(3.2)
        st, body = req("GET", "/api/peers")
        data = json.loads(body.decode("utf-8"))
        peer = next((p for p in data.get("peers", []) if p.get("id") == FAKE_ID), None)
        print("  /api/peers =", json.dumps({"enabled": data.get("enabled"), "count": data.get("count"),
                                             "peers": [(p.get("id"), p.get("name"), p.get("ip"), p.get("port"))
                                                       for p in data.get("peers", [])]}, ensure_ascii=False))
        check("组网模式已开启", data.get("enabled") is True)
        check("自动发现模拟设备", peer is not None)
        check("自动记录名称与 HTTP 端口", peer is not None and peer.get("name") == FAKE_NAME and peer.get("port") == args.fake_port)

        # 1) 复制单个文件到目标设备指定文件夹
        src_file = WORK + "/待办清单.txt"
        st, original = download(src_file)
        check("读取待发送的源文件", st == 200 and len(original) > 0, f"status={st}")
        st, body = post("/api/copy?" + urllib.parse.urlencode({"src": src_file, "dstDir": FAKE_TARGET, "dstPeer": FAKE_ID}))
        res = json.loads(body.decode("utf-8")) if body else {}
        dest1 = FAKE_TARGET + "/待办清单.txt"
        check("复制文件到指定文件夹返回成功", st == 200 and res.get("ok") is True and res.get("name") == "待办清单.txt", f"{st} {res}")
        check("目标文件落盘在所选文件夹（不是 Download）", fake_files.get(dest1) == original and (FAKE_ROOT + "/Download/待办清单.txt") not in fake_files,
              f"received={list(fake_files)[:6]}")
        check("响应返回目标设备保存路径", res.get("path") == dest1, res.get("path"))

        # 2) 复制同名冲突自动改名
        st, body = post("/api/copy?" + urllib.parse.urlencode({"src": src_file, "dstDir": FAKE_TARGET, "dstPeer": FAKE_ID}))
        res = json.loads(body.decode("utf-8")) if body else {}
        dest2 = FAKE_TARGET + "/待办清单 (1).txt"
        check("再次复制同名自动改名 name (1).ext", st == 200 and res.get("name") == "待办清单 (1).txt" and fake_files.get(dest2) == original,
              f"{st} {res}")

        # 3) 复制整个文件夹（递归子目录 / 空文件夹 / 二进制）
        fd = WORK + "/mesh_copy_dir_test"
        if mkdir(WORK, "mesh_copy_dir_test"):
            cleanup_a.append(fd)
            mkdir(fd, "子目录")
            mkdir(fd, "空目录")
            up_ok, _ = upload(fd, "a.txt", b"alpha-content-" * 10)
            up_ok2, _ = upload(fd + "/子目录", "b.bin", bytes(range(256)) * 8)
            check("准备测试文件夹及子目录文件", up_ok and up_ok2)
            st, body = post("/api/copy?" + urllib.parse.urlencode({"src": fd, "dstDir": FAKE_FOLDER_TARGET, "dstPeer": FAKE_ID}))
            res = json.loads(body.decode("utf-8")) if body else {}
            base_dst = FAKE_FOLDER_TARGET + "/mesh_copy_dir_test"
            check("复制文件夹到指定文件夹返回成功", st == 200 and res.get("ok") is True and res.get("name") == "mesh_copy_dir_test", f"{st} {res}")
            check("递归复制文件夹与空目录", base_dst in fake_dirs and (base_dst + "/子目录") in fake_dirs and (base_dst + "/空目录") in fake_dirs,
                  sorted(d for d in fake_dirs if d.startswith(base_dst)))
            check("递归复制文件内容逐字节一致",
                  fake_files.get(base_dst + "/a.txt") == b"alpha-content-" * 10
                  and fake_files.get(base_dst + "/子目录/b.bin") == bytes(range(256)) * 8,
                  [k for k in fake_files if k.startswith(base_dst)])
            check("统计返回文件数与字节数", res.get("files") == 2 and res.get("size") == 10 * len(b"alpha-content-") + 256 * 8, res)

        # 4) 移动单个文件并删除源
        mv_name = "mesh_move_test.txt"
        mv_src = WORK + "/" + mv_name
        mv_data = b"move-me-content"
        up_ok, _ = upload(WORK, mv_name, mv_data)
        cleanup_a.append(mv_src)
        check("准备待移动源文件", up_ok)
        st, body = post("/api/move?" + urllib.parse.urlencode({"src": mv_src, "dstDir": FAKE_MOVE_TARGET, "dstPeer": FAKE_ID}))
        res = json.loads(body.decode("utf-8")) if body else {}
        mv_dst = FAKE_MOVE_TARGET + "/" + mv_name
        check("移动文件到指定文件夹返回成功", st == 200 and res.get("ok") is True and res.get("op") == "move", f"{st} {res}")
        check("目标设备收到被移动文件内容", fake_files.get(mv_dst) == mv_data, fake_files.get(mv_dst))
        st, _ = download(mv_src)
        check("移动成功后源文件已删除", st == 404, f"status={st}")

        # 5) 移动冲突：目标已有同名项目 → 409，目标不被覆盖，源仍保留
        conflict_src = WORK + "/" + mv_name
        new_data = b"new-source-must-stay"
        up_ok, _ = upload(WORK, mv_name, new_data)
        cleanup_a.append(conflict_src)
        check("准备冲突测试源文件", up_ok)
        st, body = post("/api/move?" + urllib.parse.urlencode({"src": conflict_src, "dstDir": FAKE_MOVE_TARGET, "dstPeer": FAKE_ID}))
        res = json.loads(body.decode("utf-8")) if body else {}
        check("移动到同名目标返回 409", st == 409, f"{st} {res}")
        check("失败信息说明同名冲突", "同名" in (res.get("error") or ""), res)
        check("目标已有文件未被覆盖", fake_files.get(mv_dst) == mv_data, fake_files.get(mv_dst))
        st, still = download(conflict_src)
        check("移动失败后源文件保留", st == 200 and still == new_data, f"status={st}")

        # 6) 移动整个文件夹
        mvd = WORK + "/mesh_move_dir_test"
        if mkdir(WORK, "mesh_move_dir_test"):
            cleanup_a.append(mvd)
            mkdir(mvd, "子文件夹")
            upload(mvd, "m.txt", b"move-folder-file")
            upload(mvd + "/子文件夹", "n.txt", b"nested-file")
            st, body = post("/api/move?" + urllib.parse.urlencode({"src": mvd, "dstDir": FAKE_MOVE_TARGET, "dstPeer": FAKE_ID}))
            res = json.loads(body.decode("utf-8")) if body else {}
            dst_dir = FAKE_MOVE_TARGET + "/mesh_move_dir_test"
            check("移动文件夹到指定文件夹返回成功", st == 200 and res.get("ok") is True, f"{st} {res}")
            check("移动文件夹递归复制文件", fake_files.get(dst_dir + "/m.txt") == b"move-folder-file"
                  and fake_files.get(dst_dir + "/子文件夹/n.txt") == b"nested-file", [k for k in fake_files if k.startswith(dst_dir)])
            st, body = req("GET", "/api/list?path=" + urllib.parse.quote(WORK, safe=""))
            items = json.loads(body.decode("utf-8")).get("items", []) if st == 200 else []
            check("移动文件夹成功后源文件夹已删除", all(i.get("name") != "mesh_move_dir_test" for i in items))

        # 7) 目标设备不存在 / 离线
        st, body = post("/api/copy?" + urllib.parse.urlencode({"src": src_file, "dstDir": FAKE_TARGET, "dstPeer": "no-such-peer"}))
        check("目标设备不在线返回 404", st == 404, f"{st} {body[:100]}")

        stop["v"] = True
        time.sleep(1.3)
        st, body = req("GET", "/api/peers")
        data = json.loads(body.decode("utf-8"))
        check("goodbye 后设备立即从列表移除", all(p.get("id") != FAKE_ID for p in data.get("peers", [])))
    finally:
        for p in cleanup_a:
            del_path(p)
        stop["v"] = True
        srv.shutdown()
    print(f"\n结果: {passed} 通过, {failed} 失败")
    raise SystemExit(1 if failed else 0)


if __name__ == "__main__":
    main()