package com.touchmonitor.ui

import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.touchmonitor.R
import com.touchmonitor.Settings
import com.touchmonitor.net.Protocol

/**
 * 顶部下拉面板。只负责 UI 状态与把用户操作回抛，不持有网络。
 */
class MenuPanel(private val root: LinearLayout, private val callback: Callback) {

    interface Callback {
        fun onSettingsChanged(s: Settings)
        fun onConnect()
        fun onDisconnect()
        fun onAction(action: String, arg: String)
    }

    private val txtConnState: TextView = root.findViewById(R.id.txtConnState)
    private val txtStatus: TextView = root.findViewById(R.id.txtStatus)
    private val editHost: EditText = root.findViewById(R.id.editHost)
    private val editPort: EditText = root.findViewById(R.id.editPort)
    private val txtQuality: TextView = root.findViewById(R.id.txtQuality)
    private val txtFps: TextView = root.findViewById(R.id.txtFps)
    private val txtZoom: TextView = root.findViewById(R.id.txtZoom)

    private val btnModeMirror: Button = root.findViewById(R.id.btnModeMirror)
    private val btnModeExtended: Button = root.findViewById(R.id.btnModeExtended)
    private val btnFit: Button = root.findViewById(R.id.btnFit)
    private val btnStretch: Button = root.findViewById(R.id.btnStretch)
    private val btnFill: Button = root.findViewById(R.id.btnFill)
    private val btnTouchMouse: Button = root.findViewById(R.id.btnTouchMouse)
    private val btnTouchScroll: Button = root.findViewById(R.id.btnTouchScroll)
    private val btnTouchPan: Button = root.findViewById(R.id.btnTouchPan)
    private val btnRightClick: Button = root.findViewById(R.id.btnRightClick)
    private val seekQuality: SeekBar = root.findViewById(R.id.seekQuality)
    private val seekFps: SeekBar = root.findViewById(R.id.seekFps)

    private var suppress = false
    private val settings = Settings()

