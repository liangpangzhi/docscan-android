package com.coloros.docrectification;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 文档检测 / 透视矫正原生引擎的精简绑定层。
 *
 * <p>本类是 OSee 原 {@code com.coloros.docrectification.DocRectifier} 的自持重写版本。
 * 原类依赖约 20 个混淆类（a71/b71/c71/h4/...）并间接耦合 OPPO 框架，
 * 无法在非 OPPO 机型上运行；本版本仅保留 native 实际需要的最小契约：
 *
 * <ul>
 *   <li>{@code initModel(String, String)} —— 传入模型文件绝对路径与工作目录</li>
 *   <li>{@code docDetectAndRectifyJNI(Bitmap, int)} —— 检测文档四角并输出矫正结果</li>
 *   <li>{@code docDetectPointJNI(Bitmap, int)} —— 仅检测四角坐标</li>
 *   <li>{@code docRectifyByPointJNI(Bitmap, int[])} —— 按指定四角做透视矫正</li>
 * </ul>
 *
 * <p>native 侧通过 JNI 符号 {@code Java_com_coloros_docrectification_DocRectifier_*}
 * 绑定，因此<b>类名与包名必须保持 com.coloros.docrectification.DocRectifier 不变</b>，
 * 否则 {@code UnsatisfiedLinkError}。
 *
 * <p>模型文件从 assets 复制到 {@code getFilesDir()} 后再交给 native，
 * 与原实现（{@code h4.a(Context)}）保持一致。
 */
public class DocRectifier {

    private static final String TAG = "DocRectifier";

    /** native 库名，对应 lib/arm64-v8a/libDocRectification.so。 */
    private static final String LIB_NAME = "DocRectification";

    /** assets 中的模型文件名，需与原版一致。 */
    private static final String MODEL_NAME = "v10_vamm_sig_norm_0408_8143-SIM_float.tflite";

    private static final DocRectifier INSTANCE = new DocRectifier();

    /** 模型是否已就绪。 */
    private final AtomicBoolean init = new AtomicBoolean(false);

    /** native 库加载是否成功。 */
    private static boolean libraryLoaded = false;

    static {
        try {
            System.loadLibrary(LIB_NAME);
            libraryLoaded = true;
        } catch (Throwable t) {
            Log.e(TAG, "loadLibrary(" + LIB_NAME + ") failed: " + t);
        }
    }

    public static DocRectifier getInstance() {
        return INSTANCE;
    }

    private DocRectifier() {
    }

    public boolean isLibraryLoaded() {
        return libraryLoaded;
    }

    public boolean isModelReady() {
        return init.get();
    }

    // ---------------------------------------------------------------- native

    /**
     * 初始化 native 模型。
     *
     * @param modelPath 模型文件绝对路径
     * @param workDir   工作目录
     * @return 是否成功
     */
    private native boolean initModel(String modelPath, String workDir);

    /**
     * 检测文档四角并返回矫正后的位图。
     *
     * @param bitmap 输入位图（ARGB_8888）
     * @param type   检测类型，原版调用传 0
     */
    private native QuadBox docDetectAndRectifyJNI(Bitmap bitmap, int type);

    /**
     * 仅检测文档四角坐标。
     */
    private native int[] docDetectPointJNI(Bitmap bitmap, int type);

    /**
     * 按给定四角坐标对图像做透视矫正。
     */
    private native Bitmap docRectifyByPointJNI(Bitmap bitmap, int[] points);

    /**
     * 释放 native 模型。
     */
    private native boolean release();

    // ------------------------------------------------------------- public API

    /**
     * 同步初始化模型。会阻塞调用线程，耗时通常在数百毫秒量级，应在后台线程调用。
     *
     * <p>流程：复制 assets 中的 tflite 到 filesDir（若不存在），随后调用 native initModel。
     */
    public synchronized void initModelSync(Context context) {
        if (init.get()) {
            return;
        }
        if (!libraryLoaded) {
            Log.e(TAG, "native library not loaded, cannot init model");
            return;
        }
        try {
            File filesDir = context.getFilesDir();
            File modelFile = new File(filesDir, MODEL_NAME);
            if (!modelFile.isFile()) {
                copyAsset(context, MODEL_NAME, modelFile);
            }
            boolean ok = initModel(modelFile.getAbsolutePath(), filesDir.getAbsolutePath());
            init.set(ok);
            Log.i(TAG, "initModel -> " + ok);
        } catch (Throwable t) {
            Log.e(TAG, "initModelSync failed: " + t);
            init.set(false);
        }
    }

    /**
     * 检测文档并输出矫正结果。
     *
     * @param bitmap 输入位图
     * @return 检测结果；未检测到文档时返回 null
     */
    public QuadBox docDetectAndRectify(Bitmap bitmap, int type) {
        if (!init.get()) {
            Log.e(TAG, "docDetectAndRectify, model not initialized");
            return null;
        }
        if (bitmap == null || bitmap.isRecycled()) {
            Log.e(TAG, "docDetectAndRectify, bitmap is null or recycled");
            return null;
        }
        return docDetectAndRectifyJNI(bitmap, type);
    }

    /**
     * 仅检测文档四角坐标。
     *
     * @return 8 个 int（x0,y0,x1,y1,x2,y2,x3,y3）；未检测到返回 null
     */
    public int[] docDetectPoint(Bitmap bitmap, int type) {
        if (!init.get()) {
            return null;
        }
        if (bitmap == null || bitmap.isRecycled()) {
            return null;
        }
        return docDetectPointJNI(bitmap, type);
    }

    /**
     * 按指定四角坐标对图像做透视矫正。
     */
    public Bitmap docRectifyByPoint(Bitmap bitmap, int[] points) {
        if (!init.get() || bitmap == null || bitmap.isRecycled() || points == null) {
            return null;
        }
        return docRectifyByPointJNI(bitmap, points);
    }

    /**
     * 释放模型资源。
     */
    public synchronized void releaseModel() {
        if (!init.getAndSet(false)) {
            return;
        }
        try {
            release();
        } catch (Throwable t) {
            Log.e(TAG, "release failed: " + t);
        }
    }

    // --------------------------------------------------------------- internal

    /** 把 assets 中的模型文件复制到目标位置。 */
    private static void copyAsset(Context context, String assetName, File target)
            throws IOException {
        InputStream in = context.getAssets().open(assetName);
        try {
            OutputStream out = new FileOutputStream(target);
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                out.flush();
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
        Log.i(TAG, "copied asset " + assetName + " -> " + target.getAbsolutePath());
    }
}
