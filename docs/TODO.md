# Cinema 待办列表

> 只列**当前未完成**事项。已完成/历史细节见
> [archive/TODO-2026-12-full.md](archive/TODO-2026-12-full.md)。
> 文档入口见 [README.md](README.md)；当前声学阶段见
> [acoustics/R5-ACOUSTIC-OVERHAUL.md](acoustics/R5-ACOUSTIC-OVERHAUL.md)。
>
> 最后审查/更新：2026-12-16（分支 `r5-acoustic-overhaul`）。

## 1. 声学 R5（当前重点）

### 1.1 代码下一步

- [ ] **R5 收尾：late matrix 默认 trim**：`lateMatrixGainDb` 已与旧 `wetGainDb` 分离并证明
  gain staging（`LateMatrixAbsoluteGainTest`），需在 ARD A/B 后决定默认值（当前 0 dB）。
- [ ] **specular A/B 与墙面验证**：`cinema.audio.cudaSpecular` 的开关传播、墙面材质验证
  （R5 §5 剩余项）。
- [ ] **RT 大网格回退**：当前房间盒过大时跳过/禁用 RT，而不是围绕听者裁剪并保留最近墙面。
- [ ] **RT 缓存失效测试**：声源/扬声器/材质变化时的显式 grid 失效测试；补充 L 形、
  多级天花板、门洞、贴墙听者、声源在盒边界等合成用例。
- [ ] **multibox 验证补全**：4 kHz 求解 + 线性重采样到 48 kHz 的游戏内 A/B；
  y-z 界面真实房间用例；plan dump（当前尚无）。2-box/3-box 已在 `spike` 游戏内跑通
  （`ARD multi-box ... (3 boxes)`）。
- [ ] **R4d1**：EDR 增加 FOA `W/X/Y/Z`；独立 GPU Peak Buffer；与 R4a host
  `RtPeakSplit` 合并，避免重复计数。
- [ ] **完整 BTMS/UTD 棱边绕射**：当前 R5 只有 opt-in 的单边缘 Maekawa 近似
  （`EdgeDiffractionSolver`，`diff:` early tap）；完整版需体素棱边提取/合并/可见性剪枝、
  复传递函数、扬声器指向性。见 [acoustics/stages/R4-HF-2026-12-03.md](acoustics/stages/R4-HF-2026-12-03.md)。
- [ ] **early tap FIR**：当前统一 RIR 的 early tap 用 material EQ + damping，
  评估是否需要完整 speaker FIR/指向性（R5 已把扬声器指向性接入 RT/GPU specular 路径）。
- [ ] **R3c（可选）**：准实时低 RIR 重算；当前只支持预计算 bundle 加载，游戏内用
  `/cinema_rir low ard` 求解。
- [ ] 详见 [acoustics/R5-ACOUSTIC-OVERHAUL.md](acoustics/R5-ACOUSTIC-OVERHAUL.md) 与
  [acoustics/stages/R4-HF-2026-12-03.md](acoustics/stages/R4-HF-2026-12-03.md)。

已落地（2026-12-12）：R5 multibox GPU-ARD 低频 RIR（2/3 box 游戏内验证）；
RT 房间检测封口、last-hit 方向、`RT_MIN_ORDER=3` late、2.5 s 矩阵、50 ms onset/fade、
low path 距离增益取消；RT order 1–2 per-speaker NEE early field；CUDA specular
order 1–3（opt-in）含 speaker identity/delay/directivity；8 带（250/500 + 6 高频）、
tail 低通、EDR NaN 清理与 8 带 T30 标签修正；late bin 每 bin 两个 speaker 槽；
单边缘 Maekawa 绕射与运行时 `/cinema_rir diffraction`；矩阵独立 0 dB trim。

### 1.2 需要用户游戏内 A/B / 验证

- [ ] **R5 late matrix trim A/B**：听感确认 `lateMatrixGainDb` 默认值（ARD 参考）。
- [ ] **R5 RT early field A/B**：`rtearly:` / `earlyDiffuse` 与 CPU early diffuse 对比，
  确认 20–50 ms 密度、EDT/早期能量；若过亮/过暗再调 `RT_EARLY_GAIN` 或分界。
- [ ] **R5 绕射 A/B**：`/cinema_rir diffraction` 与 `diffraction gain <dB>`；
  确认 active taps、墙角/门洞听感、与 specular/RT early 不重复计数。
- [ ] **R5 per-speaker late 与指向性**：top-2 speaker slot 的方向/延迟/电平；
  离轴高频听感；GPU specular（opt-in）与 CPU order-1 的 parity。
