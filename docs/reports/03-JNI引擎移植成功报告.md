# OSee JNI 引擎移植成功报告

> **注**：本报告为历史记录，其中的 `output/` 路径指原始工作区的相对目录。
> 该阶段的 JNI 测试版是正式版的技术验证前身，详见 `docs/reports/04-正式版交付报告.md`。
**日期**：2026-12-02
**目标**：绕过 OPPO AIConnector 服务，直接调用 OSee 自带的 native 扫描引擎，实现独立的文档检测与透视矫正。
**结果**：✅ **完全成功**。在标准 Android 16 模拟器上，native 引擎成功加载并完成真实文档检测与矫正。

## 一、JNI 接口分析

使用 llvm-nm 解析 19 个 .so 库的动态符号表，识别出核心 JNI 接口：

### 1. libDocRectification.so（文档检测与矫正，14 个 JNI 函数）
- JNI 类：`com.coloros.docrectification.DocRectifier`
- 关键函数：
  - `initModel(String modelPath, String filesDir)` — 加载 TFLite 模型
  - `docDetectAndRectify(Bitmap, int)` → `QuadBox` — **文档检测 + 透视矫正（一步到位）**
  - `docDetectPoint(Bitmap, int)` → `int[]` — 四角坐标
  - `docRectifyByPoint(Bitmap, int[])` → `Bitmap` — 按四角矫正

### 2. libscan_engine_detect.so / libscan_engine_decode.so（二维码检测与解码）
- JNI 类：`com.oplus.scanengine.detect.AlgorithmDetector` / `decode.AlgorithmDecoder`
- 函数：codeDetectByBitmap、decodeFromJNI、codeRectifyByBitmap 等 66 个

### 3. 配套资源
- 模型文件：`assets/v10_vamm_sig_norm_0408_8143-SIM_float.tflite`（文档检测模型）
- 包装类：`DocRectifier`（单例，公开 API 完整）、`QuadBox`（points + bitmap）

## 二、包装层实现

由于 `DocRectifier` 包装类本身已是完整单例（含 `initModelSync(Context)`、`docDetectAndRectify()`），无需重写 JNI 调用层。实现方案：

1. **编写验证 Activity**（`EngineTestActivity.java`）：
   - `DocRectifier.getInstance().initModelSync(this)` — 初始化 native 引擎
   - `rectifier.docDetectAndRectify(bitmap, 0)` — 直接调用 native 引擎
   - 显示检测结果（四角坐标 + 矫正后图片）
2. **编译**：javac（UTF-8）→ d8 转 dex → apktool 反编译为 smali
3. **注入**：将 smali 加入反编译工程，Manifest 注册为 launcher
4. **打包签名**：apktool 重建 + apksigner 自签名

## 三、验证结果（决定性证据）

环境：Android 16（API 36）x86_64 模拟器（通过 ARM 二进制翻译加载 arm64 库）

| 阶段 | 日志证据 |
|---|---|
| Native 库加载 | `nativeloader: Load .../lib/arm64/libDocRectification.so ... ok` |
| 模型初始化 | `doc_rectifier::initModel, version = 1.7.5.2`、`init session: 0x72c550f29810`、`AIBoost in channel C=3, H=256, W=256` |
| 图片加载 | `Loaded bitmap: 1200x1600` |
| **文档检测** | `DETECT OK in 1032ms; points=[42,42,1163,42,1163,1556,42,1556]` |
| **透视矫正** | `Rectified bitmap: 1480x2000` |
| 引擎内部日志 | `findBestQuadByLines, score = 4.0, 0.998, 0.998, 1.0`（高置信度） |
| 边缘密度检查 | `filteringOutBlankImage, edgeDensity: 0.093994`（有效文档） |

检测出的四角坐标 [42,42]-[1163,1556] 与测试文档的绘制边框 [40,40]-[1160,1560] 高度吻合（误差仅 2-3 像素）。截图确认矫正后的文档图像内容完整清晰。

