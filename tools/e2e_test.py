# -*- coding: utf-8 -*-
"""局域网文件管理 HTTP 接口端到端测试。
用法: python e2e_test.py [host] [port]
默认 http://127.0.0.1:18080 （adb/emulator 端口转发到设备 8080）
"""
import http.client
import json
import os
import subprocess
import sys
import time
import urllib.parse

HOST = sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1"
PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 18080
ROOT = "/storage/emulated/0"
WORK = ROOT + "/lantest"

passed = 0
failed = 0


def check(name, cond, detail=""):
    global passed, failed
    if cond:
        passed += 1
        print(f"  [PASS] {name}")
    else:
        failed += 1
        print(f"  [FAIL] {name}  {detail}")


def req(method, path, body=None, headers=None, raw_query=False):
    conn = http.client.HTTPConnection(HOST, PORT, timeout=30)
    url = path if raw_query else path
    conn.request(method, url, body=body, headers=headers or {})
    r = conn.getresponse()
    data = r.read()
    hdrs = {k.lower(): v for k, v in r.getheaders()}
    conn.close()
    return r.status, hdrs, data


def api(method, endpoint, **params):
    qs = urllib.parse.urlencode(params)
    status, hdrs, data = req(method, f"/api/{endpoint}?{qs}" if qs else f"/api/{endpoint}")
    try:
        js = json.loads(data.decode("utf-8"))
    except Exception:
        js = None
    return status, js, data


print("== 静态页面 ==")
st, h, d0 = req("GET", "/")
check("GET / 返回网页", st == 200 and "局域网文件管理" in d0.decode("utf-8"), f"status={st}")
st, h, d = req("GET", "/static/app.js")
check("GET /static/app.js", st == 200 and len(d) > 10000, f"status={st} len={len(d)}")
st, h, d = req("GET", "/static/style.css")
check("GET /static/style.css", st == 200 and "topbar" in d.decode("utf-8"), f"status={st}")
st, h, d = req("GET", "/static/favicon.svg")
check("GET /static/favicon.svg", st == 200 and b"<svg" in d, f"status={st}")
st, h, d = req("GET", "/static/../AndroidManifest.xml")
check("静态资源路径穿越被拒", st == 404, f"status={st}")

print("== 信息与列表 ==")
st, js, _ = api("GET", "info")
check("/api/info", st == 200 and js and js["port"] == 8080 and js["ip"] and js["storage"]["total"] > 0, str(js))
bat = (js or {}).get("battery") or {}
check("info 含设备电量 battery.level/charging", isinstance(bat.get("level"), int) and 0 <= bat["level"] <= 100 and isinstance(bat.get("charging"), bool), str(bat))
d0s = d0.decode("utf-8")
check("网页顶栏含电量元素（容量左侧）", 'id="battery"' in d0s and 'id="storage"' in d0s and d0s.index('id="battery"') < d0s.index('id="storage"'), "battery/storage order")
st, js, _ = api("GET", "list")
check("/api/list 根目录", st == 200 and js["path"] == ROOT and isinstance(js["items"], list) and len(js["items"]) > 0,
      str(js)[:200])
check("根目录 parent 为空", js["parent"] == "", repr(js.get("parent")))
st, js, _ = api("GET", "list", path="/data")
check("越界目录 /data 被拒", st == 403 and js and "error" in js, f"status={st} {js}")
st, js, _ = api("GET", "list", path=ROOT + "/../../etc")
check("越界路径 .. 被拒", st == 403, f"status={st} {js}")

print("== 新建文件夹 ==")
api("POST", "delete", path=WORK)  # 清理上次残留
st, js, _ = api("POST", "mkdir", path=ROOT, name="lantest")
check("新建 lantest", st == 200 and js.get("ok"), f"status={st} {js}")
st, js, _ = api("POST", "mkdir", path=ROOT, name="lantest")
check("重复新建返回 409", st == 409, f"status={st} {js}")
st, js, _ = api("POST", "mkdir", path=ROOT, name="../evil")
check("非法名称被拒", st == 400, f"status={st} {js}")
st, js, _ = api("POST", "mkdir", path=WORK, name="子目录")
check("新建中文子目录", st == 200, f"status={st} {js}")

print("== 上传 / 下载 / 预览 ==")
text_body = "你好，世界！\nhello world\n".encode("utf-8")
st, hdrs, data = req("POST", "/api/upload?" + urllib.parse.urlencode({"path": WORK, "name": "测试 文件.txt", "overwrite": "1"}),
                     body=text_body, headers={"Content-Length": str(len(text_body))})