- [ ] **R5 multibox 低频**：2/3 box 游戏内低频听感；4 kHz 重采样 vs 单盒；
  大房间/高 RT60 房间的稳定性与 CPU/GPU 耗时。
- [ ] **8 带 / 连续尾回归**：重新 `/cinema_ir export`（`paths ... late=R2`），确认
  `tail=edr t30 250/500/1k/2k/4k/8k/16k/20k=…` 各带衰减合理、无 NaN；
  导出前等房间/扬声器稳定，确认 direct 峰值不在 t=0（`latency` 不为 0）。
- [ ] **EDT 根因**：当前 EDT `0.04–0.08 s` 由 direct 与早期反射电平决定，
  需结合 RT early field / 绕射 / R1 早期增益再评估。
- [ ] `/cinema_ir export` 检查：输出为**听者位置 mono IR**，R1/R2/R3/R4/R5 路径切换后
  尾长/高频/低频有对应差异。
- [ ] 统一 `late=discrete` fallback 的高频处理：离散 bus 不用 8 带/EDR/composer，
  R2 off 时高频 T30 仍会掉到 ~0.07 s，不能作为 R2 的等价 A/B。
- [ ] 大房间 / 高 RT60 听感（2026-11-21 用户登记）：记录尺寸、RT60/R/`rc`、
  `lateMaxDelay`、tap 数、CPU；分别 A/B `lateReverb`、`scattering`、
  `lateMaterialEq`、direct/reflection/wet 比例。**拿到数据前不改声学默认值。**
- [ ] 限幅器 `Output` 页 bypass + 3 ms attack：无爆音、释放平滑、状态行/
  Signal 页正确、16-bit 回退与多接收器回归。
- [ ] A3-R4 48 m 大房间 order-3/4 延迟预算听感。
- [ ] A3 late bus 相对门限 / 延迟上限 / 直达传播延迟听感。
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

- [ ] **离线 FDTD 波动方程验证到 10 kHz**（2026-12-05 用户登记，未开始）。
  详见 [acoustics/stages/FDTD-VALIDATION-2026-12-05.md](acoustics/stages/FDTD-VALIDATION-2026-12-05.md)。
  - 目的：用全波解验证当前 R1/R2/R3/R4/R5 的统一 RIR、8 带 EDT/T20/T30、
    5–50 ms 早期能量、梳状/模态和 521 Hz crossover；
  - 对比：逐带衰减、RT early field / early diffuse 电平、specular/diffuse/绕射比例、
    2.5 s 矩阵截断与尾部、R3 low 与高频 RIR 的衔接；
  - 记录：场景尺寸、网格间距、边界条件、源/接收点、运行时间；
  - 注意：10 kHz 全尺寸房间网格很大，需确认是否局部场景、2D 或 GPU；
  - 用途：校准 `RT_EARLY_GAIN`、specular/diffuse 分流、矩阵长度与绕射权重。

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

- [ ] EFX 房间混响参数化（仅晚期尾音；当前几何/RIR late 路径不依赖 EFX）。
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
- [ ] 单元测试：镜像源/光追/指向性的补充回归用例（已有 `MirrorPlaneDiscoveryTest`、
  `ImageSourceSolverTest`、`ImageSourcePathSolverTest`、`AcousticSceneTruthContractTest`、
  `SpeakerDirectivityServiceTest`、`VbapTest` 等）。

## 4. 暂不处理（用户决定，不阻塞）

- BSL 下 ambient wash 异常：已记录，暂不定位。
- 无音轨视频墙钟长播：暂不测试。
- 对焦模糊物理观感：当前 mipmap/LOD 近似，暂不改进。

## 5. 已完成摘要

- R0/M0/R1/R2/R3/R4a–R4d0b 完成；R5 已落地 multibox ARD、RT early field、
  8 带、top-2 speaker late、绕射近似、RT/GPU 指向性、2.5 s 矩阵；详见
  [acoustics/R5-ACOUSTIC-OVERHAUL.md](acoustics/R5-ACOUSTIC-OVERHAUL.md)。
- 最近验证：2026-12-16 完整 `test checkstyleClient checkstyleMain` BUILD SUCCESSFUL，
  108 suites / 512 tests，0 failures，0 errors，1 skipped。
  `/cinema_ir export` 输出听者位置 mono IR（24-bit）。
- 历史完成项和详细验收记录见
  [archive/TODO-2026-12-full.md](archive/TODO-2026-12-full.md)。
