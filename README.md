# SuiShen 随身

An Android assistant that runs a large language model **entirely on the phone** and
lets it drive the phone: open apps, read the screen, tap, type, change the volume,
send a text, remember a fact. No server. No API key. No account. Nothing leaves
the device.

It is a real APK, not a demo: it loads any GGUF you give it (llama.cpp under the
hood), ships a 219 MB built-in model so it works the moment you install it, and
comes with a self-test that tells you, on your hardware, which part of the
pipeline is broken when something is.

Measured on a **moto g67 power 5G** (Android 15, 12 GB RAM, 8 cores:
4&times;1.95 GHz + 4&times;2.40 GHz) on 2026-10-20, with the current build:

```text
bundled 350M        loads in 550 ms, decodes at 60.4 tokens/s (grammar off)
agent model used    Qwen3.5-0.8B Q4_K_M, loads in 930 ms, decodes at 21.5 tokens/s
one agent round trip   13.1 s   (question -> time_now -> answer, 131k context)
shelf               1557 works, 367 MB, a query in about a millisecond
self-test           14 passed, 0 failed, 1 warning
```

| Chat | Shelf | Reader | Control |
| --- | --- | --- | --- |
| ![Chat](docs/screenshots/chat.png) | ![Shelf](docs/screenshots/shelf.png) | ![Reader](docs/screenshots/reader.png) | ![Control](docs/screenshots/control.png) |


## Why this exists

Most "LLM on Android" projects are one of two things: a thin client for a cloud
API, or an llama.cpp port that can generate text but cannot do anything with it.
SuiShen is the second kind plus the part that makes it useful: a
grammar-constrained tool protocol, 42 phone capabilities behind it, and the OS
plumbing (accessibility service, foreground service, notification listener) that
a phone assistant needs and that "just run a model" tutorials skip.

