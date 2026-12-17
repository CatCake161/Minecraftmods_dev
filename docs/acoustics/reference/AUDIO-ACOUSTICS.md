# 影院音频计算与房间声学设计

> **参考文档（A1–A3 历史实现/rationale），不是当前 R1–R5 状态。**
> 当前声学入口：[../../README.md](../../README.md)；
> R0–R4 见 [../ACOUSTIC-REFACTOR-PLAN.md](../ACOUSTIC-REFACTOR-PLAN.md) 与
> [../R4-HF-2026-12-03.md](../stages/R4-HF-2026-12-03.md)；R5 见
> [../R5-ACOUSTIC-OVERHAUL.md](../R5-ACOUSTIC-OVERHAUL.md)。
>
> **当前状态补充（2026-12-16）**：带日期章节保留 A1–A3 历史记录。当前 `lateReverb` 与
> `rayTracing` 默认开启（配置版本 9）；`MinecraftOpenAl` 由客户端线程 `refresh()` 通过
> `OpenAlDeviceTracker` 发布不可变设备快照与 generation，音频线程按 `OpenAlDevicePlan`
> 在设备或 SoundEngine 库变化时重建/回退设备。历史类名 `AcousticRoom`、`RoomDetector`、
> `RoomFloodFill`、`ReflectionSurfaceMerger`、`RoomAcousticSnapshot` 已移除，当前实现见
> `docs/design/ARCHITECTURE.md`。
>
> **分支策略（2026-11-04）**：声学模拟的全部原型与实验代码在 `acoustic-simulation` 分支开发；
> `main` 只保留已稳定、已验收的接口与文档。未经游戏内听感验收的 EFX/早期反射/Spinorama
> 实验代码不得直接合并回 `main`。
>
> **协作规则（2026-11-06）**：`acoustic-simulation` 分支下的所有开发、代码实现和细节处理必须如实向用户汇报，
> 由用户判断是否合理；不得自行决定声学行为、默认值或“听起来差不多”的近似。
>
> **已确认决策（2026-11-06，2026-11-07 修订）**：
> - A2 直达声距离衰减由 Java 计算：自由场振幅 `1 / max(r, 1 m)`；OpenAL 距离模型设为 `AL_NONE`，避免双重衰减。
> - **声学世界尺度（2026-11-12）**：Mod Menu `Audio` 页 `World scale` 可设 **0.25–2.00 m/block**（默认 1.00，步进 0.05）。所有声学公式中的“米”都通过 `AcousticScale` 从方块单位换算；方块几何、渲染、投影光学和反射发现容差（0.10 m 平面合并、1.5 m 迟滞、16 m/±8 m fallback 等）仍按方块单位，不随尺度缩放。尺度变化会使 `AcousticScene` 和反射/晚期缓存失效。本文其余“m”除特别说明外均指换算后的声学米。
> - 空气吸收使用 ISO 9613-1，频率相关，作用于直达声；开关/温度/湿度放 Mod Menu（客户端）。
> - 遮挡对直达声做路径扫描，产生宽带衰减 + 低通；低通、空气吸收和指向性一起合并进单个 **4096-tap 直达 FIR**。
> - 早期反射采用独立 OpenAL source（方案 C）：每个 tap 一个 source，位置为镜像源；不按 5.1 声道混入直达声道。
>   A2b 几何/可见性/反射 source 播放已实现并通过游戏内听感验收；距离同样由 Java 按 `1/max(L,1)` 计算
>   （context 已使用 `AL_NONE`），OpenAL 只负责声像。
> - 早反 gain 放 Mod Menu，仅调试用，默认 0 dB。
> - 指向性计算方法已定：直达声使用单个 **4096-tap** 最小相位 FIR，包含 on-axis、指向性、空气吸收和遮挡低通；
>   反射路径使用独立 **4096-tap** 最小相位 FIR，加入材质三频带和遮挡低通；一阶反射保持全频带，不做 Schroeder 滤波（A2c-R，见 7.3.1）。
>
> 状态（2026-11-08）：**A2 直达声已通过游戏内听感验收**——Java 距离衰减、ISO 9613-1 空气吸收、遮挡低通/衰减、
> 4096-tap 联合 FIR、Mod Menu 配置和 `/cinema_acoustics` 诊断已接入；距离/空气/遮挡/配置 UI 均已确认。
> **A2b 已通过游戏内听感验收**：镜面发现、镜像源几何、R 处墙面验证、两段可见性、32 source 池/延迟播放均确认可用。
> **A2c-R 已重构并通过游戏内 A/B（2026-11-14）**：直达声与反射声共用 `CommonAcousticFirProfile/Designer`；反射 4096-tap FIR 包含 on-axis、指向性、
> 空气、材质和遮挡低通；反射路径不再使用材质/遮挡 biquad 或 `trimGain()`，一阶反射不再受 Schroeder 频率限制。直达单 FIR 与反射 4096-tap 全频带 FIR 听感一致，材质/遮挡/空气/参考频率语义均正常。
> **A3 晚期场（2026-11-12 修订，2026-11-14 验收）**：FDN 晚期混响已彻底删除——2026-11-08 听感验收不通过（高频“沙沙”、低频不足、音色不平衡），且几何 late bus 已取代其职责。现在晚期场只由几何 `LateReflectionBus` 生成：order-2/3/4 路径、动态 wet 点（物理扬声器 + 1/2/3/4 阶 ghost，上限 24）、VBAP、LFE 作为源声道参与；房间常数校准只保留 `sourceGainDb = 20·log10(2/√R)`，不再叠加用户 trim，删除 RT60/pre-delay/DC 高通/阻尼等 FDN DSP。**几何晚期总线已通过游戏内验收**（含 VBAP 方向/权重、LFE 参与、动态 source、CPU）；默认 `lateReverb=false`，低频模态/SBIR 归 A5。UI 按阶数表述：Order 1 始终参与，Order 2-4 由开关控制。
> **2026-11-09 LFE 修正 / 2026-11-21 wet 点布局**：LFE 已接入全部几何路径（一阶/二阶/三阶/四阶）与 premium/lazy 分类；LFE 作为 late bus 的输入源声道参与，并且现在有一个**专用 LFE wet 点**：只接收 `scatter:3` 聚合，不参与方向性 VBAP，上传前做约 120 Hz 二阶低通。最终架构为 Premium 独立 `ReflectionSource` + Lazy `LateReflectionBus`（VBAP + 物理/ghost 动态点 + 专用 LFE send），详见 7.5。
> **2026-11-09 房间感知几何延迟（方案 A）**：固定 160 ms 上限会在大型房间截断有效的 order-3/4 路径。现改为按房间对角线逐阶计算上限：`min((order + 1) · roomDiagonal / 343, historySafe)`（**2026-11-14 起删除 1.30 s 硬上限**）；48 m 立方房间 order-2/3/4 上限约为 727/970/1212 ms。raw history 与 late bus history 均为 **262144 frame**，`historySafe ≈ 5.419 s`；一阶、order-2、fast order-3、deep order-4 和 `/cinema_acoustics paths` 全部使用同一预算，超限路径丢弃并记录 `delayRejected`。premium per-tap 的 order-2/3 仍限制在 150 ms 内使用完整 FIR，更长路径进入 late bus（无 per-tap FIR，只有 delay/gain/damping/VBAP）。
**2026-11-09 低音炮声学**：反射 FIR 改为 **4096 taps**；内置/未测量低音炮按 sealed（二阶 Butterworth、内置 30 Hz）/ported（四阶 Butterworth、内置 20 Hz）生成解析响应，measured profile 跳过解析模型；手动 Low/High（10–1000 Hz）用二阶 Butterworth 高通/低通实际带限，低音炮 FIR/源增益参考 `sqrt(low*high)`。lazy late bus 没有 per-tap FIR，LFE 的 late-bus 内容不受低音炮带限约束（已知限制）。
> 相关文档：[项目规划](../../PLANNING.md)、[待办](../../TODO.md)、[AV Receiver](../../design/AV-RECEIVER.md)、[指令](../../COMMANDS.md)。

## 1. 目标与边界

目标：

- 在现有 5.1 回放上加入**客户端本地**的房间声学层：直达声距离/空气吸收/指向性/遮挡、一阶早期反射、晚期混响。
- 保持接收器对媒体/播放状态的权威；声学计算不改变播放位置、音画时钟或服务端状态。
- 可开关、可调试、可回退：没有 EFX、没有扬声器方块时仍能正常播放；Seat 不参与声学，只作可乘坐装饰。
- 在 M4 扬声器 5.1 路由之上提供声学数据接口；听者始终是玩家实际耳朵位置/朝向，不做皇帝位或固定监听点。

非目标：

- 不做完整波动声学、全阶路径追踪、衍射/边缘绕射、HRTF、房间模态求解。
- 不做服务端解码或服务端声学计算。
- 不把音频设置放进投影仪 GUI；声学属于 AV Receiver / Speaker 侧。
- 首版不追求“测量级”还原，只追求方向、距离、衰减和空间感合理。

## 2. 共享对话的要点

参考的 DeepSeek 对话主要讨论 OpenAL EFX 中 EAXReverb 的内部实现，以及声源指向性对混响/早期反射的影响。对话中的关键结论：

### 2.1 EAXReverb 的结构

- **早期反射**：4 条固定延迟线，经典实现长度约 2.99 / 5.46 / 7.69 / 9.71 ms，基于“平均 5 m 房间”的假设；
  使用 Householder/无损散射矩阵和循环反馈，输出两路去相关信号。
- **晚期混响**：4 条全通/延迟线加交叉反馈矩阵；`Diffusion` 决定混合系数，形成扩散尾音。
- **调制**：低频正弦驱动的分数延迟，`MODULATION_TIME` / `MODULATION_DEPTH` 控制，避免尾音过于静态。
- **回声**：独立的 `EAXEcho` 支路，`ECHO_TIME` / `ECHO_DEPTH` 控制。
- **频率塑形**：`GAINHF` / `GAINLF`、`DECAY_HFRATIO` / `DECAY_LFRATIO`、`HFREFERENCE` / `LFREFERENCE`。
- **声像**：`REFLECTIONS_PAN` / `LATE_REVERB_PAN` 是艺术化的 3D 方向控制，不是物理声源指向性。
- **衰减系数**：延迟线每循环的衰减可用 `powf(0.001, length / decayTime)` 表示（目标 -60 dB）。

> 这些代码片段来自 OpenAL Soft 经典 `alcReverb.c` 的资料；不同 OpenAL Soft 版本内部实现可能已重构。
> A0 探针通过 EFX 公共 API 验证过 EAXReverb；当前 A3 实际运行路径是几何 `LateReflectionBus`，不依赖 EFX 或 FDN。

### 2.2 指向性与一阶反射

- 真实声源不是全向辐射；指向性会改变各方向反射的能量和频谱。
- 对话引用的心理声学研究认为：**精确处理直达声 + 一阶早期反射的指向性，通常足以支持声源朝向/定位感知**；
  更高阶反射和晚期扩散可以用方向无关的平均滤波近似。
- 这主要适用于“声源朝向/定位”感知，不等同于影院环绕声的全部感知目标（包围感、清晰度、低频感）。
  因此应把它当作工程启发式，而不是普遍定律。

## 3. 方法评估：可行性 vs. 声学合理性

| 方法 | 可行性 | 声学合理性 | 结论 |
|---|---|---|---|
| 整套 EAXReverb 直接使用 | 高：EFX 是 OpenAL 扩展，OpenAL Soft 实现了它；LWJGL 3.3.3 已带 `EXTEfx` 绑定 | 中低：早期反射固定为 ~5 m 房间，不随影院尺寸变化；晚期尾音是参数化/感知模型，不是几何声学 | **不整套使用**；只取晚期尾音，早期反射必须由房间几何决定 |
| EAXReverb 仅作晚期混响 | 高 | 中高：扩散尾音用统计模型是合理的；EAXReverb 的调制/频响/衰减参数够用 | **备选**；A0 已验证可用，当前不启用，保留为后续回退 |
| 自定义一阶镜像源早期反射 | 中高：需要房间边界、扬声器位置/朝向、材质；客户端计算量可控 | 高（在几何声学近似内）：一阶反射是强离散反射，携带距离/方向线索；忽略衍射/散射/高阶是已知近似 | **采用**，作为核心声学计算 |
| EAXReverb 的早期反射 | 高 | 低：固定 5 m 房间模型，延迟和方向与我们的任意房间不匹配；容易产生错误的前期反射和梳状滤波 | 默认关闭；仅在完全没有房间几何时作为低电平 fallback |
| 自定义 FDN 晚期混响 | 中：需要 DSP、稳定性、调参；CPU 仍可接受 | 中高：统计混响模型；可做 6 声道湿声 | **已删除**；听感验收不通过，A3 改用几何高阶路径 + `LateReflectionBus`，低频模态仍由 A5 单独处理 |
| 用 `REFLECTIONS_PAN` / `LATE_REVERB_PAN` 当声源指向性 | 高 | 低：它们是混响方向的艺术化控制，不描述扬声器辐射随角度的变化 | **不采用**为物理指向性；最多用于晚期尾音方向的艺术调整 |
| 全阶路径追踪 / 实测 RIR 卷积 | 低：几何复杂、CPU/内存高、缺少测量数据 | 高但过度：对游戏内影院没有必要 | 不做；未来可评估离线/测量 RIR |
| 低频房间模态 / 多低音炮 | 中 | 高：小型影院低频模态明显，单低音炮会有峰谷 | 首版不建模；排在 A5，含多低音炮管理与模态 EQ |
| HRTF | 中 | 高（耳机场景） | 5.1 音箱回放首版不做；耳机空间化后续评估 |
| 数据驱动材质吸收 | 中高 | 中：Minecraft 方块没有真实吸声系数，只能近似 | **采用**，但明确是近似值，可调试/覆盖 |
| Spinorama 实测扬声器指向性 | 高：REST API 需人工申请 Bearer key；站点 JSON 可公开读取，含水平/垂直 SPL、轴上响应、3D 变体 | 高：真实测量、频率相关；比手写指向性模型可靠 | **采用为扬声器指向性数据源**；需处理 API key、型号映射、测量轴、2D 近似和 CC BY-NC-SA 许可 |

### 3.1 关键声学判断

1. **EAXReverb 的早期反射不能代表我们的房间。** 它的固定延迟线基于 5 m 房间，15–20 m 影院的第一次侧墙反射应在十几到几十毫秒，而不是 3–10 ms。
   把 EAXReverb 早期反射叠在自定义反射上还会造成双早期反射、梳状滤波和虚假的方向感。
2. **一阶镜像源 + 指向性是性价比最高的几何声学部分。** 对矩形/近似矩形影院，一阶反射是最强、最有方向性的早期能量；
   更高阶反射迅速扩散，用晚期混响统计近似更合理。
3. **晚期场由几何高阶路径近似。** 强反射保留为 premium per-tap；其余 order-2/3/4 路径进入 `LateReflectionBus`，用 VBAP 扩散到物理扬声器 + 反射 ghost 的动态 wet 点（上限 24）；低频留给 A5。
4. **指向性同时作用于直达声和一阶反射。** 直达声使用扬声器到听者的辐射角，反射使用扬声器到反射点的辐射角；
   两者都按扬声器局部坐标查同一份 H/V 指向性表。为避免双重处理，所有声学增益必须在同一条“扬声器辐射 → 传播 → 听者”链路中只计算一次；
   早期反射采用独立 source 后，每个 tap 使用绝对物理增益，声像由 source 位置提供，距离由 Java 按同一 `1/max(L,1)` 规则计算，
   不能再混入直达声道重复衰减。
5. **低频不能用几何声学解释。** LFE/低频的波长与房间尺寸相当，模态、驻波和边界干涉占主导；首版不建模，A5 单独做低频管理与模态，明确这是限制。
6. **材质数据是近似。** Minecraft 方块没有吸声系数；用 block/tag 映射到低/中/高频吸收，必须允许调试和覆盖。
7. **只做扬声器指向性，不做原始声源指向性。** 对话讨论的是人声/乐器等原始声源的辐射指向性；
   我们的 5.1 bus 已经是混合后的声道，无法从中恢复每个原始声源的方向。因此本项目只建模**扬声器箱体**的辐射指向性，
   数据首选 **Spinorama 的实测水平/垂直 SPL 指向性**，不再手写猜测的指向性曲线。
8. **Spinorama 数据的许可要单独处理。** 测量数据默认是 CC BY-NC-SA 4.0（署名、非商业、相同方式共享），
   项目代码目前是 CC0；两者可以分开授权，但发布前必须做许可决策，不能默认把数据混进 CC0 发布包。

## 4. 当前代码约束

### 4.1 当前实际音频管线

> 本节按当前代码核对；M4 物理 5.1 路由已接入，见下文。

```text
外部 FFmpeg（stdout, f32le, 48 kHz, 5.1）
  → StreamingAudioDecoder（0.5 s 定长 chunk，PTS = start + totalFrames/48k）
  → AudioChunk（float32 交织 FL/FR/FC/LFE/BL/BR）
  → CinemaAudioEngine（按 2048 frame 切块；每块做 32-bit float 单个 4096-tap 直达 FIR；
     Java 距离/遮挡增益；6 个 mono OpenAL source，4 buffer/source ≈ 171 ms 前瞻）
  → OpenAL device
```

