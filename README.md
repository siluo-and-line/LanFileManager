# 局域网文件管理（LanFileManager）

安卓端作为服务端的局域网文件管理器：手机/平板上一个前台服务监听局域网 HTTP，同一 Wi-Fi（或手机热点）下的电脑、手机用浏览器打开即可管理本机存储。

- 纯 Java + 原生 Android SDK，**零第三方依赖**（无 AndroidX / OkHttp / NanoHTTPD / JmDNS），APK 约 1 MB
- 包名：`com.siluo.lanfiles`，minSdk 26（Android 8.0），targetSdk 37 / compileSdk 37
- 版本：v1.4.2（深色极光玻璃界面，全宽自适应；**局域网多设备组网同页统一管理**、**跨设备复制 / 移动到指定文件夹**、组网互访免密、设备电量显示、访问密码保护、文件夹 ZIP 打包下载、断点续传、可自定义 mDNS + 自检、可选保活策略）
- 开源仓库：<https://github.com/siluo-and-line/LanFileManager>（公开，仅保留当前版本 v1.4.2）
- 最新 Release：<https://github.com/siluo-and-line/LanFileManager/releases/tag/v1.4.2>（APK：`LanFileManager-v1.4.2-debug.apk`，1,023,097 字节）
- 开源许可证：[MIT License](LICENSE)

### 下载安装