js = json.loads(data.decode("utf-8"))
check("上传中文文本文件", st == 200 and js.get("ok") and js.get("size") == len(text_body), f"status={st} {js}")

blob = os.urandom(2 * 1024 * 1024 + 123)
st, hdrs, data = req("POST", "/api/upload?" + urllib.parse.urlencode({"path": WORK, "name": "blob.bin", "overwrite": "1"}),
                     body=blob, headers={"Content-Length": str(len(blob))})
js = json.loads(data.decode("utf-8"))
check("上传 2MB 二进制文件", st == 200 and js.get("size") == len(blob), f"status={st} {js}")

# chunked 上传
chunk_body = b"chunked-upload-content-" * 1000
chunks = b""
step = 4096
for i in range(0, len(chunk_body), step):
    part = chunk_body[i:i + step]
    chunks += ("%x\r\n" % len(part)).encode() + part + b"\r\n"
chunks += b"0\r\n\r\n"
st, hdrs, data = req("POST", "/api/upload?" + urllib.parse.urlencode({"path": WORK, "name": "chunked.bin", "overwrite": "1"}),
                     body=chunks, headers={"Transfer-Encoding": "chunked"})
js = json.loads(data.decode("utf-8"))
check("chunked 上传", st == 200 and js.get("size") == len(chunk_body), f"status={st} {js}")

st, js, _ = api("GET", "list", path=WORK)
names = {it["name"]: it for it in js["items"]}
check("列表包含上传的文件", all(n in names for n in ["测试 文件.txt", "blob.bin", "chunked.bin", "子目录"]), str(list(names)))

st, hdrs, data = req("GET", "/api/download?" + urllib.parse.urlencode({"path": WORK + "/测试 文件.txt"}))
check("下载文本内容一致", st == 200 and data == text_body, f"status={st} len={len(data)}")
check("下载带 attachment", "attachment" in hdrs.get("content-disposition", "") and "filename*=UTF-8''" in hdrs.get("content-disposition", ""), hdrs.get("content-disposition", ""))

st, hdrs, data = req("GET", "/api/download?" + urllib.parse.urlencode({"path": WORK + "/blob.bin"}))
check("下载 2MB 二进制一致", st == 200 and data == blob and int(hdrs["content-length"]) == len(blob), f"status={st} len={len(data)}")

st, hdrs, data = req("GET", "/api/download?" + urllib.parse.urlencode({"path": WORK + "/blob.bin"}), headers={"Range": "bytes=100-199"})
check("Range 206 正确", st == 206 and data == blob[100:200] and hdrs.get("content-range") == f"bytes 100-199/{len(blob)}", f"status={st} range={hdrs.get('content-range')}")

st, hdrs, data = req("GET", "/api/view?" + urllib.parse.urlencode({"path": WORK + "/blob.bin"}))
check("view 为 inline", st == 200 and "inline" in hdrs.get("content-disposition", ""), hdrs.get("content-disposition", ""))

st, js, _ = api("GET", "text", path=WORK + "/测试 文件.txt")
check("/api/text 内容正确", st == 200 and js["content"] == text_body.decode("utf-8") and js["truncated"] is False, str(js)[:120])
st, js, _ = api("GET", "text", path=WORK + "/blob.bin")
check("/api/text 二进制被拒", st == 415, f"status={st}")

print("== 文件夹压缩下载（ZIP） ==")
import io as _io
import zipfile as _zip
zt = WORK + "/压缩目录"
api("POST", "mkdir", path=WORK, name="压缩目录")
api("POST", "mkdir", path=zt, name="嵌套目录")
api("POST", "mkdir", path=zt, name="空目录")
z1 = "压缩包内容 hello zip\n".encode("utf-8")
z2 = ("嵌套目录的中文内容 " * 200).encode("utf-8")
req("POST", "/api/upload?" + urllib.parse.urlencode({"path": zt, "name": "hello.txt", "overwrite": "1"}),
    body=z1, headers={"Content-Length": str(len(z1))})
req("POST", "/api/upload?" + urllib.parse.urlencode({"path": zt + "/嵌套目录", "name": "中文 文件.txt", "overwrite": "1"}),
    body=z2, headers={"Content-Length": str(len(z2))})
st, hdrs, data = req("GET", "/api/download?" + urllib.parse.urlencode({"path": zt}))
check("下载文件夹返回 200 ZIP（chunked）", st == 200 and hdrs.get("content-type") == "application/zip" and hdrs.get("transfer-encoding") == "chunked",
      f"status={st} ct={hdrs.get('content-type')} te={hdrs.get('transfer-encoding')}")
