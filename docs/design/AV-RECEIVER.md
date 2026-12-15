# AV Receiver 设计与迁移

> 状态：M1/M2/M3/M4 已实现并通过游戏内验收。AV Receiver 拥有媒体与播放状态，每个接收器持有独立 `CinemaPlayer`/视频纹理/`CinemaAudioEngine`，配对扬声器按 5.1 角色路由；遥控器扫描/远程访问与设备配对菜单已实现。
> 相关文档：[项目规划](../PLANNING.md)、[待办](../TODO.md)、[投影仪 GUI](PROJECTOR-GUI.md)、[指令](../COMMANDS.md)。

## 1. 目标

把“媒体”从全局客户端播放器迁入 **AV Receiver 方块**，让影院信号链变成：

```text
AV Receiver（媒体与播放权威）
  ├─ 本地文件 → FFmpeg 解码 → 视频信号 → Projector（只做光学/灯泡/屏幕）
  └─ 本地文件 → FFmpeg 解码 → 5.1 音频 → Speaker（只做回放）
```

第一版范围：

- 接收器方块 + block entity，可放置、可拆除、可持久化。
- 服务端权威的播放状态：媒体标识、播放/暂停/停止、位置、音量。
- 客户端本地解码代理：每个客户端为自己的接收器实例解码本地文件。
- 视频通过接收器 → 投影仪 → 屏幕的显式链路输出。
- 音频输出支持实体扬声器 5.1 路由；**缺少物理扬声器的声道不创建，不再 fallback 到虚拟 5.1**。
- 纯音频文件（mp3/flac/wav/m4a 等）走同一媒体库/接收器链路，跳过视频解码；不要求配对投影仪。
- 单人 + LAN；服务端不同步媒体文件本体，只同步媒体指纹和播放状态。

非目标（本阶段）：

- 服务端串流媒体、公网媒体服务器。
- 每接收器完全独立的音频硬件设备（共用 Minecraft 设备上的独立 OpenAL context，不是独立声卡）。
- 房间校准、遥控器、远程配对（后续阶段）。
- 4K/HDR 解码本身的改动；沿用现有 `VideoDecoder`/`StreamingAudioDecoder`。

## 2. 职责边界

| 单元 | 拥有 | 不拥有 |
|---|---|---|
| **AV Receiver** | 媒体标识、播放/暂停/seek、A/V 时钟、音量、视频/音频分发 | 光学、屏幕几何、扬声器物理位置 |
| **Projector** | 投掷比、焦距、梯形、亮度、wash、灯泡、屏幕配对 | 文件、解码、播放状态、codec 信息 |
| **Screen** | 投影面几何、逐块 UV/裁剪 | 播放器、媒体 |
| **Speaker** | 接收器分配的声道回放、位置/朝向/电平 | 文件、解码、播放状态 |
| **Seat** | 可乘坐的影院座位装饰 | 媒体、渲染、声场校准或听者参考 |
| **服务端** | 接收器状态、媒体指纹、权限/范围校验、持久化 | 解码、渲染、读取客户端文件 |
| **客户端** | 本地文件解析、FFmpeg 解码、纹理上传、OpenAL 输出 | 权威播放状态 |

关键澄清：**“接收器拥有媒体”是逻辑所有权，不等于服务端解码。**
服务端保存“哪个接收器、播放哪个媒体指纹、处于什么状态”；真正读取本地文件和解码的是每个客户端上的接收器播放代理。投影仪和扬声器永远不直接读文件。

## 3. 方块与数据模型

### 3.1 方块

```text
id: cinema:av_receiver
class: AvReceiverBlock / AvReceiverBlockEntity
```

- 水平朝向可选；接收器不参与光学，朝向只影响模型和后续扬声器配对。
- 创造模式物品栏与屏幕/投影仪同组。
- 空手右键打开接收器 GUI；命令仍可用于调试。
- 拆除时停止播放、清理配对、通知客户端释放纹理。

### 3.2 `AvReceiverBlockEntity` 字段