从 [最新 Release](https://github.com/siluo-and-line/LanFileManager/releases/latest) 下载 `LanFileManager-v1.4.2-debug.apk`：

```powershell
adb install -r LanFileManager-v1.4.2-debug.apk
```

APK SHA-256：`0dfafc314078b2de7fd78f00e307a3683c5b3b667f89d52517b35b066c13d8f9`。

## 界面预览

| 网页端 · 桌面浏览器 | 网页端 · 手机浏览器 |
|---|---|
| ![网页端桌面视图](screenshots/web-desktop.png) | ![网页端手机视图](screenshots/web-mobile.png) |

| 文件夹更多操作（含 ZIP 打包下载） | 多选批量操作 |
|---|---|
| ![文件夹操作面板](screenshots/web-actions.png) | ![多选模式](screenshots/web-select.png) |

| 顶栏设备电量（容量左侧） | 安卓端主界面 |
|---|---|
| ![顶栏电量显示](screenshots/web-header-battery.png) | ![安卓端主界面](screenshots/app-running.png) |

安卓端 mDNS 高级设置与「mDNS 自检」：

| 搜索文件（模糊匹配） | 安卓端检查更新 |
|---|---|
| ![搜索文件](screenshots/web-search.png) | ![检查更新](screenshots/app-update.png) |

![mDNS 自检](screenshots/app-mdns-selftest.png)

局域网多设备组网（自动发现、同页统一管理、跨设备复制 / 移动到指定文件夹）：

| 网页端 · 组网设备面板（进入） | 网页端 · 同页进入对方设备（不跳转） |
|---|---|
| ![网页端组网面板](screenshots/web-mesh.png) | ![网页端统一管理组网设备](screenshots/web-unified-peer.png) |

| 跨设备目标文件夹选择器（可选择其他设备） | 手机端目标选择器 |
|---|---|
| ![跨设备目标文件夹选择器](screenshots/web-copy-picker-target.png) | ![手机端跨设备选择器](screenshots/web-copy-picker-mobile.png) |

| 手机端 · 组网设备面板 | 手机端 · 同页进入对方设备 |
|---|---|
| ![手机端组网面板](screenshots/web-mesh-mobile.png) | ![手机端统一管理组网设备](screenshots/web-unified-peer-mobile.png) |

安卓端组网开关与在线设备状态：

![安卓端组网状态](screenshots/app-mesh.png)

## 功能

**安卓端**
- 一键启动 / 停止 HTTP 文件服务（默认端口 8080，可修改，改端口自动重启监听），前台服务 + 通知常驻，支持通知栏“停止服务”
- 只绑定到探测到的局域网 IPv4（优先 `wlan*`，其次热点 `ap*`/`swlan*`、`eth*`），排除蜂窝网卡 `rmnet*`/`ccmni*` 等
- 连接层二次校验：对端必须是私有地址 / 回环 / 链路本地地址，否则 403 —— **仅局域网可达**
- 网络变化（Wi-Fi ↔ 热点切换、断网）自动重启或等待，界面实时显示状态与访问地址，点击地址可复制
- 申请 `MANAGE_EXTERNAL_STORAGE`（所有文件访问权限）用于管理内部存储，Android 17+ 申请 `ACCESS_LOCAL_NETWORK`
- **局域网多设备组网**：在「局域网多设备组网」卡片勾选启用并保存（服务运行时生效）；本机通过 UDP 47831 周期广播并扫描同一 Wi-Fi / 热点下同样开启组网的设备，自动完成组网并在卡片中显示在线设备；支持自定义本机设备名称（复用 mDNS 实例名）
- **检查更新**：安卓端「检查更新（GitHub）」按钮请求 GitHub 最新 Release，与当前版本比较；有新版本时弹窗显示更新说明并可一键前往下载 APK，已是最新则直接提示

**自定义 mDNS（纯 Java 自研应答器，局域网免记 IP）**
- 启动服务后自动广播 DNS-SD 服务 `_http._tcp.local`，同一 Wi-Fi 下的电脑 / 手机 / Mac 可直接用 `http://<主机名>.local:<端口>` 访问（如 `http://lanfiles.local:8080`），或在支持 mDNS 浏览器的设备（Bonjour Browser、macOS「访达-网络」、iOS 等）里发现该服务
- 广播记录：`PTR _services._dns-sd._udp.local → _http._tcp.local`、`PTR _http._tcp.local → <实例名>._http._tcp.local`、`SRV → <主机名>.local:端口`、`TXT (path=/、app=LanFileManager、version=1.0.0 + 自定义)`、`A → 当前局域网 IPv4`
- 可自定义：开关 / 主机名（小写字母数字 `-`，≤24 字符，默认 `lanfiles`）/ 实例名（可中文，默认设备型号）/ 自定义 TXT（每行一条 `key=value`）
- 行为：启动连发 3 次主动通告、每 60s 刷新（TTL 120s）、停止时发送 TTL=0 goodbye；IP / 端口 / 配置变更时 2 秒内自动按新参数重启应答器；持有 `MulticastLock` 保证息屏/部分机型能收发组播
- 协议兼容：标准组播查询（含 QU 单播位）与 legacy unicast 查询（来源端口 ≠5353：回显查询 ID 与问题区、TTL ≤10s，`dig` 等工具可正常解析）
- **mDNS 自检**：界面按钮在本机向 `224.0.0.251:5353` 发真实 PTR 查询并等待应答；失败时界面顶部直接显示 `mDNS 启动失败：原因`
- **局域网内 `主机名.local` 打不开的常见原因**（全在手机之外，属网络环境限制而非 App 无效）：
  1. 路由器/光猫开启 **AP 隔离**、访客网络——设备之间互不可见，需连同一主 Wi-Fi 并关闭隔离；
  2. 路由器或随身 Wi-Fi 过滤 IGMP/组播（部分企业网、校园网、酒店 Wi-Fi 直接禁用 5353 组播）；
  3. 电脑防火墙拦截 UDP 5353（Windows 首次弹窗需允许“专用网络”）；
  4. 电脑系统不支持 mDNS 解析（Windows 10 1703+ / macOS / iOS / Android 均原生支持；老系统需装 Bonjour）；
  5. 手机开了 VPN/代理接管 DNS，或双 Wi-Fi 加速导致组播出口不对；
  6. AP 客户端数量多、无线省电导致丢包——重试或直接用 IP 地址访问即可。
  排查顺序：App 里点「mDNS 自检」→ 通过则问题在路由器/电脑侧；电脑 `ping 主机名.local` 看能否解析；用 `http://IP:端口` 始终可用。

**保活策略（界面“高级设置”可选，保存后约 2 秒生效）**

| 模式 | 行为 | 适用 |
|---|---|---|
| 标准（省电） | 前台服务 + `START_STICKY` + WifiLock，不持有 CPU WakeLock | 偶尔用、想最省电；息屏深度休眠时响应可能延迟 |
| 智能（默认） | 标准 + **仅当最近 60 秒有局域网请求**时持有 `PARTIAL_WAKE_LOCK`，空闲自动释放 | 日常使用，兼顾响应与省电 |
| 强力 | 常驻 `PARTIAL_WAKE_LOCK` + 忽略电池优化引导 + **每 5 分钟 AlarmManager 看门狗**（`setAndAllowWhileIdle`，进程被杀后自动拉起；系统批处理可能顺延几分钟）+ 开机自启 | 当家庭 NAS / 长期挂机用 |

- 另有独立开关“开机自动启动服务”（需系统中启动过一次）：监听 `BOOT_COMPLETED` / 应用更新后恢复服务；通知栏“停止服务”会同时取消看门狗与开机自启标记（`want_running=false`）
- “忽略电池优化”按钮会拉起系统授权页（`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`），授权后按钮变为“电池优化：已忽略 ✓”

**网页端（全新深色极光玻璃主题，适配手机/电脑）**
- 界面：极光渐变背景 + 毛玻璃顶栏，手机 / 平板 / 桌面 / 大屏均铺满全宽自适应，仅随屏幕调整留白与尺寸，卡片式文件列表；渐变 Logo、圆角图标底板、悬停高亮、开关式“显示隐藏文件”；弹窗 / 底部操作面板 / 在线预览同步换新
- 文件列表：文件夹优先、中文按名称排序；可按 名称 / 大小 / 时间 升降序；显示隐藏文件开关；顶部显示存储占用
- **搜索文件（实时模糊匹配）**：在搜索框输入即实时搜索（220ms 防抖，自动取消上一次未完成的请求），无需回车；递归搜索当前文件夹及子文件夹；支持子串与模糊（字符子序列）匹配，多关键词用空格分隔；清空搜索框或点「清除」恢复当前目录列表；结果按相关度排序并显示所在位置，支持预览、更多操作与多选批量操作
- 路径面包屑、返回上级、刷新
- 上传：多选文件、顺序上传带进度条，支持**拖拽文件到页面**上传（桌面浏览器）
- **断点续传**：上传中可「暂停 / 继续 / 取消」；断网、Wi-Fi 闪断会自动倒计时续传（最多自动重试 5 次，之后可手动点“重试”）；服务端按 uploadId 保存临时分片，进度以服务端实际收到的字节为准，刷新页面后再次选择同一文件也会从断点继续
- **顶栏设备电量**：显示在容量左边，电池图标 + 百分比；充满/充电中显示 ⚡ 并变绿，≤35% 黄色，≤15% 红色，每 60 秒随 `/api/info` 自动刷新
- 下载：普通下载 + Range 断点/拖动（浏览器下载管理器可暂停/继续）
- **文件夹压缩下载（ZIP）**：文件夹“更多操作”面板里点「🗜️ 下载压缩包 (.zip)」即可；服务端边遍历边压缩边发送（`Transfer-Encoding: chunked`，不落临时文件、不占额外存储，支持 >4GB 自动 ZIP64）；压缩包内顶层目录 = 文件夹名（存储根为“内部存储”），保留空目录与中文名（UTF-8），跳过上传临时分片 `.lanfiles-tmp`；可随时取消
- 在线预览：图片、视频、音频（流式 + Range），文本/代码/日志前 512KB 直接查看
- 新建文件夹、重命名、复制到…、移动到…（带文件夹选择器，同目录复制自动改名 `name (1).ext`）
- 多选模式：批量删除 / 移动 / 复制
- 删除（文件 / 文件夹递归删除，带确认）
- **局域网多设备组网（同页统一管理）**：开启组网后，文件工具栏出现「🌐 组网 · N 台 ▾」按钮，点击打开设备列表；点击其他设备直接在当前页面内进入该设备（不跳转 URL、不刷新页面、不请求对方 IP 页面、不需要再次输入对方密码），顶栏电量 / 容量、文件列表、上传、下载、预览、搜索、文件管理全部针对该设备生效；工具栏按钮显示当前设备名称，点击选择「本机」即可返回本机，同样不跳转
- **跨设备复制 / 移动到指定文件夹（v1.4.2）**：已移除旧版「发送到其他设备 / 发送到设备」；单文件、文件夹与多选批量统一使用「📋 复制到…」「📦 移动到…」。点击后打开目标文件夹选择器，顶部设备条可切换「当前设备 / 入口本机 / 其他组网设备」，进入目标设备文件夹树并选择任意文件夹。支持整个文件夹递归（含子目录与空目录）；复制重名自动改名 `name (1).ext`，移动目标同名返回 409 且不覆盖，移动全部成功后才删除源，失败自动清理目标本次创建的顶层项并保留源

## 目录结构

```
LanFileManager/
├─ app/src/main/
│  ├─ AndroidManifest.xml
│  ├─ java/com/siluo/lanfiles/
│  │  ├─ MainActivity.java        主界面：状态/地址/端口/权限/高级设置（mDNS、保活）
│  │  ├─ FileServerService.java   前台服务：调度、通知、mDNS 管理、WakeLock 策略
│  │  ├─ HttpFileServer.java      HTTP/1.1 服务端与全部 /api 接口
│  │  ├─ MdnsResponder.java       纯 Java mDNS/DNS-SD 应答器（无 Android 依赖）
│  │  ├─ MeshDiscovery.java       纯 Java 局域网多设备组网（UDP 47831 广播发现，无 Android 依赖）
│  │  ├─ KeepAliveReceiver.java   看门狗广播 + 开机自启 / 更新后恢复
│  │  └─ NetUtil.java             局域网 IPv4 探测（排除蜂窝）+ 接口匹配
│  ├─ res/                        布局、图标、字符串
│  └─ assets/www/                 网页：index.html / style.css / app.js / favicon.svg
├─ tools/e2e_test.py              接口端到端测试（68 项断言，含 9 项 ZIP 用例）
├─ tools/MdnsSelfTest.java        mDNS 应答器宿主 JVM 自测（23 项断言）
├─ tools/MeshSelfTest.java        组网协议与设备表宿主 JVM 自测（30 项断言）
├─ tools/mesh_peer_test.py        跨设备复制 / 移动集成测试（模拟第二台设备，27 项断言）
├─ tools/proxy_test.py            统一页面代理与组网免密测试（24 项断言）
├─ screenshots/                  界面示例图（网页端 / 安卓端 / 组网）
├─ build.ps1                      一键构建脚本
└─ 局域网文件管理-v1.4.2-debug.apk
```

## 访问密码保护（HTTP Basic）

- App 内「访问密码」卡片：勾选“启用访问密码保护”→ 输入密码（≥4 位）→ 点“保存并应用设置”立即生效（无需重启服务）；已设置时密码框留空表示不修改；取消勾选并保存即关闭密码。
- 密码仅以 **SHA-256 摘要**保存在本机 `SharedPreferences("lanfiles").password_hash`，不存明文、不联网。
- 校验方式：`Authorization: Basic base64(任意用户名:密码)`；失败返回 `401 Unauthorized` + `WWW-Authenticate: Basic realm="LanFileManager", charset="UTF-8"`（并延迟 250ms 增加猜测成本）。
- 浏览器端：打开任意页面自动弹出登录框，**用户名任意填**、密码填设置的密码，之后浏览器会自动携带凭据；网页、静态资源、`/api/*`、上传（含分片续传）、下载、ZIP 压缩包、在线预览全部受保护。
- 适用于公共/宿舍 Wi-Fi 下防止同网段其他人直接翻看文件；不要用弱密码。

## 局域网多设备组网（v1.4.2 统一页面 + 跨设备复制/移动版）

- **开启方式**：安卓端「局域网多设备组网」卡片勾选「启用局域网多设备组网模式」→ 点「保存并应用设置」，约 2 秒内生效；需先在服务运行状态（服务未启动时先启动服务）。所有设置相同开关的设备在同一局域网 / 热点内自动组网，无需输入 IP 或配对。
- **协议**：`MeshDiscovery` 纯 Java 实现，在 UDP `47831` 端口周期（2.5s）广播纯文本包 `LANFILES_MESH_V1|id|name|httpPort|version|bye`；收到广播后记录来源 IP、HTTP 端口、名称、版本、最后出现时间；新设备首次出现时立即单播回应一次加快组网；停止组网 / 停止服务时广播两次 `bye=1`（goodbye）；超过 9 秒未收到广播视为离线。持有 `MulticastLock`（与 mDNS 共享）提升息屏 / 部分机型收发广播的稳定性。
- **设备身份**：首次开启时生成 UUID 并保存为 `SharedPreferences("lanfiles").mesh_device_id`；广播名称复用 mDNS 实例名（默认设备型号，可在高级设置中修改为中文，如 `MyCloud`）。
- **客户端同页统一管理**：连接任意一台组网设备打开网页 → 工具栏出现「🌐 组网 · N 台 ▾」→ 点击弹出当前设备与在线设备列表（显示名称、IP:端口、版本）→ 点击目标设备调用 `enterDevice(peerId)` 在当前页面内切换数据源；所有接口经入口设备 `/api/peer/<id>/<rest>` 同源流式代理到目标设备，无跳转、无刷新、无需再次登录。顶栏设备名称 / 电量 / 容量、面包屑、列表、上传、下载、预览、搜索、文件管理全部针对目标设备。工具栏随后显示目标设备名（如「🖥️ 测试设备-PC ▾」），点击选择「本机」可返回本机，同样不跳转。每 4 秒自动刷新设备列表，当前设备离线时自动回本机。上传任务会记录发起设备 `job.deviceId`，切换设备不会影响正在上传的目标。
- **同源反向代理**：`GET/POST /api/peer/<设备ID>/<接口>` 按 ID 查找在线设备 `ip:port`，用原始 Socket 流式转发到对方 `/api/<接口>`，自动附加 `X-LanFiles-Mesh-From: <入口设备自身ID>`；保留 Range、If-Range、Accept、Content-Type、Content-Length、Transfer-Encoding 等请求头，不转发浏览器 `Authorization`；原样回传响应行、响应头和响应体（含附件名、206、chunked ZIP、大文件上传 / 断点续传）。
- **跨设备复制 / 移动到指定文件夹（v1.4.2）**：
  - 旧版「📡 发送到其他设备」/ 多选「发送到设备」与 `/api/group/send` 已移除；不再默认投递到对方 `Download`。
  - 单文件 / 文件夹「更多操作」与多选栏的「📋 复制到…」「📦 移动到…」打开统一的目标文件夹选择器；顶部设备条显示当前设备、入口本机（当浏览对方设备时）以及其他组网设备；点击设备后经同源代理加载其目录树，选择任意文件夹并确认。
  - 源设备（当前浏览设备）调用 `POST /api/copy?src=&dstDir=&dstPeer=<目标设备ID>` 或 `POST /api/move?...`；`dstPeer` 省略时为当前设备本地复制 / 移动；跨设备时服务端递归推送，不经过浏览器中转。
  - 推送协议：先向目标 `/api/group/receive?dir=<目标文件夹>&name=<名称>&kind=dir|file&mode=copy|move&from=&fromName=` 创建顶层目录 / 上传顶层文件，随后递归创建子目录并逐个固定长度流式上传文件；子目录路径使用目标返回的实际路径。
  - 冲突：复制重名自动改名 `name (1).ext`（文件夹 `name (1)`）；移动重名返回 409 `目标位置已存在同名项目`，目标不被覆盖、源保留。移动只有全部成功才删除源；失败自动调用目标 `/api/delete` 清理本次顶层项。
- **接口**：
  - `GET /api/peers`：`{enabled, self:{id,name,ip,port,url}, peers:[{id,name,ip,port,url,version,lastSeen,ageMs}], count}`
  - `ANY /api/peer/<设备ID>/<rest>`：同页统一管理的流式反向代理（支持 JSON / 列表 / 搜索 / 上传 / 下载 / Range / ZIP / 预览 / 文件管理等全部接口；需入口设备登录或组网内部免密）
  - `POST /api/copy?src=&dstDir=[&dstPeer=]`、`POST /api/move?src=&dstDir=[&dstPeer=]`：本地或跨设备复制 / 移动（文件与文件夹递归；`dstDir` 为目标设备上的目标文件夹；`dstPeer` 为组网目标设备 ID，省略为当前设备本地）
  - `POST /api/group/receive?dir=&name=&kind=file|dir&mode=copy|move&from=&fromName=`：接收组网设备跨设备复制 / 移动的数据（目标目录限制在存储根内；`copy` 重名改名，`move` 重名 409；在线组网设备来源免密）
- **与访问密码的关系（v1.4.1 组网免密）**：
  - 浏览器直连入口设备仍需访问密码：页面、静态资源、`/api/peers`、`/api/peer/*`、上传、下载等无凭据返回 401；在入口设备登录一次后即可通过同源代理统一操作组网内所有设备，不再输入对方密码；
  - 组网设备之间的代理 / 投递请求由入口设备自动带 `X-LanFiles-Mesh-From`；目标设备校验「组网已开启 + 请求来源 IP 等于该在线设备 IP + 标识 ID 在当前在线设备表」后对全部 `/api/*` 免密放行；本机回环投递 `/api/group/receive` 免密；
  - 未加入组网的局域网来源、未知或伪造标识头仍需密码（401/403）；未开启组网时组网接口返回 403。组网内设备自动互信，适用于可信局域网。
- **网络限制**：依赖局域网广播；路由器 AP 隔离、访客网络或组播 / 广播过滤会导致无法互相发现（与 mDNS 相同）。组网广播不跨路由器 / 公网。

## 构建

环境（与「光影谐振」工程相同，已验证可用）：
- Android Studio 2026.2.3.6 自带 JBR 25：`C:\needmoveapp\AndroidStudio\jbr`
- SDK platform `android-37.0`、build-tools `36.0.0`
- AGP 9.1.1 + Gradle 9.3.1（wrapper 分发组件与依赖已缓存在项目 `.gradle-user-home`）

```powershell
cd LanFileManager
.\build.ps1
# 等价于：
# $env:JAVA_HOME='C:\needmoveapp\AndroidStudio\jbr'
# $env:ANDROID_HOME="$env:LOCALAPPDATA\Android\Sdk"
# $env:GRADLE_USER_HOME="$PWD\.gradle-user-home"
# .\gradlew.bat :app:assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`（debug 签名，个人侧载用）。当前版本 v1.4.2（versionCode 12）。

安装：

```powershell
adb install -r 局域网文件管理-v1.4.2-debug.apk
```

## 使用

1. 手机和电脑连接同一个 Wi-Fi（或电脑/其他设备连接手机热点）。
2. 打开 App → 点“授予所有文件访问权限”→ 在系统设置里打开“允许访问所有文件”→ 返回。
3. Android 13+ 会弹通知权限、Android 17+ 会弹“本地网络”权限，允许即可。
4. 点击“启动服务”，界面显示如 `http://192.168.1.23:8080`；若开启 mDNS，下方还会显示 `mDNS：http://lanfiles.local:8080`。
5. 在电脑浏览器打开上述任一地址（`主机名.local` 需电脑支持 mDNS：Windows 10+、macOS、iOS、Android 均支持；部分老路由器/AP 隔离会拦截组播，此时用 IP 地址即可）。
6. 需要自定义主机名、实例名、TXT 或切换保活策略：在“高级设置”里修改后点“保存并应用设置”，约 2 秒内生效（运行中无需重启服务）。

> 端口被占用时界面会提示换端口；修改端口后服务会自动按新端口重启（mDNS 随之更新）。
> 仅局域网设备可访问，无公网暴露；如路由器开启 AP 隔离，设备间互相不可见，需关闭 AP 隔离。

## HTTP 接口（网页端使用的同一套 API）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/`、`/static/*` | 内置网页与静态资源 |
| GET | `/api/info` | 设备名、IP、端口、存储根、容量、设备电量 `battery:{level,charging}` |
| GET | `/api/list?path=` | 列目录（`path` 省略=内部存储根） |
| GET | `/api/download?path=` | 文件：下载（`attachment`，支持 `Range`）；文件夹：流式打包 ZIP 下载（`application/zip`，chunked；`zip=1` 参数同样生效） |
| GET | `/api/view?path=` | 内联预览（`inline`，支持 `Range`） |
| GET | `/api/text?path=&max=` | 读取文本内容（默认 512KB，二进制返回 415） |
| GET | `/api/upload?path=&uploadId=` | 查询续传进度，返回服务端已收字节数 `offset` |
| POST | `/api/upload?path=&name=&overwrite=1&uploadId=&offset=&total=` | 断点续传上传：请求体从 `offset` 起追加上传；未收满返回 `done:false` 与最新 `offset`，收满后原子落盘；`cancel=1` 清除未完成分片；偏移不符返回 409 + 实际 `offset` |
| POST | `/api/mkdir?path=&name=` | 新建文件夹 |
| POST | `/api/rename?path=&name=` | 重命名 |
| POST | `/api/delete?path=` | 删除（文件夹递归） |
| POST | `/api/move?src=&dstDir=[&dstPeer=]` | 移动：省略 `dstPeer` 本地移动（跨卷复制后删源，重名 409）；指定组网设备 ID 时递归移动文件 / 文件夹到对方指定文件夹，成功后删除源 |
| POST | `/api/copy?src=&dstDir=[&dstPeer=]` | 复制：省略 `dstPeer` 本地复制（同名自动改名）；指定组网设备 ID 时递归复制文件 / 文件夹到对方指定文件夹，重名自动改名 |
| GET | `/api/peers` | 组网开关状态、本机信息与当前在线组网设备列表（每 4 秒刷新；始终访问入口本机） |
| ANY | `/api/peer/<id>/<rest>` | 同页统一管理反向代理：把请求流式转发到在线组网设备 `/api/<rest>`，自动附加 `X-LanFiles-Mesh-From`；支持 JSON / 列表 / 搜索 / 下载 / Range / chunked ZIP / 上传 / 预览 / 文件管理；需入口登录或组网内部免密 |
| POST | `/api/group/receive?dir=&name=&kind=file\|dir&mode=copy\|move&from=&fromName=` | 接收组网设备跨设备复制 / 移动的文件或文件夹（`dir` 为目标文件夹路径，限制在存储根内；`copy` 重名自动改名，`move` 重名 409；在线组网设备来源免密；未传 `dir` 兼容存入 Download） |

所有路径都会规范化并限制在存储根目录（内部存储 + 可移动存储卷）内，越界返回 403。

访问密码开启后：浏览器/未组网来源访问以上全部路径需 HTTP Basic；组网内在线设备来源匹配 IP 且携带正确 `X-LanFiles-Mesh-From` 标识头（入口代理自动注入）时免密；本机回环投递 `/api/group/receive` 免密。

## 测试

- 组网协议自测（`tools/MeshSelfTest.java`，宿主 JVM）：**30 项断言全部通过**（广播包编解码、中文 / 空格 / 竖线名称往返、非法包拒绝、设备表发现、IP / 端口 / 版本记录、忽略自身广播、同名更新不新增、按名称排序、goodbye 移除、非法包忽略）。
- 跨设备复制 / 移动集成测试（`tools/mesh_peer_test.py`，Android 17 模拟器 + 模拟第二台设备 via UDP 广播 + HTTP 接收服务）：**27 项断言全部通过**（自动发现；复制单文件到指定文件夹且内容逐字节一致、未落到 Download；复制同名自动改名；复制整个文件夹递归子目录 / 空目录 / 二进制；移动单文件与文件夹后删除源；移动目标同名 409、目标不被覆盖、源保留；目标离线 404；goodbye 移除）。
- 代理与组网免密测试（`tools/proxy_test.py`，Android 17 模拟器 + 模拟第二台设备 UDP 广播 + HTTP 服务）：**24 项断言全部通过**（JSON / 列表 / 下载 / 附件头 / Range 206 / chunked 流式 ZIP 下载 / 上传 / 查询参数完整转发 / 内部标识头自动附带 / 未知设备与离线返回 404；开启密码后无凭据 401、已组网来源携带标识头免密 200、未知来源伪造标识头仍 401、入口登录后代理访问对方无需再次密码）。
- 跨设备复制 / 移动 UI（Playwright + Edge 无头）：确认已移除「发送到其他设备 / 发送到设备」；目标选择器设备条可切换当前设备 / 入口本机 / 组网设备；单文件复制到对方所选文件夹、单文件移动到对方所选文件夹后源消失、多选 2 项批量复制成功；从对方设备复制时目标可选入口本机；390px 手机端无横向溢出。
- 统一页面网页端（Playwright + Edge 无头，开启访问密码）：工具栏「🌐 组网 · 2 台 ▾」；设备面板显示说明；点击模拟设备后 URL 完全不变且未直接请求对方 IP 页面；顶栏名称 / 电量 / 容量 / 面包屑 / 文件列表切为对方设备；下载走 `/api/peer/<id>/download`；上传走 `/api/peer/<id>/upload` 且对方收到完整内容；返回本机不跳转；390px 手机宽度无横向溢出。
- 访问密码 + 组网：开启密码后无凭据访问入口 `/api/info`、`/api/peers`、`/api/peer/...` 均 401；目标设备对在线组网来源 + 标识头免密；错误密码 401；正确密码访问 `info / peers / download` 均 200；测试后已关闭密码并清理。
- 接口端到端：在 Android 17（API 37）模拟器上，**68 项断言全部通过**（9 项文件夹 ZIP：200/chunked/中文附件名/魔数结束标记/层级与空目录/UTF-8 中文名逐字节一致/CRC/空文件夹/跳过上传临时分片/`zip=1`；14 项断点续传；电量字段 `battery.level/charging` 与顶栏电量元素位置校验；其余为列表/预览/重命名/复制/移动/删除/越界防护）：
  `python tools/e2e_test.py <device_ip> <port>`（模拟器可用 emulator 控制台 `redir add tcp:18080:8080` 转发）
- mDNS 应答器自测（宿主 JVM，真实组播回环，**23 项全部通过**：PTR/SRV/TXT/A 记录内容、中文实例名、legacy 单播回显 ID/问题区与 TTL=10、无关名字不回应、QR=1 忽略、probe() 探测、stop 后静默、配置比较）：
  ```powershell
  $jbr = 'C:\needmoveapp\AndroidStudio\jbr\bin'
  & "$jbr\javac.exe" -encoding UTF-8 -d out app\src\main\java\com\siluo\lanfiles\MdnsResponder.java tools\MdnsSelfTest.java
  & "$jbr\java.exe" -cp out com.siluo.lanfiles.MdnsSelfTest
  ```
- 安卓端实测（Android 17 模拟器）：
  - 启动后 logcat：`mDNS started: sdk_gphone64_x86_64._http._tcp.local -> lanfiles.local 10.0.2.15:8080`；界面显示 `mDNS：http://lanfiles.local:8080`；
  - 在“高级设置”改为 `sluo-nas` / `MyCloud` 并保存，2 秒内日志出现 `mDNS started: MyCloud._http._tcp.local -> sluo-nas.local`，界面地址同步更新；
  - 智能模式：无请求时不持有 `LanFiles:server`；发一次请求后立刻 ACQ，空闲约 60 秒后自动 REL；
  - 强力模式：立即常驻 ACQ；`dumpsys alarm` 出现 `*walarm*:com.siluo.lanfiles.action.WATCHDOG`（RTC_WAKEUP，允许 Doze 触发），实际触发后自动重排下一次（约 +5 分钟，系统批处理窗口内可能顺延几分钟）；
  - “忽略电池优化”：点击后弹出系统“允许在后台始终运行”授权页，允许后 `dumpsys deviceidle whitelist` 出现 `user,com.siluo.lanfiles`，按钮变为“电池优化：已忽略 ✓”；
  - 「mDNS 自检」：模拟器内点击后显示“✓ 自检通过：本机应答器与组播收发正常”；
  - 设备电量：`cmd battery set level 73; cmd battery set status 2` → `/api/info` 返回 `{"level":73,"charging":true}`，无头浏览器渲染顶栏显示「电池图标 ⚡ 73%」在「已用 1.0 GB / 9.7 GB」左侧；`level 12 / status 3` → `{"level":12,"charging":false}`（对应黄色/红色样式）；
  - 访问密码：App 内勾选启用并保存 `abc12345` → 存储 `password_hash=14f8f4bb…`（SHA-256 一致）；无凭据访问 `/`、`/static/app.js`、`/api/mkdir`、`/api/upload`、`/api/download`（ZIP）均 401 且带 `WWW-Authenticate`，错误密码 401，正确密码（`-u x:abc12345`）上述全部 200/成功（含上传内容、ZIP 魔数、删除清理）；取消勾选保存后 `password_hash` 移除且 `/api/info` 恢复 200；随后完整 e2e 68/68 通过。
- 网页端：在模拟器内 Chrome 实测：列表/目录/面包屑/操作面板/新建文件夹；12MB 文件上传后 SHA256 一致；300MB 文件上传到 244MB 时点「暂停」→「继续」显示“续传中 86%”→ 完成，最终文件 SHA256 与源文件一致。
- 说明：e2e 的“传输中断保留分片”用例是在**设备内部**用 `toybox nc` 发半截请求完成的——模拟器宿主的用户态 NAT（slirp）在宿主侧半截连接时会改写中间的字节，属于模拟器网络栈问题，真机/Wi-Fi 不存在该现象；模拟器宿主无法直接收到客体组播，因此 mDNS 协议正确性由宿主 JVM 自测覆盖，设备端验证应答器启动/重启/日志/界面地址。

### 断点续传测试要点

- 分片暂存在目标目录 `.lanfiles-tmp/<uploadId>.part`，该目录与 `.lanfiles-upload-*.part` 不会出现在文件列表里；上传完成后临时目录自动清理。
- `uploadId` 由网页端按「文件名 + 大小 + 修改时间」生成，同一文件重复选择会复用同一分片实现跨会话续传。

## 开源与许可

- 仓库：<https://github.com/siluo-and-line/LanFileManager>（公开，仅保留 v1.4.2 当前版本）。
- 许可证：MIT License，详见 [LICENSE](LICENSE)。
- 欢迎提交 Issue / PR；涉及局域网多设备组网改动时，请同时运行 `tools/mesh_peer_test.py`、`tools/proxy_test.py` 与 `tools/e2e_test.py` 回归。