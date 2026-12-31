# EhViewer 内置漫画翻译 — 实现说明

基于 `xiaojieonly/Ehviewer_CN_SXJ` 分支 `BiLi_PC_Gamer`（commit d8240f9，v2.0.2.11）改造。
本文件说明当前版本的翻译管线、参数和实测情况（2026-12-31 版）。

## 一句话流程

页面解码 → 本地 OCR（PP-OCRv6_manga / ML Kit）→ 聚类成文字块 → 占位/拟声过滤 →
按页 + 名词表拼提示词 → OpenAI 兼容 API 批量翻译 → 可疑块二次重试 →
擦除原文笔画（逐字局部背景 + 扩散 + 羽化）→ 按原框排版译文（白字黑外框）→ 写入页面位图并缓存。

## 1. OCR 引擎

### 默认：PP-OCRv6_manga（内置，约 23MB）

- 模型：[Kellenok/PP-OCRv6_manga](https://huggingface.co/Kellenok/PP-OCRv6_manga) v0.3（Apache-2.0），
  官方 PP-OCRv6 tiny det + small rec 的漫画微调版（Manga109-s 训练），支持日语 / 中文 / 英文。
- 文件内置在 `app/src/main/assets/ppocr/`：
  - `det.onnx`（manga_det FP32，1.8MB）
  - `rec.onnx`（manga_rec FP32，21.3MB）
  - `dict.txt`（19053 字，含平假名/片假名/汉字/拉丁）
- 首次运行从 assets 复制到 `files/ppocr/`，用 `.model_version` 标记做版本覆盖。
- 预处理/后处理（`PaddleOcrEngine`）：
  - 长边缩放到 960，32 倍数对齐；归一化 mean [0.485,0.456,0.406] / std [0.229,0.224,0.225]
  - DB 阈值：`thresh=0.15`、`box_thresh=0.25`、`unclip=1.4`
  - 连通域提取候选框，识别前竖排（高>宽×1.5）逆时针旋转 90°
  - 识别输入高 48，CTC 贪心解码，并计算每行平均置信度
- 实测（`ppocr_v6manga/test_v6manga.py` 离线复现）：
  - 日语（第 9 页原图）：「はぁはぁ…雄大、気持ちよかった?」「私?私も…」「気持ちよかったわ。」
    左列整段全部正确
  - 英语（第 5 页原图）：`UM... / ABOUT / AFTER / THIS... / CAN / WE... / HUH... / MMM, I / GUESS... / SO, / SHALL / WE? / IN A / WHILE?` 正确
  - 中文（官方中文版第 3 页原图）：两句整句正确

### 可选：ML Kit（系统自带）

- 日/中/韩/拉丁四个识别器（`createRecognizer(lang)` 按 sourceLang 选）。
- 页面小于 2600 宽时先放大到 2600 再 OCR（`ocrScale`），识别结果再缩回坐标。
- `detectLanguage` 检测假名/汉字/谚文/拉丁占比，和配置不一致时用对应识别器重跑一次。

### 引擎选择

- 设置里的 `OCR 引擎`（`mlkit` / `ppocr`）决定用哪套；当前偏好是 `ppocr`。
- 换上 PP-OCRv6_manga 后，日/中/英三种源语言都走同一个 ppocr 模型（不再在语言之间切换引擎）。
- 原来的 manga-ocr 下载引擎（约 141MB）只在 `mlkit` 引擎且 `sourceLang=ja` 时作为日文二次重读使用；
  设置里的「下载日漫 OCR 模型」按钮已删除（PP-OCRv6_manga 不需要下载）。

## 2. 聚类与过滤

- `clusterBlocks`：ML Kit 的同一 TextBlock 一定合并；跨块需要「像同一段」：
  - 横排：X 方向重叠 ≥ 50% 且竖直间隙 ≤ margin（`max(12, 页宽/45)`）
  - 竖排：Y 方向重叠 ≥ 50% 且水平间隙 ≤ margin
- 方向判定：按字符计数，`latin ≥ 4 且无假名/谚文 且 latin ≥ 汉字×2` 判 mostlyLatin 强制横排；
  其余用 `verticalCount` / 高宽比 / 日文方形气泡提示。
- **拟声词过滤**（`isSfxLike`）：日文源中，字号 ≥ 140、纯假名、去标点后 1~6 字的块视为 SFX，
  不送翻译（避免「ザワッ」被翻成句子）。
- ppocr 行的过滤：长度 <2 丢弃；英文源丢弃不含拉丁字母的行；超大框且文本 <6 字丢弃；
  OCR 框四周内缩 7%（抵消检测 unclip 的放大）。
- 已有中文页判定：目标中文且识别结果全是汉字无假名（且源语言不是 ja）→ 写 `.skip` 保持原图。

## 3. 翻译请求

### 提示词（默认 system prompt，可在设置里覆盖）

- 输入是同一页的 OCR 文本块 JSON 数组（按阅读顺序）。
- OCR 可能缺空格/错字/噪声，要按上下文还原。
- 断句/结巴（`N-NO!`、`Y-YEAH`、`TH-THEN`）要结合语境还原并保留迟疑语气。
- 口语/俚语/性词汇/委婉语 → 自然口语中文，保留语气与粗俗度。
- 日语专项：竖排从右到左、敬语/口语层级与第一人称（俺/僕/私/あたし）一致、
  敬称（さん/ちゃん/くん/先輩）统一、拟声词译成中文语气词。
- 日本人名（汉字名如 雄大、雪）是专有名词：照写，不按字面翻。
- 人名/术语跨页一致：同名的 OCR 拼写变体（YUKI / Yuk1 / YUKl）视为同一人。
- 附加页级上下文：
  - 上一页最后 2 块原文（`PAGE_TAILS` 静态缓存）
  - 整本名词表（见下）
- 返回 `JSON 字符串数组`，与输入等长同序。

### 名词表（glossary）

- 存在 `files/translation_glossary/<gid>.json`，格式 `[["原文","译文"], ...]`。
- 每页翻完后调用一次「更新名词表」：输入旧名词表 + 当前页原文/译文，
  让模型合并 OCR 变体、保留既有译法、加入新名字，输出新名词表。
- 触发频率：第 1–3 页每页都更新（并连问 3 次、按多数票 `mergeGlossaryRounds` 合并，稳定开局），
  之后每 6 页更新一次；条目上限定 120。
- 每页翻译时把整个名词表附在 system prompt 里（"Established character-name/term glossary..."）。
- 日志：`glossary updated page=N entries=M`。

### 可疑译文重试

- 首遍返回后逐块检查：空串 / 与原文相同 / 仍是纯拉丁 / 原文≥14 字而译文≤2 字 → 可疑。
- 可疑块单独再请求一次，附带 `ocr / first_attempt / prev / next` 与上一页结尾，让模型带上下文修正。
- 首次请求返回条数不符（多或少）时不再整页失败：补齐空串，留给重试兜底。

### 缓存 key

```
pageKey|sourceLang|targetLang|model|promptHash|direction|ts-<textStyle>|ppocr32|v4
```

- `pageKey` = `eh|<gid>|<index>` 或本地画廊的对应 key
- 任一配置变化（语言/模型/提示词/方向/样式/OCR 引擎）都会换新 key，旧缓存仍保留在缓存目录

## 4. 擦除与绘制

`drawBlock` 对每个文字块：

1. `estimateBackground` 取框周围一圈的主色作为背景色；`resolveTextStyle` 决定文字样式
   （当前全漫统一：白字 + 黑外框）。
2. `eraseGlyphPixels` 擦除原文字：
   - 蒙版：与背景色差 > 40 或亮度差 > 28 的像素，膨胀 1px；
   - 每个蒙版像素用周围非文字像素的局部平均色填充（采样半径 `max(6, min(16, 短边/5))`），
     无采样时退回整块背景平均色；
   - 8 轮 Jacobi 扩散柔化接缝；
   - 不做整块矩形填充、不做整框羽化——擦除范围只有字形本身。
3. 字号：从 8 往上试，取能放进原文字框的最大字号；
   上限 = min(页宽×0.16, max(24, 原文字号×1.3))。
4. 绘制：
   - 横排：`StaticLayout` 居中换行；
   - 竖排：按列从右往左逐字绘制（`drawVerticalBlock`）；
   - 描边：先画 Stroke（宽 = 字号×0.12，圆角连接）再画 Fill。
5. 竖排判定：`shouldDrawVertical(direction, sourceVertical, targetLang)`。

## 5. 阅读器菜单新增

- **译文方向：自动（点按切换）**（auto → 横排 → 竖排）
- **字体样式：白字黑边（全漫统一）**
- `漫画翻译设置…` 里：API 地址 / Key / 模型名 / **原文语言下拉**（自动检测 / 日语 / 英语 / 中文）/
  OCR 引擎 / 识图模型 / 目标语言 / 译文方向 / 自定义提示词 / 自动翻译开关。
- 其余原有：翻译本页、显示原文、翻译进度、缓存管理、预翻译整本。

## 6. 已知限制

- 擦除仍是像素级启发式：文字压在复杂渐变/纹理上时，可能出现残留笔画或颜色块；
- OCR 认错字（尤其是彩色/描边拟声字）无法完全避免；低置信度块可选识图模型重读（需配置 vision API）；
- 竖排/横排判断、双列合并仍是启发式，偶发合并/拆分错误；
- 名词表依赖模型输出质量；
- 没有做深度学习 inpainting。

## 7. 构建

```powershell
$env:JAVA_HOME='D:\AI\Tools\jdk21'
$env:ANDROID_HOME='D:\AI\Tools\android-sdk'
cd D:\AI\projects\Ehviewer_CN_SXJ
.\gradlew.bat --no-daemon app:assembleDebug
```

产物：`app\build\outputs\apk\appRelease\debug\app-appRelease-debug.apk`（约 174MB，含 23MB OCR 模型）。
