# 方寸

在手机 NPU 上离线运行大模型的 Android 聊天应用。用 [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) 和联发科 NeuroPilot 运行 Gemma 3n E2B，也可以用 CPU 或 GPU 运行 Gemma 4 E2B。不联网，内容只留在手机上。

目前只在天机 9500（MT6993）、Android 17 上测试过。

## 功能

- 文字、图片和语音提问，三者可以一起用
- 自动保存对话，可以随时接着聊，也可以搜索、改名
- 划词处理：在别的应用里选中或复制文字，直接翻译、总结或润色，见[下文](#划词处理)
- 编辑上一个问题重新回答，朗读或分享回复
- 导入多个 `.litertlm` 模型并切换；通用模型可以选 GPU 或 CPU 运行
- 显示上下文用量，快满时自动把前面的对话压缩成摘要，聊天记录不会删除
- 检测到模型陷入重复时自动停止

## 下载安装

1. 在 [Releases](https://github.com/Hhb97/fangcun/releases/latest) 下载 `fangcun-1.2.1.apk`（21 MB），在手机上打开安装。系统提示来源未知时，允许浏览器或文件管理器安装应用。
2. 下载模型。安装包不包含模型，要先在 Hugging Face 登录并同意 Gemma 使用条款，再下载这个文件（4.33 GB）：
   [`gemma-3n-E2B-it-int4.mediatek.mt6993.litertlm`](https://huggingface.co/google/gemma-3n-E2B-it-litert-lm)
3. 把模型文件放到手机的 Download 文件夹，打开应用，点“选择模型文件”导入。加载完成后就可以离线使用。

**选哪个模型**

两个模型可以都导入，点顶部的模型名切换。下面是天机 9500 上的实测数据：

| | Gemma 3n E2B（推荐） | Gemma 4 E2B |
|---|---|---|
| 文件 | 上面的 `mt6993` 专用版，4.33 GB | [`gemma-4-E2B-it.litertlm`](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm)，2.48 GB，不用登录 |
| 运行硬件 | NPU | CPU，会话长度选 8K 以上时用 GPU |
| 生成速度 | 约 18 token/秒 | 约 12 token/秒 |
| 会话长度 | 固定 2K | 4K、8K、16K、32K 可选 |
| 内存占用（只聊文字） | 约 3.5 GB | 约 1.4 GB，32K 时约 5.4 GB |
| 更适合 | 日常聊天、翻译、润色 | 计算推理、长对话、长文字 |

**手机要求**

- 天机 9500（MT6993）。其他芯片不能用上面的模型，可以导入通用版 `.litertlm` 模型，用 GPU 或 CPU 运行。
- Android 12 或更高版本，建议 16 GB 内存。只聊文字时占用约 3.5 GB，用过图片和语音后约 4.8 GB。
- 至少 5 GB 空闲空间。导入时模型会复制到应用内，完成后可以删掉 Download 里的那份。

应用没有联网权限，只在语音提问时使用麦克风，只有打开悬浮球时才需要悬浮窗权限。卸载应用会同时删除模型和对话。

安装包的 SHA-256：`af8254930b6676251205522f66a7928df1c09a6ea4a72eedd0fa33fedfbb48c5`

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
- 用 Gemma 3n E2B 时，翻译和润色一次最多约 900 字，总结约 1400 字，太长时会提示。用 Gemma 4 E2B 时可以更长，随会话长度增加。
- 处理结果不保存到聊天记录。

## 会话长度

输入框右边的小圆环显示上下文用了多少，点一下可以查看用量、手动压缩，或者选择会话长度（只有 Gemma 4 E2B 可选）。

用到 90%，或者剩下的位置不够写回答时，会自动压缩：模型把前面的对话写成摘要，最近的对话原样保留。摘要会漏掉细节，重要的内容最好重新说一遍。

会话越长，重新打开旧对话或一次贴入长文字时等得越久。Gemma 4 E2B 在天机 9500 的 GPU 上实测：

| 会话长度 | 读入 | 等待 | 内存占用 |
|---|---|---|---|
| 8K | 约 6700 字 | 7 秒 | 2.8 GB |
| 16K | 约 1.5 万字 | 22 秒 | 3.7 GB |
| 32K | 约 3.1 万字 | 79 秒 | 5.4 GB |

第一次使用某个长度时，GPU 要先准备约 35 秒。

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

加上 `-e mode images`、`-e mode voice`、`-e mode interactions`、`-e mode text`、`-e mode ball`、`-e mode context` 或 `-e mode storage` 只测图片、语音、界面交互、划词处理、悬浮球、自动压缩或存储。再加 `-e model gemma-4` 可以指定模型。小米手机不允许应用自己从后台打开界面，运行后要手动打开应用，测试才会开始。

## 实现说明

- **版本要配套**：LiteRT-LM 0.21.0 基于 LiteRT 2.5.0，升级时要和 NPU 运行时一起换。
- **不同模型用不同参数**：Gemma 3n 要加重复惩罚，否则容易复读；Gemma 4 加了之后中文里会冒出别的文字，所以不加。设置在 [`ModelStore.kt`](app/src/main/java/com/example/npuchat/ModelStore.kt)。
- **上下文是 2048**：E2B 的 NPU 版编译时固定为这个长度，填得更大不会报错，但长文字会处理到一半中断。
- **对话存在 SQLite 里**：启动时只读标题，点开才读内容。1.2.0 及以前的 JSON 文件会在第一次打开时自动导入，原文件保留在应用私有目录；删除对话时会一起删掉。图片和语音仍是单独的文件。
- **不自动回退**：选了 NPU 就只用 NPU，加载失败会直接报错，不会悄悄换成 CPU。
- **图片和语音编码在 CPU 上运行**：实测比 NPU 快，也更省内存。生成回答仍在 NPU 上。
- **整个应用只加载一份模型**：聊天页和划词面板共用。面板关闭几秒后卸载，聊天页退到后台一分钟后卸载，回来时重新加载。
- **Gemma 3n 的重复惩罚设为 1.1**：NPU 后端默认总是选概率最高的词，容易复读。

依据见 [`ChatEngine.kt`](app/src/main/java/com/example/npuchat/ChatEngine.kt) 里的注释。

## 许可证

代码使用 [Apache License 2.0](LICENSE)。模型不包含在内，使用时须遵守 [Gemma 使用条款](https://ai.google.dev/gemma/terms)。
