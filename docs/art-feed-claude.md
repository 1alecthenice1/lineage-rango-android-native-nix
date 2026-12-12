# Art feed × Claude: reading writing in artworks, with the phone's TPU as the preprocessor

The art feed (`extras/ArtFeed`, the page left of the home screen) can ask Claude about a card:

- **Tell me more** (build 26+): what the work shows, the artist, technique, symbolism, one
  interesting fact.
- **Read the text** (build 26+): finds the writing in a work (inscriptions, calligraphy,
  seals, signatures, captions). For each piece: where it is, an exact transcription in the
  original script, a romanisation, a translation and the script style.
- **Read text here** in the zoom view (build 26+): the same for the part you zoomed into.
- **Follow-up questions** under an answer, in the context of the answer.

From build 27, **Read the text** first runs an on-device text detector on the Tensor G5's
TPU. Claude then gets the whole work plus full-resolution crops of where the writing is.
The rest of this page is how that was decided, measured, and built. The Nix side is in
[android-native-nix](https://github.com/1alecthenice1/android-native-nix) `session/`:
`art-ask/`, `tpu-detect/` (with the conversion recipe), and `art-bench/` (the measurement
scripts).

## How it works (no API key, no tools)

```
art feed (system app)                    Nix-on-Droid (unprivileged nix_app)
  "Read the text" ──RUN_COMMAND──────▶   art-askd start <token>
  JPEG + catalogue data ──abstract──▶    art-ask  (Claude Agent SDK, the user's own
                          socket          Claude Code login)
                                           ├─ tpu-detect -p (child process, TPU)
                                           │    960×960 frame → text boxes
                                           ├─ overview + crops (Pillow)
  ◀── streamed answer (JSON lines) ──     └─ Claude: no tools, one turn
```

- **Token:** each start gets a fresh 32-byte token, and every request must carry it, so
  other apps can't spend the user's plan.
- **Socket:** the existing sepolicy rule that lets privileged apps reach `nix_app` sockets
  covers it (`patches/system/sepolicy` 0003). No new rule.
- **No tools:** Claude gets no tools at all: no MCP servers, no user settings, every
  permission request denied, one turn. Writing in an image is data to transcribe; the
  system prompt says so. The worst a prompt-injected picture can do is change the answer
  text.
- **Model:** Sonnet for everything by default; it is lighter on the plan. Reading can be
  switched to Opus for the hardest cursive (`ART_ASK_MODEL_READ`). The measurements below
  were made with Opus.

## The question

The phone has an otherwise idle TPU, and Claude has a resolution limit. Can an on-device
pass make Claude read writing in artworks better, the way phone camera apps do a fast local
pass before the heavy recognition?

Google publishes no Lens architecture. What ML Kit documents is the pattern: on-device
models for real-time and offline use, the cloud for harder scripts, and at least 16×16 px
per character.

### Method

- **Ground truth:** the Cleveland Museum of Art's Open Access API (CC0 images) returns
  `inscriptions[].inscription`, the museum's own transcription in the original script.
  - 40 works with CJK writing: hanging scrolls, handscrolls, fans, album leaves, ink cakes,
    mirrors, a jade tablet.
  - At most 2 per title family, and one work per transcription. A couplet listed as a pair
    plus left and right scrolls shares one transcription, and each half shows only half of
    it.
- **Metric:** character-weighted recall. The longest common subsequence between the
  museum's CJK characters and the CJK characters in Claude's answer, summed over all works
  and divided by the total transcription length.
  - Short marks of 4–6 characters would otherwise swing the mean by 0.2 per character.
- **Prompt:** Claude is asked exactly as the art feed asks: same system prompt, same read
  prompt, same catalogue lines (which never include the inscription), Opus.
- **Caveats:**
  - one run per variant;
  - some transcriptions include text the photo doesn't show legibly (colophons on
    mountings, marks on the back), which caps every variant's recall.

### Stage 0 — resolution alone

Claude 4.7 and later models accept images up to **2,576 px on the long edge or 4,784 visual
tokens** (one token per 28×28 px). Build 26 sent 1,568 px at JPEG quality 85.

