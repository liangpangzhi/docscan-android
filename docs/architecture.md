# 架构说明

## 总体结构

DocScan 是一个**三层**结构，每层职责单一，层间通过窄接口耦合：

```
┌──────────────────────────────────────────────────────────────┐
│ 表现层                                                        │
│  MainActivity —— Camera2 取景 / 图库导入 / 结果预览 / 保存分享      │
└───────────────────────────┬──────────────────────────────────┘
                            │ ScanEngine.ScanResult
┌───────────────────────────▼──────────────────────────────────┐
│ 业务层                                                        │
│  ScanEngine —— 引擎就绪门控 / 检测调度 / 结果封装                 │
│  ImageStore —— 图片解码 / 采样 / EXIF 旋转                      │
└───────────────────────────┬──────────────────────────────────┘
                            │ DocRectifier（Java 绑定层）
┌───────────────────────────▼──────────────────────────────────┐
│ 绑定层                                                        │
│  com.coloros.docrectification.DocRectifier                    │
│  com.coloros.docrectification.QuadBox                         │
└───────────────────────────┬──────────────────────────────────┘
                            │ JNI（native 符号绑定）
┌───────────────────────────▼──────────────────────────────────┐
│ 原生层                                                        │
│  libDocRectification.so ──→ libaiboost.so                    │
│  模型：v10_vamm_sig_norm_0408_8143-SIM_float.tflite           │
└──────────────────────────────────────────────────────────────┘
```

## 模块职责

### `MainActivity`（615 行）

应用的全部界面逻辑。使用 **Camera2 API** 而非 CameraX —— CameraX 会引入
`androidx.camera` 依赖族，与「零第三方依赖」的目标冲突；Camera2 只需平台 API。

关键状态机：

| 状态 | `inCameraMode` | 取景可见 | 结果面板可见 |
|---|---|---|---|
| 取景中 | `true` | ✓ | ✗ |
| 处理中 | `true` | ✓ | ✗ |
| 结果页 | `false` | ✗ | ✓ |

**状态竞争的处理**：相机链路与图库链路都是异步的，可能同时回调。解决方式是引入
`AtomicInteger requestToken`：

```java
private final AtomicInteger requestToken = new AtomicInteger(0);

private void processBitmap(Bitmap bitmap, int token) {
    executor.execute(() -> {
        ScanEngine.ScanResult result = engine.detectAndRectify(bitmap);
        runOnUiThread(() -> {
            // 令牌校验：过期结果直接丢弃，不触碰 UI 状态
            if (token != requestToken.get()) {
                Log.i(TAG, "drop stale result, token=" + token);
                return;
            }
            applyResult(result, bitmap);
        });
    });
}
```

每个新请求（拍摄 / 图库导入 / 重新扫描）都会递增令牌，使在途的旧结果失效。

**幽灵帧问题**：`ImageReader` 一旦注册为捕获目标，就会在没有拍摄请求时也回传帧，
导致凭空出现「检测成功」但用户并未拍摄。处理方式：

- 进入结果页时调用 `closeCamera()` 释放相机
- 拍摄时才分配令牌并触发 `capture()`

### `ScanEngine`（105 行）

引擎封装层。职责：

1. 持有 `DocRectifier` 单例，暴露 `isReady()`
2. `detectAndRectify(Bitmap)` 返回 `ScanResult`（含是否矫正、矫正位图、耗时）
3. 统一处理「未检测到文档」的空结果语义

### `ImageStore`（192 行）

图片加载与预处理。

**关键实现细节**：`ContentResolver.openInputStream()` 返回的流**不支持
`mark`/`reset`**。因此不能用同一个流先读尺寸再读像素数据：

```java
// 错误写法：第二次 decodeStream 时流位置已在末尾，decodeStream 返回 null
InputStream in = context.getContentResolver().openInputStream(uri);
BitmapFactory.decodeStream(in, null, opts);   // 只读 bounds
in.reset();                                     // ← UnsupportedOperationException
BitmapFactory.decodeStream(in, null, opts);   // 返回 null
```

正确做法是**每遍单独开流**：

```java
BitmapFactory.Options opts = new BitmapFactory.Options();
opts.inJustDecodeBounds = true;
try (InputStream in = resolver.openInputStream(uri)) {
    BitmapFactory.decodeStream(in, null, opts);   // 只读尺寸，开销小
}
opts.inJustDecodeBounds = false;
opts.inSampleSize = calculateInSampleSize(opts.outWidth, opts.outHeight, maxSize);
try (InputStream in = resolver.openInputStream(uri)) {
    bitmap = BitmapFactory.decodeStream(in, null, opts);   // 重新开流读像素
}
```

