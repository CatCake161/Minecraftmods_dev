# 外部代码审查（Gemini）— 2026-11-25


> **已归档（历史）。当前入口：[../README.md](../README.md)。**
> 本文件不再维护“当前状态”，仅用于追溯。
> 来源：用户提供的 `D:\QQ Files\cinema.md`，由 Gemini 生成。
> 状态：**未经项目组逐条核实**。标注为 P0 的条目中，部分已确认（见下方「分类」），
> 部分属于设计取舍或需要在真实世界坐标下复现。阅读时请对照当前代码。

## 分类（项目组初判）

- **已确认的真实缺陷**：
  - `rt_trace.cu` 的 `segmentClear` 使用世界坐标调用 `marchSolid`，未减网格原点；原点为 (0,0,0) 的黄金测试掩盖了它。
  - RT 延迟只算到命中点，漏了「命中点 → 扬声器」最后一段。
  - RT 的 NEE 只在最后一跳执行，`bounces=4` 时 order-3 没有扩散输出。
  - bin 累加没有按 ray 数归一化，射线数会直接改变混响电平。
  - NEE 每 hit 只保留最强通道，丢失其余通道能量。
- **设计取舍（暂不改）**：
  - `LATE_PATH_FAST_ORDER = 3`：为补回 order-3 镜面低频而刻意恢复，当前 RT 只产出 order-4 扩散，尚未重复。
  - 1 block 体素精度、RT 的漫反射-only 模型。
- **待复现/待核实**：`CinemaAudioEngine` 0 扬声器崩溃、`cleanup()` 关闭 CUDA FIR、缓存 OOM、服务端 DoS/性能项。

---

# Cinema 模组全库代码审查与重构修复报告书

- **审查对象：** `CatCake161/Minecraftmods_dev`（`acoustic-simulation` 分支）
- **技术栈：** Minecraft 1.21.1 · Fabric Loader · Java 21 · OpenAL Soft · 外部 FFmpeg/FFprobe · JNA + NVIDIA CUDA PTX
- **审查范围：**
  - 根目录构建与配置（`build.gradle`、`settings.gradle`、`gradle.properties`）
  - **Batch 1：** 客户端入口、5 个客户端指令、配置层、全部 7 个 GUI 界面与播放代理概览
  - **Batch 2：** 房间探测/Flood-Fill、镜像源法（ISM）、ISO 9613-1 空气吸收、最小相位 FIR、DSP/CUDA 后端、VBAP、WetLayout 与扬声器数据模型
  - **Batch 3 + PTX：** `AvReceiverPlayback` 完整管线、`AvReceiverPlaybackManager`、`CinemaPlayer`、`CinemaAudioEngine`、`StreamingAudioDecoder`、`VideoDecoder`、`Ffmpeg`、`CinemaVideoTexture`，以及反汇编后的 `rt_trace.ptx` 与 `fir_conv.ptx`
  - **Batch 4：** `$64 \times 64$` 屏幕渲染器、投影仪光学、扬声器渲染器、Mixin、全部服务端方块/方块实体、配对系统与 C2S/S2C 网络协议

---

## 一、执行摘要与整体质量评估

从整体架构与工程深度来看，本项目在声学与物理建模层面的数学底子非常扎实——ISO 9613-1:1993 空气吸收解析式、多阶镜面/散射能量守恒拆分（$R_{\text{spec}}^2 + R_{\text{scat}}^2 = \prod (1 - \alpha_i)$）、Fitzroy $RT_{60}$ 线性尺度缩放、房间常数 $R$ 与临界距离 $r_c = \sqrt{R / (16\pi)}$ 推导、最小相位倒谱 FIR 设计以及 33 个 JUnit 单元测试类，都远超一般 Minecraft 模组的工程水准。

但高频快速迭代也积累了严重的**稳定性风险、物理实现错位、联机安全漏洞、性能炸弹与上帝类膨胀**。核心问题集中在四类：

1. **CUDA 光追与音频引擎存在实锤致命 Bug：** `rt_trace.ptx` 阴影射线漏减网格原点导致真实世界全图穿墙、NEE 仅在最后一跳运行、缺少 $1/\sqrt{\text{rays}}$ 蒙特卡洛归一化；`CinemaAudioEngine` 在 0 扬声器启动时必杀音频线程、Reset 时永久关闭 CUDA FIR 后端；`CudaRayTracer` 缺少 `reachabilityFence` 存在 JVM Native 崩溃（UAF/SIGSEGV）风险。
2. **多人联机安全与 DoS 风险突出：** 鉴权失败分支照常执行 289 区块全扫；`NaN`/`Infinity` 可远程永久投毒 AV Receiver；修改 `$64 \times 64$` 屏幕名触发单 Tick 4,096 个网络同步包洪泛。
3. **内存泄漏与渲染/TPS 性能崩塌：** 材质 PEQ 缓存以连续浮点为键且无上限（长时间游玩必 OOM）；空闲接收器每 0.5 秒建删一次 GL 纹理；`$64 \times 64$` 屏幕每帧触发 4,096 次 GL 重绑；服务端每秒对 4,096 格屏幕执行全量 BFS。
4. **架构与样板冗余严重：** `AvReceiverPlayback` 膨胀至 75+ 可变字段的上帝类；7 个 GUI 界面存在 400+ 行复制粘贴；多处注释、UI 文案与实际代码实现互相矛盾。

### 综合质量评估矩阵

| 评估维度 | 当前评级 | 核心评语 |
| :--- | :---: | :--- |
| **物理与声学理论建模** | 4 / 5 | 声学公式、能量守恒拆分、最小相位倒谱 FIR、3D VBAP 理论功底扎实，单元测试体系较完整。 |
| **CUDA / 底层并发实现** | 2 / 5 | `rt_trace.ptx` 真实世界全图穿墙与 NEE 漏阶；JNA 堆外内存缺 `reachabilityFence`；音频引擎重置永关 CUDA FIR；多处跨线程撕裂与竞态。 |
| **性能与内存稳定性** | 2 / 5 | 材质 Filter 无上限泄漏；`$64 \times 64$` 屏幕每帧 4,096 次 GL 状态切换；服务端每秒 4,096 格 BFS；空闲接收器高频建删 GL 纹理；上千次废弃 `Vbap.pan` 凸包重建。 |
| **多人联机与网络安全** | 2 / 5 | 鉴权失败仍执行 289 区块扫描；`NaN` 远程投毒接收器；无频控 DoS；未加载区块同步读盘；`/cinema_projector` 无权限限制。 |
| **架构解耦与代码整洁度** | 2 / 5 | `AvReceiverPlayback` 巨型上帝类；7 个 Screen 高度重复；配置层手写 9 处样板；存在多处死代码、遗留 Spike 与文档/实现冲突。 |

---

## 二、全库 P0 级必改致命缺陷总表（共 16 项）

> 上线或开启多人联机测试前，以下 16 项 P0 级问题必须优先清零。