- `StreamingAudioDecoder` 通过 `-map 0:a:0 -ac 6 -ar 48000 -channel_layout 5.1 -f f32le -acodec pcm_f32le` 调外部 FFmpeg；chunk 为 24,000 帧（0.5 s），`ChunkSink` 遇到引擎满队列会反压 FFmpeg。
- `CinemaAudioEngine` 在当前线程创建自己的 OpenAL context；direct source 数按已连接物理扬声器动态分配，M4 通过 `setChannelLayout()` 设置相对听者的位置与增益；缺少物理扬声器的声道不创建 direct source。`SOFTDeviceClock` + `SOFTSourceStartDelay` 对齐启动，`SOFTSourceLatency` 发布 `audiblePts`。
- 4 buffer/source × 2048 frame ≈ 171 ms 前瞻；该前瞻只约束直达声和反射 source 的调度。几何反射延迟由 262144-frame 原始历史环读取，不占用这条 lookahead；但不能再在这条链路上加额外 lookahead。
- **32-bit float 管线**：FFmpeg 直接输出 `f32le`；`AudioChunk`、`StereoUpmixer`、FIR/指向性全程保持 float32，OpenAL source buffer 使用 `AL_FORMAT_MONO_FLOAT32`（`AL_EXT_FLOAT32`），只在最终设备转换时量化。仅当扩展不可用时回退 `AL_FORMAT_MONO16` 并在最终转换处钳位。这个顺序很重要：FIR 相对 1 kHz 的峰值可达 +2.5…+9.9 dB，旧实现会在 source gain 之前把峰值硬钳到 0 dBFS，正是实测削波失真的来源。整条链路都不做中间 16-bit 量化。
- **声像平滑**：`AvReceiverPlayback` 仍以 20 Hz 更新 listener-relative source 位置；`CinemaAudioEngine` 以 30 ms 时间常数、约 200 Hz 在音频线程内分别插值半径和单位球方向（slerp）。快速转头时源点沿圆弧移动，180° 甩视角也不会穿过听者，避免 HRTF 位置跳变产生撕裂/zipper。
- `AvReceiverPlayback` 根据接收器状态开/停本地解码器，按 `MAX_DRIFT_SECONDS` 做漂移校正；M3 起每个接收器持有独立 `CinemaAudioEngine`/OpenAL context，多个接收器可同时播放。
- **M4 已接入物理布局**：`AvReceiverPlayback` 将已配对 `SpeakerBlockEntity` 的角色/位置/电平映射到 direct source；听者始终是玩家实际耳朵位置/朝向，已删除 Seat/皇帝位与声场校正。**缺少物理扬声器的声道不创建 direct source，不再 fallback 到虚拟 5.1**。声学层仍不能假设房间几何/材质数据。
- 当前没有 EFX；A2 已接入单个 4096-tap 联合 FIR（on-axis/指向性 + ISO 9613-1 空气吸收 + 遮挡低通）、Java 距离/遮挡宽带增益；A2b 已接入一阶反射播放，A2c-R 已接入 4096-tap 全频带反射 FIR（材质/遮挡/空气）；A3 FDN 晚期混响已删除；当前配置版本 9 下 `lateReverb` 默认开启，驱动 geometric late bus（动态 wet 点：物理扬声器 + 反射 ghost，上限 24；LFE 作为源声道参与，LFE 扬声器不作为输出点）。

### 4.2 当前实现约束

- `CinemaAudioEngine`：direct source 数按已连接物理扬声器动态分配（可为 0..64），在 Minecraft 的 OpenAL device 上创建自己的 context；48 kHz；M4 已按已配对扬声器更新位置/增益；`AL_NONE`（距离/空气吸收/遮挡由 Java 计算）；目前没有 EFX。
- 该 context 目前用默认属性创建，没有请求 `ALC_MAX_AUXILIARY_SENDS`；EFX aux send 数量/默认值需要在 spike 中确认。
- 音频线程优先用 `EXTThreadLocalContext.alcSetThreadContext` 设置/清空自己的 context，回退到 `alcMakeContextCurrent`；并复用 Minecraft 的函数指针。不要在音频线程调用 `alcMakeContextCurrent(NULL)`，否则会清掉 Minecraft 的全局/线程 context，导致 SoundEngine 报 `Allocate new source: Invalid operation`。
- `MinecraftOpenAl`：客户端线程 `refresh()` 读取 Minecraft 当前 device/library 身份并更新 `OpenAlDeviceTracker`，发布不可变 `OpenAlDeviceSnapshot(device, generation)`（句柄或库身份变化时递增 generation）；音频线程只读快照，由 `OpenAlDevicePlan` 决定复用、回退设备或 generation 变化后的 OpenAL backend 重建。
- `AvReceiverBlockEntity`：只有媒体、播放、音量(dBFS)/静音、视频目标；没有声学字段。
- `SpeakerBlockEntity`：有 `role`、`levelDb`、`type`；`SpeakerBlock` 有 `FACING`；落地式为两格高，block entity 在下半格。M4 接收器→扬声器路由已接入。
- `Seat` 方块已实现（`SeatBlock`/`SeatBlockEntity`/不可见 `SeatEntity`），可右键乘坐；**不提供皇帝位/听者参考，不参与声学**。
- `AvReceiverPlaybackManager`：M3 每个接收器独立持有音频引擎/OpenAL context；停止或移除接收器时释放对应 context。
- direct source 均为 `AL_SOURCE_RELATIVE = AL_TRUE`；M4 每个 sync 把物理扬声器世界坐标转换为听者相对坐标并通过 `setChannelLayout()` 快照更新，音频线程在 30 ms 时间常数内对半径和球面方向（slerp）插值到目标位置，不读世界/玩家状态。A2 起该渲染半径同时用于 Java 距离衰减。**写入 OpenAL 的 `AL_POSITION` 前统一经 `setOpenAlPosition` 用 `AcousticScale.blocksToMeters` 把内部 block 坐标转成米**；`AL_NONE` 下位置只影响声像/HRTF，距离衰减仍由 Java 按米计算。世界坐标源迁移评审见 §4.2.1，当前暂不迁移。
- `StreamingAudioDecoder` 的 FFmpeg stderr 没有单独消费（`redirectErrorStream(false)`，靠 `-loglevel error` 降低输出）；极端情况下仍可能因 stderr 管道填满而阻塞，后续可加 drain 线程。
- `CinemaPlayer` 的 A/V 时钟使用音频设备时钟/PTS；声学处理不得改变 chunk 的 `startPtsSeconds` 或引入不可控 lookahead。
- **声学增益归属（A2 直达声已实现，L2a 多扬声器）**：当前 5.1 每声道一只扬声器时，直达声由 6 个 direct source 播放；L2a 起每个声道可以接多只扬声器，每只扬声器都有独立 direct source。OpenAL 距离模型为 `AL_NONE`，距离衰减由 Java 按平滑后的渲染半径 `1/max(r,1)` 计算；on-axis/指向性、空气吸收和遮挡低通合并进单个 4096-tap 直达 FIR；遮挡宽带衰减和整体 `overallGain` 进入 source gain。每个早期反射 tap 使用独立 OpenAL source，位置为镜像源；A2b 的距离也由 Java 按 `1/max(L,1)` 计算（与直达声同一规则），反射 4096-tap FIR 携带反射角指向性、空气、材质和遮挡低通（A2c-R；散射仍为 1；一阶反射全频带）。反射 tap 不混入 5.1 直达声道。
- **反射 source 池（A2b 已实现，A3 扩展，L2a 动态化）**：当前 5.1 且每声道一只扬声器时，每接收器最多 **98** 个反射 source/buffer（每引擎 source 预算 **128**：6 direct + 98 reflection + 24 wet），独立于直达 source，也不参与 `setChannelLayout()` 的物理扬声器布局。**L2a 已实现多扬声器直达路由**：每只已连接扬声器各占一个 direct source，同一声道通过 `directSourceChannels[]` 映射多只 source；direct 增加时反射池按 `128 - direct - 24 wet`（并受 OpenAL source limit 限制）动态收缩，direct 减少时恢复。例如 12 只扬声器 → 12 direct + 92 reflection + 24 wet。**反射与 late bus 已按每只扬声器生成**：一阶 reflection tap key 包含 stable `sourceKey`，每只扬声器独立求解并保留 top 5，全局上限 64；late bus order-2/3/4 路径按每只扬声器求解，VBAP 使用全部物理扬声器 + 动态 ghost 点，不再只取每声道 anchor。A3 premium 路径占用反射池的一部分：一阶最多 64 + 最强 16 条二阶 + 8 条三阶；其余槽位当前空闲，保留给后续扩展。所有反射 source 与直达 source 同时启动、每块各喂一个 buffer（空闲槽喂静音），保持媒体时钟对齐；**262144-frame** 原始声道历史环提供几何反射延迟，每阶上限按房间对角线动态计算：`min((order + 1) · roomDiagonal / 343, historySafe)`，超出上限的路径直接丢弃。`historySafe = min((262144 - 2048) / 48000, 262144 / 48000) ≈ 5.419 s`；48 m 立方房间的 order-1/2/3/4 上限约为 485/727/970/1212 ms。延迟变化 150 ms 平滑，tap 出现/消失 30 ms 采样淡变，每个 per-tap 反射仍使用 4096-tap 全频带 FIR（on-axis/指向性 + 空气 + 材质 + 遮挡低通）。
- **晚期反射 wet 动态点布局（A3 几何总线；历史默认关闭，当前配置版本 9 默认开启；2026-11-21）**：仅当 `lateReverb` 启用时，每接收器懒分配最多 **24** 个 mono wet source/buffer，与直达/反射 source 同时启动、每块各喂一个 buffer；禁用时停止并释放 source/buffer，`queueBlock` 跳过 late send 和 bus 处理。`LateReflectionBus` 的输入仍是 6 个 5.1 source channel，输出改为**动态 wet 点**：实际非 LFE 物理扬声器各一个点，加上 1/2/3/4 阶 late-bus tap 的到达方向聚类出的 ghost 点（每阶最多 6 个，总上限 24），以及每个 LFE 物理扬声器一个**专用 LFE 点**。`Vbap.Panner` 在非 LFE 物理+ghost 点集上求解，ghost 点保证活跃反射方向落在凸包内，避免退化为水平/最近/扩散。LFE 点不参与方向性 VBAP，只接收 `scatter:3` 聚合（按 `1/√N` 等功率分配），并在上传 wet source 前做约 120 Hz 二阶低通。ghost 方向约 250 ms 平滑、800 ms 保持；`scatter:` 聚合仍只投非 LFE 物理扬声器。源预算优先级为 direct → 一阶/premium → 物理 wet → ghost；典型 5.1 为 6 direct + 24 wet + 98 reflection，`lateReverb=false` 时为 6 direct + 116 reflection。wet source 的 `AL_GAIN` 承担 receiver master（衰减/静音对已排队 wet block 立即生效），不再有用户电平 trim，湿声电平完全由房间校准决定。详细参数见 [A3-WET-GHOST-LAYOUT.md](../../archive/A3-WET-GHOST-LAYOUT.md)。
- **输出电平与限幅（2026-11-12）**：主音量 `-60..+18 dBFS`、扬声器 Level `-60..+12 dB`；所有 source 设置 `AL_MAX_GAIN = 64`，否则 OpenAL 默认 1.0 会钳掉正增益。`OutputLimiter` 在音频线程用 4 × 2048 frame 队列（≈171 ms 前瞻）统计 direct/reflection/wet 每个 source 的 block 峰值，按当前 master/channel/reflection/wet 增益求每声道最坏混合峰值 `Σ peak_i × gain_i`（三角不等式给出的硬上界），再取一个全局 `limiterGain` 乘到所有 `AL_GAIN`。**同一输出声道接多只扬声器时，该声道的预测峰值必须累加所有映射到该声道的 direct source，而不是只算一只。** ceiling **-0.3 dBFS**（Output 页可调 -6..0 dB，可 bypass）、**3 ms attack**、release 默认 400 ms（可调 0.05..2.0 s），下限 -60 dB。wet 正 trim 也直接由 `AL_GAIN` 承担，不再预乘到样本，避免 16-bit 路径在限幅前削波。它限制的是 OpenAL 最终混音前的数字信号，不是听者位置的 SPL；16-bit 上传路径仍会先把单 source 钳到 [-1,1]，限幅器无法恢复该级削波；HRTF/声像增益若总和大于 1，硬上界会偏乐观。接收器状态行/Signal 页显示 `Limiter -x.x dB`。

### 4.2.1 定位模型评审：相对源 vs 世界坐标源（暂不迁移）

> 2026-11 评审；当前代码未改动。**A2 更新（2026-11-07）**：距离衰减已改由 Java 计算（`AL_NONE`），
> 本节关于方位等价性的分析仍成立；凡涉及 `AL_INVERSE_DISTANCE_CLAMPED` 的距离描述均已被 A2 取代。

**当前模型（M4）**

- 六个 source 均为 `AL_SOURCE_RELATIVE = AL_TRUE`，OpenAL listener 固定在原点、朝向 -Z。
- `AvReceiverPlayback` 每个 client tick 取玩家眼睛位置和水平朝向，把扬声器世界坐标转成 listener space：
  `x = dot(relative, right)`、`y = relative.y`、`z = -dot(relative, forward)`；缺少物理扬声器的声道不生成 source。
- 因此方位随玩家姿态更新；A2 之前距离衰减也由 OpenAL 按该相对位置计算，A2 起改为 Java 从平滑后的渲染半径计算。音频线程只读 float 快照，不访问 Minecraft 世界。
- 这是 M3/M4 为了让音频线程与客户端世界状态解耦而选的结构，不是性能妥协。

**世界坐标模型**

- `AL_SOURCE_RELATIVE = AL_FALSE`；source 保存扬声器世界坐标（`speakerCenter`），listener 每个 tick 更新为玩家眼睛位置与 yaw-only 朝向。
- 缺少物理扬声器的声道不生成 source，也不使用 listener pose + 默认偏移生成虚拟声道。
- 理论上与当前模型等价：Minecraft 与 OpenAL 都是右手、Y-up，可以直接使用世界坐标；listener `at` = 水平 look，`up` = (0,1,0)，source = 世界坐标。变换后的方位应与当前 `toListenerSpace` 完全一致；距离在 Java 侧应由同一世界距离得到。

**主要风险**

1. **坐标与朝向**：必须保持 yaw-only。若把完整 look（含 pitch）传给 listener，抬头/低头会让扬声器在垂直方向移动，改变当前听感。需要单元测试确认前/后/左/右与 Z 符号。
2. **上下文线程**：OpenAL 调用只能在 `cinema-audio` 线程；listener/source 更新必须通过不可变快照，不能在 client tick 直接调用 `alListener*`/`alSource*`。
3. **原子性**：当前 `channelPositions`、`channelGains`、`layoutVersion` 是分开的 volatile 字段；加入 listener 后更容易出现“新位置 + 旧增益/listener”的撕裂。迁移时应改成单个 immutable `LayoutSnapshot`（listener + 六路位置 + 六路增益 + 相对/绝对标志）。
4. **距离衰减（A2 已取代）**：A2 之前依赖 `AL_INVERSE_DISTANCE_CLAMPED` 默认参数；现在 context 使用 `AL_NONE`，Java 用平滑后的渲染半径计算 `1/max(r,1)`，OpenAL 不再产生距离衰减。世界坐标迁移只需保持同一世界距离作为 Java 输入，并继续把 listener 与 source 放在同一快照更新。
5. **缺少声道**：未配对声道不生成 source；不要为绝对坐标模型重新引入默认虚拟位置。扬声器区块卸载时也要原子切换。
6. **Doppler/HRTF**：当前没有设置 listener/source velocity，不产生 Doppler；迁移后不要误设 velocity。HRTF 下需 A/B 验证 listener 朝向。
7. **多接收器**：每个 OpenAL context 有自己的 listener，必须全部更新；player 不存在时使用接收器中心 +1.5 的 fallback。

**结论**

- 当前相对模型没有功能性问题，**暂不迁移**。它已经提供正确的方位；距离衰减现由 Java 从渲染位置计算，音频线程仍完全不接触 Minecraft 状态。
- A2 遮挡在客户端线程用世界坐标做扫描，但音频 source 仍是相对坐标。若 A2b 反射 source 需要稳定的世界坐标，再按本节迁移；届时先做纯数学等价测试、不可变快照，并用固定姿态 + 移动/转头做游戏内 A/B。迁移前不要改 `AL_SOURCE_RELATIVE`。

**迁移前验证清单**

1. 纯数学：对随机 listener 位置/yaw 和扬声器世界坐标，比较 `toListenerSpace` 与“世界坐标 + listener 变换”的 x/y/z；覆盖前/后/左/右、yaw=0/90/180/270。
2. 固定姿态：同一影院、同一听者位置，逐声道 Ping，比较相对源与世界坐标源的声像/响度。
3. 移动与转头：沿前后左右移动、连续转头，确认没有左右翻转、Z 轴反向、俯仰导致的垂直漂移。
4. 缺少声道：拔掉部分扬声器/让区块卸载，确认缺失声道不创建 source、其余声道仍围绕听者，且切换时无爆音。
5. 多接收器/HRTF：两个接收器同时播放；开启/关闭 HRTF，确认 listener 姿态和距离衰减一致。
6. 线程：确认 client tick 只写快照，所有 `alListener*`/`alSource*` 都在 `cinema-audio` 线程执行。

### 4.3 由此得到的顺序

- **A0（EFX 能力 spike）** 可立即开始，不依赖扬声器路由。
- **A2（一阶反射/指向性）** 依赖的 M4 扬声器角色/位置/朝向已完成，可以直接进入原型。
- **A4（接收器声学集成）已取消（2026-11-21）**：声学设置继续留在 Mod Menu，接收器 GUI 不增加声学页；不新增声学字段/网络包。
- 听者策略已确定：始终跟随玩家实际耳朵/朝向，不做 Seat 皇帝位、固定监听点或声场校正；Seat 仅是可乘坐座位。

### 4.4 未来可变声道布局

当前声学层仍假设 5.1。未来 mono/stereo/2.1/3.1/5.1/7.1/5.1.2/5.1.4/7.1.2/7.1.4 需要把早期反射、遮挡和指向性计算从固定 6 声道泛化到布局声道；天空/吸顶音响是吸顶式、向下发声的扬声器，声学层按天花板安装位置/朝向处理。路由/布局规划见 [CHANNEL-LAYOUTS.md](../../design/CHANNEL-LAYOUTS.md)；声学原型仍在 `acoustic-simulation` 分支开发。

