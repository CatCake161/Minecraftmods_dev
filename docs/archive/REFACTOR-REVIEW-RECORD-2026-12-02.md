# 外部审查重构项核对记录（2026-12-02）


> **已归档（历史）。当前入口：[../README.md](../README.md)。**
> 本文件不再维护“当前状态”，仅用于追溯。
> 核对对象：[EXTERNAL-REVIEW-2026-11-25.md](EXTERNAL-REVIEW-2026-11-25.md)（Gemini 审查报告）
> 以及同批新增的 [CUDA-SPECULAR-SOLVER.md](../acoustics/reference/CUDA-SPECULAR-SOLVER.md)、
> [DIRECTIVITY-IIR-BUDGET.md](../acoustics/reference/DIRECTIVITY-IIR-BUDGET.md)。
> `docs/Minecraft影院模组代码审查准备.docx` 已提取正文核对，内容与
> `EXTERNAL-REVIEW-2026-11-25.md` 重叠，没有额外的独立条目。
>
> **基线：** 当前工作区（分支 `acoustic-simulation`，最后提交 `f97f5b1`，2026-11-24）。
> 审查之后的大量修复尚未提交，因此本记录按“当前工作区代码”判定，而不是按
> `f97f5b1` 判定。审查报告开头也声明“未经项目组逐条核实”，本记录以代码为准。

## 状态口径

| 状态 | 含义 |
| :--- | :--- |
| **已修** | 当前代码已实现审查建议，且能在源码中直接定位证据。 |
| **部分修复** | 关键路径已改，但审查点中的一部分仍存在。 |
| **未修** | 当前代码仍是审查描述的行为。 |
| **设计取舍** | 代码行为与审查建议不同，但属于有意选择，需在文档中说明而不是直接改。 |
| **待复现** | 需要真实设备/世界/压力场景才能确认，静态代码无法下结论。 |

---

## 一、P0 总表（16 项）

