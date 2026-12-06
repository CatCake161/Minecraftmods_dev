# 声学处理重构执行计划（连续 RIR + UPOLS）

> 状态：**R0、M0、R1、R2、R3、R4a–R4d0 已完成；R1/R2/R3/R4 全部保持 opt-in，生产默认未切换。**
> 本文定义目标、接口、迁移顺序和验收门槛；下一步是 R4d1 / R4e / R4f。
> 不改任何生产代码、配置默认值或声学行为。
>
> 依据：[HANDOFF.md](../archive/HANDOFF-P1-A3.md)（分支/验收/汇报规则）、
> [WAVE-HYBRID-REFACTOR-SUMMARY.md](reference/WAVE-HYBRID-REFACTOR-SUMMARY.md)（方向与公式）、
> [AUDIO-ACOUSTICS.md](reference/AUDIO-ACOUSTICS.md)（现有链路）、
> [TODO.md](../TODO.md) 的 R7。
>
> 所有 `fc`、tap 数、分区大小、通道格式都只是**建议起点**，需要用户确认后才能实现。

> **已确认（2026-12-03）**：先做 R0；`fc = 521 Hz`；RIR 长度 **5 s**；
> 空间输出格式尚未锁死，R1 前再定（建议先做每扬声器 RIR 的 parity）。
> R0 基线见 [R0-BASELINE-2026-12-03.md](R0-BASELINE-2026-12-03.md)。
>
> **进度（2026-12-04）**：R1 direct RIR、R2 late RIR、R3 low RIR 已完成并由用户
> 游戏内验收；R4a–R4d0 已完成（peak/diffuse、scatter continuation、6 带、tap EQ、
> GPU EDR 连续尾、`/cinema_ir export`）。详见
> [R1-RIR-CORE-2026-12-03.md](R1-RIR-CORE-2026-12-03.md)、
> [R2-LATE-RIR-2026-12-03.md](R2-LATE-RIR-2026-12-03.md)、
> [R3-WAVE-RIR-2026-12-03.md](R3-WAVE-RIR-2026-12-03.md)、
> [R4-HF-2026-12-03.md](R4-HF-2026-12-03.md)。

## 0. 一句话

把“前台实时维护几千个离散 tap / 声源”的声学渲染，改成：

**后台生成一条连续的空间 RIR，前台只做分区 FFT 卷积（UPOLS）+ LR4 分频。**

这样声学特征的丰富度不再和 OpenAL source / 实时延迟线数量绑定；实时开销只取决于
RIR 长度、分区块数和输出通道数。

## 1. 现状

### 1.1 当前播放链路

```text
FFmpeg 解码
  └─ AudioChunk（5.1，48 kHz，float）
       └─ CinemaAudioEngine
            ├─ 每只物理扬声器：direct source + 4096-tap FIR + 距离/空气/遮挡
            ├─ 一阶 / premium 反射：ReflectionSource + 4096-tap FIR
            ├─ LateReflectionBus：6 声道历史环 + 最多 1024 tap
            │     └─ 24 个 wet 点（物理 + ghost）经 Vbap 输出
            └─ OutputLimiter → OpenAL
```

关键实现：

| 组件 | 当前职责 | 规模 |
| :--- | :--- | :--- |
| `AvReceiverPlayback` | 房间/扬声器/反射/晚期调度、FIR、wet 布局 | **3496 行** |
| `CinemaAudioEngine` | 128 source 预算、direct/reflection/wet、FIR、限幅 | **2993 行** |
| `LateReflectionBus` | 6 声道、262144 frame 历史、1024 tap、24 wet 点 | **721 行** |
| `WetLayout` | 物理 + 1/2/3/4 阶 ghost 聚类，上限 24 点 | — |
| `ScatterRayBudget` / `ScatterAccumulator` | 散射 ray 预算/能量聚合 | — |

### 1.2 为什么必须重构

1. **特征与算力强耦合**：每多保留一个反射/散射特征，就要多一个 source、tap 或延迟线；
   继续堆只会让 CPU/OpenAL 预算先到顶。
2. **离散晚场**：晚混响仍由有限 tap 拼成，颗粒感/梳状滤波无法靠加 tap 根治。
3. **大房间问题已登记**：HANDOFF §1 的 2026-11-21 问题；`spike` 测试房间实测
   **45.75 × 46.50 × 46.50 m、RT60 9.331 s、R 1832.5 m²、rc 6.04 m**，
   当前 69 个 reflection tap / 24 wet 点无法表达这种房间的连续扩散场。