```text
name              String      自定义设备名称；空 = 未命名
mediaKey          String      媒体库内相对路径；空 = 未选择
mediaSize         long        文件大小，用于本地匹配
mediaSha256       String      完整 SHA-256；异步计算期间可为空
durationSeconds   double      ffprobe 得到的时长；0 = 未知
state             enum        STOPPED / PLAYING / PAUSED
positionSeconds   double      服务端权威播放位置
volumeDb          float       -60..+18 dBFS（0 = 数字满刻度，+18 = 最大增益；旧 `volume` 0..1 在加载时迁移）
muted             boolean
videoTarget       BlockPos    配对的投影仪；空 = 无视频输出
speakerTargets    long[]      线材显式配对的扬声器坐标列表
stateChangedGameTime     long        服务端写入状态时的 game time（NBT key 仍为 stateGameTime）
```

服务端 tick：

- `PLAYING` 时 `positionSeconds += 1/20`，并按 `durationSeconds` 截断。
- 每 20 tick 或状态变化时 `setChanged()` + `sendBlockUpdated()`，让客户端通过原版 block entity 同步拿到最新状态。
- 到达结尾时停在 `durationSeconds`，保持 `PLAYING`（客户端保留最后一帧）；显式 `stop` 才清空。
- `STOPPED` 时位置归零，但保留 `mediaKey`，方便再次播放。

### 3.3 投影仪增加接收器配对

`ProjectorBlockEntity` 增加：

```text
receiverPos       Optional<BlockPos>
```

- 投影仪↔接收器使用影院线材显式配对：投影仪保存 `receiverPos`，接收器保存 `videoTarget`。不再扫描最近的投影仪。
- 投影仪被拆除或接收器被拆除时清空对方引用；区块卸载不会清空链接。
- 屏幕配对同样使用影院线材写入投影仪的 `screenPos`；不再自动寻找前方屏幕（见 PROJECTOR-GUI.md M4）。一块屏幕组记录唯一 `ownerProjector`，第二个投影仪配对会被拒绝；拆除/解除/改配会释放屏幕，旧存档重复占用会自动清理。

## 4. 媒体标识与本地库

### 4.1 媒体库

默认媒体库：

```text
<gameDir>/cinema/media/
开发环境：run/cinema/media/
```

- 外部库由客户端 `cinema/libraries.json` 注册，key 为 `lib/<id>/<相对路径>`；默认库 key 仍为相对路径（例如 `movies/demo.mp4`）。
- 接收器只保存**相对 key**，不保存绝对路径。
- 服务端校验：非空、无 `..`、非绝对路径、分隔符规范化为 `/`。
- 客户端解析时把 key 拼到对应库根目录，并再次校验规范化后仍在根目录内。
- 绝对路径不进入服务端状态，避免 LAN 泄露个人目录，也避免其他客户端无法解析。

### 4.2 媒体指纹

```text
mediaKey + mediaSize + mediaSha256 + durationSeconds
```

- 选择文件时由客户端计算 `size`、`duration`（`ffprobe`）和 SHA-256。
- SHA-256 可能较慢：选择文件时异步计算并缓存；播放前应校验本地文件大小/SHA-256 与接收器记录一致（校验逻辑仍待补）。
- 哈希缓存键：`(path, size, lastModified)`，避免每次播放都重新读整文件。
- 文件缺失时：屏幕保持黑屏，接收器 GUI/命令提示“缺少媒体”，不自动播放同名但内容不同的文件；大小/SHA-256 不匹配的显式校验仍待补。

### 4.3 选择流程

```text
玩家在客户端选择默认库或外部库中的文件
  → 客户端计算 MediaRef（相对路径/大小/时长/哈希）
  → C2S SelectMedia(pos, MediaRef)
  → 服务端校验范围/路径/数值
  → 写入 block entity，state=PLAYING，position=0
  → block entity 同步给附近客户端
  → 每个客户端解析本地文件并启动自己的解码代理
```

## 5. 播放状态机与时钟

### 5.1 状态

