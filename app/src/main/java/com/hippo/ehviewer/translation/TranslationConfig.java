package com.hippo.ehviewer.translation;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;

/**
 * Configuration and persistent cache helpers for the built-in manga translator.
 */
public final class TranslationConfig {

    private static final String PREFS = "manga_translation";

    public boolean autoTranslate;
    public boolean showOriginal;
    public String baseUrl;
    public String apiKey;
    public String model;
    public String targetLang;
    public String sourceLang;
    public String outputDirection;
    public String textStyle;
    public String ocrEngine;
    public String visionBaseUrl;
    public String visionApiKey;
    public String visionModel;
    public String prompt;

    public static final String DIRECTION_AUTO = "auto";
    public static final String DIRECTION_HORIZONTAL = "horizontal";
    public static final String DIRECTION_VERTICAL = "vertical";

    public static final String ENGINE_MLKIT = "mlkit";
    public static final String ENGINE_PPOCR = "ppocr";

    private TranslationConfig() {
    }

    public static TranslationConfig load(Context context) {
        SharedPreferences sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        TranslationConfig cfg = new TranslationConfig();
        cfg.autoTranslate = sp.getBoolean("auto_translate", true);
        cfg.showOriginal = sp.getBoolean("show_original", false);
        cfg.baseUrl = normalizeBaseUrl(sp.getString("base_url", ""));
        cfg.apiKey = sp.getString("api_key", "").trim();
        cfg.model = sp.getString("model", "deepseek-chat").trim();
        cfg.targetLang = sp.getString("target_lang", "简体中文").trim();
        cfg.sourceLang = sp.getString("source_lang", "ja").trim();
        cfg.outputDirection = normalizeOutputDirection(sp.getString("output_direction", DIRECTION_AUTO));
        cfg.textStyle = STYLE_WHITE_BLACK;
        cfg.ocrEngine = normalizeOcrEngine(sp.getString("ocr_engine", ENGINE_MLKIT));
        cfg.visionBaseUrl = normalizeBaseUrl(sp.getString("vision_base_url", ""));
        cfg.visionApiKey = sp.getString("vision_api_key", "").trim();
        cfg.visionModel = sp.getString("vision_model", "").trim();
        cfg.prompt = sp.getString("prompt", "").trim();
        return cfg;
    }

    public static void save(Context context, TranslationConfig cfg) {
        SharedPreferences sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        sp.edit()
                .putBoolean("auto_translate", cfg.autoTranslate)
                .putBoolean("show_original", cfg.showOriginal)
                .putString("base_url", normalizeBaseUrl(cfg.baseUrl))
                .putString("api_key", cfg.apiKey == null ? "" : cfg.apiKey.trim())
                .putString("model", cfg.model == null || cfg.model.trim().isEmpty() ? "deepseek-chat" : cfg.model.trim())
                .putString("target_lang", cfg.targetLang == null || cfg.targetLang.trim().isEmpty() ? "简体中文" : cfg.targetLang.trim())
                .putString("source_lang", cfg.sourceLang == null || cfg.sourceLang.trim().isEmpty() ? "ja" : cfg.sourceLang.trim())
                .putString("output_direction", normalizeOutputDirection(cfg.outputDirection))
                .putString("text_style", normalizeTextStyle(cfg.textStyle))
                .putString("ocr_engine", normalizeOcrEngine(cfg.ocrEngine))
                .putString("vision_base_url", cfg.visionBaseUrl == null ? "" : cfg.visionBaseUrl.trim())
                .putString("vision_api_key", cfg.visionApiKey == null ? "" : cfg.visionApiKey.trim())
                .putString("vision_model", cfg.visionModel == null ? "" : cfg.visionModel.trim())
                .putString("prompt", cfg.prompt == null ? "" : cfg.prompt.trim())
                .apply();
    }

    /** OCR engine choice: "mlkit" (default) or "ppocr" (PaddleOCR ONNX models). */
    public static String normalizeOcrEngine(String raw) {
        if (raw == null) {
            return ENGINE_MLKIT;
        }
        String v = raw.trim().toLowerCase();
        if (v.equals("ppocr") || v.equals("paddle") || v.equals("paddleocr") || v.contains("pp-ocr")) {
            return ENGINE_PPOCR;
        }
        return ENGINE_MLKIT;
    }

