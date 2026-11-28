package com.touchmonitor.net

/**
 * 线上协议：
 *   [u8 type][u32 big-endian payload length][payload]
 *
 *   0x01 FRAME  payload = JPEG 字节（服务端 -> 客户端）
 *   0x02 MSG    payload = UTF-8 JSON（双向）
 *
 * JSON 里坐标一律是「帧内容归一化坐标」0.0..1.0，
 * 服务端按所抓显示器的像素尺寸映射。
 */
object Protocol {
    const val TYPE_FRAME: Byte = 0x01
    const val TYPE_MSG: Byte = 0x02

    const val MODE_MIRROR = "mirror"
    const val MODE_EXTENDED = "extended"

    const val FIT_FIT = "fit"
    const val FIT_STRETCH = "stretch"
    const val FIT_FILL = "fill"

    const val TOUCH_MOUSE = "mouse"
    const val TOUCH_SCROLL = "scroll"
    const val TOUCH_PAN = "pan"

    const val DEFAULT_PORT = 8765
}
