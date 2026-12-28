# 编译天玑 9500（MT6993）NPU 版的 Gemma 4 E2B

这个分支只有编译脚本，不含方寸的代码。推送后由 GitHub Actions 自动运行：

1. 从 [litert-community/gemma-4-E2B-it-litert-lm](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm) 下载未编译的 NPU 版，并核对校验值。
2. 把文字部分里 2 位的权重换成 4 位，数值不变。联发科的编译工具处理不了 2 位的。
3. 用 Google 的 `litert-torch` 和联发科的 NeuroPilot SDK 编译文字部分。看图和语音部分不编译。
4. 检查编译结果，作为 Artifact 上传，保留 3 天。

## 图片和语音

源文件里的图片和语音编码器是 16 位整数的，适合 NPU，在 CPU 上很慢：看一张图 90 秒都没有结果。要用图片和语音，就换成通用版里的编码器，不用重新编译：

```sh
pip install flatbuffers
python merge.py gemma-4-E2B-it_MediaTek_MT6993.litertlm gemma-4-E2B-it.litertlm gemma-4-E2B-it.mediatek.mt6993.litertlm
```

第二个文件是同一个仓库里的通用版。需要 Python 3.11 以上，Windows 上也能运行。

## 实测

红米 K90 Max（天玑 9500，Android 17），LiteRT-LM 0.21.0，拼接后的文件，与通用版在 CPU 上交替测试：

| | NPU | CPU |
|---|---|---|
| 生成速度（token/秒） | 15.3～17.2 | 13.3～14.4 |
| 短问题首字（秒） | 0.3 | 1.1 |
| 读八百字后的首字（秒） | 1.3 | 3.1 |

- 加载前要设置 `ExperimentalFlags.enableNeonForNpuGreedySampling = true`，否则每秒只有 10～12 个 token。
- 上下文固定为 4096。
- 14 道短题的回答质量与 CPU 版没有明显差别；68 句手机指令的工具调用对了 66 句，CPU 版全对。
- 只在这一台手机上测过。