| | 1,568 px, q85 (build 26) | 2,576 px / 4,784 tok, q92 |
|---|---|---|
| characters read, all 40 works | 15.2 % | **22.0 %** |
| works with ≥ 20 characters (21) | 12.9 % | **20.5 %** |
| input tokens / time per answer | 2,853 / 22 s | 4,764 / 27 s |

High resolution helps long texts. Short marks show no difference. Very long formats stay
out of reach: a 3,400 × 201 px handscroll is still only 152 px tall at the limit.

### Stage 1 — a "writing detected" badge from embeddings (rejected)

The feed already embeds images with EmbeddingGemma 2 text + vision on the TPU, for search.
So the test was whether whole-image similarity to prompts like "an inscription in Chinese
characters" vs "a landscape" can flag writing.

| | ROC AUC |
|---|---|
| CJK writing vs works without any inscription (still lifes, sculpture, vessels) | 0.934 |
| Latin-script writing (manuscripts, maps, lettering) vs the same | 0.980 |
| **CJK writing vs East Asian works without visible writing** | **0.699** (best single prompt 0.876) |
| the same with 3×3 tiles, best tile (10× the embeddings) | 0.743 (best prompt 0.891) |

**Why it fails:** the embedding partly encodes *East Asian style*, not writing, and a small
seal on a large screen is invisible at feed size. Good enough for "this is mostly text", not
for a badge that would hide or warn about "Read the text". Rejected.

### Stage 2 — a real text detector, gated before any TPU work

**[PP-OCRv5 mobile](https://huggingface.co/PaddlePaddle/PP-OCRv5_mobile_det_onnx)'s
detector** (DB, about 5 M parameters, Apache-2.0) was first run on a desktop CPU with ONNX
Runtime.

- **As a classifier it's no better:** it also draws boxes on branches, birds and figures.
- **Its boxes land on the writing:** every column of a kana letter, fan poems, seals,
  colophons along a mounting, labels on an ink set. For crops, a false box only costs
  tokens.

**Variant C** sends:
- Image 1: the whole work at 1,568 px;
- up to 6 labelled full-resolution details of the detected regions;
- a note that the detector can be wrong and that each piece should be reported once.

How the regions are built:
- boxes are merged when their padded rectangles overlap, then ranked by text area;
- crops are enlarged up to 2× to a 448 px short side;
- regions too big for Claude's limits are split along their length, not shrunk;
- formats longer than 2.5:1 are detected in overlapping sections.

| | 1,568 px | 2,576 px | **overview + crops** |
|---|---|---|---|
| characters read, all 40 works | 15.2 % | 22.0 % | **29.1 %** |
| works with ≥ 20 characters | 12.9 % | 20.5 % | **27.8 %** |
| input tokens / time per answer | 2,853 / 22 s | 4,764 / 27 s | 6,264 / 37 s |

**+32 % over the high-resolution single image and +91 % over build 26,** for +31 % input
tokens and +10 s. Per work: better on 12, worse on 7, the same on 21.
- **Biggest gains:** 341 tiny characters at the top of a hanging scroll (+0.53 recall), the
  3,400 × 473 handscroll (+0.35).
- **Biggest loss:** a portrait with 59 colophon boxes, more than the 6-detail cap (−0.13).

### A token budget instead of a fixed number of crops

The 6-detail cap cost recall on works with many inscriptions. In variant D, regions are
taken in rank order until all images reach 12,000 visual tokens. There are at most 16
details, which stays under the 20-image threshold where Claude's per-image limits get
stricter.

| | overview + 6 crops | **overview + crops to 12,000 tokens** |
|---|---|---|
| characters read, all 40 works | 29.1 % | **32.2 %** |
| works with ≥ 20 characters | 27.8 % | **30.9 %** |
| input tokens / time per answer | 6,264 / 37 s | 6,462 / 34 s |

The portrait with 59 colophon boxes gained +0.17. That is +111 % over build 26's single
1,568 px image. The art feed uses the token budget.

## Running the detector on the TPU

### Conversion

ONNX → TFLite in an aarch64 Python 3.11 container: onnx2tf 1.28.8, TensorFlow 2.19.1,
onnx 1.17, onnxsim.

1. **Make the model static.** The Paddle export's intermediate shapes clash once the input
   is fixed: ONNX Runtime fails with "Shape mismatch … {1,96,1,1} != {1,96,2,2}". Drop
   `graph.value_info` and the output dims, fix `x` to 1×3×960×960, and run onnxsim. That
   leaves 249 nodes: Conv, Add, Mul, HardSigmoid, Resize, ConvTranspose,
   GlobalAveragePool, Sigmoid. All TPU-friendly.
2. **Run onnx2tf offline.** It downloads sample images for its checks. Put a
   `calibration_image_sample_data_20x128x128x3_float32.npy` of your own images in its
   working directory, and pass `-cind x calib.npy <mean> <std>`.
3. **Check the result.** The float32 TFLite matches the original ONNX (max difference
   0.00094, identical text mask). The float16-weights model (2.4 MB) agrees on 99.99 % of
   the text mask.

### Compiling on the phone

Google's Tensor SDK (ahead-of-time compiler) is a gated beta for x86 Linux. It isn't needed:

- **The plugin is public:** the Maven package
  `com.google.ai.edge.litert:litert-npu-runtime-google-tensor` (Apache-2.0) ships
  `libLiteRtCompilerPlugin_google_tensor.so`. It's a thin layer over the phone's own
  compiler, `EdgeTpuCompilerCompileFlatbuffer` in `/vendor/lib64/libedgetpu_litert.so`,
  which is a public vendor library.
- **The runner:** LiteRT's general CompiledModel C API (`libLiteRt.so` from Maven
  `com.google.ai.edge.litert:litert` 2.4.0, headers from the release's `litert_cc_sdk.zip`,
  both Apache-2.0). Point `kLiteRtEnvOptionTagCompilerPluginLibraryDir` at the plugin and
  any plain `.tflite` is compiled for the TPU when the model is loaded.
  - The SDK ships `litert/build_common/build_config.h` only as a CMake template; generate
    it with GPU and NPU enabled.

