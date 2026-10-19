# SuiShen 随身

一款把大模型**完全跑在手机本地**的安卓助手:模型可以打开应用、读取屏幕、点击、输入、
调音量、发短信、记住你说过的话。没有服务器、没有 API Key、没有账号,数据不出手机。

它是能真正装到手机上用的 APK,不是演示:基于 llama.cpp,可以加载任意 GGUF 模型,
内置一个 219 MB 的小模型(装完就能用),并且自带一套"上机自检",在你的手机上告诉你
整条链路哪一步坏了。

实测设备 **moto g67 power 5G**(Android 15,8 核:4×1.95 GHz + 4×2.40 GHz),
2026-10-18(12 GB 内存),使用内置 350M 模型:

```text
模型加载          264 ms
解码速度          43.5 tokens/s      (关掉语法约束)
端到端            19.3 tokens/s      (打开语法约束,也就是智能体模式)
一轮完整往返      约 20 秒           (理解请求 → 调用工具 → 回答)
自检结果          没有失败项,1 条警告
```

[English README](README.md)

| 对话 | 模型 | 控制 |
| --- | --- | --- |
| ![对话](docs/screenshots/chat.png) | ![模型](docs/screenshots/models.png) | ![控制](docs/screenshots/control.png) |


## 为什么做这个

市面上的"手机端大模型"基本两类:云 API 的壳,或者只能出字、什么也干不了的
llama.cpp 移植。SuiShen 是第二类,再加上真正有用的那部分:用语法约束的 JSON
工具协议、37 个手机能力,以及"只是跑个模型"的教程都会跳过的那些安卓系统
plumbing(无障碍服务、前台服务、通知监听)。