> **Source 预算（2026-11-12，2026-11-21 wet 点更新）**：每引擎最多 **128** 个 OpenAL source。**每个声道可以接多只扬声器**，因此 direct source 按“已连接的真实扬声器”计数，而不是按声道数计数：先为每只真实扬声器保留 direct source，再保留最多 24 个 wet 点（物理扬声器 + 反射 ghost），剩余预算给反射池，并按“一阶/premium → 物理 wet → ghost”优先级动态管理。当前 5.1 每声道一只时为 6 direct + 98 reflection + 24 wet = 128（`lateReverb=false` 时为 6 direct + 116 reflection，6 个 source 空闲）；12 只扬声器时为 12 direct + 92 reflection + 24 wet。不要直接按旧 56 反射池或固定 6 direct 扩展。限幅器的峰值统计按实际 source 池遍历，并按 `directSourceChannels[]` 把同一输出声道的多只 direct source 峰值相加，不依赖固定 56/6。
>
> **运行时上限（2026-11-12 核对）**：LWJGL 3.3.3 自带 OpenAL Soft **1.23.1**；默认每 context **256** 个 source（255 mono + 1 stereo），由 `ALC_MONO_SOURCES` / `ALC_STEREO_SOURCES` 报告，`alsoft.ini [general] sources` 可覆盖（最小 16）。128 source 预算有约 2× 余量；两个独立 context 各创建 128 个 source 已实测成功。`/cinema_acoustics` 输出 `openal sourceLimit`，低于 128 时记录警告并按 `limit - direct - 24 wet` 缩小反射池。

## 5. 目标音频图

```text
FFmpeg 5.1 PCM（48 kHz, FL/FR/FC/LFE/BL/BR）
        │
        ▼
[5.1 channel bus]
        │
        ├─► 直达声：距离/空气吸收/指向性/遮挡（听者按玩家实际位置）
        │
        ├─► 一阶早期反射：镜像源 + 材质吸收 + 扬声器指向性
        │        └─ 每个 tap 一个独立 OpenAL source（镜像源位置）
        │
        └─► 晚期反射 send：原始 5.1 × source power
                 └─ 几何 order-2/3/4 路径 → LateReflectionBus → VBAP
                 └─ 物理扬声器 + 1/2/3/4 阶 ghost 动态 wet 点（上限 24；LFE 源声道参与，LFE 扬声器不作为输出点）
        │
        ▼
direct sources（仅已连接物理扬声器；缺少的声道不创建）
+ 最多 64 个活动反射 source（镜像源位置，独立于直达声）
+ 启用时晚期反射 wet sources（动态物理扬声器 + ghost 点，最多 24；当前默认开启）
        │
        ▼
OpenAL device / Minecraft 音频输出
```

原则：

- **干声路径不被延迟**；反射是额外的延迟抽头，不引入 lookahead。
- 早期反射在 Java 侧按 5.1 声道混合；晚期场由 Java 几何 `LateReflectionBus` 生成，不经过 EFX。
- 声学参数更新与音频渲染解耦；音频线程只消费不可变快照。

## 6. 数据模型

```text
AcousticRoom
  bounds            六个平面 / 包围盒
  volume             m³
  surfaceArea        m²
  absorption         按频段/材质统计
  rt60               秒
  valid              几何是否可信
  updatedAt

AcousticSpeaker
  role               FL/FR/FC/LFE/BL/BR
  type               floorstanding/bookshelf/center/subwoofer
  position           世界坐标（含高度偏移）
  facing             36 档声学 yaw（10° 步进，0..350°）
  gain               校准增益
  speakerDataProfileId
  acousticCenter     高音/驱动轴位置（含前 baffle 偏移）

SpeakerDataProfile
  id                 例如 kef-r11-meta / revel-f206 / sub-sealed-omni
  name               被测音箱显示名
  type               floorstanding/bookshelf/center/subwoofer
  enclosure          sealed/ported/unknown（低音炮箱体；内置/未测量 profile 的解析低频响应参与 FIR，measured profile 使用实测响应；旧 bass-reflex 别名可加载）
  pattern            measured/omni/cardioid/unmeasured
  source             测量来源（ASR/Spinorama 等）
  license            测量数据的许可证/署名
  frequencyRange     on-axis 相对全频段能量平均的 -3 dB 最低/最高达标频点（整数 Hz）
  frequencies        原始测量频率网格（194/200 点，无降采样，max 256）
  onAxisSpl[band]    轴上响应（绝对 SPL，与 H/V 同尺度）
  onAxisReferenceDb  全频段能量平均电平（EQ 归一化锚点）
  horizontalAngles   -180..180（37 行，含 -180/+180）
  verticalAngles     -180..180（37 行，含 -180/+180）
  horizontalSpl      水平指向性原始 SPL
  verticalSpl        垂直指向性原始 SPL

AcousticListener
  position           玩家实际眼睛位置
  facing             玩家实际朝向（或房间前方，仅用于可视调试，不做锁定校正）

ReflectionTap
  channel            0..5
  planeKey           镜面稳定 key
  imageSource        镜像源位置（反射 OpenAL source 位置）
  reflectionPoint    墙面反射点（验证/调试）
  pathLength         折线路径长度 L
  delaySeconds       相对直达声的延迟
  material           反射点材质
  gain               中频 sqrt(1-α_mid)/max(L,1) × 两段遮挡宽带增益
  occlusion          两段遮挡合并结果（衰减/截止/阶数）

RoomAcousticSnapshot
  version
  room
  speakers
  reflectionTaps
  reverbParams
  settings
```

- 几何快照在客户端线程计算，音频线程只读；用 `volatile` 引用切换，不在音频线程分配对象。
- 更新频率建议 2–5 Hz；房间方块变化、扬声器变化、玩家/座位移动超过阈值时强制刷新。
- 声学开关/电平建议最终存到接收器 block entity（服务端权威）；几何本身是客户端本地推导，不上传。

## 7. 算法设计

### 7.1 房间检测与材质

**房间边界**

- 从听者/座位向 ±X、±Y、±Z 六个方向做有界 raycast（例如 48 m），取最近碰撞面作为六个平面。
- 验证六个平面是否形成包含听者的近似凸盒；不满足时：
  - 仍可用包围盒做粗略晚期场；
  - 关闭一阶早期反射，或使用低电平 fallback。
- 扫到的方块决定材质；可在命中点附近采样多个方块，避免单点误差。
- 屏幕/幕墙、地板、天花板、侧墙、后墙分别记录；屏幕可作为低吸收/中等吸收材质处理，避免前墙强反射造成梳状滤波。

**材质吸收**

- 建议数据驱动：block/tag → `{absorptionLow, absorptionMid, absorptionHigh, scattering}`。
- 首版默认分类（仅示意，最终以试听校准）：
  - 羊毛/地毯：高吸收，HF 更高；
  - 木板：中低吸收；
  - 石砖/混凝土：低吸收；
  - 玻璃：低吸收但可透声/需要特殊处理；
  - 树叶/雪：中高吸收；
  - 水：低吸收、强反射；
  - 屏幕：低到中等吸收，避免强前墙反射。
- 每个轴对的面积加权平均吸收：

```text
α_i = Σ(S_ij · α_ij) / S_i          // i = x, y, z
RT60_Fitzroy = 0.161 · V / S² · Σ_i S_i / (-ln(1 - α_i))
```

其中 `S_i` 是垂直于 i 轴的两面边界总面积，`S = S_x + S_y + S_z`，`α_i` 是该轴对边界的面积加权平均吸声系数。均匀吸收时退化为 Eyring `0.161 V / (-S ln(1-α))`；某一轴对完全无吸收（`α_i = 0`）时该轴对轴向声场不衰减，RT60 为无穷。Sabine 不采用。

- RT60 不设上下限；Fitzroy 在非均匀吸收/非扩散房间中给出比 Eyring 更长的尾音。RT60 目前只用于诊断和 FIR 的 `f_s`，不再映射到 FDN。
- 材质吸收是近似值，必须提供调试/覆盖入口。

**A1 初始实现（2026-11-06）**

- 数据模型：`AcousticMaterial`、`AcousticSurface`、`AcousticRoom`、`RoomFill`、`RoomFloodFill`、`AcousticSpeaker`、`AcousticListener`、`RoomAcousticSnapshot`。
- 房间检测：从玩家眼睛沿 ±X/±Y/±Z 各发 **25 条射线扇形**（5×5，约 ±9°），共 150 条；每条射线最多反射 **2 次**，取同轴向、同命中面的中位平面，避免墙角/门洞单条射线失败。跳过扬声器、座椅、投影仪、接收器，屏幕作为墙面；不再因“墙面太近”直接失败，仅保留任一维 <1.5 m 的失败条件。
- 墙面材质：命中点周围 **9×9（半径 4）** 方块采样，但严格裁剪到该平面的 u/v 边界；跳过空气/设备，按样本数平均。`samples` 是方块数量，不是 m²；完整方块平面上不会超过面积（边界取整除外）。屏幕单独映射。
- 凸盒验证：监听者必须在六面内；盒内 1/3、2/3 的 2×2×2 点采样，仅在 **8/8 全为固体** 时判为不可信（避免墙角/家具误判）。
- 失败 fallback：保留所有已命中的**真实平面**；某轴只有一个面命中时，以该真实面为基准向缺失侧延伸 **16 m**；某轴两面都缺失时，该轴使用听者 ±8 m。缺失面用默认材质，`valid=false`，仍保留真实面的材质/面积与 RT60 供诊断和 FIR 使用。
- RT60：使用 **Fitzroy** `0.161 V / S² · Σ S_i / (-ln(1-α_i))`，按 x/y/z 三个轴对的面积与平均吸收计算；**不设上下限**；α_i=0 时该轴对输出无穷。RT60 目前只用于诊断和 FIR 的 `f_s`，不再映射到 FDN。均匀吸收时与 Eyring 一致；Sabine 不采用。
- 材质表（`AcousticMaterials`，low/mid/high 分别取 125/250、500/1k、2k/4k 的平均）：
  - screen `0.05/0.10/0.15`，scattering `0.10`（声学透声幕布估计）
  - fabric（羊毛/窗帘，14 oz 褶皱帘）`0.19/0.62/0.65`，`0.35`
  - carpet（地毯，heavy carpet on concrete）`0.04/0.255/0.625`，`0.35`
  - wood（3/4" 胶合板护墙）`0.25/0.13/0.105`，`0.15`
  - stone（砖石）`0.015/0.05/0.09`，`0.10`
  - concrete（混凝土，unpainted）`0.01/0.02/0.03`，`0.04`
  - glass（6 mm 玻璃）`0.12/0.035/0.02`，`0.05`
  - vegetation（树叶/草）`0.10/0.20/0.30`，`0.40`（估计）
  - water `0.01/0.01/0.02`，`0.00`
  - snow `0.20/0.40/0.60`，`0.30`（估计）
  - porous（泥土/沙/砂砾）`0.10/0.20/0.30`，`0.30`（估计）
  - metal `0.02/0.03/0.04`，`0.05`（估计）
  - default `0.05/0.05/0.05`，`0.10`
  - 主要来源：CDC/NIOSH《Compendium of Materials for Noise Control》Table 5、`acoustic.ua` absorption coefficients；screen/vegetation/snow/porous/metal 缺少直接对应项，为估计值。
- 扬声器声学中心：落地 **+1.31 block**（上层高音）、书架 **+0.77 block**、中置 **+0.33 block**、低音炮 **+0.48 block**（相对方块 y，来自方块模型；默认 1.00 m/block 时数值等于米）；声学中心再沿朝向向前面板偏移 **0.45 block**。这些是**方块模型偏移**，随世界尺度整体缩放；写入声学公式前再由 `AcousticScale.blocksToMeters` 转成米。
- 扬声器朝向：新增 **36 档 10° 声学 yaw**（0=N，9=W，18=S，27=E；正方向 = 面向扬声器时玩家的右侧，符合 CTA 角度方向），不再受方块四向 `FACING` 限制；方块模型通过 `SpeakerBlockEntityRenderer` 同步旋转到同一物理朝向。
- 朝向校准物品：**Speaker Alignment Tool**（`cinema:speaker_alignment_tool`，铁锭+指南针合成）；右键 +10°，潜行右键 -10°，action bar 显示当前角度。
- 缓存：移动/转头时约 5 Hz 更新，静止时每 20 tick 更新；断线/退出清空。A1 只生成快照，不改变任何音频。
- 稳定化：新平面坐标与上一有效快照相差 ≤1.5 m 时沿用旧平面，避免不规则天花板/墙角抖动；检测失败时直接使用 fallback（保留真实平面，缺失轴以已知面延伸 16 m；两面都缺失时该轴用听者 ±8 m），不保留旧房间。
- 连通空气 flood fill：在六面盒内从眼睛做有界 **6 邻接 BFS**，最多 **32³ = 32768** 格、单次 **8 ms** 预算；只穿过无碰撞方块或扬声器/座椅/投影仪/接收器，水/岩浆按边界处理；未加载区块、超出上限或超出时间预算时标记 `fill=incomplete`，RT60 回退到几何盒。完整填充时给出 `effectiveVolume`、`effectiveSurfaceArea`、`openArea`、开口面（`x±/y±/z±`）以及按 x/y/z 轴对统计的边界面积/吸收；Fitzroy 使用有效体积和每个轴对的面积加权 α，开口按 α=1 计入（近似为完全吸声）。完整填充最多每 **200 tick** 或听者离开旧填充时重扫；incomplete 填充每 200 tick 重试；`/cinema_acoustics` 强制重扫。填充只用于 RT60/调试，不改变 A1 的盒几何。
- 开口按 α=1 只是把逃逸能量视为完全吸收的 A1 近似；门洞通向另一房间的耦合混响尚未建模，留给后续 portal/耦合混响处理。
- 调试：`/cinema_acoustics` 强制刷新并输出房间、六个平面、材质、flood fill 体积/面积/开口、RT60、听者和附近扬声器。

### 7.2 直达声

**A2 当前实现（2026-11-08）**

- **距离衰减只做一次。** `CinemaAudioEngine` 在音频线程按 30 ms 平滑后的渲染半径 `r` 计算自由场振幅 `1 / max(r, 1 m)`，乘入 source gain；OpenAL 距离模型为 `AL_NONE`，source 位置只用于声像/HRTF，不再产生距离衰减。只有真实扬声器 source；缺少物理扬声器的声道不创建 source。
- **单个 4096-tap 直达 FIR**：目标幅度 = `onAxisEqGainDb(f) + gainDb(h, v, f)`（相对 1 kHz）− ISO 9613-1 空气吸收 + occlusion Butterworth 低通；on-axis、指向性、空气和遮挡低通全部在这一个 FIR 中，不再有独立的环境 FIR。宽带 `1/r` 和遮挡宽带衰减不进 FIR。
- **空气吸收**：ISO 9613-1:1993 `α(f,T,RH,p)`，路径取 `x = max(0, r - 1 m)`，即 **1 m、20 °C、50 % RH、101.325 kPa 为 0 dB 参考点**；1 m 及以内不产生空气吸收。开关/温度/湿度在 Mod Menu。实现值已与参考实现核对到约 `1e-7 dB/m`。
- **指向性**：见 7.4。直达声按“扬声器 → 听者”的实际几何查 H/V 数据，不使用固定皇帝位；`overallGain` = on-axis + H/V 在参考频率的电平（普通扬声器 1 kHz；低音炮为手动 band 的 `sqrt(low*high)`，无 band 时回退 `2*lowHz`），乘入 source gain；FIR 只保留相对该参考频率的形状。
- **遮挡**：见 7.6。宽带衰减乘入 source gain（30 ms 平滑），低通截止/阶数并入同一个直达 FIR；屏幕和 mod 家具对直达声透明。
- **缺少声道**：没有物理扬声器位置/朝向/型号时不创建该 direct source，不做距离/空气/遮挡虚拟 fallback。
- **source 增益**：`G_direct = BASE_GAIN · receiverVolume · speakerGain · overallGain(θ_listener,1kHz) · (1/max(r,1)) · 10^(-occlusionDb/20)`。频率形状只有一个 4096-tap FIR；`FirProcessor` 使用 overlap-add 和 1024-frame 交叉淡化，不做中间 16-bit 量化。
- **直达/反射共用构造器**：`CommonAcousticFirProfile` / `CommonAcousticFirDesigner` 统一计算 on-axis、H/V、空气、材质、遮挡和 Schroeder 目标；直达声 `taps=4096`，反射声 `taps=4096`。

**反射阶段（A2b/A2c-R，已实现）**

- 每个反射 tap 使用独立 OpenAL source；source 位置为镜像源 `s'`，只提供声像；距离 `L` 同样由 Java 按 `1/max(L,1)` 计算。
- 反射 source 增益为 `overallGain(θ_r,1kHz) · (1/max(L,1)) · R_mid · occlusionGain · speakerTrim`；其中 `R_mid = sqrt(1-α_mid)`，遮挡宽带 `occlusionGain = 10^(-attenuationDb/20)`。
- 频率形状由单个 4096-tap 全频带反射 FIR 构成：反射角 on-axis + 指向性（相对 1 kHz）、空气吸收、材质相对 `R(f)/R_mid`、遮挡低通；没有 Schroeder 高通或硬切。反射路径不再使用材质/遮挡 biquad，也没有 `trimGain()`。
- 反射 tap 不混入 5.1 直达声道，避免距离/空气/指向性/遮挡被重复应用。

### 7.3 一阶早期反射（镜像源）

A2b **不把 `room.valid()` 当作声学开关**。`room.valid()` 只表示 A1 房间盒子检测的置信度；
单面墙、半截墙、柱子、开放空间中的局部结构都可能产生有效的一阶反射。房间快照只作为
候选镜面的可选种子，真正的正确性由“R 处有真实墙面 + 两段路径可见”保证。

**候选镜面发现（以扬声器为中心）**

1. 对每个物理扬声器（包括 LFE），从声学中心沿一组可扩展的探测方向发射射线。
   当前为 26 方向：±X/±Y/±Z 六条轴线、12 条棱对角、8 条角对角；方向集合仍为常量。
   26 方向仍可能漏掉不与扬声器射线相交的局部墙，但不会产生错误 tap，只会少一些反射。
2. 射线命中实体方块面后，取命中点 `H` 和面法线 `f`，令 `n` 指向扬声器一侧，
   得到候选镜面 `(axis, coordinate, n)`。扬声器、座椅、投影仪、接收器等模组家具跳过；
   玻璃和屏幕可以作为反射面；空气、无碰撞形状、模组家具不作为镜面。
3. 房间快照中 `samples > 0` 的面作为可选种子加入候选；`samples == 0` 的 fallback 面跳过。
   即使 `room.valid() == false`，只要某个面是真实采样到的，仍然可以作为种子。
   A2c-R 起优先使用 flood-fill 边界补丁：`RoomFloodFill` 把空气/实体边界上的单位面按
   `(axis, plane, normal)` 分组并贪心合并为有界矩形补丁（最多 4096 个面、128 个补丁），
   通过 `AcousticRoom.reflectionSurfaces()` 暴露；补丁为空时才回退到六面盒平面。
   补丁仍只是候选种子，最终正确性由 R 处墙面验证保证。
