# 方寸

在手机 NPU 上离线运行大模型的 Android 聊天应用。用 [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) 和联发科 NeuroPilot 运行 Gemma 3n E2B，不联网，内容只留在手机上。

目前只在天机 9500（MT6993）、Android 17 上测试过。

## 功能

- 文字、图片和语音提问，三者可以一起用
- 自动保存对话，可以随时接着聊，也可以搜索、改名
- 编辑上一个问题重新回答，朗读或分享回复
- 导入多个 `.litertlm` 模型并切换；通用模型可以选 GPU 或 CPU 运行
- 对话超出上下文长度时，自动保留最近的内容继续
- 检测到模型陷入重复时自动停止

## 安装模型

仓库不包含模型。先在 Hugging Face 同意 Gemma 使用条款，再下载这个文件（4.33 GB）：

[`gemma-3n-E2B-it-int4.mediatek.mt6993.litertlm`](https://huggingface.co/google/gemma-3n-E2B-it-litert-lm)

把文件放到手机的 Download 文件夹，打开应用后点“选择模型文件”导入。

文件名里带芯片型号的是 NPU 专用模型，只能在对应的芯片上运行。

## 构建

需要 JDK 17 和 Android SDK 34。

```sh
./gradlew :app:assembleDebug
```

安装包在 `app/build/outputs/apk/debug/`。

如果 Windows 上出现 `Unable to establish loopback connection`，是因为 `TEMP` 用了 `ABCDEF~1` 这样的短路径。先指定一个正常的目录：

```powershell
$env:JAVA_TOOL_OPTIONS = "-Djdk.net.unixdomain.tmpdir=$env:USERPROFILE\.gradle"
```

## 测试

真机端到端测试会加载真实的模型，需要先导入一个 NPU 模型。安装应用和测试包后运行：

```sh
adb shell am instrument -w com.example.npuchat.test/com.example.npuchat.DeviceTest
```

加上 `-e mode images`、`-e mode voice` 或 `-e mode interactions` 只测图片、语音或界面交互。小米手机不允许应用自己从后台打开界面，运行后要手动打开应用，测试才会开始。

## 实现说明

- **版本要配套**：LiteRT-LM 0.21.0 基于 LiteRT 2.5.0，升级时要和 NPU 运行时一起换。
- **不自动回退**：选了 NPU 就只用 NPU，加载失败会直接报错，不会悄悄换成 CPU。
- **图片和语音编码在 CPU 上运行**：实测比 NPU 快，也更省内存。生成回答仍在 NPU 上。
- **重复惩罚设为 1.1**：NPU 后端默认总是选概率最高的词，容易复读。

依据见 [`ChatEngine.kt`](app/src/main/java/com/example/npuchat/ChatEngine.kt) 里的注释。

## 许可证

代码使用 [Apache License 2.0](LICENSE)。模型不包含在内，使用时须遵守 [Gemma 使用条款](https://ai.google.dev/gemma/terms)。