```text
STOPPED ──select/play──→ PLAYING ──pause──→ PAUSED
   ↑                        │  ↑              │
   └────────stop────────────┘  └──resume──────┘
```

- `seek` 在 `PLAYING`/`PAUSED` 都可用；更新 `positionSeconds`，客户端重启解码器到新位置。
- `select` 新文件等价于 stop + 设置 MediaRef + play。
- 音量/静音不改变播放状态。

### 5.2 服务端时钟

- 服务端只维护一个粗粒度权威位置，精度 1 tick。
- `stateChangedGameTime` 用于客户端估算当前应有位置：

```text
expected = positionSeconds
         + (state == PLAYING ? (nowGameTime - stateChangedGameTime) / 20.0 : 0)
```

- 服务端不参与音画同步；每个客户端的音频设备时钟仍是本机 A/V 主时钟。

### 5.3 客户端同步与漂移

- 收到状态后计算 `expected`。
- 本地播放位置与 `expected` 偏差超过阈值（建议 0.75 s）才 seek；小偏差不打断音频。
- 暂停/恢复/seek 后允许一次重新对齐；不要每帧比较。
- 客户端音频时钟继续使用 `CinemaAudioEngine.audiblePtsSeconds()`；视频帧选择逻辑不变。
- 新加入的客户端从 `expected` 开始解码，不从头播放。

## 6. 网络与权威

### 6.1 S2C：原版 block entity 同步

当前不新增 S2C 包：

- 服务端每 20 tick / 状态变化时 `sendBlockUpdated`。
- `getUpdateTag` 包含 3.2 的全部字段；`loadAdditional` 在客户端恢复。
- 客户端每 10 tick 扫描附近已加载的接收器 block entity，把状态喂给播放代理。
- 优点：复用现有投影仪同步方式，LAN/专用服务器一致，不引入新包。
- 风险：接收器很多时 block update 频率高；若后续测出问题，再换成专用 `ReceiverState` S2C 包（按接收器/距离订阅）。

### 6.2 C2S：控制包

新增 `AvReceiverControlPayload`（Fabric `CustomPacketPayload`）：

```text
BlockPos avReceiverPos
Action action        SELECT_MEDIA / PLAY / PAUSE / STOP / SEEK / SET_VOLUME_DB / SET_MUTED
String mediaKey
long mediaSize
String mediaSha256
double durationSeconds
double value         seek 秒 / 音量 -60..+18 dBFS / muted 0|1
```

扬声器电平使用独立的 `SpeakerLevelPayload`（receiverPos、speakerPos、levelDb）；服务端校验玩家到接收器的距离、接收器↔扬声器双向链接后写入 `SpeakerBlockEntity.levelDb`。投影仪/接收器/屏幕命名使用 `DeviceNamePayload`（anchorPos、target、name）；屏幕命名以投影仪为操作锚点，写入所有连通屏幕格。

服务端校验：

- 玩家与接收器距离 ≤ 16 格，维度一致。
- 方块仍是 `av_receiver`，block entity 类型正确。
- `mediaKey` 合法（见 4.1）；`mediaSize >= 0`；`durationSeconds >= 0`；`value` 按动作截断。
- 每玩家每 tick 最多处理 1 个控制包；滑块约 200 ms debounce 发送，按钮/Close/Esc 前立即 flush。
- 拒绝时不下发状态；GUI 提示错误并重读 block entity 的权威值。

### 6.3 为什么 GUI 不依赖聊天命令

正式 GUI 不应依赖 `sendCommand`。命令只是调试入口，底层仍走同一个 `AvReceiverControlPayload` 和服务端 setter；GUI 直接复用。

## 7. 视频路由

```text
AvReceiverBlockEntity.videoTarget
  → ProjectorBlockEntity.receiverPos
  → ProjectorOptics（现有屏幕配对/镜头）
  → ScreenBlockEntityRenderer
```

渲染器改动：