| 序号 | 编号 | 所属模块 | 致命缺陷摘要 |
| :---: | :---: | :--- | :--- |
| 1 | **B3-01a** | `rt_trace.ptx` | 阴影射线 `segmentClear` 漏减网格原点 $(o_x, o_y, o_z)$，真实世界坐标下**全图穿墙**。 |
| 2 | **B3-01b** | `rt_trace.ptx` | NEE 仅在 `bounce == bounces - 1` 执行，**第 $3 \dots \text{bounces}-1$ 阶混响全部丢弃**。 |
| 3 | **B3-02** | `rt_trace.ptx` + `AvReceiverPlayback` | RT 延迟漏算命中点到扬声器距离、到达方向存错为第 $N$ 跳、缺 $1/\sqrt{\text{rays}}$ 归一化、方块/米单位混算。 |
| 4 | **B2-02** | `CudaRayTracer.java` | `cuLaunchKernel` 缺 `reachabilityFence` 存在 **JVM Native 崩溃（UAF/SIGSEGV）风险**；6 声道 NEE 仅保留 1 声道丢失 $5/6$ 能量。 |
| 5 | **B3-04a** | `CinemaAudioEngine.java` | 0 物理扬声器时 `startAll()` 对 `sources[0] = 0` 调 OpenAL 抛异常**直接终止音频线程**。 |
| 6 | **B3-04b** | `CinemaAudioEngine.java` | `performReset()` / `performFlush()` 调 `cleanup()` 永久关闭 `CudaFirBackend`，重播即崩。 |
| 7 | **B3-05** | `CinemaAudioEngine.java` | 7 个 `volatile` 布局数组非原子发布导致并发撕裂；`currentDevice()` 在 Thread-Local 模式下取错设备。 |
| 8 | **B2-03** | `LateReflectionBus.java` | 先写整块再读历史导致近上限延迟 tap **读到当前块未来样本爆音**；死 tap 归零后不跳过继续空转 3 级 Biquad。 |
| 9 | **B2-01** | `MaterialReflectionFilter/Curve` | `ScatterAccumulator` 每 750 ms 向无上限 `ConcurrentHashMap` 塞入连续浮点键，**长时间游玩必 OOM**。 |
| 10 | **B2-04** | `ImageSourcePathSolver.java` | 中间层误用听者半空间剪枝砍掉非凸房间合法反射；高阶遮挡射线漏做 `PATH_INSET` 引发墙面自遮挡。 |
| 11 | **B3-03** | `AvReceiverPlayback.java` | `LATE_PATH_FAST_ORDER = 3` 与设计违背，既白耗 $\approx 1\text{ s}$ 又与 RT 3 阶重复叠加。 |
| 12 | **B3-06** | `Ffmpeg.java` / `MediaLibrary.java` | `runCapture()` 先读流到 EOF 再 `waitFor` 导致**超时失效/永久死锁**；单文件探针串行起 3 次 `ffprobe`。 |
| 13 | **F-02** | `AvReceiverConfigScreen.java` | 切目录/刷新使用裸 `new Thread` 且循环不检 `scanGeneration`，狂起数十上百个 `ffprobe.exe` 进程风暴。 |
| 14 | **B4-01 / B4-02** | `src/main/.../network/` | `RemotePairingHandler` 鉴权失败仍执行 289 区块全扫；`NaN` 远程投毒破坏接收器；`$64 \times 64$` 改名发 4,096 包洪泛；无频控 DoS。 |
| 15 | **B4-03 / B4-04** | 屏幕渲染与服务端 Tick | `$64 \times 64$` 屏幕每帧 4,096 次 GL 重绑 + 百万级 GC；投影仪每秒服务端 4,096 格全屏 BFS 拖垮 TPS；3D 屏幕跨平面误合并。 |
| 16 | **F-01** | `AvReceiverPlayback.java` | 75+ 字段上帝类串联全部音视频/声学/光追状态，维护与状态同步已逼近失控边界。 |

---

## 三、分模块深度审查与修复方案

### 3.1 Batch 1：构建配置、客户端入口、命令、配置与 GUI（`F-01` ~ `F-10`）

#### 问题清单

| 编号 | 级别 | 位置 | 问题类型 | 核心影响 |
| :--- | :---: | :--- | :--- | :--- |
| **F-01** | **P0** | `AvReceiverPlayback.java` | 上帝类 / 状态耦合 | 单个类堆砌 75+ 可变字段、10+ 子系统，生命周期极易状态错乱 |
| **F-02** | **P0** | `AvReceiverConfigScreen.java` 等 5 处 | 并发与进程风暴 | 裸 `new Thread` 无线程池与中途取消，切目录时后台狂起 30 个 `ffprobe` 进程 |
| **F-03** | **P1** | `CinemaClient.java` | 单人/联机行为分叉 | 客户端初始化注册全局 `UseBlockCallback`/`UseItemCallback`，单人集成服务端线程误入客户端代码，且 `SpeakerBlock` 返回值不对称 |
| **F-04** | **P1** | `CinemaClientConfig.java` / `AcousticMaterialConfig.java` | 线程安全与反序列化脆弱性 | 30+ 配置字段无 `volatile` 却跨线程读写；单字段类型错误导致整个 JSON 配置解析中断并回退默认值 |
| **F-05** | **P1** | `ClientAcousticsCommand.java` | 逻辑不一致 + 主线程卡顿 | `/cinema_acoustics` 忽略 `scatteringEnabled` 开关；复制声学功率公式；主线程同步跑高阶声学求解 |
| **F-06** | **P1** | `AvReceiverPlayback.java` | 死代码 + 暂停/恢复状态 Bug | `close()` 末尾存在永远不执行的死代码；暂停期仍更新通道布局，恢复播放可能误判为 Seek |
| **F-07** | **P2** | `AvReceiverConfigScreen` / `RemoteDeviceScreen` | 每帧性能与扫描冗余 | `render` 每帧重复过滤/分配集合；`Speakers` 页每秒暴力扫描 $17 \times 17 = 289$ 区块仅为了数一遍扬声器 |
| **F-08** | **P2** | `CinemaClient` / `SpeakerDataConfigScreen` / `AvReceiverConfigScreen` | 生命周期与内存泄漏 | 断线未重置 Spike 计数器；静态 `rememberedMedia` 永不清理；扬声器拆除时配置界面未自动关闭 |
| **F-09** | **P2** | `ClientProjectorCommand` / `ClientReceiverCommand` | 距离校验与提示矛盾 | 扫描 $9 \times 9$ 区块但未做欧氏距离截断，与“64 格 / 16 格内”提示和帮助文档矛盾 |
| **F-10** | **P3** | 全项目 GUI / Config / Enum / Gradle | 架构冗余与规范问题 | 7 个 Screen 大量复制粘贴；`ordinal() - 1` 强耦合枚举顺序；版本号非标准 SemVer；文档注释与实现冲突 |

#### 详细根因与修复建议

