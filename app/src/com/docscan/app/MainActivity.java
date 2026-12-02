package com.docscan.app;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.TotalCaptureResult;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import android.app.Activity;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 主界面：相机取景 → 拍摄 → 自动检测矫正 → 预览 → 保存 / 分享。
 */
public class MainActivity extends Activity {

    private static final String TAG = "DocScan";

    private static final int REQ_CAMERA = 1001;
    private static final int REQ_PICK_IMAGE = 1002;
    private static final int REQ_SAVE_IMAGE = 1003;

    /** 拍照与导入共用的一张大图，控制内存占用。 */
    private static final int MAX_IMAGE_SIZE = 4096;

    private ScanEngine engine;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    // Camera2
    private TextureView previewView;
    private ImageReader imageReader;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private int cameraId = -1;
    private Size jpegSize;

    // UI
    private TextView statusText;
    private ProgressBar progress;
    private LinearLayout resultPanel;
    private ImageView resultView;
    private Button saveButton;
    private Button shareButton;
    private Button retakeButton;

    private Bitmap currentRectified;
    private Uri savedUri;

    /**
     * 请求令牌：每次发起新的图像处理任务自增。
     * 异步回调回主线程后需校验令牌，过期结果一律丢弃，
     * 避免「图库读取失败」与「拍照检测成功」两条链路互相覆盖状态。
     */
    private final java.util.concurrent.atomic.AtomicInteger requestToken =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /** 标记当前是否处于取景界面（结果页覆盖时为 false）。 */
    private boolean inCameraMode = true;

    /** 当前拍摄请求的令牌，由 capturePhoto() 分配。 */
    private volatile int captureToken = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        engine = new ScanEngine(this);

        previewView = findViewById(R.id.preview);
        statusText = findViewById(R.id.status);
        progress = findViewById(R.id.progress);
        resultPanel = findViewById(R.id.result_panel);
        resultView = findViewById(R.id.result_image);
        saveButton = findViewById(R.id.btn_save);
        shareButton = findViewById(R.id.btn_share);
        retakeButton = findViewById(R.id.btn_retake);

        findViewById(R.id.btn_capture).setOnClickListener(v -> capturePhoto());
        findViewById(R.id.btn_gallery).setOnClickListener(v -> pickFromGallery());
        retakeButton.setOnClickListener(v -> resetToCamera());
        saveButton.setOnClickListener(v -> saveResult());
        shareButton.setOnClickListener(v -> shareResult());

        resultPanel.setVisibility(View.GONE);
        progress.setVisibility(View.GONE);

