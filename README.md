# 方寸

在手机 NPU 上离线运行大模型的 Android 聊天应用。用 [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) 和联发科 NeuroPilot 运行 Gemma 3n E2B，不联网，内容只留在手机上。

目前只在天机 9500（MT6993）、Android 17 上测试过。

## 功能

- 文字、图片和语音提问，三者可以一起用
- 自动保存对话，可以随时接着聊，也可以搜索、改名
- 划词处理：在别的应用里选中或复制文字，直接翻译、总结或润色，见[下文](#划词处理)
- 编辑上一个问题重新回答，朗读或分享回复
- 导入多个 `.litertlm` 模型并切换；通用模型可以选 GPU 或 CPU 运行
- 对话超出上下文长度时，自动保留最近的内容继续
- 检测到模型陷入重复时自动停止

## 下载安装

1. 在 [Releases](https://github.com/Hhb97/fangcun/releases/latest) 下载 `fangcun-1.1.1.apk`（21 MB），在手机上打开安装。系统提示来源未知时，允许浏览器或文件管理器安装应用。
2. 下载模型。安装包不包含模型，要先在 Hugging Face 登录并同意 Gemma 使用条款，再下载这个文件（4.33 GB）：
   [`gemma-3n-E2B-it-int4.mediatek.mt6993.litertlm`](https://huggingface.co/google/gemma-3n-E2B-it-litert-lm)
3. 把模型文件放到手机的 Download 文件夹，打开应用，点“选择模型文件”导入。加载完成后就可以离线使用。

**手机要求**

- 天机 9500（MT6993）。其他芯片不能用上面的模型，可以导入通用版 `.litertlm` 模型，用 GPU 或 CPU 运行。
- Android 12 或更高版本，建议 16 GB 内存。只聊文字时占用约 3.5 GB，用过图片和语音后约 4.8 GB。
- 至少 5 GB 空闲空间。导入时模型会复制到应用内，完成后可以删掉 Download 里的那份。

应用没有联网权限，只在语音提问时使用麦克风，只有打开悬浮球时才需要悬浮窗权限。卸载应用会同时删除模型和对话。

安装包的 SHA-256：`80304964220a3d950fa3bf5b266d9f106d4732b126290164acad710af2969a52`

文件名里带芯片型号的是 NPU 专用模型，只能在对应的芯片上运行。

## 划词处理

1. 在别的应用里选中文字，在弹出的菜单里点“方寸”。看不到时先点菜单里的“更多”。
2. 面板会直接开始处理，上方可以切换翻译、总结和润色，下次默认用上一次选的。
3. 完成后可以复制；在输入框里选中的文字，还可以直接用译文或润色结果替换。

**选字菜单里没有方寸时**

有些应用用自己的选字菜单，里面不会出现方寸。可以先复制文字，再用下面任意一种方式：

- **悬浮球**：在方寸左上角的侧栏里打开“悬浮球”，按提示允许显示在其他应用上面。之后复制文字，点一下屏幕边上半透明的圆球。它可以拖动，3 秒不碰会折叠，只露出半个，折叠时也可以直接点。
- **控制中心**：在控制中心的编辑页面里加入“方寸”开关。之后复制文字，下拉控制中心点它。

应用只在点悬浮球或开关时读取一次剪贴板。手机重启后，要打开一次方寸，悬浮球才会重新出现。能分享文字的应用，也可以在分享列表里选“方寸”。

**说明**

- 中文译成英文，其他语言译成简体中文。
- 翻译和润色一次最多约 900 字，总结约 1400 字，太长时会提示。
- 处理结果不保存到聊天记录。

## 构建

需要 JDK 17 和 Android SDK 34。

```sh
./gradlew :app:assembleDebug
```

安装包在 `app/build/outputs/apk/debug/`。自己编译的版本签名不同，不能覆盖安装 Releases 里的版本，要先卸载。

如果 Windows 上出现 `Unable to establish loopback connection`，是因为 `TEMP` 用了 `ABCDEF~1` 这样的短路径。先指定一个正常的目录：

```powershell
$env:JAVA_TOOL_OPTIONS = "-Djdk.net.unixdomain.tmpdir=$env:USERPROFILE\.gradle"
```

## 测试

真机端到端测试会加载真实的模型，需要先导入一个 NPU 模型。安装应用和测试包后运行：

```sh
adb shell am instrument -w com.example.npuchat.test/com.example.npuchat.DeviceTest
```

加上 `-e mode images`、`-e mode voice`、`-e mode interactions`、`-e mode text` 或 `-e mode ball` 只测图片、语音、界面交互、划词处理或悬浮球。小米手机不允许应用自己从后台打开界面，运行后要手动打开应用，测试才会开始。

## 实现说明

- **版本要配套**：LiteRT-LM 0.21.0 基于 LiteRT 2.5.0，升级时要和 NPU 运行时一起换。
- **上下文是 2048**：E2B 的 NPU 版编译时固定为这个长度，填得更大不会报错，但长文字会处理到一半中断。
- **不自动回退**：选了 NPU 就只用 NPU，加载失败会直接报错，不会悄悄换成 CPU。
- **图片和语音编码在 CPU 上运行**：实测比 NPU 快，也更省内存。生成回答仍在 NPU 上。
- **整个应用只加载一份模型**：聊天页和划词面板共用。面板关闭几秒后卸载，聊天页退到后台一分钟后卸载，回来时重新加载。
- **重复惩罚设为 1.1**：NPU 后端默认总是选概率最高的词，容易复读。

依据见 [`ChatEngine.kt`](app/src/main/java/com/example/npuchat/ChatEngine.kt) 里的注释。

## 许可证

代码使用 [Apache License 2.0](LICENSE)。模型不包含在内，使用时须遵守 [Gemma 使用条款](https://ai.google.dev/gemma/terms)。
