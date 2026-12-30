package io.dong.sidecargp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * 原生代理侧车：内置 usque(WARP MASQUE) 隧道 + 分流 HTTP 代理。
 * 取代此前 Termux 里的 dev-sidecar + xnet 组合：
 *  - 代理入口端口 31181 / 31183（与旧 router / sidecar 同端口，客户端配置免改）
 *  - 命中隧道域名名单的连接转发给 usque(http-proxy 127.0.0.1:31190)
 *  - 其余直连
 *  - usque 子进程守护：退出即重启；开机自启（BootReceiver）；前台服务保活
 */
class ProxyService : Service() {

    companion object {
        const val PROXY_PORT = 31181
        const val PROXY_PORT_ALT = 31183
        const val USQUE_PORT = 31190
        // 双向 pipe 空闲多久回收连接：死连接不占线程/fd，防堆积导致 accept 半死
        const val IDLE_REAP_MS = 180_000
        // 31181 被别的程序（例如 Termux 里的旧 xnet）占用时，改在这个端口接系统代理
        const val FALLBACK_PORT = 31184

        @Volatile var serviceRunning = false
        @Volatile var usqueRunning = false
        @Volatile var usqueRestarts = 0
        @Volatile var tunnelProbe = "未探测"
        @Volatile var lastError = ""
        @Volatile var effectivePort = PROXY_PORT      // 实际在监听、写进系统代理的端口
        @Volatile var consecutiveUnhealthy = 0        // 隧道连续异常探测次数（不随退避重置）
        @Volatile var proxyFails = 0                  // 代理监听口连续无响应次数（accept 半死检测）

        // 需要走 WARP 隧道的域名后缀
        val TUNNEL_SUFFIXES = listOf(
            "google.com", "googleapis.com", "googleusercontent.com", "gstatic.com",
            "github.com", "githubusercontent.com", "githubassets.com", "ghcr.io",
            "youtube.com", "ytimg.com", "googlevideo.com", "ggpht.com", "youtu.be",
            "youtube-nocookie.com", "yt3.googleusercontent.com",
            "twitter.com", "x.com", "twimg.com", "t.co",
            "openai.com", "chatgpt.com", "oaistatic.com", "oaiusercontent.com",
            "telegram.org", "t.me",
            "wikipedia.org", "wikimedia.org",
            "facebook.com", "instagram.com", "fbcdn.net",
            "notion.so", "docker.io", "docker.com"
        )

        fun isTunnelHost(host: String): Boolean {
            val h = host.lowercase()
            return TUNNEL_SUFFIXES.any { h == it || h.endsWith(".$it") }
        }
    }

    private var usqueProc: Process? = null
    private val servers = mutableListOf<ServerSocket>()
    private val serveThreads = java.util.concurrent.ConcurrentHashMap<Int, Thread>()
    private val threads = mutableListOf<Thread>()
    @Volatile private var stopFlag = false
    @Volatile private var tunnelFails = 0
    @Volatile private var lastUsqueRestart = 0L
    @Volatile private var lastWifiSsid: String? = null   // 上次处理过的 SSID，同 SSID 重复广播不重建隧道
    @Volatile private var lastTrafficOk = 0L          // 最近一次隧道里流过真实数据的时间（探测毛刺免误杀）
    private var restartBackoff = 0          // 隧道连败重启的指数退避档位（仅探测线程访问）
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var overlayView: android.view.View? = null
    @Volatile private var listeningPort = 0          // 实际接管系统代理的端口
    @Volatile private var fallbackStarted = false
    private val liveSockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
    @Volatile private var lastNetwork: android.net.Network? = null
    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null
    private var wifiReceiver: android.content.BroadcastReceiver? = null

