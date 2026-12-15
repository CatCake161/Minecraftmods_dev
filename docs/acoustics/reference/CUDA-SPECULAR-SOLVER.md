# CUDA 镜面镜像源求解（order 2–4）


> **参考文档（历史实现/设计 rationale），不是当前状态。**
> 当前入口：[../../README.md](../../README.md)。
> **后续更新（2026-12-10）**：求解器已通过 `CudaSpecularPath` 接入播放路径
> （opt-in `-Dcinema.audio.cudaSpecular=true`，order 1–3；CPU order-1 始终发布；
> GPU 结果带 speaker index/delay 与扬声器指向性）。当前状态见
> [R5-ACOUSTIC-OVERHAUL.md](../R5-ACOUSTIC-OVERHAUL.md) §5；下文为接入前阶段的设计与对拍记录。

## 范围

本阶段（历史）只交付内核、宿主和合成房间对拍测试；当时尚未接入音频播放路径。
`ImageSourcePathSolver` 当时是唯一在用的高阶镜面求解器；CUDA 版本默认关闭
（`-Dcinema.audio.cudaSpecular=true` 才启用），关闭时行为不变。

## 文件

| 文件 | 作用 |
| :--- | :--- |
| `docs/examples/cuda_audio/rt_specular.cu` | 内核源码（`compute_75`，无 `-lineinfo`） |
| `src/main/resources/assets/cinema/audio/rt_specular.ptx` | 内嵌 PTX（约 154 KB，无 `.file`/`.loc`/`.local`、无本机路径） |
| `src/client/java/.../dsp/CudaSpecularSolver.java` | 宿主：平面/材质/扬声器/序列上传、运行、读回、回退信号 |
| `src/client/java/.../dsp/CudaContext.java` | 新增 `ensureSpecularInitialized()` / `specularFunction()` |
| `docs/examples/cuda_audio/GenRtPtx.java` | NVRTC 源码名改为真实 `.cu` 文件名（PTX 仍剥离调试记录） |
| `src/test/java/.../dsp/CudaSpecularSolverTest.java` | 6 面盒对拍、序列上限、遮挡、性能表 |

## 数据流

1. 宿主按 **order 优先** 枚举平面序列（2、3、4，禁止连续同面），上限
   `sequenceLimit`（默认/硬上限 `262144`，`withSequenceLimit` 可降低）。
   order 优先保证「前 N 条」总是整阶前缀，因此低阶求解只启动前缀线程。
2. 房间版本变化时上传：体素占用（1 byte/格）、平面
   `(n, d, minU, maxU, minV, maxV, materialIndex)`、材质中频
   `(alpha, scattering)`、扬声器 `(x, y, z, channel, gain)`、序列目录。
   `roomVersion` + 平面数 + 扬声器数未变时跳过上传。
3. 一个线程负责一条平面序列，内部遍历所有扬声器（镜像链依赖声源位置）。
4. 每个有效 `(序列, 扬声器)` 通过 `atomicAdd` 追加一条 tap：
   `(channel, delay, dir, gain, order)`，并附带序列号，宿主用
   `sequenceKey()` 还原 CPU 的 `channel:PLANE>PLANE` 路径键。
5. 宿主排序后返回；任何失败（无驱动、模块缺失、上传/启动异常）返回
   `null` 或 `false`，调用方回退 `ImageSourcePathSolver`。

## 算法与口径

每个 `(序列, 扬声器)`：

1. 逐面镜像：要求当前镜像与听者都在平面内侧（`> 1e-6`），与 CPU 一致；
2. 每次反射累计增益上界 `Π sqrt((1-α)(1-s))`；
3. 末镜像到听者的距离 **就是** 路径长度 `pathMeters`，先做延迟窗剪枝；
4. 从听者向声源回溯反射点：两侧半空间、`t∈(0,1)`、平面 u/v 边界
   （含 CPU 的 `0.10` block 余量，X→(y,z)、Y→(x,z)、Z→(x,y)）；
5. 每段 `source→p0→…→pN→listener` 走体素 DDA；两端各内缩
   `min(0.05 block, 25% 段长)`，避免反射点正好落在墙面时 DDA 在 `t=0`
   测到墙格（CPU 的 `PATH_INSET` 对应物）；
6. 输出：
   - `delay = (pathMeters − directMeters) / 343 + directDelay`
   - `gain = Π sqrt((1−α)(1−s)) · speakerGain / max(1 m, pathMeters)`
   - `dir = normalize(firstReflectionPoint − listener)`

被遮挡的路径直接丢弃；CPU 求解器会保留并衰减。迟到总线负责衰减尾部，
这也是测试用封闭盒子 / 子集断言的原因。

## 剪枝规则

| 剪枝 | 阈值 | 位置 |
| :--- | :--- | :--- |
| 序列硬上限 | 262144（可配） | 宿主枚举；触发时 `WARN` 日志 + `truncated` |
| 镜像/听者半空间 | `≤ 1e-6` 拒绝 | 每跳镜像 |
| 增益上界 | `< 1e-5` 拒绝（参数可调，0 关闭） | 每次镜像后 |
| 延迟窗 | `< 1 ms` 或 `> maxDelay`（默认 0.300 s） | 回溯前，用末镜像距离 |
| 路径长度 | `≤ 直达 + 1e-6` 拒绝 | 同上 |
| 平面边界 | 含 `0.10` block 余量 | 回溯每跳 |
| 可见性 | 任一段 DDA 命中实体即丢弃 | 回溯后 |