| # | 编号 | 结论 | 证据（当前工作区） | 说明 |
| :---: | :--- | :--- | :--- | :--- |
| 1 | B3-01a | **已修** | `docs/examples/cuda_audio/rt_trace.cu:108-127`、`:316` | `segmentClear` 入口已减网格原点，阴影射线在非零原点世界不再越界。 |
| 2 | B3-01b | **已修** | `rt_trace.cu:25-28`、`:286-297`；`AvReceiverPlayback.java:121` | NEE 改为 `order = b + 1 >= minOrder`，生产 `RT_MIN_ORDER = 3`，3..bounces 全部入 late field。 |
| 3 | B3-02 | **已修** | `rt_trace.cu:29`、`:221-230`、`:267-277`；`AvReceiverPlayback.java:2521-2581` | 已补命中点到扬声器延迟、首跳方向、`sqrt(4π/rays)` 归一化；Java 侧统一 `AcousticScale` 米/方块转换。 |
| 4 | B2-02 | **部分修复** | `CudaRayTracer.java:312-359`、`:451` | 内核回传 6 声道且 Java `Hit` 保留全部 `channelGain/channelDelay`，播放端已折叠 6 声道；但 `cuLaunchKernel` 前仍无 `Reference.reachabilityFence(args)`，每次 `trace()` 仍新建 30+ 个 `Memory`。 |
| 5 | B3-04a | **已修** | `CinemaAudioEngine.java:2476-2477` | 0 物理扬声器视为合法布局，不再对 `sources[0] = 0` 调 OpenAL。 |
| 6 | B3-04b | **已修** | `CinemaAudioEngine.java:1149-1154` | `firBackend.close()` 已移到 `run()` 的 `finally`；`cleanup()` 只做状态清理。 |
| 7 | B3-05 | **已修** | `CinemaAudioEngine.java:229`、`:233`、`:2496-2502` | `lateTaps`/`wetLayout` 改为 `volatile` 不可变 record 原子发布；`currentDevice()` 直接返回 `deviceHandle`。 |
| 8 | B2-03 | **未修** | `LateReflectionBus.java:554-561`、`:588-597` | 仍先把整块写入环形缓冲再按 `(start + i - delayInteger)` 读取，接近历史上限的 tap 会读到当前块未来样本；tap 循环顶部仍无 `fade <= 0 && fadeTarget <= 0` 跳过。 |
| 9 | B2-01 | **未修** | `MaterialReflectionFilter.java:18-33`；`ScatterAccumulator.java` | `CACHE` 仍是无上限 `ConcurrentHashMap`，键仍是连续浮点材质；无量化、无容量上限、无统一 `clearAll()`。 |
| 10 | B2-04 | **未修** | `ImageSourcePathSolver.java:247-248`、`:397-398`、`:493-497` | 中间层仍用 `plane.signedDistance(listener) <= EPSILON` 剪枝；`buildTap` 仍直接 `world.occlusion(previous, point)`，没有 `PATH_INSET` 内缩。 |
| 11 | B3-03 | **已修** | `AvReceiverPlayback.java:107` | `LATE_PATH_FAST_ORDER = 2`，与 `RT_MIN_ORDER = 3` 分工一致。 |
| 12 | B3-06 | **未修** | `Ffmpeg.java:131-156`、`:158-235` | `runCapture()` 仍在当前线程读到 EOF 后才 `waitFor`，超时仍不生效；`probeVideo`/`probeDuration`/`probeAudio` 仍是 3 次独立 `ffprobe`。 |
| 13 | F-02 | **部分修复** | `AvReceiverConfigScreen.java:1091-1142` | 已加 `scanGeneration` 并在循环内检查；但仍是裸 `new Thread`（`:1095`、`:1169`、`:1458`），`CinemaConfigScreen`、`ClientReceiverCommand`、`ClientIrCommand` 也仍各自建线程，没有共享有界线程池。 |
| 14 | B4-01 / B4-02 | **未修** | `RemotePairingHandler.java:44-48`、`:55-58`；`AvReceiverControlHandler.java:23-56` | 鉴权失败仍调用 `sendList()` 扫 289 区块；所有 C2S handler 仍无按 UUID 的频控；`SEEK`/`SET_VOLUME_DB` 等仍直接使用 `payload.value()`，没有 `Double.isFinite` 校验。 |
| 15 | B4-03 / B4-04 | **未修** | `ScreenBlockEntityRenderer.java:107-110`；`ScreenBlockEntity.java:114-140`；`ProjectorBlockEntity.java:152-167` | 每个屏幕格仍各自 `setFocusBlur()` 并绘制；`connected()` 仍遍历 `Direction.values()` 六方向，会跨平面串连；投影仪仍每 20 Tick 对整屏 `findOwner()` BFS。 |
| 16 | F-01 | **未修** | `AvReceiverPlayback.java`（3496 行，154 个字段级声明） | 仍是单一巨型类，没有拆成 `PlaybackClockController` / `DirectAudioRouter` / `AcousticReflectionCoordinator` / `CudaRtPipeline`。 |

---

## 二、Batch 1：入口、命令、配置与 GUI

