# Cinema 代码库审查报告（2026-12-15）

> 日期：2026-12-15
> 分支：`r5-acoustic-overhaul`
> 性质：只读静态审查；未修改代码，未运行构建/测试（审查环境仅有 Java 17，项目要求 Java 21/25）。
> 范围：`src/main`（方块/方块实体/物品/配对/网络/命令）、`src/client`（媒体、视频、FFmpeg、音频引擎/路由、声学/RIR/CUDA、配置、GUI、渲染、Mixin、客户端命令）。
> 说明：关键问题均已对照源码核对文件与行号；不包含纯风格/命名问题。

## 总体结论

项目的模块划分和不少防御性检查是清晰的（`ProjectorSettingsHandler` 的有限值/范围校验、音量/电平的 NaN 钳制、配对距离与权限校验、配置 migration 框架等）。但存在一批高优先级问题，集中在：

1. 服务端网络输入的信任边界与区块加载；
2. 实时音频线程的线程安全、内存分配与生命周期；
3. 播放器 seek/flush/FFmpeg 生命周期；
4. 配置与媒体库数据的持久化可靠性；
5. CUDA 错误路径资源泄漏与宿主/内核契约漂移。

---

## 高优先级（建议优先修复）

### 1. 远端配对请求可在未授权时扫描任意位置，并强制加载/生成区块

**文件：** `src/main/java/com/example/cinema/network/RemotePairingHandler.java:40-49, 83-103, 114-124`

`handleRequest` / `handleAction` 在 `canUseAnchor(...)` 返回 false 后仍然调用 `sendList(...)`；`sendList -> list()` 又无条件调用 `level.getBlockEntity(anchor)`。在 `ServerLevel` 上 `getBlockEntity` 会通过 `getChunkAt` 同步加载/生成该区块。因此客户端无需遥控器、无需靠近目标，只要发送 `RemotePairingRequestPayload` 指定任意坐标，就能：

- 触发服务端同步加载/生成任意区块（主线程卡死或巨量区块生成）；
- 收到锚点 128 格内最多 128 个设备的名称、坐标、连接状态（`list()` 本身无权限检查）。

另外 `RemoteScanHandler` / `RemotePairingHandler` 每次请求扫描 289 个区块内所有方块实体，无冷却/限流，可被高频刷包制造 CPU DoS。

**建议：**
- 校验失败时返回空列表/错误，不执行扫描；
- 扫描前显式 `level.isLoaded(anchor)`，只对已加载区块调用 `getBlockEntity`；
- 对扫描/配对列表请求加 per-player 冷却与缓存。

**置信度：高（已核对控制流）。**

### 2. 音频线程直接从 Minecraft 客户端获取 OpenAL 设备，并长期持有旧句柄

**文件：** `src/client/java/com/example/cinema/client/media/audio/playback/CinemaAudioEngine.java:1318`、`src/client/java/com/example/cinema/client/media/audio/playback/MinecraftOpenAl.java:15-29`

`CinemaAudioEngine.run()`（`cinema-audio` 线程）调用 `MinecraftOpenAl.device()`，后者访问 `Minecraft.getInstance()`、`SoundManager`、`SoundEngine` 和 Mixin accessor。这违反“音频线程不读 Minecraft 状态、客户端线程不碰 OpenAL”的架构约定，且设备句柄只在启动时取一次。声音设备重载/切换/关闭后，引擎继续对已失效的 `deviceHandle` 调 OpenAL，可能静音、产生未定义行为或崩溃。

**建议：** 在客户端线程解析并传递设备句柄；监听 SoundEngine 设备重建并重启/重建引擎；音频线程只接触已传入的原生句柄。

**置信度：高。**

### 3. `/cinema_ir` 在任意校验失败后永久卡死

**文件：** `src/client/java/com/example/cinema/client/command/ClientIrCommand.java:64-97`

`RUNNING.compareAndSet(false, true)` 之后，如果“无活跃接收器 / 无 snapshot / 无扬声器 / 无 taps”任一校验 `return 0`，不会把 `RUNNING` 复位（只在 `catch (RuntimeException)` 和 worker 的 `finally` 复位）。之后所有 `/cinema_ir`、`/cinema_ir export` 永远提示 “a measurement is already running”，直到重启游戏。

**建议：** 先完成全部校验再占用锁；或用统一 `start` helper 在 `finally` 中释放，确保所有提前返回都复位。