- **F-01【P0】拆分 `AvReceiverPlayback` 上帝类：**
  - **根因：** 将视频纹理、解码器时钟与 Seek 状态机、直达声路由、一/二阶镜像反射、增量高阶路径求解、散射预算、CUDA 光追体素与多 Pass 累积、WetLayout 与调试点采集全部揉入单类，每次 `close()`/`restartAt()` 手工归零几十个字段极易遗漏。
  - **修复：** 拆分为 4 个独立协作组件，由 `AvReceiverPlayback` 作为轻量 Facade 协调：
    1. `PlaybackClockController`（时钟对齐、漂移检测、Seek 冷却/防抖、重启状态机）
    2. `DirectAudioRouter`（扬声器路由、直达增益/遮挡/FIR 缓存、通道锚点）
    3. `AcousticReflectionCoordinator`（一/二阶镜像源、增量高阶求解会话、散射汇总、`WetLayout`）
    4. `CudaRtPipeline`（`CudaRayTracer`、`AcousticVoxelGrid`、`RtBuild`、`RtLateFieldBins`）

- **F-02【P0】消除后台 `ffprobe` 进程风暴：**
  - **定位：** `AvReceiverConfigScreen.loadFolder()`、`playSelected()`、`ensureReceiverProbe()`、`ClientReceiverCommand.play()`、`CinemaConfigScreen.checkFfmpeg()`。
  - **根因：** 切目录/刷新直接 `new Thread(...).start()`，且在循环中串行拉起最多 30 次 `ffprobe.exe` 时从未检查 `scanGeneration` 是否已过期。
  - **修复：** 建立共享有界守护线程池 `CinemaExecutors.IO_POOL`（2–4 线程），并在循环顶部实时检查取消代数：
  ```java
  // 使用 AtomicInteger scanGeneration，每次新扫描自增
  int generation = scanGeneration.incrementAndGet();
  CinemaExecutors.IO_POOL.execute(() -> {
      List<EntryView> loaded = new ArrayList<>();
      for (MediaLibrary.Entry entry : listed) {
          if (scanGeneration.get() != generation) {
              return; // 立即中止，不再继续拉起 ffprobe 子进程
          }
          // ... probe logic ...
      }
      // ...
  });
  ```

- **F-03【P1】隔离客户端与集成服务端事件回调：**
  - **根因：** `UseBlockCallback.EVENT` 为全局静态事件，单人游戏服务端线程也会进入 `CinemaClient` 回调并读取客户端配置；且 `PROJECTOR_BLOCK`/`AV_RECEIVER_BLOCK` 与 `SpeakerBlock` 服务端分支返回值不对称，导致单人/多人表现分叉。
  - **修复：** 在客户端回调入口第一时间加 `if (!world.isClientSide) return InteractionResult.PASS;`；如需统一拦截服务端默认交互，应移至公共侧（`src/main`）各 `Block.useWithoutItem()`。

- **F-04【P1】配置跨线程可见性与按字段容错 JSON 解析：**
  - **修复：**
    1. 将 `CinemaClientConfig` 改为不可变 `record Snapshot(...)` 并以 `volatile Snapshot current` 原子发布（或所有字段加 `volatile`），并联动钳位 `latePathMinStableMillis <= latePathMaxStableMillis`。
    2. 封装按字段容错读取方法，校验 `isJsonPrimitive()` 且 `isNumber()` 且 `Double.isFinite(v)`，避免单字段类型错误摧毁整份配置或整张材质表：
    ```java
    private static double readDouble(JsonObject json, String key, double fallback) {
        JsonElement el = json.get(key);
        if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
            double v = el.getAsDouble();
            if (Double.isFinite(v)) {
                return v;
            }
        }
        return fallback;
    }
    ```

- **F-05【P1】修复 `ClientAcousticsCommand` 逻辑分叉与主线程卡顿：**
  - `dump()` 中将传入 `ImageSourceSolver.solve()` 的散射标志由 `config.lateReverb()` 修正为 `config.lateReverb() && config.scatteringEnabled()`。
  - 将 `lateSettings()` 中复制的功率/临界距离计算抽为公共服务 `LateReflectionCalibration`，与 `AvReceiverPlayback` 共用同一份实现。
  - 将 `dumpPaths` 的重计算（4–5 阶求解）基于快照移至后台线程，完成后用 `client.execute(...)` 输出。

- **F-06【P1】`AvReceiverPlayback` 死代码与暂停状态修复：**
  - 删除 `close()` 末尾在 `audio = null` 后永远不执行的 `if (audio != null) { engineTaps(List.of()); }`。
  - 在 `Minecraft.getInstance().isPaused()` 时跳过 `updateChannelLayout`，在 `PAUSED` 分支同步更新 `lastExpectedSeconds = expectedPosition(level, receiver)` 防止恢复播放第一帧误触发 Seek 重载。

- **F-07 ~ F-10【P2 / P3】优化与清理：**
  - **GUI 零分配渲染：** 缓存 `AvReceiverConfigScreen.filteredEntries()` 与 `RemoteDeviceScreen` 按 `Kind` 分组的 `EnumMap`；`Speakers` 页不再每秒扫 289 区块，改为切页/手动刷新或每 100–200 Tick 扫描一次。
  - **生命周期清理：** 断线时清空 `AvReceiverConfigScreen.rememberedMedia` 并重置 `CinemaClient` Spike 计数器；`SpeakerDataConfigScreen.tick()` 补充 `speaker.isRemoved()` 关闭判断；`AvReceiverPlayback.sourceFilterCache` 按当前活跃扬声器 `retainAll`。
  - **统一空间检索：** 抽离 `ClientBlockEntitySearch.findNearest(level, origin, maxBlocks, type)` 同时执行区块半径与精确欧氏距离截断，统一指令与帮助文档口径。
  - **工程规范：** 在 `SpeakerRole` 提供显式 `channelIndex()` 摆脱 `ordinal() - 1`；抽取 `CinemaPanelScreen` 基类砍掉 7 个 GUI 的 400+ 行重复代码；抽离 `CinemaSpikeHarness`；删除未使用的 `ProjectorSlider.refreshMessage()`；同步 `rayTraceAccumulation` UI/注释文案；将 `ClientHelpCommand` 接入 `lang/*.json`；规范 `gradle.properties` 版本号为标准 SemVer（如 `0.0.1-alpha.1`）并确认 `spike/` 不参与打包。

---

### 3.2 Batch 2：声学几何、房间探测、FIR、DSP/CUDA 与混响（`B2-01` ~ `B2-10`）

#### 问题清单