4. 候选先按 `(axis, coordinate, normal)` 去重；同轴、同法线、坐标差 ≤ 0.10 m 且切向范围
   重叠/相邻的面合并为一个面。bounded 房间种子优先于 unbounded 射线面；两个 bounded 面
   只有切向范围重叠时才合并并取并集。这样墙面与前方 10 cm 内的屏幕/框架不会生成两个
   近共面 tap。`ReflectionProbe.wallAt` 的探针范围同步覆盖该容差，代表面与实际墙面相差
   不超过 0.10 m 时仍能取到真实材质。
5. 候选按 `(扬声器位置, 稳定房间几何 key, 方向集合版本)` 缓存；听者移动不需要重新发射发现射线。
   `AcousticRoom.reflectionKey()` 只包含边界/材质/fill 补丁，不随每 5 Hz 的 snapshot version 变化，
   避免房间没变时也重新发现平面、导致 planeKey 抖动。

**逐 tap 的第一阶验证**

对每个候选镜面 `p` 和扬声器 `s`：

1. `dS = (s - p0)·n`，`dL = (listener - p0)·n`；要求 `dS > 0` 且 `dL > 0`，
   即扬声器和听者在镜面同一侧。听者在墙外时不会生成穿墙反射。
2. 镜像源 `s' = s - 2·dS·n`；`t = dS / (dS + dL)`；
   反射点 `r = s' + t·(listener - s')`。
   若 `p` 来自房间快照且有切向边界，要求 `r` 落在边界内（带 0.10 m margin）；
   射线发现的镜面没有可靠边界，必须依赖下一步的墙面验证。
3. 路径长度 `L = |s' - listener|`；直达距离 `d = |s - listener|`；
   延迟 `Δt = (L - d) / c`，`c ≈ 343 m/s`；过小（< 1 ms）跳过，过大则按房间感知预算
   `min((order + 1) · roomDiagonal / 343, historySafe)` 逐阶拒绝。播放与诊断命令中的
   一阶路径同样使用该动态上限，不再固定 80 ms；超出上限的路径计入 `delayRejected` 并丢弃。
   `ImageSourceSolver.MAX_DELAY_SECONDS = 80 ms` 仅保留为未提供房间预算的调用默认值。
4. **R 处真的有墙**：从 `r + n·0.02` 向 `r - n·0.06` 做短射线，必须在约 0.1 m 内命中
   一个非空气、非模组家具、有碰撞形状的方块，且命中面法线与 `n` 一致。
   这一步排除门洞、窗洞、半截墙外的空气、同一平面但不同朝向的台阶侧面。
   命中方块的状态用 `AcousticMaterials.forState` 取该反射点的材质；不要用
   `occlusionForState` 的透明规则判断墙是否存在——屏幕/玻璃是反射面，不是空气。
5. **两段路径遮挡**：分别扫描 `s → r` 和 `r → listener`，两端各缩进约 0.05 m，
   避免射线打中反射墙自身。A2c-R 起被挡的 tap **不再丢弃**：两段的宽带衰减相加、
   截止频率取较低者、阶数取较高者，tap 以衰减后的增益和低通形状继续参与排序/播放，
   因此声音仍可绕过墙角或穿过薄障碍到达。透明规则与直达声一致：屏幕、模组家具透明；
   玻璃、木板、石墙阻挡。玻璃在 `r` 处作为反射面允许；玻璃在路径中间属于
   “透射 + 反射”的高阶路径，首版不做。
   **不能只检查 `s' → listener`**：那是虚拟直线，会穿过反射墙，真实声音走的是折线。
6. 通过验证后生成 `ReflectionTap`，记录
   `channel / planeKey / s' / r / L / Δt / material / gain / occlusion`。
   反射 source 的非距离增益（按频带计算）：

```text
G_reflection_source(f) = D(θ_s→r, f) · A(L, f) · R_p(f) · S_p(f)
R_p(f) = sqrt(1 - α_p(f))
```

   其中 `α_p(f)` 是能量吸声系数，`R_p(f)` 是压力反射系数；`D` 为按频带查 7.4 表的指向性；
   `A(L,f)` 是反射路径上的空气吸收；`S_p` 为散射/扩散修正（首版仍设 1，A2c-R 不实现散射）。
   该增益不含 `1/L` 距离衰减：A2b 的反射 source 与直达声使用同一 Java 规则 `1/max(L,1)`（context 为 `AL_NONE`），
   source 位置 `s'` 只提供声像。所有项按频带计算并做数值 clamp，
   clamp 只用于防止贴墙/零距离爆炸，不作为默认衰减。A2c-R 的实际拆分见 7.3.1：
   `tap.gain()` 携带中频 `sqrt(1-α_mid)/max(L,1)` 与遮挡宽带增益；单个 4096-tap FIR 携带
   on-axis/指向性、空气、材质相对形状和遮挡低通；一阶反射保持全频带。
7. 指向性 `D` 由 7.4 的 Spinorama 表按反射角查得；材质吸收 `R_p`、空气吸收 `A(L)` 已在上式按频带计入，
   不要在这些项之外再叠加一次“材质 HF 吸收”或“空气吸收”。
   A2c-R 已确定频带精度为 **3 频带材质目标 + 4096-tap 反射 FIR**，见 7.3.1；不再采用
   1/3 octave、运行时 biquad 或更长 FIR 作为首版方案。
8. 为每个反射 tap 分配一个独立 OpenAL source，位置设为镜像源 `s'`（相对听者坐标）；
   该 source 播放 `sourceChannel` 的延迟/滤波副本。Java 用 `s'` 到听者的距离 `L` 做 `1/max(L,1)` 衰减，
   source 位置只提供反射到达方向。**一阶/premium 不按 5.1 布局做 VBAP/最近声道路由，也不把 tap 混入直达声道；lazy 高阶 bus 的 VBAP 是独立的 A3-R3 路径。**
9. 每个扬声器最多保留若干最强 taps；A2b 全局上限为 24 个活动 tap/接收器（固定 32 source 池，留 8 个淡变余量）；每个 tap 一个 source，
   需要独立的 source/buffer 池，受 OpenAL source 数量、延迟线和 CPU 限制。
   选择 strongest 时，已存在的 tap 获得约 **1 dB 迟滞加成**，新 tap 需要明显更强才替换；
   per-speaker/receiver cap 边界不会因为微小增益变化来回抖动。
   tap 的稳定 key 用 `(speakerChannel, planeKey)`；新增淡入、消失淡出。

补充：

- 只做一阶；二阶及以上交给晚期混响。
- 镜面反射假设；不做衍射/边缘绕射。柱子、屏幕边框、家具的散射不建模。
- LFE 与其他声道一样参与早期/高阶反射，不强制低通、不单独削弱；低频管理与模态仍交给独立低频管理（多低音炮/模态 EQ，A5）。
- 不设置“反射比直达声低 6–12 dB”的固定默认值；每个 tap 的增益由距离、空气吸收、材质反射系数、指向性和散射项计算。UI 不提供 early gain trim，电平完全由物理模拟决定。
- 反射 source 的信号必须取自**未应用直达声空气吸收/指向性/遮挡的原始 `sourceChannel`**，再单独应用反射路径的 `A(L)`、`D(θ_r)`、`R_p`、`S_p`；不能复制已经处理过的直达声道，否则会双重滤波。
- 参数变化时交叉淡化 100–200 ms；延迟变化用分数延迟/交叉淡化，避免 zipper noise。听者/房间变化导致镜像源位置、`L`、延迟变化时，对 source 位置/延迟/增益做平滑，避免声像跳变。
- `room == null` 时仍可用扬声器射线工作；只有最终一个候选面都没有时，才没有早期反射。

#### 7.3.1 A2c-R：统一直达/反射 FIR、材质/遮挡与全频带反射

**统一原则**

- 宽带物理电平由 gain 负责，频率相关响应统一由 FIR 负责。
- 直达声和反射声共用 `CommonAcousticFirProfile` / `CommonAcousticFirDesigner`。
- 两者使用同一套 on-axis、H/V 指向性和 `overallGain` 语义：
  `overallGain = on-axis + H/V 在参考频率的电平`（普通扬声器 1 kHz，低音炮带内参考），不包含空气、材质、遮挡或 Schroeder。
- 唯一空间差异：直达声方向为“扬声器 → 听者”，反射声方向为“扬声器 → 反射点”。
- 直达声 **4096 taps**；反射声 **4096 taps**。所有频率形状只出现一次。

**直达声：单个 4096-tap FIR**

```text
targetDb(f) =
  onAxisEq(f) + directivity(h, v, f) - overallDb(1 kHz)
  - airAbsorption(r, f)
  + occlusionLowPass(f; fc, order)
```

- `overallGain` 乘入 source gain；FIR 的绝对频响按目标在参考频率（普通 1 kHz，低音炮带内参考）的电平缩放。
- 空气吸收、遮挡低通和指向性都在同一个 FIR 中；宽带 `1/max(r,1)` 和遮挡宽带衰减只在 gain。
- 不再有独立的环境 FIR。

**一阶反射：单个 4096-tap FIR**

- 反射 source 播放未经直达声处理的原始 `sourceChannel`。
- 最终 source gain：
  ```text
  tap.gain() × speakerTrim × overallGain(reference)
  ```
  - `tap.gain()`：`R_mid = sqrt(1-α_mid)` × `1/max(L,1)` × 两段遮挡的宽带线性增益。
  - `speakerTrim`：per-speaker 电平校准（`levelDb + speaker data gainDb`）。
- FIR 目标：
  ```text
  targetDb(f) =
    onAxisEq(f) + directivity(θ_reflection, f) - overallDb(1 kHz)
    - airAbsorption(L, f)
    + 20 log10(R_material(f) / R_mid)
    + occlusionLowPass(f; fc, order)
  ```
- **全频带反射**：一阶反射不使用 Schroeder 低通、高通或硬切；`f_s` 只作为房间
  统计/调试量，不再决定反射 FIR 的通带边界。没有 `trimGain()`；直达声和反射声
  都保留全频带。
- 目标就是上述各项相加；材质/遮挡自然作用在全频带。
- cepstrum 最小相位设计，**4096 taps @48 kHz**、8192 点 FFT；目标低于 -96 dB 的频点钳位；
  50 Hz–20 kHz 内目标高于 -40 dB 的频点误差超过 `FIR_WARNING_DB = 2.0 dB` 时记录 warning。
- 归一化参考：普通扬声器固定 1 kHz；低音炮用 `sqrt(low*high)`（无 band 时回退 `2*lowHz`，钳位 20–20000 Hz）。`overallGain` 按该参考频率的 on-axis/H/V（低音炮还包含箱体和手动带限）计算。
- FIR 的绝对频响按目标在参考点的电平缩放；taps 必须保留空气/材质/遮挡在参考点的实际值，
  不能把它们的参考点电平并入 `overallGain`。
- 缓存键：profile、角度 5°、路径 0.5 m、温度 0.5 °C、湿度 2 %、气压 0.1 kPa、
  材质、遮挡 cutoff 10 Hz + order、`f_s` 10 Hz；上限 2048 条，超限时按批淘汰而不是清空。
  单 daemon worker 异步设计，设计期间沿用上一个 FIR。直达设计预算为 12 次 burst + 20 次/秒，
  反射为 24 次 burst + 30 次/秒；优化后单次设计约 1–2 ms，移动时可接近 20 Hz 刷新。
  宽带遮挡 attenuation 不进入缓存键（只用于 gain）。

**Schroeder 频率**

```text
f_s = 2000 * sqrt(RT60_mid / V_eff)
```

- `RT60_mid` 为 Fitzroy 中频 RT60，`V_eff` 为 flood-fill 有效体积（无 fill 时回退盒体积）。
- 钳位 `[50, 2000] Hz`；RT60/体积无效时回退 1000 Hz。
- 几何镜像源模型使用完整的全频带反射 FIR；`f_s` 不再切掉或高通反射。低频模态/SBIR 仍由 A5 单独处理，但一阶反射保留低频内容。
- `/cinema_acoustics` 输出 `fs=` 和反射 FIR 的 `state/taps/maxErr/overall`。

**材质三频带**

- 材质表仍是低/中/高三个八度带能量吸声系数，几何中心：
  `sqrt(125·250) ≈ 176.78 Hz`、`sqrt(500·1000) ≈ 707.11 Hz`、`sqrt(2000·4000) ≈ 2828.43 Hz`。
- 反射压力系数 `R = sqrt(1-α)`；以中频为 0 dB，求低频/高频相对目标：
  `20·log10(R_band / R_mid)`，目标钳位 ±36 dB。
- 频率形状复用原来的低架 250 Hz Q≈0.707 + peaking 707.11 Hz Q=1.0 + 高架 2828.43 Hz Q≈0.707
  目标曲线，但只在设计时计算幅度，**不再生成运行时 biquad**。
- `R_mid` 只进入 `tap.gain()`；FIR 只使用相对形状。
- 三段增益都小于 0.01 dB 或材质相等时，材质曲线为 0 dB。

**反射路径遮挡**

- 两段路径各用与直达声相同的 `OcclusionScanner` 扫描；合并规则：
  宽带衰减相加（上限 40 dB）、截止频率取较低者、阶数取较高者。被挡 tap 保留并衰减，不丢弃。
- 宽带衰减只进入 `tap.gain()`；截止/阶数转换为 FIR 中的 Butterworth 幅度目标：
  `-10·log10(1+(f/fc)^(2n))`，不再使用 `OcclusionEq` 或 `BiquadProcessor`。
- 直达声也使用同一原则：宽带遮挡在 gain，低通形状在 4096-tap 直达 FIR。

**flood-fill 边界种子**

- `RoomFloodFill` 在统计实体边界时把每个单位面交给 `ReflectionSurfaceMerger`：
  按 `(axis, plane, normal)` 分组，贪心合并为最大矩形补丁；面数上限 4096、补丁上限 128。
- 补丁材质按面积加权平均，暴露为 `RoomFill.reflectionSurfaces()`；
  `AcousticRoom.reflectionSurfaces()` 优先返回补丁，没有补丁时回退到 A1 六面盒平面。
- 这些补丁只作为镜像发现的 bounded 种子，仍由 `ReflectionProbe.wallAt` 在实际反射点验证。

**本阶段不做**

- 不实现散射/扩散修正（`S_p = 1`）；不实现衍射/边缘绕射；不做二阶及以上反射。
- 不用直达声 FIR 代替反射 FIR；两者都是 4096 taps，但方向、材质和遮挡目标不同，共用同一套目标构造器和 `overallGain` 语义。

### 7.4 扬声器指向性（Spinorama 实测数据）

> **计算方法已定（2026-11-06，2026-11-08 修订）**：实测 JBL A180 等原始 H/V 曲线在极端角度无法用 15 个 PEQ 满足全频段 ±1 dB，因此使用最小相位 FIR。直达声使用**单个 4096-tap FIR**，目标 = on-axis EQ + H/V 相对指向性 + 空气吸收 + 遮挡低通，`overallGain` 为 on-axis + H/V 在参考频率的电平（普通 1 kHz，低音炮带内参考）。反射路径使用 **4096-tap 全频带 FIR**，方向为扬声器→反射点，在同一目标上再加入材质相对响应和遮挡低通；两者共用 `CommonAcousticFirProfile/Designer`。实测样本最大误差约 1.1 dB；8192 taps 可降到 <0.4 dB，但卷积成本约为三倍，按性能优先两者都选 4096 taps。

**范围**

- 只做扬声器箱体指向性，不做原始声源指向性；5.1 bus 已经混合，无法恢复每个原始声源的方向。
- 指向性同时用于：直达声（扬声器 → 听者的辐射角）和一阶反射（扬声器 → 反射点的辐射角）。不用于 EAXReverb 的 `REFLECTIONS_PAN` / `LATE_REVERB_PAN`。

**数据源与格式**

- 用户提供的 ASR/Spinorama 数据：只读取每个型号的 `SPL Horizontal.txt` 与 `SPL Vertical.txt`；**CEA2034、Directivity Index、Early Reflections 等派生文件全部忽略**。
- 从 H/V 取三组数据：**水平指向性**、**垂直指向性**、**轴上响应**（`On-Axis` 列）。
  归一化时用轴上响应作为每个频带的 0 dB 参考；H/V 两切面做 separable 近似，不做 3D 重建。
- 保留原始 194/200 点频率网格，不降采样、不平滑、不量化；源数据 36 个角度 + 补 `-180°` = 37 行。
- 不再使用 `quality` 字段；只记录 `source` 与 `license`。21 个型号均为 ASR `CC BY-NC-SA 4.0`。
- 生成 profile 写到本地 `run/cinema/speaker_data/profiles/`，不打包进 mod；转换器见 `docs/examples/speaker_data/convert_spinorama.py`。

**当前数据覆盖**

| 方块类型 | 型号数 | 说明 |
|---|---|---|
| floorstanding | 4 | JBL A180、KEF R11 Meta、Polk T50、Revel F206 |
| bookshelf | 13 | Adam T5V、Ascilab F6B、Edifier MR4、Genelec 8351B、JBL 308P MkII、Kali LP6、Neumann KH80/KH120 II/KH150/KH310、PreSonus Eris 3.5 Gen 2/E5 XT、Topping MA4 |
| center | 4 | Ascilab C8C、JBL Project Array 880 Center、KEF Reference 4C、Revel C208 |
| subwoofer | 0 | 没有合适的 ASR H/V 数据；继续使用内置 `sub-sealed-omni`/`sub-sealed-cardioid`/`sub-ported-omni`/`sub-ported-cardioid` |

- 方块是风格化模型，不需要与真实型号完全一致；但要在 tooltip/文档中写明“指向性 profile 来源”，避免误导。
- 低音炮：内置 `omni`/`cardioid` 模式；箱体 `sealed`/`ported` 的解析低频响应和手动 Low/High 带限已接入 FIR/源增益；如果找到高质量 sub 测量，再替换。LFE 与其他声道一样参与反射；多低音炮路由/模态仍归 A5。

**角度与坐标**