**置信度：高（已核对）。**

### 4. `Ffmpeg.runCapture()` 超时实际无效，进程挂起/泄漏且输出可无限增长

**文件：** `src/client/java/com/example/cinema/client/media/ffmpeg/Ffmpeg.java:131-150`

代码先阻塞读 `reader.readLine()` 到 EOF，之后才 `process.waitFor(timeoutSeconds, ...)`。如果 `ffprobe`/`ffmpeg` 卡住或管道未关闭，调用线程会永久阻塞，超时永远不会生效；异常路径没有 `destroyForcibly()`，进程泄漏；`StringBuilder` 无上限增长。`probeVideo`、`MediaLibrary` 扫描、`Ffmpeg.version()` 预热全走这里。

**建议：** 启动进程时立即开始计时；用独立线程/有界缓冲排空合并日志；超时、中断或异常时 `destroyForcibly()` 并在 `finally` 回收。

**置信度：高（已核对）。**

### 5. 超过 24 个直接源且 R3 low 启用时越界，late 混音被截断

**文件：** `src/client/java/com/example/cinema/client/media/audio/playback/CinemaAudioEngine.java:270, 381, 2676-2686, 2789-2815`

`lateRirOutput` / `lateBusOutput` 固定为 `MAX_OUTPUT_CHANNELS = 24` 行，但 `MAX_DIRECT_SOURCES = 64`。当已连接物理扬声器 >24 且 R3 low 生效时：

```java
for (int source = 0; source < directSourceCount; source++) {
    lateMatrix[source] = sources[source] == 0
        || source >= mappings.length ? r3Silence
        : lateForMix[source]; // source >= 24 时越界
}
```

`mappings.length == directSourceCount`，所以会直接 `ArrayIndexOutOfBoundsException`，被 `pump()` 的 `catch (Throwable)` 吞掉，导致音频卡死/静音。即使没有 low，`mixLate()` 也只处理前 24 个源，且 LFE 低通条件 `source < MAX_WET_SOURCES` 对更高索引失效。

**建议：** 所有 `lateForMix` 访问按长度保护；明确将 late 路径限制为 24 源或在客户端发布前截断/报错；LFE 滤波状态按 channel/source 独立映射，不要复用 24 上限。

**置信度：高（已核对）。**

### 6. 实时音频线程存在大量堆分配、重建、起线程、加锁与日志 I/O

**文件：** `CinemaAudioEngine.java` 多处、`RirDirectPath.java:129-152`、`LateRirPath.java:48-63, 137-150`

音频 `pump()`（约 5 ms 循环）中确认存在：

- `reclaimProcessed()`（`:3137`）每个 direct source 每次分配新的 `BufferUtils.createIntBuffer`（反射/wet 有 scratch，direct 没有）；
- `publishDebugSources()`（`:1904-1926`）每 200 ms 分配列表/数组；
- `applyChannelLayout()`（`:1786-1798`）每次布局变化分配 `ArrayList`，调用 `RirDirectPath.update()` 在音频线程内分配 `float[][]`、`SpatialRir` 和卷积核；
- `ensureR3Paths()`（`:2760-2782`）在 `queueBlock` 内 new 3 个 `Lr4Crossover` 和 11 个 `float[count][BLOCK_FRAMES]`；
- `applyLateReflectionTaps()`（`:2406-2418`）在音频线程调用 `ensureLateRirPath()`（构造器里直接 `new Thread(...).start()`）、`LateRirPath.request()`（`List.copyOf` + `synchronized` + 首次 `CinemaLog.info`），以及 `LateReflectionBus.setTaps()` 的集合/排序分配；
- `performFlush()`（`:3277, 3309, 3338`）每个 source 分配 `IntBuffer`；
- `FirProcessor.setFilter()` 等路径还会分配 FFT/频谱/尾数组。

这些都会造成 GC 停顿/underrun，尤其转视角/移动触发 20 Hz 布局更新时。

**建议：** 固定 scratch buffer 复用；在客户端线程完成 FIR/RIR 设计、tap 过滤排序和不可变快照，音频线程只交换引用；`LateRirPath` 线程在客户端/引擎初始化阶段创建；避免音频线程日志与 `synchronized`。

**置信度：高。**

### 7. `flush()` 未重置 late RIR / low RIR / 分频器状态，seek/重启会拖入旧尾音