| 编号 | 级别 | 位置 | 问题类型 | 核心后果 |
| :--- | :---: | :--- | :--- | :--- |
| **B2-01** | **P0** | `MaterialReflectionFilter` / `MaterialReflectionCurve` / `ScatterAccumulator` | 无界缓存内存泄漏 | 每 750 ms 向无上限 `ConcurrentHashMap` 塞入连续浮点键，长时间游玩必 OOM；重载材质漏清 FIR 缓存 |
| **B2-02** | **P0** | `CudaRayTracer.java` | Native UAF 崩溃 + 物理失真 | `cuLaunchKernel` 缺 `reachabilityFence` 有 JVM SIGSEGV 风险；每 Pass 分配数 MB 堆外内存；6 声道 NEE 丢弃 5 声道 |
| **B2-03** | **P0** | `LateReflectionBus.java` | 环形缓冲因果越界 | 先写满整块再读延迟，近上限 tap 读到当前块未来样本爆音；死 tap 归零后不跳过继续空转 3 级 Biquad |
| **B2-04** | **P0** | `ImageSourcePathSolver.java` | 几何剪枝错误 + 自遮挡 | 中间层误用 `signedDistance(listener) <= EPSILON` 剪掉非凸房间合法路径；遮挡射线未做 `PATH_INSET` 内缩导致墙面自遮挡 |
| **B2-05** | **P1** | `WetLayout.java` | 逻辑/坐标 Bug $\times 4$ | 新建 `GhostTrack` 漏设 `energy` 恒为 0；原点 $(0,0,0)$ 扬声器被误判无效；`MAX_ORDER=4` 与配置 `8` 冲突；`toLocal` 忽略 `up` |
| **B2-06** | **P1** | `CudaContext` / `CudaFirBackend` | 并发竞态 + PCIe 浪费 + 爆音 | `CudaContext` 缺 `volatile` 且 `ensureRtInitialized` 未持 `GPU_LOCK`；每块重传全量 FIR 系数并 `malloc` 8 次；切滤器未排队直接覆写 |
| **B2-07** | **P1** | `RoomDetector` / `MirrorPlaneDiscovery` / `AcousticVoxelGrid` | 坐标错位 + 潜在异常 | `RoomDetector` 稳定化后墙面坐标未同步；空 `VoxelShape` 调 `.bounds()` 抛异常；`AcousticVoxelGrid` 空指针隐患 |
| **B2-08** | **P1** | `SpeakerDataProfile.java` | 数据错位 Bug | `parseFrequencies()` 单独排序频率数组却未同步重排 SPL 数组，乱序 JSON 会静默毁掉整条频响曲线 |
| **B2-09** | **P2** | `AcousticScene` / `RoomFloodFill` / `RtLateFieldBins` / `Vbap` / `SpeakerDataProfile` / `AcousticMaterials` | 热路径算法复杂度与 GC 风暴 | 转头即重算全房间；FloodFill 每次丢 768 KB 垃圾；`RtLateFieldBins` 全扫 196K bin；`Vbap.horizontal` 每 tap 重排序；材质分类无缓存 |
| **B2-10** | **P3** | `SpeakerDataAssignments` / `CommonAcousticFirProfile` / 各 Solver | 跨存档污染 + 键分裂 + 冗余 | 全局按坐标存扬声器导致跨存档覆盖；$-0.0$ 导致 FIR 缓存键分裂；13 个重载方法爆炸；命名误导 |

#### 详细根因与修复建议

- **B2-01【P0】材质滤波器无上限 OOM 泄漏与热重载遗漏：**
  - **根因：** `ScatterAccumulator.build()` 用连续能量加权平均生成 `AcousticMaterial`，直接作为 `ConcurrentHashMap` Key 写入无上限的 `MaterialReflectionFilter.CACHE` / `MaterialReflectionCurve.CACHE`；且 `/cinema_acoustics reloadmaterials` 漏清 `CommonAcousticFirService` 与 `MaterialReflectionCurve`。
  - **修复：** 对缓存键中的 `low`/`mid`/`high` 按 `0.01`（或 `0.005`）量化并规范化 `-0.0 + 0.0`；增加上限（如 `4096`）与淘汰策略；提供统一 `AcousticMaterialCaches.clearAll()`。

- **B2-02【P0】`CudaRayTracer` Native UAF 崩溃、堆外内存抖动与 5/6 声道丢失：**
  - **根因：**
    1. `trace()` 构造 `Memory[] args` 传指针表给 `cuLaunchKernel` 后无 `Reference.reachabilityFence(args)`，GC 提前回收 `args[i]` 会直接触发 `SIGSEGV`。
    2. 对内核回传的 `channels[i * 6 + 0..5]` 做 Winner-Takes-All 只保留 `bestChannel`，丢弃其余 5 个声道 80%+ 混响能量并导致中轴面左右跳变。
    3. 每次 `trace()` 重新 `new Memory(...)` 30+ 次，高射线配置下单 Pass 分配 $\approx 21\text{ MB}$ 堆外内存。
  - **修复：** 持久化复用参数与输出 `Memory` 缓冲并在 `cuLaunchKernel` 外层加 `finally { Reference.reachabilityFence(args); }`；改变 `trace()` 接口直接向 `RtLateFieldBins` 写入全部 6 个满足 `gain > 1.0e-9f` 的声道贡献，同时省去数万个 `new Hit(...)` 对象分配。

- **B2-03【P0】`LateReflectionBus` 环形缓冲因果越界与死 Tap 空转：**
  - **根因：** `process()` 先将当前块 `0..frames-1` 写入环形缓冲，再读取 `(start + i - delayInteger) & historyMask`。当 `delayInteger > historyFrames - frames - 1` 时会回绕读入当前块的未来样本。此外，已淡出至 `fade == 0.0f` 且 `fadeTarget == 0.0f` 的死 tap 仍每样本跑插值与 3 级 Biquad。
  - **修复：**
    1. 在 `setTaps()` 中预留最大块长安全余量 `safeHistory = (historyFrames - maxBlockFrames - 2) / (double) sampleRate`，并在 `process()` 中钳位 `delayInteger <= historyFrames - frames - 2`。
    2. 在 tap 循环顶部快速跳过死 tap：`if (fade <= 0.0f && fadeTarget <= 0.0f) continue;`。
    3. 将默认无 Biquad 路径拆为紧凑热循环；在非音频线程构建不可变快照，减少音频线程 GC 与延迟跳变拉链声。

- **B2-04【P0】`ImageSourcePathSolver` 非凸空间错误剪枝与自遮挡：**
  - **根因：** 在 DFS 中间层错误检查 `plane.signedDistance(listener) <= EPSILON`，直接剪掉了 L 型房间、拐角、立柱后合法的多阶反射子树；且 `buildTap()` 调用 `world.occlusion(previous, point)` 未像一阶求解器那样做 `PATH_INSET = 0.05` 内缩，导致反射点与墙面自身碰撞产生自遮挡。
  - **修复：** 移除中间层的听者同侧剪枝（仅在最后一跳 `buildTap` / `intersection` 中检验）；抽取公共 `legOcclusion()` 复用 `PATH_INSET` 内缩；用 `Session` 统一 `solveWithStats()` 消除两套平行 DFS 代码。

- **B2-05【P1】`WetLayout` 4 处逻辑缺陷：**
  - `Builder.updateTracks()` 新建 `GhostTrack` 后补上 `added.energy = cluster.energy();`。
  - `Builder.validPosition()` 改为检查三坐标均为 `Float.isFinite(...)`，不再把世界原点 $(0, 0, 0)$ 扬声器误判非法。
  - 统一 `MAX_ORDER`（与 `CinemaClientConfig.MAX_RAY_TRACE_BOUNCES = 8` 对齐，或将更高阶归并至最高阶桶）。
  - `Frame.toLocal()` / `toLocalDirection()` 的 Y 分量改为与 `up` 向量做点积，恢复正交基可逆性。

