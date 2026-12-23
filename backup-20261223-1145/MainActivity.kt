package io.dong.sidecargp

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
        // 有 WRITE_SECURE_SETTINGS（adb 授权过）时接管系统代理，保证「开着代理就一定生效」
        syncSystemProxy(true)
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
            setOnClickListener {
                stopService(android.content.Intent(this@MainActivity, ProxyService::class.java))
                syncSystemProxy(false)   // 代理停了必须清掉系统代理，否则所有 APP 都会挂死
            }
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

    /**
     * 接管/释放系统全局 HTTP 代理。只有拿到 WRITE_SECURE_SETTINGS（adb 一次性授权）才生效。
     * 代理开着就设上，代理停了就清掉，避免「残留代理 + 进程死」把所有 APP 拖死。
     */
    private fun syncSystemProxy(enable: Boolean) {
        try {
            if (checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
            val cr = contentResolver
            if (enable) {
                android.provider.Settings.Global.putString(cr, "global_http_proxy_host", "127.0.0.1")
                android.provider.Settings.Global.putString(cr, "global_http_proxy_port", "31181")
                android.provider.Settings.Global.putString(cr, "http_proxy", "127.0.0.1:31181")
            } else {
                android.provider.Settings.Global.putString(cr, "http_proxy", ":0")
                android.provider.Settings.Global.putString(cr, "global_http_proxy_host", null)
                android.provider.Settings.Global.putString(cr, "global_http_proxy_port", null)
                android.provider.Settings.Global.putString(cr, "global_http_proxy_exclusion_list", null)
            }
        } catch (_: Exception) {}
    }

    private fun refreshLoop() {
        handler.post(object : Runnable {
            override fun run() {
                statusView.text = buildString {
                    appendLine("服务: ${if (ProxyService.serviceRunning) "运行中" else "未运行"}")
                    appendLine("代理端口: ${ProxyService.PROXY_PORT} / ${ProxyService.PROXY_PORT_ALT}")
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
                        Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", ProxyService.PROXY_PORT))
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