**文件：** `CinemaAudioEngine.java:3268-3385`（对比 `cleanup()` 的 `:3194-3198`）

`performFlush()` 重置了 `firBackend`、`rirDirectPath`、反射 slot、wet source、`lateBus` 和 raw history，但没有重置：

- `lateRirPath`（`MatrixPartitionedConvolver` 历史）；
- `lowFrequencyPath`（`PartitionedConvolver` 历史）；
- `directCrossover`、`lateCrossover`、`lowPathCrossover` 的滤波器状态。

`AvReceiverPlayback.restartAt()` 走 `CinemaPlayer.closeInternal() -> audio.flush()`，因此从大音量/长混响段落 seek 或切换媒体到安静开头时，旧低频 RIR 和矩阵卷积尾音/分频器振铃会残留，重复重启还会累积状态。

**建议：** 为 `LateRirPath` / `LowFrequencyPath` 增加只清历史、保留已烘焙核的 reset；`performFlush()` 同时重置所有 `Lr4Crossover`。

**置信度：高（已核对）。**

### 8. 屏幕连通与归属逻辑：跨平面合并 + 卸载区块投影仪屏幕被抢占

**文件：** `src/main/java/com/example/cinema/block/entity/ScreenBlockEntity.java:114-139`、`src/main/java/com/example/cinema/pairing/CinemaPairing.java:238-252`

- `ScreenBlockEntity.connected()` 遍历 `Direction.values()` 全六方向，且只检查 `FACING` 相同。两块同朝向但位于相邻平行平面的屏幕会被当作同一块屏幕，导致改名、归属、`findOwner/clearOwnerFor`、远端配对列表、`isSameScreen` 全部串组。`CinemaPairing.sameScreen()` 只沿平面垂直轴 + 上下遍历，两处规则不一致。
- `CinemaPairing.linkProjectorScreen()` 中，若屏幕原 owner 所在区块未加载，`stillActive` 保持 false，当前投影仪会直接抢占屏幕；原投影仪仍持久化着 `screenPos`，等区块重新加载后 `ProjectorBlockEntity.tickScreenLink` 会发现归属已变并清掉原链接。

**建议：** `connected()` 只遍历与 `facing` 轴垂直的两个轴 + 竖直方向，与 `sameScreen()` 统一；原 owner 未加载时视为仍占用并拒绝，除非有持久化全局归属可验证其已失效。

**置信度：高（已核对）。**

### 9. 视频 PTS 在默认配置下对 VFR/seek 媒体不准确，`showinfo` 队列还会丢弃时间戳

**文件：** `src/client/java/com/example/cinema/client/media/video/VideoDecoder.java:147-149, 158-164, 209-218`

`ffmpegShowInfo` 默认 `false`，此时 `ptsQueue` 为空，`next()` 永远用 `startSeconds + frameIndex / frameRate`（标称固定帧率）计算 PTS，VFR/起始时间不同的流会产生持续 A/V 漂移。打开 `showinfo` 时，`ptsQueue` 是有界 `LinkedBlockingQueue<>(64)`，`offer` 静默丢弃溢出的 PTS，后续帧会错配或退化到标称时间；`PTS_TIME` 正则也没有限制只匹配帧行。

**建议：** 不依赖 `showinfo` 文本获取时间戳（例如让 FFmpeg 输出带 PTS 的帧数据，或可靠的阻塞式 side channel 并保证不丢值）；解析只匹配 `Parsed_showinfo` 帧行。

**置信度：高（默认路径）。**

### 10. 离线 loopback IR 测量会分配数百 MB～1 GB+ 的 `[channels][totalFrames]` 矩阵

**文件：** `src/client/java/com/example/cinema/client/media/audio/ir/LoopbackIrEngine.java:253-256, 535, 573, 617-643`

`totalFrames` 在最大 30 秒 sweep + 5.46 秒延迟 + tail 下约为 1.94M 帧；24 通道单个 `float[24][totalFrames]` 约 186 MB。`buildMatrixWetSources` / `buildMix` 已经分配 `wet`，`applyLowCrossover` / `highPassWet` 又同时分配 `signals/high/low/lowSignals/lowPass/lowDiscard` 多个同尺寸矩阵，总量可到约 1 GB+，普通客户端堆容易长时间 GC 或 OOM；`uploadFloat` 还会为每个不同 delay 事件上传约 8 MB 的 OpenAL 缓冲。

