# M0 模型验证记录（2026-12-03）

> 状态：**完成（数值/流程验证，不代表听感验收）**；当前声学状态见 [../../README.md](../../README.md)。
> Bundle：`run/cinema-m0/room-20261203-160448`
> 用途：验证导出器修复后的几何/声源/材质能否被 PFFDTD 正确 setup 并稳定跑完。
> **这是数值/流程验证，不是听感验收。**

## 1. Setup

| 项 | 值 |
| :--- | :--- |
| 模型三角形 | 8200 |
| FDTD 网格 | `220 × 90 × 186` = **3,682,800** 点 |
| 步长 | `0.10979 m` |
| 体素 | `288` 个 voxel（`Nh=22`） |
| 材质 | 7 种（stone/porous/carpet/fabric/wood/screen/glass） |
| source/receiver 边界检查 | **passed** |

警告：

- `vox_grid.py:69` 的 `Nvox_est` 启发式有一次 `RuntimeWarning: overflow encountered in scalar multiply`；未影响 setup，`Nh/Nvox` 结果正常。
- 表面面积修正误差：wood `-13.9%`、glass `-15.7%`、carpet `-8.3%`，其余在 ±3% 内。属于体素阶梯/材质面积修正，不是崩溃。

## 2. FDTD 运行

- 引擎：PFFDTD Python/numba，8 threads
- 时长：5 s
- 耗时：约 **7 分钟**
- 退出码：`0`
- 输出：`sim/src1/R001_out_normalised.wav`
- 长度：**240039 samples / 5.0008 s**
- 采样率：48 kHz
- `finite=true`，`NaN=0`，`Inf=0`
- 峰值：`1.0`（normalised）
- 直达声峰值：约 `39.5 ms`

## 3. 衰减

用 Schroeder 积分（T30）。`full` 不是倍频程：它是 `process_outputs` 处理后的整条 RIR
（10 Hz 低切、521 Hz 低通、Stokes 空气吸收）的总能量衰减；125/250/500 是**一倍频程**
带（89–178 / 178–355 / 355–710 Hz），不是 1/3 倍频程。

| 频段 | T30 |
| :--- | ---: |
| full | **3.56 s** |
| 125 Hz | **2.19 s** |
| 250 Hz | **1.59 s** |
| 500 Hz | **1.04 s** |

对比 R0/当前引擎的 Fitzroy RT60（约 `0.3–0.8 s`），FDTD 的低频/中频衰减明显更长。

这**不是数值发散**（RIR 有限、无 NaN、正常衰减），更像是：

1. 体素网格把所有 solid/air 界面都当成房间表面，包含比 `RoomFill` 更多的stone/硬表面；
2. 三带 → 11 倍频程的材料展开在低频偏反射（stone low=0.015、carpet low=0.04 等）；
3. PFFDTD 的阻抗边界拟合与当前引擎的 Fitzroy/统计 RT60 不是同一套校准。

## 4. 结论

- 导出器修复后的 bundle **可以被 PFFDTD 正确 setup**；
- 5 s FDTD **稳定跑完**，无 NaN/Inf；
- 声源/听者都在空气格，模型/世界坐标一致；
- 但低中频 T30 比当前引擎长 2–4 倍，不能直接拿这条 IR 做“更真实”的听感结论；
- 下一步要决定：是接受“波动解更湿”的结果，还是先校准材质/边界/表面选择。

## 5. 待决定

1. 是否把 voxel 网格限制为**房间内表面**，排除内部结构/外部墙面；
2. 是否按当前引擎 RT60 反推/校准 11 倍频程 alpha；
3. 是否给导出盒外边界加吸收（当前房间已封住，边界未连通，主要问题在材质/表面）；
4. 是否用这条 5 s RIR 先做一次非正式试听，确认“更湿”是否可接受。

## 6. 后续修复（2026-12-03）

- `PffdtdModelBuilder` 已改为只导出听者空气连通区的界面；
- `M0SceneExporter` 在 M0 导出时把 `screen` 当透明，FC 不再被屏幕隔开；
- 离线估算：过滤后面积 `2306 → 约 453 m²`，9 个 source 全部连通；
- 需要用新 bundle 重跑 setup/engine，旧记录里的 3.56 s T30 不再代表当前代码。

## 7. 表面 flood fill 后复测（bundle `room-20261203-163838`）

| 项 | 值 |
| :--- | :--- |
| 模型三角形 | 1612 |
| FDTD 网格 | `131 × 56 × 70` = **513,520** 点 |
| 模型包围盒 | `13.5 × 5.25 × 6.75 m`（房间内表面） |
| 过滤后面积 | **453.4 m²** |
| source 连通 | **9/9** |
| setup | 通过，surface correction ±11.6% 内 |
| RIR | 5.0008 s，finite，无 NaN/Inf |
| 直达峰 | 约 88.2 ms |

Schroeder T30（`full` = 处理后整条 RIR 的总能量；125/250/500 = 一倍频程带）：