4. **物理模型缺口**：几何镜面不覆盖低频模态、衍射和连续扩散；这正是波动/混合方案要补的。

### 1.3 现有链路的定位

现有 direct/reflection/late bus **不删除**，在重构期间保留为：

- 听感/电平的 parity 基准；
- 非 NVIDIA / 低配机器的 fallback；
- 新 RIR 路径的 A/B 对照。

只有新路径通过用户游戏内验收后，才分段删除。

## 2. 目标架构

```text
                    ┌─────────────────────────────────────────────┐
20 Hz ~ fc          │ WaveRirSolver（后台线程）                    │
                    │ V1: FDTD    V2: GPU-ARD（可选）              │
                    │ → 驻波、模态、低频绕射、真实相位              │
                    └──────────────────┬──────────────────────────┘
                                       │ 低中频 RIR
                                       │
fc ~ 20 kHz         ┌──────────────────▼──────────────────────────┐
                    │ 高频几何：1–2 阶镜像 + 修正光追 + 棱边绕射    │
                    │ → 子带能量、早期尖峰、扩散尾音                │
                    └──────────────────┬──────────────────────────┘
                                       │ 高频 RIR / 包络
                                       ▼
                    ┌─────────────────────────────────────────────┐
                    │ RirComposer（分层合成）                      │
                    │ 精确早反射 / 结构尖峰 / 低频模态 / 统计尾音   │
                    └──────────────────┬──────────────────────────┘
                                       │ 连续 48 kHz 空间 RIR
                                       ▼
                    ┌─────────────────────────────────────────────┐
                    │ LR4 分频 + UPOLS 分区卷积                    │
                    │ 前台实时，只读当前 RIR 版本                  │
                    └──────────────────┬──────────────────────────┘
                                       ▼
                              OpenAL / 空间解码
```

工程原则：

1. **共享外围，隔离求解器**：RIR 合成、LR4、UPOLS、空间解码只写一套；
   `WaveRirSolver` 只负责低中频，FDTD/ARD 可替换。
2. **生成与播放解耦**：RIR 在后台线程生成；音频线程只做卷积和交叉淡变。
3. **不可变发布**：每次更新生成新的 `SpatialRir`，音频线程原子换引用，不原地改。
4. **先 parity，后升级**：第一阶段把现有 tap 烘焙成 RIR，用新卷积路径重放同一套声学，
   证明“换播放方式不改变声音”，再接波动/绕射。

## 3. 核心数据模型（建议）

### 3.1 `SpatialRir`

```java
public record SpatialRir(
    int sampleRate,          // 48_000
    int channels,            // 见“输出格式”决策：6 或 4（FOA）
    float[][] samples,       // [channel][frame]，连续、已对齐 t=0
    double validFromSeconds, // 低频求解器有效起点，通常 0
    double lengthSeconds,
    long roomVersion,
    long speakerVersion,
    String solverId          // "legacy-bake" / "fdtd" / "ard" / "hybrid"
) { }
```

约束：

- 不可变；数组在发布后不再修改。
- 长度上限由配置决定（建议 2.0–4.0 s，待定）。
- 峰值不做归一化；保留物理/引擎电平关系，避免每次更新改变响度。
- 需要 `roomVersion` / `speakerVersion` 防止旧 RIR 覆盖新房间。

### 3.2 `RirRequest`

```java
public record RirRequest(
    AcousticVoxelGrid grid,
    RoomAcousticSnapshot scene,
    List<SpeakerDescriptor> speakers,
    Vec3 listener,
    double fcHz,
    double lengthSeconds,
    int sampleRate,
    long roomVersion,
    long speakerVersion,
    RirOptions options
) { }
```

`RirRequest` 在客户端线程构造，只包含不可变快照；不把 `ClientLevel` 带进后台线程。

### 3.3 `WaveRirSolver`

```java
public interface WaveRirSolver {
    SpatialRir solve(RirRequest request);   // 阻塞，后台线程调用
    String id();
    boolean available();
}
```

实现顺序：

