<p align="center">
  <img src="docs/banner.png" alt="TouchMonitor —— 把安卓设备变成电脑的触屏显示器" width="100%">
</p>

<h1 align="center">TouchMonitor · 安卓触屏显示器</h1>

<p align="center">
把一台旧安卓设备变成电脑的<b>触屏显示器</b>。<br>
既能远程控制原屏幕，也能当成第二块扩展屏。
</p>

<p align="center">
  <img alt="License" src="https://img.shields.io/badge/license-GPL--3.0-blue">
  <img alt="Android" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84">
  <img alt="ABI" src="https://img.shields.io/badge/ABI-32--bit%20armeabi--v7a-orange">
  <img alt="Python" src="https://img.shields.io/badge/server-Python%203.9%2B-3776AB">
</p>

---

## 这是什么

安卓端（32 位 / Android 8.0+ / 800×480）显示画面并接收触控，电脑端把屏幕推过来、把触控注回去。
两个零第三方依赖的部件：一个 Kotlin 安卓 App（APK 不到 1 MB），一个 Python 服务端。

| 模式 | 作用 |
| --- | --- |
| **控制原显示器** | 镜像电脑主屏，在安卓屏上点按、拖拽、滚轮、打字，等于远程操作原显示器 |
| **第二显示屏** | 抓取电脑的第二块显示器（或虚拟显示器），安卓设备成为电脑的第二块扩展屏 |

顶部**下拉并长按**打开菜单，切换模式、改画质、调缩放、发按键。

---

## 目录结构

```
TouchMonitor/
├── android/           安卓 App（Kotlin，零第三方依赖）
│   └── app/src/main/  源码 + 资源 + 各密度启动图标
├── server/            电脑端服务（Python）
│   ├── server.py      抓屏 / 推流 / 键鼠注入 / 鼠标指针
│   ├── cursor.py      从 Windows 取鼠标指针位图
│   ├── run.bat        一键装依赖并启动
│   ├── smoke_test.py  协议端到端自测
│   ├── hostile_test.py  离谱参数容错自测
│   ├── soak_test.py   长跑停滞自测
│   └── verify_input.py  鼠标坐标映射校验
├── second-screen/     虚拟第二屏一键脚本（usbmmidd）
│   └── setup.ps1
├── docs/              图标源文件（SVG + PNG）
├── LICENSE            GPL-3.0
└── README.md
```

---

## 一、装电脑端

需要 Python 3.9+（Windows）。

```powershell
cd server
python -m venv .venv
.venv\Scripts\python -m pip install -r requirements.txt
.venv\Scripts\python server.py --list        # 先看一眼显示器编号
```

或者直接双击 `server\run.bat`。

启动后终端会打印**局域网地址**，安卓端就填这个：

```
[21:07:24] 监听 0.0.0.0:8765
[21:07:24]   安卓端填这个地址：192.168.1.32
[21:07:24] 镜像源：<Source 显示器 #1 1920x1080 ...>
```

常用参数：

```bash
python server.py                                   # 镜像主屏（显示器 #1）
python server.py --display 2                       # 镜像第二块显示器
python server.py --port 9000                       # 换端口
python server.py --extended-source region:800x480+1120+0
python server.py --osk TabTip.exe                  # 系统软键盘换成触摸键盘
```

> 如果 Windows 防火墙弹窗，勾「专用网络」并允许。

---

## 二、装安卓端

产物：`android/app/build/outputs/apk/debug/app-debug.apk`

```powershell
cd android
# 本机已有 Gradle 8.9 缓存，直接调：
& "$env:USERPROFILE\.gradle\wrapper\dists\gradle-8.9-bin\78qddjpeqn5v6yec3xb8kv9ca\gradle-8.9\bin\gradle.bat" :app:assembleDebug
```

安装：

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

或者把 APK 拷到设备上直接安装（需要打开「未知来源」）。

### 为什么是「32 位」

- `abiFilters = ["armeabi-v7a"]`
- 整个工程**没有任何 native 代码**，APK 里不含 `.so`，所以在纯 32 位的老安卓 8 车机 / 平板上直接能跑
- minSdk 26（Android 8.0），targetSdk 28（避开新版本行为变更对老 ROM 的干扰）
- 布局按 **800×480 像素**设计。App 启动时把密度强制成 160dpi（1dp = 1px），
  不管厂商上报什么 dpi，排版都精确对齐 800×480

