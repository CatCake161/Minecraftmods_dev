# Cinema 待办列表

> 只列**当前未完成**事项。已完成/历史细节见
> [archive/TODO-2026-12-full.md](archive/TODO-2026-12-full.md)。
> 文档入口见 [README.md](README.md)；声学总计划见
> [design/ACOUSTIC-REFACTOR-PLAN.md](design/ACOUSTIC-REFACTOR-PLAN.md)。

## 1. 声学 R4（当前重点）

### 1.1 代码下一步

- [ ] **R4d1**：EDR 增加 FOA `W/X/Y/Z`；独立 GPU Peak Buffer；与 R4a host
  `RtPeakSplit` 合并，避免重复计数。
- [ ] **R4e**：BTMS/UTD 棱边绕射；体素棱边提取/合并/可见性剪枝；输出进
  `RirComposer`。
- [ ] **R4f**：NEE 用真实“扬声器 → 命中点”出射向量；查
  `SpeakerDataProfile` 高频指向性。
- [x] **统一高频 RIR**：已取消 early/late 路径拆分。order 1–2
  specular、order 1–2 diffuse、order ≥3 late 现在合并进同一条 6×N RIR；
  `LateRirComposer` 的 onset/fade 不再参与烘焙，矩阵长度改为 1.5 s；
  R1 只保留 direct，reflection source 仅作为矩阵未就绪时的 fallback。
- [x] **统一 RIR 后续（CUDA specular）**：`CudaSpecularSolver` 已扩到
  order 1–3（`MIN_ORDER=1`），序列上限提高到 1,048,576（最大 2,097,152），
  已接入 `CudaSpecularPath`：room surfaces → GPU 镜面 tap → 统一 RIR。
  order 2–4 specular 不再走 CPU（CUDA 不可用时才 fallback）。
- [ ] **early tap FIR**：当前统一 RIR 的 early tap 用 material EQ + damping，
  评估是否需要完整 speaker FIR/指向性。
- [ ] **R3c（可选）**：准实时低 RIR 重算；当前只支持预计算 bundle 加载。
- [ ] 详见 [design/R4-HF-2026-12-03.md](design/R4-HF-2026-12-03.md)。

### 1.2 需要用户游戏内 A/B

- [ ] **R4d0b RT 早期 diffuse A/B**：确认 `earlyDiffuse=N` 有值、20–50 ms
  空洞被填、EDT 拉长；若过亮/过暗，调 `RT_EARLY_GAIN`、`RT_EARLY_MAX_SOURCES`
  或 60 ms 分界。默认 R1/R2/R3/lateReverb/R3 auto-load 已开启。
- [ ] **R4d0 逐带 EDR 尾回归**：重新 `/cinema_ir export`（`paths ... late=R2`），
  确认 `tail=edr t30 1k/4k/8k/16k=…` 的每带 T30 不再相同，且 1k–8k 的
  EDT/T30 比例合理。导出前先等房间/扬声器状态稳定，确认 direct 峰值不在
  t=0（`latency` 不为 0），否则会采到 delay 全零的瞬态。
- [ ] **EDT 根因（新）**：当前 EDT `0.04–0.08 s` 由 direct 与早期反射
  电平决定，不是 R2 连续尾；需要单独评估 R1 early reflection 增益/密度
  和 20.8 ms flutter，再决定是否改默认声学行为。
- [ ] R4c3/R4d0 听感：`/cinema_rir late on` 下，晚场高频是否过亮/过暗；
  18 kHz 安全低通、measured bands、shelf Q 是否合适。
- [ ] `/cinema_ir export` 检查：确认输出的是**听者位置 mono IR**，
  且 R1/R2/R3/R4 路径切换后 IR 的尾长/高频/低频有对应差异。
- [ ] 统一 `late=discrete` fallback 的高频处理：目前离散 bus 不用 R4
  6 带/composer，R2 off 时高频 T30 仍会掉到 ~0.07 s，不能作为 R2 的
  等价 A/B。
- [ ] 大房间 / 高 RT60 听感（2026-11-21 用户登记）：记录尺寸、RT60/R/`rc`、
  `lateMaxDelay`、tap 数、CPU；分别 A/B `lateReverb`、
  `scattering`、`lateMaterialEq`、direct/reflection/wet 比例。
  **拿到数据前不改声学默认值。**
- [ ] 限幅器 `Output` 页 bypass + 3 ms attack：无爆音、释放平滑、状态行/
  Signal 页正确、16-bit 回退与多接收器回归。
- [ ] A3-R4 48 m 大房间 order-3/4 延迟预算听感。
- [ ] A3 late bus 相对门限 / RT60 延迟上限 / 直达传播延迟听感。
- [ ] 移动 pop 修复 A/B（阈值单位、tap 淡入淡出、200 ms reset 间隔）。
- [ ] 声学单位审计回归：`scale` 0.25 / 2.00 下的 OpenAL 米制位置、
  反射延迟与距离衰减。
- [ ] A3-S1 散射 + wet 动态点：fabric/carpet/vegetation vs
  glass/metal/water；`/cinema_acoustics scattering` A/B；
  `/cinema_acoustics wetdebug on` 检查 ghost/方向 tap。
- [ ] A3-D1 late material EQ：开/关 A/B；确认与一阶/premium 同向、
  无双重高频衰减、无 click、无 underrun。
- [ ] 材质 JSON：`/cinema_acoustics reloadmaterials` 后确认 dump/FIR/PEQ
  更新，非法 JSON 回退默认值。
