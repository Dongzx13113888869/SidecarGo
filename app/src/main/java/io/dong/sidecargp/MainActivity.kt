package io.dong.sidecargp

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var testView: TextView
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startForegroundService(android.content.Intent(this, ProxyService::class.java))
        // 免电池优化（华为 freezer 的主要开关）
        try {
            val pm = getSystemService(android.os.PowerManager::class.java)
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName")))
            }
        } catch (_: Exception) {}
        // 悬浮窗权限：华为 freezer 的免死金牌，没授权就引导用户去系统设置点一下
        try {
            if (!Settings.canDrawOverlays(this)) {
                startActivity(android.content.Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        } catch (_: Exception) {}
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 32)
        }
        statusView = TextView(this).apply { textSize = 15f }
        val startBtn = Button(this).apply {
            text = "启动代理"
            setOnClickListener {
                startForegroundService(android.content.Intent(this@MainActivity, ProxyService::class.java))
                refreshLoop()
            }
        }
        val stopBtn = Button(this).apply {
            text = "停止代理"
            // 系统代理由服务自己管理：onDestroy 时会清掉
            setOnClickListener { stopService(android.content.Intent(this@MainActivity, ProxyService::class.java)) }
        }
        val testBtn = Button(this).apply {
            text = "测试连通性"
            setOnClickListener { runTests() }
        }
        testView = TextView(this).apply { textSize = 14f }
        val scroll = ScrollView(this).apply {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(statusView)
                addView(startBtn)
                addView(stopBtn)
                addView(testBtn)
                addView(testView)
            })
        }
        root.addView(scroll)
        setContentView(root)
        refreshLoop()
    }

    private fun systemProxy(): String = try {
        val h = Settings.Global.getString(contentResolver, "global_http_proxy_host")
        val p = Settings.Global.getString(contentResolver, "global_http_proxy_port")
        if (h.isNullOrEmpty()) "未设置" else "$h:$p"
    } catch (_: Exception) { "?" }

    private fun refreshLoop() {
        handler.post(object : Runnable {
            override fun run() {
                statusView.text = buildString {
                    appendLine("服务: ${if (ProxyService.serviceRunning) "运行中" else "未运行"}")
                    appendLine("代理端口: 实际 ${ProxyService.effectivePort}（备用 ${ProxyService.PROXY_PORT_ALT}）")
                    appendLine("系统代理: ${systemProxy()}")
                    appendLine("usque: ${if (ProxyService.usqueRunning) "运行中" else "未运行"} (重启 ${ProxyService.usqueRestarts} 次)")
                    appendLine(ProxyService.tunnelProbe)
                    if (ProxyService.lastError.isNotEmpty()) appendLine("错误: ${ProxyService.lastError}")
                }
                handler.postDelayed(this, 2000)
            }
        })
    }

    private fun runTests() {
        testView.text = "测试中…"
        thread {
            val urls = listOf(
                "https://www.google.com/generate_204",
                "https://github.com",
                "https://www.youtube.com",
                "https://www.baidu.com/"
            )
            val sb = StringBuilder()
            for (u in urls) {
                val code = try {
                    val c = java.net.URL(u).openConnection(
                        Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", ProxyService.effectivePort))
                    ) as HttpURLConnection
                    c.connectTimeout = 12000
                    c.readTimeout = 20000
                    c.requestMethod = "GET"
                    c.responseCode
                } catch (e: Exception) {
                    "ERR ${e.javaClass.simpleName}"
                }
                sb.append(u).append(" -> ").append(code).append('\n')
                handler.post { testView.text = sb.toString() }
            }
            handler.post { testView.text = sb.toString() }
        }
    }
}
