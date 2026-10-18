# CycleUser

An Android assistant that runs a large language model **entirely on the phone** and
lets it drive the phone: open apps, read the screen, tap, type, change the volume,
send a text, remember a fact. No server. No API key. No account. Nothing leaves
the device.

It is a real APK, not a demo: it loads any GGUF you give it (llama.cpp under the
hood), ships a 219 MB built-in model so it works the moment you install it, and
comes with a self-test that tells you, on your hardware, which part of the
pipeline is broken when something is.

Verified on a **moto g67 power 5G** (Android 15, 8 cores: 4&times;1.95 GHz +
4&times;2.40 GHz) on 2026-10-18: model load 264 ms, decode **43 tokens/s**, one
full agent round trip (read the request, call a tool, answer) in about 20 s with
the bundled 350M weights.

## Why this exists

Most "LLM on Android" projects are one of two things: a thin client for a cloud
API, or an llama.cpp port that can generate text but cannot do anything with it.
CycleUser is the second kind plus the part that makes it useful: a grammar-constrained
tool protocol, 37 phone capabilities behind it, and the OS plumbing (accessibility
service, foreground service, notification listener) that a phone assistant needs
and that "just run a model" tutorials skip.

It is also honest about what a 350M model on a mid-range phone cannot do. See
[What the small model is bad at](#what-the-small-model-is-bad-at).

## Install

You need a phone with **Android 9 or newer, arm64-v8a** (virtually every phone
sold since 2019), a Mac or Linux box, and about 3 GB of free disk space.

```bash
git clone <this repo> && cd CycleUser
scripts/setup_llama.sh      # vendor llama.cpp at the pinned tag
scripts/fetch_model.sh      # download the bundled GGUF into assets/
scripts/build.sh            # build the APK
scripts/install.sh          # install and restore what a reinstall clears
```

Then on the phone: **Settings &rarr; Accessibility &rarr; Installed apps &rarr;
CycleUser** and turn it on. That single permission is what makes screen reading
and tapping possible; everything else works without it.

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
[PASS] 9. full agent round trip
       asked: "what time is it right now?"
       answer: 2026-10-18T21:54:02
RESULT: no failures, 1 warning(s), 0 skipped.
```

## What you get

| Tab | What it is |
| --- | --- |
| **Chat** | Talk to the model. Tool calls, thoughts and results are shown inline and expandable. A microphone button dictates if the device has recogniser installed. |
| **Models** | The bundled model, anything you download from the built-in catalogue, and any GGUF you point it at (Hugging Face, ModelScope, or a local file). |
| **Control** | Live view of the accessibility service and notification listener, the tool catalogue, and the self-test. |
| **Settings** | Context size, threads, sampling, agent limits, whether calls and SMS are allowed at all, and a log. |

There are **37 tools**: `ui_dump`, `tap`, `type_text`, `swipe`, `press`, `launch_app`,
`app_list`, `current_app`, `open_url`, `search_web`, `device_info`, `set_volume`,
`set_brightness`, `set_torch`, `set_alarm`, `clipboard_get/set`, `location`,
`time_now`, `notifications_list`, `send_sms`, `call`, `contacts_search`,
`remember`/`recall`/forget`, and more. [docs/TOOLS.md](docs/TOOLS.md) lists every
one with its arguments and what it needs to work.

## Requirements and setup details

* **Android 9 (API 28) or newer, arm64-v8a.** Only arm64 is built: every modern
  Android phone is arm64 and the extra ABIs would double an already large APK.
* **llama.cpp** is *not* in this repository. `scripts/setup_llama.sh` clones the
  tag recorded in [`LLAMA_VERSION`](LLAMA_VERSION) (currently `b11707`) into
  `app/src/main/cpp/llama.cpp`.
* **Model weights are not in this repository** and never will be: they are
  hundreds of megabytes and each has its own licence. `scripts/fetch_model.sh`
  gets the default one; the Models tab gets the rest.
* **Gradle 8.14+ and JDK 17.** The wrapper points at a mainland-China mirror;
  change `gradle/wrapper/gradle-wrapper.properties` if you are elsewhere.
* Release builds are signed with the debug key so that a self-built APK installs.
  Put `storeFile`/`storePassword`/`keyAlias`/`keyPassword` in `local.properties`
  to sign with your own key.

## The interesting parts

Three things were harder than expected, and they are documented in
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md):

1. **The cpu set.** Android moved the app onto the four little cores and llama.cpp
   happily spawned six threads there: **0.6 tokens/s**. The native layer now reads
   the affinity mask of the process, sizes the thread pool to it, pins it to the
   fastest cores, and re-plans on every generation. Same phone, same model:
   **43 tokens/s**.
2. **Grammar without a melt-down.** A grammar sampler in the normal sampling chain
   has to be replayed from the start of the sequence on every token; with a
   65k vocabulary that was 65 ms of pure waste per token. The grammar is now
   applied by hand to a shortlist of candidates instead, which costs about 12 ms
   per token and makes structured tool calls affordable at all.
3. **A grammar that cannot fail.** The tool protocol is one JSON object per step,
   forced by a static GBNF grammar, so the runtime never has to guess where the
   model's JSON ends.

## What the small model is bad at

The bundled 350M model follows the protocol perfectly — valid JSON, right keys,
no trailing chatter — and still **answers from memory instead of calling a tool**.
Asked "what time is it?", it writes down a time it invented rather than calling
`time_now()`. The self-test reports this as a warning, not a failure, because it
is a property of the weights and not of the pipeline.

Load a bigger model and the same protocol works: **LFM2.5-1.2B-Instruct** and
**Qwen3-0.6B** are in the built-in catalogue and both run at usable speeds on the
test phone. Rough rule: below about 1B parameters, expect a fast typist; above
about 1.5B, expect an assistant that actually uses its tools.

## Privacy

Everything runs on the device. The only network requests are the ones you start
by downloading a model. The app has no analytics, no crash reporter, no telemetry.
`adb shell dumpsys` will tell you the same.

## Licence

GPLv3. See [LICENSE](LICENSE) and [NOTICE](NOTICE) — the vendored llama.cpp is
MIT and stays that way; the combined work is GPLv3.