它同时对自己的短板很诚实:见 [小模型到底差在哪](#小模型到底差在哪)。

## 构建与安装

需要 **Android 9 及以上、arm64-v8a** 的手机(2019 年之后的手机基本都是),一台
Mac 或 Linux,以及约 3 GB 空闲磁盘。

```bash
git clone <本仓库> && cd SuiShen
scripts/setup_llama.sh      # 按锁定的版本号拉取 llama.cpp
scripts/fetch_model.sh      # 下载内置 GGUF 到 assets/
scripts/build.sh            # 构建 APK
scripts/install.sh          # 安装,并恢复"重装会被清掉"的那些授权
```

`scripts/selftest.sh`(或"控制"页里的**运行自检**)会输出这样的报告,来自上面那台真机:

```text
[PASS] 3. model
       loaded in 264 ms
       desc=lfm2 350M Q4_K - Medium  ctx=4096/128000  vocab=65536
[PASS] 3b. cpu / thread plan
       cpus=8 allowed=0-6 (7 usable)
       engine threads: 3  (pinned to the fast cores)
[PASS] 5. decode speed, no grammar
       40 tokens | decode 920 ms (43.48 tok/s) | sample 23 ms | prefill 682 ms
[PASS] 7. tool execution
       7 tools, 0 failed
RESULT: no failures, 1 warning(s), 0 skipped.
```

### 然后给它四个权限

第一个不给,应用基本没用;其余不给也能用:

1. **无障碍**:设置 → 无障碍 → 已下载的应用 → SuiShen（随身）。屏幕读取、点击、输入
   全靠它。安卓不允许应用自己开这个权限,测试时直接用 `scripts/install.sh`,它替你开好。
2. **通知使用权**:只有要用 `notifications_list` 时才需要。
3. **无限制电池**:避免长时间生成被中途冻结。
4. **显示在其他应用上层**:只有悬浮气泡需要。

设置页每一项都有跳转按钮,"控制"页会显示当前哪些真的生效了。

## 四个页面

| 页面 | 内容 |
| --- | --- |
| **对话** | 和模型说话。工具调用、模型的思考、执行结果都就地展示,可展开。装了"听觉/视觉"模型后,麦克风和看图按钮都在本机跑,不再经过系统语音识别。 |
| **模型** | 内置模型、精选列表、ModelScope 与 HF 镜像的搜索、"听与看"模型,以及你指定的任意 GGUF(链接或手机里已有的文件)。 |
| **控制** | 无障碍服务与通知监听的实时状态、完整工具清单、自检入口、日志。 |
| **设置** | 上下文长度、线程数、采样参数、智能体步数上限、是否允许打电话/发短信、记忆、日志。 |

一共 **40 个工具**:`ui_dump`、`tap`、`long_press`、`swipe`、`type_text`、`press`、
`launch_app`、`app_list`、`current_app`、`open_url`、`search_web`、`device_info`、
`set_volume`、`set_brightness`、`set_ringer`、`set_torch`、`set_alarm`、`set_timer`、
`clipboard_get/set`、`location`、`time_now`、`notifications_list`、`send_sms`、`call`、
`contacts_search`、`remember`/`recall`/`forget` 等。逐个说明见 [docs/TOOLS.md](docs/TOOLS.md)
(文件里是英文)。

## 搜索模型库

"模型"页能搜两个站,都不用登录:

| 站点 | 请求 |
| --- | --- |
| 魔搭 ModelScope | `GET /openapi/v1/models?search=&sort=&page_size=` |
| HF 镜像 | `GET /api/models?search=&filter=gguf&sort=` |

可按下载量、点赞、更新时间、名称排序;"只看 GGUF"会藏掉没有 `.gguf` 的仓库(HF 那边
直接请求 `gguf` 标签,魔搭这边按名称和标签在本地过滤)。点一个仓库会列出它所有的
`.gguf`,带真实体积、按大小从小到大,并把 `mmproj` 标成附件(它不是能单独跑的模型)。
点文件就交给目录页那套可断点续传的下载器,先后备是魔搭,再是 HF 镜像。

两条是试出来的、不是看文档看来的:魔搭的参数是 `search=`(写成 `query=`、`name=`、
`keyword=` 都会被静默忽略,接口直接把整个模型库按默认顺序倒给你),`direction=` 也不
起作用,所以所有排序都是倒序;仓库自报的 `file_size` 是整个仓库(含所有量化文件),所以
体积一律取自文件列表。

不点搜索就不会联网,而且只连你选的那一个站。

## 听与看

语音和图片由本地模型处理,不走系统语音服务:麦克风用 `AudioRecord` 录 PCM,音频编码器
把它变成 token,模型再写出它听到的话。看图按钮对像素做同样的事。两个模型都是可选的、
按需下载、只在使用时装进内存。

| 槽位 | 模型 | 发布 | 体积 | 这台手机实测 |
| --- | --- | --- | --- | --- |
| 耳朵 | Gemma 4 E2B(Q4_0 + Q8 音频编码器) | 2026-04 | 3.40 GB | 4.1 秒中文语音 → 文字 **14.7 秒**(编码 13.2 s,生成 12 token) |
| 耳朵(只英文) | LFM2.5-Audio 1.5B(Q4_0) | 2026-01 | 916 MB | 笔记本上整句 2.4 秒;中文会被写成拼音 |
| 眼睛 | Qwen3.5 0.8B + 205 MB 视觉编码器 | 2026-03 | 737 MB | 读一张 720x1280 截图 **46 秒**(编码 42.8 s,生成 61 token) |

"实测"的意思是:自检会拿装好的这对模型去跑 `sense-test.wav` 和 `sense-test.png`(用
`adb` 放进应用的外部目录即可),把转写结果、token 数和耗时写进报告。表里没有一个数字
是估的。

下载 3 GB 之前值得知道几件事:

* **Gemma 默认用繁体写中文**。把转写指令改成中文(`转写引擎…用简体中文`)并在回复前
  强制加 `转写：`,才拿到正确的简体;用英文指令那次回来的是繁体,还错了一个同音字。
* **它的对话模板不是 llama.cpp 的 C 接口认识的那些**。渲染出来只有四行,所以应用自己
  拼,并且**故意不带 `<|think|>`**:带上思考标记时,同样一句话在笔记本上要 33 秒、几百
  token 才吐出正文。
* **Qwen3.5 0.8B 的 `mmproj` 只有视觉塔**。让它听会失败,自检会直接写"这个模型没有
  音频编码器",不会假装成功。
* 音频和图片不落盘、不上传,转写返回后感知模型立刻从内存释放。

## 上下文长度

默认 32768 token；设置里可以填 512 到"当前模型训练上限"之间的任何值（Qwen3.5-0.8B 是
262144，Gemma 4 是 131072）。native 层还会再夹一次，所以填再大也不会超过模型自己的上限。

为什么要有上限、而不是"越大越好"：KV cache 随上下文线性增长。以 Qwen3.5-0.8B 为例
（24 层、2 个 KV 头、head_dim 128），f16 每 token 24 KB，用应用默认的 q8_0 缓存则是
12 KB —— 这些是在这台手机上量的，不是抄表：

| 上下文 | f16 | q8_0（应用实际用的） |
| --- | --- | --- |
| 32768 | 0.75 GiB | 0.38 GiB |
| 65536 | 1.50 GiB | 0.75 GiB |
| 131072 | 3.00 GiB | 1.50 GiB |
| 262144 | 6.00 GiB | 3.00 GiB |

128k + q8_0 时整机 PSS 实测 1.57 GiB（模型 + 缓存 + 界面），自检在这个设置下仍然全绿。
另一个代价是时间：按这台手机的 prefill 速度，真把 128k 填满要接近一小时 —— 所以这个数字
是余量，不是日常对话会用到的长度。

还有一点：值缓存量化之后 llama.cpp 要求开 flash attention，应用已经打开了；这也是量化
缓存能在 CPU 后端跑起来的前提。

### 不走模型的指令

在这台手机上实测:说"关闭声音",0.8B 模型先在思考里写下"我该用 silence 工具",然后把用户
原话当成答案回了;说"设一个明天早上7点的闹钟"也是一样的退化。单是 prefill 一轮就要约 30
秒,答错既慢又没用。

所以一批**形状固定**的指令在手机本地解析并直接执行,不经过模型、不联网:

| 你说 | 发生什么 |
| --- | --- |
| 关闭声音 / 静音 / mute | 各声道归零、铃声静音(闹钟故意保留) |
| 打开声音 / 取消静音 | 铃声恢复、媒体音量一半 |
| 设一个明天早上七点的闹钟 / 晚上七点 | 直接建好闹钟,不再弹确认页 |
| 十分钟倒计时 / 半小时计时器 | 直接开始计时 |
| 音量调到30% / 把闹钟音量调到70% | 设置该声道,并回报实际到达的值 |
| 亮度调到一半 | 亮度 50% |
| 打开蓝牙设置 / 显示设置 / 勿扰设置 | 直接打开对应设置页 |
| 打开手电筒 / 关闭手电筒 | 手电筒开/关 |

其余一切 —— 需要判断的、要看屏幕的、要好几步的、参数没法预料的 —— 仍然交给模型。解析器只
匹配**整句话**,所以"关掉声音然后打开微信"会交给智能体。

### 助手键

SuiShen 声明了 `android.intent.action.ASSIST`,可以在**设置 → 应用 → 默认应用 → 数字助理**
里选它,系统的助理手势就会打开它。这台 Moto 的长按电源键固定绑在谷歌助理上,应用无法改;
始终可用的是悬浮球和常驻通知。

## 构建细节

* **Android 9(API 28)及以上,仅 arm64-v8a。** 只打 arm64:现代手机都是 arm64,
  多一个 ABI 只会让这个本来就大的 APK 再翻倍。
* **llama.cpp 不在本仓库里。** `scripts/setup_llama.sh` 会按 [`LLAMA_VERSION`](LLAMA_VERSION)
  里记录的 tag(当前 `b11707`)拉到 `app/src/main/cpp/llama.cpp`。
* **模型权重不在本仓库里**,以后也不会进:几百 MB,而且各自有各自的许可证。
  默认权重用 `scripts/fetch_model.sh` 拉,其余在"模型"页下载。
* **需要 Gradle 8.14+ 和 JDK 17**(AGP 8.13、Kotlin 2.2、NDK r30)。wrapper 指向
  中国大陆镜像;在墙外请把 `gradle/wrapper/gradle-wrapper.properties` 改回官方地址。
* release 构建默认用 debug key 签名,这样自己编出来的 APK 能直接装。要用自己的
  签名,在 `local.properties` 里写 `storeFile`/`storePassword`/`keyAlias`/`keyPassword`。

## 三个真正费时间的坑

详细版在 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)(英文):

