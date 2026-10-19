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
4&times;1.95 GHz + 4&times;2.40 GHz) on 2026-10-18, with the bundled 350M model:

```text
model load          264 ms
decode              43.5 tokens/s      (grammar off)
end to end          19.3 tokens/s      (grammar on, i.e. agent mode)
one agent round trip                    ~20 s  (question -> tool -> answer)
self-test           no failures, 1 warning
```

| Chat | Shelf | Reader | Control |
| --- | --- | --- | --- |
| ![Chat](docs/screenshots/chat.png) | ![Shelf](docs/screenshots/shelf.png) | ![Reader](docs/screenshots/reader.png) | ![Control](docs/screenshots/control.png) |


## Why this exists

Most "LLM on Android" projects are one of two things: a thin client for a cloud
API, or an llama.cpp port that can generate text but cannot do anything with it.
SuiShen is the second kind plus the part that makes it useful: a
grammar-constrained tool protocol, 37 phone capabilities behind it, and the OS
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
report like this one, taken from the device above:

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
[PASS] 9. full agent round trip
       asked: "what time is it right now?"
       answer: 2026-10-18T21:54:02
RESULT: no failures, 1 warning(s), 0 skipped.
```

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
       533 MB, loaded in 1206 ms
       ctx 4096/262144  vocab 248320  params 0.8B  template=true
       decode 24.6 tok/s (prefill 108 tok in 4021 ms)
       en: OK
       zh: 我是通义千问，一个聪明、善良的AI助手。
```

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
| **Control** | Live state of the accessibility service and notification listener, the whole tool catalogue, the self-test, and the log. |
| **Settings** | Context size, threads, sampling, agent limits, whether calls and SMS are allowed at all, memory, and the log. |

There are **40 tools**: `ui_dump`, `tap`, `long_press`, `swipe`, `type_text`,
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
tokens, and the model writes down what it heard. The picture button does the same
with pixels. Both models are optional, downloaded on demand, and loaded only while
they are being used.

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
you never search a ZIM by hand. Six collections are in it today - public-domain
classics, Nobel laureates, sketch-comedy scripts, and three exam sets (CET-4/6,
postgraduate English, postgraduate politics) - 1563 works, 386 MB:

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
| Select | long-press a sentence: ask the model, keep a note, read it aloud, copy |
| Listen | the play button reads from what is on screen, sentence group by sentence group, with the current passage highlighted and scrolled into view |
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

The page count is honest: the two literature archives carry 1 010 entries and 985
works survive the cleaning; the rest were empty pages, index pages, or Wiki
scaffolding.

### The interaction details that matter

* **First-run chips.** The empty chat shows four things it can do right now -
  mute, a ten-minute timer, "what is on my screen?", and the shelf. They are the
  commands that run locally, so a new user sees the point of the app before the
  model has finished loading. They disappear once a conversation starts.
* **Continue reading.** The shelf opens with the last five works and how far into
  them you are, because a shelf you cannot resume is a file browser.
* **Chips, and search while typing.** The shelf opens with a row of collection
  chips (each with its count) instead of one long undifferentiated list, and the
  search box answers 260 ms after the last keystroke: with 1563 works, pressing a
  button per character is not search.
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

Load a bigger model and the same protocol should behave better; the catalogue
includes LFM2.5-1.2B-Instruct and Qwen3.5-0.8B (both 2026), and the app will
happily load any GGUF you have. **That is a reasonable expectation, not a measurement I have made
on this device** — the numbers in this README are all from the bundled 350M.
Rule of thumb from what I have measured: below about 1B parameters expect a fast
typist, above about 1.5B expect an assistant that actually uses its tools.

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