- 不再直接取 `CinemaPlayer.active()`。
- 由 `AvReceiverPlaybackManager.playbackFor(projector)` 返回该投影仪对应接收器的播放实例。
- 没有接收器、没有媒体、文件缺失、接收器停止 → 不绘制，屏幕保持黑屏。
- 每个播放实例有自己的 `ResourceLocation` 纹理；`CinemaPlayer.TEXTURE_ID` 从静态常量改为实例字段。
- `WorldRenderEvents.AFTER_ENTITIES` 从 `presentActiveFrame()` 改为遍历所有活跃播放实例 `presentFrames()`。
- 对焦模糊仍由投影仪把 `blurLod` 传给对应播放实例的纹理，不跨接收器共享。

## 8. 音频路由

基础路由：

- 使用 `CinemaAudioEngine` 的六路 5.1 source。
- 引擎由接收器播放代理持有/调度，而不是全局 `CinemaPlayer` 静态持有。
- 每接收器持有自己的 `CinemaAudioEngine`（独立 OpenAL context）；多个接收器可同时播放（M3 已验收）。
- 音量/静音由接收器状态控制引擎总增益。

物理 5.1：

- 接收器按角色把六个声道分配给已配对 Speaker 方块。
- 已把配对扬声器的角色/位置/电平映射到 direct source；FL/FR/FC/LFE/BL/BR 使用物理扬声器位置，听者始终是玩家实际耳朵位置和朝向。**缺少物理扬声器的声道不创建 source，不再回退虚拟 5.1**。
- **不做皇帝位/Seat 听者参考，不做声场校正**：Seat 可右键乘坐，但不影响音频；玩家移动到影院外时仍按真实扬声器方向计算空间定位。
- 箱体类型决定可用角色：落地式/书架式用于 FL/FR/BL/BR，中置用于 FC，低音炮用于 LFE；不合法角色回退 NONE。
- 每个 Speaker 一个 mono source，位置来自方块；接收器只做路由。每只已连接扬声器可在接收器 GUI 调整 `Level`（-60.0..+12.0 dB），接收器输出经 `OutputLimiter` 限制在 -0.3 dBFS。
- Speaker 不做解码，不直接读文件。
- 立体声自动上混已实现：源 ≤2 声道时 FFmpeg 输出 stereo，Java 侧生成 5.1（FL/FR 原样、FC=(L+R)/2、LFE=120 Hz 低通中置、BL/BR=±(L-R)/2）；真实 5.1 源保持六声道解码。5.1 downmix 尚未实现。

### 8.1 未来：可变声道布局 / 天空声道

当前实现固定 6 声道（5.1）。未来规划支持 mono、stereo、2.1、3.1、5.1、7.1、5.1.2、5.1.4、7.1.2、7.1.4 等布局，并新增天空/吸顶音响（吸顶式，向下发声）；详细设计见 [CHANNEL-LAYOUTS.md](CHANNEL-LAYOUTS.md)。

- 源布局与目标布局分离；目标布局由接收器 AUTO/显式选择。
- `CinemaAudioEngine` 从固定 6 source 泛化为按布局动态 source。
- `AudioChunk` 携带布局和声道数；上混/下混为可测试纯函数。
- 7.1 新增 `SL/SR`，天空声道使用 `TFL/TFR/TRL/TRR`。
- 缺失物理声道不创建 source；目标布局小于源布局时下混。
- 天空/吸顶音响属于同一类吸顶式 SpeakerType，安装在天花板并向下发声。

## 9. 客户端播放代理

```text
AvReceiverPlaybackManager
  ├─ Map<ReceiverKey, AvReceiverPlayback>
  ├─ 每 10 tick 从客户端 block entity 同步状态
  ├─ 解析本地媒体库文件
  ├─ 启动/暂停/停止/seek 本地 CinemaPlayer
  └─ 向渲染器提供 textureId/aspect/blur
```

`AvReceiverPlayback` 持有：

```text
receiverPos, mediaKey, state, expectedPosition,
duration, volume, muted, missing, CinemaPlayer player
```

`CinemaPlayer` 的实例化要求（已实现）：