It is also honest about what a 350M model on a mid-range phone cannot do. See
[What the small model is bad at](#what-the-small-model-is-bad-at).

## Build and install

You need a phone with **Android 9 or newer, arm64-v8a** (virtually every phone
sold since 2019), a Mac or Linux box, and about 3 GB of free disk.

```bash
git clone <this repo> && cd SuiShen
scripts/setup_llama.sh      # vendor llama.cpp at the pinned tag
scripts/fetch_model.sh      # download the bundled GGUF into assets/
scripts/build.sh            # build the APK
scripts/install.sh          # install, then restore what a reinstall clears
```

`scripts/selftest.sh` (or the *Control* tab's **Run self-test** button) prints a
report like this one, taken from the device above on 2026-10-20 with Qwen3.5-0.8B
selected as the agent model:

```text
[PASS] 3. model
       files/models/Qwen3.5-0.8B-Q4_K_M.gguf (507 MB)
       loaded in 1280 ms
       desc=qwen35 0.8B Q4_K - Medium  ctx=131072/262144  vocab=248320  template=true
[PASS] 3b. cpu / thread plan
       cpus=8 allowed=0-7 (8 usable)
       engine threads: 4  (pinned to the fast cores)
[PASS] 5. decode speed, no grammar
       40 tokens | decode 1853 ms (21.59 tok/s) | sample 83 ms | prefill 885 ms
[PASS] 8. screen reading
       30 lines, foreground=com.cycleuser.suishen
[PASS] 10. full agent round trip
       asked: "what time is it right now?"
       tools called: time_now
       answer: 2026-10-20 09:34:32
       13119 ms, 5 transcript rows
[PASS] 11. shelf readings
       1557 works in 6 collections
       ok   公有领域世界文学名著集 (565): THE CONFESSION OF
       ok   大学英语四六级真题 (250): 2013年12月大学英语六级真题（第1套）
       ok   相声文本库 (234): 篇名: 《一肚子“三国”》
       ok   考研政治真题 (45): 1994年考研政治·马原真题汇总
       ok   考研英语真题 (46): 1998年考研英语（一）真题
       ok   诺贝尔文学奖作品集 (417): 《一个人的圣经》
RESULT: no failures, 1 warning(s), 0 skipped.
```

Stage 11 is the part that stopped being a smoke test. It opens a real work in every
collection and fails if the text is empty, if it starts with wiki scaffolding, or if
the opening is nothing but a contents list - and that last check needs evidence (a
目录/Contents heading, or lines running to a page number), because the cast list of a
novel and the first line of a 相声 script are both legitimately short lines.

`scripts/model_survey.sh` (the *Control* tab's **Survey every model on this phone**,
or `make models`) asks a different question. The self-test measures the model you
happened to select; the survey loads **every** GGUF in `files/models`, one at a time
so the phone never holds two of them, and for each one reports load time, usable and
trained context, decode speed with and without the grammar, and an answer in English
and in Chinese. The two sense models are tested in their own slot - a real
transcription for the ears, a real caption for the eyes - because a multimodal
weight that loads is not the same as one that can hear.

```text
[PASS] Qwen3.5-0.8B-Q4_K_M.gguf
       507 MB, loaded in 930 ms
       ctx 4096/262144  vocab 248320  params 752393024  template=true
       decode 21.5 tok/s (prefill 39 tok in 877 ms)
       en: OK
       zh: 你好！我是Qwen3.5，一个基于通义千问大语言模型研发的超大规模多模态模型…
       json: {"thought": "The user wants a simple greeting…", "final": "Hello!"}
       [PASS] model: Qwen3.5-0.8B-Q4_K_M.gguf + mmproj-Qwen3.5-0.8B-F16.gguf
       image (sense-test.png): 设置 / 无线网络 / 已连接 HomeWiFi / 电池 / 64% 剩余…
               encode 42755 ms, decode 3169 ms, 61 tokens, 45954 ms total
       (used as this app's eyes model)
```

The whole run, every GGUF on the phone, 2026-10-20:

| Model | Size | Load | Decode | What it said in Chinese | Verdict |
| --- | --- | --- | --- | --- | --- |
| Qwen3.5-0.8B Q4_K_M | 507 MB | 930 ms | 21.5 tok/s | 你好！我是 Qwen3.5… (correct) | agent model, and the eyes model with its mmproj |
| LFM2.5-1.2B-Instruct Q4_K_M | 697 MB | 1331 ms | 20.3 tok/s | 我是一个 AI 助手… (correct) | pass |
| LFM2.5-350M Q4_K_M | 218 MB | 550 ms | 60.4 tok/s | 本人是一名软件开发者… (wrong: asked who it is) | pass, but see below |
| Gemma 4 E2B Q4_0 | 2709 MB | 1444 ms | 8.7 tok/s | 我是一个大型语言模型，由 Google 训练 (correct) | ears model: 3.3 s of English speech in 13.3 s, transcribed as "Good morning, please see a timer for 10 minutes" - right except one word, "see" for "set" |

The 350M is the one row with an asterisk: it is by far the fastest thing on this
phone and it produces valid tool JSON, but asked 你是谁 it answers "本人是一名软件开发者，
擅长人工智能与数据分析" - it is completing a sentence about a person, not identifying
itself - and its JSON came out as `{"thought": "Final: true"⏎⏎,"final":"true"}`, which
parses and means nothing. Speed and usefulness are different axes on this hardware.

### Then give it four permissions

The app is useless without the first one, and everything else works without it:

1. **Accessibility** &rarr; *Settings &rarr; Accessibility &rarr; Downloaded apps
   &rarr; SuiShen*. This is what makes `ui_dump`, `tap`, `type_text` and
   `screenshot` possible. Android does not let an app grant this to itself, so
   during testing use `scripts/install.sh`, which does it for you.
2. **Notification access** &rarr; only if you want `notifications_list`.
3. **Unrestricted battery** &rarr; so a long generation is not frozen mid-token.
4. **Display over other apps** &rarr; only for the floating bubble.

Settings has a button for each one and the Control tab shows which are live.

## What you get

| Tab | What it is |
| --- | --- |
| **Chat** | Talk to the model. Tool calls, the model's thought and the tool's result appear inline and are expandable. The microphone and the picture button run on the phone itself once a sensory model is installed (see [Hearing and seeing](#hearing-and-seeing)). |
| **Models** | The bundled model, the built-in catalogue, a search over ModelScope and the HF mirror, the sensory models, and any GGUF you point it at (a link, or a file already on the phone). |
| **Shelf** | The offline reading library: six collections, 1557 works, search, reader, read-aloud and notes. See [The shelf](#the-shelf-reading-listening-notes). |
| **Control** | Live state of the accessibility service and notification listener, the whole tool catalogue, the self-test, and the log. |
| **Settings** | Context size, threads, sampling, agent limits, whether calls and SMS are allowed at all, memory, and the log. |

There are **42 tools**: `ui_dump`, `tap`, `long_press`, `swipe`, `type_text`,
`press`, `launch_app`, `app_list`, `current_app`, `open_url`, `search_web`,
`device_info`, `set_volume`, `volume`, `set_brightness`, `set_ringer`,
`set_torch`, `set_alarm`, `set_timer`, `clipboard_get`/`set`, `location`,
`time_now`, `notifications_list`, `send_sms`, `call`, `contacts_search`,
`remember`/`recall`/`forget` and more. [docs/TOOLS.md](docs/TOOLS.md) lists every
one with its arguments and what it needs to work.

## Searching a hub

The Models tab searches two hubs, neither of which needs an account:

| Hub | What the app asks it |
| --- | --- |
| ModelScope (魔搭) | `GET /openapi/v1/models?search=&sort=&page_size=` |
| HF mirror | `GET /api/models?search=&filter=gguf&sort=` |

Sort by downloads, likes, last update or name; "GGUF only" hides repositories that
have no `.gguf` (the HF query asks for the `gguf` tag, the ModelScope results are
filtered on the name and tags). Tapping a repository lists its `.gguf` files with
real sizes, smallest quant first, and marks `mmproj` files as add-ons because they
are not standalone models. One tap starts the same resumable downloader the
catalogue uses, with ModelScope first and the HF mirror as the fallback.

Two notes that came from probing rather than reading: ModelScope's parameter is
`search=` (`query=`, `name=`, `keyword=` are silently ignored and the endpoint
answers with the full, unsorted catalogue), and `direction=` is ignored too, so
every sort is descending. A repository's own `file_size` is the whole repository -
every quant in it - so the app takes sizes from the file listing instead.

Nothing is fetched until you tap Search, and the request goes only to the hub you
picked.

## Hearing and seeing

Speech and pictures are handled by local models, not by the system speech service:
the microphone records PCM with `AudioRecord`, the audio encoder turns it into
tokens, and the model writes down what it heard **while you are still talking** -
a listening card shows the seconds, the microphone level and the words heard so
far, every five seconds of the recording transcribed in place, and the full
recording once more when it ends. The picture button opens a
source dialog - take a **photo** with the system camera, record a **short
video**, or **pick a picture** from the gallery. Capture and recording reuse
the system camera app, so the app never asks for the camera permission; a
recording is decoded into five evenly-spaced frames shown as clickable
thumbnails, and the chosen frame follows the same on-device vision path as a
picked picture (the small model reads one picture at a time, so a video is a
frame reader, not a video analyst). When the encoder file is missing, the tap
says so and jumps to the Models tab instead of failing further down. Both
models are optional, downloaded on demand, and loaded only while they are
being used.

| Slot | Model | Released | Size | Measured on this phone |
| --- | --- | --- | --- | --- |
| Ears | Gemma 4 E2B (Q4_0 + Q8 audio encoder) | 2026-04 | 3.40 GB | 4.1 s of Chinese speech to text in **14.7 s** (encode 13.2 s, 12 tokens) |
| Ears, English only | LFM2.5-Audio 1.5B (Q4_0) | 2026-01 | 916 MB | 2.4 s per sentence on a laptop; Chinese comes out as pinyin |
| Eyes | Qwen3.5 0.8B + its 205 MB vision encoder | 2026-03 | 737 MB | one 720x1280 screenshot read in **46 s** (encode 42.8 s, 61 tokens) |

What "measured" means here: the self-test runs the installed pair against
`sense-test.wav` and `sense-test.png`, which `adb` can drop into the app's external
directory, and prints the transcript, the token counts and the timings into the
report. Nothing in that table is an estimate, and the runs that produced it are the
ones written up below.

Things that are worth knowing before you download three gigabytes:

* **Gemma writes Chinese in traditional characters** unless it is asked not to. The
  app sends the transcription instruction in Chinese (`转写引擎…用简体中文`) and starts
  the reply with `转写：`, which produced a correct simplified transcript where the
  English instruction produced traditional characters and a homophone.
* **Its chat template is not one llama.cpp's C API knows.** The rendered form is
  four lines, so the app writes it out by hand and leaves out the `<|think|>` tag:
  with thinking on, the same sentence took 33 s on a laptop and hundreds of tokens
  before the transcript appeared.
* **Qwen3.5 0.8B's `mmproj` is vision only.** Asking it to listen fails, and the
  self-test says so instead of pretending.
* Audio and pictures are never written to disk, never uploaded, and the sensory
  models are freed from memory when the transcription returns.

## Context size

The default is 32768 tokens, and Settings lets you type anything from 512 up to
whatever the loaded model was trained on (262144 for Qwen3.5-0.8B, 131072 for
Gemma 4). The native loader clamps again, so a number that is too big can never
take the app past the model's own ceiling.

The reason there is a ceiling and not just "make it huge": the key/value cache
grows linearly with it. For Qwen3.5-0.8B (24 layers, 2 kv heads, head_dim 128)
that is 24 KB per token in f16, or 12 KB with the q8_0 cache the app uses -
measured on this phone, not copied from a table:

| context | f16 | q8_0 (what the app uses) |
| --- | --- | --- |
| 32768 | 0.75 GiB | 0.38 GiB |
| 65536 | 1.50 GiB | 0.75 GiB |
| 131072 | 3.00 GiB | 1.50 GiB |
| 262144 | 6.00 GiB | 3.00 GiB |

128k with q8_0 measured 1.57 GiB of PSS for the whole app (model + cache + UI) on
this 12 GB phone, and the self-test passes at that setting. The other cost is
time: filling 128k tokens at the phone's prefill rate takes the better part of an
hour, so the number is headroom, not something a conversation will reach.

One more thing worth knowing: with a quantized value cache llama.cpp wants flash
attention, so the app enables it. That is also why the cache is legal at all on
the CPU backend.

### Commands that skip the model

Measured on this phone: asked "关闭声音", the 0.8B model reasoned "I need to use the
silence tool" and then replied with the user's own words instead of calling it, and
the same shape failed for "设一个明天早上7点的闹钟". Prefill alone costs about 30 s
per turn, so a wrong answer is slow as well as useless.

A closed set of shapes is therefore parsed on the phone and executed at once, with
no model involved and no network:

| What you say | What happens |
| --- | --- |
| 关闭声音 / 静音 / mute | every stream to zero, ringer silent (alarms stay audible) |
| 打开声音 / 取消静音 | ringer normal, media at half |
| 设一个明天早上七点的闹钟 / 晚上七点 | alarm created, no confirm screen |
| 十分钟倒计时 / 半小时计时器 | timer started |
| 音量调到30% / 把闹钟音量调到70% | that stream set, and the result says what it actually reached |
| 亮度调到一半 | brightness 50% |
| 打开蓝牙设置 / 显示设置 / 勿扰设置 | that settings page opens |
| 打开手电筒 / 关闭手电筒 | torch on or off |

Everything else - anything needing judgement, the screen, several steps, or
arguments nobody anticipated - still goes to the model. The parser only handles a
whole message that matches, so "关掉声音然后打开微信" is left to the agent.

### Assistant button

SuiShen declares `android.intent.action.ASSIST`, so it can be chosen as the phone's
digital assistant (**Settings &rarr; Apps &rarr; Default apps &rarr; Digital
assistant app**) and opened by whatever gesture the phone uses for it. On this
Moto the power long-press is wired to Google's assistant and the OEM does not
expose a way to change it from an app; the floating bubble and the notification are
the triggers that always work.

## Speed, and what did not help

The model is Qwen3.5 0.8B at Q4_K_M. On this phone it decodes at **21.6 tokens/s**
and prefills at **43 tokens/s**; the prefill rate is the number that decides how
long a request takes to start, because every agent turn begins by reading the
system prompt and the tool list.

That started at ~1400 tokens, which is 34 seconds of silence before the first
token. Two changes cut it by an order of magnitude:

* the rules were compacted (long explanations of the protocol replaced by one
  shape and two examples), and
* only the tools that fit the request are sent: a keyword table picks them, and
  the set is kept for the whole conversation so the engine's prefix cache still
  hits. A new subject adds tools to the set instead of rebuilding it.

| | before | now |
| --- | --- | --- |
| first turn of a chat | 1419 tokens, **34 s** | ~450 tokens, **10.7 s** |
| later turns | ~3.5 s | ~3.5 s |

Things that were measured and rejected:

| Idea | Result |
| --- | --- |
| IQ3_XXS (398 MB, 25% smaller) | slower on both axes: prefill 29.7 tok/s vs 43, decode 16.9 vs 21.6. i-quants pay a dequantisation cost the ARM cores do not like |
| IQ2_XXS (338 MB) | same direction, and 2-bit on a 0.8B model is a quality gamble for no speed |
| Q4_0 (507 MB) | decode 22.1 tok/s (noise), prefill unchanged, and the agent got worse: it called `time_now` eight times in a row and never answered |
| all 8 cores for prefill | 21 tok/s instead of 43: the four little cores make the wide pool slower, which is the same lesson as the 350M measurement |
| MiniCPM5-1B (2026-05) | no architecture in the vendored llama.cpp, so it will not load at all |

Two robustness fixes came out of the same work: a model that calls the same tool
with the same arguments is nudged once and then handed the tool's own result
instead of being allowed to loop, and the shared-alarm test showed the alarm
stream has to be left audible when silencing.

## The shelf: reading, listening, notes

One SQLite file is the whole shelf: the phone reads it, the model searches it, and
you never search a ZIM by hand. Six collections are in it today, 1557 works, 367 MB:

| Collection | Works | Characters | What it actually is |
| --- | --- | --- | --- |
| 公有领域世界文学名著集 | 565 | 282.5 M | full texts, Project Gutenberg and Wikisource |
| 诺贝尔文学奖作品集 | 417 | 72.3 M | laureate works, but see the warning below |
| 大学英语四六级真题 | 250 | 8.0 M | CET-4/6 papers with answer keys, 2013-2026 |
| 相声文本库 | 234 | 1.1 M | crosstalk and sketch scripts |
| 考研英语真题 | 46 | 1.1 M | postgraduate English (I and II), 1998-2026 |
| 考研政治真题 | 45 | 0.5 M | postgraduate politics, 1994-2025, by year and by topic |

Read the middle column before believing the row count. 231 of the 417 Nobel entries
are under 600 characters - author cards and one-paragraph introductions that the
source archive itself carries as pages - and only 121 are over 3000. The collection is
a catalogue of laureates with a decent number of real texts in it, not 417 books.
Six pure scaffolding pages (two archive READMEs, three tables of contents, one list of
download links) are dropped when the database is built, which is why the ZIM entry
counts above add up to 1563 rather than 1557.

```bash
make library            # $ZIM_DIR/*.zim -> library.db -> the phone
```

which is `scripts/build_library.py` over the archives in `$ZIM_DIR` (default
`~/Documents/重点文献`) followed by a push. No FTS index on purpose: a trigram index
doubled the file and "find the work, then read it" answers in about a millisecond
anyway. Inside one work, `library_find` scans a few megabytes to quote the line.

| What | Where |
| --- | --- |
| Browse and search | **Shelf** tab: title, author, year or collection |
| Read | tap a work: full text, remembers your place, restores it |
| Select | long-press any sentence at any time: a floating bar comes up over the page - read aloud from it in one tap, keep a note, send it to the chat; ask-the-model and copy sit under "more" |
| Listen | read from the selection, or the play button reads from what is on screen; the current passage is highlighted and followed with no dropped frames (the spoken sentences repaint row-sized, and the text goes unjustified only while the speaker is on) |
| Notes | toolbar menu, newest first, tap to return to the book, long-press to delete |
| Ask | the agent's tools `library_search`, `library_read`, `library_find` |

Measured: a cold start of a work is instant, the shelf summary takes 380 MB of
database opened read-only, and the model answered "说说《战争与和平》开头" by
calling `library_search` and `library_read` on its own.

Two hardware notes that shaped this:

* **Long-press selection is ours.** The platform's selection toolbar crashes on this
  Android build (`Editor.startDragAndDrop`: "drag shadow dimensions must be
  positive"), so a long-press picks the whole sentence and shows a small menu.
* **Edge-to-edge is real.** Apps targeting API 35 draw under the status bar, and
  the reader's play button was unreachable until the window insets were applied -
  taps in that strip belong to the status bar, not the app.

### How the exam papers got in

`scripts/build_exams_zim.py` turns public GitHub collections of past papers into
the same ZIM shape the shelf already reads:

```bash
python3 scripts/build_exams_zim.py --fetch \
    --out "$HOME/Documents/重点文献"        # clone sources, build, pack
python3 scripts/build_exams_zim.py --check ~/Documents/重点文献/考研英语真题.zim
make library                                # ZIM -> library.db -> phone
```

Three rules decide which copy of a paper is used, in this order: a **text-layer
PDF**, then a **Word copy**, then OCR. Nothing is OCR'd if a text version exists,
and a scanned answer key is skipped rather than OCR'd - half-recognised Chinese
instructions are worse than a missing file. OCR (English only, `tesseract`,
220 dpi, cached in `build/exams-ocr`) covered 26 of the 250 CET papers, and those
works say so on the first line rather than pretending to be a clean extraction.

Entry paths carry the structure - `2019_CET4/2019年6月大学英语四级真题（第1套）.html` -
so the extractor gets year and level for free, and the shelf can show
"CET4 《2019年6月大学英语四级真题（第1套）》" without guessing.

### Talking to it

Hold the microphone to talk: the recording is transcribed on the phone, sent as a
turn, and the answer is spoken out loud. Tap still dictates into the box, so a
sentence you want to edit first does not have to be sent.

Be clear about the shape of it: this is turn-based, not a phone call. The ears
(Gemma 4 E2B) need about 15 seconds for a sentence, so a hands-free loop that
listens while it talks is not something this hardware can do. Speaking the answer
and waiting for you to press again is honest; pretending to be a live conversation
would not be.

A note on the text itself, because the sources are not clean: the Kiwix pages carry
a "☰ 目录" menu strip, Project Gutenberg's legal wrapper, Wikisource maintenance
notes ("此文档未完成"), and hard line breaks at seventy-odd columns. The extractor
strips the wrapper and the chrome, normalises the spacing around Chinese
punctuation ("主要人物 ：" becomes "主要人物："), and then decides block by block
whether it is looking at prose or verse: long lines become one paragraph, short
lines (Stray Birds, the Nobel poems) keep their breaks. A five-million-character
work is shown 240 000 characters at a time, because laying out all of Shakespeare
in one TextView reads as a hang.

Headings survive as structure rather than as noise. `to_text` writes an `<h2>` as
`## …` into the database, and the reader strips the marker once when it loads a work
and renders the line bold at 1.14x. That order matters: the stripped text is the one
everything else measures - reading progress, the sentence picked by a long press, and
what the speech synthesiser is handed - so the position in the book cannot drift out
of step with what is on screen. A CET paper with its Part II / Section A / Passage One
headings bold is legible; the same paper as one flat wall of text is not.

The exam scrapers get scrubbed on the way in. The postgraduate-politics pages are the
output of a keyword crawler, so lines like `来源汇总`, `共检出 12 题`, `命中：xxx` and
`（score=7）` tags are removed before the text reaches the database - the rebuild
checks for zero residue, because a crawler's log reading like exam content is the
worst kind of dirty data.

The page count is honest: the two literature archives carry 1 010 entries and 985
works survive the cleaning; the rest were empty pages, index pages, or Wiki
scaffolding.

### The interaction details that matter

* **First-run chips.** The empty chat shows four things it can do right now -
  mute, a ten-minute timer, "how much battery is left?", and the shelf. Two of them
  run without a model at all and the fourth is plain navigation, so a new user sees
  the point of the app before the model has finished loading. The battery question is
  there because it is the one model-backed question a 0.8B reliably gets right
  (`device_info`, answered "80%" in about 13 s). "What is on my screen?" used to be a
  chip. It is gone: the 0.8B answered it by asking for a tool called `screen`, which
  does not exist, twice in a row, and a starter that ends in an error message is
  worse than no starter.
* **Continue reading.** The shelf opens with the last five works and how far into
  them you are, because a shelf you cannot resume is a file browser.
* **Chips, and search while typing.** The shelf opens with a row of collection
  chips (each with its count) instead of one long undifferentiated list, and the
  search box answers 260 ms after the last keystroke: with 1557 works, pressing a
  button per character is not search. The line above the chips tells you what you
  are looking at - the collection's name and count when one is selected, "1557 works
  · all collections" when none is. The chips are rebuilt when the view is rebuilt,
  because the navigation bar recreates the fragment on every tab change and a cached
  row of chips meant the filters vanished the first time you went to Chat and back.
* **A status line that does not lie.** Under the app name, the chat says what is
  actually true: "Model selected, not loaded yet" before anything is loaded (it used
  to say "Loading model…" the moment a model was merely picked, which was never what
  happened), then "Qwen3.5-0.8B · ready in 1.3 s", then "done in 1 step(s)".
* **A dead end says so.** When the model asks for a tool that does not exist it is
  told the list once. Ask for the same impossible tool again and the turn stops with
  "the model keeps asking for \"screen\", which is not one of its tools" instead of
  spending the remaining six steps on it. Related: every early exit from the agent
  loop now puts the interface back to idle - a version of this left "Thinking…" on
  screen with a dead send button after a stop, with nothing at all still running.
  Names the alias table recognises are resolved instead of refused, which is what
  the 0.8B's invented `screen` now becomes: `ui_dump`, and an actual answer.
* **An answer has to be an answer.** Told to stop calling tools, a small model
  sometimes replies with filler - `{"final": "final"}`, or "the answer" - while the
  tool's real result is sitting one row above it. A short reply with nothing in
  common with that result is treated as filler and the result is shown instead, with
  a line saying so. Grounded rather than enumerated: filler phrases are endless, but a
  real short answer ("80%") is nearly always a piece of what the tool returned.
* **Reading comfort.** Text size is two menu taps and it is remembered; a thin
  progress bar shows how far into the work this screen is; the place survives
  closing the app. **Paper colour** is a menu choice with three settings - the app
  theme, warm paper, and a dark one - because exam cramming happens with the
  lights off.
* **Getting text out of the chat.** Long-press on a bubble's padding or its role
  label copies the whole row, quotes it back into the input, or shares it;
  long-press on the text itself keeps Android's own selection handles, so a single
  sentence is still selectable.
* **Replies in the app's language.** The local commands answer in a sentence
  ("Muted. Alarms still ring.") instead of dumping the tool output, and that
  sentence comes from a string resource, so a Chinese phone gets Chinese.

## Requirements and setup details

* **Android 9 (API 28) or newer, arm64-v8a.** Only arm64 is built: every modern
  Android phone is arm64 and the extra ABIs would double an already large APK.
* **llama.cpp** is *not* in this repository. `scripts/setup_llama.sh` clones the
  tag recorded in [`LLAMA_VERSION`](LLAMA_VERSION) (currently `b11707`) into
  `app/src/main/cpp/llama.cpp`.
* **Model weights are not in this repository** and never will be: they are
  hundreds of megabytes and each has its own licence. `scripts/fetch_model.sh`
  gets the default one; the Models tab gets the rest.
* **Gradle 8.14+ and JDK 17** (Android Gradle Plugin 8.13, Kotlin 2.2, NDK r30).
  The wrapper points at a mainland-China mirror; change
  `gradle/wrapper/gradle-wrapper.properties` if you are elsewhere.
* Release builds are signed with the debug key so that a self-built APK installs.
  Put `storeFile`/`storePassword`/`keyAlias`/`keyPassword` in `local.properties`
  to sign with your own key.

## The interesting parts

Three things were much harder than expected, and
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) has the long version with the
measurements:

1. **The cpu set.** Android moved the app onto the four little cores and
   llama.cpp happily spawned six threads there: **0.6 tokens/s**. The native
   layer now reads the affinity mask of the process, sizes the thread pool to it,
   pins it to the fastest cores, and re-plans before every generation. Same
   phone, same model: **43 tokens/s**.
2. **Grammar without a melt-down.** A grammar sampler in the normal sampling
   chain has to be replayed from the start of the sequence on every token; with a
   65k vocabulary that was 65 ms of pure waste per token, more than the decode
   itself. The grammar is now applied by hand to a shortlist of candidates
   instead, which costs about 12 ms per token and makes structured tool calls
   affordable at all.
3. **A grammar that cannot fail.** The tool protocol is one JSON object per step,
   forced by a static GBNF grammar, so the runtime never has to guess where the
   model's JSON ends. The grammar is a compile-time constant for a nastier
   reason: llama.cpp `abort()`s the process on a grammar it cannot parse.

## What the small model is bad at

The bundled 350M model follows the protocol perfectly — valid JSON, right keys,
no trailing chatter — and still **answers from memory instead of calling a tool**.
Asked "what time is it?", it writes down a time it invented rather than calling
`time_now()`. The self-test reports this as a warning and not a failure, because
it is a property of the weights and not of the pipeline: the same self-test runs
`time_now`, `device_info`, `current_app` and the rest directly, without the
model, and they all work.

Load a bigger model and the same protocol behaves better, and that is no longer an
expectation but a measurement on this device. All four GGUF files on the phone have
now been through the survey and the self-test:

| Model | Follows the JSON protocol | Uses its tools | Fails how |
| --- | --- | --- | --- |
| LFM2.5-350M | shape yes, content no | in the round trip it wrote down an invented time instead of calling `time_now` | answers 你是谁 with a made-up biography, emits `{"thought": "Final: true", "final": "true"}` |
| Qwen3.5-0.8B | yes | yes - `time_now`, `device_info`, `library_search`/`library_read` in real runs | invents tool *names* it likes the sound of ("screen"), and under the raw grammar test still writes "12:00 PM" instead of calling `time_now` |
| LFM2.5-1.2B | yes | not run in the loop, only in the survey | nothing visible, and no reason to believe it is magic |
| Gemma 4 E2B | yes | not run in the loop | 8.7 tokens/s means the 13 s round trip above is nearer 35 s before prefill |

One more thing the measurements showed, because it is the honest shape of this: the
same model, same phone and same question does not fail the same way twice. Asked
"what is on my screen?", Qwen3.5-0.8B asked for a tool called `screen` on one turn;
on another it answered with the words "the answer"; on a third it asked for
`get_battery`, was given the tool list, and dumped the app's own window instead of
reading the battery. In every one of those turns the pipeline was fine - the tool ran,
the transcript said what happened - and the app has to be built for that: resolve what
it can, refuse what it should not guess, and never show filler as if it were an answer.

The self-test reports the grammar-test failure as a warning and not a failure, because
it is a property of the weights and not of the pipeline: the same self-test runs
`time_now`, `device_info`, `current_app` and the rest directly, without the model, and
they all work.

Rule of thumb from what I have measured: below about 1B parameters expect a fast
typist that occasionally types confident nonsense, above about 1.5B expect an
assistant that actually uses its tools, and on this phone anything above about 1.5B
also costs you a tenfold drop in tokens per second.

## Troubleshooting

**"Everything is slow."** Run the self-test and look at stage 3b. If it says
`allowed=0-3`, Android has the process on the little cores: keep the assistant
service running (Settings) and do not run the app with the screen off.

**"All the tools broke after I reinstalled."** They did. Android clears the
accessibility setting when a package is replaced, and it does so *after* the
install finishes, so a naive script that enables it once still loses it.
`scripts/install.sh` re-applies and verifies it; `scripts/enable_services.sh`
does just that part.

**"Screen reading returns nothing."** Unlock the phone. Google hides the
keyguard's node tree from accessibility; no code in this app can change that.

**"`adb: failed to install ... INSTALL_FAILED_NO_MATCHING_SIGNATURES`.** The
release APK and the debug APK are signed with different keys. Uninstall first.

**"Model download fails."** Downloads go to `modelscope.cn` first and
`hf-mirror.com` second, so a blocked network is a blocked network.
`scripts/fetch_model.sh <owner/repo/file.gguf>` on the desktop, then
`adb push` the file into `/sdcard/Android/data/com.cycleuser.suishen/files/`
and import it from the Models tab.

**"The microphone opens the Google speech box."** No ears model is selected: the
microphone falls back to `RecognizerIntent` so the button is not dead. Install one
in Models → Hearing and seeing and the fallback disappears.

**"Transcribing takes fifteen seconds."** It does. A 3.4 GB audio model on a
mid-range phone is a fifteen-second operation, not a live dictation engine.

## Privacy

Everything runs on the device. The only network requests are the ones you start:
downloading a model, or searching a hub. No analytics, no crash reporter, no
telemetry, and no speech or image ever leaves the phone - the microphone is
`AudioRecord` and the encoder is a local GGUF, not the system recogniser. (The
recogniser is used as a fallback only when no ears model is installed, and the
dialog for it is Google's, not ours.)

`adb shell dumpsys` will tell you the same.

## Licence

GPLv3. See [LICENSE](LICENSE) and [NOTICE](NOTICE): the vendored llama.cpp is MIT
and stays that way; the combined work is GPLv3. Model weights are not covered and
not shipped — read each model's own licence before you redistribute it.
