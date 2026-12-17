# Cinema 文档入口

> 先读本页，再按任务进入对应文档。**当前实现状态以本页 + `TODO.md` + 进行中的设计文档为准**；
> `archive/` 只保留历史，不再维护“当前状态”。
>
> 最后审查/更新：2026-12-16。

## 1. 当前状态（2026-12-16）

- 分支：`r5-acoustic-overhaul`（当前开发分支）；`acoustic-simulation` 保留 R5 前的检查点 `c883ab4`；`main` 是稳定基线。
- 声学主线：R0、M0、R1、R2、R3、R4a–R4d0b 已完成；**R5 进行中**——GPU-ARD multibox 低频 RIR、RT 房间检测/光追修正、order 1–3 specular、统一高频 RIR、8 带、RT early field、per-speaker late top-2、单边缘绕射近似、扬声器指向性进入 RT/GPU 路径。
- 默认开启：R1 direct RIR（`cinema.audio.rir`）、R2 late RIR（`cinema.audio.lateRir`）、R3 low 标志（`cinema.audio.r3low`，需先用 `/cinema_rir low ard` 求解或加载低 RIR set）、`lateReverb`、`scattering`、`rayTracing`；可用对应 `-Dcinema.audio.*=false` 或 Mod Menu/命令回退。
- 默认关闭（opt-in）：CUDA FIR（`-Dcinema.audio.cuda=true`）、CUDA specular（`-Dcinema.audio.cudaSpecular=true`）、单边缘 Maekawa 绕射（`diffractionEnabled` / `-Dcinema.audio.diffraction=true`，运行时用 `/cinema_rir diffraction ...` 切换）、late material EQ（`lateMaterialEq`）。
- 验证：2026-12-16 完整 `test checkstyleClient checkstyleMain` BUILD SUCCESSFUL，**108 suites / 512 tests / 0 failures / 0 errors / 1 skipped**，checkstyle 通过。
- 统一高频 RIR：order 1–2 specular、RT early、order ≥3 late 合并进同一 6×N 矩阵，长度 **2.5 s**，8 带（250/500/1k/2k/4k/8k/16k/20k）；`/cinema_ir export` 输出听者位置 mono IR（48 kHz 24-bit）。
- 延迟上限：`maxDelay(order) = min(historySafe, (order + 1) · roomDiagonal / c)`；无房间盒时回退 `min(historySafe, hardCap)`。相对直达声的 `lateFloorDb` dB 门限已删除。
- 下一步：R5 收尾（见 `TODO.md`）→ R4d1 FOA/GPU Peak、完整 BTMS/UTD、early tap 完整 speaker FIR/指向性评估、离线 FDTD 10 kHz 验证（用户计划，未开始）。

## 2. 文档地图

```text
docs/
├─ README.md          本页（状态 + 总入口）
├─ TODO.md            当前待办
├─ COMMANDS.md        游戏内指令手册
├─ PLANNING.md        长期规划与决策
├─ THIRD-PARTY.md     第三方许可
├─ acoustics/         声学设计、阶段记录与历史参考（见 acoustics/README.md）
├─ design/            产品与架构设计（见 design/README.md）
├─ reviews/           代码库审查报告
├─ examples/          CUDA / 指向性 / 扬声器数据示例与工具
├─ assets/            文档截图
└─ archive/           已归档的历史文档
```

### 2.1 声学（[完整索引](acoustics/README.md)）

| 文档 | 状态 | 内容 |
| :--- | :--- | :--- |
| [acoustics/R5-ACOUSTIC-OVERHAUL.md](acoustics/R5-ACOUSTIC-OVERHAUL.md) | 进行中（当前权威） | R5：multibox ARD、RT 修正、specular、绕射、指向性、8 带、late reverb、验证日志 |
| [acoustics/ACOUSTIC-REFACTOR-PLAN.md](acoustics/ACOUSTIC-REFACTOR-PLAN.md) | R0–R4 阶段计划；§11 CUDA 优化 | 总体目标、退出标准、迁移路线 |
| [acoustics/stages/](acoustics/README.md) | 阶段记录 | R0–R4、M0、FDTD 验证等带日期记录 |
| [acoustics/ROOM-DETECTION-MULTIPLANE.md](acoustics/ROOM-DETECTION-MULTIPLANE.md) | 未解决 | 房间多平面跳变 |
| [acoustics/reference/](acoustics/reference/README.md) | 历史参考 | A1–A3 实现、混合重构 rationale、CUDA specular 对拍、外部 ARD 参考 |