- 纹理 ID 实例化（每播放实例唯一），关闭时释放自己的纹理。
- 增加 `setVolume(float)` / `setMuted(boolean)`。
- 音频引擎由每个接收器播放代理独立持有；不再使用全局共享引擎。
- 保留现有解码线程、有界队列、音频时钟、无音轨墙钟逻辑。

生命周期：

- 世界卸载/断线/客户端停止：关闭所有播放实例，释放纹理。
- 接收器停止/拆除：关闭对应实例。
- 媒体变化：关闭旧实例，按新 MediaRef 新建。
- 资源重载：当前只保证不崩溃；完整恢复仍待处理。

## 10. GUI 规格

定位：**功放前面板 + 设置菜单**，不是文件浏览器。主界面必须一眼回答：当前媒体、音量、视频/音频输出目标、异常状态。投影仪光学设置不进入本 GUI。

> 以下为完整目标规格；M2 已实现四页签、媒体库、播放/音量控制和主要诊断，标为“后续”或“待补”的条目尚未完成。
>
> **2026-11-21 GUI 重构规划**：目标信息架构、布局、组件拆分和分阶段迁移见 [AV-RECEIVER-GUI-REFACTOR.md](AV-RECEIVER-GUI-REFACTOR.md)。目标一级页面为 Home / Media / Speakers / Sound / Information / Setup，默认 Home；纯 GUI 重构，payload 不变。

### 10.1 信息架构

顶部常驻状态栏，中间四个页签，底部常驻播放条：

```text
┌ Cinema AV Receiver ─────────────────────────────┐
│ [媒体] [扬声器] [信号] [设置]                    │
├─────────────────────────────────────────────────┤
│ ▶ 正在播放  movies/demo.mp4                     │
│   00:12:34 / 01:58:20   1080p · H.264 · AAC 5.1 │
│   视频: 投影仪 @ 12,64,-3 ✓   音频: 实体 5.1 5/6 ✓ │
├─────────────────────────────────────────────────┤
│ 本机媒体库  cinema/media/              [刷新]   │
│  📁 movies/                                     │
│  🎬 demo.mp4    1080p · 1:58:20 · H.264/AAC     │
│  🎬 test.mp4    4K HDR · 0:10:00 · HEVC/AAC     │
├─────────────────────────────────────────────────┤
│ [▶/⏸] [■]  [−10s] [====●====] [+10s]            │
│ 音量 [======●====] -12.0 dBFS  [静音]           │
└─────────────────────────────────────────────────┘
```

- **媒体**：选片、媒体库、播放状态。
- **扬声器**：布局、角色、测试音、Level、Ping（距离/分频/混响后续）。
- **信号**：codec、分辨率、丢帧、延迟、指纹等诊断。
- **设置**：媒体库位置、投影仪/扬声器配对状态、默认音量、关于。

### 10.2 常驻状态栏与播放条

状态栏：

- 接收器名称/坐标（多接收器时区分）。
- 状态：停止/播放/暂停。
- 当前媒体相对 key、时间/总时长。
- 三个状态：视频输出（投影仪在线/离线）、音频输出（实体扬声器/无物理扬声器）、媒体文件（本机可用/缺失；指纹不匹配待补）。
- 警告横幅：无投影仪、无音频设备、音频引擎启动失败、LAN 客户端缺文件。

顶部标题栏：

- 接收器 `Receiver` 名称框，改动 debounce 保存；名称用于投影仪状态行和命令诊断。

播放条：

- 播放/暂停、停止、±10 秒、可拖动进度条。
- 拖动结束后 debounce 发送 seek；Close/Esc 前 flush。
- 主音量 -60..+18 dBFS + 静音；滑块与诊断页统一显示 dBFS。0 dBFS 为数字满刻度，+18 dBFS 为接收器允许的最大增益；输出端 `OutputLimiter` 把最终数字混音限制在 -0.3 dBFS，避免硬削波。滑块按 0.5 dB 步进，并在 0.0 dB 附近吸附，方向键同样按 0.5 dB 调整。
- 无媒体/停止/缺文件时按钮禁用并带 tooltip。

### 10.3 媒体页