| 编号 | 结论 | 证据 | 说明 |
| :--- | :--- | :--- | :--- |
| F-01 | **未修** | 见 P0 总表第 16 项 | 同上。 |
| F-02 | **部分修复** | `AvReceiverConfigScreen.java:1091-1142` | 取消检查已加，线程池与其余调用点未改。 |
| F-03 | **部分修复** | `CinemaClient.java:90-102`；`RemoteControllerClient.java:36-52` | 遥控分支内部已用 `level.isClientSide` 守住发包/开屏；但 `CinemaClient` 入口没有早退，非遥控物品在单人集成服务端线程仍会读到 `CinemaClientConfig.get()`，审查建议的“入口即 `if (!world.isClientSide) return PASS`”未做。 |
| F-04 | **部分修复** | `CinemaClientConfig.java:580`、`:635` | 数值写入已有 `Double.isFinite` 兜底；但没有不可变 `Snapshot`/`volatile` 原子发布，也没有逐字段容错的 JSON 读取，单字段类型错误仍可能中断整份配置。 |
| F-05 | **未修** | `ClientAcousticsCommand.java:361-363`、`:425-443` | `dump()` 仍只传 `config.lateReverb()`，没有与 `scatteringEnabled()` 合取；`lateSettings()` 仍复制功率/临界距离公式；`dumpPaths()` 仍在客户端主线程同步跑高阶求解。 |
| F-06 | **未修** | `AvReceiverPlayback.java:443`、`:452-457`、`:541-543`、`:622-624` | `sync()` 先 `updateChannelLayout()` 再判断暂停；暂停分支没有同步 `lastExpectedSeconds`；`close()` 中 `audio = null` 之后仍有 `if (audio != null) engineTaps(...)` 死代码。 |
| F-07 | **未修** | `AvReceiverConfigScreen.java:386`、`:429`、`:763`、`:1272-1297` | `render` 仍每帧调用 `filteredEntries()` 重新过滤；Speakers 页仍按区块半径扫描（`refreshSpeakers`），没有改为切页/低频刷新。 |
| F-08 | **未修** | `CinemaClient.java:184-192`；`AvReceiverConfigScreen.java:82` | 断线只重置 `spikeEnvironmentPrepared`/`fixedPlayerPos`，没有清空 Spike 计数；`rememberedMedia` 仍是静态 `HashMap`，没有断线清理。 |
| F-09 | **未修** | `ClientProjectorCommand.java:176-201` | 仍扫 `9×9` 区块后取最近，没有按 64 格做欧氏距离截断；提示与帮助文档口径仍不一致。 |
| F-10 | **未修** | `SpeakerRole.java`（无 `channelIndex()`） | 枚举仍无显式 `channelIndex()`；GUI 基类、`CinemaSpikeHarness` 等抽取未做；版本号仍是 `Alpha 0.0.1`。 |

---

## 三、Batch 2：声学几何、房间、FIR、DSP 与 VBAP

| 编号 | 结论 | 证据 | 说明 |
| :--- | :--- | :--- | :--- |
| B2-01 | **未修** | 见 P0 总表第 9 项 | 无上限缓存 + 连续浮点键仍在。 |
| B2-02 | **部分修复** | 见 P0 总表第 4 项 | 6 声道已修；`reachabilityFence` 与 `Memory` 复用未修。 |
| B2-03 | **未修** | 见 P0 总表第 8 项 | 因果越界与死 tap 空转仍在。 |
| B2-04 | **未修** | 见 P0 总表第 10 项 | 中间层剪枝与 `PATH_INSET` 仍在。 |
| B2-05 | **未修** | `WetLayout.java:128-134`、`:532-533`、`:33`、`:88-96`、`:680-688` | 新建 `GhostTrack` 时 `energy` 仍默认为 0（只在匹配到已有 track 时于 `:527` 赋值）；`MAX_ORDER` 仍为 4（配置可到 8）；`toLocal()` 的 Y 仍直接取 `ry` 而未与 `up` 点积；`validPosition()` 仍拒绝长度 ≈ 0 的位置。最后一项是听者相对坐标，**原点扬声器**是否合法需按坐标语义确认，暂记为设计取舍候选。 |
| B2-06 | **部分修复** | `CudaContext.java`（`volatile` + `GPU_LOCK`）；`CudaFirBackend.java:247-250`、`:382-409` | `CudaContext` 竞态已修；`CudaFirBackend.process()` 仍每块 `hTaps.write(...)` 全量上传，`kernelParams()` 每次新建 7 个 `Memory`，没有 `tapsDirty` 增量上传，也没有 `pendingFilter` 排队。 |
| B2-07 | **已修** | `RoomDetector.java:97-98`、`:120-132`；`MirrorPlaneDiscovery.java:240-243`；`AcousticVoxelGrid.java:125-143` | 稳定化后的 `minX/maxX/...` 已用于 6 个 `AcousticSurface`；空 `VoxelShape` 在 `skipDistance` 前已判 `isEmpty()`；`AcousticVoxelGrid` 对 `material == null` 使用默认吸收/散射，不再 NPE。 |
| B2-08 | **未修** | `SpeakerDataProfile.java:568-587`、`:589-646` | `parseFrequencies()` 仍只 `Arrays.sort(values)`，`onAxis` 与各 `Row.spl` 按原索引读取，乱序 JSON 仍会静默错位。 |
| B2-09 | **部分修复** | `AcousticScene.java:39-44`；`RoomFloodFill.java:52-53`；`RtLateFieldBins.java:91-102`、`:187-196`；`Vbap.java:185-235`、`:286-306`；`SpeakerDataProfile.java:218-254`；`AcousticMaterials.java:184` | `AcousticScene` 转头只是缩短重探测间隔，仍会重跑 `RoomDetector.detect()`；`RoomFloodFill` 仍固定 `MAX_CELLS` 队列；`RtLateFieldBins` 仍全扫 196K bin；`Vbap` 仍无共面退化面过滤，`horizontal()` 每次排序；`directivityPowerIntegral()` 仍 72×36 双循环；`forState()` 仍无缓存。 |
| B2-10 | **部分修复** | `SpeakerDataAssignments.java:148-149`；`CommonAcousticFirProfile.java:163-170` | 键已含维度 + 坐标，跨存档覆盖已修；`quantize()` 仍可能返回 `-0.0`；`ImageSourceSolver`/`ImageSourcePathSolver` 重载与 `rt60*Meters()` 命名未收拢。 |

