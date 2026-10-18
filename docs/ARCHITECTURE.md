# Architecture

One app, one process, one model loaded at a time. Everything happens on the
phone; the network is used only when you download a model.

```text
ui/            Chat, Models, Control, Settings fragments (no logic beyond glue)
agent/         AgentRuntime: the loop. ToolRegistry: the catalogue. AgentStep: parsing.
control/       AccessibilityService, NotificationListener, DeviceController, SystemController
llm/           LlamaEngine (Kotlin) <-> LlamaNative (JNI) <-> cycleuser_llm.cpp <-> llama.cpp
service/       AgentService: the foreground service that keeps the process interesting
selftest/      the on-device suite that writes selftest-report.txt
util/          Prefs, MemoryStore, AppLog, Power, Speaker
```

The rule the layering tries to keep: `ui` knows about `agent`, `agent` knows
about `control` and `llm`, and nothing knows about `selftest` except the Control
tab that runs it.

## The native engine

`app/src/main/cpp/cycleuser_llm.cpp` is the whole JNI surface — about 1000 lines
on top of llama.cpp, no other native code. An `Engine` owns a `llama_model`, a
`llama_context`, the text that is currently in the KV cache, an atomic cancel
flag and the thread pools it has created.

### Reusing the KV cache between turns

`generate()` is given the *entire* rendered prompt, then compares it with the
text it decoded last time:

* prompt starts with the cached text &rarr; decode only the new tail;
* prompt does not start with it (new chat, edited history, trimmed context) &rarr;
  clear the memory and decode everything.

The agent loop appends to the transcript monotonically, so in a five-step tool
round trip only the first step pays for the system prompt. On the test phone a
40-token prompt prefills in about 620 ms; skipping that per step is the
difference between a tool round trip feeling slow and feeling instant.

The cache bookkeeping is text, not token ids: after generation it stores
`prompt + generated`. Generation with `ignore_eog` (a benchmark-only mode) sets
the cache text empty instead, because the cache then holds tokens that never
became text and the prefix no longer describes it.

### Chunked prefill

`llama_batch_ext_add_token()` returns **-1 when the batch is full**, and the
capacity is `llama_n_batch` (256 by default). A prompt longer than that silently
lost its "compute logits here" flag, `llama_get_logits()` returned null, and the
app died with a native SIGSEGV somewhere inside ggml. So the prefill loop feeds
at most `n_batch` tokens per `llama_process()` call and checks every return
value:

```text
llama_batch_ext_add_token  -> -1  => stop, report
llama_batch_ext_set_output_logits -> false => report
llama_get_logits() == nullptr => IllegalStateException("... corrupt output buffer")
```

A long prompt now decodes in chunks and the logits are where they should be. It
also means `n_batch` is a real knob: bigger batches prefill faster, smaller ones
fit more models.

### The cpu set, or where 0.6 tokens per second came from

This was the single most expensive bug in the project, and it was Android's
fault, which is to say it was invisible.

The app was generating at **0.6 tokens/s** on a phone that a stock `llama-bench`
build ran the same model on at 30 tokens/s. Two things were compounding:

1. Android had moved the process into a cpuset containing only the four little
   cores (`Cpus_allowed_list: 0-3`). A background app gets that; a visible or
   foreground-service app does not.
2. llama.cpp's CPU backend sizes its thread pool from the *chip*, not from the
   cpuset. Six threads on four cores is not "no parallelism", it is worse than
   one thread: each token spends its time being descheduled.

Measured on this phone with the same 350M model, using a standalone probe and
`taskset`:

| threads | cores | tokens/s |
| --- | --- | --- |
| 4 | 4–7 (the fast cluster) | **55.0** |
| 4 | 0–7 | 20.9 |
| 8 | 0–7 | 17.1 |
| 6 | 0–7 | 12.5 |
| 4 | 0–3 | 8.8 |
| 6 | 0–3 | **0.62** |

Over-subscribing a cpuset is not a small penalty; it is three orders of
magnitude.

So `plan_cpus()` now does what the backend should have done:

* `sched_getaffinity(getpid(), …)` — the mask of the *process*, deliberately not
  `0`. Zero means "this thread", and a previous plan may have pinned this very
  thread to three cores, so asking it what is allowed answers "three", and every
  re-plan shrinks further. The main thread is what Android's cpuset controller
  moves.
* read `cpuinfo_max_freq` per core, sort, and pick the fastest `n` — on a
  big.LITTLE chip the four fast cores are worth more than eight cores total.
* never exceed the number of allowed cores. That is the hard rule.
* build an explicit `ggml_threadpool` with a cpumask and `llama_attach_threadpool`
  it, instead of letting the backend create its own default pool.
* re-plan before every generation, because the cpuset changes while the app runs:
  screen off, background, another app on top.

Retired pools are *not* freed immediately. The CPU backend only swaps pools on
its next graph, so freeing the old one right away is a use-after-free inside
`ggml_threadpool_pause`. They are freed with the model.

Two corollaries worth knowing if you copy this code: a foreground service is what
gets an app out of the restricted cpuset (so the assistant service is started by
default), and a `PARTIAL_WAKE_LOCK` is what keeps the cores awake while it works.

### Grammar-constrained tool calls, without melting the cpu

The agent protocol is one JSON object per step:

```json
{"thought": "...", "tool": "tap", "args": {"index": 12}}
```

and it is forced by a static GBNF grammar (the same one llama.cpp ships for
JSON, with a two-way `root` so `final` and `tool` are both legal and nothing else
is). Two properties matter:

* The grammar is a **static constant**. `llama_sampler_init_grammar()` aborts the
  process when handed a grammar it cannot parse, so a dynamically built string
  was an unacceptable way to ship it.
* The grammar is **not** in the sampler chain. A chain has to be replayable:
  `llama_sampler_apply()` on a grammar sampler resets and re-scans, which means
  every accepted token costs a full 65536-token vocabulary walk — 65 ms per
  token, more than the decode itself. Instead, `next_token()` samples a
  shortlist of candidates (`kGrammarCandidates = 256`) and asks the grammar, per
  candidate, whether that token is legal. The first legal one wins; if none is,
  it falls back to a full-vocabulary argmax and lets the grammar reject the end
  of the object. That is ~12 ms per token instead of 65 ms, and it is why tool
  calls are affordable at all on a phone.

The price: with the grammar on, sampling costs about 12 ms/token on top of
decode, so end-to-end throughput is 19 tok/s instead of 25 tok/s. The self-test
measures both so you can see what the constraint costs on your hardware.

### Errors and cancellation

Cancellation is an atomic flag checked inside the decode loop, so a stop pressed
in the UI takes effect within one token. Native failures are translated into
Java exceptions; a context overflow is prefixed `context_overflow` so the Kotlin
side trims history and retries instead of showing a stack.

## The Kotlin engine layer

`LlamaEngine` wraps the JNI handle in a `Mutex` — one native call at a time,
which is both a correctness requirement (a context is not thread-safe) and a
simplification (no half-decoded state to reason about). `ModelManager` owns
files: it unpacks the bundled GGUF from assets on first launch (assets cannot be
mmapped, and mmap is what makes loading fast: 264 ms instead of several seconds),
keeps downloaded models in `filesDir/models/`, and knows the small catalogue of
curated models with their real sizes. Downloads go through mirror lists —
`hf-mirror.com` before `huggingface.co`, ModelScope as its own source — because
this was built on a network where the canonical host is unreachable.

## The agent protocol

`AgentRuntime.send(text)` is the loop:

1. Build the system prompt once per conversation: the persona, the JSON
   protocol, the tool list as text (not a JSON schema — a schema for 37 tools is
   more tokens than a 350M model can hold in its head), and the memory dump.
2. Prepend live context to the user message: current time, foreground package,
   battery. Small models are useless at knowing when "now" is.
3. Generate one step with the grammar on. Parse it with `AgentStep.parse`, which
   tolerates the ways small models break the format: text before or after the
   object, single quotes, `"args": ""` instead of `{}`, and tool names with
   spaces, capitals or a `.json` suffix (there is an alias table for the common
   misspellings).