    public static String ocrEngineLabel(String engine) {
        return ENGINE_PPOCR.equals(normalizeOcrEngine(engine)) ? "PP-OCR（小模型，果冻字/艺术字更准）" : "ML Kit（默认）";
    }

    /**
     * Normalize the translated-text layout direction setting to one of
     * auto / horizontal / vertical. Accepts English and Chinese spellings.
     */
    public static String normalizeOutputDirection(String raw) {
        if (raw == null) {
            return DIRECTION_AUTO;
        }
        String v = raw.trim().toLowerCase();
        if (v.isEmpty() || v.equals("auto") || v.contains("自动")) {
            return DIRECTION_AUTO;
        }
        if (v.equals("horizontal") || v.equals("h") || v.contains("横")) {
            return DIRECTION_HORIZONTAL;
        }
        if (v.equals("vertical") || v.equals("v") || v.contains("竖") || v.contains("縱") || v.contains("纵")) {
            return DIRECTION_VERTICAL;
        }
        return DIRECTION_AUTO;
    }

    /** Cycle auto -> horizontal -> vertical -> auto for the quick toggle button. */
    public static String nextOutputDirection(String current) {
        String v = normalizeOutputDirection(current);
        if (DIRECTION_AUTO.equals(v)) {
            return DIRECTION_HORIZONTAL;
        }
        if (DIRECTION_HORIZONTAL.equals(v)) {
            return DIRECTION_VERTICAL;
        }
        return DIRECTION_AUTO;
    }

    public static final String STYLE_AUTO = "auto";
    public static final String STYLE_WHITE_BLACK = "white_black";
    public static final String STYLE_BLACK_WHITE = "black_white";
    public static final String STYLE_WHITE = "white";
    public static final String STYLE_BLACK = "black";

    public static String normalizeTextStyle(String raw) {
        // 整部漫画的译文样式统一为「黑外框 + 白字主体」。
        return STYLE_WHITE_BLACK;
    }

    public static String nextTextStyle(String current) {
        String v = normalizeTextStyle(current);
        if (STYLE_AUTO.equals(v)) return STYLE_WHITE_BLACK;
        if (STYLE_WHITE_BLACK.equals(v)) return STYLE_BLACK_WHITE;
        if (STYLE_BLACK_WHITE.equals(v)) return STYLE_WHITE;
        if (STYLE_WHITE.equals(v)) return STYLE_BLACK;
        return STYLE_AUTO;
    }

    public static String textStyleLabel(String style) {
        String v = normalizeTextStyle(style);
        if (STYLE_WHITE_BLACK.equals(v)) return "白字黑边";
        if (STYLE_BLACK_WHITE.equals(v)) return "黑字白边";
        if (STYLE_WHITE.equals(v)) return "纯白";
        if (STYLE_BLACK.equals(v)) return "纯黑";
        return "白字黑边（全漫统一）";
    }

    public static String outputDirectionLabel(String direction) {
        String v = normalizeOutputDirection(direction);
        if (DIRECTION_HORIZONTAL.equals(v)) {
            return "横排";
        }
        if (DIRECTION_VERTICAL.equals(v)) {
            return "竖排";
        }
        return "自动（跟随原文方向）";
    }

    /**
     * Be forgiving about hand-typed API addresses: add https:// when missing,
     * strip trailing slashes and turn a common "domain.v1" typo into "domain/v1".
     */
    public static String normalizeBaseUrl(String raw) {
        if (raw == null) {
            return "";
        }
        String url = raw.trim();
        if (url.isEmpty()) {
            return "";
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = "https://" + url;
        }
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        if (url.endsWith(".v1")) {
            url = url.substring(0, url.length() - 3) + "/v1";
        }
        return url;
    }

    public boolean isReady() {
        return autoTranslate && baseUrl != null && !baseUrl.isEmpty();
    }

    public static File cacheDir(Context context) {
        File dir = new File(context.getFilesDir(), "translation_cache");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    public static void clearCache(Context context) {
        File dir = cacheDir(context);
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }
}
