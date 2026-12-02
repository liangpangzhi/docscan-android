package com.coloros.docrectification;

import android.graphics.Bitmap;

/**
 * native 引擎检测结果。
 *
 * 字段名与类型必须与 libDocRectification.so 中的 JNI 回调契约严格一致：
 * native 侧通过反射查找 "points"([I) 与 "bitmap"(Landroid/graphics/Bitmap;) 两个实例字段，
 * 并使用 (&lt;init&gt;([ILandroid/graphics/Bitmap;)V) 构造器创建实例。
 * 任何签名偏差都会导致 JNI 层 FindClass/GetFieldID 失败。
 */
public class QuadBox {

    /** 文档四角坐标，顺序为 左上、右上、右下、左下，共 8 个 int（x0,y0,x1,y1,x2,y2,x3,y3）。 */
    public int[] points;

    /** 透视矫正后的文档位图。 */
    public Bitmap bitmap;

    public QuadBox(int[] points, Bitmap bitmap) {
        this.points = points;
        this.bitmap = bitmap;
    }
}