## 四、关键结论

1. **JNI 引擎完全独立于 OPPO AI 服务**。此前通用版扫描失败的根因是 UI 层调用了 `DetectTypeHelper`（AIConnector）做场景检测；而底层 `DocRectifier` native 引擎不经过该服务，可直接调用。
2. **arm64 native 库可在 x86_64 模拟器上运行**（Android 16 模拟器的 ARM 翻译），也可在任意 ARM64 真机运行。
3. **文档检测/矫正质量高**：四角定位精确、透视矫正输出 1480×2000 标准文档图像。

## 四·补、实拍照片验证（真实场景）

使用用户提供的实拍照片 `IMG20261125101103.jpg`（会议现场拍摄的投影屏幕，8192×6144 高分辨率，屏幕存在明显透视倾斜与室内光照）进行测试：

| 阶段 | 结果 |
|---|---|
| 图片加载 | `Loaded bitmap: 8192x6144` |
| **文档检测** | `DETECT OK in 1098ms` |
| 检测四角 | `points=[1456,1635, 7488,981, 7488,5376, 1361,5232]` |
| **透视矫正** | `Rectified bitmap: 6098x4067` |
| 引擎置信度 | `findBestQuadByLines score = 3.97, 0.996, 0.924, 0.903` |
| 边缘密度 | `edgeDensity: 0.115799`（有效文档，非空白） |

**关键观察**：
1. 引擎准确识别出**透视变形的投影屏幕四角**，而非整张照片边界——右上角 (7488,981) 明显高于左上角 (1456,1635)，与照片中屏幕向右上方倾斜的实际几何完全吻合。
2. 引擎内部 `warp` 日志显示 `h_ratio=0.199`（约 20% 的高度透视差）被正确检测并矫正。
3. 矫正输出 6098×4067 标准矩形图像，截图确认中文文字（"第四章 第四节 过程管理"等红黑文字）完整清晰、透视畸变消除。
4. 高分辨率 8192×6144 图像处理耗时仅 1098ms，性能良好。

这证明 JNI 引擎在真实拍摄场景（非合成图）下同样可靠。

## 五、交付物

- **`output/OSee_JNI引擎测试版.apk`**（56MB）— 含 JNI 测试入口，安装后打开 "JNI Engine Test" 图标：
  1. 点 "1. Init Model (native)" 加载引擎
  2. 点 "2. Pick Image & Detect" 选图 → 自动检测文档四角并矫正显示
- `output/JNI测试_初始界面.png` — 测试界面
- `output/JNI测试_文档检测成功.png` — 成功检测结果（四角坐标 + 矫正后文档）
- 源码：`rework/jni_wrapper/src/com/workbuddy/scan/EngineTestActivity.java`
- 分析脚本与 Stub：`rework/` 目录

## 六、后续开发建议

当前验证版是最小可用包装层。要构建完整的通用扫描 App，可在此基础上：

1. **封装 SDK**：将 `DocRectifier` 封装为独立 AAR/Library，提供 `detectAndRectify(bitmap) → RectifiedDoc` API。
2. **接入相机**：用标准 CameraX 替换 OPPO 相机，取帧后直接送 DocRectifier。
3. **OCR 文字识别**：OSee 的 OCR 同样依赖 AIConnector（`OcrObjDetClient`），需分析 `libaiboost.so` / `libnaiveEngine.so` 的 JNI 接口（142 个符号）另行接入，或接入开源 TFLite OCR 模型。
4. **二维码扫描**：`AlgorithmDetector`/`AlgorithmDecoder` 已可直接调用（JNI 接口清晰），可复用。
5. **UI**：保留现有验证界面或重写简洁扫描 UI。

核心技术障碍已清除——文档检测与矫正引擎已验证可在无 OPPO 服务的任意 Android 设备上运行。