1. **CPU 亲和性。** 安卓把进程赶到四个小核上,llama.cpp 又在那里开六个线程:
   **0.6 tokens/s**。现在 native 层读进程的亲和掩码,按掩码定线程数,绑到最快的那几个核,
   并在每次生成前重新规划。同一台手机同一个模型:**43 tokens/s**。
2. **语法约束不能把 CPU 烧掉。** 语法采样器放进常规采样链后,每个 token 都要从头重扫,
   6.5 万词表意味着每 token 白烧 65 ms,比解码本身还贵。改成只对候选集逐个校验语法,
   约 12 ms/token,工具调用这才算用得起。
3. **一个不可能出错的语法。** 工具协议是每步一个 JSON 对象,由静态 GBNF 语法强制,
   运行时永远不用猜模型的 JSON 到哪里结束。语法写成编译期常量还有个更糟的理由:
   llama.cpp 遇到解析不了的语法直接 `abort()` 整个进程。

## 小模型到底差在哪

内置的 350M 模型能把协议守得很好——JSON 合法、字段正确、不废话——但**它会凭记忆瞎答,
而不是去调工具**。你问"现在几点",它自己写一个时间出来,就是不调 `time_now()`。
自检把这种情况报成 warning 而不是 failure,因为这是权重的问题,不是流水线的问题:
同一套自检会绕过模型直接跑 `time_now`、`device_info`、`current_app`,它们全都正常。

