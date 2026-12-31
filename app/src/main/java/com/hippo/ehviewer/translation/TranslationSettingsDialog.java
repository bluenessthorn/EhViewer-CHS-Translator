package com.hippo.ehviewer.translation;

import android.app.AlertDialog;
import android.content.Context;
import android.text.InputType;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Simple settings dialog for the built-in manga translator.
 */
public final class TranslationSettingsDialog {

    private TranslationSettingsDialog() {
    }

    public static void show(final Context context) {
        final TranslationConfig cfg = TranslationConfig.load(context);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * context.getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        final EditText baseUrl = addField(context, root, "API 地址（OpenAI 兼容）", "例如 https://api.deepseek.com/v1", cfg.baseUrl, InputType.TYPE_TEXT_VARIATION_URI);
        final EditText apiKey = addField(context, root, "API Key", "sk-...", cfg.apiKey, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final EditText model = addField(context, root, "模型名", "deepseek-chat", cfg.model, InputType.TYPE_CLASS_TEXT);
        final String[] sourceLangValues = {"auto", "ja", "en", "zh"};
        final android.widget.Spinner sourceLang = addSpinner(context, root, "原文语言（OCR 源语言）",
                new String[]{"自动检测", "日语", "英语", "中文"}, sourceLangValues, cfg.sourceLang);
        final EditText ocrEngine = addField(context, root, "OCR 引擎（mlkit / ppocr）", "mlkit 或 ppocr（PP-OCR 小模型，艺术字更准）", cfg.ocrEngine, InputType.TYPE_CLASS_TEXT);
        final EditText visionBaseUrl = addField(context, root, "识图模型 API 地址（可选，低置信度文字用它重读）", "留空则关闭；OpenAI 兼容地址", cfg.visionBaseUrl, InputType.TYPE_TEXT_VARIATION_URI);
        final EditText visionApiKey = addField(context, root, "识图模型 API Key（可选，留空用上面同一把 Key）", "sk-...", cfg.visionApiKey, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final EditText visionModel = addField(context, root, "识图模型名（可选）", "例如 deepseek-flash / qwen-vl-plus", cfg.visionModel, InputType.TYPE_CLASS_TEXT);
        final EditText targetLang = addField(context, root, "目标语言", "简体中文", cfg.targetLang, InputType.TYPE_CLASS_TEXT);
        final EditText outputDirection = addField(context, root, "译文方向（自动跟随原文 / 横排 / 竖排）", "auto / 横排 / 竖排", TranslationConfig.outputDirectionLabel(cfg.outputDirection), InputType.TYPE_CLASS_TEXT);
        final EditText prompt = addField(context, root, "自定义提示词（可留空）", "留空使用漫画口语翻译提示词", cfg.prompt, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        prompt.setMinLines(3);

        final CheckBox auto = new CheckBox(context);
        auto.setText("自动翻译（每页显示后自动翻译并嵌入图片）");
        auto.setChecked(cfg.autoTranslate);
        root.addView(auto);

        final TextView ocrStatus = new TextView(context);
        ocrStatus.setTextSize(12);
        ocrStatus.setText("OCR 模型：PP-OCRv6_manga 已内置在安装包中（det 1.8MB + rec 21.3MB + 字典），无需下载，支持日语 / 中文 / 英文。");
        root.addView(ocrStatus);

        TextView tip = new TextView(context);
        tip.setTextSize(12);
        tip.setText("API 地址填 OpenAI 兼容的 Base URL（通常以 /v1 结尾），如 https://api.deepseek.com/v1，程序会自动补 /chat/completions；" +
                "注意路径分隔符是斜杠 / 而不是点。非 /v1 路径的服务商请填以 /chat/completions 结尾的完整地址。\n" +
                "API Key 只填一行密钥（通常以 sk- 开头），不要粘贴 cookie 或带换行的内容。\n" +
                "翻译结果会缓存到应用私有目录，翻过的页再次打开直接显示译图。原文语言可选：自动检测 / 日语 / 英语 / 中文（当前模型 PP-OCRv6_manga 支持日文、中文、英文）。\n" +
                "译文方向：auto=按原文方向（英文横排、竖排日文对应竖排中文），横排=强制横排，竖排=强制竖排；阅读菜单里也有快捷按钮可随时切换。\n" +
                "OCR 引擎：mlkit=系统自带（按原文语言选用日/中/英/韩识别器）；ppocr=内置 PP-OCRv6_manga 模型（约 23MB，日/中/英通用，对漫画描边字、竖排更准）。");
        root.addView(tip);

        ScrollView scroll = new ScrollView(context);
        scroll.addView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(context)
                .setTitle("漫画翻译设置")
                .setView(scroll)
                .setPositiveButton("保存", (dialog, which) -> {
                    cfg.autoTranslate = auto.isChecked();
                    cfg.baseUrl = baseUrl.getText().toString().trim();
                    cfg.apiKey = apiKey.getText().toString().trim();
                    cfg.model = model.getText().toString().trim();
                    cfg.sourceLang = sourceLangValues[Math.max(0, sourceLang.getSelectedItemPosition())];
                    cfg.ocrEngine = TranslationConfig.normalizeOcrEngine(ocrEngine.getText().toString());
                    cfg.visionBaseUrl = visionBaseUrl.getText().toString().trim();
                    cfg.visionApiKey = visionApiKey.getText().toString().trim();
                    cfg.visionModel = visionModel.getText().toString().trim();
                    cfg.targetLang = targetLang.getText().toString().trim();
                    cfg.outputDirection = TranslationConfig.normalizeOutputDirection(outputDirection.getText().toString());
                    cfg.prompt = prompt.getText().toString().trim();
                    TranslationConfig.save(context, cfg);
                    Toast.makeText(context, "已保存翻译设置", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .setNeutralButton("清空译图缓存", (dialog, which) -> {
                    TranslationConfig.clearCache(context);
                    Toast.makeText(context, "译图缓存已清空", Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    private static void updateOcrStatus(Context context, TextView status) {
        status.setText(MangaOcrEngine.isReady(context)
                ? "日漫 OCR 模型：已就绪（竖排日文用 manga-ocr 识别）"
                : "日漫 OCR 模型：未下载（竖排日文会退回 ML Kit，识别顺序容易乱）");
    }

    private static android.widget.Spinner addSpinner(Context context, LinearLayout parent, String label,
                                                     String[] labels, String[] values, String currentValue) {
        TextView labelView = new TextView(context);
        labelView.setText(label);
        labelView.setTextSize(13);
        labelView.setPadding(0, 10, 0, 0);
        parent.addView(labelView);

        android.widget.Spinner spinner = new android.widget.Spinner(context);
        android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<>(
                context, android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        String cur = currentValue == null ? "" : currentValue.trim().toLowerCase();
        int sel = 0;
        for (int i = 0; i < values.length; i++) {
            if (values[i].equalsIgnoreCase(cur)) {
                sel = i;
                break;
            }
        }
        spinner.setSelection(sel);
        parent.addView(spinner);
        return spinner;
    }

    private static EditText addField(Context context, LinearLayout parent, String label, String hint, String value, int inputType) {
        TextView labelView = new TextView(context);
        labelView.setText(label);
        labelView.setTextSize(13);
        labelView.setPadding(0, 10, 0, 0);
        parent.addView(labelView);

        EditText edit = new EditText(context);
        edit.setHint(hint);
        edit.setText(value);
        edit.setSingleLine((inputType & InputType.TYPE_TEXT_FLAG_MULTI_LINE) == 0);
        edit.setInputType(inputType);
        edit.setTransformationMethod((inputType & InputType.TYPE_TEXT_VARIATION_PASSWORD) != 0
                ? android.text.method.PasswordTransformationMethod.getInstance() : null);
        parent.addView(edit);
        return edit;
    }
}