1. `LegacyBakeSolver`：把现有 direct/reflection/late tap 烘焙成连续 RIR（parity 用）。
2. `FdtdWaveRirSolver`：M0/M2 的 FDTD。
3. `ArdWaveRirSolver`（可选）：M4 的 GPU-ARD。

### 3.4 `RirComposer`

```java
public interface RirComposer {
    SpatialRir compose(RirRequest request, LowBand low, HighBand high);
}
```

分层（按时间/频率）：

| 层 | 区间 | 来源 | 保留特征 |
| :--- | :--- | :--- | :--- |
| 精确早反射 | 0–40/80 ms | 镜像源/路径 | 精确子样本延迟、极性、方向 |
| 显著结构尖峰 | 约 50–200 ms | 光追 Peak Buffer | 颤动回声、后墙强反弹、长廊 |
| 低频模态 | 20 Hz–fs | 波动求解器 | 驻波、模态、低频绕射 |
| 统计扩散尾音 | 混合时间后 | 能量包络 × 随机载波 | 连续感、无离散颗粒 |

### 3.5 `PartitionedConvolver`（UPOLS）

```java
public final class PartitionedConvolver {
    public void swap(SpatialRir rir);                    // 音频线程，O(1) 换引用
    public void process(float[][] input, int frames, float[][] output);
    public double latencySeconds();
}
```

分区建议：

- 块长 `BLOCK_FRAMES = 2048`（现有引擎值，保持兼容）。
- FFT 大小 4096（2×块长），RIR 5 s 时约 **118 个分区**。
- 每块：1 次正向 FFT + 118 次复数乘加 + 1 次逆向 FFT（每通道）。
- 6 通道频谱约 **11.6 MB**（complex float），另加输入 FDL 与输出缓冲；
  5 s 的 6 通道 RIR 仍远低于显存/内存压力。
- 交叉淡变：50–100 ms，在输出端对新旧 RIR 两路卷积结果做等功率/线性淡变。
- 所有缓冲区预分配；音频线程无 `new`、无锁、无文件/日志 I/O。

现有 `FirProcessor` 已经是 OLA 卷积，可作为实现参考；`Fft` 目前是
`audio/dsp` 包内可见，重构时需要决定是提升为公共工具还是在新包复制一份
（建议提升，避免两套 FFT 漂移）。

### 3.6 `Lr4Crossover`

```java
public final class Lr4Crossover {
    public void split(float[][] input, float[][] low, float[][] high);
}
```

- 4 阶 Linkwitz-Riley：两级 2 阶 Butterworth 级联；分频点各 -6 dB，同相相加平坦。
- 低/高分支必须共享同一延迟基准，否则分频点会出现相位凹陷。
- `fc` 建议 600–800 Hz 起步（待用户确认），不直接冲 1.5 kHz。

### 3.7 `RirUpdateScheduler`

```java
public final class RirUpdateScheduler {
    public void request(RirRequest request);   // 客户端线程，合并请求
    public void tick();                        // 后台线程，按预算执行
}
```

规则：

- 同一 `roomVersion`/`speakerVersion` 不重复求解。
- 移动阈值、最小间隔沿用现有 Performance 配置语义（但不要复用离散 tap 的预算）。
- 求解期间旧 RIR 继续播放；完成后 `PartitionedConvolver.swap()` 交叉淡变。
- 失败/超时保留旧 RIR，不静音、不抛到音频线程。

## 4. 与现有代码的映射

### 4.1 新增包

建议 `com.example.cinema.client.media.audio.rir`：

```text
SpatialRir.java
RirRequest.java
RirOptions.java
RirComposer.java
RirUpdateScheduler.java
WaveRirSolver.java
LegacyBakeSolver.java
PartitionedConvolver.java
Lr4Crossover.java
RirDiagnostics.java
```

### 4.2 直接复用

| 现有 | 用途 |
| :--- | :--- |
| `AudioChunk` | 5.1 输入，格式不变 |
| `Fft` | FFT 核心（提升可见性或抽公共工具） |
| `FirProcessor` | OLA/分块卷积参考实现 |
| `AcousticVoxelGrid` | 体素快照，M0/ARD 共用 |
| `AcousticScene` / `RoomAcousticSnapshot` | 房间/扬声器快照 |
| `CudaRayTracer` / `CudaSpecularSolver` | 高频几何来源 |
| `ImageSourceSolver` / 路径求解 | 精确早反射 |
| `IrAcousticSnapshot` / `LoopbackIrEngine` | 新路径的 parity/离线测量 |
| `OutputLimiter` | 输出端保持不变 |

