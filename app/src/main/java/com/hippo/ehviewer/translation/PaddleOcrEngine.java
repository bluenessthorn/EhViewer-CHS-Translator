package com.hippo.ehviewer.translation;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

/**
 * Lightweight on-device PaddleOCR engine (ONNX Runtime) for stylised comic
 * lettering: PP-OCRv5 mobile detector (DB) + PP-OCRv6 tiny recognizer (CTC).
 *
 * Models and the character dictionary are bundled as assets under ppocr/ and
 * copied into app-private storage on first use (~9 MB total).
 */
public final class PaddleOcrEngine {

    private static final String TAG = "PaddleOcrEngine";
    private static final String ASSET_DIR = "ppocr";
    private static final String DET_FILE = "det.onnx";
    private static final String REC_FILE = "rec.onnx";
    private static final String DICT_FILE = "dict.txt";

    private static final int DET_MAX_SIDE = 960;
    // Recommended DB post-processing for PP-OCRv6_manga (Kellenok v0.3).
    private static final float DET_THRESH = 0.15f;
    private static final float DET_BOX_THRESH = 0.25f;
    private static final float DET_UNCLIP_RATIO = 1.4f;
    // No extra padding: the unclip expansion (DET_UNCLIP_RATIO) already covers the
    // glyph area. A 1.25x pad made adjacent vertical columns overlap, so both
    // boxes recognised the same sentence and the merged block showed it twice.
    private static final float CROP_PAD = 1.0f;
    private static final int REC_HEIGHT = 48;
    private static final int REC_MAX_WIDTH = 3200;

    /** One recognized text line in page pixel coordinates. */
    public static final class Line {
        public final Rect rect;
        public final String text;
        /** Mean CTC confidence (0..1) of the decoded characters; -1 when unknown. */
        public final float confidence;

        public Line(Rect rect, String text) {
            this(rect, text, -1f);
        }

        public Line(Rect rect, String text, float confidence) {
            this.rect = rect;
            this.text = text;
            this.confidence = confidence;
        }
    }

    private static PaddleOcrEngine sInstance;

    private final OrtEnvironment mEnv;
    private final OrtSession mDet;
    private final OrtSession mRec;
    private final String mDetInput;
    private final String mDetOutput;
    private final String mRecInput;
    private final String mRecOutput;
    private final List<String> mDict;

