# M0：PFFDTD 离线波动验证

> 状态：**工具链已就绪；数值/流程验证完成（见 [M0-VALIDATION-2026-12-03.md](M0-VALIDATION-2026-12-03.md)），真实影厅听感验收待做**。
> 依据：[WAVE-HYBRID-REFACTOR-SUMMARY.md](../reference/WAVE-HYBRID-REFACTOR-SUMMARY.md) 的 M0 阶段
> （“导出真实影厅体素，用开源 PFFDTD 离线跑 0–2 kHz 波动 IR，拼高频试听”，0.5–1 天）。
> 本文只描述 M0 的离线验证流程；不改变任何生产播放路径。

## 1. M0 要回答什么

只回答一个问题：

**把当前影厅的低中频换成真正的波动解之后，听感是否明显更接近“真实房间”，
并且值得为它承担后续 FDTD/ARD 的实现成本？**

M0 **不**回答：

- 实时性能（离线跑，不要求实时）；
- 高频光追/绕射是否正确（高频仍用当前引擎的实测 IR）；
- 最终架构一定选 FDTD 还是 GPU-ARD（M0 只验证低中频波动是否值得做）。

M0 的判定标准来自讨论记录：**先确认“这就是真实房间”，再动主代码**。

## 2. 工具链

| 组件 | 位置 | 作用 |
| :--- | :--- | :--- |
| `/cinema_m0 export [name] [margin]` | `ClientM0Command` / `M0SceneExporter` | 在游戏内把当前房间导出为可复现的 bundle |
| `/cinema_ir [seconds]` | `ClientIrCommand` | 用 OpenAL Soft loopback 测当前引擎的听者位置 IR（高频参考） |
| `/cinema_ir export` | `ClientIrCommand` / `LoopbackIrEngine` | 输出听者位置 mono IR；包含 R1 direct / R2 late / R3 low / R4–R5 8 带 |
| `PffdtdModelBuilder` | `client/.../audio/m0/` | 体素 → PFFDTD 三角面模型（只导出固/空界面，法线朝空气） |
| `tools/m0/m0_pffdtd.py` | 仓库 | 生成 11 倍频程材料 `.h5`、调用 `sim_setup`、打印引擎/后处理命令 |
| `tools/m0/assemble.py` | 仓库 | LR4 分频、起点对齐、电平/极性匹配、生成 A/B 试听文件 |
| `tools/m0/patch_pffdtd.py` | 仓库 | PFFDTD 2021 代码的 NumPy / Windows 共享内存兼容补丁 |
| `tools/m0/setup_pffdtd_windows.ps1` | 仓库 | 原生 Windows 一键环境（conda + PFFDTD + 补丁 + 冒烟测试） |

生产代码只新增了一个客户端调试命令和一个只读导出器；音频引擎、RT、DSP 均未改动。

## 3. 前置条件

- 一台 Linux（或 WSL2）机器，装好 CUDA 驱动与 CUDA Toolkit；
- 克隆并编译 PFFDTD（<https://github.com/bsxfun/pffdtd>）：
  ```bash
  git clone https://github.com/bsxfun/pffdtd.git
  cd pffdtd/c_cuda && make all
  ```
- PFFDTD 的 Python 环境（conda 推荐）：
  ```bash
  conda env create -f pffdtd/python/conda_pffdtd.yml
  conda activate pffdtd
  ```
- 至少 16 GB 显存更稳妥；M0 默认参数在 8–12 GB 卡上通常可跑。
- 游戏侧：站在影厅听者位置、接收器正在播放（保证扬声器已配对）、
  声学世界尺度与最终验收一致（`scale` 默认 1.00 m/block）。

### 3.1 Windows 11 + NVIDIA 快速路径

如果机器是 Windows 11 + NVIDIA 显卡，用 WSL2 跑 PFFDTD：

1. **管理员 PowerShell** 运行一次（会要求重启）：
   ```powershell
   powershell -ExecutionPolicy Bypass -File tools\m0\wsl_install.ps1
   ```
   等价于 `wsl --install -d Ubuntu-24.04` + 启用 WSL/VMP。