### 2.2 产品与架构（[完整索引](design/README.md)）

| 文档 | 状态 | 内容 |
| :--- | :--- | :--- |
| [PLANNING.md](PLANNING.md) | 长期规划 | 项目范围、已锁定决策、长期架构 |
| [design/ARCHITECTURE.md](design/ARCHITECTURE.md) | 当前 | 客户端目录边界、线程/数据流（含 R1–R5 新增包） |
| [design/AV-RECEIVER.md](design/AV-RECEIVER.md) | 完成 | AV Receiver 设计与迁移 |
| [design/AV-RECEIVER-GUI-REFACTOR.md](design/AV-RECEIVER-GUI-REFACTOR.md) | 规划（未实现） | 接收器 GUI 重构 |
| [design/CHANNEL-LAYOUTS.md](design/CHANNEL-LAYOUTS.md) | 规划（未实现） | 可变声道布局 |
| [design/PROJECTOR-GUI.md](design/PROJECTOR-GUI.md) | 完成 | 投影仪 GUI |
| [design/CUDA-AUDIO-BACKEND.md](design/CUDA-AUDIO-BACKEND.md) | 已接入（可选，默认 CPU） | CUDA FIR backend 设计与接入状态 |

### 2.3 命令、待办、许可、审查

- [COMMANDS.md](COMMANDS.md)：游戏内命令（含 `/cinema_rir`、`/cinema_ir`、`/cinema_acoustics`）
- [TODO.md](TODO.md)：当前待办
- [THIRD-PARTY.md](THIRD-PARTY.md)：FFmpeg / OpenAL / Spinorama 许可
- [reviews/CODE-REVIEW-2026-12-15.md](reviews/CODE-REVIEW-2026-12-15.md)：代码库全量只读审查报告（按严重级别、文件/行号、修复建议）

### 2.4 示例与工具文档

- [examples/cuda_audio/README.md](examples/cuda_audio/README.md)：CUDA FIR / 光追 / specular / ARD 内核源码、PTX 生成与原型
- [examples/directivity_iir/README.md](examples/directivity_iir/README.md)：指向性 IIR 离线拟合工具
- [examples/speaker_data/README.md](examples/speaker_data/README.md)：Spinorama/ASR 扬声器数据导入与 profile 格式
- `tools/m0/`：M0/PFFDTD 的 Python 工具链
- `docs/Minecraft影院模组代码审查准备.docx`：外部代码审查准备材料（二进制附件）

### 2.5 归档（[归档索引](archive/README.md)，不再维护当前状态）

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

1. **当前状态**：`docs/README.md`、`TODO.md`；声学当前阶段以 `acoustics/R5-ACOUSTIC-OVERHAUL.md` 为准，
   `acoustics/ACOUSTIC-REFACTOR-PLAN.md` 与 `acoustics/stages/` 为阶段记录。
2. **历史细节**：`archive/` 和 `acoustics/reference/` 只用于追溯，不覆盖当前结论。
3. **代码为准**：文档与代码冲突时，以 `src/` 和测试为准，并在同一改动中修正文档。
4. **状态头**：新增/修改设计文档请在标题下写 `状态：完成/进行中/规划/已归档` 和替代文档（如有）。
5. **不要复制“当前状态”摘要**：只在 `docs/README.md` / `TODO.md` 维护，其余链接过来。
6. **登记索引**：声学文档登记 [acoustics/README.md](acoustics/README.md)；
   产品/架构文档登记 [design/README.md](design/README.md)；
   审查报告登记本页 §2.3；示例文档登记本页 §2.4；跨领域总入口同步登记本页。
7. **目录归属**：当前声学设计/计划 → `acoustics/`；带日期阶段记录/验证 → `acoustics/stages/`；
   历史 rationale/外部参考 → `acoustics/reference/`；产品与架构 → `design/`；被取代的旧文档 → `archive/`。
8. **不要写个人绝对路径/私有信息**：命令示例使用 `<...>` 占位符。

## 4. 相关入口

- 根目录 [README.md](../README.md)：项目安装/构建/运行。
- 代码：`src/client/java/com/example/cinema/client/media/audio/`。