    private PaddleOcrEngine(Context context) throws Exception {
        mEnv = OrtEnvironment.getEnvironment();
        File dir = modelDir(context);
        OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
        try {
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT);
            opts.setIntraOpNumThreads(2);
        } catch (Throwable ignored) {
        }
        mDet = mEnv.createSession(new File(dir, DET_FILE).getAbsolutePath(), opts);
        mRec = mEnv.createSession(new File(dir, REC_FILE).getAbsolutePath(), opts);
        mDetInput = mDet.getInputNames().iterator().next();
        mDetOutput = mDet.getOutputNames().iterator().next();
        mRecInput = mRec.getInputNames().iterator().next();
        mRecOutput = mRec.getOutputNames().iterator().next();
        mDict = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(new File(dir, DICT_FILE)), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                mDict.add(line);
            }
        }
        Log.d(TAG, "loaded det/rec models, dict=" + mDict.size());
    }

    public static File modelDir(Context context) {
        File dir = new File(context.getFilesDir(), ASSET_DIR);
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    public static boolean isReady(Context context) {
        File dir = modelDir(context);
        return new File(dir, DET_FILE).length() > 100000
                && new File(dir, REC_FILE).length() > 100000
                && new File(dir, DICT_FILE).length() > 1000;
    }

    /** Copy bundled models out of assets when missing or truncated. */
    private static final String MODEL_VERSION = "ppocrv6_manga_v03";

    public static void installFromAssets(Context context) {
        File dir = modelDir(context);
        File verFile = new File(dir, ".model_version");
        String oldVer = "";
        if (verFile.exists()) {
            try (InputStream is = new FileInputStream(verFile)) {
                byte[] b = new byte[64];
                int n = is.read(b);
                if (n > 0) {
                    oldVer = new String(b, 0, n, java.nio.charset.StandardCharsets.UTF_8).trim();
                }
            } catch (Throwable ignored) {
            }
        }
        boolean forceCopy = !MODEL_VERSION.equals(oldVer);
        String[] names = {DET_FILE, REC_FILE, DICT_FILE};
        for (String name : names) {
            File target = new File(dir, name);
            if (!forceCopy && target.exists() && target.length() > 100) {
                continue;
            }
            try (InputStream is = context.getAssets().open(ASSET_DIR + "/" + name);
                 FileOutputStream os = new FileOutputStream(target)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = is.read(buf)) != -1) {
                    os.write(buf, 0, n);
                }
                Log.d(TAG, "installed " + name + " (" + target.length() + " bytes)");
            } catch (Throwable t) {
                Log.w(TAG, "install " + name + " failed", t);
            }
        }
        try (FileOutputStream vs = new FileOutputStream(verFile)) {
            vs.write(MODEL_VERSION.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    public static synchronized PaddleOcrEngine get(Context context) throws Exception {
        if (sInstance == null) {
            installFromAssets(context);
            sInstance = new PaddleOcrEngine(context);
        }
        return sInstance;
    }

    public static synchronized void reset() {
        if (sInstance != null) {
            sInstance.close();
            sInstance = null;
        }
    }

    private void close() {
        try {
            mDet.close();
        } catch (Throwable ignored) {
        }
        try {
            mRec.close();
        } catch (Throwable ignored) {
        }
    }

    /**
     * Run detection + recognition on a page bitmap. Returns recognized lines in
     * page pixel coordinates; an empty list on failure.
     */
    public static List<Line> recognize(Context context, Bitmap page) {
        if (page == null || page.getWidth() < 16 || page.getHeight() < 16) {
            return Collections.emptyList();
        }
        try {
            return get(context).recognizeInternal(page);
        } catch (Throwable t) {
            Log.w(TAG, "paddle ocr failed", t);
            return Collections.emptyList();
        }
    }

    private synchronized List<Line> recognizeInternal(Bitmap page) {
        int w0 = page.getWidth();
        int h0 = page.getHeight();
        float scale = Math.min(1f, (float) DET_MAX_SIDE / Math.max(w0, h0));
        int nh = Math.max(32, Math.round(h0 * scale / 32f) * 32);
        int nw = Math.max(32, Math.round(w0 * scale / 32f) * 32);

        // ---- detection ----
        float[] prob;
        try {
            Bitmap detBmp = Bitmap.createScaledBitmap(page, nw, nh, true);
            float[] data = new float[3 * nw * nh];
            int[] px = new int[nw * nh];
            detBmp.getPixels(px, 0, nw, 0, 0, nw, nh);
            if (detBmp != page) {
                detBmp.recycle();
            }
            int plane = nw * nh;
            for (int i = 0; i < px.length; i++) {
                int p = px[i];
                data[i] = (((p >> 16 & 0xFF) / 255f) - 0.485f) / 0.229f;
                data[plane + i] = (((p >> 8 & 0xFF) / 255f) - 0.456f) / 0.224f;
                data[2 * plane + i] = (((p & 0xFF) / 255f) - 0.406f) / 0.225f;
            }
            try (OnnxTensor in = OnnxTensor.createTensor(mEnv, FloatBuffer.wrap(data),
                    new long[]{1, 3, nh, nw});
                 OrtSession.Result res = mDet.run(Collections.singletonMap(mDetInput, in))) {
                OnnxTensor out = (OnnxTensor) res.get(mDetOutput).get();
                FloatBuffer fb = out.getFloatBuffer();
                prob = new float[nw * nh];
                fb.get(prob, 0, Math.min(prob.length, fb.remaining()));
            }
        } catch (Throwable t) {
            Log.w(TAG, "det failed", t);
            return Collections.emptyList();
        }

        // ---- connected components -> candidate boxes ----
        boolean[] on = new boolean[nw * nh];
        for (int i = 0; i < on.length; i++) {
            on[i] = prob[i] > DET_THRESH;
        }
        boolean[] seen = new boolean[nw * nh];
        int[] stack = new int[nw * nh];
        List<Rect> boxes = new ArrayList<>();
        for (int seed = 0; seed < on.length; seed++) {
            if (!on[seed] || seen[seed]) {
                continue;
            }
            int top = 0;
            stack[top++] = seed;
            seen[seed] = true;
            int minX = nw, maxX = -1, minY = nh, maxY = -1;
            double sum = 0;
            int cnt = 0;
            while (top > 0) {
                int idx = stack[--top];
                int x = idx % nw;
                int y = idx / nw;
                if (x < minX) minX = x;
                if (x > maxX) maxX = x;
                if (y < minY) minY = y;
                if (y > maxY) maxY = y;
                sum += prob[idx];
                cnt++;
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dy == 0) continue;
                        int xx = x + dx, yy = y + dy;
                        if (xx < 0 || yy < 0 || xx >= nw || yy >= nh) continue;
                        int ni = yy * nw + xx;
                        if (on[ni] && !seen[ni]) {
                            seen[ni] = true;
                            stack[top++] = ni;
                        }
                    }
                }
            }
            if (cnt < 12) {
                continue;
            }
            float score = (float) (sum / cnt);
            if (score < DET_BOX_THRESH) {
                continue;
            }
            int bw = maxX - minX + 1;
            int bh = maxY - minY + 1;
            if (Math.min(bw, bh) < 3) {
                continue;
            }
            float area = (float) bw * bh;
            float perim = 2f * (bw + bh);
            float d = area * DET_UNCLIP_RATIO / Math.max(1f, perim);
            float inv = 1f / scale;
            float cx = (minX + maxX + 1) / 2f;
            float cy = (minY + maxY + 1) / 2f;
            float halfW = (bw / 2f + d) * inv * CROP_PAD;
            float halfH = (bh / 2f + d) * inv * CROP_PAD;
            int l = Math.max(0, Math.round(cx * inv - halfW));
            int tp = Math.max(0, Math.round(cy * inv - halfH));
            int r = Math.min(w0, Math.round(cx * inv + halfW));
            int b = Math.min(h0, Math.round(cy * inv + halfH));
            if (r - l < 6 || b - tp < 6) {
                continue;
            }
            boxes.add(new Rect(l, tp, r, b));
        }
        // Reading order: top-to-bottom, then left-to-right.
        Collections.sort(boxes, (a, b) -> {
            int dy = a.top - b.top;
            if (Math.abs(dy) > 16) {
                return dy;
            }
            return a.left - b.left;
        });

        List<Line> lines = new ArrayList<>();
        for (Rect r : boxes) {
            try {
                float[] conf = new float[1];
                String text = recognizeLine(page, r, conf);
                if (text != null) {
                    text = text.trim();
                }
                if (text != null && !text.isEmpty()) {
                    lines.add(new Line(r, text, conf[0]));
                }
            } catch (Throwable t) {
                Log.w(TAG, "rec line failed", t);
            }
        }
        Log.d(TAG, "recognize done boxes=" + boxes.size() + " lines=" + lines.size());
        return lines;
    }

    private String recognizeLine(Bitmap page, Rect r, float[] confOut) throws Exception {
        Bitmap crop = Bitmap.createBitmap(page, r.left, r.top, r.width(), r.height());
        if (crop.getHeight() > crop.getWidth() * 1.5f) {
            Matrix m = new Matrix();
            // Vertical text reads top-to-bottom; rotate CCW so it reads left-to-right
            // (same as the PP-OCRv6_manga reference implementation).
            m.postRotate(-90);
            Bitmap rot = Bitmap.createBitmap(crop, 0, 0, crop.getWidth(), crop.getHeight(), m, false);
            if (rot != crop) {
                crop.recycle();
            }
            crop = rot;
        }
        int rw = Math.max(16, Math.round((float) REC_HEIGHT * crop.getWidth()
                / Math.max(1, crop.getHeight())));
        rw = Math.min(rw, REC_MAX_WIDTH);
        Bitmap resized = Bitmap.createScaledBitmap(crop, rw, REC_HEIGHT, true);
        if (resized != crop) {
            crop.recycle();
        }
        int[] px = new int[REC_HEIGHT * rw];
        resized.getPixels(px, 0, rw, 0, 0, rw, REC_HEIGHT);
        resized.recycle();
        int plane = REC_HEIGHT * rw;
        float[] data = new float[3 * plane];
        for (int i = 0; i < px.length; i++) {
            int p = px[i];
            data[i] = (((p >> 16 & 0xFF) / 255f) - 0.5f) / 0.5f;
            data[plane + i] = (((p >> 8 & 0xFF) / 255f) - 0.5f) / 0.5f;
            data[2 * plane + i] = (((p & 0xFF) / 255f) - 0.5f) / 0.5f;
        }
        try (OnnxTensor in = OnnxTensor.createTensor(mEnv, FloatBuffer.wrap(data),
                new long[]{1, 3, REC_HEIGHT, rw});
             OrtSession.Result res = mRec.run(Collections.singletonMap(mRecInput, in))) {
            OnnxTensor out = (OnnxTensor) res.get(mRecOutput).get();
            long[] shape = out.getInfo().getShape();
            int tCount = (int) shape[1];
            int cCount = (int) shape[2];
            FloatBuffer fb = out.getFloatBuffer();
            StringBuilder sb = new StringBuilder();
            int prev = -1;
            double confSum = 0;
            int confCnt = 0;
            for (int t = 0; t < tCount; t++) {
                int base = t * cCount;
                int best = 0;
                float bestV = Float.NEGATIVE_INFINITY;
                double sumExp = 0;
                for (int c = 0; c < cCount; c++) {
                    float v = fb.get(base + c);
                    if (v > bestV) {
                        bestV = v;
                        best = c;
                    }
                }
                for (int c = 0; c < cCount; c++) {
                    sumExp += Math.exp(fb.get(base + c) - bestV);
                }
                double prob = 1.0 / sumExp;
                if (best != prev && best != 0) {
                    int idx = best - 1;
                    if (idx < mDict.size()) {
                        sb.append(mDict.get(idx));
                    } else if (idx == mDict.size()) {
                        sb.append(' ');
                    }
                    confSum += prob;
                    confCnt++;
                }
                prev = best;
            }
            confOut[0] = confCnt > 0 ? (float) (confSum / confCnt) : 0f;
            return sb.toString();
        }
    }
}