- **B2-06【P1】`CudaContext` 并发竞态与 `CudaFirBackend` 带宽/切换优化：**
  - `CudaContext` 的 `available`、`rtAvailable`、`driver`、`function`、`rtFunction` 补 `volatile`；`ensureRtInitialized()` 获取 `GPU_LOCK` 后再操作上下文。
  - `CudaFirBackend` 构造期一次性分配 `kernelParams` 的 `Memory`；按 `tapsDirty[stream]` 增量上传滤波器系数（避免每音频块重传 2.6 MB）；用 `System.arraycopy` 在 Java 堆维护 `history`；切滤器时仿照 `FirProcessor` 增加 `pendingFilter` 排队防止爆音。

- **B2-07 & B2-08【P1】几何边界与频响数据对齐：**
  - `RoomDetector.detect()` 传稳定化后的 `maxX, minX, maxY, minY, maxZ, minZ` 构造 6 个 `AcousticSurface`。
  - `MirrorPlaneDiscovery.skipDistance()` 开头判空 `if (shape.isEmpty()) return SKIP_OBSTACLE_EPSILON;` 防止对空 `VoxelShape` 调 `.bounds()` 抛 `UnsupportedOperationException`。
  - `AcousticVoxelGrid.from()` 开头将 `null` 材质归一化为 `AcousticMaterials.defaultMaterial()` 消除 NPE 隐患。
  - `SpeakerDataProfile.parseFrequencies()` 严格校验频率升序（或按同一索引置换同步重排 `onAxis` 与所有 `Row.spl`），杜绝频点与 SPL 静默错位。

- **B2-09 & B2-10【P2 / P3】高收益热路径优化与清理：**
  - **`AcousticScene.tick`：** 转头仅更新 `listener.look()`，不触发全房间重探测。
  - **`RoomFloodFill.scan`：** 按实际包围盒体积动态分配队列与 `LongOpenHashSet`，避免小房间每次丢 768 KB 垃圾。
  - **`RtLateFieldBins`：** 增加稀疏脏索引表 `int[] touchedBins` + `touchedCount`，`reset()` 与 `taps()` 复杂度由 $O(196\text{K})$ 降至 $O(K_{\text{active}})$（提速 $50\times \sim 100\times$）。
  - **`Vbap`：** `buildHull()` 加 `if (Math.abs(plane) < HULL_EPSILON) continue;` 过滤共面退化三角形；构造 `Panner` 时预构建排序好的水平环。
  - **`SpeakerDataProfile`：** 预计算 `logFrequencies` 并改用 `Arrays.binarySearch`；`directivityPowerIntegral()` 利用可分离性将 $72 \times 36 = 2592$ 次查表降为 $72 + 36 = 108$ 次。
  - **`AcousticMaterials`：** 抽取统一缓存的 `BlockState -> MaterialCategory` 映射，消除 `forState()` 无缓存高频调用及与 `occlusionForState()` 的分支顺序不一致。
  - **杂项：** `SpeakerDataAssignments` 键中纳入世界/服务器标识防止跨存档覆盖；`CommonAcousticFirProfile.quantize()` 返回值加 `+ 0.0` 消除 `-0.0` 键分裂；`CommonAcousticFirDesigner` 仅在 debug/抽样时跑第 4 次验证 FFT；`CudaRayTracer.close()` 先检查设备指针再决定是否调 `available()`；将 `AcousticRoom.rt60*Meters()` 改名为 `rt60*Seconds()`；收拢 `ImageSourceSolver` / `ImageSourcePathSolver` 重载爆炸。

---

### 3.3 Batch 3 + PTX：媒体播放、OpenAL 音频引擎、FFmpeg 与 CUDA 内核（`B3-01` ~ `B3-11`）

#### 问题清单

| 编号 | 级别 | 位置 | 问题类型 | 核心后果 |
| :--- | :---: | :--- | :--- | :--- |
| **B3-01** | **P0** | `rt_trace.ptx` | 坐标系错位 + NEE 漏算 | 阴影射线 `segmentClear` 漏减网格原点 $(o_x,o_y,o_z)$ 导致真实世界**全图穿墙**；NEE 仅在最后一跳运行，第 $3 \dots \text{bounces}-1$ 阶全丢 |
| **B3-02** | **P0** | `rt_trace.ptx` / `AvReceiverPlayback` | 物理公式错误 $\times 4$ | 延迟漏算命中点到扬声器距离；到达方向存错为第 $N$ 跳而非第 1 跳；缺 $1/\sqrt{\text{rays}}$ 归一化导致调射线数等于调音量；`rtDirectPaths` 把方块当米算 |
| **B3-03** | **P0** | `AvReceiverPlayback.java` | 常量与逻辑自相矛盾 | `LATE_PATH_FAST_ORDER = 3` 与注释矛盾，既多花 $\approx 1\text{ s}$ 算 3 阶精确镜像，又和 RT 3 阶重复叠加 |
| **B3-04** | **P0** | `CinemaAudioEngine.java` | 必现崩溃 $\times 2$ | 0 扬声器播放时 `startAll()` 对 `sources[0]=0` 调 OpenAL 抛异常直接杀死音频线程；`performReset()`/`performFlush()` 调 `cleanup()` 永关 `CudaFirBackend` 后重播必崩 |
| **B3-05** | **P0** | `CinemaAudioEngine.java` | 跨线程撕裂读 + 设备句柄错误 | 多数组布局非原子发布存在并发撕裂；`currentDevice()` 在 Thread-Local 上下文下取错设备 |
| **B3-06** | **P0** | `Ffmpeg.java` / `MediaLibrary.java` | 死锁风险 + 进程风暴 | `runCapture()` 先读流到 EOF 再 `waitFor`，超时形同虚设；`MediaLibrary.probe()` 每文件起 3 次 `ffprobe` 进程 |
| **B3-07** | **P1** | `AvReceiverPlaybackManager.java` | 高频 GL 纹理泄漏/抖动 | 每 10 Tick 为每个已停止的接收器新建代理、注册并立即销毁一次 OpenGL 纹理 |
| **B3-08** | **P1** | `AvReceiverPlayback.java` | 渲染线程 $O(T \cdot N^3)$ 卡顿 + 网格裁墙 | 上千 tap 先做一遍无用 `Vbap.pan`（每 tap 重建凸包），随后被 `engineTaps` 全部覆盖丢弃；`buildRtGrid` 不含房间边界，大影厅直接截断墙壁 |
| **B3-09** | **P1** | `VideoDecoder` / `StreamingAudioDecoder` | VFR 音画漂移 + 僵尸进程 | 默认关 `showinfo` + `-fps_mode passthrough` 导致 VFR 音画严重漂移；`StreamingAudioDecoder.process` 非 `volatile` 存在关不掉 `ffmpeg.exe` 竞态 |
| **B3-10** | **P1** | `rt_trace.ptx` / `fir_conv.ptx` | GPU 兼容性悬崖 + 信息泄露 | 编译目标 `.version 8.7` / `.target sm_75` 强依赖 CUDA 12.8 (R570+) 与 RTX 20 系+；PTX 内嵌开发者本地路径；`.cu` 源码缺失 |
| **B3-11** | **P2** | `LibraryRegistry` / `MediaLibrary` / `CinemaAudioEngine` / `FrameBufferPool` | 热路径 IO、截断与内存抖动 | 渲染每帧调 `Files.createDirectories`；`list()` 先 `.limit(250)` 再过滤挤掉真实视频；直达源回收每帧分配堆外 `IntBuffer`；`OutputLimiter` 线性叠加 24 湿源过度压限 |