换个更大的模型,同一套协议理论上会好很多;精选列表里有 LFM2.5-1.2B-Instruct 和
Qwen3-0.6B,应用也乐意加载你给的任意 GGUF。**但这只是合理预期,不是我在这台手机上
测出来的结论**——本 README 里的所有数字都来自内置 350M。按我实测到的经验:1B 以下
只能算手快的打字员,1.5B 以上才像个会用工具的助手。

## 常见问题

**"Everything is slow."** 跑自检看第 3b 项。如果显示 `allowed=0-3`,说明安卓把进程
放在小核上:在设置里保持助手服务开启,并且别在黑屏状态下跑。

**"重装之后工具全都不能用了。"** 是的。安卓会在包被替换后清掉无障碍设置,而且是
安装完成*之后*才清,所以只设置一次的脚本照样会丢。`scripts/install.sh` 会重新设置并
校验;`scripts/enable_services.sh` 只做这件事。

**"读屏什么都没有。"** 把手机解锁。谷歌对无障碍隐藏了锁屏的节点树,这个应用再怎么改
也没用。

**`adb: failed to install ... INSTALL_FAILED_NO_MATCHING_SIGNATURES`** release 和
debug 用了不同的签名密钥,先卸载再装。

**"模型下载失败。"** 精选列表会先试 `hf-mirror.com` 再试 `huggingface.co`,也有魔搭
源,但网络被墙就是被墙。可以在电脑上 `scripts/fetch_model.sh <owner/repo/file.gguf>`
下好,再把文件放进应用的模型目录。

## 隐私

全部在设备本地运行。唯一的网络请求是你主动下载模型时发出的。没有统计、没有崩溃上报、
没有埋点。`adb shell dumpsys` 的结果也一样。

## 许可证

GPLv3。见 [LICENSE](LICENSE) 与 [NOTICE](NOTICE) —— 内置引用的 llama.cpp 仍是 MIT,
合并后的整体作品按 GPLv3 发布。模型权重不包含在内、也不受 GPL 约束,再分发前请读各自
的许可证。
