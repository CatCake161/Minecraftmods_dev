# R0 基线数据采集协议（大房间 / 高 RT60）


> **已归档（历史）。当前入口：[../README.md](../README.md)。**
> 本文件不再维护“当前状态”，仅用于追溯。
> 状态：**数据采集协议，不改代码/默认值**。
> 目的：在进入 R1（连续 RIR + UPOLS）之前，先量化 HANDOFF §1 登记的
> “大房间 / 高 RT60 听感不理想”，固定一个可复现的验收场景。
> 所有试听结论必须由用户在游戏内给出；本协议只规定采集项和记录格式。

## 1. 固定场景

当前基线场景（2026-12-03 实测）：

| 项 | 值 |
| :--- | :--- |
| 世界 | `spike` |
| 接收器 | `137, -55, 91` |
| 听者 eye | `(137.50, -53.60, 89.50)` |
| 房间 | `12.00 × 3.75 × 5.25 m` |
| 体积 / 表面积 | `236.3 m³` / `255.4 m²`（box） |
| RT60 L/M/H | `0.62 / 0.25 / 0.21 s` |
| 材质 | stone / fabric / porous / screen 等（见日志） |
| 扬声器 | 15 只（5.1 角色） |
| 用途 | 当前 R0 基线房间 |

> 之前 `spike` 的 `45.75 × 46.50 × 46.50 m` 立方体在 `80, -26, -112`，
> 是另一个场景，**不要与本次 R0 混用**。

**规则：R0 期间不传送、不改房间、不改 World scale、不改材质表。**
所有 A/B 必须在这同一个听位完成。

实际采集结果见 [R0-BASELINE-2026-12-03.md](../acoustics/stages/R0-BASELINE-2026-12-03.md)。

## 2. 采集命令

在游戏内、听者位置执行：

```text
/cinema_acoustics
/cinema_acoustics paths 3
/cinema_ir 5
```

说明：

- `/cinema_acoustics`：房间六面盒、体积/面积、材质、Fitzroy RT60、R/rc、
  late floor、反射延迟上限、扬声器列表、direct FIR、反射 tap 等。
- `/cinema_acoustics paths 3`：2–3 阶路径数量、最大延迟、最强增益、visits、耗时。
- `/cinema_ir 5`：5 s 监听位 IR，输出到 `run/cinema-ir/ir-*.wav`。
  必须确认接收器正在播放，否则会提示 “no active receiver”。

采集后保留：

- `run/logs/latest.log`（含全部 chat 输出）；
- `run/cinema-ir/ir-*.wav`；
- 当前 `config/cinema.json` 与 `config/cinema-acoustic-materials.json` 的副本；
- 若做 A/B，记录每次切换后的配置和听感。

## 3. A/B 项目（2026-12-03 用户决定：R0 不做）

以下内容保留为后续阶段的可选 A/B 清单；**R0 不再要求执行**。

按以下顺序做，每次只改一个开关：

1. **`lateReverb` on / off**
   - Mod Menu → Cinema → Audio → `Late reverb`。
   - 记录：几何晚场是否连续、是否有离散颗粒、低频是否变空。
2. **`scattering` on / off**
   - `/cinema_acoustics scattering on|off`；需要 `lateReverb=on` 才生效。
3. **`lateMaterialEq` on / off**
   - `/cinema_acoustics materialeq on|off`；需要 `lateReverb=on` 才生效。

每次切换后至少等 1–2 秒，让 tap/滤波器稳定，再听。

## 4. 试听素材

固定 4–6 段，R0 与后续 R1/R2 必须用同一组：

- 粉噪 / 白噪（低频与房间模态）
- 男声对白（中频定位/清晰度）
- 大提琴或低音鼓（低频衰减/驻波）
- 电影爆炸/低频冲击（headroom、限幅、低频尾）
- 室内环境声/雨声（扩散尾音连续感）
- 一段熟悉的音乐（整体音色）

记录每段的偏好（A/B/无差别）和理由，不要只记总分。

## 5. 记录表

### 5.1 房间/引擎数据

| 项 | 值 | 来源 |
| :--- | :--- | :--- |
| 世界/听位 |  | 手动 |
| 房间尺寸 (m) |  | `/cinema_acoustics size=` |
| 体积 / 表面积 |  | `boxVolume` / `boxSurface` |
| RT60 L/M/H (s) |  | `alpha ... RT60` |
| Schroeder Hz |  | `fs=` |
| R / rc |  | `late reflections ... R= ... rc=` |
| `lateFloorDb` |  | `/cinema_acoustics` 或 config |
| wet target / sourceGain |  | `target= ... sourceGain= ...` |
| reflection taps |  | 接收器日志 `N reflection taps` |
| wet points / active / ghosts |  | `wet points=` |
| direct / floor dB |  | `direct= ... floor= ...` |
| paths 2/3 数量与耗时 |  | `/cinema_acoustics paths 3` |
| CPU（Performance 页） | 可选 | 用户决定 R0 不记录 |
| IR 文件 |  | `run/cinema-ir/ir-...wav` |

### 5.2 A/B 结果（R0 跳过）

2026-12-03 用户决定 R0 不做 A/B；本表留空，供后续阶段使用。

## 6. R0 通过标准

- 场景、配置、IR、日志齐全，可被后续阶段复现；
- 房间/引擎基线数据已记录；
- 没有修改任何声学默认值；
- 用户确认“这就是 R0 的基线”；
- CPU 与 A/B 按用户决定**不要求**。

## 7. 与 R1 的关系

R0 完成后，R1 的 parity 对照就使用同一场景、同一听位、同一组素材。
如果 R0 场景最终不是真实影院，R1 只验证“卷积路径不改变声音”，
不把它当作最终影院听感结论。