---

## 四、Batch 3：播放、OpenAL、FFmpeg 与 CUDA 内核

| 编号 | 结论 | 证据 | 说明 |
| :--- | :--- | :--- | :--- |
| B3-01 | **已修** | 见 P0 总表第 1、2 项 | 内核已修。 |
| B3-02 | **已修** | 见 P0 总表第 3 项 | 内核 + Java 单位/延迟/方向/归一化已修。 |
| B3-03 | **已修** | `AvReceiverPlayback.java:107` | 已改为 2。 |
| B3-04 | **已修** | 见 P0 总表第 5、6 项 | 0 扬声器与 CUDA FIR 生命周期已修。 |
| B3-05 | **已修** | 见 P0 总表第 7 项 | 不可变快照与设备句柄已修。 |
| B3-06 | **未修** | `Ffmpeg.java:131-156`、`:158-235` | 读流到 EOF 再 `waitFor` 的顺序未变；探针仍是 3 次进程。 |
| B3-07 | **已修** | `AvReceiverPlaybackManager.java:142-149`；`AvReceiverPlayback.java:420-424` | `sync()` 在 `STOPPED` 或 `mediaKey` 为空时直接 `close()` 并返回，不再为空闲接收器建删纹理。 |
| B3-08 | **部分修复** | `AvReceiverPlayback.java:2878-2897`、`:2565-2581`、`:2764-2768`；`Vbap.java:93-105` | 上游逐 tap `Vbap.pan` 调用已移除，统一由 `engineTaps()` 用预构建 `Panner` 计算；`buildRtGrid()` 已并入房间边界并在超预算时回退。但 RT tap key 仍是 `rt:channel:delay:localX:localY:localZ`（局部方向量化），没有改成审查建议的世界坐标 `world[0..2]`，转头时 key 仍会变化。 |
| B3-09 | **未修** | `VideoDecoder.java:107-108`；`StreamingAudioDecoder.java:35` | 仍固定 `-fps_mode passthrough`，VFR 漂移未处理；`process` 字段仍非 `volatile`。 |
| B3-10 | **部分修复** | `docs/examples/cuda_audio/rt_trace.cu`、`fir_conv.cu`；`rt_trace.ptx:1-7`、`rt_specular.ptx:1-7` | `.cu` 源码已纳入 `docs/examples/cuda_audio/`，PTX 中未检出开发者本地路径；但仍为 `.version 8.7` / `.target sm_75`，R570+/RTX 20 系门槛未消除。 |
| B3-11 | **部分修复** | `CinemaAudioEngine.java:307`、`:2619-2642`；`LibraryRegistry.java:35-43`；`MediaLibrary.java:128-130`；`OutputLimiter.java:48-53`；`FrameBufferPool.java`；`MediaLibraryCache.java:95` | `reclaimProcessed()` 已复用 `reflectionReclaimScratch`；但 `defaultRoot()` 仍每次 `Files.createDirectories`，`list()` 仍先 `.limit(250)` 再过滤，限幅器仍按线性峰值相加（非能量 RSS），`FrameBufferPool` 仍无分辨率分桶/断线清空，`MediaLibraryCache.flush()` 仍无临时文件原子替换。 |