---

## 三、连上

1. 安卓端打开 App，菜单会自动弹出
2. 「连接」一栏填电脑的局域网 IP，端口默认 `8765`
3. 点**连接**

### 顶部下拉长按手势

菜单收起后，从屏幕**顶边往下拖约 30px，然后保持不动约 0.5 秒**，菜单就会落下。
顶边中间有一条细横杠是提示把手。

- 顶栏上**快速点一下** = 普通点击，照常传给电脑（不会误触）
- 未完成手势的拖拽会被吃掉，不会误操作电脑

**返回键**不会退出 App：菜单开着就收菜单，键盘开着就收键盘，否则打开菜单。

---

## 四、触控操作

| 手势 | 鼠标模式 | 滚动模式 | 平移模式 |
| --- | --- | --- | --- |
| 单指按住拖动 | 左键拖拽 | 滚轮 | 移动缩放后的视野 |
| 单指快速点一下 | 左键单击 | 左键单击 | 左键单击 |
| 双指拖动 | 未缩放时=滚轮；缩放后=平移视野 | — | — |
| 双指快速点一下 | **右键** | **右键** | **右键** |

菜单里还有：`右键`（下一次单击转成右键）、`键盘`（底部输入条，支持中文输入法）、
`系统键盘`（开/关 Windows 自带的 osk.exe 屏幕键盘）。

常用按键直接给了按钮：`Esc` `Tab` `Enter` `退格` `Win` `任务管理器` `Alt+Tab`。

### 鼠标指针

`mss` 走 GDI `BitBlt` 抓屏，**抓进来的帧里本来没有鼠标指针**，不加处理就是盲操。
所以服务端用 `GetCursorInfo` + `GetIconInfo` 单独把指针位置和真实光标位图推给安卓端，
由安卓端叠在画面上画：

- 位置是归一化坐标，经过同一套 `srcRect → dstRect` 映射，缩放/适应/填充/平移下都指得准
- 指针会被放大到**至少 26px 高**，否则 1920→800 缩放后一个 32px 光标只剩 13px，小屏上看不见
- 形状用 Windows 的真实光标（箭头 / I 形 / 手型 / 十字…），只在形状变化时推一次 PNG
- 取不到位图时退回内置箭头

### 关于打字

- **中文用「键盘」**：底部输入条走输入法，文字通过网络发给电脑，服务端用
  `SendInput` 的 UNICODE 通道注入，中文、日文、emoji 都能打
- **符号和快捷键用「系统键盘」**：直接调起 Windows 的 `osk.exe`，它会出现在镜像画面里，点它就行
- 两个都留着，按需选用

---

## 五、两种模式的差异

### 控制原显示器（默认）

服务端抓 `--display`（默认 `display:1`，主屏），安卓端显示并控制它。
16:9 的主屏显示在 5:3 的 800×480 屏上会**上下留黑边**（「适应」），
想铺满可以切「填充」（裁掉左右）或「拉伸」（变形铺满）。
文字太小就用「缩放」按钮放大，放大后用「平移」模式移动视野。

### 第二显示屏

服务端抓 `--extended-source`（默认 `display:2`）。**这需要电脑上真的存在第二块显示器**，三种来源：

1. **真的接了第二块显示器** —— 直接就能用，零配置
2. **虚拟显示器（推荐，已实测）** —— 用 Amyuni 的 `usbmmidd` 造一块，**微软 WHQL 兼容性签名**，
   是 UMDF 用户态驱动不是内核驱动，可随时卸载：

   ```powershell
   # 1) 下载 https://www.amyuni.com/downloads/usbmmidd_v2.zip 解压到纯英文路径
   # 2) 管理员执行
   cd C:\usbmmidd\usbmmidd_v2
   deviceinstaller64 install usbmmidd.inf usbmmidd
   deviceinstaller64 enableidd 1
   DisplaySwitch.exe /extend
   ```

   装完会多出一块「USB Mobile Monitor」显示器。**注意两点**：

   - 驱动安装时 INF 的 `AddReg` 会把 `...\WUDF\Services\usbmmIdd\Parameters\Monitors`
     这个分辨率列表覆盖掉，所以要**装完之后**再写注册表，格式是 `"宽,高"`（REG_SZ）：

     ```powershell
     $k = 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\WUDF\Services\usbmmIdd\Parameters\Monitors'
     New-ItemProperty -Path $k -Name '0' -Value '800,480' -PropertyType String -Force
     (Get-Item $k).SetValue('', '800,480')   # (Default) = 默认分辨率
     deviceinstaller64 enableidd 0            # 重启虚拟屏让它读新列表
     deviceinstaller64 enableidd 1
     ```

   - 写完列表还要**显式切一次分辨率**（Windows 会记住上次的值，不自动换）。
     完整脚本见 `second-screen/setup.ps1`。

   设成 800×480 后 Windows 会按那块屏的 DPI 单独排版，文字大小正好贴合安卓面板，
   不用再缩放。卸载：`deviceinstaller64 stop usbmmidd` + `deviceinstaller64 remove usbmmid`。