**建议：** 全部按 `BLOCK_FRAMES` 流式处理并写出结果，避免整段矩阵常驻；限制最大秒数/通道数；事件 delay 校验有限性并合理截断。

**置信度：高。**

### 11. 停止/重启/切换媒体在客户端渲染线程上同步等待多秒

**文件：** `CinemaPlayer.java:739-782`、`StreamingAudioDecoder.java:243-256`、`CinemaAudioEngine.java:494-519`

`CinemaPlayer.closeInternal()` 同步执行 `seekWorker.join(1s)`、`decoder.close()`（视频/音频各自等待进程结束 + 排空 stderr）、`videoThread.join(1s)`、`audioThread.join(1s)`，然后 `audio.reset()/flush()` 又最多等待 1s 的 latch。停止播放、切换媒体、接收器重启、退出世界都会从客户端主线程调用，慢 FFmpeg/OpenAL 下可造成数秒卡顿。

**建议：** 将 decoder teardown / reset 协调移到后台清理线程，客户端线程只发布请求/等待完成信号；所有等待共享一个总体 deadline，不要逐个 1s 叠加。

**置信度：高。**

### 12. 配置加载/迁移/保存不可靠：迁移不落盘、半途异常留下部分状态、非原子写入

**文件：** `src/client/java/com/example/cinema/client/config/CinemaClientConfig.java:551-553, 648-651, 655-878`（重点 `704-708, 826-831`）

- 迁移 `version < 2 -> lateReverb=false`、`version < 8 && !rayTracingEnabled -> true` 只改内存，`load()` 不写回，所以旧配置每次启动都会重复强制迁移，直到用户手动保存；
- 整个 JSON 解析和字段赋值包在一个 `try/catch (Exception)` 中，前半段已赋值后再抛异常，会留下“新值+旧默认值”的混合状态，之后保存会把这个损坏状态写回；
- `Files.writeString(...)` 直接覆盖目标文件，崩溃/断电/磁盘满可导致 `cinema.json` 截断；
- `clamp` 对非有限数返回 `min`，JSON 中 `NaN/Infinity` 会被静默变成极端最小值而非默认值。

**建议：** 使用临时配置对象解析并校验全部字段后再替换单例；迁移后原子写回（临时文件 + `ATOMIC_MOVE` + 备份）；非有限值拒绝并回退默认值。

**置信度：高。**

---

## 中优先级（已确认，建议排期修复）