cd = hdrs.get("content-disposition", "")
check("ZIP 附件名带中文 filename*", "attachment" in cd and "filename*=UTF-8''" in cd and "%E5%8E%8B%E7%BC%A9%E7%9B%AE%E5%BD%95.zip" in cd, cd)
check("ZIP 魔数/结束标记正确", data[:4] == b"PK\x03\x04" and data[-22:-18] == b"PK\x05\x06", f"head={data[:4].hex()} tail={data[-22:-18].hex()}")
zf = _zip.ZipFile(_io.BytesIO(data))
names = zf.namelist()
expect_names = {"压缩目录/", "压缩目录/hello.txt", "压缩目录/嵌套目录/", "压缩目录/嵌套目录/中文 文件.txt", "压缩目录/空目录/"}
check("ZIP 条目结构完整（含空目录/中文名）", set(names) == expect_names, str(names))
check("ZIP 文件内容逐字节一致", zf.read("压缩目录/hello.txt") == z1 and zf.read("压缩目录/嵌套目录/中文 文件.txt") == z2, "")
check("ZIP CRC 校验通过", zf.testzip() is None, "")

st, hdrs, data = req("GET", "/api/download?" + urllib.parse.urlencode({"path": WORK + "/子目录"}))
zf2 = _zip.ZipFile(_io.BytesIO(data)) if st == 200 else None
check("空文件夹也可打包下载", st == 200 and zf2 is not None and zf2.namelist() == ["子目录/"],
      f"status={st} names={zf2.namelist() if zf2 else None}")

# 未完成的上传分片（.lanfiles-tmp）不应进入压缩包
uidz = "e2e_zip_tmp"
req("POST", "/api/upload?" + urllib.parse.urlencode({"path": zt, "name": "partial.bin", "overwrite": "1", "uploadId": uidz, "offset": "0", "total": "100"}),
    body=b"x" * 40, headers={"Content-Length": "40"})
st, hdrs, data = req("GET", "/api/download?" + urllib.parse.urlencode({"path": zt}))
zf3 = _zip.ZipFile(_io.BytesIO(data))
check("压缩包跳过上传临时分片", all(".lanfiles-tmp" not in n and "partial" not in n for n in zf3.namelist()), str(zf3.namelist()))
api("POST", "upload", path=zt, name="partial.bin", uploadId=uidz, cancel="1")

st, hdrs, data = req("GET", "/api/download?zip=1&" + urllib.parse.urlencode({"path": zt}))
check("download?zip=1 文件夹同样打包", st == 200 and hdrs.get("content-type") == "application/zip", f"status={st}")

print("== 断点续传上传 ==")
# 先准备设备端“中途断线”所需的随机数据（在设备内部发起连接，绕开模拟器宿主 NAT 对半截连接的改写）
ADB = None
for cand in (
    os.path.join(os.environ.get("LOCALAPPDATA", ""), "Android", "Sdk", "platform-tools", "adb.exe"),
    os.path.join(os.environ.get("ANDROID_HOME", ""), "platform-tools", "adb.exe"),
    "adb",
):
    try:
        r = subprocess.run([cand, "version"], capture_output=True, timeout=5)
        if r.returncode == 0:
            ADB = cand
            break
    except Exception:
        pass
DEV_BODY = b""
if ADB and os.path.exists(os.path.join(os.environ.get("LOCALAPPDATA", ""), "Android", "Sdk", "platform-tools", "adb.exe")):
    subprocess.run([ADB, "shell", "head -c 204800 /dev/urandom > /data/local/tmp/e2e_body.bin"], capture_output=True)
    DEV_BODY = subprocess.run([ADB, "exec-out", "cat /data/local/tmp/e2e_body.bin"], capture_output=True).stdout

full = os.urandom(1024 * 1024) + DEV_BODY + os.urandom(600 * 1024) if len(DEV_BODY) == 204800 else os.urandom(3 * 1024 * 1024 + 777)
uid = "e2e_resume_1"
base_q = {"path": WORK, "name": "resume.bin", "overwrite": "1", "uploadId": uid, "total": str(len(full))}
st, js, _ = api("GET", "upload", path=WORK, uploadId=uid)
check("续传状态初始 offset=0", st == 200 and js.get("offset") == 0, f"status={st} {js}")
cut1 = 1024 * 1024
st, hdrs, data = req("POST", "/api/upload?" + urllib.parse.urlencode(dict(base_q, offset="0")),
                     body=full[:cut1], headers={"Content-Length": str(cut1)})