---

## 五、Batch 4：屏幕/投影渲染、服务端实体与网络

| 编号 | 结论 | 证据 | 说明 |
| :--- | :--- | :--- | :--- |
| B4-01 | **未修** | `RemotePairingHandler.java:44-48`、`:55-58`；`DeviceNameHandler.java:65`；`ScreenBlockEntity.java:69-75`、`:142-146` | 鉴权失败仍 `sendList()`；屏幕改名仍 `applyToConnected()` 逐格 `setName()` → 每格 `markUpdated()` → 4,096 包；无 UUID 频控。 |
| B4-02 | **未修** | `AvReceiverControlHandler.java:23-56` | 入口没有 `Double.isFinite`；`seek`/`setVolumeDb` 仍直接接收 `payload.value()`。 |
| B4-03 | **未修** | `ScreenBlockEntityRenderer.java:107-110`；`ProjectorOptics.java:237` | 仍逐格 `setFocusBlur()` + `drawBlock()`；`uv()` 仍是 `Math.abs(clip.w) < 1e-6f`，镜头背面仍可能翻转。 |
| B4-04 | **未修** | `ScreenBlockEntity.java:114-140`；`ProjectorBlockEntity.java:152-167` | `connected()` 仍六方向 BFS；`tickScreenLink()` 仍每 20 Tick `findOwner()` 全屏 BFS。 |
| B4-05 | **部分修复** | `ScreenGeometry.java:95-120` | 最终 `width/height` 已 `Math.min(..., ScreenLimits.maxSize())`，不会输出 127 格；但仍左右各扫 63 格，且先横扩再纵扩，L 型屏幕仍随起点/渲染顺序变化。 |
| B4-06 | **未修** | `ProjectorCommand.java:32-33`；`AvReceiverBlockEntity.java:93-95`；`ProjectorBlockEntity.java:340-347` | `/cinema_projector` 仍无 `.requires(...)`；播放期仍每 20 Tick `markUpdated()`；`setRemoved()` 只清屏幕 owner，没有通知 `receiverPos` 清 `videoTarget`。 |
| B4-07 | **未修** | `SpeakerBlock.java:60-70`；`FloorstandingSpeakerBlock.java:66-86`；`ScreenBlockEntityRenderer` | `getTicker()` 仍不校验 `type == Cinema.speakerBlockEntity`；落地箱上半截仍会在非玩家破坏后被 ticker 重新放置；渲染器仍逐格处理光照/裁剪。 |
| B4-08 | **未修** | `CinemaClientMixin.java`、`CinemaMixin.java`；`SeatBlockEntity.java`；`AvReceiverBlockEntity.java:56`、`:404`、`:426-427`；`RemoteBinding.java` | 两个空模板 Mixin 仍在；`SeatBlockEntity` 仍是空壳；`audioOnly` 仍只写读持久化、没有业务消费者；`RemoteBinding` 仍是活跃绑定系统，与“万能无需绑定”的注释冲突未收口。 |
| B4-09 | **未修** | `RemotePairingListPayload.java:30-33`、`:76-78`；`RemoteBindPayload.java:29-34` | `Math.min(buffer.readVarInt(), MAX_ENTRIES)` 未防负数，负 count 会让 `new ArrayList<>(count)` 抛异常；非法枚举序号仍静默回退为 `PROJECTOR`/`RECEIVER` 等默认值。 |

---

## 六、两份新增设计文档的接入状态

### 6.1 `CUDA-SPECULAR-SOLVER.md`