| 频段 | 修复前 | 修复后 |
| :--- | ---: | ---: |
| full | 3.56 s | **3.22 s** |
| 125 Hz | 2.19 s | **2.29 s** |
| 250 Hz | 1.59 s | **1.71 s** |
| 500 Hz | 1.04 s | **1.11 s** |

结论：**表面 flood fill 解决了结构/面积问题（2306→453 m²），但没有解决衰减长度。**
T30 基本不变，说明主要矛盾已经变成**材质吸声太低**，而不是表面被多算。

当前面积加权低频 α 约 `0.07`；要匹配当前引擎约 `0.3–0.8 s` 的 RT60，
需要显著提高 11 倍频程 α，或接受“这个石墙房间本来就更湿”的物理结果。

下一步应做材质 α 校准（Sabine/Eyring 反推 + 分频段缩放），而不是继续改表面。

## 8. 混凝土独立材质复测（bundle `room-20261203-165229`）
`AcousticMaterials` 已把 `_concrete` 从 stone 拆出：

| 材质 | 面积 |
| :--- | ---: |
| concrete | **309.94 m²** |
| fabric（羊毛） | 115.31 m² |
| wood | 11.25 m² |
| glass | 16.88 m² |
| 合计 | **453.38 m²** |

9 个 source 全部连通。setup 通过，513,520 网格，5 s RIR 无 NaN/Inf。

Schroeder T30：

| 频段 | 混凝土=stone | 混凝土独立 |
| :--- | ---: | ---: |
| full | 3.22 s | **3.53 s** |
| 125 Hz | 2.29 s | **2.59 s** |
| 250 Hz | 1.71 s | **1.75 s** |
| 500 Hz | 1.11 s | **1.17 s** |

结论：

- 分类修正是正确的，但混凝土比原 stone 更反射，所以 T30 略增；
- 这符合“混凝土 + 羊毛”的物理直觉：羊毛吸收中高频，混凝土低频仍然很硬；
- 当前 T30 与引擎 RT60 差异是**真实物理差异**，不是模型 bug；
- 是否做 parity 校准，取决于 M0 要比较“空间/相位”还是“真实衰减”。

**决定（2026-12-03）**：接受物理结果，不做 parity 校准。
当前 M0 低中频 T30 以 `3.53 / 2.59 / 1.75 / 1.17 s`
（full / 125 / 250 / 500 Hz）为准；不修改生产材质默认值。

## 9. FL 单源低频响应验证（方案 A）

工具：`tools/m0/speaker_lf.py`

- 输入：`room-20261203-165229`、source 1（FL）、`kef-r11-meta` profile
- 方法：`onAxisEqGainDb(f)` 形状 → 20–521 Hz 最小相位 FIR
- FIR：8192 taps，FFT 65536，20–521 Hz 平均误差 **1.17 dB**，最大 **3.02 dB**
- 输出：
  - `speaker_lf/m0_fdtd_low_raw.wav`
  - `speaker_lf/m0_fdtd_low_speaker.wav`
  - `speaker_lf/fl_lf_fir.wav`
  - `speaker_lf/ab_raw.wav` / `speaker_lf/ab_speaker.wav`
  - `speaker_lf/speaker_lf_report.json`

两个 IR 使用同一归一化系数（0.89 / max peak）；FL 加响应后峰值从 `1.0`
降到 `0.728`，低频形状改变但电平基准一致。

限制：

- 只处理 FL 单源，不包含其他 5.1 扬声器；
- 不包含实测高频；
- 只用 on-axis 形状，不包含 FL 在听者方向上的 H/V 指向性；
- 不是完整 per-source parity，只是验证“扬声器 LF 响应 → FIR → 卷积”这条链。

### 9.1 接入 hybrid

`assemble.py` 新增 `--speaker-lf`：

- 若未显式给出，会自动尝试 `bundle/speaker_lf/fl_lf_fir.wav`；
- 先对 FDTD 低频做卷积，再做 LR4/电平校准和高频拼接；
- 输出 `hybrid_speaker/m0_fdtd_low_before_speaker.wav` 作为对照。

本次结果（`hybrid_speaker`）：low `-40.00 dB`、HF `+0.00 dB`、polarity inverted，
hybrid peak `0.7929`。低频仍按实测低频电平校准，所以 FL FIR 只改变低频形状，
不会把低音整体抬高。

LR8 对照（`hybrid_speaker_lr8`，`--lr-order 8`）：

| 项 | LR4 | LR8 |
| :--- | ---: | ---: |
| 500 Hz hybrid | -25.6 dB | **-24.6 dB** |
| 1 kHz hybrid | -33.4 dB | **-32.8 dB** |
| hybrid peak | 0.7929 | 0.7185 |

LR8 的 48 dB/oct 斜率让分频点附近少一点交叠；代价是更大的群延迟和相位旋转，
必须靠听感确认没有更明显的接缝。默认仍是 LR4，`--lr-order 8` 显式切换。

**决定（2026-12-03）**：最终使用 **LR4**；`hybrid_speaker_lr8` 仅保留为对照，
不进入默认路径。

**验收（2026-12-03）**：用户 A/B 通过。以 `hybrid_speaker/` 的 LR4 hybrid 为准，
M0（FL 单源低频 + 实测高频）完成。