- 扬声器朝向由 **36 档声学 yaw** 定义（对齐工具设置，10° 步进；正方向 = 面向扬声器时玩家右侧）；方块 `FACING` 只保留放置基准，实际模型由 `SpeakerBlockEntityRenderer` 按声学 yaw 旋转。声学中心按模型取高音/驱动轴：落地 +1.31 m、书架 +0.77 m、中置 +0.33 m、低音炮 +0.48 m（相对方块 y），再沿朝向向前面板偏移 0.45 m。
- **角度定义采用 ANSI/CTA-2034-A §5.1 与 Figure 1**：0° 是 reference axis（on-axis）；正水平角在面向扬声器时指向听者右侧（即扬声器自身左侧）；正垂直角向上；+180° 与 -180° 是同一个后方点。源数据只有 +180°，导入时补一行 -180°，SPL 与 +180° 相同；H/V 表均为 -180..180 共 37 行。
- 由世界坐标方向 `d`（扬声器 → 听者或反射点）计算：`f` 为扬声器前方单位向量，`u` 为世界上方，`r = normalize(cross(u, f))`（面向扬声器时的听者右侧）；`θh = atan2(dot(d, r), dot(d, f))`，`θv = asin(clamp(dot(d, u), -1, 1))`。`θh` 归一化到 -180..180，`θv` 到 -90..90；H/V 表做双线性插值。
- 指向性归一化：每个频带减去 `onAxisSpl[band]`，只保留相对指向性。轴上 EQ 使用 `onAxisEqGainDb(f) = onAxisSpl(f) - onAxisReferenceDb`；`onAxisReferenceDb` 是**全频段能量平均** `10*log10(mean(10^(SPL/10)))`，对每个 on-axis 采样点等权（原始网格为对数间隔，近似 log-frequency 等权，不是线性频率积分），用来归一化整体响度。A2 起 `onAxisEqGainDb` 与 H/V 相对指向性相加后一起进入直达声 FIR。

**渲染**

- **直达声 FIR**：目标幅度 = `onAxisEqGainDb(f) + gainDb(h, v, f)`，即实测 on-axis 频响 + 相对指向性；减去 1 kHz 总偏移后，用 cepstrum 法设计 **4096-tap 最小相位 FIR @48 kHz**。4096 taps 的实测误差约 1.1 dB（Genelec 8351B 最差）；1 kHz 偏移作为独立 source gain，不进入 FIR。
- **on-axis 聆听**：D=0，FIR 仍保留 `onAxisEqGainDb(f) - onAxisEqGainDb(1k)`，所以听到的是该型号实测轴向曲线（以全频段能量平均归一化），不再是平直参考。未测量/omni profile 的 on-axis EQ 为 0，仍为直通。
- **缓存**：角度量化到 **5°**，按 profile、角度、路径、空气、遮挡 cutoff/order、`f_s` 组合缓存；直达 4096-tap / 反射 4096-tap FIR 在单个 daemon worker 上异步设计，设计期间沿用上一个 FIR，避免卡渲染线程。缓存上限 2048 条，超限按批淘汰；直达设计为 12 次 burst + 20 次/秒，反射为 24 次 burst + 30 次/秒。
- **音频路径**：每个扬声器通道在 `CinemaAudioEngine` 中用 overlap-add FFT 卷积应用单个 4096-tap 直达 FIR；引擎按 **2048 frame**（≈42.7 ms）小块排队，4 个缓冲 ≈171 ms 前瞻，使更新不必等 0.5 s 解码块。卷积核 4096 taps 的 tail 跨块保留；FIR 改变时旧/新滤波器并行运行 **1024 frame（≈21 ms）**线性交叉淡化，旧路径淡出后丢弃，避免块边界换系数产生 click；seek/flush 时清空。FIR 输出保持 **32-bit float**（`AL_FORMAT_MONO_FLOAT32`），允许目标形状在 source gain 之前超过 0 dBFS；只有 `AL_EXT_FLOAT32` 不可用时才回退 16-bit 并在最终转换处钳位。旧实现直接把 FIR 输出写成 short，导致 JBL A180 正轴 +2.48 dB、垂直 20° +9.87 dB 的峰被硬削，是实测过载失真的原因。
- **声学中心**：source 位置使用 `SpeakerBlockEntity.acousticFrontPosition()`（block 模型偏移 + 0.45 block 前面板偏移；默认 1.00 m/block 时等于米）；直达角、Java 距离衰减和遮挡扫描都用该位置，距离公式在边界处转米。
- **声像更新**：20 Hz 的 listener-relative 位置跳变在音频线程内用 **30 ms** 时间常数、约 200 Hz 分别插值半径和球面方向（slerp）；不动 OpenAL listener，不增加解码/视频延迟。视角 yaw 直接取 `getViewYRot()`，俯仰到 ±90° 时不会退回固定北方。
- **反射**：A2c-R 使用独立 **4096-tap** 最小相位 FIR，角度为“扬声器 → 反射点”，目标幅度为
  `onAxisEqGainDb(f) + gainDb(θh, θv, f) - airAbsorption(L, f) + materialRelativeDb(f) + occlusionLowPassDb(f) `；
  一阶反射保持全频带，不在 `f_s` 做高通或硬切。`overallGain` 与直达声相同：on-axis + H/V 在参考频率的电平（普通 1 kHz，低音炮带内参考），不含空气/材质/遮挡。
  材质三频带形状和遮挡低通都进入同一个 FIR，不再使用 biquad；详见 7.3.1。散射项 `S_p` 仍为 1。
  反射信号取自未经直达处理的原始 `sourceChannel`，因此反射角指向性/空气/材质/遮挡都只应用一次。
- **限制**：FIR 是 separable H/V 的最小相位近似，不是完整 3D balloon；最小相位会改变相位但不改变目标幅度。极端角度若个别频点超过 1 dB，worker 会记录 warning，命令可查看 `maxErr`。

**数据管线**

1. 选型号/测量版本，记录 source/license；`quality` 字段已删除。
2. 只读取 `SPL Horizontal.txt` / `SPL Vertical.txt`；不使用 CEA2034、Directivity Index、Early Reflections 等派生文件。
3. 解析原始角度/频率/SPL 与轴上响应；**保留原始 194/200 点频率网格，不做 1/3 octave 降采样**；补 `-180°` 行（= `+180°`）。
4. 用 on-axis 全频段能量平均计算 `-3 dB` 频率范围（取网格内最低/最高达标频点，边界插值），写入 `frequencyRange`（四舍五入到 1 Hz）；保留原始 on-axis 绝对 SPL。
5. 生成 JSON profile 到本地 `<game>/cinema/speaker_data/profiles/`，**不打包进 mod**；转换脚本为 `docs/examples/speaker_data/convert_spinorama.py`。
6. 运行时只读表，不在音频线程解析 JSON；启动/资源重载时加载。
7. 数据文件单独标注许可证；不默认并入 CC0 代码许可。

**许可（重要）**

- Spinorama 测量数据默认 **CC BY-NC-SA 4.0**：署名、非商业、相同方式共享；测量特定条款优先。
- 项目代码目前是 CC0；可以把代码与数据分开授权，但发布包必须包含 attribution/license、标明对数据的修改（changes），且不能把数据用于商业用途。
- 若未来要商业化/闭源分发，必须：取得权利方许可、改用许可宽松的测量、或让用户本地导入数据（不随模组分发）。
- 这不是法律意见；发布前需要确认每个 measurement 的 source/license，并在仓库加 `docs/THIRD-PARTY.md`/数据目录 LICENSE。

#### 7.4.1 Speaker Data 实现（本地 profile / 客户端 GUI）

已落地的 speaker data 方案（本地 profile、客户端 GUI、求值与直达声 FIR）：

- **内置低音炮模式**：箱体 `sealed`/`ported` × 指向性 `omni`/`cardioid` 四种组合：`sub-sealed-omni`（默认）、`sub-sealed-cardioid`、`sub-ported-omni`、`sub-ported-cardioid`。旧 id `sub-omni`/`sub-cardioid` 自动迁移到 sealed 变体，`sub-reflex-*` 自动迁移到 ported 变体；JSON `enclosure` 仍接受 `bass-reflex`/`bass_reflex`/`reflex` 作为 `ported` 的旧别名。
  - 心形按 3D `0.5 * (1 + cos θ)` 计算，0° = 0 dB，90° ≈ -6 dB，180° 截断到 -90 dB。
  - enclosure 不再只是元数据：内置/未测量低音炮由 `SubwooferAcoustics` 生成解析低频响应。sealed 使用二阶 Butterworth 高通，转折频率 = profile 的 -3 dB 低边（内置 **30 Hz**）；ported 使用四阶 Butterworth 高通，转折频率 = profile 低边（内置 **20 Hz**），因此 ported 在 20–30 Hz 下潜更深、极低频滚降更陡。measured 低音炮直接使用实测 on-axis 曲线，跳过解析箱体模型，避免重复计算。
  - 手动 Low/High（10–1000 Hz）不再只是 UI：`SubwooferBand` 用二阶 Butterworth 高通/低通对实现实际带限；默认跟随 profile 范围（sealed 30–200 Hz、ported 20–200 Hz）。低音炮 FIR/源增益参考频率为 `sqrt(low*high)`（无 band 时回退 `2*lowHz`，钳位 20–20000 Hz），`overallGain` / `onAxisDirectivityDb` 包含箱体和手动带限，避免在 1 kHz 处把低音炮增益算没。
  - **默认 band 与箱体叠加的已知后果**：manual band 默认低边等于 profile 的 -3 dB 低边，因此 band 高通会叠加在箱体/实测低边之上。内置 sealed（30–200 Hz + 二阶箱体 30 Hz）在 30 Hz 合成约 -6 dB，实际 -3 dB 约 **37 Hz**；内置 ported（20–200 Hz + 四阶箱体 20 Hz）在 20 Hz 合成约 -6 dB，实际 -3 dB 约 **23 Hz**。若要保持箱体本身的 -3 dB 对齐，需要把 manual low 调低（例如 10 Hz），或后续把 band 默认低边与 profile 解耦。
  - 其他箱体先提供 `unmeasured`（omni 占位）profile，等真实 Spinorama 数据导入。
- **本地 profile**：`<game>/cinema/speaker_data/profiles/*.json`；支持把 `.json` 拖到 GUI 导入，文件大小限制 1 MB。旧 `speaker_specs` 与更早的 `speaker_directivity` 文件夹会**直接删除，不做迁移**。
- **三组原始测量数据**：measured profile 包含水平指向性、垂直指向性、轴上响应（`onAxis`）；三者使用同一 SPL 尺度，原始频率网格不降采样。H/V 表补 `-180°` 行，范围 -180..180。
- **简单参数**：`SPL gain dB` 始终可编辑；**非低音炮 measured profile 的 low/high Hz 固定为 profile 的 `-3 dB frequencyRange`，GUI 只读**；低音炮始终保留**手动**低频管理频带（10–1000 Hz，默认跟随 profile：sealed 30–200 Hz、ported 20–200 Hz），profile 的 -3 dB 范围单独显示。低音炮和 `unmeasured`/analytic profile 可以编辑 low/high Hz。Profile 按钮打开分页选择器，**所有 profile 直接可选，不再循环**。类型默认保存到 `settings.json`，具体扬声器保存到 `assignments.json`。
- **角色选择**：per-speaker GUI 内直接循环合法角色；点击即通过 C2S `SpeakerRolePayload` 提交到服务端，服务端校验距离/方块/箱体类型后写入 block entity。
- **按扬声器保存**：`assignments.json` 以“维度 + 方块坐标”为 key，保存该扬声器自己的 profile 和参数；没有 assignment 的扬声器回退到类型默认。
- **求值**：`SpeakerDataProfile.gainDb(horizontal, vertical, frequency)`；measured profile 对 H/V 表做频率/角度插值，减去轴上响应，再以 separable（dB 相加）方式合成；结果 clamp 到 **-90..+12 dB**。
- **频率范围**：取 on-axis 测量网格中相对全频段能量平均仍在 -3 dB 以内的**最低/最高**频点，边界向相邻的阈值以下频点插值，结果四舍五入到 1 Hz；内部凹陷不会截断范围，测量边界处没有交点时使用测量边界。measured profile 的 -3 dB 范围在加载时重新计算，JSON `frequencyRange` 只作为无法计算时的回退，因此旧的 -10 dB profile 会自动迁移。求值/FIR 仍使用完整测量网格，不按 -3 dB 范围截断，以保留测量到的滚降。
- **轴上 EQ 归一化**：`onAxisEqGainDb(f)` 保留原始 on-axis 形状，减去全频段能量平均电平，使不同型号的整体响度可比；A2 已与指向性一起并入直达声 FIR。
- **入口**：空手右键扬声器方块打开该扬声器的 speaker data GUI；角色选择在 GUI 内。`/cinema_speaker_data` 是类型默认的调试入口；`reload` 重扫文件夹，`info` 打印每类当前 profile，`test <type> <h> <v> <hz>` 打印指定角度/频率的指向性增益和轴上 EQ 增益。
- **示例/转换器**：`docs/examples/speaker_data/`（含 synthetic 测试表、cardioid 简单 profile 和 `convert_spinorama.py`）。
- **边界**：A2d 已把 profile 应用到单个 4096-tap 直达 FIR；A2c-R 反射使用独立 4096-tap 全频带 FIR，按“扬声器→反射点”角度查表，加入材质相对形状和遮挡低通；`SPL gain dB` 已进入 `speakerGain`；on-axis EQ 已并入两条 FIR。早期 spike 的 3 频带/15-PEQ 方案未用于直达声指向性；反射材质曲线只在设计时计算为目标幅度，不再生成运行时 biquad。
- **暂停**：GUI 是否暂停由 Mod Menu 的 `Pause game in device GUIs` 控制，默认 false；单机打开面板不会暂停集成服务器/播放。
- **许可**：内置 profile 和 synthetic 示例是项目自带/CC0；真实 ASR/Spinorama 数据为 CC BY-NC-SA 4.0，profile 只作为本地用户数据存在，GUI 会显示 source/license。

#### 7.4.2 Spinorama API 使用（2026-11 核对）

**访问方式**

- Base URL：`https://api.spinorama.org`
- API 不是匿名公开读取：缺少 key 返回 `401 Unauthorized`（`www-authenticate: Bearer`）。
- 需要向 `pierre@spinorama.org` 发邮件人工申请，主题建议：
  `[AUTH]: API access request - <你的名字/项目>`；说明身份、用途、是否发布/再分发、是否商业、预计请求量。
- 请求头：`Authorization: Bearer <API_KEY>`。key 不能放 URL、公开仓库、浏览器端应用或模组发布包。
- key 有有效期；丢失/泄露要申请吊销和替换。key 数据库不可用时返回 `503`。

**端点**

```text
GET /v1/brands
GET /v1/speakers
GET /v1/speaker/{speaker_name}/metadata
GET /v1/speaker/{speaker_name}/versions
GET /v1/speaker/{speaker_name}/version/{version}/measurements
GET /v1/speaker/{speaker_name}/version/{version}/measurements/{measurement_name}
    ?measurement_format=json   # 默认 json；png/jpg/webp 仅在图存在时
```

- 名称要 URL 编码：`Genelec%208341A`、`SPL%20Horizontal`、`On%20Axis`。
- 先查 `measurements` 列表，不要假设每个测量名都存在；部分测量有 `_unmelted` 变体。
- API 不提供 Erin's Audio Corner 的测量；EAC 数据需要另找来源并遵守其许可。

**返回格式**

站点实际加载的测量 JSON 是 Plotly 格式：

```json
{
  "data": [
    {
      "name": "-170°",
      "x": {"dtype": "f8", "bdata": "..."},
      "y": {"dtype": "f8", "bdata": "..."}
    }
  ],
  "layout": {}
}
```

- `bdata` 是 base64 编码的 little-endian `float64` 数组；`x` 是频率 Hz，`y` 是 SPL dB。Python 解码：

```python
import base64
import numpy as np

def decode_bdata(obj):
    return np.frombuffer(base64.b64decode(obj["bdata"]), dtype="<f8")
```
- `SPL Horizontal` / `SPL Vertical` 的 `data` 包含角度 trace（名字如 `-170°`、`90°`、`180°`）、一个 `ON`（轴上）trace，以及 `Band` / `Trend line` / `Midrange` 辅助 trace。
  - 构建 H/V 行时：角度 trace 用名字去掉 `°`；`ON` 作为 0°；其他名字忽略。
  - 实测 `ON` 与 `On Axis` 在 1 kHz 的值一致，说明两者同一 SPL 尺度。
- `On Axis` 里也有 Band/Midrange 辅助 trace；筛选 `name == "On Axis"` 的 trace。

```python
# H/V 行
rows = []
for t in data:
    name = t["name"]
    if name == "ON":
        angle = 0.0
    elif name.endswith("°"):
        angle = float(name[:-1])
    else:
        continue  # Band / Trend line / Midrange 等
    rows.append((angle, decode_bdata(t["y"]), decode_bdata(t["x"])))
```
- `SPL Horizontal Contour` / `SPL Vertical Contour` 是 `x`/`y`/`z` 网格，`z.shape = [angles, frequencies]`；数据更密但解析更复杂，首版用线切面即可。
- API 的 JSON 结构需要拿到 key 后实际验证；上面的结构来自站点同源静态 JSON。

**转换到本模组格式**

1. 读取 `On Axis`：`frequencies = x`，`onAxis = y`，保留原始频率网格。
2. 读取 `SPL Horizontal` / `SPL Vertical`：每个 trace → `{angle, spl}`；补 `-180°` 行（= `+180°`）。
3. 不重采样、不降采样、不量化；允许 194/200 点原始网格（max 256）。
4. 用 `onAxis` 归一化 H/V（H/V 与 onAxis 必须是同一 SPL 尺度）。
5. 由 on-axis 的 -3 dB 范围计算 `frequencyRange`；参考为全频段能量平均，取网格内最低/最高达标频点并插值边界，结果取整到 1 Hz。
6. 写出本模组的 measured profile：
   `frequencies`、`onAxis`、`horizontal`、`vertical`、`frequencyRange`、`source`、`license`；**没有 `quality`**。
7. 当前模组的本地导入器**不接受原始 Plotly JSON**，只接受转换后的 `speaker_data` JSON；转换器见 `docs/examples/speaker_data/convert_spinorama.py`。生成的 profile 只写入本地游戏目录，不打包进 mod。

**静态站点 JSON（API 不可用时的备选）**