3. **无驱兜底：区域屏** —— 在主屏上划一块区域当第二屏，不需要任何驱动：

   ```bash
   python server.py --extended-source region:800x480+1120+0
   ```

   这会在主屏 (1120, 0) 处取一块 800×480 的区域推给安卓端。
   你把要放在「第二屏」的窗口拖到那个位置即可。它不是操作系统级的扩展桌面
   （窗口不能跨屏、不能用 Win+Shift+方向键移过去），但**不需要装任何驱动**，立刻可用。

切到「第二显示屏」时如果没找到显示器，安卓端状态栏会显示具体原因和建议命令。

---

## 六、协议

单条 TCP 连接，帧格式 `[u8 type][u32 big-endian 长度][负载]`：

| type | 负载 | 方向 |
| --- | --- | --- |
| `0x01` | JPEG 图像 | 服务端 → 客户端 |
| `0x02` | UTF-8 JSON | 双向 |

JSON 里的坐标一律是**归一化的 0..1**，服务端按所抓区域映射成像素，所以任意分辨率都能对准。

主要消息：

```jsonc
// 客户端 -> 服务端
{"t":"hello","mode":"mirror","vw":800,"vh":480,"quality":70,"fps":20}
{"t":"config","mode":"extended","quality":55,"fps":15}
{"t":"mouse","a":"down","b":"left","x":0.42,"y":0.31}
{"t":"scroll","dx":0,"dy":-2}
{"t":"click","b":"right"}
{"t":"key","a":"tap","k":"enter"}
{"t":"hotkey","k":"ctrl+shift+esc"}
{"t":"text","s":"你好"}
{"t":"osk"}

// 服务端 -> 客户端
{"t":"welcome","displays":[{"i":1,"w":1920,"h":1080,"primary":true}],"active":1}
{"t":"status","fps":18.2,"kbps":820,"w":1920,"h":1080}
{"t":"cursor","x":0.42,"y":0.31,"visible":true,"w":12,"h":19,"hx":0,"hy":0,"png":"<base64>"}
{"t":"error","msg":"未找到显示器 #2 …"}
```

`cursor` 里的 `x/y` 是归一化到所抓显示器的坐标（和鼠标输入同一坐标系）。
`w/h/hx/hy/png` 只在光标形状变化时带上，客户端缓存后只更新位置。

服务端是**多客户端**的：可以同时连好几台安卓设备，各自独立抓帧；
鼠标键盘注入做了串行化，不会互相踩。

---

## 七、自测

```powershell
cd server
.venv\Scripts\python smoke_test.py     # 协议握手/收帧/ping/模式切换/热更新
.venv\Scripts\python hostile_test.py   # 离谱参数（quality=200、vw=0…）不能杀线程
.venv\Scripts\python soak_test.py 150  # 长跑盯「画面停滞」
.venv\Scripts\python verify_input.py extended   # 校验第二屏的鼠标坐标映射
```

`soak_test` 和 `hostile_test` 都不会注入任何鼠标键盘事件。

### 「连久了画面突然冻住，但鼠标还能用」

这是**抓帧/解码线程死了而输入线程还活着**的典型症状：两条通道是独立的，
视频线程一挂，客户端这边完全静默，只有画面停在最后一帧。

三处原因都已修掉：

