# 编译天机 9500（MT6993）NPU 版的 Gemma 4 E2B

这个分支只有编译脚本，不含方寸的代码。推送后由 GitHub Actions 自动运行：

1. 从 [litert-community/gemma-4-E2B-it-litert-lm](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm) 下载未编译的 NPU 版，并核对校验值。
2. 把文字部分里 2 位的权重换成 4 位，数值不变。联发科的编译工具处理不了 2 位的。
3. 用 Google 的 `litert-torch` 和联发科的 NeuroPilot SDK 编译文字部分。看图和语音部分保持原样，仍在 CPU 上运行。
4. 检查编译结果，作为 Artifact 上传，保留 3 天。

还没有在手机上验证过。能编译不代表回答正确，要与 CPU 版逐题对比。
