# Cinema 文档入口

> 先读本页，再按任务进入对应文档。**当前实现状态以本页 + `TODO.md` 为准**；
> `archive/` 只保留历史，不再维护“当前状态”。

## 1. 当前状态（2026-12-04）

- 分支：`acoustic-simulation`；`main` 是稳定基线。
- 声学重构：**R0、M0、R1、R2、R3、R4a–R4d0b 完成；高频 early/late 已合并为统一 RIR；order 1–3 specular 已走 CUDA**。
- R1/R2/R3/R4 默认开启；可用对应的 `-Dcinema.audio.*=false` 回退。
- 最近一次 `test checkstyleClient`：**333 tests, 0 failures**。
- R4 下一步：R4d1（FOA/GPU Peak）、R4e（BTMS/UTD）、R4f（扬声器高频指向性）。
- `/cinema_ir export` 通过同一 loopback 输出 **听者位置 mono IR**，包含当前 R1 direct / R2 late（含 R4 bands/连续尾）/ R3 low。
- late tap 不再使用相对直达声的 `lateFloorDb` dB 门限；延迟上限为
  `min(historySafe, RT60_mid)`，仍受各求解器 path/tap cap 约束。

## 2. 按任务找文档

### 2.1 当前声学重构（权威）

| 文档 | 内容 |
| :--- | :--- |
| [design/ACOUSTIC-REFACTOR-PLAN.md](design/ACOUSTIC-REFACTOR-PLAN.md) | R0–R7 总体计划、退出标准、§11 CUDA 优化 |
| [design/R0-BASELINE-2026-12-03.md](design/R0-BASELINE-2026-12-03.md) | 基线房间/RT60/R/rc |
| [design/R1-RIR-CORE-2026-12-03.md](design/R1-RIR-CORE-2026-12-03.md) | SpatialRir / UPOLS / LR4 / direct parity |
| [design/R2-LATE-RIR-2026-12-03.md](design/R2-LATE-RIR-2026-12-03.md) | 6×N late RIR / composer / matrix convolution |
| [design/R3-WAVE-RIR-2026-12-03.md](design/R3-WAVE-RIR-2026-12-03.md) | FDTD low RIR / LowFrequencyPath / 521 Hz |
| [design/R4-HF-2026-12-03.md](design/R4-HF-2026-12-03.md) | R4a–R4d0：光追、6 带、peak/diffuse、EDR、IR export |
| [design/M0-PFFDTD-VALIDATION.md](design/M0-PFFDTD-VALIDATION.md) | M0 PFFDTD 离线验证工具链 |
| [design/M0-VALIDATION-2026-12-03.md](design/M0-VALIDATION-2026-12-03.md) | M0 实测结果 |
| [design/ROOM-DETECTION-MULTIPLANE.md](design/ROOM-DETECTION-MULTIPLANE.md) | 房间多平面跳变（未解决） |

### 2.2 产品与架构

| 文档 | 内容 |
| :--- | :--- |
| [PLANNING.md](PLANNING.md) | 项目范围、已锁定决策、长期架构 |
| [design/ARCHITECTURE.md](design/ARCHITECTURE.md) | 客户端目录边界、线程/数据流 |
| [design/AV-RECEIVER.md](design/AV-RECEIVER.md) | AV Receiver 设计与迁移 |
| [design/AV-RECEIVER-GUI-REFACTOR.md](design/AV-RECEIVER-GUI-REFACTOR.md) | 接收器 GUI 重构（未实现） |
| [design/CHANNEL-LAYOUTS.md](design/CHANNEL-LAYOUTS.md) | 可变声道布局（规划） |
| [design/PROJECTOR-GUI.md](design/PROJECTOR-GUI.md) | 投影仪 GUI |
| [design/CUDA-AUDIO-BACKEND.md](design/CUDA-AUDIO-BACKEND.md) | CUDA FIR backend |

### 2.3 命令、待办、许可

- [COMMANDS.md](COMMANDS.md)：游戏内命令（含 `/cinema_rir`、`/cinema_ir export`）
- [TODO.md](TODO.md)：当前待办（精简版）
- [THIRD-PARTY.md](THIRD-PARTY.md)：FFmpeg / OpenAL / Spinorama 许可

### 2.4 参考（历史实现/设计 rationale）

| 文档 | 说明 |
| :--- | :--- |
| [design/reference/AUDIO-ACOUSTICS.md](design/reference/AUDIO-ACOUSTICS.md) | A1–A3 声学实现细节；不是 R1–R4 当前状态 |
| [design/reference/WAVE-HYBRID-REFACTOR-SUMMARY.md](design/reference/WAVE-HYBRID-REFACTOR-SUMMARY.md) | 混合重构物理/架构 rationale |
| [design/reference/CUDA-SPECULAR-SOLVER.md](design/reference/CUDA-SPECULAR-SOLVER.md) | GPU 镜面求解器（未接生产） |
| [design/reference/DIRECTIVITY-IIR-BUDGET.md](design/reference/DIRECTIVITY-IIR-BUDGET.md) | 指向性 IIR 预算 |
| [design/reference/LATE-PATH-SOLVER-PERFORMANCE.md](design/reference/LATE-PATH-SOLVER-PERFORMANCE.md) | late path 性能分析 |

### 2.5 归档（不再维护当前状态）

- [archive/HANDOFF-P1-A3.md](archive/HANDOFF-P1-A3.md)：P1–A3 历史交接
- [archive/TODO-2026-12-full.md](archive/TODO-2026-12-full.md)：重构前的完整 TODO（含大量已完成记录）
- [archive/P0-SPIKE-REPORT.md](archive/P0-SPIKE-REPORT.md)：P0 技术验证
- [archive/P05-DESIGN.md](archive/P05-DESIGN.md)：P0.5 设计
- [archive/A3-SCATTERING-PLAN.md](archive/A3-SCATTERING-PLAN.md)：A3 散射方案
- [archive/A3-WET-GHOST-LAYOUT.md](archive/A3-WET-GHOST-LAYOUT.md)：A3 wet ghost 布局
- [archive/R0-BASELINE-PROTOCOL.md](archive/R0-BASELINE-PROTOCOL.md)：R0 数据采集协议
- [archive/EXTERNAL-REVIEW-2026-11-25.md](archive/EXTERNAL-REVIEW-2026-11-25.md)：外部评审
- [archive/REFACTOR-REVIEW-RECORD-2026-12-02.md](archive/REFACTOR-REVIEW-RECORD-2026-12-02.md)：外部评审逐条核对

## 3. 文档权威性约定

1. **当前状态**：`docs/README.md`、`TODO.md`、`design/ACOUSTIC-REFACTOR-PLAN.md`、`design/R0–R4`。
2. **历史细节**：`archive/` 和 `design/reference/` 只用于追溯，不覆盖当前结论。
3. **代码为准**：文档与代码冲突时，以 `src/` 和测试为准；并在同一改动中修正文档。
4. **状态头**：新增/修改设计文档请在标题下写 `状态：完成/进行中/规划/已归档` 和替代文档。
5. **不要再把“当前状态”复制到多个文档**：只保留一处摘要，其余链接过来。

## 4. 相关入口

- 根目录 [README.md](../README.md)：项目安装/构建/运行。
- 代码：`src/client/java/com/example/cinema/client/media/audio/`。