- 站点页面本身会加载同目录 JSON，例如：
  `https://www.spinorama.org/speakers/Genelec%208341A/ASR/asr-horizontal/SPL%20Horizontal.json`
  `.../On%20Axis.json`
- 这些文件可公开访问，但仍是测量数据，受 CC BY-NC-SA 4.0 约束；不是官方 API 的稳定接口，页面结构可能变。
- 如果只是本地生成 profile，可以用它们做 A1d 转换测试；正式工具优先用 API + key。

**key 使用建议**

- 只在本地转换工具/脚本中读取环境变量，例如 `SPINORAMA_API_KEY`；不要写进仓库、日志或 GUI。
- 模组运行时不需要 Spinorama key；它只读取本地 `speaker_data` JSON。
- 申请和再分发前确认测量 license；API key 不授予商业使用权，也不覆盖测量许可。

### 7.5 晚期混响

**当前实现：几何晚期总线（2026-11-12）**

> **FDN 已删除。** 2026-11-08 的 64-line FDN 听感验收不通过（高频“沙沙”、低频不足、整体音色不平衡）；几何 `LateReflectionBus` 已经接管晚期场，因此 FDN DSP、RT60/pre-delay/DC 高通/阻尼、Hadamard 去相关和 `LateReverb*` 类已全部移除。历史阶段曾默认关闭（`DEFAULT_LATE_REVERB=false`，配置版本 2 会把旧配置迁移为 false）；当前配置版本 9 默认开启（见文首补充）。晚期场现在只由几何路径生成；低频模态/SBIR 归 A5。

**A3 重做：order-2/3/4 geometric late bus（2026-11-08 起）**：`ImageSourcePathSolver` / `ReflectionPathTap` 用现有 `MirrorPlaneDiscovery`、`ReflectionProbe.wallAt` 和分段遮挡递归生成高阶镜面路径。真实房间（`/cinema_acoustics paths`）：候选 planes 60–69/扬声器；2 阶 105 条，3 阶累计 418 条（visits 391k，全组约 34–42 ms），最大延迟 140 ms，最强 0.108；4/5 阶在 200k visit cap 下 truncated，暂不追。`LateReflectionBus`（6 声道、512 tap cap、每 tap delay/gain + 一阶低通；history 与延迟上限见 2026-11-09 房间感知预算）已接入 `CinemaAudioEngine`，复用 lazy wet source；`AvReceiverPlayback` 在 5 Hz 反射更新里发布 taps。`lateReverb` 开关驱动几何 bus；历史阶段默认关闭（当前配置版本 9 默认开启）；30 ms fade-in、seek/reset 后重新应用 taps。order-4 采用两阶段动态调度：动态稳态按 listener 移动 EMA 取 150–600 ms；phase fast 也使用可恢复 `ImageSourcePathSolver.Session`，每个 client tick 只跑 4 ms，按扬声器逐步完成 order-3；phase deep 同样每 tick 4 ms 完成 order-4（默认 visit cap 200k、path cap 512）。两阶段都不再按 200 ms 批量求解。移动 >0.15 m 中止。**premium per-tap**：一阶 24 + 最强 16 条二阶 + 8 条三阶走完整 4096-tap FIR；其余路径进 bus 并从 bus 剔除；反射池当时为 56，2026-11-21 起 128 source 预算下为 98（24 wet 点），bus maxTaps 512。低频模态仍走 A5。

**2026-11-09 修正与最终架构**：LFE 已接入全部几何路径（一阶/二阶/三阶/四阶）和 premium/lazy 分类；**2026-11-21 起 lazy wet 改为“物理扬声器 + 反射 ghost”动态点（上限 24），LFE 作为输入源声道参与，但不再单独输出到 LFE wet source**。LFE 不强制低通、不单独削弱。最终架构：

- **Premium**：保留独立 `ReflectionSource`，精确位置、独立延迟、4096-tap FIR、材质与遮挡。
- **Lazy**：进入 `LateReflectionBus`，按真实扬声器布局做 VBAP，避免为弱反射/高阶反射创建大量 OpenAL source。
- 每个 lazy tap 保存 delay、gain、damping、到达方向和 VBAP 权重；到达方向取 **listener → 最后反射点**；VBAP 权重做能量归一化。
- 映射失败时依次回退：**精确 3D VBAP → 水平 VBAP → 最近扬声器 → 扩散 fallback**。
- LFE 作为源声道参与完整路径与 VBAP；LFE 扬声器不作为普通 VBAP 输出目标，低频发送由 A5 单独处理。
- Premium/lazy 划分依据路径增益、延迟、方向稳定性和资源预算。

**2026-11-09 A3-R3 lazy VBAP 已实现**：`Vbap.java` 实现精确 3D VBAP → 水平 VBAP → 最近扬声器 → 扩散 fallback，输出排除 LFE，权重能量归一化。`LateReflectionBus.Tap` 保存输入声道、delay、gain、damping、到达方向和输出声道/权重数组，bus 将每个 tap 累加到多个输出声道；`AvReceiverPlayback` 用 **listener → 最后反射点** 的方向（经 `toListenerSpace`）调用 VBAP，未配对声道不作为输出目标，无物理布局时回退到输入声道。LFE 作为源声道参与完整路径与 VBAP；LFE 扬声器不作为普通 VBAP 输出目标，低频发送由 A5 单独处理。**L2a 起 VBAP 输入为全部物理扬声器 + 各自 5.1 声道映射**：同一 5.1 声道可有多只物理扬声器，VBAP 权重先按扬声器计算，再在 `LateReflectionBus.Tap` 中合并到实际输出声道。95 项测试通过；已通过游戏内听感验收。

**2026-11-09 房间感知几何延迟预算（方案 A）**：固定延迟上限在大型房间会截断本来有效的 order-3/4 路径。现在由 `ReflectionDelayBudget` 统一给出逐阶上限：

```text
maxDelay(order) = min((order + 1) · roomDiagonal / 343,
                      historySafe)
historySafe     = min((262144 - 2048) / 48000,
                      262144 / 48000) ≈ 5.419 s
```

- `roomDiagonal` 是 A1 房间盒对角线；路径每段都在盒内，因此 `(order + 1)` 段是保守上界，与声源位置无关。**不再有 1.30 s 的独立几何硬上限**；RT60 本身也不设上下限。
- 一阶、order-2、fast order-3、deep order-4 与 `/cinema_acoustics paths` 全部使用同一预算；播放路径不再有独立的 80 ms 一阶上限或 300 ms 默认上限（`ImageSourceSolver`/`ImageSourcePathSolver` 的无预算调用默认值仍分别为 80/300 ms，仅用于未提供房间快照的入口）。**2026-11-14 起，几何 late bus（order-2/3/4）改用下文“听感门限 + RT60 上限”，不再使用房间盒对角线；一阶/早期反射仍使用本预算。**
- 超出该阶上限的路径在求解阶段丢弃；`SolveStats.delayRejected` 累计数量。没有可用房间盒时回退为 `historySafe`，避免在首次房间检测前拒绝所有反射。
- raw history 与 late bus history 都是 **262144 frame**；6 声道 float 各约 6 MiB，两条历史合计约 **12 MiB/接收器**。
- premium per-tap 的 order-2/3 仍限制在 **150 ms** 内并使用完整 4096-tap FIR；更长的 order-2/3/4 路径进入 `LateReflectionBus`，只有 delay/gain/damping/VBAP，没有 per-tap FIR。
- 诊断：`/cinema_acoustics` 输出 order-1/2/3/4 上限与 `historySafe`；`paths` 输出当前阶上限、`dropped` 和总计 `delayDropped`；接收器日志输出房间尺寸、`maxDelay`、`order2Dropped`，fast/deep 日志输出各自 `maxDelay` 与 `dropped`。

**2026-11-14 late bus 听感门限与 RT60 延迟上限**：房间盒对角线 `(order + 1) · roomDiagonal / c` 不再作为 late bus tap 的听感上限；它只保留给一阶/早期反射和求解器容量。几何 late bus 现在以听者位置的直达声为参考：

```text
P_direct      = Σ (g_i · occlusion_i / max(1 m, d_i))²
L_direct_dB   = 10 · log10(P_direct)
lateFloorDb   = -60 dB（相对直达声，配置 lateFloorDb）
P_floor       = P_direct · 10^(lateFloorDb / 10)
keep tap      ⇔ tap.gain² ≥ P_floor
maxDelay      = min(historySafe,
                    RT60_mid · (-lateFloorDb) / 60)
```

- `-60 dB` 对应一个完整 RT60：`maxDelay = RT60_mid`；如果以后改 `-40 dB`，上限自动变为 `RT60_mid · 40/60`。
- **不再有 1.30 s 硬上限**；`historySafe ≈ 5.419 s`（262144-frame 历史环）是唯一剩余容量边界，RT60 本身不设上下限。
- 门限在 receiver master、channel gain 之前定义，因此调音量不改变接受的 tap 集合。直达与 tap 使用同一 speaker/FIR/遮挡/距离域。
- 没有直达声（`P_direct = 0`）时 `P_floor = +∞`，不接受任何 late tap。
- 实现：`LateReflectionAudibility` 提供 `directPower` / `floorPower` / `maxDelaySeconds` / `audible`；`AvReceiverPlayback` 在布局更新时算 `P_direct`，在反射更新时按房间 `rt60MidMeters()` 算 `maxDelay`，并在 `busTaps` / `lateTapFromPath` 过滤；`LateReflectionBus.setTaps(taps, maxDelay, minGain)` 与 `CinemaAudioEngine.setLateReflectionTaps(..., maxDelay, minGain)` 在音频线程再执行一次同样的边界检查。
- 修改 `lateFloorDb` 会作废 fast/deep 稳态并重新发布 order-2/3/4 taps；房间/听者变化仍按原有 5 Hz / 移动阈值处理。
- 诊断：`/cinema_acoustics` 输出 `late floor`、`direct`、`tapFloor`、`RT60`、`lateMaxDelay`；接收器日志输出 `lateMaxDelay`、`rt60`、`floor`、`busDroppedFloor`、`busDroppedDelay`。
- 测试：`LateReflectionAudibilityTest`（-12 dB 直达 → -72 dB 门限、相对/绝对、RT60 推导、无直达）、`LateReflectionBusTest`（gain floor + delay cap）、`DirectPropagationDelayTest`（直达 δ 与反射 offset 一致性）。

**2026-11-15 移动 pop 修复**：`LateReflectionBus` 的 `Tap` 增加稳定 `sourcePathKey`；`setTaps` 按 key 匹配，保留仍存在的 tap 的阻尼状态和淡变包络，新增 tap 淡入，删除 tap 做 30 ms 淡出，不再每次替换都清空 `tapStates` 或让整条总线从 0 重启。移动阈值统一用 `AcousticScale.metersToBlocks` 转成 block 后再与 `distanceToSqr` 比较；纯移动触发反射更新的间隔限制在 100–200 ms，late path reset 另有 **200 ms 最小间隔**；移动 reset 不再立即清空 `premiumOrder3Sources`，避免 order-3 premium 8→0→8 的空窗。`lateBusFloorPower` 量化到 0.25 dB、`lateBusMaxDelaySeconds` 量化到 1 ms，引擎 `limitsChanged` 使用 `1e-4` / `1e-3` epsilon，避免限值微抖触发硬重置。新增测试覆盖“同 key 重复 setTaps 不重启淡入”和“删除 tap 淡出”。

**A3-D1：late tap 材质三带滤波（已实现，2026-11-21）**（详细规划见 [A3-SCATTERING-PLAN.md](../../archive/A3-SCATTERING-PLAN.md) §4）：`MaterialReflectionFilter` 复用 `MaterialReflectionCurve` 的 low shelf（250 Hz）/ mid peak（约 707 Hz, Q=1）/ high shelf（约 2828 Hz, Q=0.707）目标；路径上所有 bounce 的材质按 `alpha_eff = 1 - Π(1-alpha_i)` 合成，tap 增益继续以中频为基准。`lateMaterialEq=true` 时 one-pole 只保留距离项，三带 PEQ 由 `LateReflectionBus` 逐 tap 处理；`false` 时保持旧的 one-pole + 材质 mean(high) 行为。premium order-2/3 使用合成材质 FIR，扩散 tap 使用能量加权材质 filter。默认 `lateMaterialEq=false`，配置版本 6；`/cinema_acoustics materialeq [on|off|toggle]` 或 Mod Menu `Audio → Late material EQ` 可 A/B。`check` 通过，**游戏内听感/CPU 待验收**。

**待实现 A3-N1：噪波阈值 / 自适应 late bus 深度**：当前 fast/deep 固定到 order-3/4 结束。计划按每阶新增路径的能量继续 order-5/6…，直到低于阈值或触达安全上限：

```text
orderEnergyDb(n) = 10 · log10(Σ gain_i²)   // 可再按频带/材质加权
continue while orderEnergyDb(n) > lateDepthFloorDb
```

- **已实现前置条件（2026-11-14）**：late bus 已使用 `lateFloorDb`（默认 **-60 dB re direct**，配置项）作为绝对 tap 门限，并用 `RT60_mid · (-lateFloorDb)/60` 作为延迟上限；门限在 master/channel gain 之前，音量无关。A3-N1 的“每阶新增能量”比较将复用同一个 `P_floor`；当前 fast/deep 仍固定到 order-3/4。
- 如果以后需要绝对阈值，可再增加 `lateNoiseFloorDb`（dBFS），用于接收器音量/房间底噪已知时提前停止。
- 阈值必须在 master gain、channel gain 之前的同一数字域定义，否则调音量会改变停止阶次。
- 安全上限：`maxLateOrder`（建议 6）、每 tick 4 ms 预算、visit/path/tap cap；移动或房间变化后从 order-2 重新开始增量。
- `/cinema_acoustics` 和日志应输出每阶 `orderEnergyDb`、停止原因（threshold/maxOrder/cap）与实际求解耗时。

**A3-S1：散射/扩散（S1a/S1b/S2a/S2b + 频率相关散射已实现）**（详细规划见 [A3-SCATTERING-PLAN.md](../../archive/A3-SCATTERING-PLAN.md)）：`AcousticMaterial.scatteringLow/Mid/High` 已接入一阶和 order-2/3/4；高阶散射分别进入 `order2Scatter/order3Scatter/order4Scatter`，合并成同一组 `scatter:<channel>` 扩散 tap。S2a 为每个一阶散射 tap 生成 2 个固定余弦半球方向的 `diffuse:` tap；S2b 为 order-2/3/4 每声道每阶 top-2 路径各生成 1 个 `diffuse:` tap，选中路径与聚合各占 50%，其余路径仍聚合。能量分流的低成本版本：

```text
specular pressure coefficient *= sqrt(1 - scattering)
scattered energy            → late bus diffuse send
```

- `scattering = 0` 时完全保持现有镜面路径；`scattering = 1` 时去除镜面 tap，全部进入扩散 late bus。
- `AcousticMaterial` 现在保存 `scatteringLow/Mid/High`；`AcousticScattering.specularMaterial` / `scatteredMaterial` 把逐频带镜面/散射能量合成为有效材料，再交给现有 FIR/PEQ。单值构造器保留为三带同值兼容。
- 可选第二阶段在反射点按 cosine-weighted hemisphere 采样少量 diffuse ray（固定低差异序列、时间平滑、CPU/路径预算），生成真正的非镜面早期 tap；否则只把散射能量交给 `LateReflectionBus`。
- 验收重点：镜面/散射能量不超过入射能量、`scattering=0` 回退一致、fabric/carpet/vegetation 与 glass/metal/water 的 A/B 差异，以及多扬声器下的 CPU。
- **实施分步**：S1a 改一阶反射并把散射能量聚合成 late bus 的 `scatter:<channel>` 扩散 tap；S1b 推广到 order 2/3/4；S2a/S2b 增加方向 tap，并由 `ScatterRayBudget` 按平滑散射占比动态选择 ray 数量和方向占比；仍不做完整路径追踪。`lateReverb=false` 或 A/B 开关关闭时 S1 旁路散射，避免没有渲染出口时静默丢能量。
- **S1a/S1b/S2a/S2b + 动态 ray 预算 + 频率相关散射已实现（2026-11-21）**：`AcousticScattering`、`ReflectionTap/ReflectionPathTap.scatteredGain`、`ImageSourceSolver/ImageSourcePathSolver` 的 scattering 开关、`ScatterAccumulator` 和 `AvReceiverPlayback` 的 6 路扩散发送已接入；一阶、order-2、order-3、order-4 的散射贡献分别聚合，fast/deep 发布前合并。`DiffuseRaySampler` 为一阶散射生成固定低差异 cosine-weighted 半球 `diffuse:` tap；S2b 为高阶 top 路径生成方向 tap。`ScatterRayBudget` 用平滑的 `s_eff = E_scatter/(E_spec+E_scatter)` 前馈决定 ray 数量、动态上限和方向占比（低散射只允许 1 条路径且 0 ray；高散射才打开到一阶最多 3 路径、高阶最多 2 路径；方向占比 0.20–0.50），保持总散射能量不变。`AcousticMaterial` 的三带 `scatteringLow/Mid/High` 通过 `specularMaterial`/`scatteredMaterial` 进入镜面 FIR 和扩散 PEQ。`lateReverb=false` 或 Mod Menu 开关关闭时 `scatteringEnabled=false`，保持旧镜面系数。`/cinema_acoustics` 输出材质 `alpha` 与 `scattering=low/mid/high`、每 tap `specular/scatter`；`paths` 输出 `scattering=ON/OFF` 与 `strongestScatter`。`.\gradlew.bat check`（JDK 26）通过；**游戏内听感待验收**。

**已删除的 FDN 路径**：2026-11-08 的 64-line FDN（输入扩散、慢速调制、RT60 low/mid/high 衰减、DC 高通、pre-delay、Hadamard 去相关、mid-band 归一化）已全部移除。其听感验收不通过，且几何 `LateReflectionBus` 已经提供晚期场；不再保留 inactive 的 FDN 代码、RT60 映射或相关测试。EAXReverb 仅作为未来可选 fallback 记录，当前运行时不创建 effect/aux slot。

**当前晚期场的发送与校准**：