**Results on the Tensor G5:**

| | compile at load | per 960×960 detection | vs the reference |
|---|---|---|---|
| CPU (XNNPACK) | — | 209–244 ms | exact |
| **TPU, float16-weights model** | 2.8 s | **11.5–13 ms** | text mask 99.96 %; crop regions match (IoU 0.92–1.0) |

About 17× the phone's CPU. The TPU computes in 16-bit, so a few single boxes split or merge
differently where the probability sits at the threshold. The merged, padded regions used for
crops come out the same.

### In the product

- **`tpu-detect -p`:** pipe mode. 960×960 RGB frames in, one JSON line of boxes out.
  - The DB post-processing runs in C: probability > 0.3, connected regions, mean ≥ 0.6,
    expanded by area × 1.5 / perimeter on the upright box.
  - libedgetpu prints on stdout, so the runner moves its own stdout to a private file
    descriptor first.
- **art-ask:**
  - Keeps `tpu-detect` running as a child process: the compile happens once per session,
    no socket, no new permission.
  - For "Read the text" and its follow-ups it sends the overview plus crops, up to a
    12,000-token budget.
  - With no detector or no writing found, it sends one image at Claude's limits.
  - "Read text here" crops and "Tell me more" stay one image.
- **Art feed (build 27):** for reading it sends up to 4,096 px at q92, so the crops are truly
  full resolution.

**Example, on the phone:** a 19th-century Korean calligraphy hanging scroll (The Met).
- Claude read both quatrains and recognised a line quoted from the Tang poet Li Shangyin.
- It read the three-column colophon, which is only a few pixels tall in the overview, almost
  completely.
- It read the signature, cautioning that the name doesn't match the catalogue's attribution.
- It located all three seals without guessing their text.

## Licences

| Part | Licence |
|---|---|
| PP-OCRv5 mobile detector (the converted TFLite is a derivative) | Apache-2.0 |
| LiteRT runtime + C API headers, Tensor dispatch library + compiler plugin | Apache-2.0 |
| EmbeddingGemma 2 (search, stage 1) | Gemma terms |
| Museum images in the measurements | CC0 (Cleveland Museum of Art Open Access) |

Nothing from Google Lens or ML Kit is used.

## Read with Claude: any image, its own app (build 28)

The same pipeline for images that aren't artworks, as a separate app (`extras/ReadClaude`,
`lineage.rango.read`). Pick an image, take a photo, or share one to it — a sign, menu, label,
page, handwriting or a screenshot — and a small screen shows the image, the transcription and
translation as it streams in, a Copy button and follow-up questions.