#### 详细根因与修复建议

- **B3-01【P0】`rt_trace.ptx` 反汇编确认的两处致命内核缺陷：**
  1. **阴影射线全图穿墙：** 主光线步进前（`$L__BB0_32`）减去了 $(o_x, o_y, o_z)$ 进入网格局部坐标，命中后（`$L__BB0_80`）加回原点得到世界坐标 `worldHit`；但 `segmentClear -> marchSolid`（`$L__BB0_84`）直接拿世界坐标取 `floor` 与 `[0, sx/sy/sz)` 比较，越界即判“无遮挡”。合成单测房间原点在 $(0, 0, 0)$ 掩盖了此 Bug，进真实世界后几乎 100% 穿墙。
  2. **NEE 仅最后一跳运行：** `$L__BB0_80` 中判断 `bounce != bounces - 1` 直接跳过整个扬声器连接循环，导致 `bounces = 4` 时 3 阶全丢、`bounces = 8` 时 3–7 阶全丢。
  - **修复：** 在 `rt_trace.cu` 的 `segmentClear` 入口先减去 $(o_x, o_y, o_z)$ 转回网格局部空间；将 NEE 条件改为 `if (bounce + 1 >= RT_MIN_ORDER)`（覆盖全部 $3 \dots \text{bounces}$ 阶）。

- **B3-02【P0】光追物理公式与单位 4 处错位：**
  1. **延迟漏算最后一段：** `dDelay` 只记了听者到第 $N$ 跳的距离，漏加第 $N$ 跳到扬声器的距离，导致 tap 偏早 15–50 ms 甚至因负延迟被丢弃。
  2. **到达方向存错：** `dDir` 存了 `normalize(hit_N - listener)` 而非第 1 跳（初始射线）方向，声音到达方向与扬声器指向性反推均错误。
  3. **缺蒙特卡洛归一化：** 未按 $1/\sqrt{\text{rays}}$（能量按 $1/\text{rays}$）归一化，射线数从 512 调到 16,384 会导致混响音量暴涨 $+15\text{ dB}$。
  4. **方块/米混算：** `rtDirectPaths()` 漏调 `AcousticScale.blocksToMeters(...)`；`runRtPhase()` 把 `pathMeters`（米）直接加到 `listener`（方块坐标）上。
  - **修复：** 内核记录初始射线方向作为 `dDir`，NEE 按声道输出完整延迟并乘以 $\sqrt{4\pi / \text{rays}}$；Java 端统一通过 `AcousticScale` 做米/方块转换。

- **B3-03【P0】`LATE_PATH_FAST_ORDER` 常量修正：**
  - 将 `AvReceiverPlayback.LATE_PATH_FAST_ORDER` 从 `3` 改为 `2`（仅在 CUDA 光追禁用或不可用时再回退至 3 阶精确镜像）。

- **B3-04 & B3-05【P0】`CinemaAudioEngine` 必现崩溃与并发安全修复：**
  - `startAll()` 日志前判 `directSourceCount > 0 && sources[0] != 0`，防止 0 扬声器触发 `AL_INVALID_NAME` 杀掉音频线程。
  - 将 `firBackend.close()` 从 `cleanup()` 移至 `run()` 的 `finally` 块，`cleanup()` 仅调用 `firBackend.resetAll()`，避免 Reset/Flush 后永久摧毁 CUDA FIR 后端。
  - `currentDevice()` 直接返回 `deviceHandle`，修复 Thread-Local 模式下取错全局上下文设备的问题。
  - 用不可变快照对象 `volatile ChannelLayoutState` / `WetLayoutState` / `LateTapState` 原子发布布局，消除 7 个独立数组非原子写入的并发撕裂。

- **B3-06【P0】`Ffmpeg.runCapture()` 防死锁与单进程 JSON 探针：**
  - 在独立线程读取子进程 stdout，主调用线程执行 `process.waitFor(timeoutSeconds, TimeUnit.SECONDS)`，超时立即 `destroyForcibly()` 再 `join` 读取线程，确保超时机制真正生效。
  - 将 `MediaLibrary.probe(Path)` 合并为单条命令，消除 3 倍 `ffprobe` 进程开销：
    ```text
    ffprobe -v error -show_format -show_streams -of json <file>
    ```

- **B3-07 ~ B3-11【P1 / P2】关键修复：**
  - **`AvReceiverPlaybackManager.sync()`：** 先检查接收器是否为 `STOPPED` 或 `mediaKey` 为空，再决定是否创建代理，彻底消除每 10 Tick 为空闲接收器建删 GL 纹理的抖动。
  - **删除废弃 `Vbap.pan`：** `lateTapFromPath()`、`buildFirstOrderRays()`、`buildPathRayTaps()` 与 `runRtPhase()` 不再逐 tap 调静态 `Vbap.pan`（每次重建 $O(N^3)$ 凸包），统一交由 `engineTaps()` 用预构建 `layout.pan()` 一次性计算；`buildRtGrid()` 并入 `room.min/max` 防止大房间裁墙；RT tap key 改用世界坐标 `world[0..2]`。
  - **音视频解码稳定性：** `VideoDecoder` 关闭 `showinfo` 时将 `-fps_mode passthrough` 改为 `-fps_mode cfr`（并用 `avg_frame_rate` 兜底）修复 VFR 漂移；`StreamingAudioDecoder.process` 加 `volatile` 防止僵尸进程；清理 `CinemaPlayer` 已禁用的 150 行 `seekTo()` 死代码并关闭静态 `legacyAudio`。
  - **CUDA PTX 工程化：** 将 `rt_trace.cu` 与 `fir_conv.cu` 纳入仓库源码管理，使用低版本兼容架构（如 `compute_61`/`compute_52`）无 `-lineinfo` 调试路径编译，消除 R570+ 驱动门槛与本地 Windows 路径泄露。
  - **其余 P2 项：** `LibraryRegistry.defaultRoot()` 不在每帧读路径调 `Files.createDirectories`；`MediaLibrary.list()` 先过滤媒体文件再 `.limit(250)`；`CinemaAudioEngine.reclaimProcessed()` 复用 `reflectionReclaimScratch`；`OutputLimiter` 对 24 湿源改用能量 RSS（$\sqrt{\sum p_i^2}$）估算避免干声被异常压限；无扬声器 `updateClock()` 扣除暂停耗时；`FrameBufferPool` 按分辨率分桶并在断线时清空；`MediaLibraryCache.flush()` 改用临时文件原子替换写入。

---

### 3.4 Batch 4：屏幕/扬声器渲染、投影仪光学、服务端实体与网络安全（`B4-01` ~ `B4-09`）

#### 问题清单

