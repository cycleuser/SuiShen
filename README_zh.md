# CycleUser

一款把大模型**完全跑在手机本地**的安卓助手:模型可以打开应用、读取屏幕、点击、输入、
调音量、发短信、记住你说过的话。没有服务器、没有 API Key、没有账号,数据不出手机。

它是能真正装到手机上用的 APK,不是演示:基于 llama.cpp,可以加载任意 GGUF 模型,
内置一个 219 MB 的小模型(装完就能用),并且自带一套"上机自检",在你的手机上告诉你
整条链路哪一步坏了。

实测设备 **moto g67 power 5G**(Android 15,8 核:4×1.95 GHz + 4×2.40 GHz),
2026-10-18:模型加载 264 ms,解码 **43 tokens/s**,一轮完整智能体往返(理解请求 →
调用工具 → 回答)约 20 秒(使用内置 350M 模型)。

[English README](README.md)

## 为什么做这个

市面上的"手机端大模型"基本两类:云 API 的壳,或者只能出字、什么也干不了的
llama.cpp 移植。CycleUser 是第二类再加上真正有用的部分:用语法约束的 JSON 工具协议、
37 个手机能力,以及"只是跑个模型"的教程都会跳过的那些安卓系统 plumbing
(无障碍服务、前台服务、通知监听)。

它同时对自己的短板很诚实:见 [小模型到底差在哪](#小模型到底差在哪)。

## 安装

需要 **Android 9 及以上、arm64-v8a** 的手机(2019 年之后的手机基本都是),一台
Mac 或 Linux,以及约 3 GB 空闲磁盘。

```bash
git clone <本仓库> && cd CycleUser
scripts/setup_llama.sh      # 按锁定的版本号拉取 llama.cpp
scripts/fetch_model.sh      # 下载内置 GGUF 到 assets/
scripts/build.sh            # 构建 APK
scripts/install.sh          # 安装,并恢复"重装会被清掉"的那些授权
```

装完在手机上看板里只开一个权限:**设置 → 无障碍 → 已下载的应用 → CycleUser**。
屏幕读取和点击全靠它,其余功能不需要它。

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
[PASS] 9. full agent round trip
       asked: "what time is it right now?"
       answer: 2026-10-18T21:54:02
RESULT: no failures, 1 warning(s), 0 skipped.
```

## 四个页面

| 页面 | 内容 |
| --- | --- |
| **对话** | 和模型说话。工具调用、思考、执行结果都会就地展示,可展开。系统装了语音识别时可用麦克风输入。 |
| **模型** | 内置模型、内置精选列表里可下载的模型,以及你指定的任意 GGUF(Hugging Face、魔搭 ModelScope,或本地文件)。 |
| **控制** | 无障碍服务与通知监听的实时状态、工具清单、自检入口。 |
| **设置** | 上下文长度、线程数、采样参数、智能体步数上限、是否允许打电话/发短信,以及日志。 |

一共 **37 个工具**:`ui_dump`、`tap`、`type_text`、`swipe`、`press`、`launch_app`、
`app_list`、`current_app`、`open_url`、`search_web`、`device_info`、`set_volume`、
`set_brightness`、`set_torch`、`set_alarm`、`clipboard_get/set`、`location`、`time_now`、
`notifications_list`、`send_sms`、`call`、`contacts_search`、`remember`/`recall`/`forget` 等。
逐个说明见 [docs/TOOLS.md](docs/TOOLS.md)(中文说明待补,文件里是英文)。

## 构建细节

* **Android 9(API 28)及以上,仅 arm64-v8a。** 只打 arm64:现代手机都是 arm64,
  多一个 ABI 只会让这个本来就大的 APK 再翻倍。
* **llama.cpp 不在本仓库里。** `scripts/setup_llama.sh` 会按 [`LLAMA_VERSION`](LLAMA_VERSION)
  里记录的 tag(当前 `b11707`)拉到 `app/src/main/cpp/llama.cpp`。
* **模型权重不在本仓库里**,以后也不会进:几百 MB,而且各自有各自的许可证。
  默认权重用 `scripts/fetch_model.sh` 拉,其余在"模型"页下载。
* **需要 Gradle 8.14+ 和 JDK 17。** wrapper 指向中国大陆镜像;在墙外请把
  `gradle/wrapper/gradle-wrapper.properties` 改回官方地址。
* release 构建默认用 debug key 签名,这样自己编出来的 APK 能直接装。要用自己的
  签名,在 `local.properties` 里写 `storeFile`/`storePassword`/`keyAlias`/`keyPassword`。

## 三个真正费时间的坑

详细版在 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)(英文):

1. **CPU 亲和性。** 安卓把进程赶到四个小核上,llama.cpp 又在那里开六个线程:
   **0.6 tokens/s**。现在 native 层读进程的亲和掩码,按掩码定线程数,绑到最快的那几个核,
   并在每次生成前重新规划。同一台手机同一个模型:**43 tokens/s**。
2. **语法约束不能把 CPU 烧掉。** 语法采样器放进常规采样链后,每个 token 都要从头重扫,
   6.5 万词表意味着每 token 白烧 65 ms。改成只对候选集逐个校验语法,约 12 ms/token。
3. **一个不可能出错的语法。** 工具协议是每步一个 JSON 对象,由静态 GBNF 语法强制,
   运行时永远不用猜模型的 JSON 到哪里结束。

## 小模型到底差在哪

内置的 350M 模型能把协议守得很好——JSON 合法、字段正确、不废话——但**它会凭记忆瞎答,
而不是去调工具**。你问"现在几点",它自己写一个时间出来,就是不调 `time_now()`。
自检把这种情况报成 warning 而不是 failure,因为这是权重的问题,不是流水线的问题。

换个模型同一套协议就通了:**LFM2.5-1.2B-Instruct** 和 **Qwen3-0.6B** 都在内置列表里,
在这台手机上的速度也能接受。经验法则:1B 以下只能算手快的打字员,1.5B 以上才像个会用工具
的助手。

## 隐私

全部在设备本地运行。唯一的网络请求是你主动下载模型时发出的。没有统计、没有崩溃上报、
没有埋点。`adb shell dumpsys` 的结果也一样。

## 许可证

GPLv3。见 [LICENSE](LICENSE) 与 [NOTICE](NOTICE) —— 内置引用的 llama.cpp 仍是 MIT,
合并后的整体作品按 GPLv3 发布。