2. 重启后打开 Ubuntu，创建 Linux 用户。
3. 在 Ubuntu 里运行一次初始化（自动装 CUDA、编译 PFFDTD、建 Python 环境）：
   ```bash
   cd "/mnt/c/Users/<you>/.../Minecraftmods_dev"
   bash tools/m0/setup_pffdtd.sh
   ```
4. 验证：
   ```bash
   nvidia-smi
   nvcc --version
   ~/pffdtd/c_cuda/fdtd_main_gpu_single.x
   ```

PFFDTD 2021 年代的 Python 代码还用了 `np.float_` / `np.float` / `np.bool8`，
新版 NumPy 已删除；脚本会做机械替换，并固定 `numpy==1.26.4` 及配套
scipy/numba/h5py，不要手动升级到 NumPy 2。

脚本会自动检测 `compute_cap` 并改写 PFFDTD Makefile。原因：PFFDTD 自带
`-arch=sm_35`，CUDA 12/13 已不支持；RTX 50 系是 `sm_120`，不改会直接编译失败。
脚本默认安装 CUDA 12.8（对 PFFDTD 这种 2021 年代码更稳），
12.8 同样支持 `sm_120`；装不上时才回退 13.0。

8 GB 显存的机器建议 M0 先跑 `--fmax 800 --ppw 5`、房间体积不要超过
约 30×10×30 m；需要更高频率时先降到 `--fmax 600` 或改用 CPU 引擎。

### 3.2 原生 Windows（不装 Linux，CPU）

如果不想装 WSL，也可以直接用 PFFDTD 的 Python/numba 引擎。它不需要
CUDA Toolkit，但只支持 Cartesian/CCP 网格，速度取决于 CPU：

1. 普通 PowerShell（不用管理员）运行一次：
   ```powershell
   powershell -ExecutionPolicy Bypass -File tools\m0\setup_pffdtd_windows.ps1
   ```
   脚本会创建 conda 环境 `pffdtd`、克隆 PFFDTD、应用 NumPy/Windows
   shared-memory 补丁，并跑冒烟测试。

2. 之后**始终通过 `conda run -n pffdtd` 运行**，不要直接调用
   `envs\pffdtd\python.exe`：conda 环境还需要 `Library\bin` 里的
   BLAS/OpenMP DLL，否则 `numpy` 矩阵乘法会以 `0xc06d007f` 崩溃。

3. 生成 setup 并跑 CPU 引擎：
   ```powershell
   conda run -n pffdtd python tools\m0\m0_pffdtd.py `
       --bundle <bundle> --pffdtd "$env:USERPROFILE\pffdtd" `
       --engine cpu-python --fmax 500 --ppw 6 --duration 2.0 --nprocs 1
   ```
   然后运行脚本打印的 `fdtd.sim_fdtd` 与 `fdtd.process_outputs` 命令。

本机实测（Ryzen 9 8945HX，8 threads，12×6×12 m，Cartesian PPW 6）：
405k 网格、0.5 s 仿真约 **11 s**（含 numba JIT 首次编译）。
按这个吞吐粗估 24×9×24 m 房间：

| 参数 | 网格（约） | 2.5 s 仿真耗时 |
| :--- | ---: | ---: |
| 400 Hz / PPW 6 | 2.1 M | ~3 min |
| 500 Hz / PPW 6 | 3.4 M | ~6 min |
| 600 Hz / PPW 6 | 5.0 M | ~12 min |
| 800 Hz / PPW 6 | 9.0 M | ~30–40 min |
| 800 Hz / PPW 7 | 12 M | ~1–1.5 h |

适合先跑 `--fmax 400–600` 的“低频是否值得”验证；要跑 800 Hz 以上并快速
迭代，还是 WSL + GPU 更合适。CPU 路径的 `Nprocs` 固定为 1，避免 Windows
多进程共享内存问题；voxelization 会慢一些，但 FDTD 本身仍是多线程。

## 4. 游戏内导出

### 4.1 高频参考

在听者位置执行：

