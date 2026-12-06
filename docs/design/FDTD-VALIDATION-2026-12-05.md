# 离线 FDTD 10 kHz 验证计划

> 状态：**用户计划，未开始**（2026-12-05 登记）。
> 关联：[TODO.md](../TODO.md) §1.3、[R4-HF-2026-12-03.md](R4-HF-2026-12-03.md)。

## 1. 目的

用离线 FDTD 直接求解波动方程到 **10 kHz**，作为当前 R1（direct/early）、
R2（late RIR）、R3（low wave RIR）、R4（高频 6 带）之外的独立参考。

当前高频路径仍是 early/late 拆分，存在：

- composer onset / wet gain 接缝；
- 0.75 s 矩阵截断；
- early diffuse 电平与方向不确定；
- 521 Hz crossover 两侧处理方式不同。

全波解可以提供一条**连续、完整**的 RIR，用来判断这些是模型问题还是实现问题。

## 2. 对比指标

- 逐带 `EDT / T20 / T30`（至少 125 Hz–10 kHz，1/3 octave 或 R4 的 6 带）；
- 5–50 ms 早期能量与早期 diffuse 密度；
- 梳状滤波 / flutter / 模态频率；
- 521 Hz crossover 附近的幅度与相位衔接；
- 完整衰减长度，特别是 0.75 s 之后的尾部；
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
- 与当前 R3 low bundle 是否使用同一房间/材质；
- 输出是单条听者 IR，还是多接收点/多源。

## 5. 用途

- 校准 `RT_EARLY_GAIN` 与 early diffuse 数量；
- 判断 specular/diffuse 分流是否合理；
- 决定统一高频 RIR 的长度与是否还需要 0.75 s 矩阵；
- 验证 R3 low 与高频 RIR 的 LR4 crossover。