- 标题“本机媒体库”；默认库为 `cinema/media/`，可添加外部文件夹库。
- 左上角 `Library` 按钮在默认库与外部库之间切换，只显示库内相对路径。
- 文件夹导航、搜索、刷新。
- 条目显示：分辨率、codec、时长、HDR/SDR、音轨格式；缺文件/无法解码的条目标红，指纹不匹配校验待补。
- 选中后显示详情与“播放”。
- SHA-256/时长异步计算，显示“扫描中…”，不阻塞 GUI。
- 不提供系统文件选择器；后续可支持拖入文件复制到媒体库，但首版不做。

### 10.4 扬声器页

- 已连接扬声器列表：自定义名称（未命名时显示角色/箱体/坐标）、`Ping` 定位按钮、`Level` 滑块（-60.0..+12.0 dB，0.5 dB 步进并吸附 0.0 dB）、在线状态；超过可视行数时支持滚轮并显示滚动条（同一角色允许多只扬声器链接，L2a 起每只都获得独立 direct source 并同时出声；反射与 late bus 也按每只扬声器生成）。方向键同样按 0.5 dB 调整，且每次按键立即保存。**重构后 Level 移到 Sound 页，Speakers 页保留设备/Ping/Access。**
- 悬停扬声器行显示完整信息：名称、角色、箱体、方块坐标、与接收器距离、当前 Level。
- `Ping` 在扬声器方块位置播放定位音，并生成约 8 秒粒子光柱；用于区分外观相同的多只扬声器。
- 链接已参与音频路由：配对扬声器的角色/位置/电平映射到对应声道；**缺少物理扬声器的声道不创建 source**。听者使用玩家实际位置/朝向，不使用 Seat/皇帝位或声场校正。
- 角色分配只显示合法项：中置仅 `FC`，低音炮仅 `LFE`，落地式/书架式仅 `NONE/FL/FR/BL/BR`。
- 单只/全部测试音（后续）。
- 每声道电平已实现；距离/延迟、LFE 分频、聆听模式（5.1 直通/立体声下混/上混）后续。
- 房间声学/混响不进入接收器 GUI；`lateReverb` 等继续在 Mod Menu（A4 已取消）。
- 无物理扬声器时明确显示“无物理扬声器”，不再创建虚拟 5.1。
- 房间声学/早期反射/晚期混响的计算、限制与分阶段见 [AUDIO-ACOUSTICS.md](../acoustics/reference/AUDIO-ACOUSTICS.md)；扬声器指向性计划使用 Spinorama 实测 H/V SPL。Speakers/Sound 页只放设备、电平、校准和诊断，不在这里做 DSP 细节，也不放声学开关。

### 10.5 信号/诊断页

- 媒体指纹、文件大小、校验结果（校验逻辑待补）。
- 视频：源分辨率、codec、fps、HDR 元数据、解码 fps、丢帧。
- 音频：采样率、声道数、缓冲延迟、音画偏差。
- 状态同步时间、LAN 角色、硬件解码/软件回退状态。
- 只做展示，不把解码参数做成主界面控件。

### 10.6 设置页

> 重构后 Setup 采用 master-detail 分类（Inputs / Audio / Video / Speakers / General；Network 有数据后再出现），详见 [AV-RECEIVER-GUI-REFACTOR.md](AV-RECEIVER-GUI-REFACTOR.md) §3.4。下列条目先按现有功能映射，未实现的后端不伪造控件。

- 默认媒体库只读显示 `cinema/media/`。
- **外部媒体库**：输入文件夹绝对路径 → Add library；列表可选中/Remove library（只删注册，不删文件）。
- 投影仪/扬声器配对状态（只读；当前连接由影院线材修改）。
- 支持通过遥控器扫描面板远程打开接收器/投影仪/扬声器 GUI；设备配对仍在接收器/投影仪配对菜单中完成，线材保留为近距物理配对 fallback。
- 默认音量/最大音量。
- 重新扫描设备。
- 关于/版本。
- LAN 控制权限（M5）。

### 10.7 明确不放入