```text
/cinema_ir 3
```

输出在 `<game>/cinema-ir/ir-YYYYMMDD-HHMMSS.wav`（mono 48 kHz）。
这是**当前引擎**的完整 IR，包含直达、早反射、离散晚场；M0 只取它的
`fc` 以上部分。

### 4.2 房间 bundle

同一位置执行：

```text
/cinema_m0 export room
```

可选第二个参数是名字，第三个是体素外扩边距（默认 8，范围 0–32）：

```text
/cinema_m0 export hall 12
```

输出：

```text
<game>/cinema-m0/room-YYYYMMDD-HHMMSS/
├─ README.txt
├─ voxels.bin
├─ scene.json
└─ pffdtd/
   ├─ model.json
   └─ materials.json
```

导出器会：

1. 以听者 + **当前接收器附近（32 m 内）的已分配扬声器**为范围，外扩 `margin`
   个方块；**不使用检测房间盒**（多平面房间的检测盒不稳定，见
   [ROOM-DETECTION-MULTIPLANE.md](../ROOM-DETECTION-MULTIPLANE.md)）；
2. 用与 RT 相同的 `AcousticVoxelGrid` 规则把方块标为固/空；
3. 只导出与听者空气连通区相邻的固/空界面（6 邻域 flood fill）；
   M0 把 `screen` 视为声学透明，清掉 screen 体素，让屏幕后的前置扬声器
   与主房间连通；孤立空腔、外部空气和其他房间不进入模型；
4. 把 `AcousticMaterial` 的 low/mid/high 展开成 PFFDTD 的 11 个倍频程
   （low ≤ 250 Hz，mid = 500/1k，high ≥ 2k，与 `AUDIO-ACOUSTICS.md` 的
   125/250、500/1k、2k/4k 定义一致）；
5. 写入 `voxels.bin` 作为可复现的原始快照，后续 ARD/FDTD 都能复用。

> `margin` 默认 8，用于把墙体本身包进来；如果房间墙离扬声器/听者更远，
> 需要手动加大（最大 32）。网格边界外一律当作固体，因此不会在导出盒边缘
> 开出额外洞口。M0 以体素快照为几何真值，`scene.json` 里的 room 数据只作诊断。

## 5. 在 PFFDTD 机器上准备

把整个 bundle 和 `cinema-ir/*.wav` 拷到 Linux 机器，然后：

```bash
export PFFDTD_HOME=~/src/pffdtd
conda activate pffdtd
python3 tools/m0/m0_pffdtd.py \
    --bundle /data/m0/room-20261203-120000 \
    --fmax 800 --ppw 5 --duration 2.5
```

脚本会：

1. 校验 `scene.json` / `model.json` / `materials.json`；
2. 估算步长、网格尺寸和显存；
3. 为每个用到的材质生成 `materials/<name>.h5`
   （`fit_to_Sabs_oct_11`，PFFDTD 自带拟合）；
4. 调用 `sim_setup`，把 `.h5` 写到 `sim/src1/`；
5. 打印引擎和后处理命令，并写 `pffdtd/run-info.json`。

常用参数：

| 参数 | 默认 | 说明 |
| :--- | :--- | :--- |
| `--fmax` | 800 Hz | 波动上限；M0 的 `fc` 应 ≤ 它 |
| `--ppw` | 5（CUDA）/ 7（CPU） | FCC 用 5；Cartesian 建议 6–10.5 |
| `--duration` | 2.5 s | 覆盖 RT60 + 尾音；大影厅可加到 3.5 |
| `--source` | 1 | `model.json` 里的 1-based 声源序号（角色顺序） |
| `--engine` | `cuda` | `cpu-python` 使用原生 Windows 可跑的 numba 引擎 |
| `--nprocs` | CUDA 自动 / CPU 1 | voxelizer 进程数；CPU 路径保持 1 |
| `--threads` | CPU 核数-2 | `cpu-python` 的 numba 线程数（本机 8 左右最好） |
| `--force` | 关 | 覆盖已存在的 `materials/*.h5` 与 `sim/srcN` |