### 4.3 计划退出（验收后）

- `LateReflectionBus` 的离散 tap/延迟线/一阶低通；
- `WetLayout` 的 ghost 聚类；
- `ScatterRayBudget` / `ScatterAccumulator` / `DiffuseRaySampler`；
- `AvReceiverPlayback` 中对应的 late path / wet 调度代码；
- `CinemaAudioEngine` 的 24 wet source 池（改为 RIR 输出后不再需要）。

注意：这些删除必须按阶段、可回滚；在用户验收前只标记 `@Deprecated` 或保留在
feature flag 后面，不直接删。

## 5. 分阶段计划

### R0：基线数据（不改代码）

按 HANDOFF §1 采集：

- 记录房间尺寸、RT60/R/`rc`、wet target/sourceGain、reflection/wet tap 数；
- 固定一个房间和听位，后续所有阶段用同一场景。

**用户决定（2026-12-03）**：R0 **不做 A/B**，**不记录 CPU**。

**退出标准**：房间/引擎基线数据齐全，用户确认场景；没有这一步，不进入 R1。
R0 已完成，见 [R0-BASELINE-2026-12-03.md](R0-BASELINE-2026-12-03.md)。

### R1：RIR 数据模型 + UPOLS + LR4（先 parity）

范围：

- 新增 `SpatialRir`、`PartitionedConvolver`、`Lr4Crossover`、`LegacyBakeSolver`；
- 把现有 direct/reflection/late tap 烘焙成 RIR；
- 用 feature flag `rirEngineEnabled`（默认 **false**）切换；
- 保留现有路径作为对照。

**进展（2026-12-03）**：`SpatialRir`、`PartitionedConvolver`、`Lr4Crossover`、
`LegacyBakeSolver`（每扬声器 direct RIR）、`LegacyTapBaker`（tap → 6×N 矩阵，
留作 R2）、`RirDirectPath`（direct 播放接入）已实现并通过 30 项离线测试；
direct parity 误差 < `1e-6`（约 `-120 dB`）。播放端用
`-Dcinema.audio.rir=true` 显式开启，默认仍走旧路径；尚未做游戏内 A/B 和
5 s 实时 CPU 测试。详见 [R1-RIR-CORE-2026-12-03.md](R1-RIR-CORE-2026-12-03.md)。

**已定（2026-12-03 用户选择）**：R1 parity 使用**每物理扬声器对角 RIR**；
反射/晚场仍走旧路径，R2 再替换。播放引擎已按 2048 帧分块，接入时使用
`PartitionedConvolver.processBlock()`，不引入额外块延迟。
**用户 A/B（2026-12-03）**：`on/off` 无可听区别，符合 direct parity 预期；
移动、转头、seek、暂停后切换均正常。`/cinema_rir` 记录 9 源 `1.11–1.16 ms/block`、
`2.60–2.72%` 单核；按 6 通道折算约 `1.73–1.81%`，满足 R1 `< 2%` 目标。

**退出标准**：

- 开关前后 A/B 无可闻差异（目标 parity < -120 dB，至少 < -60 dB）；
- 4 通道/6 通道连续 RIR 的实时 CPU < 2% 单核；
- 切换、移动、seek 无 click/underrun；
- 用户游戏内验收通过。

### R2：用 RIR 替换离散晚场

范围：

- `AvReceiverPlayback` 的 order-2/3/4 late bus 改为写入 `RirComposer`；
- `CinemaAudioEngine` 去掉 24 wet source 池（或置零）；
- 保留一阶/精确早反射的精确路径。

**完成（2026-12-03 用户确认收尾）**：`MatrixPartitionedConvolver`（6×N 稀疏矩阵、
整块 FFT）、`LateRirComposer`（早期 tap + 扩散尾）、`FastLateTapBaker`、
`LateRirPath`（后台烘焙/准备、750 ms 节流）已实现；R2a 物理扬声器映射与 R2b
连续 RIR 晚场已接入 `CinemaAudioEngine`，用 `-Dcinema.audio.lateRir=true` 或
`/cinema_rir late on` 开启，去掉 24 个 wet source，late 混入 physical direct
source；矩阵未就绪时回退离散物理晚场。早反不参与。