    init {
        // SeekBar 起始值映射：quality 15..90（progress 0..75），fps 4..34（progress 0..30）
        seekQuality.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                settings.quality = (progress + 15).coerceIn(15, 90)
                txtQuality.text = settings.quality.toString()
                if (fromUser && !suppress) callback.onSettingsChanged(settings)
            }

            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
        seekFps.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                settings.fps = (progress + 4).coerceIn(4, 34)
                txtFps.text = settings.fps.toString()
                if (fromUser && !suppress) callback.onSettingsChanged(settings)
            }

            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        click(btnModeMirror) { setMode(Protocol.MODE_MIRROR) }
        click(btnModeExtended) { setMode(Protocol.MODE_EXTENDED) }
        click(btnFit) { setFit(Protocol.FIT_FIT) }
        click(btnStretch) { setFit(Protocol.FIT_STRETCH) }
        click(btnFill) { setFit(Protocol.FIT_FILL) }
        click(btnTouchMouse) { setTouchMode(Protocol.TOUCH_MOUSE) }
        click(btnTouchScroll) { setTouchMode(Protocol.TOUCH_SCROLL) }
        click(btnTouchPan) { setTouchMode(Protocol.TOUCH_PAN) }

        click(root.findViewById(R.id.btnZoomOut)) {
            settings.zoom = (settings.zoom - 0.25f).coerceIn(1f, 4f)
            refreshZoom()
            callback.onSettingsChanged(settings)
        }
        click(root.findViewById(R.id.btnZoomIn)) {
            settings.zoom = (settings.zoom + 0.25f).coerceIn(1f, 4f)
            refreshZoom()
            callback.onSettingsChanged(settings)
        }

        click(root.findViewById(R.id.btnConnect)) {
            readNetSettings()
            callback.onConnect()
        }
        click(root.findViewById(R.id.btnDisconnect)) { callback.onDisconnect() }
        click(root.findViewById(R.id.btnClose)) { callback.onAction("close", "") }

        click(btnRightClick) { callback.onAction("rightclick", "") }
        click(root.findViewById(R.id.btnKeyboard)) { callback.onAction("keyboard", "") }
        click(root.findViewById(R.id.btnOsk)) { callback.onAction("osk", "") }

        click(root.findViewById(R.id.keyEsc)) { callback.onAction("key", "esc") }
        click(root.findViewById(R.id.keyTab)) { callback.onAction("key", "tab") }
        click(root.findViewById(R.id.keyEnter)) { callback.onAction("key", "enter") }
        click(root.findViewById(R.id.keyBackspace)) { callback.onAction("key", "backspace") }
        click(root.findViewById(R.id.keyWin)) { callback.onAction("hotkey", "win") }
        click(root.findViewById(R.id.keyTaskMgr)) { callback.onAction("hotkey", "ctrl+shift+esc") }
        click(root.findViewById(R.id.keyAltTab)) { callback.onAction("hotkey", "alt+tab") }

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!suppress) readNetSettings()
            }
        }
        editHost.addTextChangedListener(watcher)
        editPort.addTextChangedListener(watcher)
    }

    private inline fun click(v: View, crossinline block: () -> Unit) {
        v.setOnClickListener { block() }
    }

    private fun readNetSettings() {
        settings.host = editHost.text.toString().trim()
        settings.port = editPort.text.toString().trim().toIntOrNull() ?: Protocol.DEFAULT_PORT
    }

    private fun setMode(m: String) {
        settings.mode = m
        refreshButtons()
        callback.onSettingsChanged(settings)
    }

    private fun setFit(f: String) {
        settings.fit = f
        refreshButtons()
        callback.onSettingsChanged(settings)
    }

    private fun setTouchMode(m: String) {
        settings.touchMode = m
        refreshButtons()
        callback.onSettingsChanged(settings)
    }

    private fun refreshZoom() {
        txtZoom.text = String.format("%.2fx", settings.zoom)
    }

    private fun refreshButtons() {
        select(btnModeMirror, settings.mode == Protocol.MODE_MIRROR)
        select(btnModeExtended, settings.mode == Protocol.MODE_EXTENDED)
        select(btnFit, settings.fit == Protocol.FIT_FIT)
        select(btnStretch, settings.fit == Protocol.FIT_STRETCH)
        select(btnFill, settings.fit == Protocol.FIT_FILL)
        select(btnTouchMouse, settings.touchMode == Protocol.TOUCH_MOUSE)
        select(btnTouchScroll, settings.touchMode == Protocol.TOUCH_SCROLL)
        select(btnTouchPan, settings.touchMode == Protocol.TOUCH_PAN)
    }

    private fun select(b: Button, on: Boolean) {
        b.isSelected = on
        b.setTextColor(if (on) 0xFFFFFFFF.toInt() else 0xFFF2F2F4.toInt())
    }

    // ------------------------------------------------------------------ 对外

    fun show() {
        root.visibility = View.VISIBLE
    }

    fun hide() {
        root.visibility = View.GONE
    }

    fun isShowing(): Boolean = root.visibility == View.VISIBLE

    /** 用外部（SharedPreferences）读到的设置整体刷新 UI。 */
    fun applySettings(s: Settings) {
        suppress = true
        settings.host = s.host
        settings.port = s.port
        settings.mode = s.mode
        settings.quality = s.quality
        settings.fps = s.fps
        settings.fit = s.fit
        settings.zoom = s.zoom
        settings.touchMode = s.touchMode

        editHost.setText(s.host)
        editPort.setText(s.port.toString())
        seekQuality.progress = (s.quality - 15).coerceIn(0, 75)
        seekFps.progress = (s.fps - 4).coerceIn(0, 30)
        txtQuality.text = s.quality.toString()
        txtFps.text = s.fps.toString()
        refreshZoom()
        refreshButtons()
        suppress = false
    }

    fun current(): Settings {
        readNetSettings()
        return settings.copy()
    }

    fun setStatus(text: String) {
        txtStatus.text = text
    }

    fun setConnState(text: String, ok: Boolean) {
        txtConnState.text = text
        txtConnState.setTextColor(if (ok) 0xFF5BD08A.toInt() else 0xFF9A9AA4.toInt())
    }
}