只看计划、不写文件：

```bash
python3 tools/m0/m0_pffdtd.py --bundle ... --dry-run
```

### 5.1 源序号

`model.json` 的 sources 顺序是 `FL, FR, FC, LFE, BL, BR` 中实际存在的角色。
脚本会打印 `#1 FL xyz=[...]`。M0 建议至少跑 `FL` 或 `FC` 一个源；
要听 5.1 全貌时对每个源各跑一次，再用多通道 RIR 拼。

### 5.2 资源估算

以 24×9×24 m 影厅、20 °C 为例（`c ≈ 343 m/s`）：

| fmax | PPW | 步长 | 网格（约） | 单元数 | 粗略显存* |
| ---: | ---: | ---: | :--- | ---: | ---: |
| 600 Hz | 5 | 114 mm | 217×86×217 | 4.0 M | < 0.1 GB |
| 800 Hz | 5 | 86 mm | 287×112×287 | 9.2 M | ~0.15 GB |
| 1000 Hz | 5 | 69 mm | 357×138×357 | 17.6 M | ~0.3 GB |
| 800 Hz | 10.5（Cartesian） | 41 mm | 594×228×594 | 80 M | ~1.3 GB |

\* 脚本按 16 B/单元粗估；PFFDTD 实际占用还受边界节点、压缩和精度影响。
显存不是主要瓶颈，**体素化 CPU 时间**和**后处理**通常更久。

> `fc` 建议先取 600–800 Hz。1 kHz 以上 PFFDTD 需要更高 PPW，
> 而 M0 的目的只是验证“低频波动是否值得”，不需要一开始就冲到 1.5 kHz。

## 6. 跑仿真与后处理

脚本会打印类似：

```bash
cd /data/m0/room-.../sim/src1 && ~/src/pffdtd/c_cuda/fdtd_main_gpu_single.x
```

跑完后，在 PFFDTD 的 Python 目录执行（脚本会按参数生成完整命令）：

```bash
cd "$PFFDTD_HOME/python"
python -m fdtd.process_outputs \
    --data_dir=/data/m0/room-.../sim/src1 \
    --fcut_lowpass 800 --N_order_lowpass 8 --symmetric_lowpass \
    --fcut_lowcut 10 --N_order_lowcut 4 \
    --air_abs_filter stokes --save_wav
```

得到：

```text
sim/src1/R001_out_normalised.wav   # 峰归一化，用于拼装
sim/src1/R001_out_native.wav       # 原始幅度，用于核对绝对电平
```

`process_outputs` 默认重采样到 48 kHz，并做低切/低通/空气吸收。

## 7. 拼高频并生成试听

```bash
python3 tools/m0/assemble.py \
    --bundle /data/m0/room-... \
    --fdtd /data/m0/room-.../sim/src1/R001_out_normalised.wav \
    --measured "/path/to/cinema-ir/ir-20261203-115500.wav" \
    --fc 800
```

默认输出到 `<bundle>/hybrid/`：

| 文件 | 内容 |
| :--- | :--- |
| `m0_fdtd_low.wav` | 波动低频（LR 低通），float32 |
| `m0_hf_high.wav` | 实测高频（LR 高通 + 电平/极性匹配），float32 |
| `m0_hybrid.wav` | 两者相加，峰值归一到 -1 dBFS，float32 |
| `ab_measured.wav` | 8 s 对数扫频卷积“当前引擎 IR”，PCM16 |
| `ab_hybrid.wav` | 同一扫频卷积 hybrid，PCM16 |
| `m0_report.json` | 起点、位移、增益、极性、1/3 倍频程电平 |

拼装逻辑：

1. **LR 分频**：默认 LR4（两级 2 阶 Butterworth 级联，24 dB/oct）；
   `--lr-order 8` 使用 LR8（两级 4 阶 Butterworth 级联，48 dB/oct），
   仅作对照；最终 M0 使用 LR4；
   在 `fc` 处各 -6 dB，同相相加为平坦幅度；