实测：`path RIR`、late `4.3–5.1 ms/block`（约 `10–12%` 单核，低于离散物理
late 的 `6.5 ms`）、首次烘焙 `413 ms / 2278 taps`、无错误。R2 保留 opt-in，
不改为生产默认。详见 [R2-LATE-RIR-2026-12-03.md](R2-LATE-RIR-2026-12-03.md)。

**退出标准**：

- 大房间的晚场连续感、无离散颗粒；
- `lateReverb`/`scattering` A/B 仍可切换；
- source 预算下降，CPU 不升；
- 用户游戏内验收通过。

### R3：低中频波动求解器（M0/M2）

范围：

- `FdtdWaveRirSolver` 接入 `WaveRirSolver`；
- 先离线 RIR（M0），再实时/准实时；
- `fc` 建议 600–800 Hz（待定）；
- 低频 RIR 与 R2 的高频 RIR 做 LR4 拼接。

**完成（2026-12-03 用户验收）**：`WaveRirSolver` / `RirRequest` / `RirOptions`
契约、`HybridRirComposer`、`RirWavReader`、`PrecomputedWaveRirSolver` /
`FdtdWaveRirSolver`（离线 WAV）、`LowRirSet`、`LowFrequencyPath` 已实现；
source 1–9 的 5 s FDTD 低频 RIR 已生成；`/cinema_rir low all <bundle>` 加载
native RIR 并接入 direct low path：全局 first-arrival `221` samples 对齐、
direct/R2 late LR4 高通、FDTD 低频混入 physical speaker。用户确认全部通过；
R3 保留 opt-in，不改为生产默认。详见
[R3-WAVE-RIR-2026-12-03.md](R3-WAVE-RIR-2026-12-03.md)。

**退出标准**：

- 低频模态/驻波/绕射可听；
- 分频点 ±1 dB、亚毫秒对齐；
- 用户游戏内 A/B 通过。

### R4：高频修正 + 棱边绕射

范围：

- 修正 CUDA 光追的 6 项物理问题；
- 子带能量、镜面/漫反射混合、EDR + Peak 双轨；
- BTMS/UTD 棱边绕射 + 扬声器指向性；
- 输出进入 `RirComposer`。

**进展（2026-12-03）**：6 项 CUDA 光追物理修正已在 `rt_trace.cu` 中并由
`RayTraceGoldenRoomTest` 覆盖；R4a `RtPeakSplit`，R4b0 材质 scatter，R4b1
`rtpeak:`/`rt:` 接入 `LateRirPath`，R4b2 CUDA continuation 按 scatter 混合
镜面/漫反射并重新生成 `rt_trace.ptx`，R4c0 `HighFrequencyBands`，R4c1
`BinTap.bands`，R4c2 把 6 带能量写入 CUDA kernel（逐跳材质反射 + ISO 9613-1
空气吸收），R4c3 把 `Tap.bands` 接进 `FastLateTapBaker`：5 个 high-shelf
按相邻频带过渡替换 RT 晚场的启发式 damping/材质中高频段。R4d0 在 CUDA
kernel 内归约 `channel × timeBin × band` EDR，并用它驱动 `LateRirComposer`
的连续 6 带扩散尾；FOA 与独立 GPU Peak Buffer 仍未开始。详见
[R4-HF-2026-12-03.md](R4-HF-2026-12-03.md)。

**退出标准**：

- 玻璃/硬墙/长廊的镜面与绕射可听；
- 与 R3 低频拼接无断层；
- 用户游戏内验收通过。

### R5（可选）：GPU-ARD + 删除旧路径

范围：

- `ArdWaveRirSolver` 替换 FDTD；
- 删除 R2 已替换的离散 late bus / wet layout / scatter 预算；
- 更新文档和配置。

**退出标准**：

- 波动上限 1.5–2.5 kHz；
- 大房间重算 < 0.5 s 无 NaN；
- 旧路径删除后所有回归测试和游戏内验收通过。

## 6. 验收清单

每个阶段都必须同时满足：

### 声音
- [ ] 与上一阶段 A/B 无可闻回归（用户游戏内）
- [ ] 分频点无凹陷/断层
- [ ] 无 click、无 zipper、无 underrun
- [ ] 移动/转头/seek/切换房间时无 pop