## 重新生成 PTX

```powershell
$jdk='<path-to-jdk>'
$jna='<path-to-jna-5.14.0.jar>'
$lib='<path-to-nvrtc-directory>'
$env:PATH="$lib;$env:PATH"
& "$jdk\bin\java.exe" --enable-native-access=ALL-UNNAMED -cp $jna `
  docs\examples\cuda_audio\GenRtPtx.java "$lib\nvrtc64_120_0.dll" `
  docs\examples\cuda_audio\rt_specular.cu `
  src\main\resources\assets\cinema\audio\rt_specular.ptx compute_75
```

编译产物检查：不含本机用户名/绝对路径（`.file` / `.loc` 为 0）；内核不使用
动态下标数组，因此也没有 `.local`。

## 对拍结果（RTX 5070 Laptop，6 面盒 + 1 扬声器 + 1 听众）

| order | CPU taps | GPU taps | key 匹配率 | 最大 delay 误差 | 最大 gain 相对差 | 最大方向误差 |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 2 | 18 | 18 | 1.000 | 2.19e-09 s | 1.26e-07 | 1.23e-07 |
| 3 | 38 | 38 | 1.000 | 4.41e-09 s | 9.72e-08 | 1.10e-07 |
| 4 | 66 | 66 | 1.000 | 7.42e-09 s | 1.18e-07 | 1.65e-07 |

遮挡测试：同房间加内部方柱后 tap 数 107 → 65，保留的 tap 延迟/增益与无柱
结果逐位一致，证明只剔除了被遮挡路径。

## 性能表（含内核、回读、宿主排序）

| 平面数 | order | 序列数 | 目录大小 | taps | ms | 截断 |
| ---: | ---: | ---: | ---: | ---: | ---: | :--- |
| 6 | 2 | 30 | 930 | 14 | 0.44 | 否 |
| 6 | 3 | 180 | 930 | 44 | 1.60 | 否 |
| 6 | 4 | 930 | 930 | 94 | 0.85 | 否 |
| 12 | 2 | 132 | 17 556 | 46 | 0.37 | 否 |
| 12 | 3 | 1 584 | 17 556 | 208 | 1.11 | 否 |
| 12 | 4 | 17 556 | 17 556 | 741 | 0.74 | 否 |
| 24 | 2 | 552 | 262 144 | 114 | 0.85 | 是 |
| 24 | 3 | 13 248 | 262 144 | 830 | 1.10 | 是 |
| 24 | 4 | 262 144 | 262 144 | 4 473 | 2.60 | 是 |
| 40 | 2 | 1 560 | 262 144 | 260 | 0.66 | 是 |
| 40 | 3 | 62 400 | 262 144 | 2 779 | 0.54 | 是 |
| 40 | 4 | 262 144 | 262 144 | 3 318 | 1.01 | 是 |

`ms` 是 `solve()` 的单次耗时（内核 + 回读 + 宿主排序），不含房间上传；
数值随 GPU 负载有几十个百分点的波动。性能房间为全空气网格（可见性全通，
偏保守）；24/40 平面的 order-4 目录被 262144 上限截断，`truncated=true`
并输出 WARN 日志。

## 接入还差哪几步

1. **平面映射**：把 `RoomAcousticSnapshot` 的墙面转成
   `CudaSpecularSolver.Plane`（法线朝向、u/v 边界、`AcousticMaterial.mid()`
   与 `scatteringMid()`），并给每次房间/材质变化递增 `roomVersion`。
2. **体素与坐标**：复用 `AvReceiverPlayback.buildRtGrid()` 的
   `AcousticVoxelGrid`，确认其含房间边界；扬声器/听者继续用世界 block 坐标。
3. **与 RT 分工**：`CudaRayTracer` 保持 `minOrder=3` 的扩散能量；镜面
   order 2–4 全部交给新求器。把 `AvReceiverPlayback.LATE_PATH_FAST_ORDER`
   从 3 降到 2，避免 order-3 重复叠加。
4. **总线合并**：tap 的 `delay` 已是相对直达声的秒数，接
   `LateReflectionBus` 时加 `directDelay`；`dir` 交给现有 VBAP/布局；
   `order` 用于分桶，`gain` 直接进湿总线（不再做 `1/π` 点源归一化）。
5. **开关与回退**：在 `AvReceiverPlayback` 用
   `CudaSpecularSolver.createIfEnabled()`；`solve()` 返回 `null` 时沿用现有
   `ImageSourcePathSolver.Session`，不要在音频线程上阻塞等待 GPU。
6. **预算**：仅在房间版本、扬声器布局或听众移动超过阈值时重算；单次
   ≤ 2 ms 的目标已在本机满足，但真实房间平面/扬声器更多，需要实测。