- 对焦、梯形、投掷比、亮度、wash、灯泡、风扇（投影仪 GUI）。
- 屏幕配对/屏幕几何（投影仪管理）。
- 绝对路径、系统文件浏览器。
- 与扬声器 GUI 角色选择重复的“下一角色”按钮；角色在扬声器 GUI 内分配，不再用右键循环。
- 声学总开关、房间预设、反射阶数、重扫、early/late gain、limiter 设置。A4 接收器声学集成已取消（2026-11-21）；这些继续留在 Mod Menu。接收器 GUI 只显示 limiter 的只读状态。

### 10.8 实现约束

- 媒体库由客户端扫描；服务端不读客户端文件。默认库 key 为相对路径，外部库 key 为 `lib/<id>/<相对路径>`；绝对路径只留在客户端 `cinema/libraries.json`。选片时客户端上传 key、大小、SHA-256、时长；接收器只存元数据。
- GUI 控件走 `AvReceiverControlPayload` C2S；服务端校验距离/方块/路径/数值。
- 媒体列表、哈希、时长不得在渲染线程同步执行。
- 支持 GUI scale 1..4、键盘操作、tooltip、禁用态；文本走 lang。
- Done/Cancel 已取消：改动即保存；Close/Esc 关闭并 flush 正在拖动的 seek/volume。

## 11. 分阶段实现

| 阶段 | 内容 | 验收 |
|---|---|---|
| M0 | 本文设计、决策确认 | 文档评审通过 |
| M1 | 接收器方块/状态/控制包/客户端代理/视频路由/命令 | 单机放置接收器+投影仪+屏幕，能播放/暂停/seek/停止；拆接收器画面消失 |
| M2 | 接收器 GUI（媒体/扬声器/信号/设置）、媒体库列表、SHA-256/时长、缺文件 UI | GUI 内完成选片与播放；LAN 客户端同文件可播 |
| M3 | 每接收器独立播放实例/纹理/音频引擎 | 两个接收器可独立播放（已实现并验收） |
| M4 | Speaker 方块、5.1 路由、每扬声器电平、dBFS 音量 | 六只扬声器按角色出声、电平可调、玩家在影院内外定位正确（已实现并验收；A2g 后主音量上限 +18 dBFS、Level 上限 +12 dB，输出限幅 -0.3 dBFS） |
| M5 | LAN 状态硬化、资源重载、遥控器/远程配对、长片测试 | 专用服务器/两小时长片通过；观众席可远程控制与配对 |
| M6 | GUI 重构（G1–G4）：Home/Now Playing、六页 IA、常驻 header/footer、响应式、键盘/tooltip | 现有功能零回归；GUI scale 1–4 可用；4K/BSL 无卡顿；详见 [AV-RECEIVER-GUI-REFACTOR.md](AV-RECEIVER-GUI-REFACTOR.md) |

M1 已完成并通过游戏内验收：

- 固定媒体库 `<game>/cinema/media/` + 相对 key；客户端异步计算 SHA-256/时长。
- `AvReceiverControlPayload`（C2S）统一处理选片/播放/暂停/停止/seek/音量/静音；投影仪由影院线材显式配对。
- 客户端 `AvReceiverPlaybackManager` 每 10 tick 同步附近接收器；视频经 `ProjectorOptics` 路由到屏幕。M3 起每个接收器使用自己的 OpenAL 5.1 context。
- 接收器每 20 tick 校验显式投影仪链接；自动配对/`/cinema_link` 已取消（2026-11-04）。
- M3 已拆每接收器独立播放器/纹理/音频引擎；第二个接收器不再被拒绝，已通过游戏内验收。
- 缺文件时屏幕黑屏、命令/日志提示，不崩溃；拆接收器/投影仪/屏幕均能停止或恢复。

M2 已完成并通过游戏内验收：

