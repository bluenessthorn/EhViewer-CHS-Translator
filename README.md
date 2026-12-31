# EhViewer Real-time In-Page Manga Translation（实时嵌字漫画翻译）

**English** | [简体中文](README.zh-CN.md)

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)

> **Wish the manga you are reading could simply translate itself — right inside the page?**

This is a modified build of [Ehviewer_CN_SXJ](https://github.com/xiaojieonly/Ehviewer_CN_SXJ) with a complete manga translation pipeline built into the reader. When a page appears, it runs on-device OCR, sends the recognized text to **your own OpenAI-compatible API**, erases only the original glyph pixels, and draws the translation back into the page image. The translated page is cached, so revisiting it is instant and costs no extra API calls.

Because the translation lives in the page bitmap itself, it turns, scrolls, and zooms with the manga — no screen-coordinate overlay floating above the reader.

![Transparent translation rendered over a gradient bubble](docs/screenshots/transparent-erase.png)

## Why this fork

- You read manga in English, Japanese, or other languages and want Chinese translations without leaving the page.
- You already have an OpenAI-compatible API (DeepSeek, OpenAI, Zhipu, SiliconFlow, Ollama, ...) and want to plug it in.
- You care about layout: vertical Japanese should stay vertical, original and translation should be easy to switch between, and background removal should not leave big white rectangles.
- You want local manga OCR for vertical Japanese text, with no cloud OCR service required.

## Features

- **Automatic page translation** — after a page is decoded, text blocks (speech bubbles, narration, inner monologue, footer text) are recognized and translated in the background, then replaced on the page. Results are cached per page.
- **Bring your own API** — any OpenAI-compatible `/chat/completions` endpoint. Configure Base URL, API key, model name, target language and system prompt in the app. Base URLs without `https://` or with a `domain.v1` typo are normalized automatically.
- **On-device OCR** — bundled **PP-OCRv6_manga** (~23 MB, Japanese / Chinese / English; fine-tuned for manga lettering and vertical text), no download needed. System ML Kit (Japanese / Chinese / Korean / Latin recognizers) is also selectable.
- **Source-language dropdown** — Automatic / Japanese / English / Chinese (only languages the current model supports).
- **Vertical source → vertical translation** — blocks are classified as vertical using line-box orientation, merged-block aspect ratio and a Japanese multi-column shape hint. Vertical translations are laid out in right-to-left columns. Reader menu has a **translation direction** toggle (auto → horizontal → vertical).
- **Unified white text with black outline** — every translation is drawn with a black stroke (≈0.12 × font size) and white fill; a font-style button is kept in the menu (currently fixed to this style).
- **Per-glyph background erase** — glyph pixels (fill + outline) are detected by contrast, filled with the local background average and smoothed with 8 Jacobi iterations; no solid rectangle, no hard edges.
- **Font sizing matches the source box** — largest size from 8 upward that still fits the original text box, capped by page width and the original font size.
- **Page context + per-gallery glossary** — every request carries the tail of the previous page; the app maintains a character-name / term glossary (`files/translation_glossary/<gid>.json`), updated densely on the first pages then every 6 pages (first pages use multiple runs merged by majority vote).
- **Colloquial prompt** — Japanese / English slang, sexual vocabulary and euphemisms are translated into natural spoken Chinese; broken/stammered lines keep their hesitation; Japanese personal names stay as written.
- **SFX skip** — large kana-only short blocks (e.g. ザワッ) are treated as sound effects, left untouched and not translated.
- **Suspicious-translation retry** — blocks whose first result is empty / unchanged / still Latin / absurdly short are re-requested with neighbour context.
- **Original / translation toggle** — the reader menu has a “Show original” checkbox. Switch to the untouched page and back to the cached translation instantly, with no extra OCR or API request.
- **Skip pages that are already Chinese** — when the target is Chinese and OCR finds Han characters with no kana, the page is treated as already translated, left untouched, and marked with a `.skip` file.
- **Manual controls** — “Translate this page (force retranslate)”, “Auto-translate pages” toggle, “Translation progress” (cached X / N, plus pre-translate uncached pages), “Translation cache manager”, and “Pre-translate whole book (background)”.
- **Cache manager** — lists cached pages and storage size per gallery, allows deleting one gallery’s cache or clearing everything; old entries without metadata are grouped under “Legacy / ungrouped cache”.
- **Visible failures** — the translation progress dialog shows the most recent error (for example invalid API key or URL) instead of failing silently.
- **No forced page redownload** — switching original/translation or retranslating re-decodes the already fetched page instead of forcing an online gallery to download it again.

## Screenshots

| Original mode (can toggle back) | Translation embedded in the page |
| --- | --- |
| <img src="docs/screenshots/original-mode.png" width="270" /> | <img src="docs/screenshots/translated-mode.png" width="270" /> |

| Vertical Japanese → vertical Chinese | Reader menu |
| --- | --- |
| <img src="docs/screenshots/vertical-translation.png" width="270" /> | <img src="docs/screenshots/emulator-reader-menu.png" width="270" /> |

> Screenshots use synthetic test pages; the translated sentences in some screenshots come from a local mock server and are for layout verification only. With a real API the text is whatever the model returns.

## Requirements

- Android 6.0+ (minSdk 23; built with compileSdk 35, targetSdk 30); arm64 devices recommended
- The project builds with JDK 21, Android SDK platform 35, build-tools 35.0.0, CMake 3.22.1 and NDK 28.2.13676358
- OCR model (PP-OCRv6_manga, ~23 MB) is bundled in the APK — no extra download
- An OpenAI-compatible API endpoint, API key and model name

## Installation and first run

1. Build the APK from source (see **Build from source** below) and install it — or download it from a GitHub Release if one has been published. The debug build uses package name `com.xjs.ehviewer.debug`, so it can be installed alongside the original app.
2. Open any gallery (online, local directory or archive).
3. Tap the upper-middle third of the reading screen to open the reader menu, then choose **漫画翻译设置… (Manga translation settings)**.
   - **API URL**: the provider's **Base URL**, usually ending in `/v1` — for example `https://api.deepseek.com/v1`. The app appends `/chat/completions` automatically. See the detailed rules below.
   - **API Key**: one key on a single line (for example `sk-...`); do not paste cookies or multi-line text
   - **Model**: exactly as shown by your provider, e.g. `deepseek-chat`
   - **Source language**: dropdown Auto / Japanese / English / Chinese (languages supported by PP-OCRv6_manga)
   - **Target language**: `简体中文` by default (editable)
   - **OCR engine**: `ppocr` (built-in PP-OCRv6_manga, no download)
4. Turn pages normally; translation starts automatically. Tap **翻译本页** to force retranslation of the current page.
5. To translate ahead of time, tap **预翻译整本（后台）…**.
6. To compare with the source, tick **显示原文**; untick it to return to the translation.

## API address rules (OpenAI-compatible format)

### The short rule

Fill **API URL** with the provider's **Base URL** (usually ends with `/v1`), and the app will append `/chat/completions` for you.

![OpenAI-compatible API settings example](docs/screenshots/api-settings-example.png)

| What you type in API URL | Final request URL used by the app | Result |
| --- | --- | --- |
| `https://api.deepseek.com/v1` ✅ **recommended** | `https://api.deepseek.com/v1/chat/completions` | Correct |
| `https://api.deepseek.com/v1/chat/completions` ✅ | `https://api.deepseek.com/v1/chat/completions` | Correct (full endpoint) |
| `https://api.deepseek.com` ✅ | `https://api.deepseek.com/v1/chat/completions` | Correct (the app adds `/v1`) |
| `https://example.com/api/paas/v4/chat/completions` ✅ | same | Correct for providers whose path is not `/v1` |
| `api.deepseek.com.v1` ❌ | (new versions try to auto-fix to `https://api.deepseek.com/v1`) | Wrong input — dots instead of slashes; do not rely on auto-fix |
| `https://api.deepseek.com/v1/chat/completions?x=1` ❌ | not supported | Remove query strings and whitespace |
| `sk-...` pasted into **API URL** ❌ | — | The key belongs in the **API Key** field, not the URL field |

Notes:

- Always use a real protocol: `https://` (or `http://` only for a local service such as Ollama at `http://127.0.0.1:11434/v1`).
- `https://api.deepseek.com.v1` is **wrong**: the path separator is a slash `/`, so it must be `https://api.deepseek.com/v1`.
- **API Key** must be a single line, normally starting with `sk-`. Do not paste a cookie, HTML, or multi-line text; a newline in the header makes the request fail immediately.
- **Model** must be the exact model ID accepted by the provider, e.g. `deepseek-chat`, not the display name on the website.
- The target protocol is the standard OpenAI Chat Completions API: `POST <API URL>/chat/completions`, header `Authorization: Bearer <API Key>`, JSON body `{"model": "...", "messages": [...], "stream": false}`. The app sends all text blocks of a page as a JSON array and instructs the model to return a JSON array of strings in the same order; a provider whose response cannot be parsed that way will show an error in **翻译进度…** and leave the page untranslated.

### Common provider examples

| Provider | API URL (Base URL) | Model example | Notes |
| --- | --- | --- | --- |
| DeepSeek | `https://api.deepseek.com/v1` | `deepseek-chat` | verified in this project |
| OpenAI | `https://api.openai.com/v1` | `gpt-4o-mini` (or any chat model on your account) | needs your own OpenAI key |
| SiliconFlow | `https://api.siliconflow.cn/v1` | the model ID from its console | |
| Ollama (local) | `http://127.0.0.1:11434/v1` | the local model name, e.g. `qwen2.5:7b` | HTTP is allowed; device must reach the host |
| Zhipu GLM | `https://open.bigmodel.cn/api/paas/v4/chat/completions` | model ID from its console | full endpoint because its path is `/api/paas/v4`, not `/v1` |

> If your provider gives a Base URL with a non-standard path (not ending in `/v1`), enter the **complete chat completions URL** ending in `/chat/completions`. API keys are never included in this repository.

## Reader menu

Tap the upper-middle third of the reading page:

1. **漫画翻译设置…** — API settings, source-language dropdown, OCR engine, target language, prompt, auto-translate switch, clear all cached translations.
2. **翻译本页（强制重翻）** — delete the current page’s cached translation and redo OCR + API even when auto-translate is off.
3. **显示原文（勾选=原文，不勾=译文）** — toggle between the original image and cached translation for the current and following pages.
4. **译文方向：自动（点按切换）** — auto → horizontal → vertical.
5. **字体样式** — currently unified “white text with black outline”.
6. **自动翻译页面（翻页后自动识别）** — global auto-translate switch.
7. **翻译进度…** — shows `cached X / N`, offers “pre-translate uncached pages”, and shows the latest translation error.
8. **译图缓存管理…** — list cached pages / size per gallery and delete gallery cache or all cache.
9. **预翻译整本（后台）…** — queue translation of the entire book, with a live progress dialog.

## How it works

1. A page image is decoded by the gallery provider; `TranslationManager` intercepts the decoded image.
2. OCR: **PP-OCRv6_manga** by default (manga fine-tune of PP-OCRv6 tiny det + small rec, bundled 23 MB); system ML Kit selectable.
3. `clusterBlocks` merges lines: same ML Kit TextBlock always; cross-block only when X/Y overlap ≥ 50% and gap ≤ margin.
4. Filters: large kana-only SFX skipped (`isSfxLike`), tiny/noise/over-large-empty boxes dropped, non-Latin lines dropped for English source.
5. If target is Chinese and OCR text is Han with no kana (and source isn’t ja), the page is marked already Chinese (`.skip`) and left unchanged.
6. All blocks are sent as a JSON array together with the **previous page tail** and the **gallery glossary** to the OpenAI-compatible API; an equal-length JSON string array is expected.
7. Suspicious results (empty / unchanged / still Latin / far too short) are re-requested with neighbour context.
8. Translation is drawn into the page:
   - `eraseGlyphPixels`: local background average fill + 8 Jacobi smoothing passes (no solid block, no rectangle feather);
   - font size grows from 8 to the largest size that fits the original box;
   - unified white text with black outline (stroke first, then fill);
   - horizontal: `StaticLayout`; vertical: columns right-to-left.
9. Cache: `files/translation_cache/<hash>.jpg` (+ `.meta`), skipped pages `.skip`, glossary `files/translation_glossary/<gid>.json`. Revisited pages hit the cache directly.

## Build from source

```powershell
git clone <this-repository-url> EhViewer-CHS-Translator
cd EhViewer-CHS-Translator

# Create local.properties with sdk.dir pointing to your Android SDK
# local.properties is git-ignored and must not be committed.
$env:JAVA_HOME = 'C:\path\to\jdk-21'
$env:ANDROID_HOME = 'C:\path\to\Android\Sdk'
.\gradlew.bat --no-daemon app:assembleDebug
```

Output APK: `app\build\outputs\apk\appRelease\debug\app-appRelease-debug.apk`.

On Linux/macOS use `./gradlew app:assembleDebug`. First build downloads Gradle dependencies and the ML Kit / ONNX Runtime artifacts.

## Project structure and changes

New files:

- `app/src/main/java/com/hippo/ehviewer/translation/TranslationConfig.java` — preferences, URL normalization, cache directory helpers
- `app/src/main/java/com/hippo/ehviewer/translation/TranslationManager.java` — OCR orchestration, clustering, SFX filter, prompts, glossary, retry, erase/draw, cache
- `app/src/main/java/com/hippo/ehviewer/translation/PaddleOcrEngine.java` — PP-OCRv6_manga ONNX det + rec (assets/ppocr)
- `app/src/main/java/com/hippo/ehviewer/translation/MangaOcrEngine.java` — legacy manga-ocr engine (only for ML Kit + Japanese source)
- `app/src/main/java/com/hippo/ehviewer/translation/TranslationSettingsDialog.java` — settings dialog
- `app/src/main/assets/ppocr/` — PP-OCRv6_manga models (det 1.8 MB / rec 21.3 MB / dict 76 KB)
- `docs/TRANSLATION.md` — implementation and test notes
- `docs/screenshots/` — screenshots used in this README

Modified files:

- `app/build.gradle` — ML Kit text recognition (Japanese/Chinese/Korean/Latin 16.0.1) and `onnxruntime-android:1.19.0`
- `app/src/main/java/com/hippo/ehviewer/gallery/{EhGalleryProvider,DirGalleryProvider,ArchiveGalleryProvider}.java` — connect decoded pages to the translator, expose page/gallery keys
- `app/src/main/java/com/hippo/lib/glgallery/GalleryProvider.java` — `translateAgain` / `refreshPage`, forced-retranslate tracking, gallery metadata hooks
- `app/src/main/java/com/hippo/ehviewer/ui/GalleryActivity.java` — reader menu, progress dialog, cache manager, pre-translate-all, original/translation toggle, auto-translate toggle
- `app/src/main/res/layout/dialog_gallery_menu.xml` — translation menu entries
- `app/src/main/res/xml/network_security_config.xml` — allow cleartext HTTP for local/LAN API endpoints

For detailed notes see [docs/TRANSLATION.md](docs/TRANSLATION.md).

## Verification

- Build: `.\gradlew.bat --no-daemon app:assembleDebug` succeeds.
- Emulator (Android 11 x86_64): synthetic Japanese horizontal and vertical pages translated with a mock OpenAI-compatible server; cache hit verified; original/translation toggle verified without extra API calls; progress dialog and cache manager verified; Japanese manga-ocr model download and recognition verified; Chinese-page skip verified.
- Real device (Xiaomi 2210132C, Android 16): debug APK installed; with a real DeepSeek API (`https://api.deepseek.com/v1`, model `deepseek-chat`) two English test pages were translated and rendered in the page; logs showed no `MangaTranslator` errors.
- Known gaps: see below.

## Known limitations

- OCR: PP-OCRv6_manga can still misread stylized colored SFX or tiny text; ML Kit is weak on vertical Japanese. Minimum box size is 8 px, but misses still happen.
- Erasure is a pixel-level heuristic: on very complex backgrounds faint strokes or slight patches may remain. No deep inpainting is done.
- Vertical detection is heuristic (line-box orientation, block aspect ratio, Japanese multi-column square hint); unusual mixed layouts may be misclassified, and a two-column bubble may occasionally be merged.
- The glossary depends on model output quality and update cadence (every page for the first 3 pages, then every 6 pages); cross-page context is only the previous page tail + glossary.
- Only the “target is Chinese and page is already Chinese” auto-skip is implemented; source-language selection is manual.
- Cache keys include source/target/model/prompt/direction/style/OCR engine/version; changing any of them creates a new cache entry, so clear old cache entries in the cache manager.
- The legacy manga-ocr model (~141 MB, no longer used) may still sit in `files/manga_ocr/` and can be deleted manually.
- The provided APK uses the debug signing key and package suffix `.debug`; configure a release signing key for a production build.
- Some online image sources with hotlink/access restrictions may still fail to load, independent of translation.

## License and third-party notices

- This project is a modified work of [xiaojieonly/Ehviewer_CN_SXJ](https://github.com/xiaojieonly/Ehviewer_CN_SXJ) and is distributed under the **GNU General Public License v3**; see [LICENSE](LICENSE).
- Upstream EhViewer by Hippo Seven and Ehviewer_CN_SXJ maintainers.
- Bundled manga OCR model: [Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3 (Apache-2.0, manga fine-tune of PaddleOCR PP-OCRv6 tiny det + small rec).
- Legacy manga OCR (optional): [l0wgear/manga-ocr-2025-onnx](https://huggingface.co/l0wgear/manga-ocr-2025-onnx), based on [kha-white/manga-ocr](https://github.com/kha-white/manga-ocr); ONNX inference approach referenced from [xujunjiex/StarFlow](https://github.com/xujunjiex/StarFlow) (LGPL-3.0).
- Google ML Kit Text Recognition v2, Microsoft ONNX Runtime, PaddleOCR (Apache-2.0).
- No API key is embedded: users supply their own OpenAI-compatible API credentials.
- Third-party components and notices: [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md); contribution guide: [CONTRIBUTING.md](CONTRIBUTING.md); changelog: [CHANGELOG.md](CHANGELOG.md).