| 编号 | 级别 | 位置 | 问题类型 | 核心后果 |
| :--- | :---: | :--- | :--- | :--- |
| **B4-01** | **P0** | `RemotePairingHandler` / `RemoteScanHandler` / `DeviceNameHandler` / `SpeakerLevelHandler` | 多人服安全漏洞与 DoS | 鉴权失败仍执行 289 区块全扫；改名 `$64 \times 64$` 屏幕单 Tick 狂发 4,096 包；未加载区块同步读盘卡死主线程；无频控可打挂服务器 |
| **B4-02** | **P0** | `AvReceiverControlHandler` / `AvReceiverBlockEntity` | 远程 `NaN` 投毒漏洞 | `SEEK` 与 `SELECT_MEDIA` 未校 `Double.isFinite`，客户端发 `NaN` 即可永久污染服务端状态并写盘 |
| **B4-03** | **P0** | `ScreenBlockEntityRenderer` / `ProjectorOptics` | `$64 \times 64$` 屏幕渲染灾难 | 4,096 个 BER 每帧 4,096 次 GL 纹理绑/解绑 + 百万级对象分配；每 250 ms 扫 289 区块（非 16:9 扫 578 区块）且灯泡渐变卡成 4 Hz |
| **B4-04** | **P0** | `ProjectorBlockEntity.tickScreenLink` / `ScreenBlockEntity.connected` | 服务端 TPS 杀手 + 3D 连通性 Bug | 每台投影仪每秒对 4,096 格屏幕跑全量 BFS；`connected()` 按 6 方向搜索导致前后双层屏幕跨平面串连，且与 `CinemaPairing.sameScreen()` 冲突 |
| **B4-05** | **P1** | `ScreenGeometry.java` | 非矩形屏幕闪烁 + 扫描越界 | 从任意起点先横扩再纵扩，L 型屏幕随渲染顺序随机闪烁；左右各扫 63 格实际宽度可达 127 格 |
| **B4-06** | **P1** | `ProjectorCommand` / `AvReceiverBlockEntity` / `ProjectorBlockEntity` | 越权指令 + 写盘抖动 + 断链遗漏 | `/cinema_projector` 无权限校验任意玩家跨墙操控；接收器播放时每秒标脏区块并全量发包；拆投影仪未通知接收器清链接 |
| **B4-07** | **P1** | `SpeakerBlockEntityRenderer` / `FloorstandingSpeakerBlock` | 渲染裁切、错光与不死方块 | 落地箱上半截随下半截被视锥误裁且复用错光照；非玩家破坏上半截被 Ticker 1 Tick 无限复活；`getTicker` 漏判 `BlockEntityType` |
| **B4-08** | **P2** | `RemoteBinding` / `RemoteControlAccess` / `SeatBlockEntity` | 死系统与冗余实体 | 遥控器绑定逻辑与“万能无需绑定”自相矛盾；每个座位白养一个空 `SeatBlockEntity`；两个空模板 Mixin 残留；`audioOnly` 为死字段 |
| **B4-09** | **P2** | `RemotePairingListPayload` / `RemoteScanListPayload` / 各 Codec | 解码健壮性缺陷 | `readVarInt()` 未防负数（`new ArrayList<>(count)` 抛异常）；非法枚举序号静默回退为 `STOP`/`BIND` 等破坏性动作 |

#### 详细根因与修复建议

- **B4-01【P0】封堵服务端网络 DoS 与越权扫描：**
  - **`RemotePairingHandler`：** `canUseAnchor()` 返回 `false` 时直接返回空列表，绝不调用 `list()` 扫描 289 区块；同时对 `RemoteScanHandler`、`RemotePairingHandler`、`DeviceNameHandler` 增加按玩家 UUID 的 500 ms 频控。
  - **`DeviceNameHandler` / `ScreenBlockEntity`：** 屏幕名称与 `ownerProjector` 仅保存在主控格（或配对锚点 `screenPos`），严禁对 4,096 格逐一调用 `level.sendBlockUpdated(...)`。
  - **`SpeakerLevelHandler`：** 在 `level.getBlockEntity(speakerPos)` 前补 `if (!level.isLoaded(speakerPos)) return;`，防止同步加载卸载区块卡死主线程。

- **B4-02【P0】封堵 `NaN` / `Infinity` 远程投毒：**
  - 在 `AvReceiverControlHandler` 入口校验 `Double.isFinite(payload.value())` 与 `Double.isFinite(payload.durationSeconds())`，并在 `AvReceiverBlockEntity.seek()` / `selectMedia()` 与 `ProjectorBlockEntity.clamp()` 内部兜底拒绝所有非有限浮点输入。

- **B4-03【P0】重构 `$64 \times 64$` 屏幕渲染与 $O(1)$ 投影配对：**
  - 将 `ScreenBlockEntity.ownerProjector` 同步至客户端，屏幕查投影仪从 289 区块扫描降至 $O(1)$；仅缓存投影仪坐标，光学参数每帧实算（修复灯泡 4 Hz 卡顿与拆块残留 250 ms）。
  - 改为**整屏单次绘制**（仅由 `master` 格 BER 覆写 `shouldRenderOffScreen` 返回 `true`，或在 `WorldRenderEvents` 中按屏绘制一次）：每帧仅调 1 次 `setFocusBlur()`；无梯形/无裁剪走单 Quad（4 顶点）快路径，有梯形按 $8 \times 8$ 或 $16 \times 16$ 细分，Draw/顶点开销直降 99%。
  - `ProjectorOptics.uv()` 将 `Math.abs(clip.w) < 1.0e-6f` 改为 `clip.w <= 1.0e-6f` 防止镜头背面投影翻转。

- **B4-04【P0】消除服务端每秒 4,096 格 BFS 并修复 3D 连通性：**
  - 删除 `CinemaPairing.sameScreen()`，统一修正 `ScreenBlockEntity.connected()` 仅沿垂直于 `facing` 的 4 个平面内方向搜索。
  - 彻底移除 `ProjectorBlockEntity.tickScreenLink()` 中每 20 Tick 的全屏 BFS：定时检查仅 $O(1)$ 校验单个 `screenPos` 仍为 `ScreenBlock` 且 `ownerProjector` 有效；整屏归属仅在配对/拆除事件时按需维护。

- **B4-05 ~ B4-09【P1 / P2】修复要点：**
  - `ScreenGeometry.find()` 按总宽度/高度上限截断（而非左右各扫 63 格），并对非矩形屏幕采用确定性规则避免闪烁。
  - `AvReceiverBlockEntity.tick()` 播放期间不再每秒调用 `markUpdated()` 触发区块写盘与发包（客户端已基于 `stateChangedGameTime` 自主推算进度）；删除死字段 `audioOnly`；`ProjectorBlockEntity.setRemoved()` 同步通知 `receiverPos` 清空 `videoTarget`。
  - `ProjectorCommand` 加上 `.requires(source -> source.hasPermission(2))`（或 16 格距离校验）。
  - `FloorstandingSpeakerBlock` 与 `SpeakerBlock` 的 `getTicker()` 校验 `type == Cinema.speakerBlockEntity`；修复落地箱上半截非玩家破坏后被 Ticker 无限复活的问题；`SpeakerBlockEntityRenderer` 为上半截查询独立光照并处理视锥裁切。
  - 删除空模板 `CinemaClientMixin`、`CinemaMixin` 与空壳 `SeatBlockEntity`；明确 `RemoteBinding` 取舍（要么删除绑定代码与包，要么在 `RemoteControlAccess` 真正生效）；Codec 解码对 `readVarInt()` 做非负校验并拒绝非法枚举序号。