js = json.loads(data.decode("utf-8"))
check("分片1 返回未完成", st == 200 and js.get("done") is False and js.get("offset") == cut1, f"status={st} {js}")
st, js, _ = api("GET", "list", path=WORK)
lst = [i["name"] for i in js["items"]]
check("分片阶段不出现正式文件/临时目录", "resume.bin" not in lst and ".lanfiles-tmp" not in lst, str(lst))
st, js, _ = api("GET", "upload", path=WORK, uploadId=uid)
check("续传状态返回已收字节", st == 200 and js.get("offset") == cut1, f"status={st} {js}")
st, hdrs, data = req("POST", "/api/upload?" + urllib.parse.urlencode(dict(base_q, offset="123")),
                     body=full[123:cut1], headers={"Content-Length": str(cut1 - 123)})
js = json.loads(data.decode("utf-8"))
check("偏移不一致返回 409+offset", st == 409 and js.get("offset") == cut1, f"status={st} {js}")

if len(DEV_BODY) == 204800:
    info = api("GET", "info")[1]
    ip, dev_port = info["ip"], info["port"]
    head = ("POST /api/upload?%s HTTP/1.1\r\nHost: x\r\nContent-Length: %d\r\nConnection: close\r\n\r\n"
            % (urllib.parse.urlencode(dict(base_q, offset=str(cut1))), len(full) - cut1)).encode()
    import tempfile
    with tempfile.NamedTemporaryFile(delete=False, suffix=".bin") as tf:
        tf.write(head)
        head_path = tf.name
    subprocess.run([ADB, "push", head_path, "/data/local/tmp/e2e_head.bin"], capture_output=True)
    os.unlink(head_path)
    subprocess.run([ADB, "shell",
                    "cat /data/local/tmp/e2e_head.bin /data/local/tmp/e2e_body.bin | toybox nc %s %d > /data/local/tmp/e2e_resp.txt 2>&1" % (ip, dev_port)],
                   capture_output=True, text=True)
    time.sleep(0.6)
    st, js, _ = api("GET", "upload", path=WORK, uploadId=uid)
    expect = cut1 + 204800
    check("传输中断后已收字节被保留", st == 200 and js.get("offset") == expect, f"status={st} {js} expect={expect}")
    rest = full[expect:]
    st, hdrs, data = req("POST", "/api/upload?" + urllib.parse.urlencode(dict(base_q, offset=str(expect))),
                         body=rest, headers={"Content-Length": str(len(rest))})
    js = json.loads(data.decode("utf-8"))
    check("从断点续传完成", st == 200 and js.get("done") is True and js.get("size") == len(full), f"status={st} {js}")
    st, hdrs, data = req("GET", "/api/download?" + urllib.parse.urlencode({"path": WORK + "/resume.bin"}))
    check("续传文件内容逐字节一致", st == 200 and data == full, f"status={st} len={len(data)}")
    st, js, _ = api("GET", "list", path=WORK)
    lst = [i["name"] for i in js["items"]]
    check("完成后临时分片已清理", "resume.bin" in lst and ".lanfiles-tmp" not in lst, str(lst))
    subprocess.run([ADB, "shell", "rm -f /data/local/tmp/e2e_body.bin /data/local/tmp/e2e_head.bin /data/local/tmp/e2e_resp.txt"], capture_output=True)
else:
    print("  [SKIP] 未找到 adb，跳过“连接中断保留分片”测试")

uid2 = "e2e_resume_cancel"
req("POST", "/api/upload?" + urllib.parse.urlencode({"path": WORK, "name": "c.bin", "overwrite": "1", "uploadId": uid2, "offset": "0", "total": "100"}),
    body=b"x" * 50, headers={"Content-Length": "50"})
st, js, _ = api("POST", "upload", path=WORK, name="c.bin", uploadId=uid2, cancel="1")
st2, js2, _ = api("GET", "upload", path=WORK, uploadId=uid2)
check("cancel 清除未完成分片", st == 200 and st2 == 200 and js2.get("offset") == 0, f"{st} {js} {js2}")
st, js, _ = api("GET", "upload", path=WORK, uploadId="../evil")
check("非法 uploadId 被拒", st == 400, f"status={st} {js}")

