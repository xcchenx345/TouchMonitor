package com.touchmonitor

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.Base64
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import com.touchmonitor.net.NetClient
import com.touchmonitor.ui.MenuPanel
import com.touchmonitor.ui.StreamView
import org.json.JSONObject
import kotlin.math.min

class MainActivity : Activity(), NetClient.Listener, StreamView.Callback, MenuPanel.Callback {

    private lateinit var streamView: StreamView
    private lateinit var menuHost: LinearLayout
    private lateinit var menu: MenuPanel
    private lateinit var keyboardBar: LinearLayout
    private lateinit var editKeyboard: EditText
    private lateinit var client: NetClient

    private val handler = Handler(Looper.getMainLooper())
    private val settings = Settings()

    private var oneShotRightClick = false
    private var kbPrev = ""
    private var kbSuppress = false

    // ------------------------------------------------------------------ 生命周期

    /**
     * 把设备密度钉死在一个固定值，让 1dp = 固定像素数，布局不受厂商上报的 dpi 影响。
     * 220dpi 是按 800×480 的 4 寸屏（实测 240dpi）试出来的：
     * 既保证菜单八行能塞进 480px 高，又让按钮有 ~44px（4.7mm）的可点面积。
     */
    override fun attachBaseContext(newBase: Context) {
        val config = Configuration(newBase.resources.configuration)
        config.densityDpi = 220
        super.attachBaseContext(newBase.createConfigurationContext(config))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        applyImmersive()

        streamView = findViewById(R.id.streamView)
        menuHost = findViewById(R.id.menuContainer)
        keyboardBar = findViewById(R.id.keyboardBar)
        editKeyboard = findViewById(R.id.editKeyboard)

        // 注意传的是 menuContainer（外层容器），不是内层面板：
        // 布局里 container 是 gone，只把子视图设成 visible 是看不到的。
        menu = MenuPanel(findViewById(R.id.menuContainer), this)
        streamView.callback = this
        client = NetClient(this)

        loadSettings()
        menu.applySettings(settings)
        applyViewSettings()

        findViewById<Button>(R.id.btnKbClear).setOnClickListener {
            kbSuppress = true
            editKeyboard.setText("")
            kbPrev = ""
            kbSuppress = false
        }
        findViewById<Button>(R.id.btnKbHide).setOnClickListener { hideKeyboardBar() }
        setupImeInset()

        editKeyboard.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (kbSuppress) return
                val cur = s?.toString() ?: ""
                var p = 0
                while (p < min(kbPrev.length, cur.length) && kbPrev[p] == cur[p]) p++
                val removed = kbPrev.length - p
                val added = cur.substring(p)
                repeat(removed) { sendKey("backspace") }
                if (added.isNotEmpty()) {
                    val parts = added.split('\n')
                    parts.forEachIndexed { i, seg ->
                        if (seg.isNotEmpty()) sendText(seg)
                        if (i < parts.size - 1) sendKey("enter")
                    }
                }
                kbPrev = cur
            }
        })
        editKeyboard.setOnEditorActionListener { _, _, _ ->
            sendKey("enter")
            true
        }

        streamView.hintUntilMs = System.currentTimeMillis() + 6000
        streamView.invalidate()

        // 首次启动直接弹出菜单，方便配置连接
        openMenu()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyImmersive()
    }

    private fun applyImmersive() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    /**
     * 全屏 + adjustNothing 下系统不会自动给输入法让位，
     * 手动量出输入法高度，把底部键盘条顶上去。
     */
    private fun setupImeInset() {
        val content = findViewById<View>(android.R.id.content)
        content.viewTreeObserver.addOnGlobalLayoutListener {
            val visible = Rect()
            content.getWindowVisibleDisplayFrame(visible)
            val imeHeight = content.height - visible.bottom
            val target = if (imeHeight > content.height / 5) imeHeight else 0
            val lp = keyboardBar.layoutParams as FrameLayout.LayoutParams
            if (lp.bottomMargin != target) {
                lp.bottomMargin = target
                keyboardBar.layoutParams = lp
            }
        }
    }

    // ------------------------------------------------------------------ 设置持久化

    private fun loadSettings() {
        val p = getSharedPreferences("touchmonitor", Context.MODE_PRIVATE)
        settings.host = p.getString("host", settings.host) ?: settings.host
        settings.port = p.getInt("port", settings.port)
        settings.mode = p.getString("mode", settings.mode) ?: settings.mode
        settings.quality = p.getInt("quality", settings.quality)
        settings.fps = p.getInt("fps", settings.fps)
        settings.fit = p.getString("fit", settings.fit) ?: settings.fit
        settings.zoom = p.getFloat("zoom", settings.zoom)
        settings.touchMode = p.getString("touchMode", settings.touchMode) ?: settings.touchMode
    }

    private fun saveSettings() {
        getSharedPreferences("touchmonitor", Context.MODE_PRIVATE).edit()
            .putString("host", settings.host)
            .putInt("port", settings.port)
            .putString("mode", settings.mode)
            .putInt("quality", settings.quality)
            .putInt("fps", settings.fps)
            .putString("fit", settings.fit)
            .putFloat("zoom", settings.zoom)
            .putString("touchMode", settings.touchMode)
            .apply()
    }

    private fun applyViewSettings() {
        streamView.fitMode = settings.fit
        streamView.zoom = settings.zoom
        streamView.touchMode = settings.touchMode
    }

    // ------------------------------------------------------------------ MenuPanel.Callback

    override fun onSettingsChanged(s: Settings) {
        settings.host = s.host
        settings.port = s.port
        settings.mode = s.mode
        settings.quality = s.quality
        settings.fps = s.fps
        settings.fit = s.fit
        settings.zoom = s.zoom
        settings.touchMode = s.touchMode
        saveSettings()
        applyViewSettings()
        if (client.isConnected()) {
            client.sendJson(JSONObject().apply {
                put("t", "config")
                put("mode", settings.mode)
                put("quality", settings.quality)
                put("fps", settings.fps)
            })
        }
    }

    override fun onConnect() {
        val s = menu.current()
        settings.host = s.host
        settings.port = s.port
        saveSettings()
        val hello = JSONObject().apply {
            put("t", "hello")
            put("name", "TouchMonitor")
            put("ver", "1.0")
            put("mode", settings.mode)
            put("fit", settings.fit)
            put("quality", settings.quality)
            put("fps", settings.fps)
            val (w, h) = if (streamView.width > 0) streamView.width to streamView.height else 800 to 480
            put("vw", w)
            put("vh", h)
        }
        menu.setStatus("正在连接 ${settings.host}:${settings.port} …")
        client.connect(settings.host, settings.port, hello)
    }

    override fun onDisconnect() {
        client.disconnect()
    }

    override fun onAction(action: String, arg: String) {
        when (action) {
            "close" -> closeMenu()
            "keyboard" -> showKeyboardBar()
            "key" -> sendKey(arg)
            "hotkey" -> sendHotkey(arg)
            "osk" -> client.sendJson(JSONObject().apply { put("t", "osk") })
            "rightclick" -> {
                oneShotRightClick = !oneShotRightClick
                toast(if (oneShotRightClick) "下一次点击将作为右键" else "已取消右键")
            }
        }
    }

    // ------------------------------------------------------------------ StreamView.Callback

    override fun onPointer(nx: Float, ny: Float, action: String, button: String) {
        var b = button
        if (action == "down" && oneShotRightClick) {
            b = "right"
            oneShotRightClick = false
            handler.post { toast("已发送右键") }
        }
        client.sendJson(JSONObject().apply {
            put("t", "mouse")
            put("a", action)
            put("b", b)
            put("x", nx.toDouble())
            put("y", ny.toDouble())
        })
    }

    override fun onScroll(dx: Float, dy: Float) {
        client.sendJson(JSONObject().apply {
            put("t", "scroll")
            put("dx", dx.toDouble())
            put("dy", dy.toDouble())
        })
    }

    override fun onPan(dnx: Float, dny: Float) {
        streamView.focusX += dnx
        streamView.focusY += dny
    }

    override fun onOpenMenu() = openMenu()

    override fun onRightClick() {
        client.sendJson(JSONObject().apply {
            put("t", "click")
            put("b", "right")
        })
    }

    // ------------------------------------------------------------------ NetClient.Listener

    override fun onConnected(welcome: JSONObject) {
        handler.post {
            menu.setConnState("已连接", true)
            val displays = welcome.optJSONArray("displays")
            val active = welcome.optInt("active", -1)
            val sb = StringBuilder("已连接")
            if (displays != null) {
                sb.append(" · 可用显示器 ")
                sb.append(displays.length())
                for (i in 0 until displays.length()) {
                    val d = displays.optJSONObject(i) ?: continue
                    sb.append(" [").append(d.optInt("i")).append(":")
                        .append(d.optInt("w")).append("×").append(d.optInt("h"))
                    if (d.optBoolean("primary")) sb.append(" 主屏")
                    sb.append("]")
                }
            }
            if (active >= 0) sb.append(" · 当前抓取 #").append(active)
            menu.setStatus(sb.toString())
            streamView.hintUntilMs = System.currentTimeMillis() + 5000
            streamView.invalidate()
        }
    }

    override fun onFrame(bitmap: Bitmap) {
        streamView.present(bitmap)
    }

    override fun onMessage(msg: JSONObject) {
        // 指针消息频率高，单独处理，不要走状态栏
        if (msg.optString("t") == "cursor") {
            val visible = msg.optBoolean("visible", false)
            val x = msg.optDouble("x", 0.0).toFloat()
            val y = msg.optDouble("y", 0.0).toFloat()
            handler.post {
                streamView.setCursorPos(x, y, visible)
                val png = msg.optString("png", "")
                if (png.isNotEmpty()) {
                    try {
                        val bytes = Base64.decode(png, Base64.DEFAULT)
                        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        if (bmp != null) {
                            streamView.setCursorImage(
                                bmp, msg.optInt("hx", 0), msg.optInt("hy", 0))
                        }
                    } catch (e: Exception) {
                        streamView.setCursorImage(null, 0, 0)
                    }
                }
            }
            return
        }

        val text = when (msg.optString("t")) {
            "status" -> {
                val fps = msg.optDouble("fps", 0.0)
                val kbps = msg.optDouble("kbps", 0.0)
                val w = msg.optInt("w", 0)
                val h = msg.optInt("h", 0)
                val base = if (w > 0) "${w}×${h} · " else ""
                "${base}${"%.1f".format(fps)}fps · ${"%.0f".format(kbps)}kbps"
            }
            "error" -> msg.optString("msg", "错误")
            "log" -> msg.optString("msg", "")
            "info" -> msg.optString("msg", "")
            "pong" -> null
            else -> null
        }
        if (text != null) {
            handler.post { menu.setStatus(text) }
        }
    }

    override fun onState(state: String) {
        handler.post {
            when (state) {
                "connecting" -> {
                    menu.setConnState("连接中…", false)
                    menu.setStatus("正在连接 ${settings.host}:${settings.port}")
                }
                "connected" -> {
                    menu.setConnState("已连接", true)
                    streamView.connected = true
                }
                "disconnected" -> {
                    menu.setConnState("未连接", false)
                    streamView.connected = false
                    menu.setStatus("已断开 · 顶部下拉并长按可再次打开菜单")
                }
            }
        }
    }

    override fun onError(message: String) {
        handler.post {
            menu.setStatus(message)
            toast(message)
        }
    }

    // ------------------------------------------------------------------ 菜单 / 键盘

    private fun openMenu() {
        menu.show()
        menu.applySettings(settings)
        streamView.hintUntilMs = 0
        streamView.invalidate()
    }

    private fun closeMenu() {
        menu.hide()
    }

    private fun showKeyboardBar() {
        keyboardBar.visibility = View.VISIBLE
        editKeyboard.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(editKeyboard, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboardBar() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(editKeyboard.windowToken, 0)
        keyboardBar.visibility = View.GONE
    }

    private fun sendKey(name: String) {
        client.sendJson(JSONObject().apply {
            put("t", "key")
            put("a", "tap")
            put("k", name)
        })
    }

    private fun sendHotkey(combo: String) {
        client.sendJson(JSONObject().apply {
            put("t", "hotkey")
            put("k", combo)
        })
    }

    private fun sendText(s: String) {
        if (s.isEmpty()) return
        client.sendJson(JSONObject().apply {
            put("t", "text")
            put("s", s)
        })
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        // 返回键不退出，只收起菜单/键盘，避免误触退出投屏
        when {
            menu.isShowing() -> closeMenu()
            keyboardBar.visibility == View.VISIBLE -> hideKeyboardBar()
            else -> openMenu()
        }
    }

    override fun onDestroy() {
        client.disconnect()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