### 性能
- [ ] 音频线程单块处理时间 < 2.67 ms（48 kHz / 128 frame 预算）
- [ ] 4/6 通道连续 RIR 的卷积 CPU < 2% 单核（R1 目标）
- [ ] 无音频线程分配/锁/文件 I/O
- [ ] 多接收器同时播放不互相抢 context/GPU

### 数据
- [ ] `run-info` / 诊断日志记录 RIR 长度、分区数、fc、求解器、更新耗时
- [ ] 保留 A/B 文件和 `m0_report` 类报告
- [ ] 记录用户听感结论和场景

## 7. 风险与对策

| 风险 | 影响 | 对策 |
| :--- | :--- | :--- |
| 分频点缝合 | 低音绕过来、高音断崖 | LR4 + 同一延迟基准 + 电平校准；先 600–800 Hz |
| 材质/RT60 校准 | 波动房间与当前引擎衰减不一致 | R0 先测 RT60/R/rc；M0 用同一场景；不擅自改默认值 |
| 实时分配/GC | 音频线程卡顿 | 预分配、不可变发布、后台求解、交叉淡变 |
| FFT CPU 预算 | 多通道卷积吃满单核 | 分区大小/通道格式实测；必要时 GPU |
| 多接收器 | context/GPU 竞争 | 每接收器独立 RIR/卷积；共享 GPU 时低优先级 stream |
| 非 NVIDIA 回退 | 波动/光追不可用 | 保留现有离散路径 + 精确早反射 + 统计尾音 |
| 大房间内存 | RIR/体素过大 | 限制最大体积、自动降 `fc`、回退几何 |
| 5 s 尾音窗 | 短 RT60 房间被窗函数拖成假 5 s 衰减 | 捕获长度与窗衰减解耦：平顶 + 末端短淡出，或窗时间常数跟随 RT60（需用户确认） |
| 房间检测盒抖动 | RT60/R/反射种子随检测盒变化 | 多平面房间：小扇区 + median 会跳；见 [ROOM-DETECTION-MULTIPLANE.md](ROOM-DETECTION-MULTIPLANE.md)，先做导出器/M0 临时处理 |
| 旧路径删除过早 | 无法回滚 | feature flag + 分阶段验收 + 保留 tag |

## 8. 已确认 / 仍待拍板

已确认（2026-12-03）：

1. **先做 R0**（基线数据），再进入 R1。
2. **`fc = 521 Hz`**。
3. **RIR 长度 = 5 s**。
4. **R0 场景**：`spike` 的 `137, -55, 91`，房间 `12.00 × 3.82 × 6.75 m`，
   RT60 0.38 s（15:38/15:39 重复组；不是 48 m 立方体）。
5. **M0 材质**：接受物理 T30（full 3.53 s / 125 2.59 s），不做 parity 校准。

仍待拍板：

1. **空间输出格式**：每扬声器 RIR（推荐先做 parity），还是 FOA 4 通道？
2. **目标硬件 / 非 NVIDIA fallback**：RTX 3060/4060 级？波动/光追不可用时回退几何？
3. **M0 的位置**：R1 parity 之后，还是 R2 之后？
4. **feature flag 默认值**：`rirEngineEnabled` 默认 false，确认？
5. ~~**5 s RIR 的获取方式**~~：已解决，`LoopbackIrEngine.TAIL_SECONDS`
   从 `1.5` 改为 `5.0`；新的 `/cinema_ir` 会保留 5 s 尾音。

## 9. 非目标

- 不在本文阶段改任何声学默认值（`lateReverb`、材质表、`fc` 等）。
- 不删除 FDN 之外的现有功能；FDN 已删除，不重新引入。
- 不把实验代码合并回 `main`，直到用户游戏内验收。
- 不引入 test scene / visual spike / barrier 测试方块。

## 10. 下一步

R0/R1/R2/R3 已完成：R1 direct parity 通过，R2 late 连续 RIR 与 R3 低频 FDTD
均通过用户游戏内验收。下一步：

1. 进入 R4：修正光追、子带能量、镜面/漫反射混合、EDR + Peak、BTMS/UTD
   棱边绕射 + 扬声器指向性；