- art-ask gets `"context": "photo"`: an everyday system prompt (no artwork, no catalogue
  data), a reading prompt that keeps layout and prices and summarises long documents, and
  the same TPU text detector with overview + full-resolution details labelled as parts of
  "the image". Only reading and follow-ups on a reading.
- Its own art-ask instance (`art-askd start TOKEN 0 read` → socket `@lineage.rango.read`):
  each app has its own token, and one shared server would be replaced every time the other
  app asked.
- Same permissions as the art feed's Claude part: privileged (sepolicy 0003 lets priv apps
  reach the Nix app's sockets — no new rule) and Nix-on-Droid's RUN_COMMAND pre-granted; no
  framework permissions. "Take a photo" lets the camera app write one file in the app's
  cache through a private content provider — no gallery entry, no storage permission.
- Several pages (pick up to 6, share several, or "Add another page" after a photo) go as one
  request: each page at Claude's high-resolution limits, transcribed in order + a summary.
- **Read screen:** a quick-settings tile → Android's screen-capture consent (every time) → one
  frame → reading. A short foreground service holds the MediaProjection (Android 14+ rule).
- **Read mode in the camera** (patch to LineageOS's Aperture, `patches/packages/apps/Aperture`):
  a mode next to Photo / Video / Scan, shown only when Read with Claude is installed. Aperture's
  CameraX analyzer sends ~6 frames a second to Read with Claude's `CameraBridge` provider
  (signature permission: only this ROM's Aperture), which asks the TPU detector; boxes are drawn
  with CameraX's coordinate transform; a tap on a box takes a photo, cuts out the region and
  opens the reading; the shutter reads the whole view. The photo goes through a file descriptor
  (larger than a binder call allows).
- **The board reads first** (build 34): with `EDGE_URL` set, art-ask sends the parts where the TPU found
  writing (never the whole photo, unless it was cropped to its text) to the user's own board, whose NPU
  reads print in 0.5–3.5 s. That text is shown at once, marked "not checked yet"; Claude compares it with
  the image and returns corrections only, and the checked text takes its place (`{"replace":…}`).
  Handwriting, other languages, an unsure reading or no board: Claude reads the image as before. Measured
  on 7 generated documents (panel schedules, UPS logs, nameplates, labels): every number right both ways,
  3,526 + 380 tokens instead of 4,921 + 760; 36 of 36 planted wrong digits repaired. The board alone gets
  about 1 number in 100 wrong without noticing — hence the check.
  Checked on the phone with build 34: the checked text replaced the first reading.
- **Live camera** in Read with Claude (⋯ menu, the fallback): about 6 frames a second go to art-ask's `detect` request (TPU text boxes, no
  Claude); boxes are drawn over the preview; a tap takes a full-resolution photo, cropped to the
  box, read as a zoomed-in part.
- Nothing is stored beyond the one cache file per kind (photo, screen, live) unless the optional
  history is on (off by default; the app's own files, 100 readings max). The image goes to
  Claude on the user's own login.

### One server for all apps

art-ask runs once (`--shared`) for the art feed, Read with Claude and Bench: each app has its
own abstract socket and a token in its own private file (`~/.cache/art-ask/tokens/<app>`,
rewritten at each start, read per connection), and each socket takes only its app's kind of
request (artwork / photo / article). A server of an outdated version is replaced on the next
start; dev copies (TCP) keep a process of their own.
- Check on a computer without the TPU (single-image fallback), Sonnet: a German café sign
  with a closing notice and a price list was transcribed exactly, layout and prices kept,
  in 8 s.

## Limits and next ideas

- **Sonnet:** the crop gains were measured with Opus. How Sonnet, now the default, reads
  the same 40 works is not measured yet.
- **Detection is axis-aligned** after the expansion. That's fine for regions, not for
  reading single tilted lines.
- **Recognition stays with Claude.** PP-OCRv5's mobile recogniser on the same 40 works
  reads 9.0 % of the characters, vs Claude's 32.2 % with crops. It works partly on clear
  regular script, but gives nothing or wrong characters on cursive, seal script and small
  writing, and simplifies traditional characters. So there is no on-device "draft"; that
  would need a recogniser trained on calligraphy.
- **The measurements are one run per variant.** Repeats would show the run-to-run noise.