- **设计已落地为独立实现：** `CudaSpecularSolver.java` 已存在，含 `createIfEnabled()`、`withSequenceLimit()`、`solve()`、`Result`/`Tap`，并有 `CudaSpecularSolverTest` 与 CPU 精确解对拍。
- **尚未接入播放路径：** 在 `src/client/java` 的生产代码中，除 `CudaSpecularSolver` 自身外没有调用点；`ImageSourcePathSolver`、`AvReceiverPlayback` 均未引用它。
- **结论：** 属于“已实现、未接入”。接入前需要确定它与现有 `LATE_PATH_FAST_ORDER = 2` 精确镜像、`RT_MIN_ORDER = 3` 光追的分工和 tap 去重键，避免与 B3-03 修复后的阶数分工重复叠加。

### 6.2 `DIRECTIVITY-IIR-BUDGET.md`

- **预算已完成：** `build/reports/directivity-*.md`（2026-11-25）包含 4/6/8 段与 3 段平滑的实测；结论是 4 段不达标（p95 2.95 dB / max 32.8 dB），6 段 p95 2.39 dB，8 段 p95 2.08 dB，1/3 倍频程平滑后 8 段 p95 0.94 dB。
- **生产代码未实现：** 当前仍直接使用 `SpeakerDataProfile.gainDb(h, v, f)` 查表/插值，没有逐 tap 的指向性 IIR；`docs/TODO.md` 的 R7 已同步该预算结论。
- **结论：** 属于“预算完成、实现未开始”。若继续，建议按文档结论先做 8 段 + 1/3 倍频程平滑，并保留 5° 分桶（相对 2° 仅多 0.17 dB RMS，但缓存小得多）。

### 6.3 后半部分的重构路线

`docs/Minecraft影院模组代码审查准备.docx` 后半部分还包含一条完整的“波动 + 几何混合”重构路线：按施罗德频率切分、低中频 FDTD/GPU-ARD、高频修正光追 + BTMS/UTD 边缘绕射、UPOLS 分区卷积播放，以及 M0–M4 路线图。已单独整理为
[WAVE-HYBRID-REFACTOR-SUMMARY.md](../acoustics/reference/WAVE-HYBRID-REFACTOR-SUMMARY.md)，与本文的“已实现/未实现”状态分开记录。M0 的离线验证工具链（`/cinema_m0 export`、`/cinema_ir`、`tools/m0/*.py`）已经落地，操作与判定规则见
[M0-PFFDTD-VALIDATION.md](../acoustics/stages/M0-PFFDTD-VALIDATION.md)。

---

## 七、核对结论

1. **P0 中真正的高危物理/崩溃项已基本清零：** B3-01a/B3-01b/B3-02（CUDA 光追坐标、NEE 阶数、延迟/方向/归一化/单位）、B3-04a/B3-04b、B3-05、B3-03 均已在当前工作区修复。
2. **仍未修的 P0 集中在四类：**
   - 实时音频因果/缓存：B2-03、B2-01；
   - 几何剪枝：B2-04；
   - 进程与死锁：B3-06、F-02；
   - 联机安全与服务端 TPS：B4-01/B4-02、B4-03/B4-04；
   - 架构：F-01。
3. **“部分修复”最多的区域是 Batch 2/3 的性能项：** 多数只做了其中一半（例如 B2-06 的 `CudaContext`、B2-09 的 `AcousticScene`、B3-11 的 `reclaimProcessed`），需要在后续提交中补齐，否则容易在文档里被误记为“已修”。
4. **两份新设计文档都没有改变当前播放路径：** CUDA 镜面求解器是独立类 + 测试，指向性 IIR 只有离线预算；接入前应先完成 B3-03 之后的阶数分工和 B2-01/B2-09 的缓存/热路径整理。

### 建议的下一步顺序

1. 先提交当前已修的 P0（B3-01/02/03/04/05、B2-07），避免与未提交改动混在一起。
2. 修 B2-03（因果余量 + 死 tap 跳过）与 B2-01（量化 + 上限），这两项直接对应爆音与 OOM。
3. 修 B3-06 的 `runCapture()` 读取线程/超时顺序与单次 `ffprobe`，再处理 F-02 的线程池收口。
4. 服务端侧单独一批：B4-01/B4-02 的鉴权失败早退、`Double.isFinite`、频控、屏幕改名只写主控格。
5. 最后再做 F-01 拆类与两份新设计的接入。