2. R3c 准实时低 RIR 重算作为 R4 前后的可选优化；
3. 每完成一个阶段，按 §6 提交数据并等待游戏内验收，不自行推进下一阶段。

## 11. 额外优化：CUDA

> 记录时间：2026-12-03。当前 CUDA 只覆盖旧 FIR 和 order≥3 光追；
> R1/R2 新 RIR 卷积仍是 CPU。以下为后续可选优化，不改变当前 R2 验收范围。

### 11.1 当前实际使用

| 项 | 状态 |
| :--- | :--- |
| `CudaFirBackend` / `fir_conv.ptx` | direct + reflection 4096-tap FIR；仅 `-Dcinema.audio.cuda=true` |
| `CudaRayTracer` / `rt_trace.ptx` | order≥3 扩散晚场；需 `lateReverb + scattering + rayTracing` 且 GPU 可用 |
| `CudaSpecularSolver` / `rt_specular.ptx` | 已实现/有测试，**未接入生产** |
| R1 `PartitionedConvolver` | CPU Java FFT |
| R2 `MatrixPartitionedConvolver` | CPU Java FFT；实测 late 约 4.3–5.1 ms/block、10–12% 单核 |

### 11.2 优先优化项

1. **GPU 矩阵卷积（R2 最高优先）**
   - 把 6×N 稀疏矩阵的 UPOLS 搬到 CUDA；
   - 每音频 block 一次 launch，输入 FFT / 输出 IFFT / 稀疏 pair 乘加都在设备；
   - 目标：late 从 4.3 ms 降到 < 1 ms/block，至少 < 2 ms；
   - CPU 版本保留为 fallback 和 parity 基准。
2. **GPU 对角卷积（R1）**
   - `PartitionedConvolver` 的 9×4096-tap direct RIR 同样驻留设备；
   - 与 R2 共用 FFT/拷贝/stream 基础设施；
   - 目标：direct 从 1.1 ms 降到 < 0.5 ms/block。
3. **持久设备缓冲 + 版本号**
   - RIR/矩阵/tap 双缓冲，音频线程只提交版本；
   - 避免每块 H2D/D2H 和 JNA 调用开销；
   - 失败/超时回退 CPU，不阻塞音频线程。
4. **共享 context + 优先级 stream**
   - CUDA FIR、R2 矩阵卷积、RT 共用 `CudaContext`；
   - 音频 DSP 用高优先级 stream，RT 用低优先级；
   - RT kernel 不得抢占音频 block（R2 预算 < 2.67 ms/128 帧）。
5. **GPU late 烘焙/合成（可选）**
   - `FastLateTapBaker` / `LateRirComposer` 目前 CPU 后台（首次 2278 tap 约 413 ms）；
   - 可移到 GPU 或保持后台 worker；优先级低于实时卷积。
6. **`CudaRayTracer` 设备端累积**
   - on-device ping-pong tap bins、时间累积、GPU 发布；
   - 减少 readback 和 CPU `RtLateFieldBins` 折叠；
   - 为 R4 的修正光追/EDR/绕射留接口；
   - R4d0 已加 `channel × timeBin × band` EDR（6 带原子累加）；
     后续可改为 per-block shared reduction，并扩展 FOA `W/X/Y/Z`。
7. **`CudaSpecularSolver` 接入**
   - 作为 GPU 镜面路径求解器（order 2–3）接入，替代/补充 CPU image source；
   - 确定性、无采样方差；保留 CPU 精确解作为 parity。
8. **PTX/驱动兼容性**
   - 当前 `rt_trace.ptx` / `rt_specular.ptx` 为 `.version 8.7` / `.target sm_75`，
     隐含 CUDA 12.8 / R570+ 与 RTX 20 系门槛（审查 B3-10）；
   - 后续用更低目标（如 `compute_61`/`compute_52`）重编，源码保留在
     `docs/examples/cuda_audio/`，清理本地路径。
9. **基准/验收**
   - 保留 CPU/GPU parity（目标 < -120 dB，至少 < -60 dB）；
   - 记录每块耗时、单核占用、显存、首次初始化时间；
   - 移动/转头/seek 无 click/underrun，失败自动回退 CPU。

R5 的 GPU-ARD 是波动低频求解器，和这里的“实时 RIR 卷积 GPU 化”分开评估。