2. **时间对齐**：在主能量包络上找第一个“连续 2 ms 高于 -30 dB”的直达声起点，
   用两侧起点差平移高频分支（可用 `--shift-ms` 覆盖）；同时报告前 300 ms
   包络互相关给出的位移作为交叉检查，两者差超过 10 ms 时给出 warning；
3. **电平匹配**：默认 `--calibrate low`，在 `[0.3fc, 0.9fc]`、直达后
   `--match-window-ms`（默认 100 ms）窗口内比较 RMS，把 **FDTD 低频**缩放到
   实测低频，保留当前引擎的高频电平；`--calibrate high` 是旧行为（把高频
   放大到 FDTD 低频），`--gain-db` 可手动覆盖被校准分支；
   可选 `--speaker-lf <wav>` 先把扬声器 LF FIR 卷到 FDTD 低频（默认自动尝试
   `bundle/speaker_lf/fl_lf_fir.wav`）；
4. **极性**：同窗口内点积为负时翻转高频；
5. **A/B**：两个文件使用同一归一化系数，比较的是音色/空间感，不是音量。

报告里出现以下 warning 时先不要听：

- `level match exceeds +/-12 dB`：检查扬声器电平、IR 是否被限幅；
- `onset shift exceeds 50 ms`：确认两个文件都是完整 IR；
- `fc > 1 kHz`：提高 `--ppw` 或降低 `fc`。

## 8. 试听协议

目标不是“哪个更好听”，而是“低频是否更像真实房间”。建议：

1. 用 `ab_measured.wav`（A = 当前引擎）与 `ab_hybrid.wav`（B = 波动低频）
   做**盲听**：文件名先随机化，或让另一个人切换；
2. 至少 6 段素材：粉噪、男声、大提琴/低音鼓、电影爆炸、对白、室内环境声；
3. 每段至少切换 10 次，每次只回答四个问题：
   - 低频是否有更真实的驻波/模态支撑，而不是一片“糊”或“轰”？
   - 晚场是否仍有离散抽头的颗粒/金属味？
   - `fc` 附近是否听到接缝、凹陷或“低音绕过来、高音断崖”？
   - 整体是否更像“同一个房间”，而不是两套系统叠在一起？
4. 记录每个问题的偏好与置信度；不要只记总分。

### 8.1 判定规则

| 结果 | 动作 |
| :--- | :--- |
| ≥ 2 名听者、≥ 3/4 问题稳定偏好 B，且无人报告明显接缝 | **M0 通过**，进入 M1（UPOLS + LR4 底座） |
| 低频更好但 `fc` 接缝明显 | 先修拼装（电平/相位/延时），必要时把 `fc` 降到 500–600 Hz 重试 |
| 低频与当前引擎无差别 | 检查 FDTD 是否真的在跑（房间模态、RT60）、`fc` 是否太低、房间是否过阻尼 |
| 低频更差（轰、共振、NaN 尾音） | 记录房间/材质/边界组合，转 M2 前先修阻抗与 CFL |

### 8.2 通过后仍要保留的证据

- bundle 目录（`voxels.bin` + `scene.json` + `model.json`）；
- `run-info.json`（fmax/PPW/source/duration）；
- `m0_report.json` 与 6 段 A/B 文件；
- 听者人数、盲听结果、接缝描述。

这些会直接复用到 M1/M2 的回归对比，不能只留在聊天记录里。

## 9. 已知限制

1. **点声源**：PFFDTD 的源是全向点源，M0 不验证扬声器指向性；
   高频段仍由当前引擎的实测 IR 提供。
2. **三带 → 十一倍频程**：low/mid/high 是工程估计，展开是分段常数；
   M0 只验证趋势，不验证绝对吸声精度。
3. **体素阶梯**：`AcousticVoxelGrid` 把一个方块整体标为固/空，
   楼梯/半砖会变成整块；PFFDTD 自带阶梯面积修正，但几何仍比真实方块粗。
4. **单接收点**：M0 只导出听者一个点；多座位/头部转动需要后续多接收点。
5. **房间外空气**：导出盒按 `margin`（默认 8）外扩，墙外可能有一圈小空气腔；
   它与房间被实心墙隔开，不影响主房间，但会浪费少量单元。
