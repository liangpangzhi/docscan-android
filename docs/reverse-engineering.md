# 逆向分析笔记

本文记录 OSee 文档扫描（`com.coloros.ocrscanner` v17.4.2）的原生引擎分析过程，
以及由此得出的架构决策依据。

> 技术研究记录。所有分析均在自有设备上对已安装的应用进行。

---

## 一、起点：原版在非 OPPO 设备上无法运行

将原 APK 安装到 AOSP 模拟器（API 36, x86_64）后，应用在冷启动阶段即崩溃：

```
java.lang.NoClassDefFoundError: com/oplus/content/OplusFeatureConfigManager
```

原版深度依赖 OPPO 的私有框架（ColorOS 的 `com.oplus.*` 包族），
在非 OPPO 设备上必然崩溃。这不是配置问题，而是架构上的硬绑定。

## 二、两条移植路线的评估

### 路线 A：给原 APK 打补丁

保留完整应用，逐一 Stub 掉缺失的厂商类。

- 优点：改动小，UI 与大部分逻辑保持原样
- 缺点：原 APK 57.8 MB；即使 Stub 成功，核心 OCR 仍依赖厂商 AI 服务

实测结果：UI 层可以跑通（能显示界面、能授权、能进扫描页），但**快门无响应**：

```
DetectTypeHelper runAction failed code=305 service no connected
```

`code=305` 表明 OCR 请求被路由到 OPPO 的 AI 服务，而该服务在非 OPPO 设备上不存在。
**这条路线无法产生可用的扫描功能。**

### 路线 B：绕过应用层，直连 native 引擎

放弃原应用层，只保留检测引擎，自行实现应用。

这条路线的可行性完全取决于一个问题：**native 引擎对厂商框架的耦合有多深？**

## 三、关键分析：native 层的 JNI 契约

这是整个项目的转折点。通过 ELF 解析与字符串扫描，弄清了 `libDocRectification.so`
的真实依赖边界。

### 3.1 动态依赖

```
libDocRectification.so -> libaiboost.so
```

只有**一个**依赖。这与原 APK 里那套庞大的扫描引擎依赖（`libscan_engine_detect.so`、
`libscan_engine_decode.so`、`libopencv_java4.so` 等）形成鲜明对比 ——
后者服务于 OCR 与图像处理，而**文档检测 + 透视矫正**只需要这两个库。

### 3.2 JNI 导出符号

```
Java_com_coloros_docrectification_DocRectifier_initModel
Java_com_coloros_docrectification_DocRectifier_docDetectAndRectifyJNI
Java_com_coloros_docrectification_DocRectifier_docDetectPointJNI
Java_com_coloros_docrectification_DocRectifier_docRectifyByPointJNI
Java_com_coloros_docrectification_DocRectifier_release
```

**全部符号都绑定在同一个类上。** 这意味着 Java 侧只需要一个类。

### 3.3 native 回访的 Java 类型

扫描 `.rodata` 段中所有类路径引用，native 侧回访的 Java 类只有：

```
com/coloros/docrectification/QuadBox
android/graphics/Bitmap
```

配合 JNI 签名串，确认 native 对 Java 层的全部要求是：

1. `QuadBox` 有构造器 `([I, Bitmap)V`
2. `QuadBox` 有 public 字段 `points`（`int[]`）与 `bitmap`（`Bitmap`）
3. 使用标准 `android.graphics.Bitmap` API

**没有任何 OPPO 私有类的回调。**

### 3.4 Java 层原实现的依赖闭包

反过来看，原 `DocRectifier` 引用了约 20 个混淆类（`a71`/`b71`/`c71`/`d71`/`e71`/
`h4`/`ju1`/`ti1`/`v61`…）。追查其真实身份后确认：

| 混淆类 | 实际职责 | 是否与检测算法相关 |
|---|---|---|
| `h4` | assets → filesDir 资源拷贝 | 否（可自行实现） |
| `a71`~`e71` | 模型分发、设备适配、厂商服务探测 | 否（可自行实现） |
| `w61`~`z61` | 日志、工具方法 | 否 |

**这些类服务的都是「模型如何到达设备」和「如何适配 OPPO 生态」，与检测算法本身无关。**

## 四、决策

> **结论**：原 `DocRectifier` 的 20 余个混淆依赖是在给一个极小的 native 契约
> 套上厚重的厂商外壳。既然 native 只需要 `QuadBox` + `Bitmap`，
> 就可以用纯 Java 重新实现这个外壳，彻底摆脱厂商依赖。

于是放弃路线 A，转向路线 B 的完整实现：

| 决策 | 内容 |
|---|---|
| 保留 | `libDocRectification.so` + `libaiboost.so` + tflite 模型 |
| 丢弃 | 整套 OCR 链路（依赖厂商 AI 服务，无法移植） |
| 丢弃 | 原应用层与全部 OPPO UI 框架耦合 |
| 重写 | `DocRectifier`（221 行，替代原混淆依赖树） |
| 重写 | 相机、图库、结果预览、保存分享 |

### 体积收益

| 项目 | 原通用版 | 重写后 | 变化 |
|---|---|---|---|
| APK 体积 | 57.8 MB | 16.9 MB | ↓71% |
| 外部依赖 | OPPO 框架 + AIConnector | 无 | — |
| 真实识别 | 失败（`code=305`） | 可用 | ✓ |

体积下降的原因是只需两个 `.so`，不再需要 `libscan_engine_*` 与
`libopencv_java4.so` 那一整套重型依赖。

## 五、验证

### 5.1 x86_64 上的 ARM 转译

模拟器是 x86_64，`.so` 是 arm64。Android 的 NativeBridge 转译层负责处理：

```
DocRectifier: loadLibrary(DocRectification) succeeded
DocRectifier: copied asset v10_vamm_sig_norm_0408_8143-SIM_float.tflite -> /data/.../files/
DocRectifier: initModel -> true
```

转译层能正确处理这类纯计算型 native 库（无系统调用密集特性）。

### 5.2 合成图

```
DETECT OK in 1032ms
points = [42, 42, 1163, 42, 1163, 1556, 42, 1556]
rectified = 1480 x 2000
```

四角坐标精确贴合合成文档边界，输出尺寸为文档的原始比例。

### 5.3 真实实拍图

用户的实拍照片（8192 × 6144，带明显透视倾斜）：

```
DETECT OK in 1098ms
points = [1456, 1635, 7488, 981, 7488, 5376, 1361, 5232]
rectified = 6098 x 4067
```

四角坐标贴合实际文档轮廓，矫正输出文字清晰、透视完全消除。

## 六、这种方法论的可复用性

`scripts/generate_stubs.py` 是本项目工具化的产物 —— 把「通用版移植」阶段手工
识别缺失类、逐个编写 Stub 的过程，抽象成自动扫描 + 批量生成：

```bash
python3 scripts/generate_stubs.py --project <反编译工程> --dry-run
```

它对任意依赖厂商私有框架的 Android 应用都适用，输出的清单可用于评估
「这个应用能否移植到通用设备」的可行性与工作量。

---

## 参考

- `docs/reports/通用版移植报告.md` —— 路线 A 的完整尝试记录
- `docs/reports/JNI引擎移植成功报告.md` —— 路线 B 的验证过程
- `docs/porting-log.md` —— 四阶段完整复盘