- **发送电平**：发送取自**直达 FIR 之前的原始 5.1 声道**，避免把直达路径的
  空气吸收、听者角度指向性和遮挡低通带入晚期场。每个声道的发送增益为
  `onAxisSourceGain × √(∫g(Ω)²dΩ) × occlusionGain`；`∫g²dΩ` 由 Spinorama
  H/V 数据在 1 kHz 做功率积分（omni 为 `4π`，cardioid 更小）。因此远处
  扬声器的直达声会变弱，但它对晚期场的功率贡献不会按 `1/r` 被错误压低。
  直达 FIR 仍只作用于干声。LFE 与其他 5 声道一样以 unity 权重参与。
- **物理目标**：令 `S` 为有效表面积、`α` 为面积加权中频吸声，
  `R = S·α/(1-α)`，`r_c = √(R/16π)`。对每个 source
  `P_k = onAxis_k²·∫g_k²dΩ`，`D_k = (onAxis_k·g_k(Ω_L)/r_k)²`，
  目标 wet/direct 振幅比为
  `T = √(4·ΣP_k / (R·ΣD_k))`。`/cinema_acoustics` 显示 `R`、`r_c`、
  `target`、`sourceGain`、trim 和 effective gain。`target` 仅用于诊断。
- **湿声电平**：`LateReflectionTarget` 保留
  `sourceGainDb = 20·log10(2/√R)`，使删除 FDN 不改变几何 late bus 的校准。
  wet source 的 `AL_GAIN` 承担 receiver master，因此音量/静音对已经排队的
  wet block 也能在下一个 mixer 更新生效，不再等待 128–171 ms 的 sample
  queue。电平完全由物理模拟/房间校准决定，不再有 `lateTrimDb` 用户偏移。
  `AL_MAX_GAIN` 仍保持 64，用于扩展接收器音量范围；旧的绝对
  `lateGainDb` 配置键会被忽略。
- **参数更新**：`AvReceiverPlayback` 约 20 Hz 从 `AcousticRoom` 和实际
  扬声器布局计算 `LateReflectionTarget` 与 `LateReflectionSettings`；
  音频线程只交换不可变设置，不重建 source/buffer。seek、reset、device
  rebuild 时清空 bus 延迟状态。
- **测试**：`LateReflectionTargetTest` 覆盖单源临界距离、离轴指向性、
  source power、`sourceGainDb` 和无效输入回退；`LateReflectionBusTest` /
  `VbapTest` 覆盖几何 bus 与 VBAP。`SpeakerDataProfileTest` 覆盖
  omni/cardioid 功率积分。
- **A0 记录**：`/cinema_efx_spike` 仍保留为 EFX 能力探针，但当前 A3 不依赖
  EFX。2026-11-06 的 OpenAL Soft 结果：EFX/sharedCaps/真实设备临时 context
  均为 OK，`ALC_MAX_AUXILIARY_SENDS=2`，5.1 wet 覆盖 5 个非 LFE 声道，
  HRTF enabled，reset OK，loopback CPU≈0.8%。

**原则**

- 不要同时启用 EAXReverb 早期反射和自定义早期反射。
- LFE 也参与晚期场；低频管理仍由独立低频管理与 A5 模态处理负责。
- 晚期混响是统计尾音，不提供精确方向；早期反射仍由几何镜像源负责。
- 对白清晰度优先：RT60 过长或 wet 过强会糊；提供“电影/音乐/干燥”预设。

### 7.6 遮挡与衍射

**A2 直达声实现（2026-11-07）**

- `OcclusionScanner` 在客户端线程、随扬声器布局更新（约 20 Hz）运行；音频线程不 raycast、不读世界方块。
- 用 `BlockGetter.traverseBlocks` 遍历“扬声器声学中心 → 玩家眼睛”线段；对每个候选方块取碰撞形状 AABB，与线段求交并累计实际穿行长度，slab/斜穿按比例计入。注意 `VoxelShape.toAabbs()` 返回的是方块局部坐标（通常 0..1），求交前必须用方块坐标平移成世界坐标，否则只有世界原点附近能命中。
- 跳过屏幕和 mod 家具（speaker/seat/projector/receiver）；透明方块、无碰撞形状方块不遮挡。水等没有碰撞形状的方块不产生遮挡；树叶按碰撞形状计入 vegetation 材质。
- 材质表 `AcousticMaterials.occlusionForState()` 给出每米衰减、低通截止和阶数：stone 18 dB/800 Hz/2、wood 8 dB/2500 Hz/2、glass 5 dB/8000 Hz/1、metal 24 dB/600 Hz/2、vegetation 4 dB/5000 Hz/1、fabric 6 dB/3000 Hz/1、porous 10 dB/1500 Hz/1、snow 12 dB/1200 Hz/1、water 2 dB/12000 Hz/1、default 8 dB/2500 Hz/2。这些是游戏调参值，不是 STC/实测隔声量。
- 总宽带衰减每声道上限 40 dB；低通截止按路径长度加权调和平均，阶数取路径上最高阶。
- 低通（Butterworth 幅度）与 ISO 空气吸收、on-axis/指向性一起合并进单个 4096-tap 直达 FIR；宽带衰减乘入 source gain，并以 30 ms 时间常数平滑，避免遮挡切换爆音。
- 缺少物理扬声器的声道没有 source，因此也没有遮挡扫描或虚拟距离/空气 fallback。

**A2c-R 反射路径遮挡（2026-11-08）**

- `s → r` 和 `r → listener` 两段分别用同一 `OcclusionScanner` 扫描；两端各缩进约 0.05 m。
- 两段结果合并：宽带衰减相加（上限 40 dB）、截止频率取较低者、阶数取较高者。
  被挡的反射 tap 保留并衰减，不再直接丢弃，因此绕过墙角/薄障碍的反射仍然存在。
- 宽带衰减进入 `tap.gain()`；低通形状直接作为 4096-tap 反射 FIR 的 Butterworth 幅度目标
  `-10·log10(1+(f/fc)^(2n))`，不再使用 `OcclusionEq` 或 `BiquadProcessor`。
- 截止频率按 10 Hz 桶 + 阶数进入 FIR 缓存键；反射路径仍不做衍射/绕射。

**后续与限制**

- 一阶反射可见性：`s→r` 和 `r→listener` 各做一次扫描；A2c-R 起被挡时衰减而非丢弃。
- 不做边缘衍射/绕射；被墙挡住的扬声器可能显得过闷，晚期混响可部分补偿。
- 遮挡更新频率与扬声器布局快照一致；几何/材质变化在下一个 20 Hz 快照生效。

### 7.7 听者 / 座位

- **不做皇帝位、不做固定监听点、不做声场校正**。Seat 只是可乘坐装饰，不参与音频。
- listener 使用玩家实际耳朵位置和实际朝向；玩家走动或转头时按物理扬声器方向重新计算，因此走出影院后空间定位仍然正确。
- 不把 listener 锁定到屏幕/座位坐标，也不在玩家离开影院时重新居中或旋转 5.1 声场；这些做法会让离场听者的定位明显错误。
- 声学反射/混响也以实际玩家位置为听者；若未来需要房间统计，可使用房间中心作为近似，但不能改变直达声的听者位置。
- 听者策略只影响客户端空间化，不影响服务端。

### 7.8 线程、延迟、性能

- 房间/材质/扬声器/反射 taps 在客户端线程计算；音频线程只读不可变快照。
- 音频线程不做 raycast、不分配对象、不读世界方块。
- 干声路径不引入 lookahead；反射用因果 delay line，播放开始后先填零，前 100 ms 没有反射是可接受的。
- 每个 chunk 处理；delay line 预分配；避免在音频循环中创建 `Vec3`/集合。
- CPU 预算：Java DSP 目标 < 1 ms / 10 ms 音频（约 10% 单核）；EFX 混响 < 1%。
- 指向性/空气吸收/遮挡：直达声每声道使用单个 4096-tap 联合 FIR，overlap-add；滤波器切换做 1024-frame（≈21 ms）交叉淡化。FIR 在 daemon worker 异步设计并缓存（角度 5°、距离 0.5 m、温度 0.5 °C、湿度 2 %、压力 0.1 kPa、遮挡 cutoff 100 Hz/order，上限 2048 条，超限按批淘汰），音频线程只换引用。设计目标曲线先按 512 个对数频点预计算，误差用 8192 点 FFT 一次性评估；当前机器实测单次直达联合 FIR 约 **1–2 ms**。直达设计预算 **12 次 burst + 20 次/秒**，移动时可接近 20 Hz 刷新；被限流时沿用上一个 FIR。
- 反射 source：每接收器固定 32 个额外 source + buffer（24 活动 taps）；source/buffer 预分配并随房间快照复用。A2c-R 每 tap 使用 4096-tap 反射 FIR（角度 5°、路径 0.5 m、温度 0.5 °C、湿度 2 %、气压 0.1 kPa、材质、遮挡 cutoff/order、`f_s` 10 Hz 分桶，上限 2048 条，24 次 burst + 30 次/秒）；没有反射 biquad。多接收器、HRTF、设备切换下要实测 OpenAL source 上限和 CPU。
- 反射 FIR 与直达声同为 4096 taps；材质/遮挡/空气全部合并进这一个全频带 FIR，避免每 tap 再串 biquad。若实测 CPU 仍偏高，优先降低活动 taps/多接收器并发，而不是增加频带数。
- 晚期场：每接收器每 block 对 `LateReflectionBus` 的 tap 做延迟读取、一阶低通和 VBAP 累加，再写最多 24 个 wet 点 buffer（未激活点喂静音）；不做 per-tap FIR，CPU 远低于 premium 反射 FIR。主要成本仍是 wet + reflection OpenAL source 的混音/HRTF。多接收器时需实测 source 上限与 CPU。
- 参数平滑：增益/滤波系数一阶平滑；延迟变化交叉淡化。
- 晚期场生命周期：seek/reset/device rebuild 时清空 `LateReflectionBus` 的历史和低通状态；参数更新只换不可变设置/taps，不重建 source/buffer。
- M3 已选择每接收器独立引擎/context；启用晚期混响时，最多 24 个 wet source 也按接收器 context 隔离，不共享 EFX aux slot。

## 8. 参数默认与 UI

建议默认值（可调，最终以试听为准）：

```text
roomAcousticsEnabled   true              // 后续
earlyReflections       true              // A2b 已验收；A2c-R 统一直达/反射 FIR 已通过 A/B
lateReverb             false             // A3 几何晚期总线, Mod Menu "Order 2-4 reflections"
lateFloorDb            -60               // late bus tap 门限, dB re direct, -80..-20
lateMaxDelay           auto = RT60       // RT60_mid · (-lateFloorDb)/60, cap historySafe ≈ 5.419 s
lateGainTarget         auto              // R/r_c + source power; Target is diagnostic
directivity            true              // A2 已实现
occlusion              true              // A2 已实现，暂无 UI 开关
airAbsorption          true              // A2 已实现，Mod Menu
airTemperatureC        20                // Mod Menu, -20..50 °C
airHumidityPercent     50                // Mod Menu, 0..100 %
scatteringEnabled      true              // A3-S1, Mod Menu Audio; effective only with lateReverb
lateMaterialEq         false             // A3-D1, Mod Menu Audio; late-bus three-band PEQ A/B
airPressureKPa         101.325           // 固定
maxReflectionTaps      24                // A2b/A2c-R
reflectionFirTaps      4096              // A2c-R，固定
roomSchroederHz        50–2000           // 房间诊断量；一阶反射不使用它滤波
geometryUpdateHz       2–5               // A1 房间快照；扬声器布局仍约 20 Hz
reflectionUpdateMillis      200          // Mod Menu Performance
reflectionMoveThresholdM    0.50         // Mod Menu Performance
lateReflectionUpdateMillis  50           // Mod Menu Performance
latePathMoveThresholdM      0.15         // Mod Menu Performance
latePathStepBudgetMillis    4            // Mod Menu Performance
latePathMinStableMillis     150          // Mod Menu Performance
latePathMaxStableMillis     600          // Mod Menu Performance
limiterEnabled         true              // Mod Menu Output, bypass switch
limiterCeilingDb       -0.3              // Mod Menu Output, -6..0 dBFS
limiterReleaseSeconds  0.4               // Mod Menu Output, 0.05..2.0 s; attack fixed 3 ms
```

UI 不提供 `earlyGainDb` 或 `lateTrimDb`：早期反射和晚期场的电平完全由 7.3 / 7.5 的物理链路与房间校准决定。`lateReverb` / `lateFloorDb` 继续留在 Mod Menu；A4 已取消，不再迁入接收器设置。`lateFloorDb` 是相对听者位置直达声的 tap 门限（默认 -60 dB），同时决定 RT60 推导的 late 延迟上限。旧的 `lateGainDb` 键会被忽略。Mod Menu `Performance` 页的求解参数实时生效；`latePathMaxStableMillis < latePathMinStableMillis` 时按最小值处理。`Output` 页提供 limiter bypass、ceiling 和 release（attack 固定 3 ms），也实时生效。Performance 页还只读显示 JVM 进程 CPU（约 500 ms 采样，`Process CPU: xx.x% of one core`，不可用显示 `n/a`），不显示 RT60/maxDelay/direct/floor dB。

UI 归属：

- Mod Menu（客户端，`CinemaClientConfig` / `CinemaConfigScreen`）：
  - Audio 页：空气吸收开关、温度、湿度、`Order 2-4 reflections` 开关、`First-order scattering` A/B 开关、`Late material EQ` A/B 开关、`Order 2-4 floor`（相对直达声 dB）。Order 1 始终参与；Order 2/3/4 最强路径走 per-tap FIR，其余进入 late bus。散射开关只在 `lateReverb` 开启时生效；`Late material EQ` 默认关，开启后 late bus 使用三带 PEQ。
  - Performance 页：反射/高阶路径更新间隔、移动阈值、step budget、稳定窗口；只读 JVM 进程 CPU。
  - Output 页：limiter bypass 开关、ceiling、release；attack 固定 3 ms。
  - 这些是客户端本地设置，不写入接收器。
- AV Receiver 的 Speakers/Settings 页：不放声学总开关、反射阶数/floor、房间预设、重扫或求解/限幅器参数；这些继续在 Mod Menu（A4 已取消）。
- Speakers 页显示每只扬声器的 speaker data profile（品牌/型号/测量来源/许可证），允许切换 profile 或恢复默认。
- 投影仪 GUI 不放音频设置。
- 调试命令：`/cinema_acoustics` dump 房间尺寸/RT60/taps 数/材质三带 alpha+scattering/每 tap specular+scatter；`/cinema_acoustics scattering [on|off|toggle]` 做 S1 A/B；`/cinema_acoustics materialeq [on|off|toggle]` 做 D1 A/B；`/cinema_acoustics reloadmaterials` 热重载 JSON 材质表；指向性表、强制材质/座位仍为后续。
- **材质 JSON**：`config/cinema-acoustic-materials.json`，首次启动生成；格式和回退规则见 [A3-SCATTERING-PLAN.md](../../archive/A3-SCATTERING-PLAN.md) §2.5。只覆盖需要改的材质，缺失 key 用内置默认值；非法 JSON 回退默认表并记录日志。

## 9. 分阶段实现

| 阶段 | 内容 | 依赖 | 验收 |
|---|---|---|---|
| A0 | EFX/EAXReverb 能力 spike：aux send、wet return、设备布局、CPU/延迟、reset | 无；已实现 `/cinema_efx_spike` | 游戏内通过：realEFX/sharedCaps EFX=OK，max sends=2，5.1 wet 5 声道，HRTF enabled，CPU≈0.8%，reset=OK；听感/物理切换留 A3/A6 |
| A1 | 声学数据模型、材质映射、房间检测、扬声器/听者快照、36 档扬声器 yaw | 已实现 `/cinema_acoustics` + Speaker Alignment Tool（A1b 外部数据表待补） | 游戏内 dump 出正确的房间尺寸/RT60/六面材质/扬声器；墙角/门洞不应误判；A1 不改变音频。直达声距离/空气吸收/指向性归 A2 |
| A1d | ASR/Spinorama 数据管线：21 个型号、只读 H/V 原始文件、保留原始频率网格、补 -180°、按全频段能量平均计算 -3 dB 频率范围并取整到 1 Hz、生成**本地** profile（不打包） | 无（已实现转换器） | 21 个 profile 可加载；来源/许可证/修改说明完整；无 `quality` 字段 |
| A1e | 数据许可决策：CC BY-NC-SA 4.0 非商业/相同方式共享；profile 只作为用户本地导入数据，不随模组分发 | A1d | 发布包与仓库的许可证/attribution 明确，不违反 NC/SA |
| A2 | 直达声：Java `1/max(r,1)` 距离、ISO 9613-1 空气吸收、遮挡路径扫描 + 宽带衰减、单个 4096-tap 联合 FIR（on-axis/指向性 + 空气 + 遮挡低通）、Mod Menu 配置 | M4 已完成 | 游戏内验收通过：距离/空气/遮挡/配置 UI；数值 harness 已核对 ISO α 与 FIR 幅度 |
| A2b | 一阶早期反射：以扬声器为中心发射 26 方向射线（6 轴 + 12 棱对角 + 8 角对角）发现候选镜面 + 房间 `samples>0` / flood-fill 补丁种子 + 近共面容差合并（0.10 m）；镜像源、R 处真实墙面验证、`S→R`/`R→L` 两段遮挡扫描；独立反射 OpenAL source（镜像源位置）+ 平滑；反射增益按 Java 距离/空气吸收/材质/指向性计算 | A2/M4 | 几何/可见性已实现并通过纯几何测试 + 方向/合并测试；反射播放已实现（32 source 池、24 活动 taps、延迟/淡入淡出/联合 FIR）；**游戏内镜像源位置/延迟/方向/反射直达比/CPU 已验收通过** |
| A2c | 直达声指向性：单个 4096-tap 最小相位 FIR（on-axis + Spinorama H/V + 空气 + 遮挡低通） | A1d | 已实现；实测样本最大误差约 1.1 dB；单 FIR 与旧两级 FIR 回归误差 ≤1 dB |
| A2c-R | 反射指向性 + 频带精度：共用 `CommonAcousticFirProfile/Designer`；4096-tap 最小相位 **全频带** FIR 包含反射角 on-axis/指向性、空气、材质相对形状、遮挡低通；`overallGain` 与直达声同为参考频率的 on-axis/H/V（普通 1 kHz，低音炮带内参考）；两段遮挡合并；flood-fill 补丁种子；无反射 biquad；不实现散射 | A2b/A2c | 已实现并通过 `CommonAcousticFirDesignerTest`、`OcclusionResultTest`、`ReflectionSurfaceMergerTest`、`AcousticRoomTest` 及 `ImageSourceSolverTest`；**游戏内 A/B 已通过（2026-11-14）** |
| A2d | 直达声 A/B/CPU：32-bit float、30 ms 声像平滑、快速转头/移动/削波 | A2/A2c | 游戏内复测通过，无爆音/掉帧 |
| A2e | Mod Menu 声学设置：空气吸收开关/温度/湿度、`Order 2-4 reflections` 开关、`Order 2-4 floor` | A2 | 已实现；设置持久化并即时影响直达/反射 FIR；不提供 early/late gain trim |
| A2h | Mod Menu `Performance` 页：反射/高阶路径求解参数、限幅器 ceiling/release、只读 JVM 进程 CPU | A2/A3 | 已实现；配置持久化并实时接入 `AvReceiverPlayback`/`CinemaAudioEngine`；完整 `check` 通过 |
| A3 | 几何晚期总线：order-2/3/4 路径、premium per-tap（4096-tap FIR）与 lazy `LateReflectionBus`、VBAP、物理+ghost 动态 wet 点（上限 24）、unity source-power send、`R/r_c` 校准；FDN 已删除 | A1/A2b | 几何 bus/VBAP 已实现；**已通过游戏内听感验收（2026-11-14）**；动态 wet 点布局（2026-11-21）待游戏内验收；默认 `lateReverb=false`；电平完全由物理模拟/房间校准决定 |
| A4 | ~~接收器 GUI 声学开关/校准/预设 + 服务端字段/同步~~ **已取消（2026-11-21）** | — | 声学设置继续留在 Mod Menu；接收器 GUI 不出现声学页。 |
| A5 | 低频管理与模态（原 A6 提前）：LFE 分频/低频管理、多低音炮路由与校准、低频模态计算与模态 EQ | 现有 M4 扬声器布局 / 后续可变声道布局 | 多低音炮可独立管理与校准；房间低频峰谷可按尺寸/座位预测并用 EQ 改善；不破坏 A2/A3 |
| A6 | 调试/验收：dump 房间/RT60/taps；A/B 开关；多房间/材质/设备切换 | A2–A5 | 用户游戏内听感验收通过 |
| A7 | 后续：衍射、真正的 diffuse ray、测量 RIR、HRTF | — | 另行设计 |

