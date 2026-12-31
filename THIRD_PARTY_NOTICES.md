# 第三方组件说明

StarDash.apk 中包含以下第三方组件，它们各自遵循原有的开源许可证。本项目自身代码为 MIT 许可证（见 [LICENSE](LICENSE)）。

| 组件 | 在 App 中的位置 | 用途 | 许可证 |
|---|---|---|---|
| [ncnn](https://github.com/Tencent/ncnn) 20261020（Android 预编译版） | `lib/arm64-v8a/libncnn.so` | 侧后方来车预警的目标检测推理 | BSD 3-Clause（另含 zlib、BSD 2-Clause 等组件），全文见 [licenses/ncnn-LICENSE.txt](licenses/ncnn-LICENSE.txt) |
| [NanoDet-Plus-m 320](https://github.com/RangiLyu/nanodet) 官方权重 | `assets/nanodet.param`、`assets/nanodet.bin` | 识别行人、自行车 / 电动车、汽车等 | Apache License 2.0，Copyright 2020-2021 RangiLyu，全文见 [licenses/nanodet-LICENSE.txt](licenses/nanodet-LICENSE.txt) |
| [Frida](https://frida.re) 17.4.0 `frida-inject`（Android arm64） | `assets/frida-inject.gz` | 自包含注入器，将本项目自研的 `assets/stardash_capture.js` 注入原车 360 服务以零拷贝取流 | **wxWindows Library Licence 3.1**（基于 GNU LGPL 2.1 或更高版本，含二进制分发例外），全文见 [licenses/frida-COPYING.txt](licenses/frida-COPYING.txt) |

## 说明

- `libncnn.so` 由 `build.sh` 从 ncnn 官方 Release 下载，按 SHA-256 校验后使用，未作修改。
- NanoDet 模型：将官方发布的 `nanodet-plus-m_320.onnx` 用 pnnx 转换为 ncnn 格式（fp16 权重），未重新训练或修改网络结构。
- `assets/frida-inject.gz` 为 Frida 官方 arm64 版 `frida-inject` 可执行文件经 gzip 压缩后的副本，未修改二进制内容；其上游源码与许可证见 [frida/frida](https://github.com/frida/frida)。分发包含该二进制的 APK 时须一并保留上述许可证文本。
- `assets/stardash_capture.js` 与本项目其余 Java / C / 脚本代码均为本项目自研，不包含 Frida 上游代码。