1. **服务端** `capture_loop` 里只有 `sct.grab` 被 `try` 包住，
   `Image.frombytes` / `fit` / `save` 任何一个抛异常（例如客户端传来
   `quality=200` 或 `vw=0`）都会让线程整个退出。
   现在每一帧都裹在 `try` 里并带重试，参数也一律夹到合法区间。
2. **服务端** `resolve()` 原来**每帧 new 一个 mss 实例**，长时间跑会耗尽 GDI 句柄。
   现在走 2 秒缓存的显示器快照。
3. **安卓端** 解码线程的 `onFrame` 抛异常同样会杀线程，已改成单帧容错。

另外 App 现在会在画面停滞超过 3 秒时于右上角标红提示「画面已停滞 N 秒」，
不会再出现「看着是正常画面其实在死等」的情况。

---

## 八、常见问题

**连不上**
- 电脑和安卓是否在同一个网段？手机连的 Wi-Fi 和电脑连的网线可能不在一个网
- `server.py --list` 能跑通说明服务端没问题，那就是地址/防火墙
- 端口默认 8765，`--port` 改过的话安卓端也要改

**画面卡 / 延迟大**
- 菜单里把「帧率」调低、「画质」调低
- 2.4G Wi-Fi 拥挤时尤其明显，尽量 5G 或有线
- 800×480 下画质 70、帧率 20 大约 800kbps

**点不准**
- 确认「画面」选的是「适应」而不是「拉伸」
- 缩放 > 1x 时要先用「平移」模式把视野移到目标上

**第二屏模式提示没有显示器**
- 看「五、两种模式的差异」，用 `region:` 兜底或者装虚拟显示器驱动

**Ctrl+Alt+Del**
- Windows 不允许用户态程序合成这个组合键，所以菜单里给的是**任务管理器**（Ctrl+Shift+Esc），
  大部分场景够用；真要 Ctrl+Alt+Del 得在物理键盘上按

---

## 九、构建说明

- **零第三方依赖**：只用 `android.jar` + Kotlin 标准库。APK 不到 1 MB，不用拉 Compose/OkHttp
- Gradle 8.9 / AGP 8.7.3 / Kotlin 2.1.0 / compileSdk 35（和 MiMoApp 同版本，复用本机缓存）
- 仓库走腾讯云镜像，不需要科学上网
- release 构建复用 debug 签名，`assembleRelease` 出来的 APK 也能直接装；
  要正式签名就在 `android/app/build.gradle.kts` 里配 `signingConfigs`

---

## 十、协议摘要

单条 TCP 连接，帧格式 `[u8 type][u32 big-endian 长度][负载]`：

| type | 负载 | 方向 |
| --- | --- | --- |
| `0x01` | JPEG 图像 | 服务端 → 客户端 |
| `0x02` | UTF-8 JSON | 双向 |

JSON 里的坐标一律是**归一化的 0..1**，服务端按所抓区域映射成像素，所以任意分辨率都能对准。
服务端是**多客户端**的：可以同时连好几台安卓设备，各自独立抓帧；鼠标键盘注入做了串行化。
完整消息列表见上文「协议」小节。

---

## 开源协议

本项目采用 **GPL-3.0** 开源，详见 [`LICENSE`](LICENSE)。

简单说：你可以自由地使用、修改、再分发这个项目，但**如果你分发基于它的衍生作品（含编译产物），
也必须以 GPL-3.0 开源、并且带上完整的对应源码**。不提供任何担保。

```
TouchMonitor — 把安卓设备变成电脑的触屏显示器
Copyright (C) 2026  TouchMonitor contributors

This program is free software: you can redistribute it and/or modify
it under the terms of the GNU General Public License as published by
the Free Software Foundation, either version 3 of the License, or
(at your option) any later version.

This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
GNU General Public License for more details.

You should have received a copy of the GNU General Public License
along with this program.  If not, see <https://www.gnu.org/licenses/>.
```

### 第三方组件

安卓端和电脑端都**没有任何第三方依赖**（只用 `android.jar` + Kotlin 标准库 /
Python 标准库 + `mss` + `Pillow` + `pynput`，均为 BSD/MIT 协议）。
`second-screen/` 里引用的 `usbmmidd` 是 Amyuni 的独立软件，**不随本项目分发**，
需要你自己从 <https://www.amyuni.com/downloads/usbmmidd_v2.zip> 获取，其版权归原 Amyuni Technologies 所有。