---

## 四、分阶段重构与修复路线图

建议严格按照 **“止血防崩 → 物理纠偏 → 性能攻坚 → 架构解耦”** 四个阶段推进，每个阶段结束运行全量单测与实机验证。

### Phase 1：崩溃、死锁与联机安全止血（预计 1–2 天，最高优先级）

- [ ] **音频引擎防崩与并发：** 将 `firBackend.close()` 移出 `CinemaAudioEngine.cleanup()`；修复 0 扬声器 `startAll()` 异常；`currentDevice()` 直接返回 `deviceHandle`；以不可变快照原子发布布局；为 `CudaContext` 补 `volatile` 并在 `ensureRtInitialized()` 加 `GPU_LOCK`。
- [ ] **堆外内存与环形缓冲安全：** `CudaRayTracer.trace()` 补 `Reference.reachabilityFence(args)`；`LateReflectionBus` 保留 `maxBlockFrames + 2` 因果安全余量并跳过死 tap。
- [ ] **服务端安全与防死锁：** 修复 `RemotePairingHandler` 鉴权失败扫区块漏洞；全量 C2S Handler 补 `Double.isFinite`、`isLoaded` 与频控；修 `ProjectorCommand` 权限与 Codec 负数防护；重写 `Ffmpeg.runCapture()` 确保超时真正生效。
- [ ] **止住 OOM 与进程/纹理风暴：** 量化并封顶 `MaterialReflectionFilter/Curve` 缓存；`AvReceiverConfigScreen.loadFolder()` 接入有界线程池与 `scanGeneration` 循环中止；修复 `AvReceiverPlaybackManager.sync()` 不再为空闲接收器建删 GL 纹理。

### Phase 2：声学与 CUDA 光追物理正确性修复（预计 2–3 天）

- [ ] **重写并开源管理 CUDA 内核：** 将 `rt_trace.cu` 与 `fir_conv.cu` 纳入仓库源码，用低版本兼容目标（如 `sm_61`）无调试路径编译；在 `rt_trace.cu` 中同步修复：① `segmentClear` 减原点、② NEE 覆盖 $3 \dots \text{bounces}$ 全部阶数、③ 输出初始射线方向与完整延迟、④ $1/\sqrt{\text{rays}}$ 蒙特卡洛归一化；Java 端累加全部 6 声道贡献。
- [ ] **声学几何与口径统一：** 修正 `LATE_PATH_FAST_ORDER = 2`、`rtDirectPaths` 米/方块转换、`buildRtGrid` 并入房间边界、RT tap key 改用世界坐标；修 `ImageSourcePathSolver` 中间层误剪枝与 `PATH_INSET`；修 `WetLayout` 4 处 Bug；修 `RoomDetector` 稳定化坐标、`MirrorPlaneDiscovery` 空 Shape 异常、`AcousticVoxelGrid` 空指针、`SpeakerDataProfile` 频率排序错位与 `ClientAcousticsCommand.dump()` 散射开关。
- [ ] **视频与媒体库修复：** `VideoDecoder` 关 `showinfo` 时改用 `-fps_mode cfr`；`StreamingAudioDecoder.process` 加 `volatile`；`MediaLibrary.probe()` 合并为单次 `ffprobe -of json`；`MediaLibrary.list()` 先过滤再 `.limit(250)`。

### Phase 3：渲染、服务端 TPS 与 DSP 热路径性能优化（预计 2–3 天）

- [ ] **重构 `$64 \times 64$` 屏幕渲染与服务端同步：** 屏幕连通性改为 4 方向同平面并同步 `ownerProjector`；取消服务端每秒 4,096 格 BFS 与 4,096 包改名洪泛；客户端改为整屏单次绘制 + 零裁剪单 Quad 快路径。
- [ ] **清理热路径计算与 GC：** 移除上游废弃的逐 tap `Vbap.pan`；`AcousticScene` 拆离转头与房间重算；`RoomFloodFill` 按盒体积动态分配；`RtLateFieldBins` 增加稀疏脏表 `touchedBins`；`Vbap` 过滤退化面并预建水平环；`AcousticMaterials` 缓存 `BlockState -> MaterialCategory`；`SpeakerDataProfile` 改二分查找与可分离积分；`CudaFirBackend` 复用参数 `Memory` 并按脏标记上传系数；`CinemaAudioEngine.reclaimProcessed()` 复用 `IntBuffer`；`AvReceiverBlockEntity` 播放期取消每秒 `markUpdated()`。

### Phase 4：架构拆分与屎山清冗（预计 3–5 天）

- [ ] **拆解 `AvReceiverPlayback` 上帝类：** 拆分为 `PlaybackClockController`、`DirectAudioRouter`、`AcousticReflectionCoordinator`、`CudaRtPipeline`。
- [ ] **抽离公共基础设施：** 提取 `CinemaPanelScreen` 基类、公共 `BlockEntityScanner`、不可变线程安全 `CinemaClientConfig`、`SpeakerRole.channelIndex()`、`CinemaSpikeHarness`。
- [ ] **彻底清理死代码与规范收口：** 移除空 Mixin、空 `SeatBlockEntity`、`CinemaPlayer` 死 Seek 代码、死字段 `audioOnly`；明确 `RemoteBinding` 去留；跨存档隔离 `SpeakerDataAssignments`；统一国际化与 SemVer 版本号。

---

## 五、回归验证与验收检查表

每完成一个阶段，建议按以下维度执行验收：

1. **单元测试回归：**
   - 运行 `./gradlew test`，确保 33 个 JUnit 测试类全绿。
   - 新增专项回归单测：
     - `RayTraceGoldenRoomTest` 增加**非零原点房间**（如原点在 $(100, 64, -200)$）与隔墙遮挡用例，验证 `segmentClear` 不再穿墙；
     - 验证不同 `rays`（512 vs 4096）下总混响能量保持稳定（$1/\sqrt{\text{rays}}$ 归一化生效）；
     - 验证 `LateReflectionBus` 接近 `historyFrames` 延迟时不读入未来样本；
     - 验证 `ImageSourcePathSolver` 在 L 型非凸房间可正确求解高阶反射；
     - 验证 `AvReceiverBlockEntity.seek(Double.NaN)` 与 `RemotePairingHandler` 越权包均被安全拦截。
2. **实机与压力测试：**
   - **0 扬声器播放测试：** 仅放置 AV Receiver + 投影仪 + 屏幕，不连任何扬声器开始播放，确认音频线程不崩溃且视频正常推进。
   - **CUDA Reset/Seek 压测：** 开启 `-Dcinema.audio.cuda=true` 与光追，连续执行 Play → Stop → Play → Seek 20 次，确认无 `CUDA backend is closed` 或 JVM 崩溃。
   - **长时内存稳定测试（Soak Test）：** 开启晚反射与散射，在影厅内走动 15 分钟，监控堆内存与 `MaterialReflectionFilter.CACHE` 大小是否稳定封顶。
   - **`$64 \times 64$` 屏幕帧率与 TPS 对比：** 搭建满尺寸屏幕，使用 Spark / F3 对比重构前后的客户端 FPS 与服务端 MSPT。