| 问题 | 位置 | 说明 / 建议 |
| :--- | :--- | :--- |
| 服务端接受非有限 `SEEK` / `duration`，可污染持久播放状态 | `AvReceiverControlHandler.java:54,72`；`AvReceiverBlockEntity.java:192-205, 232-242` | `< 0` 对 `NaN/+Inf` 为 false；`Math.max/min` 对 NaN 得 NaN。需 `Double.isFinite` 校验并限制业务范围。 |
| `/cinema_projector` 无权限要求，且 `clamp` 可持久化 NaN | `ProjectorCommand.java:33-35, 138-169`；`ProjectorBlockEntity.java:426-428` | 任意玩家可调 48 格内投影仪；Brigadier + `Double.parseDouble` 可能接受 `NaN`，`clamp` 未处理非有限值。 |
| 反射池溢出时每个 pump 都重试并分配 `HashSet` | `CinemaAudioEngine.java:1151-1210` | 目标数超过 slot 时 `retry=true` 导致 `appliedReflectionVersion` 永不推进，5 ms 循环持续重复计算。应在客户端截断/标记丢弃。 |
| 播放中新增扬声器/重建布局未对齐到同一设备时钟 | `CinemaAudioEngine.java:1816-1820, 2719, 2983-2989, 3048-3082, 3090-3108` | 新 source 立即 `alSourcePlay`，随后强制 `applyPauseState()` 对全部 source 调 `alSourcePlay`；可能重启/错位并引起时钟跳变。 |
| `flush/reset` 共享 `resetDone` latch 与 `resetStartPts`，快速连续请求会互相覆盖 | `CinemaAudioEngine.java:494-519, 3372-3385, 3423-3427` | 第二次请求覆盖第一次 latch/起点；需按请求队列化或 generation + per-request latch。 |
| float32 上传路径不清理 NaN/Inf，限幅器跳过 NaN | `CinemaAudioEngine.java:2698-2703, 1713-1719, 1057-1060`；`OutputLimiter.java:127-129` | 16-bit 路径做了 finite 检查，float32 没有；`setR3LowGainDb` 也缺 finite 检查；NaN 在限幅器中 `continue` 后按 0 峰值处理。 |
| 音频时钟只读 `sources[0]`，忽略其直达飞行时间延迟 | `CinemaAudioEngine.java:3085-3126, 1800-1809, 2589-2600` | source 0 不保证是最短延迟扬声器，可能造成音画延迟；应按最小延迟或补偿 source 0 的 `directDelayFrames`。 |
| 中途解码失败被当作正常 EOF | `VideoDecoder.java:199-205`；`StreamingAudioDecoder.java:120-130` | 只有首帧/首块且 exit!=0 才报错；中途崩溃/截断被当正常结束，无错误提示。 |
| 媒体库配置损坏一次就会被下一次保存覆盖，ID 不校验，非原子写 | `LibraryRegistry.java:148-183`、`LibraryRegistry` add/save | 解析失败当空库；`save()` 直接覆盖；加载的重复 ID 或 `"default"` 未拒绝。 |
| MediaLibrary 路径/列出问题 | `MediaLibrary.java:61-67, 80-92, 122-149`；`MediaKey.java:39-57` | 词法 `startsWith(root)` 不防 symlink/junction 逃逸；默认库顶层 `lib/` 文件与外部库 key 冲突；`.limit(250)` 在过滤隐藏/非媒体文件前执行；MediaKey 未拒绝 NUL/控制字符/Windows 尾点空格段。 |
| 主线程同步磁盘 I/O / 重计算 | `SpeakerDataConfigScreen.java:99-100,206-209,421-428`；`ClientAcousticsCommand.java:453-466`；`AcousticMaterialConfig.java:59-62` | 打开/编辑 Speaker Data 屏幕时同步读写多个 JSON；`/cinema_acoustics paths` 在主线程跑高阶路径求解；`AcousticMaterialConfig.load` 忽略写默认文件失败仍返回 true。 |
| `FrameBufferPool` 永久缓存最多 12 个 direct buffer | `video/FrameBufferPool.java:17-18, 25-49` | 4K RGBA 单帧约 33 MB，静态池最多保留约 396 MB native 内存直到进程退出；未按总字节数限制或关闭时 trim。 |
| CUDA 错误路径泄漏 / 永久失活 / 状态污染 | `ArdCudaSolver.java:53,62-78,136-152,220-230`；`ArdMultiBoxCudaSolver.java:109-162,177-186,313-314,366-386`；`CudaContext.java:112-156`；`CudaRayTracer.java:414,425,559-595,664-677`；`CudaFirBackend.java:232-357` | 初始化/上传失败不销毁 context、不释放已分配显存；`tried`/`initialized` 在成功前置位导致一次瞬态失败永久禁用 CUDA；`ensureOutput` 在全部 alloc 成功前写缓存容量；`close()` 后方法未检查 closed 仍使用已释放句柄；`CudaRayTracer` 每 slot 多个小数组，高配置内存压力大。 |
| GPU specular host/kernel 阶数不一致 | `CudaSpecularSolver.java:46-47, 307-310`；`docs/examples/cuda_audio/rt_specular.cu:586-587` | host `MIN_ORDER=1` 枚举/计数/占 catalog 上限，kernel 却 `order < 2` 直接丢弃；order-1 序列浪费 1M 上限并污染统计。 |
| ARD PTX 目标为 `sm_120` | `assets/cinema/audio/ard_step.ptx:10` / `ard_chunk.ptx:10` / `ard_multibox.ptx:10` | 老于 Blackwell 的 GPU 上模块加载失败，再叠加上面的 sticky `tried` 会永久不可用；需确认是否支持旧卡或编译多目标。 |
| 新增/修改多扬声器后的同步问题 | 见上 #5/#6 | 大于 24 路直接源的截断、越界与 late 输出 LFE 低通遗漏都需一并处理。 |

---

## 低优先级 / 边角问题（已确认但影响较小）