4. If it is a tool call: execute it (asking first if it is risky), append
   `Observation from <tool>: <result>` as a user message, and loop.
   If it is final: stop.
5. Bounded by `maxSteps` (default 8) and by a "garbled" counter: three
   unparseable answers in a row and the loop gives up with an explanation
   instead of burning the battery.

Tool observations go back as `user` messages. ChatML has no dedicated tool role
that small models handle reliably, and this works with every model in the
catalogue.

## Control layer

**`CycleUserAccessibilityService`** is what makes phone control possible at all:
it reads the node tree, injects taps, swipes and text, takes screenshots, and
notifies `DeviceController` about every window change. It subscribes to window
state, content change, click and scroll events; each change bumps a *screen
generation* counter so a tap indexed against a screen that has since changed is
rejected instead of hitting something random.

**`CycleUserNotificationListener`** keeps recent notifications in memory. That
is all it can honestly do — Android hands a listener what is posted while it is
connected, and there is no historical database behind it. The tool says so.

**`DeviceController`** turns the accessibility tree into the flat, indexed list
the model sees (index, role, text, bounds, centre). **`SystemController`** does
everything that does not need the screen: `AudioManager` for volume and ringer,
`Settings.System` for brightness (which needs the `WRITE_SETTINGS` special
access, granted on a system screen, not in the app), camera manager for the
torch, and explicit or implicit intents for alarms, timers, dials, SMS and the
share sheet. Tools that need an ungranted permission return a message saying
which one is missing rather than throwing.

## Service and lifecycle

`AgentService` is a `specialUse` foreground service with a persistent
notification. It exists for two reasons: Android will not let a background app
keep generating reliably, and — as above — being a foreground service is what
changes the cpuset the process runs in. It is started by default and can be
turned off in Settings.

The self-test is launched through an Activity extra (`--ez selftest true`)
because starting a foreground service from the background is restricted since
Android 12, and `adb shell am start-foreground-service` cannot reach a
non-exported service.

## Storage

* `filesDir/models/` — the unpacked bundled model and anything you download.
* `filesDir/selftest-report.txt` and the same file in the external files
  directory, which is the copy you can `adb pull` without root.
* `filesDir/memory.json` — the key/value store the memory tools use.
* `SharedPreferences` — every setting, including the sampling defaults, `n_ctx`,
  `n_batch` and `n_threads` (0 means "let the native layer plan").
* An in-process ring buffer (`AppLog`) that the Control tab shows and the
  self-test appends to, so a report contains the sequence that led to a failure.

## The self-test

`scripts/selftest.sh`, or the button in the Control tab. Each step is
independent: a failure in one does not stop the rest, and the report is written
even when the suite throws.

| Step | What it proves |
| --- | --- |
| 1 build and native library | the `.so` loaded, and what cpu features ggml sees |
| 2 permissions | what is granted, what the accessibility service is doing |
| 3 model | load time, architecture, vocabulary, template |
| 3b cpu / thread plan | the cpuset you are in and the pool that was planned |
| 4 chat template | the template renders and the assistant header appears |
| 5 / 5b decode speed | decode, prefill and sample times, with and without the grammar |
| 5c tool call | one grammar-constrained tool call, end to end |
| 6 final answer | one grammar-constrained plain answer |
| 7 tool execution | half the catalogue run directly, no model involved |
| 8 screen reading | an accessibility dump of what is on screen |
| 9 full agent round trip | ask a question, get an answer, tools included |

Step 7 exists to separate "the model is bad at tool calls" from "the phone
control plumbing is broken". Those are very different bugs and the report says
which one you have.

## Known limits

* A 350M model respects the protocol and still declines to use tools. That is
  the weights, not the code — see the README.
* Grammar sampling costs about 12 ms/token. The obvious next step is caching the
  grammar state between candidate evaluations instead of resetting it.
* KV prefix reuse is text-based, so any edit to history means a full re-prefill.
* The notification list is only what arrived since the listener connected.
* Screen reading on the lock screen returns nothing: Google hides the keyguard
  tree from accessibility, and no amount of code in this app changes that.
