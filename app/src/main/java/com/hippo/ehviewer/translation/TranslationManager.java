package com.hippo.ehviewer.translation;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.Base64;
import android.util.Log;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions;
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;
import com.hippo.ehviewer.EhApplication;
import com.hippo.lib.image.Image;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Built-in manga translator.
 *
 * Takes an original page {@link Image}, runs ML Kit OCR on it, translates the
 * detected text blocks with an OpenAI compatible chat API, draws the translated
 * text back into the page bitmap (covering the original text), caches the
 * translated page on disk and hands the translated {@link Image} to the reader.
 *
 * Because the translated page is a normal page image, it scrolls / zooms /
 * turns pages together with the comic content.
 */
public final class TranslationManager {

    private static final String TAG = "MangaTranslator";

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(2);
    private static final Set<String> IN_FLIGHT = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private static volatile String sLastError;

    /** Last source lines of recently translated pages, keyed by pageKey ("eh|gid|index"). */
    private static final Map<String, String> PAGE_TAILS = Collections.synchronizedMap(
            new LinkedHashMap<String, String>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > 128;
                }
            });

    private static String previousPageKey(String pageKey) {
        if (pageKey == null) {
            return null;
        }
        int i = pageKey.lastIndexOf('|');
        if (i < 0) {
            return null;
        }
        try {
            int n = Integer.parseInt(pageKey.substring(i + 1));
            if (n <= 0) {
                return null;
            }
            return pageKey.substring(0, i + 1) + (n - 1);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Human readable description of the most recent translation failure, or null. */
    public static String getLastError() {
        return sLastError;
    }

    private TranslationManager() {
    }

    public interface Callback {
        void onImage(Image image);
    }

    /**
     * Route a freshly decoded page through the translator.
     * The callback may be called once (original or cached translation) or twice
     * (original first, then the freshly translated page).
     */
    public static void handle(String pageKey, final Image original, final Callback callback) {
        handle(pageKey, original, callback, false);
    }

    /**
     * @param force true for a manual "translate this page" action: ignore and
     *              overwrite any cached translation, and work even when the
     *              automatic translation switch is off.
     */
    public static void handle(String pageKey, final Image original, final Callback callback, boolean force) {
        handle(pageKey, null, null, original, callback, force);
    }

    public static void handle(String pageKey, final String galleryKey, final String galleryLabel,
                              final Image original, final Callback callback, boolean force) {
        final Context context = EhApplication.getInstance();
        final TranslationConfig cfg = TranslationConfig.load(context);
        if (original == null) {
            return;
        }
        if ((!force && !cfg.isReady()) || cfg.baseUrl == null || cfg.baseUrl.isEmpty()
                || Boolean.TRUE.equals(original.getAnimated())) {
            callback.onImage(original);
            return;
        }

        final String cacheKey = buildCacheKey(pageKey, cfg);
        final String cacheBase = sha1(cacheKey);
        final File cacheDir = TranslationConfig.cacheDir(context);
        final File cacheFile = new File(cacheDir, cacheBase + ".jpg");
        final File skipFile = new File(cacheDir, cacheBase + ".skip");
        final File metaFile = new File(cacheDir, cacheBase + ".meta");
        final boolean showOriginal = !force && cfg.showOriginal;

        if (!force && skipFile.exists()) {
            // This page was already detected as being in the target language.
            callback.onImage(original);
            return;
        }

        if (!force && cacheFile.exists() && cacheFile.length() > 0) {
            if (showOriginal) {
                // Original-view mode: keep the original page on screen even though
                // a translated image already exists in the cache.
                callback.onImage(original);
                return;
            }
            Bitmap cached = BitmapFactory.decodeFile(cacheFile.getAbsolutePath());
            if (cached != null) {
                Image translated = Image.create(cached);
                if (translated != null) {
                    callback.onImage(translated);
                    original.recycle();
                    return;
                }
                cached.recycle();
            }
        }

        // The reader's LRU image cache can recycle the original Image as soon as it
        // is shown (that produced "null cannot be cast to Drawable" failures), so
        // copy the bitmap synchronously before handing the original over.
        Bitmap sourceCopy = copyImageToBitmap(original);
        // Show the original page immediately, translate in background.
        callback.onImage(original);
        if (!IN_FLIGHT.add(cacheKey)) {
            if (sourceCopy != null) {
                sourceCopy.recycle();
            }
            return;
        }
        if (sourceCopy == null) {
            IN_FLIGHT.remove(cacheKey);
            return;
        }
        EXECUTOR.execute(() -> {
            try {
                boolean[] alreadyTarget = new boolean[1];
                Bitmap translatedBitmap = translateBitmap(context, cfg, sourceCopy, alreadyTarget, pageKey);
                sourceCopy.recycle();
                if (translatedBitmap == null) {
                    if (alreadyTarget[0]) {
                        try {
                            if (!skipFile.exists()) {
                                skipFile.createNewFile();
                            }
                            writeCacheMeta(metaFile, galleryKey, galleryLabel, pageKey);
                        } catch (Throwable ignored) {
                        }
                    }
                    return;
                }
                if (saveJpeg(translatedBitmap, cacheFile)) {
                    writeCacheMeta(metaFile, galleryKey, galleryLabel, pageKey);
                    Image translated = Image.create(translatedBitmap);
                    if (translated != null) {
                        sLastError = null;
                        boolean showOriginalNow = !force && TranslationConfig.load(context).showOriginal;
                        if (showOriginalNow) {
                            // Mode was original while the page finished translating:
                            // keep caching, but don't replace the page on screen.
                            translated.recycle();
                        } else {
                            callback.onImage(translated);
                        }
                        return;
                    }
                }
                translatedBitmap.recycle();
            } catch (Throwable t) {
                sLastError = t.getClass().getSimpleName() + ": " + t.getMessage();
                Log.w(TAG, "translate page failed: " + cacheKey, t);
            } finally {
                IN_FLIGHT.remove(cacheKey);
            }
        });
    }

    /**
     * Take an independent ARGB_8888 copy of the Image (same as toBitmap but
     * safe to call while the Image is still owned by the reader).
     */
    private static Bitmap copyImageToBitmap(Image image) {
        if (image == null) {
            return null;
        }
        try {
            Drawable drawable = image.getDrawable();
            try {
                if (drawable instanceof BitmapDrawable) {
                    Bitmap bmp = ((BitmapDrawable) drawable).getBitmap();
                    return bmp.copy(Bitmap.Config.ARGB_8888, true);
                }
                int w = Math.max(1, drawable.getIntrinsicWidth());
                int h = Math.max(1, drawable.getIntrinsicHeight());
                Bitmap result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(result);
                drawable.setBounds(0, 0, w, h);
                drawable.draw(canvas);
                return result;
            } finally {
                image.release();
            }
        } catch (Throwable t) {
            Log.w(TAG, "copy original bitmap failed", t);
            return null;
        }
    }

    // ---------------------------------------------------------------------
    // Translation pipeline
    // ---------------------------------------------------------------------

    private static final class TextBlock {
        final Rect rect;
        String source;
        String translated;
        int originalFontPx;
        boolean vertical;
        float confidence = -1f;

        TextBlock(Rect rect, String source, int originalFontPx, boolean vertical) {
            this.rect = rect;
            this.source = source;
            this.originalFontPx = originalFontPx;
            this.vertical = vertical;
        }
    }

    private static void addRawText(List<RawText> out, Rect box, String text, int maxW, int maxH,
                                   int blockId, float confidence) {
        if (box == null || text == null) {
            return;
        }
        text = text.trim();
        if (text.isEmpty() || box.width() < 8 || box.height() < 8) {
            return;
        }
        if (box.left < 0 || box.top < 0 || box.right > maxW || box.bottom > maxH) {
            box = new Rect(Math.max(0, box.left), Math.max(0, box.top),
                    Math.min(maxW, box.right), Math.min(maxH, box.bottom));
            if (box.width() < 8 || box.height() < 8) {
                return;
            }
        }
        out.add(new RawText(box, text, blockId, confidence));
    }

    private static Bitmap translateBitmap(Context context, TranslationConfig cfg, Bitmap source,
                                          boolean[] alreadyTarget, String pageKey) throws Exception {
        Bitmap work = source.copy(Bitmap.Config.ARGB_8888, true);
        if (work == null) {
            return null;
        }

        String requestedLang = normalizeSourceLang(cfg.sourceLang);
        List<RawText> rawTexts;
        String usedLang = requestedLang;

        // PP-OCR now bundles the PP-OCRv6_manga model (Japanese + Chinese), so it is
        // used for every source language when selected.
        if (TranslationConfig.ENGINE_PPOCR.equals(cfg.ocrEngine)) {
            // PaddleOCR ONNX engine: PP-OCRv5 mobile det + PP-OCRv6 tiny rec.
            List<RawText> ppRaw = new ArrayList<>();
            boolean english = usedLang.equals("en");
            long pagePixels = (long) work.getWidth() * work.getHeight();
            int dropped = 0;
            for (PaddleOcrEngine.Line line : PaddleOcrEngine.recognize(context, work)) {
                String t = line.text == null ? "" : line.text.trim();
                if (t.length() < 2) {
                    dropped++;
                    continue; // single stray glyph picked up from the artwork
                }
                if (english && !hasLatinLetter(t)) {
                    dropped++;
                    continue; // CJK noise from line art / screentone
                }
                Rect r = new Rect(line.rect);
                if ((long) r.width() * r.height() > pagePixels * 0.05 && t.length() < 6) {
                    dropped++;
                    continue; // huge box with almost no text
                }
                // The detector's unclip+CROP_PAD box is ~1.25x the actual glyph
                // extent; trim it back a little so merged blocks aren't too wide.
                int insetX = Math.min(Math.round(r.width() * 0.07f), Math.max(0, r.width() / 2 - 8));
                int insetY = Math.min(Math.round(r.height() * 0.07f), Math.max(0, r.height() / 2 - 8));
                r.inset(insetX, insetY);
                addRawText(ppRaw, r, t, work.getWidth(), work.getHeight(), -1, line.confidence);
            }
            rawTexts = ppRaw;
            Log.d(TAG, "ocr engine=ppocr raw=" + rawTexts.size() + " dropped=" + dropped);
        } else {
            // ML Kit under-reads stylised comic lettering on the reader's decoded page
            // (often already downscaled). OCR an upscaled copy when the page is small.
            float ocrScale = 1f;
            Bitmap ocrBitmap = work;
            int ow = work.getWidth();
            if (ow > 0 && ow < 2600) {
                ocrScale = Math.min(2.5f, 2600f / ow);
                int nw = Math.max(1, Math.round(ow * ocrScale));
                int nh = Math.max(1, Math.round(work.getHeight() * ocrScale));
                Bitmap up = Bitmap.createScaledBitmap(work, nw, nh, true);
                if (up != null && up != work) {
                    ocrBitmap = up;
                } else {
                    ocrScale = 1f;
                }
            }
            float invScale = 1f / ocrScale;
            int workW = work.getWidth();
            int workH = work.getHeight();
            rawTexts = runOcr(ocrBitmap, requestedLang, invScale, workW, workH);
            String detectedLang = detectLanguage(rawTexts);
            if (detectedLang != null && !detectedLang.equals(requestedLang)) {
                // The configured recognizer guessed the wrong script (for example the
                // Japanese recognizer on an English page, or Latin on Japanese): run the
                // matching model once and use its text.
                List<RawText> retry = runOcr(ocrBitmap, detectedLang, invScale, workW, workH);
                if (!retry.isEmpty()) {
                    rawTexts = retry;
                    usedLang = detectedLang;
                }
            }
            if (ocrBitmap != work) {
                ocrBitmap.recycle();
            }
            Log.d(TAG, "ocr engine=mlkit lang cfg=" + cfg.sourceLang + " used=" + usedLang
                    + " detected=" + (detectedLang == null ? "unknown" : detectedLang)
                    + " raw=" + rawTexts.size() + " scale=" + ocrScale);
        }
        // ML Kit tends to return every vertical column (and sometimes pieces of a
        // column) as a separate block. Merge nearby blocks into one paragraph so
        // the whole bubble is translated and laid out as a single text unit.
        int margin = Math.max(12, work.getWidth() / 45);
        boolean preferVertical = usedLang.equals("ja");
        List<TextBlock> blocks = clusterBlocks(rawTexts, margin, preferVertical);
        if (blocks.isEmpty()) {
            work.recycle();
            return null;
        }

        // Drop SFX (onomatopoeia) blocks for Japanese: big kana-only blocks such as
        // ザチキャ / ドキドキ are sound effects, not dialogue. Translating them
        // produced nonsense sentences; leave the original art untouched.
        if ("ja".equals(usedLang)) {
            for (int i = blocks.size() - 1; i >= 0; i--) {
                TextBlock b = blocks.get(i);
                if (isSfxLike(b)) {
                    Log.d(TAG, "skip sfx block: " + b.source);
                    blocks.remove(i);
                }
            }
            if (blocks.isEmpty()) {
                work.recycle();
                return null;
            }
        }

        // If the target is Chinese and the page's text already looks Chinese
        // (Han characters, no kana), leave the page untouched: it is likely an
        // already translated Chinese manga. No API call will be made.
        if (isChineseTarget(cfg.targetLang) && !"ja".equals(requestedLang) && looksLikeChinese(blocks)) {
            alreadyTarget[0] = true;
            work.recycle();
            return null;
        }

        // Vision fallback: blocks whose OCR confidence is low can be re-read by an
        // optional vision model (OpenAI-compatible chat completions with image_url).
        if (cfg.visionBaseUrl != null && !cfg.visionBaseUrl.isEmpty()
                && cfg.visionModel != null && !cfg.visionModel.isEmpty()) {
            for (TextBlock b : blocks) {
                if (b.confidence >= 0 && b.confidence < 0.75f) {
                    try {
                        String vt = visionTranscribe(cfg, source, b.rect);
                        if (vt != null && !vt.trim().isEmpty()) {
                            Log.d(TAG, "vision re-read conf=" + b.confidence + " text="
                                    + vt.replace('\n', ' '));
                            b.source = vt.trim();
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "vision transcribe failed", t);
                    }
                }
            }
        }

        // For Japanese, re-read each merged text region with the manga-specific
        // OCR model when available. ML Kit struggles badly with vertical text;
        // manga-ocr reads vertical multi-column bubbles correctly.
        String lang = usedLang;
        if (lang.equals("ja") && MangaOcrEngine.isReady(context)
                && !TranslationConfig.ENGINE_PPOCR.equals(cfg.ocrEngine)) {
            for (TextBlock b : blocks) {
                // Keep ML Kit text for Latin/digit-only blocks (page numbers, credits):
                // manga-ocr is trained on Japanese and garbles those.
                if (!containsCjk(b.source)) {
                    continue;
                }
                Rect r = new Rect(b.rect);
                r.inset(-2, -2);
                r.left = Math.max(0, r.left);
                r.top = Math.max(0, r.top);
                r.right = Math.min(source.getWidth(), r.right);
                r.bottom = Math.min(source.getHeight(), r.bottom);
                if (r.width() < 4 || r.height() < 4) {
                    continue;
                }
                Bitmap crop = Bitmap.createBitmap(source, r.left, r.top, r.width(), r.height());
                String recognized = MangaOcrEngine.recognize(context, crop);
                crop.recycle();
                Log.d(TAG, "manga-ocr mlkit=[" + b.source.replace('\n', ' ') + "] -> ["
                        + (recognized == null ? "" : recognized.replace('\n', ' ')) + "]");
                if (recognized != null && !recognized.trim().isEmpty()) {
                    b.source = recognized.trim();
                }
            }
        } else if (lang.equals("ja")) {
            Log.d(TAG, "manga-ocr not ready for ja");
        }

        List<String> sourceTexts = new ArrayList<>();
        for (TextBlock b : blocks) {
            sourceTexts.add(b.source);
        }
        String prevKey = previousPageKey(pageKey);
        String prevTail = prevKey == null ? null : PAGE_TAILS.get(prevKey);
        final String gid = galleryIdOfPageKey(pageKey);
        final String glossary = gid == null ? "" : loadGlossary(context, gid);
        List<String> translated = translateBatch(cfg, sourceTexts, prevTail, glossary);
        if (translated == null || translated.size() != blocks.size()) {
            work.recycle();
            return null;
        }
        // Second pass: retry entries whose first translation looks suspicious
        // (empty, unchanged, still Latin, or absurdly short) using neighbour context.
        List<Integer> suspect = new ArrayList<>();
        for (int i = 0; i < translated.size(); i++) {
            if (isSuspiciousTranslation(sourceTexts.get(i), translated.get(i))) {
                suspect.add(i);
            }
        }
        if (!suspect.isEmpty()) {
            Log.d(TAG, "retry suspect blocks=" + suspect.size());
            try {
                List<String> fixed = translateSuspects(cfg, sourceTexts, translated, suspect, prevTail);
                if (fixed != null) {
                    translated = fixed;
                }
            } catch (Throwable t) {
                Log.w(TAG, "retry suspects failed", t);
            }
        }
        if (pageKey != null) {
            StringBuilder tailSb = new StringBuilder();
            int taken = 0;
            for (int i = sourceTexts.size() - 1; i >= 0 && taken < 2; i--) {
                String s = sourceTexts.get(i);
                if (s == null || s.trim().length() < 8) {
                    continue;
                }
                if (tailSb.length() > 0) {
                    tailSb.insert(0, " / ");
                }
                tailSb.insert(0, s.trim());
                taken++;
            }
            if (tailSb.length() > 0) {
                PAGE_TAILS.put(pageKey, tailSb.toString());
            }
        }
        for (int i = 0; i < blocks.size(); i++) {
            blocks.get(i).translated = translated.get(i);
        }

        Canvas canvas = new Canvas(work);
        String direction = TranslationConfig.normalizeOutputDirection(cfg.outputDirection);
        for (TextBlock b : blocks) {
            if (b.translated == null || b.translated.trim().isEmpty()) {
                continue;
            }
            boolean verticalOutput = shouldDrawVertical(direction, b.vertical, cfg.targetLang);
            drawBlock(canvas, source, work, b, verticalOutput, cfg.textStyle);
        }
        // Maintain the per-gallery glossary (dense at the start, then every few pages).
        if (gid != null && pageKey != null) {
            try {
                maybeUpdateGlossary(context, cfg, pageKey, gid, sourceTexts, translated);
            } catch (Throwable t) {
                Log.w(TAG, "glossary update failed", t);
            }
        }
        return work;
    }

    // ------------------------------------------------------------------
    // Per-gallery glossary (character names / recurring terms)
    // ------------------------------------------------------------------

    private static String galleryIdOfPageKey(String pageKey) {
        if (pageKey == null) {
            return null;
        }
        String[] parts = pageKey.split("\\|");
        return parts.length >= 3 ? parts[1] : null;
    }

    private static int pageIndexOfPageKey(String pageKey) {
        if (pageKey == null) {
            return -1;
        }
        int i = pageKey.lastIndexOf('|');
        if (i < 0) {
            return -1;
        }
        try {
            return Integer.parseInt(pageKey.substring(i + 1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static File glossaryDir(Context context) {
        File dir = new File(context.getFilesDir(), "translation_glossary");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    private static String loadGlossary(Context context, String gid) {
        try {
            File f = new File(glossaryDir(context), gid + ".json");
            if (!f.exists() || f.length() == 0) {
                return "";
            }
            return readAll(new FileInputStream(f)).trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void saveGlossary(Context context, String gid, String text) {
        try {
            File f = new File(glossaryDir(context), gid + ".json");
            FileOutputStream fos = new FileOutputStream(f);
            try {
                fos.write(text.getBytes(StandardCharsets.UTF_8));
            } finally {
                fos.close();
            }
        } catch (Throwable t) {
            Log.w(TAG, "save glossary failed", t);
        }
    }

    /**
     * Ask the model to merge the latest page into the gallery glossary.
     * Runs densely for the first 3 pages, then every 6 pages.
     */
    private static void maybeUpdateGlossary(Context context, TranslationConfig cfg, String pageKey,
                                            String gid, List<String> sources, List<String> translations)
            throws Exception {
        int idx = pageIndexOfPageKey(pageKey);
        if (idx < 0) {
            return;
        }
        if (!(idx <= 2 || idx % 6 == 0)) {
            return;
        }
        String existing = loadGlossary(context, gid);
        if (existing.length() > 8000) {
            existing = existing.substring(0, 8000);
        }
        JSONArray sourcesArr = new JSONArray();
        for (String s : sources) {
            sourcesArr.put(s);
        }
        JSONArray transArr = new JSONArray();
        for (String s : translations) {
            transArr.put(s);
        }
        JSONObject payload = new JSONObject();
        payload.put("existing_glossary", existing.isEmpty() ? new JSONArray() : new JSONObject().put("raw", existing));
        payload.put("page_index", idx + 1);
        payload.put("source_blocks", sourcesArr);
        payload.put("translated_blocks", transArr);
        String system = "You maintain a glossary of character names and important recurring terms for an ongoing "
                + "manga translation. Given the existing glossary and the latest page's original blocks and translated "
                + "blocks, output an UPDATED glossary. Rules: keep all existing entries with the same translated name; "
                + "merge OCR spelling variants of the same name into one entry (e.g. YUKI / Yuk1 / YUKl); add newly "
                + "appearing names/terms; entries are [source, translation] pairs. Reply with ONLY a JSON array of "
                + "pairs, e.g. [[\"YUKI\",\"雪\"],[\"cuckolding\",\"绿帽\"]]. No explanations.";
        String content = chatCompletion(cfg, system, payload.toString());
        JSONArray arr = parseJsonArray(content);
        if (arr == null) {
            return;
        }
        if (idx <= 2) {
            // Early pages: ask several times and merge by majority vote so the
            // glossary starts from a stable, cross-checked conclusion.
            List<JSONArray> rounds = new ArrayList<>();
            rounds.add(arr);
            for (int r = 0; r < 2; r++) {
                try {
                    String more = chatCompletion(cfg, system, payload.toString(), 0.5d);
                    JSONArray a2 = parseJsonArray(more);
                    if (a2 != null) {
                        rounds.add(a2);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "glossary extra round failed", t);
                }
            }
            arr = mergeGlossaryRounds(rounds);
        }
        if (arr.length() > 120) {
            JSONArray cut = new JSONArray();
            for (int i = 0; i < 120; i++) {
                cut.put(arr.opt(i));
            }
            arr = cut;
        }
        saveGlossary(context, gid, arr.toString());
        Log.d(TAG, "glossary updated page=" + (idx + 1) + " entries=" + arr.length());
    }

    /** Majority-vote merge of several glossary JSON arrays: [source, translation] pairs. */
    private static JSONArray mergeGlossaryRounds(List<JSONArray> rounds) {
        Map<String, Map<String, Integer>> votes = new LinkedHashMap<>();
        Map<String, String> display = new LinkedHashMap<>();
        for (JSONArray arr : rounds) {
            for (int i = 0; i < arr.length(); i++) {
                JSONArray pair = arr.optJSONArray(i);
                if (pair == null || pair.length() < 2) {
                    continue;
                }
                String src = pair.optString(0, "").trim();
                String dst = pair.optString(1, "").trim();
                if (src.isEmpty() || dst.isEmpty()) {
                    continue;
                }
                String key = src.toUpperCase();
                if (!display.containsKey(key)) {
                    display.put(key, src);
                }
                Map<String, Integer> m = votes.get(key);
                if (m == null) {
                    m = new LinkedHashMap<>();
                    votes.put(key, m);
                }
                Integer c = m.get(dst);
                m.put(dst, c == null ? 1 : c + 1);
            }
        }
        JSONArray out = new JSONArray();
        for (Map.Entry<String, Map<String, Integer>> e : votes.entrySet()) {
            String best = null;
            int bestCount = -1;
            for (Map.Entry<String, Integer> v : e.getValue().entrySet()) {
                if (v.getValue() > bestCount) {
                    bestCount = v.getValue();
                    best = v.getKey();
                }
            }
            JSONArray pair = new JSONArray();
            pair.put(display.get(e.getKey()));
            pair.put(best);
            out.put(pair);
        }
        return out;
    }

    private static final class RawText {
        final Rect rect;
        final String text;
        final boolean vertical;
        final int fontPx;
        /** ML Kit TextBlock index this line came from, or -1 for engines without blocks. */
        final int blockId;
        /** OCR confidence 0..1, or -1 when the engine does not report one. */
        final float confidence;

        RawText(Rect rect, String text, int blockId, float confidence) {
            this.rect = rect;
            this.text = text;
            this.blockId = blockId;
            this.confidence = confidence;
            this.vertical = rect.height() > rect.width() * 1.25f;
            float measured = vertical ? rect.width() : rect.height();
            // Bounding boxes include a little ascender/descender padding; scale
            // the measured line box down to an approximate glyph em size.
            this.fontPx = Math.max(8, Math.round(measured * 0.85f));
        }
    }

    /**
     * Should two OCR line boxes (from different engine blocks) be merged into one
     * bubble/paragraph? Only when they are aligned like a continuation: horizontal
     * lines must share most of their X range and sit close vertically; vertical
     * columns must share most of their Y range and sit close horizontally.
     * Side-by-side bubbles (different columns) therefore stay separate.
     */
    private static boolean sameLineLike(RawText a, RawText b, int margin) {
        Rect ra = a.rect, rb = b.rect;
        int overlapX = Math.min(ra.right, rb.right) - Math.max(ra.left, rb.left);
        int overlapY = Math.min(ra.bottom, rb.bottom) - Math.max(ra.top, rb.top);
        float overlapXRatio = overlapX / (float) Math.max(1, Math.min(ra.width(), rb.width()));
        float overlapYRatio = overlapY / (float) Math.max(1, Math.min(ra.height(), rb.height()));
        int gapX = Math.max(0, Math.max(ra.left, rb.left) - Math.min(ra.right, rb.right));
        int gapY = Math.max(0, Math.max(ra.top, rb.top) - Math.min(ra.bottom, rb.bottom));
        boolean verticalText = a.vertical || b.vertical;
        if (verticalText) {
            return overlapYRatio >= 0.5f && gapX <= margin;
        }
        return overlapXRatio >= 0.5f && gapY <= margin;
    }

    private static List<TextBlock> clusterBlocks(List<RawText> raws, int margin, boolean preferVertical) {
        int n = raws.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) {
            parent[i] = i;
        }
        for (int i = 0; i < n; i++) {
            RawText ri = raws.get(i);
            for (int j = i + 1; j < n; j++) {
                RawText rj = raws.get(j);
                if (ri.blockId >= 0 && ri.blockId == rj.blockId) {
                    // Same ML Kit TextBlock: always one paragraph.
                    union(parent, i, j);
                } else if (sameLineLike(ri, rj, margin)) {
                    union(parent, i, j);
                }
            }
        }
        Map<Integer, List<RawText>> groups = new HashMap<>();
        for (int i = 0; i < n; i++) {
            int root = find(parent, i);
            List<RawText> g = groups.get(root);
            if (g == null) {
                g = new ArrayList<>();
                groups.put(root, g);
            }
            g.add(raws.get(i));
        }

        List<TextBlock> result = new ArrayList<>();
        for (List<RawText> group : groups.values()) {
            Rect union = new Rect(group.get(0).rect);
            int verticalCount = 0;
            int kanaCount = 0;
            int hanCount = 0;
            int hangulCount = 0;
            int latinCount = 0;
            float minConf = -1f;
            for (RawText r : group) {
                if (r.rect.left < union.left) union.left = r.rect.left;
                if (r.rect.top < union.top) union.top = r.rect.top;
                if (r.rect.right > union.right) union.right = r.rect.right;
                if (r.rect.bottom > union.bottom) union.bottom = r.rect.bottom;
                if (r.vertical) verticalCount++;
                if (r.confidence >= 0) {
                    minConf = minConf < 0 ? r.confidence : Math.min(minConf, r.confidence);
                }
                String s = r.text;
                if (s != null) {
                    for (int i = 0; i < s.length(); i++) {
                        char c = s.charAt(i);
                        if ((c >= 0x3040 && c <= 0x30FF) || (c >= 0xFF66 && c <= 0xFF9F)) {
                            kanaCount++;
                        } else if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF)) {
                            hanCount++;
                        } else if ((c >= 0xAC00 && c <= 0xD7AF) || (c >= 0x1100 && c <= 0x11FF)) {
                            hangulCount++;
                        } else if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) {
                            latinCount++;
                        }
                    }
                }
            }
            // Mostly Latin text is horizontal even if a stray CJK glyph from OCR noise
            // is mixed in, or the paragraph is taller than wide.
            boolean mostlyLatin = latinCount >= 4 && kanaCount == 0 && hangulCount == 0
                    && latinCount >= hanCount * 2;
            boolean kanaPresent = kanaCount > 0;
            boolean vertical;
            if (mostlyLatin) {
                vertical = false;
            } else {
                vertical = verticalCount * 2 >= group.size()
                        || union.height() > union.width() * 1.25f
                        // Japanese multi-column bubbles are often nearly square; ML Kit's
                        // line boxes for them point horizontally, so use the paragraph shape
                        // as an extra hint for Japanese content only.
                        || (preferVertical && kanaPresent && union.height() >= union.width() * 0.8f
                            && Math.max(1, group.size()) >= 2);
            }
            if (vertical) {
                // Vertical Japanese: columns are read right to left, top to bottom.
                Collections.sort(group, (x, y) -> {
                    int c = Integer.compare(y.rect.centerX(), x.rect.centerX());
                    return c != 0 ? c : Integer.compare(x.rect.top, y.rect.top);
                });
            } else {
                // Horizontal text: top to bottom, left to right within the same line.
                Collections.sort(group, (x, y) -> {
                    int dy = x.rect.centerY() - y.rect.centerY();
                    if (Math.abs(dy) > 16) {
                        return Integer.compare(dy, 0);
                    }
                    return Integer.compare(x.rect.centerX(), y.rect.centerX());
                });
            }
            StringBuilder sb = new StringBuilder();
            for (RawText r : group) {
                String t = r.text.replace("\n", "");
                if (!vertical && sb.length() > 0) {
                    char last = sb.charAt(sb.length() - 1);
                    char first = t.isEmpty() ? ' ' : t.charAt(0);
                    if (last < 0x2E80 && first < 0x2E80) {
                        sb.append(' ');
                    }
                }
                sb.append(t);
            }
            String merged = sb.toString().trim();
            if (!merged.isEmpty()) {
                List<Integer> fontSizes = new ArrayList<>();
                for (RawText r : group) {
                    fontSizes.add(r.fontPx);
                }
                Collections.sort(fontSizes);
                int fontPx = fontSizes.get((int) ((fontSizes.size() - 1) * 0.75f));
                Log.d(TAG, "cluster n=" + group.size() + " union=" + union.toShortString()
                        + " verticalCount=" + verticalCount + " vertical=" + vertical
                        + " font=" + fontPx + " text=" + merged);
                result.add(new TextBlock(union, merged, fontPx, vertical));
                result.get(result.size() - 1).confidence = minConf;
            }
        }
        return result;
    }

    private static boolean isChineseTarget(String targetLang) {
        if (targetLang == null) {
            return false;
        }
        String t = targetLang.toLowerCase();
        return t.contains("中文") || t.contains("汉语") || t.contains("chinese")
                || t.equals("zh") || t.startsWith("zh-") || t.startsWith("zh_");
    }

    /** Large kana-only short blocks are SFX (sound effects), not dialogue. */
    private static boolean isSfxLike(TextBlock b) {
        String s = b.source == null ? "" : b.source.trim();
        if (s.isEmpty()) {
            return false;
        }
        if (b.originalFontPx < 140) {
            return false;
        }
        int kana = 0;
        int total = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                continue;
            }
            // Skip punctuation / symbols (…, ！, ？, ♡, ー etc. count as kana).
            if (c == '…' || c == '「' || c == '」' || c == '、' || c == '。'
                    || c == '!' || c == '?' || c == '！' || c == '？'
                    || c == '♡' || c == '♥' || c == '・') {
                continue;
            }
            total++;
            if ((c >= 0x30A0 && c <= 0x30FF) || (c >= 0x3040 && c <= 0x309F)) {
                kana++;
            } else {
                return false;
            }
        }
        return total >= 1 && total <= 6 && kana == total;
    }

    private static boolean looksLikeChinese(List<TextBlock> blocks) {
        int han = 0;
        int kana = 0;
        for (TextBlock b : blocks) {
            String s = b.source;
            if (s == null) {
                continue;
            }
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c >= 0x3040 && c <= 0x30FF) {
                    kana++;
                } else if (c >= 0x4E00 && c <= 0x9FFF) {
                    han++;
                }
            }
        }
        return kana == 0 && han >= 4;
    }

    private static boolean containsCjk(String text) {
        if (text == null) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 0x2E80 && c <= 0x9FFF) || (c >= 0xF900 && c <= 0xFAFF)
                    || (c >= 0xFF00 && c <= 0xFFEF) || (c >= 0x3040 && c <= 0x30FF)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsKana(String text) {
        if (text == null) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 0x3040 && c <= 0x30FF) || (c >= 0xFF66 && c <= 0xFF9F)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsLatin(String text) {
        if (text == null) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasLatinLetter(String text) {
        return containsLatin(text);
    }

    private static String normalizeSourceLang(String sourceLang) {
        String l = sourceLang == null ? "" : sourceLang.trim().toLowerCase();
        if (l.isEmpty() || l.equals("auto")) {
            return "auto";
        }
        if (l.equals("zh") || l.equals("zh-cn") || l.equals("zh-tw")
                || l.startsWith("zh-") || l.startsWith("zh_")) {
            return "zh";
        }
        if (l.equals("ko")) {
            return "ko";
        }
        if (l.equals("en") || l.equals("latin")) {
            return "en";
        }
        return "ja";
    }

    /** Run ML Kit once with the recognizer for the given language and collect line boxes. */
    private static List<RawText> runOcr(Bitmap ocrBitmap, String lang, float invScale, int workW, int workH) throws Exception {
        TextRecognizer recognizer = createRecognizer(lang);
        Text result;
        try {
            InputImage input = InputImage.fromBitmap(ocrBitmap, 0);
            result = Tasks.await(recognizer.process(input));
        } finally {
            try {
                recognizer.close();
            } catch (Throwable ignored) {
            }
        }
        List<RawText> rawTexts = new ArrayList<>();
        int blockId = 0;
        for (Text.TextBlock block : result.getTextBlocks()) {
            List<Text.Line> lines = block.getLines();
            if (lines != null && !lines.isEmpty()) {
                for (Text.Line line : lines) {
                    addRawText(rawTexts, scaleRect(line.getBoundingBox(), invScale), line.getText(), workW, workH, blockId, -1f);
                }
            } else {
                addRawText(rawTexts, scaleRect(block.getBoundingBox(), invScale), block.getText(), workW, workH, blockId, -1f);
            }
            blockId++;
        }
        return rawTexts;
    }

    private static Rect scaleRect(Rect box, float scale) {
        if (box == null || scale == 1f) {
            return box;
        }
        return new Rect(Math.round(box.left * scale), Math.round(box.top * scale),
                Math.round(box.right * scale), Math.round(box.bottom * scale));
    }

    private static int totalChars(List<RawText> raws) {
        int n = 0;
        if (raws != null) {
            for (RawText r : raws) {
                n += r.text == null ? 0 : r.text.length();
            }
        }
        return n;
    }

    /**
     * Comic lettering is often white fill with a heavy black outline; ML Kit's
     * models expect solid dark glyphs. Flood-fill from the borders over light
     * pixels; any small light region that is not reachable (i.e. enclosed by a
     * dark outline) is a glyph interior and gets painted black.
     */
    private static Bitmap flattenOutlinedText(Bitmap src) {
        int w = src.getWidth();
        int h = src.getHeight();
        int n = w * h;
        int[] px = new int[n];
        src.getPixels(px, 0, w, 0, 0, w, h);
        boolean[] white = new boolean[n];
        for (int i = 0; i < n; i++) {
            int c = px[i];
            int lum = ((c >> 16 & 0xFF) * 299 + (c >> 8 & 0xFF) * 587 + (c & 0xFF) * 114) / 1000;
            white[i] = lum >= 120;
        }
        int[] queue = new int[n];
        int filled = 0;
        for (int seed = 0; seed < n; seed++) {
            if (!white[seed]) {
                continue;
            }
            int head = 0, tail = 0;
            queue[tail++] = seed;
            white[seed] = false;
            boolean border = false;
            while (head < tail) {
                int idx = queue[head++];
                int x = idx % w, y = idx / w;
                if (x == 0 || y == 0 || x == w - 1 || y == h - 1) {
                    border = true;
                }
                if (x > 0) {
                    int j = idx - 1;
                    if (white[j]) { white[j] = false; queue[tail++] = j; }
                }
                if (x < w - 1) {
                    int j = idx + 1;
                    if (white[j]) { white[j] = false; queue[tail++] = j; }
                }
                if (y > 0) {
                    int j = idx - w;
                    if (white[j]) { white[j] = false; queue[tail++] = j; }
                }
                if (y < h - 1) {
                    int j = idx + w;
                    if (white[j]) { white[j] = false; queue[tail++] = j; }
                }
            }
            // Only small enclosed light regions are letter interiors; big ones are
            // artwork highlights and must be left alone.
            if (!border && tail < 6000) {
                for (int k = 0; k < tail; k++) {
                    px[queue[k]] = 0xFF000000;
                }
                filled++;
            }
        }
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(px, 0, w, 0, 0, w, h);
        Log.d(TAG, "flatten outlined text: filled=" + filled);
        return out;
    }

    /**
     * Guess the page language from the OCR text. Returns null when unsure so the
     * configured recognizer is kept. Kana is a strong Japanese signal; Hangul a
     * strong Korean one; Han without kana is treated as Chinese; pure Latin as
     * English.
     */
    private static String detectLanguage(List<RawText> raws) {
        int kana = 0;
        int han = 0;
        int hangul = 0;
        int latin = 0;
        for (RawText r : raws) {
            String s = r.text;
            if (s == null) {
                continue;
            }
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if ((c >= 0x3040 && c <= 0x30FF) || (c >= 0xFF66 && c <= 0xFF9F)) {
                    kana++;
                } else if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF)) {
                    han++;
                } else if ((c >= 0xAC00 && c <= 0xD7AF) || (c >= 0x1100 && c <= 0x11FF)) {
                    hangul++;
                } else if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) {
                    latin++;
                }
            }
        }
        if (kana > 0) {
            return "ja";
        }
        if (hangul > 0) {
            return "ko";
        }
        if (han >= 4 && han * 2 >= latin) {
            return "zh";
        }
        if (han == 0 && latin >= 6) {
            return "en";
        }
        return null;
    }

    private static boolean shouldDrawVertical(String direction, boolean sourceVertical, String targetLang) {
        if (!isCjkTarget(targetLang)) {
            return false;
        }
        if (TranslationConfig.DIRECTION_VERTICAL.equals(direction)) {
            return true;
        }
        if (TranslationConfig.DIRECTION_HORIZONTAL.equals(direction)) {
            return false;
        }
        return sourceVertical;
    }

    private static boolean isCjkTarget(String targetLang) {
        if (targetLang == null) {
            return false;
        }
        String t = targetLang.toLowerCase();
        return t.contains("中文") || t.contains("汉语") || t.contains("chinese")
                || t.contains("日文") || t.contains("日本語") || t.contains("japanese")
                || t.contains("韩") || t.contains("한국") || t.contains("korean")
                || t.equals("zh") || t.startsWith("zh-") || t.startsWith("zh_")
                || t.equals("ja") || t.equals("jp") || t.equals("ko");
    }

    private static int find(int[] parent, int x) {
        while (parent[x] != x) {
            parent[x] = parent[parent[x]];
            x = parent[x];
        }
        return x;
    }

    private static void union(int[] parent, int a, int b) {
        int ra = find(parent, a);
        int rb = find(parent, b);
        if (ra != rb) {
            parent[rb] = ra;
        }
    }

    private static TextRecognizer createRecognizer(String sourceLang) {
        String lang = sourceLang == null ? "ja" : sourceLang.toLowerCase();
        switch (lang) {
            case "zh":
            case "zh-cn":
            case "zh-tw":
                return TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build());
            case "ko":
                return TextRecognition.getClient(new KoreanTextRecognizerOptions.Builder().build());
            case "en":
            case "latin":
                return TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
            case "ja":
            case "jp":
            default:
                return TextRecognition.getClient(new JapaneseTextRecognizerOptions.Builder().build());
        }
    }

    private static Bitmap toBitmap(Image image) {
        Drawable drawable = image.getDrawable();
        try {
            Bitmap result;
            if (drawable instanceof BitmapDrawable) {
                Bitmap bmp = ((BitmapDrawable) drawable).getBitmap();
                result = bmp.copy(Bitmap.Config.ARGB_8888, true);
            } else {
                int w = Math.max(1, drawable.getIntrinsicWidth());
                int h = Math.max(1, drawable.getIntrinsicHeight());
                result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(result);
                drawable.setBounds(0, 0, w, h);
                drawable.draw(canvas);
            }
            return result;
        } finally {
            image.release();
        }
    }

    // ---------------------------------------------------------------------
    // Drawing
    // ---------------------------------------------------------------------

    /**
     * Match the translated text style to the original text: many manga pages use
     * white glyphs with a black outline; some use plain dark or plain light text.
     * Returns {fillColor, strokeColor, hasStroke(0/1)}.
     */
    private static int[] resolveTextStyle(Bitmap source, Rect box, int bg, String styleOverride) {
        String forced = TranslationConfig.normalizeTextStyle(styleOverride);
        if (!TranslationConfig.STYLE_AUTO.equals(forced)) {
            int[] out = new int[3];
            if (TranslationConfig.STYLE_WHITE_BLACK.equals(forced)) {
                out[0] = 0xFFFFFFFF; out[1] = 0xFF000000; out[2] = 1;
            } else if (TranslationConfig.STYLE_BLACK_WHITE.equals(forced)) {
                out[0] = 0xFF111111; out[1] = 0xFFFFFFFF; out[2] = 1;
            } else if (TranslationConfig.STYLE_WHITE.equals(forced)) {
                out[0] = 0xFFFFFFFF; out[1] = 0; out[2] = 0;
            } else {
                out[0] = 0xFF111111; out[1] = 0; out[2] = 0;
            }
            return out;
        }
        int left = Math.max(0, box.left);
        int top = Math.max(0, box.top);
        int right = Math.min(source.getWidth(), box.right);
        int bottom = Math.min(source.getHeight(), box.bottom);
        int bgr = Color.red(bg), bgg = Color.green(bg), bgb = Color.blue(bg);
        int bright = 0, dark = 0, total = 0;
        for (int y = top; y < bottom; y++) {
            for (int x = left; x < right; x++) {
                int c = source.getPixel(x, y);
                int dr = Math.abs(Color.red(c) - bgr);
                int dg = Math.abs(Color.green(c) - bgg);
                int db = Math.abs(Color.blue(c) - bgb);
                if (Math.max(dr, Math.max(dg, db)) > 30) {
                    int lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000;
                    total++;
                    if (lum >= 200) bright++;
                    else if (lum <= 70) dark++;
                }
            }
        }
        int bgLum = (bgr * 299 + bgg * 587 + bgb * 114) / 1000;
        int[] out = new int[3];
        if (total >= 30 && bright * 100 >= total * 18 && dark * 100 >= total * 18) {
            // White fill with black outline (the most common manga lettering).
            out[0] = 0xFFFFFFFF;
            out[1] = 0xFF000000;
            out[2] = 1;
        } else if (total >= 30 && bright * 2 > dark * 3) {
            out[0] = 0xFFFFFFFF;
            out[1] = 0;
            out[2] = 0;
        } else if (total >= 30 && dark * 2 > bright * 3) {
            out[0] = 0xFF111111;
            out[1] = 0;
            out[2] = 0;
        } else {
            out[0] = bgLum >= 128 ? 0xFF111111 : 0xFFFFFFFF;
            out[1] = 0;
            out[2] = 0;
        }
        return out;
    }

    private static void drawBlock(Canvas canvas, Bitmap source, Bitmap work, TextBlock block,
                                  boolean verticalOutput, String styleOverride) {
        Rect box = new Rect(block.rect);
        Rect fill = new Rect(box);
        fill.inset(-4, -4);
        fill.left = Math.max(0, fill.left);
        fill.top = Math.max(0, fill.top);
        fill.right = Math.min(work.getWidth(), fill.right);
        fill.bottom = Math.min(work.getHeight(), fill.bottom);

        int bg = estimateBackground(source, box);
        int[] style = resolveTextStyle(source, box, bg, styleOverride);
        int fg = style[0];
        int strokeColor = style[1];
        boolean hasStroke = style[2] == 1;

        // Per-glyph erase (each glyph pixel gets its local background average +
        // diffusion), then an overall box blur over the text region to merge the
        // patches, then a narrow rounded feather at the very border. This keeps
        // the natural background texture (no big flat block) while the narrow
        // feather no longer re-exposes original glyph pixels inside the box.
        eraseGlyphPixels(work, fill, bg);

        int pad = 3;
        int maxWidth = Math.max(1, fill.width() - pad * 2);
        int maxHeight = Math.max(1, fill.height() - pad * 2);

        int startSize = Math.max(20, Math.round(work.getWidth() * 0.033f));
        int baseCap = Math.max(28, Math.min(200, Math.round(work.getWidth() * 0.16f)));
        int cap = Math.min(baseCap, Math.max(24, Math.round(block.originalFontPx * 1.3f)));

        if (verticalOutput) {
            // Vertical output: either the source block was vertical (Japanese
            // manga) or the user forced vertical layout in the settings.
            drawVerticalBlock(canvas, fill, block.translated, fg, startSize, cap, strokeColor, hasStroke);
            return;
        }

        TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setColor(fg);
        textPaint.setTextAlign(Paint.Align.LEFT);

        // Grow the font to the largest size that still fits the original text box,
        // so short translations fill the box instead of leaving it mostly empty.
        // The cap is tied to the original text's own font size so small bubbles
        // don't get giant lettering.
        StaticLayout chosen = null;
        int chosenSize = 8;
        for (int size = 8; size <= cap; size++) {
            textPaint.setTextSize(size);
            StaticLayout layout = buildLayout(block.translated, textPaint, maxWidth);
            if (layout.getHeight() <= maxHeight) {
                chosen = layout;
                chosenSize = size;
            } else {
                break;
            }
        }
        if (chosen == null) {
            textPaint.setTextSize(8);
            chosen = buildLayout(block.translated, textPaint, maxWidth);
            chosenSize = 8;
        }
        textPaint.setTextSize(chosenSize);

        canvas.save();
        canvas.clipRect(fill);
        int textTop = fill.top + pad + Math.max(0, (maxHeight - chosen.getHeight()) / 2);
        if (hasStroke) {
            TextPaint strokePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            strokePaint.setColor(strokeColor);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeJoin(Paint.Join.ROUND);
            strokePaint.setStrokeWidth(Math.max(2f, chosenSize * 0.12f));
            strokePaint.setTextAlign(Paint.Align.LEFT);
            strokePaint.setTextSize(chosenSize);
            StaticLayout strokeLayout = buildLayout(block.translated, strokePaint, maxWidth);
            canvas.save();
            canvas.translate(fill.left + pad, textTop);
            strokeLayout.draw(canvas);
            canvas.restore();
        }
        canvas.translate(fill.left + pad, textTop);
        chosen.draw(canvas);
        canvas.restore();
    }

    /**
     * Replace only glyph-like (contrasting) pixels inside the text region with
     * the sampled background color, preserving surrounding artwork/background.
     */
    private static void eraseGlyphPixels(Bitmap bitmap, Rect rect, int bg) {
        int left = Math.max(0, rect.left);
        int top = Math.max(0, rect.top);
        int right = Math.min(bitmap.getWidth(), rect.right);
        int bottom = Math.min(bitmap.getHeight(), rect.bottom);
        int w = right - left;
        int h = bottom - top;
        if (w <= 0 || h <= 0) {
            return;
        }
        int[] pixels = new int[w * h];
        bitmap.getPixels(pixels, 0, w, left, top, w, h);
        int br = Color.red(bg);
        int bgc = Color.green(bg);
        int bb = Color.blue(bg);
        boolean[] mask = new boolean[w * h];
        // Local-contrast glyph mask: compare every pixel with the average of its
        // neighbourhood (integral image) instead of a single global background
        // estimate. Works on gradients and on boxes at the page edge, where the
        // ring estimate used to come out near-black and flagged the whole block.
        int ls = w + 1;
        long[] sumL = new long[(h + 1) * ls];
        for (int y = 0; y < h; y++) {
            int row = (y + 1) * ls;
            int prev = y * ls;
            for (int x = 0; x < w; x++) {
                int c = pixels[y * w + x];
                long lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000L;
                sumL[row + x + 1] = lum + sumL[row + x] + sumL[prev + x + 1] - sumL[prev + x];
            }
        }
        int lr = Math.max(6, Math.min(20, Math.min(w, h) / 8));
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int x0 = Math.max(0, x - lr);
                int y0 = Math.max(0, y - lr);
                int x1 = Math.min(w - 1, x + lr);
                int y1 = Math.min(h - 1, y + lr);
                int idxA = y0 * ls + x0;
                int idxB = y0 * ls + (x1 + 1);
                int idxC = (y1 + 1) * ls + x0;
                int idxD = (y1 + 1) * ls + (x1 + 1);
                long sll = sumL[idxD] - sumL[idxB] - sumL[idxC] + sumL[idxA];
                long cntL = (long) (x1 - x0 + 1) * (y1 - y0 + 1);
                long avgL = sll / cntL;
                int c = pixels[y * w + x];
                long lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000L;
                if (Math.abs(lum - avgL) > 38) {
                    mask[y * w + x] = true;
                }
            }
        }
        boolean[] dilated = mask.clone();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if (!mask[y * w + x]) {
                    continue;
                }
                for (int dy = -1; dy <= 1; dy++) {
                    int yy = y + dy;
                    if (yy < 0 || yy >= h) continue;
                    for (int dx = -1; dx <= 1; dx++) {
                        int xx = x + dx;
                        if (xx < 0 || xx >= w) continue;
                        dilated[yy * w + xx] = true;
                    }
                }
            }
        }
        // For every eraser pixel, average the nearby background pixels (the ones
        // not belonging to any glyph) so each character uses its own local
        // background color — important on gradients / screentone / colored bubbles.
        int stride = w + 1;
        int cells = stride * (h + 1);
        int[] sumR = new int[cells];
        int[] sumG = new int[cells];
        int[] sumB = new int[cells];
        int[] sumC = new int[cells];
        for (int y = 0; y < h; y++) {
            int row = (y + 1) * stride;
            int prevRow = y * stride;
            for (int x = 0; x < w; x++) {
                int idx = row + x + 1;
                int p = y * w + x;
                int r = 0, g = 0, b = 0, c = 0;
                if (!dilated[p]) {
                    int col = pixels[p];
                    r = Color.red(col);
                    g = Color.green(col);
                    b = Color.blue(col);
                    c = 1;
                }
                sumR[idx] = r + sumR[idx - 1] + sumR[prevRow + x + 1] - sumR[prevRow + x];
                sumG[idx] = g + sumG[idx - 1] + sumG[prevRow + x + 1] - sumG[prevRow + x];
                sumB[idx] = b + sumB[idx - 1] + sumB[prevRow + x + 1] - sumB[prevRow + x];
                sumC[idx] = c + sumC[idx - 1] + sumC[prevRow + x + 1] - sumC[prevRow + x];
            }
        }
        int radius = Math.max(6, Math.min(16, Math.min(w, h) / 5));
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int p = y * w + x;
                if (!dilated[p]) {
                    continue;
                }
                int x0 = Math.max(0, x - radius);
                int y0 = Math.max(0, y - radius);
                int x1 = Math.min(w - 1, x + radius);
                int y1 = Math.min(h - 1, y + radius);
                int idxA = y0 * stride + x0;
                int idxB = y0 * stride + (x1 + 1);
                int idxC = (y1 + 1) * stride + x0;
                int idxD = (y1 + 1) * stride + (x1 + 1);
                int cnt = sumC[idxD] - sumC[idxB] - sumC[idxC] + sumC[idxA];
                if (cnt > 0) {
                    int avgR = (sumR[idxD] - sumR[idxB] - sumR[idxC] + sumR[idxA]) / cnt;
                    int avgG = (sumG[idxD] - sumG[idxB] - sumG[idxC] + sumG[idxA]) / cnt;
                    int avgB = (sumB[idxD] - sumB[idxB] - sumB[idxC] + sumB[idxA]) / cnt;
                    // Use the sampled local background as-is (no white/black shift);
                    // the outlined translation text covers any leftover contrast.
                    pixels[p] = Color.rgb(avgR, avgG, avgB);
                } else {
                    // No unmasked background pixel in the local window: fall back
                    // to the average of all background pixels in the block, never
                    // to the possibly-dark ring estimate.
                    int totalCnt = sumC[h * stride + w];
                    if (totalCnt > 0) {
                        pixels[p] = Color.rgb(
                                sumR[h * stride + w] / totalCnt,
                                sumG[h * stride + w] / totalCnt,
                                sumB[h * stride + w] / totalCnt);
                    } else {
                        pixels[p] = bg;
                    }
                }
            }
        }
        // Smooth the patch: the per-glyph average can look like flat colour blocks
        // on gradients / screentone. A few Jacobi diffusion steps pull the erased
        // area toward its surrounding background and soften the seams.
        int[] src = pixels;
        int[] dst = new int[pixels.length];
        for (int it = 0; it < 80; it++) {
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    int p = row + x;
                    if (!dilated[p]) {
                        dst[p] = src[p];
                        continue;
                    }
                    int r = 0, g = 0, b = 0, n = 0;
                    if (x > 0) {
                        int c = src[p - 1];
                        r += Color.red(c); g += Color.green(c); b += Color.blue(c); n++;
                    }
                    if (x < w - 1) {
                        int c = src[p + 1];
                        r += Color.red(c); g += Color.green(c); b += Color.blue(c); n++;
                    }
                    if (y > 0) {
                        int c = src[p - w];
                        r += Color.red(c); g += Color.green(c); b += Color.blue(c); n++;
                    }
                    if (y < h - 1) {
                        int c = src[p + w];
                        r += Color.red(c); g += Color.green(c); b += Color.blue(c); n++;
                    }
                    dst[p] = Color.rgb(r / n, g / n, b / n);
                }
            }
            int[] tmp = src;
            src = dst;
            dst = tmp;
        }
        if (src != pixels) {
            System.arraycopy(src, 0, pixels, 0, pixels.length);
        }
        bitmap.setPixels(pixels, 0, w, left, top, w, h);
    }

    /**
     * Blend the worked (erased/blurred) rectangle back toward the original page
     * through a rounded-rectangle alpha mask with a wide feathered band, so the
     * edge fades in gradually instead of ending on a hard rectangle border.
     */
    private static void featherEdges(Bitmap work, Bitmap source, Rect rect) {
        int left = Math.max(0, rect.left);
        int top = Math.max(0, rect.top);
        int right = Math.min(work.getWidth(), rect.right);
        int bottom = Math.min(work.getHeight(), rect.bottom);
        int w = right - left;
        int h = bottom - top;
        if (w <= 4 || h <= 4) {
            return;
        }
        int[] workPix = new int[w * h];
        work.getPixels(workPix, 0, w, left, top, w, h);
        int[] srcPix = new int[w * h];
        source.getPixels(srcPix, 0, w, left, top, w, h);
        float radius = Math.min(16f, Math.min(w, h) * 0.15f);
        // Small outer feather only: just a thin soft rim around the whole block.
        float feather = Math.max(4f, Math.min(12f, Math.min(w, h) * 0.08f));
        float cx = w / 2f - 0.5f;
        float cy = h / 2f - 0.5f;
        float halfW = w / 2f;
        float halfH = h / 2f;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int p = y * w + x;
                float dx = Math.max(Math.abs(x - cx) - (halfW - radius), 0f);
                float dy = Math.max(Math.abs(y - cy) - (halfH - radius), 0f);
                float dist = (float) Math.sqrt(dx * dx + dy * dy) - radius;
                float a = Math.min(1f, Math.max(0f, -dist / feather));
                if (a >= 1f) {
                    continue;
                }
                int o = srcPix[p];
                int n = workPix[p];
                int r = Math.round(Color.red(o) * (1f - a) + Color.red(n) * a);
                int g = Math.round(Color.green(o) * (1f - a) + Color.green(n) * a);
                int b = Math.round(Color.blue(o) * (1f - a) + Color.blue(n) * a);
                workPix[p] = Color.rgb(Math.min(255, r), Math.min(255, g), Math.min(255, b));
            }
        }
        work.setPixels(workPix, 0, w, left, top, w, h);
    }

    /** Separable box blur over one rectangle (used to soften the erased text area). */
    private static void boxBlurRect(Bitmap bitmap, Rect rect, int radius) {
        int left = Math.max(0, rect.left);
        int top = Math.max(0, rect.top);
        int right = Math.min(bitmap.getWidth(), rect.right);
        int bottom = Math.min(bitmap.getHeight(), rect.bottom);
        int w = right - left;
        int h = bottom - top;
        if (w <= 2 || h <= 2 || radius <= 0) {
            return;
        }
        int[] pixels = new int[w * h];
        bitmap.getPixels(pixels, 0, w, left, top, w, h);
        int[] tmp = new int[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int sr = 0, sg = 0, sb = 0, n = 0;
                int x0 = Math.max(0, x - radius);
                int x1 = Math.min(w - 1, x + radius);
                for (int xx = x0; xx <= x1; xx++) {
                    int c = pixels[row + xx];
                    sr += Color.red(c); sg += Color.green(c); sb += Color.blue(c); n++;
                }
                tmp[row + x] = Color.rgb(sr / n, sg / n, sb / n);
            }
        }
        for (int y = 0; y < h; y++) {
            int y0 = Math.max(0, y - radius);
            int y1 = Math.min(h - 1, y + radius);
            for (int x = 0; x < w; x++) {
                int sr = 0, sg = 0, sb = 0, n = 0;
                for (int yy = y0; yy <= y1; yy++) {
                    int c = tmp[yy * w + x];
                    sr += Color.red(c); sg += Color.green(c); sb += Color.blue(c); n++;
                }
                pixels[y * w + x] = Color.rgb(sr / n, sg / n, sb / n);
            }
        }
        bitmap.setPixels(pixels, 0, w, left, top, w, h);
    }

    /**
     * Erase a whole text block: a rounded rectangle with a feathered edge,
     * filled by Jacobi diffusion of the surrounding background so the patch
     * blends softly into gradients instead of showing flat colour blocks.
     */
    private static void eraseBlockArea(Bitmap bitmap, Rect rect, int bg) {
        int left = Math.max(0, rect.left);
        int top = Math.max(0, rect.top);
        int right = Math.min(bitmap.getWidth(), rect.right);
        int bottom = Math.min(bitmap.getHeight(), rect.bottom);
        int w = right - left;
        int h = bottom - top;
        if (w <= 0 || h <= 0) {
            return;
        }
        int[] pixels = new int[w * h];
        bitmap.getPixels(pixels, 0, w, left, top, w, h);
        float radius = Math.min(18f, Math.min(w, h) * 0.25f);
        float feather = Math.max(4f, Math.min(16f, Math.min(w, h) * 0.12f));
        float cx = w / 2f - 0.5f;
        float cy = h / 2f - 0.5f;
        float halfW = w / 2f;
        float halfH = h / 2f;
        float[] alpha = new float[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float dx = Math.max(Math.abs(x - cx) - (halfW - radius), 0f);
                float dy = Math.max(Math.abs(y - cy) - (halfH - radius), 0f);
                float dist = (float) Math.sqrt(dx * dx + dy * dy) - radius;
                alpha[y * w + x] = Math.min(1f, Math.max(0f, -dist / feather));
            }
        }
        int[] cur = pixels.clone();
        for (int p = 0; p < cur.length; p++) {
            if (alpha[p] > 0f) {
                cur[p] = bg;
            }
        }
        int[] nxt = new int[cur.length];
        for (int it = 0; it < 60; it++) {
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    int p = row + x;
                    if (alpha[p] <= 0f) {
                        nxt[p] = cur[p];
                        continue;
                    }
                    int r = 0, g = 0, b = 0, n = 0;
                    if (x > 0) {
                        int c = cur[p - 1];
                        r += Color.red(c); g += Color.green(c); b += Color.blue(c); n++;
                    }
                    if (x < w - 1) {
                        int c = cur[p + 1];
                        r += Color.red(c); g += Color.green(c); b += Color.blue(c); n++;
                    }
                    if (y > 0) {
                        int c = cur[p - w];
                        r += Color.red(c); g += Color.green(c); b += Color.blue(c); n++;
                    }
                    if (y < h - 1) {
                        int c = cur[p + w];
                        r += Color.red(c); g += Color.green(c); b += Color.blue(c); n++;
                    }
                    nxt[p] = Color.rgb(r / n, g / n, b / n);
                }
            }
            int[] tmp = cur;
            cur = nxt;
            nxt = tmp;
        }
        for (int p = 0; p < pixels.length; p++) {
            float a = alpha[p];
            if (a <= 0f) {
                continue;
            }
            int o = pixels[p];
            int n = cur[p];
            int r = Math.round(Color.red(o) * (1f - a) + Color.red(n) * a);
            int g = Math.round(Color.green(o) * (1f - a) + Color.green(n) * a);
            int b = Math.round(Color.blue(o) * (1f - a) + Color.blue(n) * a);
            pixels[p] = Color.rgb(Math.min(255, r), Math.min(255, g), Math.min(255, b));
        }
        bitmap.setPixels(pixels, 0, w, left, top, w, h);
    }

    private static void drawVerticalBlock(Canvas canvas, Rect fill, String text, int fg,
                                          int startSize, int cap, int strokeColor, boolean hasStroke) {
        int pad = 3;
        int maxWidth = Math.max(1, fill.width() - pad * 2);
        int maxHeight = Math.max(1, fill.height() - pad * 2);
        int length = text.length();
        if (length == 0) {
            return;
        }
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(fg);
        paint.setTextAlign(Paint.Align.CENTER);

        int chosen = 8;
        float chosenStep = 8 * 1.12f;
        int chosenPerCol = 1;
        // Grow up to the largest size that still fits the box, so the vertical
        // translation fills the original text area (bounded by the original font).
        int maxSize = Math.min(cap, Math.min(200, Math.max(24, (int) (maxWidth / 1.12f))));
        for (int size = 8; size <= maxSize; size++) {
            float step = size * 1.12f;
            int perCol = (int) (maxHeight / step);
            if (perCol < 1) {
                break;
            }
            int cols = (length + perCol - 1) / perCol;
            if (cols * step <= maxWidth) {
                chosen = size;
                chosenStep = step;
                chosenPerCol = perCol;
            } else {
                break;
            }
        }
        paint.setTextSize(chosen);
        Paint strokePaint = null;
        if (hasStroke) {
            strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            strokePaint.setColor(strokeColor);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeJoin(Paint.Join.ROUND);
            strokePaint.setStrokeWidth(Math.max(2f, chosen * 0.12f));
            strokePaint.setTextAlign(Paint.Align.CENTER);
            strokePaint.setTextSize(chosen);
        }
        Paint.FontMetrics fm = paint.getFontMetrics();
        int cols = (length + chosenPerCol - 1) / chosenPerCol;
        canvas.save();
        canvas.clipRect(fill);
        for (int col = 0; col < cols; col++) {
            int start = col * chosenPerCol;
            int count = Math.min(chosenPerCol, length - start);
            float colRight = fill.right - pad;
            float cx = colRight - col * chosenStep - chosenStep / 2f;
            float colHeight = count * chosenStep;
            float y = fill.top + pad + Math.max(0, (maxHeight - colHeight) / 2f);
            for (int j = 0; j < count; j++) {
                String ch = String.valueOf(text.charAt(start + j));
                float baseline = y + (chosenStep - (fm.descent - fm.ascent)) / 2f - fm.ascent;
                if (strokePaint != null) {
                    canvas.drawText(ch, cx, baseline, strokePaint);
                }
                canvas.drawText(ch, cx, baseline, paint);
                y += chosenStep;
            }
        }
        canvas.restore();
    }

    private static StaticLayout buildLayout(String text, TextPaint paint, int width) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            return StaticLayout.Builder.obtain(text, 0, text.length(), paint, width)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setIncludePad(false)
                    .setLineSpacing(0f, 1f)
                    .build();
        }
        //noinspection deprecation
        return new StaticLayout(text, paint, width, Layout.Alignment.ALIGN_CENTER, 1f, 0f, false);
    }

    private static int estimateBackground(Bitmap bitmap, Rect box) {
        int pad = Math.max(5, Math.min(16, Math.min(box.width(), box.height()) / 5));
        int left = Math.max(0, box.left - pad);
        int top = Math.max(0, box.top - pad);
        int right = Math.min(bitmap.getWidth() - 1, box.right + pad);
        int bottom = Math.min(bitmap.getHeight() - 1, box.bottom + pad);
        if (right <= left || bottom <= top) {
            return Color.WHITE;
        }

        Map<Integer, long[]> stats = new HashMap<>();
        int stepX = Math.max(1, (right - left) / 32);
        int stepY = Math.max(1, (bottom - top) / 32);
        // Sample a thin ring around the text box (background of the bubble).
        for (int x = left; x <= right; x += stepX) {
            sample(bitmap, x, top, stats);
            sample(bitmap, x, bottom, stats);
            sample(bitmap, x, Math.min(box.top, bottom), stats);
        }
        for (int y = top; y <= bottom; y += stepY) {
            sample(bitmap, left, y, stats);
            sample(bitmap, right, y, stats);
        }

        int bestColor = Color.WHITE;
        long bestCount = -1;
        for (long[] s : stats.values()) {
            if (s[0] > bestCount) {
                bestCount = s[0];
                bestColor = Color.rgb((int) (s[1] / s[0]), (int) (s[2] / s[0]), (int) (s[3] / s[0]));
            }
        }
        return bestColor;
    }

    private static void sample(Bitmap bitmap, int x, int y, Map<Integer, long[]> stats) {
        x = Math.max(0, Math.min(bitmap.getWidth() - 1, x));
        y = Math.max(0, Math.min(bitmap.getHeight() - 1, y));
        int color = bitmap.getPixel(x, y);
        int r = Color.red(color);
        int g = Color.green(color);
        int b = Color.blue(color);
        int key = ((r >> 5) << 6) | ((g >> 5) << 3) | (b >> 5);
        long[] s = stats.get(key);
        if (s == null) {
            s = new long[4];
            stats.put(key, s);
        }
        s[0]++;
        s[1] += r;
        s[2] += g;
        s[3] += b;
    }

    // ---------------------------------------------------------------------
    // OpenAI compatible translation API
    // ---------------------------------------------------------------------

    private static List<String> translateBatch(TranslationConfig cfg, List<String> texts,
                                               String previousPageTail, String glossary) throws Exception {
        JSONArray input = new JSONArray();
        for (String t : texts) {
            input.put(t);
        }

        String contextLine = (previousPageTail == null || previousPageTail.isEmpty())
                ? ""
                : "Last lines of the previous page (context only, do not translate): \"" + previousPageTail + "\". ";
        String glossaryLine = (glossary == null || glossary.trim().isEmpty())
                ? ""
                : "Established character-name/term glossary for this manga (always keep these translations exactly): "
                        + glossary.trim() + ". ";
        String system = cfg.prompt;
        if (system == null || system.isEmpty()) {
            system = "You are a professional manga translator. Translate every string in the input JSON array into "
                    + cfg.targetLang + ". Keep character names, honorifics, tone and sound effects natural and concise. "
                    + "The input is the OCR text of ONE manga page: a JSON array of text blocks in reading order. "
                    + "OCR may miss spaces between English words, misread a letter or include stray noise; infer the intended sentence from context. "
                    + "Lines that are broken or stammered because of emotion (like \"N-NO!\", \"Y-YEAH...\", \"TH-THEN\") "
                    + "must be reconstructed using page context and keep the hesitation/stutter feel in the translation; "
                    + "do not translate them word-for-word. "
                    + "The source may be Japanese or English and is often casual spoken language: slang, contractions, "
                    + "colloquial grammar and word order, sentence fragments, sexual words and euphemisms. Translate into "
                    + "natural colloquial " + cfg.targetLang + " while keeping the speaker's tone and register: "
                    + "keep casual speech casual, keep dirty talk dirty, keep vulgarity vulgar. "
                    + "If the source is Japanese: vertical text is read right-to-left, top-to-bottom; keep each speaker's "
                    + "speech level (keigo vs casual) and first-person pronoun (俺/僕/私/あたし etc.) consistent throughout; "
                    + "render honorific suffixes (さん/ちゃん/くん/先輩 etc.) naturally and consistently; translate "
                    + "onomatopoeia and moans as natural Chinese sound words. "
                    + "Japanese personal names written in kanji (e.g. 雄大, 雪) are proper nouns: keep them as written, "
                    + "never translate them by literal meaning, and reuse the same rendering everywhere. "
                    + "Infer idioms and euphemisms from context instead of translating them literally. "
                    + "Keep character-name translations consistent throughout the whole manga: the same name "
                    + "(even when OCR spells it slightly differently, e.g. \"YUKI\" / \"Yuk1\" / \"YUKl\" / \"Yuki\") "
                    + "must always be translated the same way; reuse any name translation already established earlier "
                    + "in the story and never let a character's translated name change from page to page. "
                    + glossaryLine
                    + contextLine
                    + "Reply with ONLY a JSON array of strings with exactly the same number of items and order. No explanations.";
        } else {
            system = system + (glossaryLine.isEmpty() ? "" : "\n" + glossaryLine)
                    + (contextLine.isEmpty() ? "" : "\n" + contextLine)
                    + "\nReply with ONLY a JSON array of strings with exactly the same number of items and order.";
        }
        String content = chatCompletion(cfg, system, input.toString());
        JSONArray arr = parseJsonArray(content);
        if (arr == null) {
            throw new IOException("translation API returned unparsable content: " + clip(content));
        }
        if (arr.length() != texts.size()) {
            // The model sometimes returns fewer/more items than asked; pad with
            // empty strings so the page still renders and the suspicious-retry
            // pass can pick up the missing ones with neighbour context.
            Log.w(TAG, "translation API returned " + arr.length() + " items for " + texts.size() + " blocks");
        }
        List<String> result = new ArrayList<>(texts.size());
        for (int i = 0; i < texts.size(); i++) {
            String s = i < arr.length() ? arr.optString(i, "") : "";
            result.add(s == null ? "" : s);
        }
        return result;
    }

    /**
     * Ask the configured vision model to re-read one text block from a crop of the
     * page (used when the OCR confidence is low). Returns the transcription text.
     */
    private static String visionTranscribe(TranslationConfig cfg, Bitmap source, Rect box) throws Exception {
        Rect r = new Rect(box);
        int pad = 24;
        r.inset(-pad, -pad);
        r.left = Math.max(0, r.left);
        r.top = Math.max(0, r.top);
        r.right = Math.min(source.getWidth(), r.right);
        r.bottom = Math.min(source.getHeight(), r.bottom);
        if (r.width() < 8 || r.height() < 8) {
            return null;
        }
        Bitmap crop = Bitmap.createBitmap(source, r.left, r.top, r.width(), r.height());
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            crop.compress(Bitmap.CompressFormat.PNG, 100, bos);
        } finally {
            crop.recycle();
        }
        String b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        JSONArray content = new JSONArray();
        content.put(new JSONObject().put("type", "text").put("text",
                "Read the text in this manga crop exactly as printed (same language as printed), "
                        + "one line per printed line. Output ONLY the text, no commentary, no translation."));
        content.put(new JSONObject().put("type", "image_url").put("image_url",
                new JSONObject().put("url", "data:image/png;base64," + b64)));
        JSONArray messages = new JSONArray();
        messages.put(new JSONObject().put("role", "user").put("content", content));
        JSONObject body = new JSONObject();
        body.put("model", cfg.visionModel);
        body.put("temperature", 0.0);
        body.put("stream", false);
        body.put("messages", messages);
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection conn = (HttpURLConnection) new URL(endpoint(cfg.visionBaseUrl)).openConnection();
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(120000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        String vkey = (cfg.visionApiKey == null || cfg.visionApiKey.isEmpty()) ? cfg.apiKey : cfg.visionApiKey;
        if (vkey != null && !vkey.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + vkey);
        }
        try {
            OutputStream os = conn.getOutputStream();
            os.write(payload);
            os.flush();
            os.close();
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            String responseText = readAll(is);
            if (code < 200 || code >= 300) {
                throw new IOException("vision API HTTP " + code + ": " + clip(responseText));
            }
            JSONObject response = new JSONObject(responseText);
            JSONArray choices = response.optJSONArray("choices");
            if (choices == null || choices.length() == 0) {
                return null;
            }
            JSONObject message = choices.getJSONObject(0).optJSONObject("message");
            String text = message == null ? null : message.optString("content", "");
            if (text == null) {
                return null;
            }
            text = text.trim();
            if (text.startsWith("```")) {
                int nl = text.indexOf('\n');
                if (nl > 0) {
                    text = text.substring(nl + 1);
                }
                if (text.endsWith("```")) {
                    text = text.substring(0, text.length() - 3);
                }
                text = text.trim();
            }
            return text;
        } finally {
            conn.disconnect();
        }
    }

    /** One OpenAI-compatible chat completion call, returns message content. */
    private static String chatCompletion(TranslationConfig cfg, String system, String userContent) throws Exception {
        return chatCompletion(cfg, system, userContent, 0.2d);
    }

    private static String chatCompletion(TranslationConfig cfg, String system, String userContent,
                                         double temperature) throws Exception {
        JSONArray messages = new JSONArray();
        messages.put(new JSONObject().put("role", "system").put("content", system));
        messages.put(new JSONObject().put("role", "user").put("content", userContent));

        JSONObject body = new JSONObject();
        body.put("model", cfg.model);
        body.put("temperature", temperature);
        body.put("stream", false);
        body.put("messages", messages);

        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection conn = (HttpURLConnection) new URL(endpoint(cfg.baseUrl)).openConnection();
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(120000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("Accept", "application/json");
        if (cfg.apiKey != null && !cfg.apiKey.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + cfg.apiKey);
        }
        try {
            OutputStream os = conn.getOutputStream();
            os.write(payload);
            os.flush();
            os.close();
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            String responseText = readAll(is);
            if (code < 200 || code >= 300) {
                throw new IOException("translation API HTTP " + code + ": " + clip(responseText));
            }
            JSONObject response = new JSONObject(responseText);
            JSONArray choices = response.optJSONArray("choices");
            if (choices == null || choices.length() == 0) {
                throw new IOException("translation API returned no choices: " + clip(responseText));
            }
            JSONObject message = choices.getJSONObject(0).optJSONObject("message");
            String content = message == null ? null : message.optString("content", "");
            if (content == null || content.isEmpty()) {
                throw new IOException("translation API returned empty content");
            }
            return content;
        } finally {
            conn.disconnect();
        }
    }

    /**
     * Retry translations that look suspicious (empty / unchanged / not translated /
     * far too short), giving the model the neighbours and previous page context.
     */
    private static List<String> translateSuspects(TranslationConfig cfg, List<String> sources,
                                                  List<String> firstPass, List<Integer> suspect,
                                                  String previousPageTail) throws Exception {
        JSONArray items = new JSONArray();
        for (int i : suspect) {
            JSONObject o = new JSONObject();
            o.put("ocr", sources.get(i));
            o.put("first_attempt", firstPass.get(i));
            o.put("prev", i > 0 ? sources.get(i - 1) : "");
            o.put("next", i + 1 < sources.size() ? sources.get(i + 1) : "");
            items.put(o);
        }
        String system = "You are a professional manga translator fixing questionable translations. "
                + "Each input item has: ocr (raw OCR text of one text block), first_attempt (may be wrong), "
                + "prev / next (neighbouring blocks on the same page). "
                + (previousPageTail == null || previousPageTail.isEmpty() ? ""
                    : "Last lines of the previous page: \"" + previousPageTail + "\". ")
                + "OCR may drop spaces, misread letters, or split stammered emotional lines (e.g. \"N-NO\", \"Y-YEAH\", \"TH-THEN\"). "
                + "Use the full context to reconstruct the intended sentence (keep the stutter/hesitation in the translation) "
                + "and give the natural translation into " + cfg.targetLang + ". "
                + "Reply with ONLY a JSON array of strings, same order and count as the input items. No explanations.";
        String content = chatCompletion(cfg, system, items.toString());
        JSONArray arr = parseJsonArray(content);
        if (arr == null || arr.length() != suspect.size()) {
            return null;
        }
        List<String> out = new ArrayList<>(firstPass);
        for (int k = 0; k < suspect.size(); k++) {
            String fix = arr.optString(k, "");
            if (fix != null && !fix.trim().isEmpty()) {
                out.set(suspect.get(k), fix);
            }
        }
        return out;
    }

    private static boolean isSuspiciousTranslation(String source, String translated) {
        String s = source == null ? "" : source.trim();
        if (translated == null) {
            return true;
        }
        String t = translated.trim();
        if (t.isEmpty()) {
            return true;
        }
        if (t.equals(s) || t.equalsIgnoreCase(s)) {
            return true;
        }
        int letters = 0;
        int latin = 0;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (Character.isLetter(c)) {
                letters++;
                if (c < 0x250) {
                    latin++;
                }
            }
        }
        if (letters > 0 && latin == letters) {
            return true; // nothing was translated (still Latin only)
        }
        if (s.length() >= 14 && t.length() <= 2) {
            return true;
        }
        return false;
    }

    private static String endpoint(String baseUrl) {
        String url = TranslationConfig.normalizeBaseUrl(baseUrl);
        if (url.endsWith("/chat/completions")) {
            return url;
        }
        if (url.endsWith("/v1")) {
            return url + "/chat/completions";
        }
        return url + "/v1/chat/completions";
    }

    private static JSONArray parseJsonArray(String content) {
        int start = content.indexOf('[');
        int end = content.lastIndexOf(']');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            return new JSONArray(content.substring(start, end + 1));
        } catch (Exception e) {
            return null;
        }
    }

    private static String readAll(InputStream is) throws IOException {
        if (is == null) {
            return "";
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toString("UTF-8");
        } finally {
            try {
                is.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static String clip(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 300 ? s.substring(0, 300) + "..." : s;
    }

    // ---------------------------------------------------------------------
    // Cache helpers
    // ---------------------------------------------------------------------

    private static String buildCacheKey(String pageKey, TranslationConfig cfg) {
        return pageKey + "|" + cfg.sourceLang + "|" + cfg.targetLang + "|" + cfg.model
                + "|" + (cfg.prompt == null ? 0 : cfg.prompt.hashCode())
                + "|" + TranslationConfig.normalizeOutputDirection(cfg.outputDirection)
                + "|ts-" + TranslationConfig.normalizeTextStyle(cfg.textStyle)
                + (TranslationConfig.ENGINE_PPOCR.equals(cfg.ocrEngine) ? "|ppocr32" : "")
                + "|v4";
    }

    public static boolean hasPageCache(Context context, String pageKey, TranslationConfig cfg) {
        if (pageKey == null || cfg == null) {
            return false;
        }
        String cacheKey = buildCacheKey(pageKey, cfg);
        File file = new File(TranslationConfig.cacheDir(context), sha1(cacheKey) + ".jpg");
        if (file.exists() && file.length() > 0) {
            return true;
        }
        File skip = new File(TranslationConfig.cacheDir(context), sha1(cacheKey) + ".skip");
        return skip.exists();
    }

    /**
     * Remove the cached translated image for one page under the given config.
     * Returns true if a cache file was deleted.
     */
    public static boolean deletePageCache(Context context, String pageKey, TranslationConfig cfg) {
        if (pageKey == null || cfg == null) {
            return false;
        }
        String cacheKey = buildCacheKey(pageKey, cfg);
        File file = new File(TranslationConfig.cacheDir(context), sha1(cacheKey) + ".jpg");
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        boolean deleted = false;
        if (file.exists()) {
            deleted = file.delete();
        }
        if (tmp.exists()) {
            tmp.delete();
        }
        File skip = new File(TranslationConfig.cacheDir(context), sha1(cacheKey) + ".skip");
        if (skip.exists()) {
            skip.delete();
            deleted = true;
        }
        return deleted;
    }

    private static void writeCacheMeta(File metaFile, String galleryKey, String galleryLabel, String pageKey) {
        try {
            String k = sanitizeMeta(galleryKey, "legacy");
            String l = sanitizeMeta(galleryLabel, "未命名画廊");
            String p = sanitizeMeta(pageKey, "");
            try (FileOutputStream os = new FileOutputStream(metaFile)) {
                os.write((k + "\n" + l + "\n" + p + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
        }
    }

    private static String sanitizeMeta(String value, String fallback) {
        if (value == null || value.trim().isEmpty()) {
            return fallback;
        }
        return value.replace('\n', ' ').replace('\r', ' ').trim();
    }

    private static boolean saveJpeg(Bitmap bitmap, File file) {
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        try {
            OutputStream os = new FileOutputStream(tmp);
            boolean ok;
            try {
                ok = bitmap.compress(Bitmap.CompressFormat.JPEG, 90, os);
            } finally {
                os.close();
            }
            if (!ok) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return false;
            }
            if (file.exists()) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
            return tmp.renameTo(file);
        } catch (IOException e) {
            Log.w(TAG, "save cache failed", e);
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
    }

    private static String sha1(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
