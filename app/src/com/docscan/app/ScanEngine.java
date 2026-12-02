package com.docscan.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

import com.coloros.docrectification.DocRectifier;
import com.coloros.docrectification.QuadBox;

/**
 * 扫描引擎封装层：对上层 UI 提供统一的"检测 + 矫正"接口，
 * 屏蔽 native 细节与线程调度。
 */
public class ScanEngine {

    private static final String TAG = "ScanEngine";

    private final Context appContext;
    private final DocRectifier rectifier = DocRectifier.getInstance();

    /** 检测类型参数，与原版 OSee 调用保持一致。 */
    private static final int DETECT_TYPE = 0;

    public ScanEngine(Context context) {
        this.appContext = context.getApplicationContext();
    }

    /** 是否已完成模型初始化。 */
    public boolean isReady() {
        return rectifier.isModelReady();
    }

    /** native 库是否加载成功。 */
    public boolean isLibraryLoaded() {
        return rectifier.isLibraryLoaded();
    }

    /**
     * 初始化模型（阻塞）。必须在后台线程调用。
     */
    public void initModel() {
        rectifier.initModelSync(appContext);
    }

    /**
     * 检测文档并矫正。
     *
     * @param source 输入位图
     * @return 矫正结果；失败返回 null
     */
    public ScanResult detectAndRectify(Bitmap source) {
        if (source == null) {
            return null;
        }
        long t0 = System.currentTimeMillis();
        QuadBox box = rectifier.docDetectAndRectify(source, DETECT_TYPE);
        long cost = System.currentTimeMillis() - t0;
        if (box == null) {
            Log.w(TAG, "no document detected, cost=" + cost + "ms");
            return null;
        }
        Log.i(TAG, "detect ok, cost=" + cost + "ms, points="
                + (box.points == null ? "null" : box.points.length + ""));
        return new ScanResult(source, box.bitmap, box.points, cost);
    }

    /**
     * 仅检测四角坐标，用于实时预览框选。
     */
    public int[] detectPoints(Bitmap source) {
        return rectifier.docDetectPoint(source, DETECT_TYPE);
    }

    /**
     * 按指定四角做透视矫正。
     */
    public Bitmap rectifyByPoint(Bitmap source, int[] points) {
        return rectifier.docRectifyByPoint(source, points);
    }

    /**
     * 扫描结果。
     */
    public static class ScanResult {
        /** 原始位图。 */
        public final Bitmap original;
        /** 矫正后的位图，可能为 null。 */
        public final Bitmap rectified;
        /** 文档四角坐标。 */
        public final int[] points;
        /** 耗时（毫秒）。 */
        public final long cost;

        ScanResult(Bitmap original, Bitmap rectified, int[] points, long cost) {
            this.original = original;
            this.rectified = rectified;
            this.points = points;
            this.cost = cost;
        }

        public boolean hasRectified() {
            return rectified != null;
        }
    }
}