- [ ] 外部审查未修项：B2-01、B2-03、B2-04、B3-06、B4-01/B4-02、
  B4-03/B4-04、F-01；见
  [archive/REFACTOR-REVIEW-RECORD-2026-12-02.md](archive/REFACTOR-REVIEW-RECORD-2026-12-02.md)。

### 1.3 离线验证（用户计划）

- [ ] **离线 FDTD 波动方程验证到 10 kHz**（2026-12-05 用户登记）。
  详见 [design/FDTD-VALIDATION-2026-12-05.md](design/FDTD-VALIDATION-2026-12-05.md)。
  - 目的：用全波解验证当前 R1/R2/R3/R4 的 RIR、EDT/T20/T30、
    5–50 ms 早期能量、梳状/模态和 521 Hz crossover；
  - 对比：逐带衰减、早期 diffuse 电平、specular/diffuse 比例、
    0.75 s 矩阵截断、R3 low 与高频 RIR 的衔接；
  - 记录：场景尺寸、网格间距、边界条件、源/接收点、运行时间；
  - 注意：10 kHz 全尺寸房间网格很大，需确认是否局部场景、2D 或 GPU；
  - 用途：校准 `RT_EARLY_GAIN`、specular/diffuse 分流和统一 RIR 长度。

## 2. 产品功能

### 2.1 投影仪 / 屏幕 / 遥控

- [ ] 风扇声随灯泡功率变化。
- [ ] 屏幕增益 / 离轴变暗。
- [ ] 穿孔屏幕（中置扬声器后置）。
- [ ] 多投影仪 / 多屏幕配对与优先级。

### 2.2 AV Receiver / 媒体

- [ ] 扬声器距离/延迟校准（仅对齐；不含房间声学）。
- [ ] 拖放导入媒体库。
- [ ] 音轨 / 视频轨 / 字幕选择与渲染。
- [ ] `Video Processing`：输出分辨率/缩放/宽高比/色彩/HDR tone mapping/
  帧率与后处理；投影仪只做光学显示。
- [ ] GUI 重构（Home/Now Playing、Media、Speakers、Sound、Information、
  Setup；见 [design/AV-RECEIVER-GUI-REFACTOR.md](design/AV-RECEIVER-GUI-REFACTOR.md)）。
- [ ] 原地 seek 状态机重做；当前仍是解码器重启，4K 首帧慢。
- [ ] seek 精确到帧。
- [ ] 大文件快速指纹验收（`q1:` 采样指纹）。
- [ ] 客户端播放前媒体指纹校验；缺失/不匹配提示。
- [ ] 两小时长片完整内存/队列测试。
- [ ] 资源重载、音频设备切换、世界卸载恢复。

### 2.3 扬声器 / 音频

- [ ] EFX 房间混响参数化（仅晚期尾音；当前几何 late bus 不依赖 EFX）。
- [ ] LFE / 低频管理（分频、低音炮管理，A5）。
- [ ] 每扬声器距离/延迟校准。
- [ ] 世界坐标音频源迁移（需要时再做；当前保留相对源）。

### 2.4 可变声道 / 天空声道

- [ ] L1 `AudioLayout` / 声道枚举 / 上下混矩阵纯函数。
- [ ] L2 `AudioChunk` 动态声道数；`CinemaAudioEngine` 动态 source 分配。
- [ ] L3 接收器布局选择 + 7.1 `SL/SR` + 缺失声道 fallback。
- [ ] L4 天空声道 `TFL/TFR/TRL/TRR` + 5.1.2/5.1.4/7.1.2/7.1.4。
- [ ] L5 吸顶扬声器方块/模型/角色/GUI。
- [ ] L6 布局 GUI 打磨、自动角色建议、性能/听感验收。
- [ ] L7 声学模拟接入高度声道。
- [ ] 验证 FFmpeg 多声道 layout 名称/顺序。
- [ ] 详见 [design/CHANNEL-LAYOUTS.md](design/CHANNEL-LAYOUTS.md)。

## 3. 网络 / 工程 / 发布

- [ ] LAN 播放状态同步（播放/暂停/seek/时间）。
- [ ] LAN 客户端媒体可用性提示（缺文件/未配置外部库）。
- [ ] 主机串流后置评估。
- [ ] 外部 FFmpeg 安装检查 UI（启动/打开媒体库缺失提示）。
- [ ] Windows 之外的 FFmpeg 路径/二进制支持。
- [ ] CI 构建。
- [ ] 单元测试：屏幕几何、投影 UV、梯形、5.1 矩阵。
- [ ] 单元测试：镜像源几何（延迟/增益）、RT60、指向性、VBAP/late bus 稳定性。

## 4. 暂不处理（用户决定，不阻塞）

- BSL 下 ambient wash 异常：已记录，暂不定位。
- 无音轨视频墙钟长播：暂不测试。
- 对焦模糊物理观感：当前 mipmap/LOD 近似，暂不改进。

## 5. 已完成摘要

- R0/M0/R1/R2/R3/R4a–R4d0 完成；详见
  [design/ACOUSTIC-REFACTOR-PLAN.md](design/ACOUSTIC-REFACTOR-PLAN.md) 与
  [design/R4-HF-2026-12-03.md](design/R4-HF-2026-12-03.md)。
- 327 tests / checkstyle 通过；`/cinema_ir export` 输出听者位置 mono IR（24-bit）。
- 历史完成项和详细验收记录见
  [archive/TODO-2026-12-full.md](archive/TODO-2026-12-full.md)。
