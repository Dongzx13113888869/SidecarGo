# SidecarGo

Android 上的 HTTP 代理「侧车」：内置 [usque](https://github.com/Diniboy1123/usque)（Cloudflare WARP 的 MASQUE 隧道），
按域名分流，前台服务常驻 + 看门狗自愈。不需要 root。

An Android HTTP-proxy sidecar with a built-in usque (Cloudflare WARP MASQUE) tunnel,
domain-based split routing and self-healing supervision. No root required.

---

## 功能

- **本地 HTTP 代理**：监听 `127.0.0.1:31181`（备用 `31183`），支持普通请求和 `CONNECT`。
- **按域名分流**：命中隧道名单（Google / GitHub / YouTube / X / OpenAI / Telegram …）的流量走 WARP 隧道，
  其余直连；隧道失败时自动回退直连。
- **内置 usque 隧道**：WARP MASQUE over QUIC，本地端口 `31190`，无需单独的 xnet/dev-sidecar。
- **自愈守护**：
  - usque 进程退出自动重启；
  - accept 线程死掉自动重建；
  - 每 15 秒做一次真实隧道探测，连续失败自动重启隧道；
  - 端口绑定失败每 10 秒重试。
- **傻瓜模式**：
  - 开机自启（`BootReceiver`）；
  - 前台服务 + 部分唤醒锁，减少被国产 ROM 冻结的概率；
  - 拿到 `WRITE_SECURE_SETTINGS` 时自动接管系统代理（启动时设上、停止时清掉，杜绝「残留代理拖死所有 APP」）。

## 架构

```
APP ──系统代理──▶ ProxyService :31181 / :31183
                     │
                     ├─ 域名在隧道名单 ──▶ usque :31190 ──▶ WARP (MASQUE/QUIC)
                     │                        └─ 失败回退直连
                     └─ 其他域名 ─────────────▶ 直连
```

- `ProxyService.kt`：代理、分流、回退链、usque 守护、隧道健康探测。
- `MainActivity.kt`：状态页（服务 / 端口 / usque 重启次数 / 隧道状态 / 最近错误）+ 连通性测试。
- `BootReceiver.kt`：开机拉起前台服务。

## 构建

要求：JDK 17、Android SDK（`compileSdk 34`、build-tools 34）、Gradle 8.7（仓库自带 wrapper）。

```bash
# local.properties 里写 sdk.dir；或设置 ANDROID_HOME
echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties
./gradlew assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

## 运行前准备（仓库不含）

### 1. usque 可执行文件

从 [Diniboy1123/usque](https://github.com/Diniboy1123/usque) 源码为 Android arm64 构建：

```bash
git clone https://github.com/Diniboy1123/usque
cd usque
GOOS=android GOARCH=arm64 go build -ldflags "-s -w" -o usque-android .
```

放到下面任一位置（推荐第一种，Android SELinux 允许从 `nativeLibraryDir` 执行）：

- `app/src/main/jniLibs/arm64-v8a/libusque.so`
- `app/src/main/assets/usque-bin`

### 2. WARP 配置

用你自己的 usque 注册/登录生成配置（见 usque 文档），存成：

- `app/src/main/assets/usque-config.json`

字段结构见 `app/src/main/assets/usque-config.example.json`。
**注意：这个文件里是你的 WARP 私钥和访问令牌，不要提交到仓库。**

### 3. 可选：系统代理托管

```bash
adb shell pm grant io.dong.sidecargp android.permission.WRITE_SECURE_SETTINGS
```

授权后 APP 会自动设置/清理系统全局 HTTP 代理。

### 4. 国产 ROM 保活

华为等机型还需在「手机管家 → 应用启动管理」里设为「手动管理」并允许自启动 / 关联启动 / 后台活动，
否则系统冻结进程会导致所有走代理的 APP 卡死。

## 许可

MIT。内置/依赖的 [usque](https://github.com/Diniboy1123/usque) 为 MIT，版权归 Diniboy1123 所有。
