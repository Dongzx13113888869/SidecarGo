package io.dong.sidecargp

import android.app.Activity
import android.content.Intent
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
        // 免电池优化（华为 freezer 的主要开关）
        try {
            val pm = getSystemService(android.os.PowerManager::class.java)
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName")))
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
                send(ProxyService.ACTION_UI_FOREGROUND)
                refreshLoop()
            }
        }
        val stopBtn = Button(this).apply {
            text = "停止代理"
            setOnClickListener {
                // 服务自己清掉系统代理并停止；记住"已停止"，开机后不会再自动接管
                try {
                    startService(Intent(this@MainActivity, ProxyService::class.java).setAction(ProxyService.ACTION_STOP))
                } catch (_: Exception) {}
                ProxyService.setEnabled(this@MainActivity, false)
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

    override fun onStart() {
        super.onStart()
        // 回到前台：服务确认端口可用后恢复系统代理
        send(ProxyService.ACTION_UI_FOREGROUND)
    }

    override fun onStop() {
        // 退到后台：先撤掉系统代理，防止随后被华为冻结时其他 APP 卡死
        // 用户已停止代理时不要再拉起服务
        if (ProxyService.serviceRunning) send(ProxyService.ACTION_UI_BACKGROUND)
        else ProxyService.uiForeground = false
        super.onStop()
    }

    private fun send(action: String) {
        try {
            startForegroundService(Intent(this, ProxyService::class.java).setAction(action))
        } catch (_: Exception) {}
    }

    private fun systemProxy(): String = try {
        val h = android.provider.Settings.Global.getString(contentResolver, "global_http_proxy_host")
        val p = android.provider.Settings.Global.getString(contentResolver, "global_http_proxy_port")
        if (h.isNullOrEmpty()) "无" else "$h:$p"
    } catch (_: Exception) { "?" }

    private fun refreshLoop() {
        handler.post(object : Runnable {
            override fun run() {
                statusView.text = buildString {
                    appendLine("服务: ${if (ProxyService.serviceRunning) "运行中" else "未运行"}")
                    appendLine("代理开关: ${if (ProxyService.isEnabled(this@MainActivity)) "开" else "关"}")
                    appendLine("代理端口: ${ProxyService.PROXY_PORT} / ${ProxyService.PROXY_PORT_ALT}")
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
