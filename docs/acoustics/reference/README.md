# 参考文档

> 这些文档是历史实现细节、设计 rationale 或研究记录；**不是当前状态**。
> 当前入口：[../../README.md](../../README.md)。
>
> 最后审查/更新：2026-12-15。

| 文档 | 说明 |
| :--- | :--- |
| [AUDIO-ACOUSTICS.md](AUDIO-ACOUSTICS.md) | A1–A3 声学实现：房间、直达、反射、散射、材质、OpenAL 预算 |
| [WAVE-HYBRID-REFACTOR-SUMMARY.md](WAVE-HYBRID-REFACTOR-SUMMARY.md) | 波浪 + 几何混合重构的物理/架构 rationale |
| [CUDA-SPECULAR-SOLVER.md](CUDA-SPECULAR-SOLVER.md) | GPU 镜面求解器早期设计与对拍；现由 `CudaSpecularPath` 接入（opt-in，order 1–3），当前状态见 R5 §5 |
| [DIRECTIVITY-IIR-BUDGET.md](DIRECTIVITY-IIR-BUDGET.md) | 指向性 IIR 的 biquad 预算研究 |
| [LATE-PATH-SOLVER-PERFORMANCE.md](LATE-PATH-SOLVER-PERFORMANCE.md) | late path 求解器性能分析 |
| [EXTERNAL-ARD-REFERENCES.md](EXTERNAL-ARD-REFERENCES.md) | 外部 ARD / multibox 资料、许可证与复用边界 |