    private lateinit var binPath: String
    private lateinit var cfgPath: String

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        serviceRunning = true
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel("proxy", "代理侧车", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, "proxy")
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }.setContentTitle("SidecarGo 代理运行中")
            .setContentText("端口 $PROXY_PORT / $PROXY_PORT_ALT")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .build()
        startForeground(1, notif)

        // 前台服务 + 部分唤醒锁：防止华为 freezer 在后台把进程冻结（冻结时套接字会被 abort）
        try {
            val pm = getSystemService(android.os.PowerManager::class.java)
            wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "sidecargp:proxy").apply {
                setReferenceCounted(false)
                acquire(60 * 60 * 1000L)
            }
        } catch (e: Exception) {
            lastError = "唤醒锁失败: ${e.message}"
        }

        binPath = extractBin()
        cfgPath = extractCfg()

        // 系统代理等端口真正监听后再设置，避免指向还没绑定或被别人占用的端口
        // 关机/重启前清掉系统代理，避免重启后服务没起来、代理却还挂着把全手机拖死
        try {
            registerReceiver(object : android.content.BroadcastReceiver() {
                override fun onReceive(c: android.content.Context?, i: Intent?) {
                    syncSystemProxy(false)
                }
            }, android.content.IntentFilter(Intent.ACTION_SHUTDOWN))
        } catch (_: Exception) {}

        showKeepAliveOverlay()
        registerNetworkWatch()
        killStaleUsque()
        startUsque()
        scheduleBootJob()
        try { startForegroundService(android.content.Intent(this, WatchdogService::class.java)) } catch (_: Exception) {}
        thread(name = "usque-watch", isDaemon = true) { supervise() }
        for (p in intArrayOf(PROXY_PORT, PROXY_PORT_ALT)) {
            serveThreads[p] = thread(name = "proxy-$p", isDaemon = true) { serve(p) }
        }
        thread(name = "tunnel-probe", isDaemon = true) { probeLoop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        stopFlag = true
        try { usqueProc?.destroy() } catch (_: Exception) {}
        for (s in servers) try { s.close() } catch (_: Exception) {}
        try { wakeLock?.release() } catch (_: Exception) {}
        hideKeepAliveOverlay()
        try { networkCallback?.let { getSystemService(android.net.ConnectivityManager::class.java).unregisterNetworkCallback(it) } } catch (_: Exception) {}
        try { wifiReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        // 服务真退出时清掉系统代理，否则残留代理会把所有 APP 拖死
        syncSystemProxy(false)
        super.onDestroy()
        serviceRunning = false
        usqueRunning = false
    }

    private fun scheduleBootJob() {
        try {
            val jm = getSystemService(android.app.job.JobScheduler::class.java) ?: return
            if (jm.getPendingJob(1001) != null) return
            val ji = android.app.job.JobInfo.Builder(
                1001, android.content.ComponentName(this, BootJob::class.java)
            )
                .setPersisted(true)          // 重启后由系统重新排程并拉起
                .setMinimumLatency(45_000)
                .setOverrideDeadline(120_000)
                .build()
            jm.schedule(ji)
        } catch (_: Throwable) {
        }
    }

    /** 服务活着才让系统代理生效；服务停了/关机就清掉（需要 WRITE_SECURE_SETTINGS）。 */
    private fun syncSystemProxy(enable: Boolean) {
        try {
            if (checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) return
            val cr = contentResolver
            if (enable) {
                android.provider.Settings.Global.putString(cr, "global_http_proxy_host", "127.0.0.1")
                val p = if (listeningPort != 0) listeningPort else PROXY_PORT
                android.provider.Settings.Global.putString(cr, "global_http_proxy_port", p.toString())
                android.provider.Settings.Global.putString(cr, "http_proxy", "127.0.0.1:$p")
            } else {
                android.provider.Settings.Global.putString(cr, "http_proxy", ":0")
                android.provider.Settings.Global.putString(cr, "global_http_proxy_host", null)
                android.provider.Settings.Global.putString(cr, "global_http_proxy_port", null)
                android.provider.Settings.Global.putString(cr, "global_http_proxy_exclusion_list", null)
            }
        } catch (_: Exception) {
        }
    }

    /** 只有真正在监听的端口才写进系统代理；31181 优先，被占用时用备用端口。 */
    @Synchronized
    private fun onListening(port: Int) {
        if (port == USQUE_PORT) return
        val prefer = servers.any { try { it.localPort == PROXY_PORT && !it.isClosed } catch (_: Exception) { false } }
        val target = when {
            prefer -> PROXY_PORT
            port == FALLBACK_PORT -> FALLBACK_PORT
            port == PROXY_PORT_ALT && listeningPort == 0 -> PROXY_PORT_ALT
            else -> listeningPort
        }
        if (target != 0 && target != listeningPort) {
            listeningPort = target
            effectivePort = target
            dbg("system proxy -> 127.0.0.1:$target")
        }
        if (listeningPort != 0) syncSystemProxy(true)
    }

    @Synchronized
    private fun restartUsque(reason: String) {
        val old = usqueProc
        usqueProc = null
        stopUsque(old)
        // 进程被杀后子进程可能变成孤儿，继续占着 31190
        killStaleUsque()
        dbg("restart usque ($reason)")
        startUsque()
    }

    private fun stopUsque(proc: Process?) {
        if (proc == null) return
        try { proc.destroy() } catch (_: Exception) {}
        try {
            if (!proc.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                proc.destroyForcibly()
                proc.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        } catch (_: Exception) {}
    }

    /** 清掉不属于当前子进程、但仍监听 31190 的 usque，避免重启后 bind 失败。 */
    private fun killStaleUsque() {
        val procDir = File("/proc")
        val entries = procDir.listFiles() ?: return
        for (dir in entries) {
            val pid = dir.name.toIntOrNull() ?: continue
            if (pid == android.os.Process.myPid()) continue
            val cmd = try { File(dir, "cmdline").readText().replace('\u0000', ' ') } catch (_: Exception) { continue }
            if (!cmd.contains("libusque.so") && !cmd.contains("usque")) continue
            if (!cmd.contains(USQUE_PORT.toString())) continue
            try {
                android.os.Process.killProcess(pid)
                dbg("killed stale usque pid=$pid")
            } catch (_: Exception) {}
        }
        // 等端口释放
        repeat(10) {
            try {
                java.net.ServerSocket().use { ss ->
                    ss.reuseAddress = true
                    ss.bind(InetSocketAddress("127.0.0.1", USQUE_PORT))
                }
                return
            } catch (_: Exception) {
                try { Thread.sleep(200) } catch (_: Exception) {}
            }
        }
    }

    private fun closeLiveSockets() {
        for (s in liveSockets) try { s.close() } catch (_: Exception) {}
        liveSockets.clear()
    }

    private fun registerNetworkWatch() {
        try {
            val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return
            val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    val prev = lastNetwork
                    lastNetwork = network
                    if (prev != null && prev != network) {
                        dbg("default network changed $prev -> $network, restart usque")
                        thread(isDaemon = true) {
                            restartUsque("network-change")
                            closeLiveSockets()
                        }
                    }
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (e: Exception) {
            dbg("network watch failed ${e.javaClass.simpleName}")
        }
        // Wi-Fi 切 SSID（如从 Chungjee 切到 zhixian-5G）时 network id 往往不变，onAvailable 不触发，
        // usque 会抱着旧网络的死 socket 假死。监听 Wi-Fi 连接广播，SSID 真变了才重建隧道。
        try {
            lastWifiSsid = try {
                getSystemService(android.net.wifi.WifiManager::class.java)
                    ?.connectionInfo?.ssid
                    ?.takeIf { it.isNotBlank() && !it.contains("unknown") }
            } catch (_: Exception) { null }
            val rec = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: android.content.Context?, i: Intent?) {
                    val ni: android.net.NetworkInfo? = try {
                        @Suppress("DEPRECATION")
                        i?.getParcelableExtra(android.net.wifi.WifiManager.EXTRA_NETWORK_INFO)
                    } catch (_: Exception) { null }
                    if (ni?.isConnected != true) return
                    val ssid: String? = try {
                        @Suppress("DEPRECATION")
                        val info: android.net.wifi.WifiInfo? =
                            i?.getParcelableExtra(android.net.wifi.WifiManager.EXTRA_WIFI_INFO)
                        info?.ssid?.takeIf { it.isNotBlank() && !it.contains("unknown") }
                    } catch (_: Exception) { null }
                    val now = System.currentTimeMillis()
                    // 同 SSID 的重复广播（DHCP 续租、RSSI、supplicant 事件都会重发 CONNECTED）不重启：
                    // 隧道真死了有 8s 端到端探测兜底；这里只负责「换了网络」这一件事
                    if (ssid != null && ssid == lastWifiSsid) return
                    // 刚启动/刚回收/thaw 刚重启过 usque 时，紧接着的广播不再重复重建（省 2~4s 断流）
                    if (now - lastUsqueRestart < 15_000) {
                        if (ssid != null) lastWifiSsid = ssid
                        return
                    }
                    if (ssid != null) lastWifiSsid = ssid
                    dbg("wifi connected ssid=${ssid ?: "?"}, restart usque")
                    thread(isDaemon = true) {
                        restartUsque("wifi-connected")
                        closeLiveSockets()
                    }
                }
            }
            @Suppress("DEPRECATION")
            applicationContext.registerReceiver(rec, android.content.IntentFilter(android.net.wifi.WifiManager.NETWORK_STATE_CHANGED_ACTION))
            wifiReceiver = rec
        } catch (e: Exception) {
            dbg("wifi watch failed ${e.javaClass.simpleName}")
        }
    }

    /**
     * 华为 freezer 会冻结退到后台的进程，冻结期间本地代理不响应，系统代理却还指着它。
     * 仅有悬浮窗权限不够，进程里要真的挂一个悬浮窗，powergenie 才不会冻结它。
     * 挂上之后后台也保持系统代理，YouTube 等在后台仍走代理。
     */
    private fun showKeepAliveOverlay() {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                if (overlayView != null) return@post
                if (!android.provider.Settings.canDrawOverlays(this)) {
                    dbg("overlay permission missing, cannot keep alive")
                    return@post
                }
                val wm = getSystemService(android.view.WindowManager::class.java)
                val v = android.view.View(this)
                val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION") android.view.WindowManager.LayoutParams.TYPE_PHONE
                val lp = android.view.WindowManager.LayoutParams(
                    1, 1, type,
                    android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    android.graphics.PixelFormat.TRANSLUCENT
                )
                lp.gravity = android.view.Gravity.TOP or android.view.Gravity.START
                wm.addView(v, lp)
                overlayView = v
                dbg("keepalive overlay added")
            } catch (e: Exception) {
                dbg("overlay failed ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun hideKeepAliveOverlay() {
        val v = overlayView ?: return
        overlayView = null
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try { getSystemService(android.view.WindowManager::class.java).removeView(v) } catch (_: Exception) {}
        }
    }

    private fun extractBin(): String {
        // 优先用安装时解出的 nativeLibraryDir（SELinux 允许 app exec lib 目录文件）
        val lib = File(applicationInfo.nativeLibraryDir, "libusque.so")
        if (lib.exists()) {
            lib.setExecutable(true, false)
            return lib.absolutePath
        }
        val dst = File(filesDir, "usque")
        assets.open("usque-bin").use { ins ->
            dst.outputStream().use { out -> ins.copyTo(out) }
        }
        dst.setExecutable(true, false)
        return dst.absolutePath
    }

    private fun extractCfg(): String {
        val dst = File(filesDir, "usque-config.json")
        if (!dst.exists()) {
            assets.open("usque-config.json").use { ins ->
                dst.outputStream().use { out -> ins.copyTo(out) }
            }
        }
        return dst.absolutePath
    }

    private fun startUsque() {
        try {
            val log = File(filesDir, "usque.log")
            val pb = ProcessBuilder(
                binPath, "-c", cfgPath, "http-proxy",
                "-b", "127.0.0.1", "-p", USQUE_PORT.toString(),
                // 烂网（如移动宽带 UDP 丢包）下隧道断了要立即重连，
                // 不能等「有流量才重连」，否则换网后一直 idle 等待 = 连不上
                "--always-reconnect"
            )
            pb.environment()["HOME"] = filesDir.absolutePath
            pb.environment()["TMPDIR"] = filesDir.absolutePath
            pb.redirectErrorStream(true)
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(log))
            val p = pb.start()
            usqueProc = p
            usqueRunning = true
            lastError = ""
            // 记录启动时刻：Wi-Fi 广播等其它触发源 15s 内不再重复重建隧道
            // （回收换进程/网络事件后 usque 刚起，紧接着的广播再 restart 一次纯属白断）
            lastUsqueRestart = System.currentTimeMillis()
        } catch (e: Exception) {
            lastError = "usque 启动失败: ${e.message}"
            usqueRunning = false
        }
    }

    private fun supervise() {
        var beats = 0
        var lastTick = android.os.SystemClock.elapsedRealtime()
        // 只扫本进程启动后新增的 usque 日志（旧日志里的 abort 不代表当前进程被掐）
        val usqueLog = File(filesDir, "usque.log")
        var logPos = if (usqueLog.exists()) usqueLog.length() else 0L
        var logTail = ""
        while (!stopFlag) {
            Thread.sleep(5000)
            val nowTick = android.os.SystemClock.elapsedRealtime()
            // EMUI/HarmonyOS 掐后台 UDP 的实锤特征：进程级毒化，换 usque 子进程没用，
            // 必须立刻让整个 app 换进程才能拿回 UDP 权限（旧版靠 8 次探测≈5 分钟才回收，太慢）
            try {
                if (usqueLog.exists()) {
                    val len = usqueLog.length()
                    if (len > logPos) {
                        java.io.RandomAccessFile(usqueLog, "r").use { raf ->
                            raf.seek(logPos)
                            val buf = ByteArray((len - logPos).toInt().coerceAtMost(65536))
                            val got = raf.read(buf)
                            if (got > 0) {
                                // 只把上一块的尾部字符串拼到新块前，衔接跨块特征；绝不回读旧日志（否则自测行会反复触发）
                                val s = logTail + String(buf, 0, got)
                                if (s.contains("operation not permitted") || s.contains("software caused connection abort")) {
                                    // 实锤毒化，不受冷却限制
                                    recycle("system aborted UDP", force = true)
                                    return
                                }
                                logTail = s.takeLast(64)
                            }
                        }
                        logPos = len
                    } else if (len < logPos) {
                        logPos = len
                        logTail = ""
                    }
                }
            } catch (_: Exception) {}
            rotateIfNeeded("proxy.log")
            rotateIfNeeded("usque.log")
            if (nowTick - lastTick > 20_000) {
                // 循环间隔远大于 5 秒，说明刚被系统冻结后 thaw：QUIC 隧道必死，重启 usque；
                // 直连 TCP 往往还活着，不能全关——全关等于让全网断几秒
                dbg("thaw detected gap=${(nowTick - lastTick) / 1000}s, restart usque")
                restartUsque("thaw")
                tunnelFails = 0
                consecutiveUnhealthy = 0
                proxyFails = 0
            }
            lastTick = nowTick
            // 已关闭的客户端 socket 从集合里清掉，避免长时间运行后堆积
            try { liveSockets.removeIf { it.isClosed } } catch (_: Throwable) {}
            // 唤醒锁 60 分钟到期后自动续期（不续的话华为 freezer 会趁机冻结）
            try {
                if (wakeLock?.isHeld != true) wakeLock?.acquire(60 * 60 * 1000L)
            } catch (_: Exception) {}
            if (++beats % 6 == 0) dbg("watch alive")
            try {
                for ((p, t) in serveThreads) {
                    if (!t.isAlive) {
                        dbg("serve $p dead, restart")
                        for (s in servers.filter { it.localPort == p }) {
                            try { s.close() } catch (_: Exception) {}
                        }
                        servers.removeAll { it.localPort == p }
                        serveThreads[p] = thread(name = "proxy-$p", isDaemon = true) { serve(p) }
                    }
                }
            } catch (t: Throwable) {
                dbg("watch-loop-ex ${t.javaClass.simpleName}")
            }
            val p = usqueProc
            if (p == null || !p.isAlive) {
                usqueRestarts++
                val code = try { p?.exitValue() } catch (_: Exception) { -99 }
                lastError = "usque 退出 code=$code，重启中(第${usqueRestarts}次)"
                Thread.sleep(3000)
                if (!stopFlag) {
                    killStaleUsque()
                    startUsque()
                }
            }
        }
    }

    private fun probeLoop() {
        while (!stopFlag) {
            // 8s 一轮：半死隧道/listener 卡死在 ~30s 内被发现，而不是 1~2 分钟
            Thread.sleep(8000)
            // 代理监听口自检：accept 半死时 TCP 能连上但永远不回响应；5s 内拿不到响应行 = 卡死
            try {
                val ps = Socket()
                try {
                    ps.connect(InetSocketAddress("127.0.0.1", if (listeningPort != 0) listeningPort else PROXY_PORT), 2000)
                    ps.soTimeout = 5000
                    ps.getOutputStream().write("GET http://sidecargo.health/ HTTP/1.1\r\nHost: sidecargo.health\r\n\r\n".toByteArray())
                    ps.getOutputStream().flush()
                    val pl = BufferedReader(InputStreamReader(ps.getInputStream())).readLine() ?: ""
                    if (pl.startsWith("HTTP/")) proxyFails = 0 else proxyFails++
                } finally { try { ps.close() } catch (_: Exception) {} }
            } catch (_: Exception) {
                proxyFails++
            }
            if (proxyFails >= 5) {
                if (recycle("proxy listener stuck ${proxyFails} probes")) return
                proxyFails = 0
            }
            // 端到端隧道健康检查：经 usque 建 CONNECT 到明文 80 口并真发一个 HTTP 请求，
            // 必须拿到 HTTP 响应行才算隧道可用（usque 对 CONNECT 秒回 200 但数据面死时，旧探测会误判正常）
            var ok = false
            var detail = ""
            try {
                val s = Socket()
                try {
                    s.connect(InetSocketAddress("127.0.0.1", USQUE_PORT), 2000)
                    s.soTimeout = 10000
                    val out = s.getOutputStream()
                    out.write("CONNECT www.gstatic.com:80 HTTP/1.1\r\nHost: www.gstatic.com:80\r\n\r\n".toByteArray())
                    out.flush()
                    val br = BufferedReader(InputStreamReader(s.getInputStream()))
                    val l1 = br.readLine() ?: ""
                    detail = l1.take(40)
                    if (l1.contains(" 200")) {
                        // 吃掉 CONNECT 响应剩余头（到空行为止）
                        while (true) { val h = br.readLine() ?: break; if (h.isEmpty()) break }
                        out.write("GET /generate_204 HTTP/1.0\r\nHost: www.gstatic.com\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                        val l2 = br.readLine() ?: ""
                        detail = l2.take(40)
                        ok = l2.startsWith("HTTP/")
                    }
                } finally { try { s.close() } catch (_: Exception) {} }
            } catch (e: Exception) {
                detail = e.javaClass.simpleName
            }
            tunnelProbe = if (ok) "隧道正常" else "隧道异常($detail)"
            if (ok) {
                tunnelFails = 0
                restartBackoff = 0      // 隧道恢复即重置退避
                consecutiveUnhealthy = 0
            } else {
                consecutiveUnhealthy++
                // 连败 4 次说明不是普通掉线（重启 usque 也救不回，多半是 EMUI 进程级掐了 UDP）→ 整进程换代
                if (consecutiveUnhealthy >= 4) {
                    if (recycle("tunnel dead ${consecutiveUnhealthy} probes")) return
                    consecutiveUnhealthy = 0
                    tunnelFails = 0
                } else if (++tunnelFails >= 2) {
                    tunnelFails = 0
                    val now = System.currentTimeMillis()
                    // 指数退避 60s→2min→4min→…≤10min：换到 WARP 被封死的网络时不空转烧电；
                    // 换网本身走 network-change / wifi-connected 立即重启，不受退避影响
                    val backoff = (60_000L shl restartBackoff).coerceAtMost(600_000L)
                    if (now - lastUsqueRestart > backoff) {
                        lastUsqueRestart = now
                        restartBackoff = (restartBackoff + 1).coerceAtMost(4)
                        dbg("tunnel unhealthy, restart usque (backoff ${backoff / 1000}s)")
                        restartUsque("tunnel-unhealthy")
                    }
                }
            }
        }
    }

    /**
     * 整进程换代（START_STICKY 自动拉回 + 看门狗兜底）：EMUI 掐 UDP 是进程级毒化，换 usque 子进程没用。
     * 90s 冷却（落盘，跨进程生效）防止 WARP 真挂时每轮探测都换进程空转。
     */
    private fun recycle(reason: String, force: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        val f = File(filesDir, "last_recycle")
        val last = try { f.readText().trim().toLong() } catch (_: Exception) { 0L }
        if (!force && now - last < 90_000) {
            dbg("recycle skipped (cooldown ${(now - last) / 1000}s): $reason")
            return false
        }
        try { f.writeText(now.toString()) } catch (_: Exception) {}
        dbg("$reason -> recycle process now")
        consecutiveUnhealthy = 0
        restartBackoff = 0
        lastUsqueRestart = 0
        proxyFails = 0
        tunnelFails = 0
        stopUsque(usqueProc)
        usqueProc = null
        killStaleUsque()
        android.os.Process.killProcess(android.os.Process.myPid())
        return true
    }

    private fun serve(port: Int) {
        var ss: ServerSocket? = null
        while (ss == null && !stopFlag) {
            try {
                ss = ServerSocket(port, 32, java.net.InetAddress.getByName("127.0.0.1"))
            } catch (e: Exception) {
                val stale = servers.firstOrNull { it.localPort == port }
                if (stale != null) {
                    try { stale.close() } catch (_: Exception) {}
                    servers.remove(stale)
                }
                lastError = "端口 $port 暂不可用(${e.message})，10s 后重试"
                dbg("bind $port failed: ${e.message}")
                if (port == PROXY_PORT && !fallbackStarted) {
                    fallbackStarted = true
                    dbg("31181 occupied, start fallback listener $FALLBACK_PORT")
                    serveThreads[FALLBACK_PORT] = thread(name = "proxy-$FALLBACK_PORT", isDaemon = true) { serve(FALLBACK_PORT) }
                }
                try { Thread.sleep(10000) } catch (_: Exception) {}
            }
        }
        if (ss == null) return
        servers.add(ss)
        dbg("listening on $port")
        onListening(port)
        try {
            while (!stopFlag) {
                val conn = try {
                    ss.accept()
                } catch (t: Throwable) {
                    dbg("accept-ex $port ${t.javaClass.simpleName}")
                    if (stopFlag) break
                    try { Thread.sleep(1000) } catch (_: Exception) {}
                    continue
                }
                liveSockets.add(conn)
                try {
                    thread(isDaemon = true) { handle(conn) }
                } catch (t: Throwable) {
                    dbg("spawn-ex $port ${t.javaClass.simpleName}")
                    try { conn.close() } catch (_: Exception) {}
                }
            }
        } catch (t: Throwable) {
            dbg("serve-loop-ex $port ${t.javaClass.simpleName}")
        }
        dbg("serve $port exiting")
    }

    private fun handle(conn: Socket) {
        try {
            // 读请求头最多等 10s：浏览器预连接/半开连接不发数据，不能无限占着线程和 fd
            conn.soTimeout = 10000
            val reader = BufferedReader(InputStreamReader(conn.getInputStream()))
            val reqLine = reader.readLine()
            if (reqLine == null) { try { conn.close() } catch (_: Exception) {}; return }
            dbg("conn from ${conn.inetAddress}: [$reqLine]")
            if (reqLine.contains("sidecargo.health")) {
                try {
                    conn.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                    conn.getOutputStream().flush()
                } catch (_: Exception) {}
                try { conn.close() } catch (_: Exception) {}
                return
            }
            val headers = StringBuilder()
            while (true) {
                val line = reader.readLine() ?: break
                headers.append(line).append("\r\n")
                if (line.isEmpty()) break
            }
            conn.soTimeout = 0
            val parts = reqLine.split(" ")
            if (parts.size < 2) { conn.close(); return }
            val method = parts[0]
            val target = parts[1]

            var host: String
            var port: Int
            var fwdReq: String
            if (method.equals("CONNECT", true)) {
                val hp = target.split(":")
                host = hp[0]
                port = if (hp.size > 1) hp[1].toIntOrNull() ?: 443 else 443
                fwdReq = "CONNECT $target HTTP/1.1\r\nHost: $target\r\n\r\n"
            } else {
                // 绝对 URI: http://host:port/path
                val noScheme = target.substringAfter("://")
                val slash = noScheme.indexOf('/')
                val authority = if (slash >= 0) noScheme.substring(0, slash) else noScheme
                val path = if (slash >= 0) noScheme.substring(slash) else "/"
                val hp = authority.split(":")
                host = hp[0]
                port = if (hp.size > 1) hp[1].toIntOrNull() ?: 80 else 80
                fwdReq = reqLine.replaceFirst("://.*?/", "://$host:$port/") + "\r\n" + headers
            }

            if (isTunnelHost(host)) {
                // 上游回退链：usque 隧道 → 直连
                // 注意：31183 是本服务自己的备用监听口，绝不能当上游（会自己连自己死循环）
                var done = false
                for (up in arrayOf(
                    Triple("127.0.0.1", USQUE_PORT, true),
                    Triple(host, port, false)
                )) {
                    if (done) break
                    try {
                        done = chain(conn, fwdReq, method, host, port, up.first, up.second, up.third)
                    } catch (_: Exception) {
                    }
                }
                if (!done) { conn.close() }
            } else {
                // 直连失败必须关连接：否则客户端无响应、干等到超时，还会留下一堆 CLOSE_WAIT
                if (!chain(conn, fwdReq, method, host, port, host, port, false)) conn.close()
            }
        } catch (e: Exception) {
            lastError = "handle: ${e.message}"
            try { conn.close() } catch (_: Exception) {}
        }
    }

    // 日志封顶 256KB：多天运行防 proxy.log/usque.log 膨胀拖慢读取与新增段扫描。
    // 原地保留尾部一半（跳过残行首），O_APPEND 的写入方（usque）下次追加落在保留尾之后。
    private fun rotateIfNeeded(name: String) {
        try {
            val f = File(filesDir, name)
            val len = f.length()
            if (len <= 262_144) return
            val keep = 131_072
            val raf = java.io.RandomAccessFile(f, "rw")
            raf.seek(len - keep)
            val buf = ByteArray(keep)
            val got = raf.read(buf)
            if (got <= 0) { raf.close(); return }
            var start = 0
            while (start < got && buf[start] != '\n'.code.toByte()) start++
            val data = buf.copyOfRange(start + 1, got)
            raf.seek(0)
            raf.write(data)
            raf.setLength(data.size.toLong())
            raf.close()
        } catch (_: Exception) {}
    }

    private fun dbg(msg: String) {
        try {
            val ts = java.text.SimpleDateFormat("HH:mm:ss").format(java.util.Date())
            File(filesDir, "proxy.log").appendText("$ts $msg\n")
        } catch (_: Exception) {}
    }

    /** 把客户端请求转发到上游；上游为代理(usque/dev-sidecar)时带响应头超时，失败返回 false 交由回退链 */
    private fun chain(conn: Socket, fwdReq: String, method: String, host: String, port: Int, upHost: String, upPort: Int, isProxy: Boolean): Boolean {
        val up = Socket()
        try {
            up.connect(InetSocketAddress(upHost, upPort), 8000)
        } catch (e: Exception) {
            dbg("$host via $upHost:$upPort connect-fail ${e.javaClass.simpleName}")
            return false
        }
        up.tcpNoDelay = true
        val clOut = conn.getOutputStream()
        try {
            if (isProxy) {
                up.getOutputStream().write(fwdReq.toByteArray())
                up.getOutputStream().flush()
            } else if (method.equals("CONNECT", true)) {
                // 直连上游 + CONNECT：上游是源站而非代理，不发请求行，
                // 直接回 200 建立隧道后裸 pipe（ws/h2 客户端必需）
                clOut.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
                clOut.flush()
                pipePair(conn, up, host, "dpipe")
                return true
            } else {
                up.getOutputStream().write(fwdReq.toByteArray())
                up.getOutputStream().flush()
            }
            if (isProxy) {
                // 最简模式：上游响应头随 pipe1 原样转发，不做手工头读取
                dbg("$host simple-pipe via $upHost:$upPort")
                pipePair(conn, up, host, "spipe", markTraffic = true)
                return true
            }
            val upIn = up.getInputStream()
            val upOut = up.getOutputStream()
            val headRaw = java.io.ByteArrayOutputStream()   // 原始字节，转发给客户端必须保留真实 CRLF
            val head = StringBuilder()
            val buf = ByteArray(1)
            up.soTimeout = 15000   // 响应头最多等 15s，防止黑洞上游永远占着线程
            while (true) {
                val b = try { upIn.read(buf) } catch (e: Exception) { dbg("$host via $upHost head-read-ex ${e.javaClass.simpleName}"); -1 }
                if (b <= 0) break
                headRaw.write(buf, 0, 1)
                head.append(buf[0].toInt().toChar())
                val s = head.toString()
                if (s.endsWith("\r\n\r\n")) break
                if (s.length > 65536) break
            }
            if (isProxy) {
                // 最简模式：上游响应头随 pipe1 原样转发，不做手工头读取
                dbg("$host simple-pipe via $upHost:$upPort")
                pipePair(conn, up, host, "spipe", markTraffic = true)
                return true
            }
            val hs = head.toString().replace("\r\n", " | ")
            if (isProxy && hs.isEmpty()) {
                try { up.close() } catch (_: Exception) {}
                return false
            }
            if (isProxy && !hs.contains(" 200")) {
                try { up.close() } catch (_: Exception) {}
                return false
            }
            // 发原始响应头；hs（CRLF 换成 " | "）只用于上面的判断和日志，发给客户端会让对端永远等不到头结束
            clOut.write(headRaw.toByteArray())
            clOut.flush()
            dbg("$host head->client ok ${hs.take(160)}")
            pipePair(conn, up, host, "fpipe")
            return true
        } catch (_: Exception) {
            try { up.close() } catch (_: Exception) {}
            return false
        }
    }

    private fun pipe(inp: java.io.InputStream, out: OutputStream, onFirst: (() -> Unit)? = null) {
        val buf = ByteArray(64 * 1024)
        var first = onFirst == null
        while (true) {
            val n = inp.read(buf)
            if (n <= 0) break
            if (!first) { first = true; onFirst?.invoke() }
            out.write(buf, 0, n)
            out.flush()
        }
    }

    /**
     * 双向 pipe：任一侧结束就把两端都关掉（不再留一边吊着 CLOSE_WAIT）；
     * 两端各设 180s 空闲超时，死连接自动回收，防线程/fd 堆积导致 accept 半死。
     * markTraffic：经 usque 的管道，第一块真实数据算一次「隧道确认」——
     * 之后探测超时不再被当成隧道死亡（烂网毛刺免误杀），但 UDP 被封时无数据、照样触发回收。
     */
    private fun pipePair(conn: Socket, up: Socket, host: String, tag: String, markTraffic: Boolean = false) {
        try { conn.soTimeout = IDLE_REAP_MS } catch (_: Exception) {}
        try { up.soTimeout = IDLE_REAP_MS } catch (_: Exception) {}
        val onFirst: (() -> Unit)? = if (markTraffic) ({ lastTrafficOk = System.currentTimeMillis() }) else null
        thread(isDaemon = true) {
            try { pipe(up.getInputStream(), conn.getOutputStream(), onFirst) } catch (e: Exception) { dbg("$tag $host ${e.javaClass.simpleName}") }
            try { conn.close() } catch (_: Exception) {}
            try { up.close() } catch (_: Exception) {}
        }
        thread(isDaemon = true) {
            try { pipe(conn.getInputStream(), up.getOutputStream()) } catch (e: Exception) { dbg("$tag $host ${e.javaClass.simpleName}") }
            try { conn.close() } catch (_: Exception) {}
            try { up.close() } catch (_: Exception) {}
        }
    }
}