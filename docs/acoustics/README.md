# 声学文档索引

> 总入口：[../README.md](../README.md)。当前状态摘要只在总入口和 [../TODO.md](../TODO.md) 维护。
> 产品/架构文档见 [../design/README.md](../design/README.md)。
> `reference/` 是历史实现/设计 rationale；`../archive/` 是已归档文档。
>
> 最后审查/更新：2026-12-15。

## 当前阶段

| 文档 | 状态 | 内容 |
| :--- | :--- | :--- |
| [R5-ACOUSTIC-OVERHAUL.md](R5-ACOUSTIC-OVERHAUL.md) | **进行中（当前权威）** | multibox ARD、RT 房间检测/光追、specular、绕射、指向性、8 带、late reverb、验证日志 |
| [ACOUSTIC-REFACTOR-PLAN.md](ACOUSTIC-REFACTOR-PLAN.md) | R0–R4 阶段计划；§11 CUDA 优化 | 总体目标、接口、迁移顺序、退出标准 |
| [ROOM-DETECTION-MULTIPLANE.md](ROOM-DETECTION-MULTIPLANE.md) | 未解决 | 房间多平面跳变（历史证据） |

## 阶段与验证记录（`stages/`）

带日期的阶段记录与离线验证方案；已完成阶段保留历史默认/命令描述，当前默认以 [../README.md](../README.md) 为准。

| 文档 | 状态 | 内容 |
| :--- | :--- | :--- |
| [stages/R0-BASELINE-2026-12-03.md](stages/R0-BASELINE-2026-12-03.md) | 完成（历史基线） | 基线房间/RT60/R/rc |
| [stages/R1-RIR-CORE-2026-12-03.md](stages/R1-RIR-CORE-2026-12-03.md) | 完成（默认开启） | SpatialRir / UPOLS / LR4 / direct parity |
| [stages/R2-LATE-RIR-2026-12-03.md](stages/R2-LATE-RIR-2026-12-03.md) | 完成（默认开启） | 6×N late RIR / composer / matrix convolution |
| [stages/R3-WAVE-RIR-2026-12-03.md](stages/R3-WAVE-RIR-2026-12-03.md) | 完成（默认开启） | FDTD / ARD low RIR / LowFrequencyPath / 521 Hz |
| [stages/R4-HF-2026-12-03.md](stages/R4-HF-2026-12-03.md) | R4a–R4d0b 完成；后续由 R5 推进 | 光追、6 带、peak/diffuse、EDR、IR export |
| [stages/M0-PFFDTD-VALIDATION.md](stages/M0-PFFDTD-VALIDATION.md) | 工具链完成；数值验证完成，听感待验收 | M0 PFFDTD 离线验证工具链 |
| [stages/M0-VALIDATION-2026-12-03.md](stages/M0-VALIDATION-2026-12-03.md) | 完成（数值/流程验证） | M0 实测结果 |
| [stages/FDTD-VALIDATION-2026-12-05.md](stages/FDTD-VALIDATION-2026-12-05.md) | 规划（未开始，用户计划） | 离线 FDTD 10 kHz 验证 |

## 参考（`reference/`，历史实现/设计 rationale，非当前状态）

| 文档 | 说明 |
| :--- | :--- |
| [reference/README.md](reference/README.md) | 参考文档索引 |
| [reference/AUDIO-ACOUSTICS.md](reference/AUDIO-ACOUSTICS.md) | A1–A3 声学实现细节；不是 R1–R5 当前状态 |
| [reference/WAVE-HYBRID-REFACTOR-SUMMARY.md](reference/WAVE-HYBRID-REFACTOR-SUMMARY.md) | 混合重构物理/架构 rationale |
| [reference/CUDA-SPECULAR-SOLVER.md](reference/CUDA-SPECULAR-SOLVER.md) | GPU 镜面求解器早期设计/对拍；现已由 `CudaSpecularPath` 接入（opt-in），见 R5 §5 |
| [reference/DIRECTIVITY-IIR-BUDGET.md](reference/DIRECTIVITY-IIR-BUDGET.md) | 指向性 IIR 预算研究 |
| [reference/LATE-PATH-SOLVER-PERFORMANCE.md](reference/LATE-PATH-SOLVER-PERFORMANCE.md) | late path 性能分析 |
| [reference/EXTERNAL-ARD-REFERENCES.md](reference/EXTERNAL-ARD-REFERENCES.md) | 外部 ARD/multibox 参考与许可证 |

## 目录约定

- 当前阶段/长期声学计划放本目录根；带日期的阶段记录与验证方案放 `stages/`；
  历史实现 rationale 与外部参考放 `reference/`。
- 新增声学文档同步登记本页；跨领域入口同步登记 [../README.md](../README.md)。
- 阶段文档标题下保留 `状态：...`；当前默认值只写在 [../README.md](../README.md) / [../TODO.md](../TODO.md)。
