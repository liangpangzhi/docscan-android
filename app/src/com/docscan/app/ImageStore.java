package com.docscan.app;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 图片读写与保存工具。
 */
public class ImageStore {

    private ImageStore() {
    }

    /**
     * 从 Uri 读取图片，自动处理 EXIF 旋转。
     */
    public static Bitmap loadBitmap(Context context, Uri uri, int maxSize) throws IOException {
        // 第一遍：只读尺寸。注意 ContentResolver 返回的流通常不支持 mark/reset，
        // 因此必须为每一遍单独打开新的流。
        int[] bounds = new int[2];
        InputStream boundsStream = context.getContentResolver().openInputStream(uri);
        if (boundsStream == null) {
            throw new IOException("cannot open input stream: " + uri);
        }
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(boundsStream, null, opts);
            bounds[0] = opts.outWidth;
            bounds[1] = opts.outHeight;
        } finally {
            closeQuietly(boundsStream);
        }

        // 第二遍：按采样率解码
        Bitmap bitmap;
        InputStream dataStream = context.getContentResolver().openInputStream(uri);
        if (dataStream == null) {
            throw new IOException("cannot open input stream: " + uri);
        }
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = false;
            opts.inSampleSize = calculateInSampleSize(bounds[0], bounds[1], maxSize);
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            bitmap = BitmapFactory.decodeStream(dataStream, null, opts);
        } finally {
            closeQuietly(dataStream);
        }
        if (bitmap == null) {
            throw new IOException("decode failed: " + uri);
        }
        return applyExifRotation(context, uri, bitmap);
    }

    /** 按 EXIF Orientation 修正图片方向。 */
    public static Bitmap applyExifRotation(Context context, Uri uri, Bitmap bitmap) {
        try {
            InputStream in = context.getContentResolver().openInputStream(uri);
            if (in == null) {
                return bitmap;
            }
            int orientation;
            try {
                ExifInterface exif = new ExifInterface(in);
                orientation = exif.getAttributeInt(
                        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            } finally {
                closeQuietly(in);
            }
            switch (orientation) {
                case ExifInterface.ORIENTATION_ROTATE_90:
                    return rotate(bitmap, 90);
                case ExifInterface.ORIENTATION_ROTATE_180:
                    return rotate(bitmap, 180);
                case ExifInterface.ORIENTATION_ROTATE_270:
                    return rotate(bitmap, 270);
                default:
                    return bitmap;
            }
        } catch (Throwable t) {
            return bitmap;
        }
    }

    private static Bitmap rotate(Bitmap src, int degrees) {
        android.graphics.Matrix m = new android.graphics.Matrix();
        m.postRotate(degrees);
        try {
            return Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
        } catch (Throwable t) {
            return src;
        }
    }

    private static int calculateInSampleSize(int width, int height, int maxSize) {
        if (maxSize <= 0) {
            return 1;
        }
        int sample = 1;
        while (width / sample > maxSize || height / sample > maxSize) {
            sample *= 2;
        }
        return sample;
    }

    /**
     * 把图片保存到系统相册，返回可分享的 Uri。
     */
    public static Uri saveToGallery(Context context, Bitmap bitmap, String displayName)
            throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, displayName);
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            values.put(MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/DocumentScan");
            Uri uri = context.getContentResolver().insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                throw new IOException("insert failed");
            }
            OutputStream out = context.getContentResolver().openOutputStream(uri);
            if (out == null) {
                throw new IOException("openOutputStream failed");
            }
            try {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out);
            } finally {
                closeQuietly(out);
            }
            return uri;
        }

        // Android 9 及以下：写入公共目录并触发媒体扫描
        File dir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_PICTURES);
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("mkdirs failed: " + dir);
        }
        File outFile = new File(dir, displayName);
        FileOutputStream fos = new FileOutputStream(outFile);
        try {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 95, fos);
        } finally {
            closeQuietly(fos);
        }
        Intent scan = new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE);
        scan.setData(Uri.fromFile(outFile));
        context.sendBroadcast(scan);
        return Uri.fromFile(outFile);
    }

    /**
     * 分享图片。
     */
    public static void share(Context context, Uri uri, String title) {
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("image/jpeg");
        intent.putExtra(Intent.EXTRA_STREAM, uri);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Intent chooser = Intent.createChooser(intent, title);
        if (!(context instanceof android.app.Activity)) {
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        context.startActivity(chooser);
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
    }
}