## 10. 测试清单

- 几何/单元：镜像源位置/延迟/增益、房间体积/表面积、Fitzroy RT60（均匀吸收退化为 Eyring、轴对面积/吸收、α_i=0 输出无穷）、空气吸收曲线、指向性插值、VBAP/bus 稳定性。
- A3 几何总线：`LateReflectionTargetTest` 验证单源 `r/r_c`、离轴指向性、source power、`sourceGainDb` 和 fallback；`VbapTest` / `LateReflectionBusTest` 验证方向、LFE 输出排除、能量归一化和 bus 性能；`SpeakerDataProfileTest` 验证 omni/cardioid 功率积分。
- A3-R3 geometric bus/VBAP：`VbapTest` 验证前/后方向、左右符号、水平对插值、3D 高度扬声器、LFE 输出排除、能量归一化、零方向扩散和最近扬声器回退；`LateReflectionBusTest` 验证多输出 tap 权重、权重归一化/去重、无权重回退输入声道、Tap equals/hashCode 以及 dense 418-tap 实时性能。
- A3-S1/A3-D1（已实现）：`AcousticScatteringTest` 验证 `spec²+scat²=入射`、`s=0/1`、多 bounce；`DiffuseRaySamplerTest` 验证半球方向单位长度/确定性/无效法线；`ImageSourceSolverTest` / `ImageSourcePathSolverTest` 验证一阶/order-2 散射增益、法线和回归；`ScatterAccumulatorTest` 验证 `scatter:<channel>` 零方向扩散、能量加权 delay/damping；`MaterialReflectionFilterTest` 验证材质曲线/合成/flat；`LateReflectionBusTest` 验证三带 PEQ impulse 与参考 biquad 对齐、materialEq 距离 one-pole、stable key/淡变；512-tap PEQ 性能仍需游戏内/基准确认。详见 [A3-SCATTERING-PLAN.md](../../archive/A3-SCATTERING-PLAN.md)。
- A2b 纯几何：镜像源/R/Lpath/延迟、切向边界、同侧、门洞/遮挡/玻璃、LFE 源参与路径；`ImageSourceSolverTest` 通过；`MirrorPlaneDiscoveryTest` 通过（26 方向 + 近共面合并）；游戏内用 `/cinema_acoustics` 检查 planes/taps。
- A2b 播放：每个 tap 的镜像源位置/延迟/方向正确；反射/直达比与物理计算一致（`sqrt(1-α_mid)/max(L,1)` × 扬声器 trim/EQ，空气吸收只由每 tap FIR 施加）；32 source 池/24 活动 taps 无爆音、无掉帧、无双重处理；空闲槽静音保持媒体时钟对齐；游戏内听感/CPU/多接收器已验收。
- A2c-R：`CommonAcousticFirDesignerTest` 验证直达单 4096-tap FIR 与旧 4096+2048 两级 FIR 响应误差 ≤1 dB；反射 4096-tap FIR 的材质三带相对目标、遮挡 cutoff/order、全频带（f_s 以下不滚降）；`overallGain` 与同角度直达声一致；两段遮挡合并规则/40 dB 上限（`OcclusionResultTest`）；flood-fill 补丁合并/材质加权/上限（`ReflectionSurfaceMergerTest`）；Schroeder 公式/回退（`AcousticRoomTest`）；`ImageSourceSolverTest` 验证被挡 tap 保留且增益按两段遮挡衰减。
- 低音炮声学：`SubwooferAcousticsTest` 验证 sealed/ported 的极低频滚降差异、measured profile 跳过解析箱体模型、手动 band 的 -3 dB 边缘/几何参考/10–1000 Hz 钳位；`CommonAcousticFirDesignerTest` 验证低音炮 in-band 参考、箱体+band 目标、sealed 与 ported 在 20 Hz 的差异，以及 4096-tap 直达/反射长度。
- A2c-R 游戏内 A/B：固定座位对比直达声（应与旧两级 FIR 听感一致）、反射材质三频带（石墙/木墙/玻璃/吸声）、遮挡反射（墙角/薄墙）、全频带反射是否保留低频；确认没有双重材质/空气/指向性，无爆音；`/cinema_acoustics` 的 `fs=`、`patches=`、`seeds=`、每 tap `occ/cutoff/order`、直达/反射 FIR `state/taps/maxErr/overall` 与预期一致。
- A2 数值：ISO 9613-1 α 与参考值误差 `<1e-6 dB/m`；1 m / 20 °C / 50 % RH / 101.325 kPa 为 0 dB 参考点，1 m 以内的空气吸收必须为 0；直达联合 FIR 首次优化后实测约 1–2 ms（预计算 512 点目标曲线 + 8192 点 FFT 误差评估），设计预算 12 次 burst + 20 次/秒。
- 直达声：空气吸收随距离/频率变化、遮挡随材质/路径长度变化、指向性随扬声器旋转/听者角度变化；确认距离/空气/遮挡/指向性各只应用一次。
- 指向性数据：Spinorama 表归一化/角度方向/插值正确；4096-tap 直达 FIR 实测误差约 1.1 dB；profile 来源/许可证记录完整。
- 游戏内：10×6×4 m 与 20×10×6 m 矩形房间；吸声/反射材质切换；扬声器旋转；听者移动（含走出影院）；遮挡（石墙/木墙/玻璃/屏幕）；部分墙/柱子/开放空间/门洞下的反射 tap；反射 source 的镜像位置/方向/距离 L 正确（A2b）；Seat 仅验证可乘坐，不参与声学。
- A/B：关闭声学层（M4 基线）、仅距离、仅空气吸收、仅遮挡、仅指向性、组合；确认没有双早期反射/梳状滤波，也没有直达声双重距离/空气吸收/指向性。
- A/V：播放/暂停/seek 后无漂移；音频时钟/PTS 不变；视频帧选择不受影响。
- 性能：4K HEVC/AV1 + BSL + 声学；无 audio dropout；CPU/内存记录。
- 兼容：EFX 不可用、设备切换、资源重载、世界卸载、M3 多接收器、每接收器 32 个反射 source（24 活动 taps）+ 启用时最多 24 个 wet 点的上限。
- 边界：室外/非矩形/无天花板、无扬声器、LFE-only、单声道/立体声源、玩家远离影院/背对屏幕。
- 最终由用户游戏内验收，不以截图/日志代替听感。

## 11. 风险与未决

- **EAXReverb 可用性/语义**：A0 已通过 OpenAL Soft 探针；当前 A3 不依赖 EFX，EAXReverb 仅保留为后续 fallback。
- **几何晚期场的听感/稳定性**：`LateReflectionBus` 依赖高阶镜面路径和 VBAP，tap 数量、方向离散和 bus 增益需要游戏内校准；单元测试只证明方向/权重/有界性，不证明影院听感。电平由物理模拟/房间校准决定，不再有用户 trim。当前 seek/停止会清空 bus 状态，不做播放结束后的 post-roll；尾音随 source 队列结束。
- **物理目标仍是扩散场近似**：`R = S·α/(1-α)`、`r_c`、source power 和方向性修正去掉了“全向声源”，但没有房间几何的高阶反射/散射/开口耦合；`α` 是面积加权中频值，`∫g²dΩ` 是 H/V 两切面的近似积分。source power send 只用 1 kHz on-axis/功率积分和宽带遮挡，未施加完整频带 speaker EQ/空气吸收；真正非扩散场需要房间扫描时的射线 RIR 或 radiosity，属于后续校准阶段。
- **几何近似的局限**：忽略衍射、散射和房间模态；LFE 虽已参与高阶几何路径，但低频驻波/峰谷仍不能由镜面反射正确重现（低频模态由 A5 单独处理）。
- **直达声/反射 source 的双重处理**：直达声已使用 `AL_NONE`，距离/空气吸收/遮挡/指向性仅在 Java 计算一次。A2b 反射 source 已使用同一 Java 距离规则，OpenAL 不叠加距离衰减；source 位置是镜像源 `s'`，不是反射点 `r`。反射信号取直达处理前的原始 `sourceChannel`，空气吸收/材质增益只在反射链路施加一次。A2c-R 进一步让直达/反射共用 `CommonAcousticFirDesigner`，`overallGain` 都是参考频率的 on-axis/H/V（普通 1 kHz，低音炮带内参考）；反射 FIR 携带其余频率形状，gain 只保留宽带项，避免重复。
- **反射 FIR/材质近似**：反射 FIR 与直达声同为 4096 taps，低频分辨率相同；材质只有 3 个八度带，设计时的 shelf/peaking 目标曲线不能还原完整 1/3 octave 或实测反射曲线；遮挡低通用 Butterworth 幅度近似，不是真实隔声传递函数；全频带反射没有 Schroeder 过渡。这些都是为每 tap 成本可控而做的近似，需游戏内 A/B 校准。
- **source 数量/性能**：每接收器反射池上限 **116**；`lateReverb=true` 时按 98 运行（128 - 6 direct - 24 wet），`lateReverb=false` 时恢复到 116（6 direct + 116 reflection，6 个 source 空闲）。一阶/premium 活动 taps 按房间决定，当前 planner 典型 24 一阶 + 16 premium2 + 8 premium3 = 48；启用时再加最多 24 个 wet source/buffer。per-tap 一阶/premium 使用 4096-tap FIR；其余高阶路径进 bus（最多 24 个 wet 点），不做 per-tap FIR。lazy late bus 没有 per-tap FIR，因此 LFE 的 late-bus 内容不受低音炮 FIR/手动带限约束；只有直达和 premium LFE 路径经过低音炮带限，这是当前已知限制。多接收器、HRTF、设备切换、OpenAL source 上限和 CPU 都需实测。
- **距离模型（A2/A2b 已解决）**：direct path 使用 Java `1/max(r,1)` 与 `AL_NONE`，不再依赖 OpenAL 的 `inverse distance clamped`；A2b 反射沿用同一规则。需游戏内确认 HRTF/设备切换下 `AL_NONE` 与相对 source 位置仍只影响声像。
- **空气吸收/指向性校准**：ISO 9613-1 与 Spinorama 数据都是近似；温湿度、扬声器型号映射和 H/V 两切面都会造成偏差，必须提供开关和 A/B。
- **材质数据**：Minecraft 方块没有实测吸声系数；房间吸声和遮挡衰减/截止都是游戏调参近似，需要试听校准。当前遮挡表以 1 m 石墙为最强常见参照，玻璃/木墙/树叶的听感平衡仍需验证。A2c-R 的 3 频带材质目标只是把现有低/中/高吸声系数转成压力反射形状，不代表真实频率响应。吸声/散射表已移到 `config/cinema-acoustic-materials.json`（首次启动生成，`/cinema_acoustics reloadmaterials` 热重载）；内置表只作默认/缺项回退，仍然是工程估计值。
- **Spinorama 型号映射**：方块是风格化模型，映射到某个真实型号必然有偏差；需要 tooltip/文档标明 profile 来源，并允许替换。
- **Spinorama 数据质量/角度**：不同测量来源、平滑、测量轴、缺失角度/低频数据会影响结果；H/V 两切面不能完全代表 3D 指向性，分频 lobing 可能被简化。
- **Spinorama 许可**：默认 CC BY-NC-SA 4.0（非商业/相同方式共享），与项目 CC0 代码不同；发布前必须做许可决策/attribution，不能默认打包。
- **房间检测**：矩形假设；非矩形/开放空间可能误判；需要 fallback 和调试可视化。
- **听者策略（已决定）**：不做影院锁定/皇帝位/声场校正；listener 跟随玩家实际耳朵和朝向，保证玩家在影院外也有正确的空间定位。
- **5.1 vs. 耳机**：启用晚期场时，最多 24 个 wet 点（物理扬声器 + ghost）在 stereo/HRTF/5.1 设备上会经过不同声像/下混；ghost 的 VBAP 权重在耳机 HRTF 下仍需试听，不能只用声道相关系数代替。
- **多接收器（M3）**：已改为每接收器独立 context/wet source；多接收器同时播放的 CPU/设备性能仍需实测。
- **低频管理**：单低音炮的房间模态未建模；A5 处理多低音炮/模态 EQ，测量 RIR 仍在 A7。
- **性能**：Java DSP（直达/反射 FIR + late bus）+ 4K 视频 + shader 的叠加需要实测；音频线程不能卡。
- **设置归属**：A4 已取消，声学开关/电平继续留在客户端 Mod Menu；几何也是客户端本地。接收器 GUI 不存声学字段，不需要为声学做 LAN 同步。

## 12. 资料可信度说明

- EAXReverb 的结构描述与 OpenAL Soft 经典 `alcReverb.c` 的公开资料一致；但不同版本实现可能变化，实际行为以运行时 EFX API 为准。
- 共享对话中引用的心理声学研究（一阶反射/指向性）未在本仓库独立复核；本文将其作为设计启发式，不当作严格结论。
- Spinorama 测量数据来自第三方，默认 CC BY-NC-SA 4.0；每个 measurement 的 source/license 必须逐条确认，不能只看站点默认。`quality` 字段已删除。
- Minecraft 方块没有真实声学参数；材质吸收仍是工程近似，必须通过游戏内试听校准；扬声器指向性只做“代表性型号映射”，不是方块本身的实测数据。

## 13. 建议的下一步

1. **A2/A2b 已通过游戏内验收**：Java 距离、ISO 9613-1 空气吸收、遮挡宽带/低通、单个 4096-tap 直达 FIR、Mod Menu 配置和 `/cinema_acoustics` 诊断均已接入；A2b 的镜像源方向/延迟/反射直达比/32 source 池 CPU 也已确认。
2. **A2c-R 已通过游戏内 A/B（2026-11-14）**：直达声单 FIR 与旧两级 FIR 听感一致；反射 4096-tap **全频带** FIR 的材质三频带、遮挡低通、`overallGain` 参考频率语义（普通 1 kHz，低音炮带内参考）已确认；石墙/木墙/玻璃/吸声材质、墙角/薄墙遮挡、开放空间/门洞、听者移动与多接收器 CPU 均正常。
3. **A3 几何晚期总线已通过游戏内验收（2026-11-14）**：order-2/3/4 增量、premium per-tap、LFE 反射、电平/校准量级、fast/deep 的 `upgrade`/CPU、seek/reset 无残留已确认；A3-R3 lazy VBAP 的 listener → 最后反射点方向、左右/前后不反向、能量归一化权重、精确 3D → 水平 → 最近扬声器 → 扩散回退，以及 LFE 源声道参与后的低频均正常。Mod Menu 已改为按阶数表述并提供 `Performance` 页。
4. **已完成 A3-S1a/S1b/S2a/S2b、动态 ray 预算、频率相关散射和 A3-D1**：一阶和 order-2/3/4 散射进入 `scatter:<channel>` diffuse send，一阶有固定余弦半球 `diffuse:` tap，高阶 top 路径也有方向 tap；`ScatterRayBudget` 根据平滑的散射占比动态调整 ray 数量和方向占比；`scatteringLow/Mid/High` 通过有效材料进入镜面 FIR 和扩散 PEQ；late bus 可用 `lateMaterialEq` 切换到三带材质 PEQ（默认关），premium 高阶使用合成材质。`check` 通过，**游戏内听感/CPU 待验收**。详细步骤见 [A3-SCATTERING-PLAN.md](../../archive/A3-SCATTERING-PLAN.md)。完整路径追踪/高阶随机 ray 仍留后续；A3-N1 自适应阶次（order-4 后按 5/6 阶增量求解，用 `Σ path.gain²` 与 `lateDepthFloorDb` 判断停止）、A5 低频管理与模态、A6 调试/4K/BSL/设备切换/多接收器验收。A4 已取消，声学设置继续留在 Mod Menu。
5. 如果 EFX 在目标设备不可用，当前几何晚期场不依赖 EFX；必要时暂时只做直达声 + 早期反射，不要为了混响阻塞主线。A1e 的 CC BY-NC-SA attribution 仍须在发布前补齐。