# chunked 分两次续传
uid3 = "e2e_resume_chunked"
half = b"chunk-resume-data-" * 500
total3 = len(half) * 2
st, hdrs, data = req("POST", "/api/upload?" + urllib.parse.urlencode({"path": WORK, "name": "rc.bin", "overwrite": "1", "uploadId": uid3, "offset": "0", "total": str(total3)}),
                     body=("%x\r\n" % len(half)).encode() + half + b"\r\n0\r\n\r\n", headers={"Transfer-Encoding": "chunked"})
js = json.loads(data.decode("utf-8"))
check("chunked 第一段未完成", st == 200 and js.get("done") is False and js.get("offset") == len(half), f"status={st} {js}")
st, hdrs, data = req("POST", "/api/upload?" + urllib.parse.urlencode({"path": WORK, "name": "rc.bin", "overwrite": "1", "uploadId": uid3, "offset": str(len(half)), "total": str(total3)}),
                     body=("%x\r\n" % len(half)).encode() + half + b"\r\n0\r\n\r\n", headers={"Transfer-Encoding": "chunked"})
js = json.loads(data.decode("utf-8"))
check("chunked 第二段完成", st == 200 and js.get("done") is True and js.get("size") == total3, f"status={st} {js}")
st, hdrs, data = req("GET", "/api/download?" + urllib.parse.urlencode({"path": WORK + "/rc.bin"}))
check("chunked 续传内容一致", st == 200 and data == half + half, f"status={st} len={len(data)}")

print("== 重命名 ==")
st, js, _ = api("POST", "rename", path=WORK + "/chunked.bin", name="改名后.bin")
check("重命名", st == 200 and js.get("ok"), f"status={st} {js}")
st, js, _ = api("POST", "rename", path=WORK + "/改名后.bin", name="blob.bin")
check("重命名冲突 409", st == 409, f"status={st} {js}")
st, js, _ = api("POST", "rename", path=ROOT, name="xxx")
check("不能重命名根目录", st == 400, f"status={st} {js}")
st, js, _ = api("GET", "list", path=WORK)
names = {it["name"] for it in js["items"]}
check("重命名生效", "改名后.bin" in names and "chunked.bin" not in names, str(names))

print("== 复制 / 移动 ==")
st, js, _ = api("POST", "copy", src=WORK + "/测试 文件.txt", dstDir=WORK + "/子目录")
check("复制文件到子目录", st == 200 and js.get("name") == "测试 文件.txt", f"status={st} {js}")
st, js, _ = api("POST", "copy", src=WORK + "/测试 文件.txt", dstDir=WORK)
check("同目录复制自动改名", st == 200 and js.get("name") == "测试 文件 (1).txt", f"status={st} {js}")
st, js, _ = api("POST", "mkdir", path=WORK, name="子目录2")
check("新建子目录2", st == 200, f"status={st} {js}")
st, js, _ = api("POST", "move", src=WORK + "/子目录/测试 文件.txt", dstDir=WORK + "/子目录2")
check("移动文件", st == 200, f"status={st} {js}")
st, js, _ = api("GET", "list", path=WORK + "/子目录2")
check("移动后目标目录有文件", st == 200 and any(i["name"] == "测试 文件.txt" for i in js["items"]), f"status={st} {js}")
st, js, _ = api("GET", "list", path=WORK + "/子目录")
check("移动后源目录已空", st == 200 and len(js["items"]) == 0, f"status={st} {js}")
st, js, _ = api("POST", "move", src=WORK, dstDir=WORK + "/子目录")
check("不能移动到自身子目录", st == 400, f"status={st} {js}")
st, js, _ = api("POST", "copy", src=WORK + "/blob.bin", dstDir=WORK)
check("复制大文件自动改名", st == 200 and js.get("name") == "blob (1).bin", f"status={st} {js}")
st, js, _ = api("POST", "copy", src=WORK, dstDir=ROOT + "/子目录不存在")
check("目标不存在 400", st == 400, f"status={st} {js}")

print("== 删除 / 清理 ==")
st, js, _ = api("POST", "delete", path=WORK + "/blob (1).bin")
check("删除单个文件", st == 200, f"status={st} {js}")
st, js, _ = api("POST", "delete", path=ROOT)
check("不能删除根目录", st == 400, f"status={st} {js}")
st, js, _ = api("GET", "delete", path=WORK)
check("GET 调用写接口返回 405", st == 405, f"status={st}")
st, js, _ = api("POST", "delete", path=WORK)
check("递归删除整个测试目录", st == 200, f"status={st} {js}")
st, js, _ = api("GET", "list", path=WORK)
check("目录已删除(404)", st == 404, f"status={st}")

print(f"\n结果: {passed} 通过, {failed} 失败")
sys.exit(1 if failed else 0)