- 接收器 GUI：Media / Speakers / Signal / Settings 四页签；媒体列表、播放控制、音量/静音、诊断与设置。
- 外部媒体库：`cinema/libraries.json` 保存客户端本地库；外部库 key 为 `lib/<id>/<相对路径>`；Settings 可添加/移除/选择库，Media 页 `Library` 按钮切换。
- GUI 修复：长文本省略号、tooltip 自动换行、Settings 紧凑布局与库列表滚动、seek/音量滑块 pending、ESC 暂停同步、文字图层正确。
- 记住上次使用的库与文件夹（当前游戏会话内）。
- 4K HEVC 启动慢时不再被漂移检测反复重启；首帧显示后记录一次启动偏差继续播放。

## 12. 代码迁移步骤（M1 历史记录）

1. 注册 `av_receiver` 方块/物品/block entity，加入创造模式物品栏。
2. `ProjectorBlockEntity` 增加 `receiverPos` 持久化/同步/清理。
3. 新增 `AvReceiverControlPayload`（C2S）及服务端 handler；服务端 setter 统一做范围/路径校验。
4. `CinemaPlayer` 纹理 ID 实例化、音量/静音接口、音频引擎注入。
5. 新增客户端 `AvReceiverPlaybackManager` / `AvReceiverPlayback`，每 10 tick 扫描附近接收器。
6. `ScreenBlockEntityRenderer` 改为从播放管理器取对应接收器的播放实例。
7. `CinemaClient` 的 `/cinema_play` 等命令改为操作最近接收器；迁移期兼容入口已在 M2 后删除。
8. 更新 `docs/COMMANDS.md`、`docs/TODO.md`、`docs/HANDOFF.md`，补充手动测试步骤。

## 13. 测试清单

- 单机：放置接收器/投影仪/屏幕，选择媒体，播放/暂停/恢复/seek/停止。
- 拆接收器：画面立即消失、音频停止；重新放置后可重新选片。
- 拆投影仪：接收器仍在播放，但无视频输出；重新配对后恢复。
- 拆屏幕：无画面；屏幕恢复后重新投影。
- 缺文件：屏幕黑屏，命令/GUI 提示；不崩溃。
- 指纹不匹配（待校验逻辑实现后）：拒绝播放或明确警告，不静默播放错误文件。
- LAN：主机选片，客户端有同文件时同步播放；客户端缺文件时提示。
- 两个接收器：M3 每接收器独立播放器/纹理/音频引擎；同时播放、暂停、seek、音量互不影响（已验收）。
- M4：六只已配对扬声器分别设置 FL/FR/FC/LFE/BL/BR，确认声音来自对应物理位置；每只扬声器 `Level` 可调且上限 +12 dB；主音量显示 dBFS 且上限 +18 dB；输出限幅 -0.3 dBFS（远距离电平、限幅指示、`AL_FORMAT_MONO16` 16-bit 回退、多接收器同时播放均已通过游戏内验收）；玩家走进/走出影院时空间定位仍正确；Seat 可右键乘坐但不影响音频；**缺少物理扬声器的声道不创建（不再虚拟 5.1 fallback）**。
- 资源重载、世界卸载、断线重连：无纹理/线程泄漏。
- 4K60/HDR：接收器链路不改变现有解码性能；记录丢帧。
- GUI scale 1/2/3/4、键盘操作、Esc/Close 语义。
- 与 Sodium/Iris/BSL 同时运行不崩溃。

## 14. 决策记录

1. **媒体库位置**：默认 `<gameDir>/cinema/media/`；外部库由客户端 `cinema/libraries.json` 注册，绝对路径不进入方块实体或网络包。
2. **`/cinema_play`**：操作最近的接收器（服务端控制距离 16 格），参数为媒体库 key 或库内路径。
3. **配对**：影院线材显式配对，支持投影仪↔屏幕、接收器↔投影仪、接收器↔扬声器；不再自动配最近设备。
4. **状态同步**：使用原版 block entity 更新；暂无专用 `ReceiverState` S2C 包。
5. **多接收器**：每个接收器独立播放器/纹理/OpenAL context，可同时播放。
6. **外部库 key**：`lib/<id>/<相对路径>`；LAN 客户端需要配置同名外部库才能解析同一 key。
