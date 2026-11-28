package com.touchmonitor

import com.touchmonitor.net.Protocol

/** 全部可调项。MainActivity 负责持久化到 SharedPreferences。 */
data class Settings(
    var host: String = "192.168.1.100",
    var port: Int = Protocol.DEFAULT_PORT,
    var mode: String = Protocol.MODE_MIRROR,
    var quality: Int = 70,
    var fps: Int = 20,
    var fit: String = Protocol.FIT_FIT,
    var zoom: Float = 1f,
    var touchMode: String = Protocol.TOUCH_MOUSE,
)