`applyExifRotation()` 单独读取 EXIF 并按方向旋转位图 —— 手机竖拍的文档照片
若忽略 EXIF 会被旋转 90°，导致检测失败。

### `DocRectifier`（221 行）

原生引擎绑定层，是整个项目最关键的抽象。

**为什么包名必须是 `com.coloros.docrectification`**：native 侧通过
`Java_com_coloros_docrectification_DocRectifier_*` 形式的符号绑定 JNI 方法。
符号名在编译期固化，改包名直接导致 `UnsatisfiedLinkError`。

**模型初始化流程**：

```java
public synchronized void initModelSync(Context context) {
    if (init.get()) return;
    if (!libraryLoaded) return;              // native 库加载失败则不继续

    File filesDir = context.getFilesDir();
    File modelFile = new File(filesDir, MODEL_NAME);
    if (!modelFile.isFile()) {
        copyAsset(context, MODEL_NAME, modelFile);   // assets → filesDir
    }
    boolean ok = initModel(modelFile.getAbsolutePath(), filesDir.getAbsolutePath());
    init.set(ok);
}
```

模型必须先落到文件系统再交给 native —— native 需要真实文件路径，不能直接读 assets。

**静态初始化块**用 `Throwable` 而非 `Exception` 捕获 `System.loadLibrary`：

```java
static {
    try {
        System.loadLibrary(LIB_NAME);
        libraryLoaded = true;
    } catch (Throwable t) {          // UnsatisfiedLinkError 是 Error 不是 Exception
        Log.e(TAG, "loadLibrary failed: " + t);
    }
}
```

用 `Exception` 捕获会导致 `UnsatisfiedLinkError` 直接向上抛出，应用在类加载阶段崩溃。

### `QuadBox`（25 行）

原生返回的结果容器，字段与 native 侧的读写约定严格对应：

```java
public class QuadBox {
    public int[] points;      // 8 个 int：x0,y0,x1,y1,x2,y2,x3,y3
    public Bitmap bitmap;     // 矫正后的位图
    public QuadBox(int[] points, Bitmap bitmap) { ... }
}
```

native 侧通过 `NewObject` 用 `([I, Bitmap)V` 签名调用其构造器，并直接读写这两个
public 字段 —— 所以**字段名不能改**。

## 数据流

### 拍照路径

```
用户点快门
  → capturePhoto()：分配令牌、构造 STILL_CAPTURE 请求
  → ImageReader.onImageAvailable()：JPEG bytes → Bitmap
  → processBitmap(bitmap, token)
  → ScanEngine.detectAndRectify()
  → DocRectifier.docDetectAndRectify() → native
  → QuadBox{points, rectifiedBitmap}
  → runOnUiThread：校验令牌 → 显示结果面板 → 关闭相机
```

### 图库路径

```
用户点「从相册选择」
  → ACTION_OPEN_DOCUMENT
  → onActivityResult：分配令牌
  → executor：ImageStore.loadBitmap()（两次开流 + EXIF 旋转）
  → processBitmap(bitmap, token)   ← 与拍照路径共用同一入口
  → ……后续同上
```

两条路径**共用 `processBitmap`**，因此状态处理逻辑只有一份，
这也正是状态竞争缺陷的根源——修复方式是在这个共用入口加令牌校验。

## 线程模型

| 线程 | 职责 |
|---|---|
| 主线程（UI） | 所有 View 操作、相机回调 |
| `cameraHandler`（HandlerThread） | Camera2 设备与会话回调 |
| `executor`（单线程池） | 图片解码、native 检测 |

native 检测耗时可达 2 秒，**必须**在后台线程执行，否则触发 ANR。

## 构建产物构成

| 组成 | 大小 | 说明 |
|---|---|---|
| `classes.dex` | ~40 KB | 应用逻辑 + 绑定层 |
| `libDocRectification.so` | 6.1 MB | 检测与矫正引擎 |
| `libaiboost.so` | 9.0 MB | 推理加速运行时 |
| `libc++_shared.so` | 1.3 MB | LLVM C++ 运行库 |
| tflite 模型 | 1.4 MB | 文档检测模型 |
| 资源 + 图标 | ~200 KB | 布局、主题、图标 |
| **合计** | **~17 MB** | |

全部 `.so` 以 `ZIP_STORED` 方式存储，保证解压时的对齐正确性。
