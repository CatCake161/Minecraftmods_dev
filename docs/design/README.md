# 设计文档索引

> 总入口：[../README.md](../README.md)。当前状态摘要只在总入口和 `TODO.md` 维护。
> `reference/` 是历史实现/设计 rationale；`../archive/` 是已归档文档。

## 当前声学重构

| 文档 | 状态 | 内容 |
| :--- | :--- | :--- |
| [ACOUSTIC-REFACTOR-PLAN.md](ACOUSTIC-REFACTOR-PLAN.md) | 进行中 | R0–R7 总体计划、退出标准、§11 CUDA 优化 |
| [R0-BASELINE-2026-12-03.md](R0-BASELINE-2026-12-03.md) | 完成 | 基线房间/RT60/R/rc |
| [R1-RIR-CORE-2026-12-03.md](R1-RIR-CORE-2026-12-03.md) | 完成 | SpatialRir / UPOLS / LR4 / direct parity |
| [R2-LATE-RIR-2026-12-03.md](R2-LATE-RIR-2026-12-03.md) | 完成 | 6×N late RIR / composer / matrix convolution |
| [R3-WAVE-RIR-2026-12-03.md](R3-WAVE-RIR-2026-12-03.md) | 完成 | FDTD low RIR / LowFrequencyPath / 521 Hz |
| [R4-HF-2026-12-03.md](R4-HF-2026-12-03.md) | R4a–R4d0 完成 | 光追、6 带、peak/diffuse、EDR、IR export |
| [M0-PFFDTD-VALIDATION.md](M0-PFFDTD-VALIDATION.md) | 完成 | M0 PFFDTD 离线验证工具链 |
| [M0-VALIDATION-2026-12-03.md](M0-VALIDATION-2026-12-03.md) | 完成 | M0 实测结果 |
| [ROOM-DETECTION-MULTIPLANE.md](ROOM-DETECTION-MULTIPLANE.md) | 未解决 | 房间多平面跳变 |

## 产品/架构

| 文档 | 状态 | 内容 |
| :--- | :--- | :--- |
| [ARCHITECTURE.md](ARCHITECTURE.md) | 当前 | 客户端目录边界、线程/数据流 |
| [AV-RECEIVER.md](AV-RECEIVER.md) | 完成 | AV Receiver 设计与迁移 |
| [AV-RECEIVER-GUI-REFACTOR.md](AV-RECEIVER-GUI-REFACTOR.md) | 规划 | 接收器 GUI 重构 |
| [CHANNEL-LAYOUTS.md](CHANNEL-LAYOUTS.md) | 规划 | 可变声道布局 |
| [PROJECTOR-GUI.md](PROJECTOR-GUI.md) | 完成 | 投影仪 GUI |
| [CUDA-AUDIO-BACKEND.md](CUDA-AUDIO-BACKEND.md) | 已接入（可选） | CUDA FIR backend |

## 参考（非当前状态）

| 文档 | 内容 |
| :--- | :--- |
| [reference/AUDIO-ACOUSTICS.md](reference/AUDIO-ACOUSTICS.md) | A1–A3 声学实现、直达/反射/散射、材质、OpenAL 预算 |
| [reference/WAVE-HYBRID-REFACTOR-SUMMARY.md](reference/WAVE-HYBRID-REFACTOR-SUMMARY.md) | 混合重构物理/架构 rationale |
| [reference/CUDA-SPECULAR-SOLVER.md](reference/CUDA-SPECULAR-SOLVER.md) | GPU 镜面求解器（未接生产） |
| [reference/DIRECTIVITY-IIR-BUDGET.md](reference/DIRECTIVITY-IIR-BUDGET.md) | 指向性 IIR 预算 |
| [reference/LATE-PATH-SOLVER-PERFORMANCE.md](reference/LATE-PATH-SOLVER-PERFORMANCE.md) | late path 性能分析 |

## 归档

历史文档统一放在 [../archive/](../archive/)：

- `HANDOFF-P1-A3.md`
- `TODO-2026-12-full.md`
- `P0-SPIKE-REPORT.md`
- `P05-DESIGN.md`
- `A3-SCATTERING-PLAN.md`
- `A3-WET-GHOST-LAYOUT.md`
- `R0-BASELINE-PROTOCOL.md`
- `EXTERNAL-REVIEW-2026-11-25.md`
- `REFACTOR-REVIEW-RECORD-2026-12-02.md`