- `RemotePairingListPayload.java:30-31`、`RemoteScanListPayload.java:23-24`：S2C 解码 `Math.min(readVarInt(), MAX_ENTRIES)` 未检查负数，负 count 会在 `new ArrayList<>(count)` 抛异常；应同时校验 `>= 0`。
- `SpeakerLevelHandler.java:39-49`：只检查了 `receiverPos` 的 `isLoaded`，未检查 `speakerPos`；重复请求已卸载区块的已连接扬声器可强制同步加载 chunk。
- `DeviceNameHandler.java:54-66`：给屏幕改名只验证了投影仪仍持有 `projector.screenPos()`，未验证该屏幕的 `findOwner` 仍是该投影仪；跨区块屏幕也只改名已加载格子。
- `RemotePairingActionPayload` 的 `targetKind` 未与真实目标设备类型核对（实际 `CinemaPairing` 仍按真实类型检查，所以不会绕过兼容性，但错误路径/提示可能不一致）。
- `FloorstandingSpeakerBlock.java:71-85`：ticker 每 tick 检查上方是否可替换，若上层半方块被非玩家机制移除，会自动无限免费重新生成；且未检查世界高度上限。
- `ClientReceiverCommand.java:28, 181-203`：实际扫描半径 4 chunks（约 64 格），错误提示与 `/cinema_help` 写 16 格；命令可作用于 64 格外的接收器。
- `LoopbackIrEngine.java:252-256, 298-324`：offline export 复用 live 5.46 s 上限并静默丢弃更长事件；`IrWavWriter.java:112-129` 32-bit 大小溢出；`IrFft.java:17-26` 对超大输入会死循环。
- `CudaFirDemo.java:93-98`：demo kernel 参数（5 个）与打包 PTX（7 个含 crossfade）不一致，重生成 PTX 会丢 crossfade。
- `CinemaPlayer.seekTo()` 在 EOF 后因 `Thread.isAlive()` 判定返回 false（`CinemaPlayer.java:288-293`）；当前接收器路径未使用 `seekTo`，属潜伏的公共 API bug。
- `CinemaClientConfig` 的 `showInfoOverride()` 用 `System.getProperty != null` 判定，而 UI 显示用 `Boolean.parseBoolean`，`-D...=false` 或非法字符串会显示/语义不一致。
- 配置 GUI 的 debounce 编辑在窗口关闭/强杀时可能未 flush 到磁盘；`CinemaConfigScreen` 只在正常 `onClose()` 保存。
- `RtSolverDump` / `LateRirSnapshotDump` 信任文件中的有符号计数；`FastLateTapBaker` / `ArdMultiBoxCudaSolver` 对秒数转帧数缺溢出检查；`rt_trace.cu` 的 `energy < 1e-5f` 不拦截 NaN；`CudaSpecularSolver` 材质指纹仅用 `name().hashCode()`。
- `CommonAcousticFirProfile.direct(profile, ...)` 调用点在 `SpeakerDataRegistry.find` 返回 null 时需确认统一 guard（低置信 suspicion）。

---

## 建议的修复顺序

1. **服务端安全/稳定性**：`RemotePairingHandler` 未授权扫描与强制区块加载（#1）、`RemoteScanHandler` 限流、`SpeakerLevelHandler` / `DeviceNameHandler` 校验。
2. **播放器可用性**：`ClientIrCommand` RUNNING 锁死（#3）、`Ffmpeg.runCapture` 超时/进程回收（#4）、`performFlush` 重置缺失（#7）、`CinemaAudioEngine` >24 源越界（#5）。
3. **实时音频线程正确性**：音频线程访问 Minecraft/设备（#2）、实时分配/重建/线程创建（#6）、反射池重试、flush/reset latch、float32 NaN 清理、新增 source 时钟对齐。
4. **屏幕与数据一致性**：`ScreenBlockEntity.connected` 跨平面合并 + 未加载 owner 抢占（#8）、配置迁移/原子写（#12）、媒体库原子写/路径校验/`lib/` key 冲突。
5. **媒体同步与离线工具**：视频 PTS（#9）、Loopback IR 内存（#10）、解码失败处理、`FrameBufferPool` 上限、CUDA 资源释放与 PTX 目标。

---

## 审查方法说明

- 只读静态审查，按子系统拆分并交叉核对关键调用链；未修改仓库代码。
- 关键高优先级结论（`RemotePairingHandler`、`ClientIrCommand`、`Ffmpeg.runCapture`、`CinemaAudioEngine` 越界/flush、`ScreenBlockEntity.connected`、`AvReceiverControlHandler`、`CinemaClientConfig`、`LoopbackIrEngine`、CUDA 宿主等）已逐条打开源码核对。
- 未运行 JUnit/Checkstyle/游戏内验收；修复时建议优先为高优先级条目补回归测试。