6. **忽略家具**：扬声器/座椅/投影仪/接收器按 `isIgnoredObstacle` 视为空气；
   这与当前 RT 网格一致，但不是物理上的座椅吸声。
7. **PFFDTD 频率上限**：`fc` 以上不参与拼接；不要把 FDTD 输出直接当全频 IR。
8. **CPU 引擎**：`--engine cpu-python` 只支持 Cartesian/CCP、float64、无 GPU；
   `Nprocs=1` 以避免 Windows 共享内存问题，voxelization 是单线程。800 Hz 以上
   会明显变慢，适合先做 400–600 Hz 的定性验证。

## 10. 故障排查

| 现象 | 处理 |
| :--- | :--- |
| `not a PFFDTD checkout` | `--pffdtd` 指向含 `python/sim_setup.py` 的仓库根目录 |
| `cannot import PFFDTD material tools` | 在 PFFDTD 的 conda 环境里运行，确认 `numpy/scipy/h5py` |
| `check_for_clashes` 报源/接收点碰壁 | 扬声器或听者太贴近墙体；在游戏里挪一格重新导出 |
| 仿真 NaN / 发散 | 降低 `--fmax` 或提高 `--ppw`；检查是否有极薄/悬空体素 |
| 显存不足 | 降低 `--fmax`、缩短 `--duration`、缩小 `margin` 或换大卡 |
| 拼装后低频消失 | 检查 `--fc` 是否高于 FDTD 实际有效上限；看 `m0_report.json` 的 1/3 倍频程 |
| A/B 音量差很大 | 不要手动调播放器；两者已同系数归一化，差异应来自音色 |

## 11. 与后续阶段的关系

- **M0 通过** → M1：把 `UPOLS` 分区卷积和 LR4 做成生产底座，
  低中频求解器先接 FDTD 的离线 RIR，前台只做卷积；
- **M1 通过** → M2：把 FDTD 搬进 CUDA 实时/准实时；
- **M3**：修高频光追 + 棱边绕射 + 分频缝合；
- **M4（可选）**：GPU-ARD 替换 FDTD，把波动上限推到 1.5–2.5 kHz。

M0 的 bundle 格式（`voxels.bin` + `scene.json`）是这几个阶段共同的输入，
所以即使最终不做 FDTD，这份导出器仍然可复用于 ARD 和离线回归。

## 12. 附录：文件格式

### 12.1 `voxels.bin`（小端）

```text
0   char[4]  "CM0V"
4   int32    version = 1
8   int32    sizeX, sizeY, sizeZ
20  int32    originX, originY, originZ   (方块坐标)
32  float32  metersPerBlock
36  int32    materialCount
40  materialCount × (int16 utf8Length + utf8Bytes)
... cellCount × int16 materialId          (-1 = 空气)
```

单元顺序与 `AcousticVoxelGrid` 一致：

```text
index = (z * sizeY + y) * sizeX + x
```

### 12.2 `scene.json`

- `metersPerBlock`：方块→米；
- `grid.originBlocks` / `grid.size`：体素盒；
- `listener.eyeBlocks` / `look` / `up`：听者；
- `room`：检测房间盒、RT60、Schroeder 频率；
- `speakers[]`：角色、声道、类型、位置、朝向、电平、profile；
- `materials[]`：名字、low/mid/high、三带散射、是否进入网格。

所有 `*Blocks` 字段都是 Minecraft 方块坐标；`pffdtd/model.json` 与 `.h5`
使用米。

### 12.3 `pffdtd/model.json`

与 PFFDTD 的 SketchUp 导出同构：

```json
{
  "mats_hash": {
    "stone": { "pts": [[x, y, z], ...], "tris": [[i, j, k], ...] }
  },
  "sources":   [ { "xyz": [x, y, z], "name": "FL" } ],
  "receivers": [ { "xyz": [x, y, z], "name": "listener" } ]
}
```

法线方向 = 固体指向空气；同一材质的相邻面共享顶点。