        if (!engine.isLibraryLoaded()) {
            statusText.setText(R.string.status_native_failed);
            return;
        }
        initModelAsync();
    }

    // ------------------------------------------------------------ model init

    private void initModelAsync() {
        statusText.setText(R.string.status_loading_model);
        progress.setVisibility(View.VISIBLE);
        executor.execute(() -> {
            engine.initModel();
            runOnUiThread(() -> {
                progress.setVisibility(View.GONE);
                if (engine.isReady()) {
                    statusText.setText(R.string.status_ready);
                    requestCameraThenStart();
                } else {
                    statusText.setText(R.string.status_model_failed);
                }
            });
        });
    }

    // --------------------------------------------------------------- camera

    private void requestCameraThenStart() {
        if (checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            return;
        }
        startCamera();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA) {
            if (grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startCamera();
            } else {
                statusText.setText(R.string.status_camera_denied);
                Toast.makeText(this, R.string.status_camera_denied, Toast.LENGTH_LONG).show();
            }
        }
    }

    private void startCamera() {
        if (previewView.isAvailable()) {
            openCamera();
        } else {
            previewView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                @Override
                public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) {
                    openCamera();
                }

                @Override
                public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) {
                }

                @Override
                public boolean onSurfaceTextureDestroyed(SurfaceTexture s) {
                    return true;
                }

                @Override
                public void onSurfaceTextureUpdated(SurfaceTexture s) {
                }
            });
        }
    }

    private void openCamera() {
        CameraManager manager = (CameraManager) getSystemService(CAMERA_SERVICE);
        if (manager == null) {
            statusText.setText(R.string.status_camera_error);
            return;
        }
        try {
            String[] ids = manager.getCameraIdList();
            if (ids.length == 0) {
                statusText.setText(R.string.status_no_camera);
                return;
            }
            // 优先选择后置摄像头
            cameraId = -1;
            for (String id : ids) {
                Integer facing = manager.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    cameraId = Integer.parseInt(id);
                    break;
                }
            }
            if (cameraId < 0) {
                cameraId = Integer.parseInt(ids[0]);
            }

            CameraCharacteristics chars = manager.getCameraCharacteristics(String.valueOf(cameraId));
            Size[] sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    .getOutputSizes(ImageFormat.JPEG);
            if (sizes == null || sizes.length == 0) {
                statusText.setText(R.string.status_camera_error);
                return;
            }
            jpegSize = Collections.max(Arrays.asList(sizes), new Comparator<Size>() {
                @Override
                public int compare(Size a, Size b) {
                    return Long.compare((long) a.getWidth() * a.getHeight(),
                            (long) b.getWidth() * b.getHeight());
                }
            });
            imageReader = ImageReader.newInstance(jpegSize.getWidth(), jpegSize.getHeight(),
                    ImageFormat.JPEG, 2);
            imageReader.setOnImageAvailableListener(reader -> onImageAvailable(reader),
                    cameraHandler);

            if (cameraThread == null) {
                cameraThread = new HandlerThread("CameraThread");
                cameraThread.start();
                cameraHandler = new Handler(cameraThread.getLooper());
            }

            manager.openCamera(String.valueOf(cameraId), new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    cameraDevice = camera;
                    createPreviewSession();
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    cameraDevice = null;
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    Log.e(TAG, "camera error: " + error);
                    cameraDevice = null;
                    runOnUiThread(() -> statusText.setText(R.string.status_camera_error));
                }
            }, cameraHandler);
        } catch (CameraAccessException e) {
            Log.e(TAG, "openCamera failed", e);
            statusText.setText(R.string.status_camera_error);
        } catch (IllegalArgumentException e) {
            Log.e(TAG, "openCamera failed", e);
            statusText.setText(R.string.status_camera_error);
        }
    }

    private void createPreviewSession() {
        try {
            SurfaceTexture texture = previewView.getSurfaceTexture();
            if (texture == null) {
                return;
            }
            texture.setDefaultBufferSize(previewView.getWidth(), previewView.getHeight());
            Surface previewSurface = new Surface(texture);
            Surface captureSurface = imageReader.getSurface();

            cameraDevice.createCaptureSession(
                    Arrays.asList(previewSurface, captureSurface),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession session) {
                            if (cameraDevice == null) {
                                return;
                            }
                            captureSession = session;
                            try {
                                CaptureRequest.Builder builder =
                                        cameraDevice.createCaptureRequest(
                                                CameraDevice.TEMPLATE_PREVIEW);
                                builder.addTarget(previewSurface);
                                builder.set(CaptureRequest.CONTROL_AF_MODE,
                                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                session.setRepeatingRequest(builder.build(), null, cameraHandler);
                            } catch (CameraAccessException e) {
                                Log.e(TAG, "preview request failed", e);
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession session) {
                            Log.e(TAG, "configure failed");
                        }
                    }, cameraHandler);
        } catch (CameraAccessException e) {
            Log.e(TAG, "createPreviewSession failed", e);
        }
    }

    private void capturePhoto() {
        if (cameraDevice == null || captureSession == null || imageReader == null) {
            Toast.makeText(this, R.string.status_camera_error, Toast.LENGTH_SHORT).show();
            return;
        }
        // 分配本次拍摄令牌，并作废此前的所有在途请求
        final int token = requestToken.incrementAndGet();
        captureToken = token;
        try {
            CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(
                    CameraDevice.TEMPLATE_STILL_CAPTURE);
            builder.addTarget(imageReader.getSurface());
            builder.set(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            builder.set(CaptureRequest.JPEG_ORIENTATION, getJpegOrientation());
            captureSession.stopRepeating();
            captureSession.capture(builder.build(), new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(CameraCaptureSession session,
                                               CaptureRequest request,
                                               TotalCaptureResult result) {
                    // 图像由 ImageReader 回调处理
                }

                @Override
                public void onCaptureFailed(CameraCaptureSession session,
                                            CaptureRequest request,
                                            android.hardware.camera2.CaptureFailure failure) {
                    Log.e(TAG, "capture failed: " + failure.getReason());
                    runOnUiThread(() -> Toast.makeText(MainActivity.this,
                            R.string.status_capture_failed, Toast.LENGTH_SHORT).show());
                }
            }, cameraHandler);
            // 拍摄结束后恢复预览，使相机可连续多次拍摄
            restartPreview();
        } catch (CameraAccessException e) {
            Log.e(TAG, "capture failed", e);
            Toast.makeText(this, R.string.status_capture_failed, Toast.LENGTH_SHORT).show();
        }
    }

    /** 恢复取景预览的重复请求。 */
    private void restartPreview() {
        if (cameraDevice == null || captureSession == null || previewView == null) {
            return;
        }
        try {
            SurfaceTexture texture = previewView.getSurfaceTexture();
            if (texture == null) {
                return;
            }
            Surface previewSurface = new Surface(texture);
            CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(
                    CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(previewSurface);
            builder.set(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            captureSession.setRepeatingRequest(builder.build(), null, cameraHandler);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.w(TAG, "restart preview failed: " + e);
        }
    }

    /** 传感器方向对应的 JPEG 旋转角度。 */
    private int getJpegOrientation() {
        try {
            CameraManager manager = (CameraManager) getSystemService(CAMERA_SERVICE);
            Integer facing = manager.getCameraCharacteristics(String.valueOf(cameraId))
                    .get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) {
                return 270;
            }
        } catch (Exception e) {
            Log.w(TAG, "orientation query failed: " + e);
        }
        return 90;
    }

    private void onImageAvailable(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireNextImage();
            if (image == null) {
                return;
            }
            ByteBuffer buffer = image.getPlanes()[0].getBuffer();
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            final Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (bitmap == null) {
                runOnUiThread(() -> Toast.makeText(this, R.string.status_capture_failed,
                        Toast.LENGTH_SHORT).show());
                return;
            }
            // 取出本次捕获对应的令牌
            final int token = captureToken;
            runOnUiThread(() -> processBitmap(bitmap, token, "camera"));
        } catch (Exception e) {
            Log.e(TAG, "onImageAvailable failed", e);
        } finally {
            if (image != null) {
                image.close();
            }
        }
    }

    // ------------------------------------------------------------- gallery

    private void pickFromGallery() {
        // 作废在途请求，避免相机回传的旧帧与本次导入竞争
        requestToken.incrementAndGet();
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        try {
            startActivityForResult(intent, REQ_PICK_IMAGE);
        } catch (Exception e) {
            // 部分设备无 documentsui，回退到 ACTION_GET_CONTENT
            Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
            fallback.setType("image/*");
            startActivityForResult(fallback, REQ_PICK_IMAGE);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_IMAGE && resultCode == RESULT_OK && data != null
                && data.getData() != null) {
            final Uri uri = data.getData();
            final int token = requestToken.incrementAndGet();
            progress.setVisibility(View.VISIBLE);
            statusText.setText(R.string.status_loading_image);
            executor.execute(() -> {
                try {
                    Bitmap bitmap = ImageStore.loadBitmap(this, uri, MAX_IMAGE_SIZE);
                    processBitmap(bitmap, token, "gallery");
                } catch (Exception e) {
                    Log.e(TAG, "load image failed", e);
                    runOnUiThread(() -> {
                        if (token != requestToken.get()) {
                            return; // 已有更新的请求，丢弃本结果
                        }
                        progress.setVisibility(View.GONE);
                        statusText.setText(R.string.status_load_failed);
                    });
                }
            });
        }
    }

    // -------------------------------------------------------------- process

    /**
     * 执行检测与矫正。
     *
     * @param token 请求令牌，用于丢弃过期结果
     * @param source 来源标记（camera / gallery），仅用于日志
     */
    private void processBitmap(Bitmap bitmap, int token, String source) {
        progress.setVisibility(View.VISIBLE);
        statusText.setText(R.string.status_detecting);
        executor.execute(() -> {
            final ScanEngine.ScanResult result = engine.detectAndRectify(bitmap);
            runOnUiThread(() -> {
                if (token != requestToken.get()) {
                    // 已有更新的请求，本结果作废
                    return;
                }
                progress.setVisibility(View.GONE);
                if (result == null) {
                    statusText.setText(R.string.status_not_found);
                    Toast.makeText(this, R.string.status_not_found, Toast.LENGTH_LONG).show();
                    return;
                }
                currentRectified = result.hasRectified() ? result.rectified : bitmap;
                resultView.setImageBitmap(currentRectified);
                resultPanel.setVisibility(View.VISIBLE);
                previewView.setVisibility(View.GONE);
                inCameraMode = false;
                // 进入结果页后关闭相机，避免预览帧继续回流造成状态竞争
                closeCamera();
                statusText.setText(getString(R.string.status_done, result.cost));
                saveButton.setEnabled(true);
                shareButton.setEnabled(false);
                Log.i(TAG, "scan done, source=" + source + ", cost=" + result.cost + "ms");
            });
        });
    }

    private void resetToCamera() {
        // 作废在途请求，并释放相机，结果页期间不再回传预览帧
        requestToken.incrementAndGet();
        closeCamera();
        resultPanel.setVisibility(View.GONE);
        previewView.setVisibility(View.VISIBLE);
        inCameraMode = true;
        currentRectified = null;
        savedUri = null;
        saveButton.setEnabled(true);
        shareButton.setEnabled(false);
        statusText.setText(R.string.status_ready);
        startCamera();
    }

    // ----------------------------------------------------------- save/share

    private void saveResult() {
        if (currentRectified == null) {
            return;
        }
        progress.setVisibility(View.VISIBLE);
        executor.execute(() -> {
            try {
                String name = "Scan_" + System.currentTimeMillis() + ".jpg";
                final Uri uri = ImageStore.saveToGallery(this, currentRectified, name);
                runOnUiThread(() -> {
                    progress.setVisibility(View.GONE);
                    savedUri = uri;
                    shareButton.setEnabled(true);
                    Toast.makeText(this, R.string.toast_saved, Toast.LENGTH_SHORT).show();
                });
            } catch (Exception e) {
                Log.e(TAG, "save failed", e);
                runOnUiThread(() -> {
                    progress.setVisibility(View.GONE);
                    Toast.makeText(this, R.string.toast_save_failed, Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void shareResult() {
        if (savedUri == null) {
            return;
        }
        try {
            ImageStore.share(this, savedUri, getString(R.string.app_name));
        } catch (Exception e) {
            Log.e(TAG, "share failed", e);
            Toast.makeText(this, R.string.toast_share_failed, Toast.LENGTH_LONG).show();
        }
    }

    // -------------------------------------------------------------- lifecycle

    @Override
    protected void onPause() {
        super.onPause();
        closeCamera();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (engine.isReady() && inCameraMode
                && resultPanel.getVisibility() != View.VISIBLE
                && previewView.getVisibility() == View.VISIBLE) {
            startCamera();
        }
    }

    private void closeCamera() {
        if (captureSession != null) {
            captureSession.close();
            captureSession = null;
        }
        if (cameraDevice != null) {
            cameraDevice.close();
            cameraDevice = null;
        }
        if (imageReader != null) {
            imageReader.close();
            imageReader = null;
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        closeCamera();
        if (cameraThread != null) {
            cameraThread.quitSafely();
            cameraThread = null;
        }
        executor.shutdownNow();
    }

    /** 简化 Arrays.asList 导入。 */
    private static final class Arrays {
        static <T> java.util.List<T> asList(T... items) {
            return java.util.Arrays.asList(items);
        }
    }
}
