# 离线 FDTD 10 kHz 验证计划

> 状态：**用户计划，未开始**（2026-12-05 登记；2026-12-15 更新以匹配 R5 现状）。
> 关联：[TODO.md](../../TODO.md) §1.3、[R4-HF-2026-12-03.md](R4-HF-2026-12-03.md)、
> [R5-ACOUSTIC-OVERHAUL.md](../R5-ACOUSTIC-OVERHAUL.md)。

## 1. 目的

用离线 FDTD 直接求解波动方程到 **10 kHz**，作为当前 R1（direct）、
R2/R4/R5（统一高频 RIR）、R3（low wave RIR）之外的独立参考。

当前高频路径（截至 R5）已不是早期的 early/late 播放分流，但仍需验证：

- 统一 6×N 高频 RIR（order 1–2 specular + RT early + order ≥3 late）的组成；
- 2.5 s 矩阵长度与尾部截断/连续尾（EDR）接缝；
- 8 带（250/500/1k/2k/4k/8k/16k/20k）衰减与早期能量；
- RT early field / CPU early diffuse 电平与方向、specular/diffuse/绕射比例；
- opt-in 单边缘 Maekawa 绕射近似的权重与时间位置；
- 521 Hz 两侧（R3 low 与高频 RIR）的幅度/相位衔接。

全波解可以提供一条**连续、完整**的 RIR，用来判断这些是模型问题还是实现问题。

## 2. 对比指标

- 逐带 `EDT / T20 / T30`（至少 125 Hz–10 kHz，1/3 octave 或 R5 的 8 带）；
- 5–50 ms 早期能量与早期 diffuse 密度；
- 梳状滤波 / flutter / 模态频率；
- 521 Hz crossover 附近的幅度与相位衔接；
- 完整衰减长度，特别是 0.75 s 之后与 2.5 s 截断附近的尾部；
- 与 `/cinema_ir export` 的听者位置 mono IR 直接对比。

## 3. 需要记录

- 场景尺寸与几何来源（是否与 `spike` 房间一致）；
- 网格间距、时间步、CFL；
- 边界条件（阻抗/吸收系数）；
- 源位置、接收点、源信号；
- 运行时间、显存/内存占用；
- 输出文件的采样率、位深、归一化方式。

## 4. 待确认

- 10 kHz 全尺寸房间网格非常大；确认是**局部场景**、2D 简化，还是 GPU 加速；
- 是否包含扬声器指向性，还是理想点源；
- 与当前 R3 low bundle / `/cinema_rir low ard` 是否使用同一房间/材质；
- 输出是单条听者 IR，还是多接收点/多源。

## 5. 用途

- 校准 `RT_EARLY_GAIN` 与 RT early field / early diffuse 数量；
- 判断 specular/diffuse/绕射分流是否合理；
- 决定统一高频 RIR 的长度（当前 2.5 s）与连续尾窗口；
- 验证 R3 low 与高频 RIR 的 LR4 crossover。
