# 移植复盘

四个阶段的完整过程，每阶段的技术判断与踩坑记录。

---

## 阶段一：环境搭建与原版验证

### 目标

在非 OPPO 设备上跑通原版 OSee，确认不可行性并摸清依赖边界。

### 环境

| 组件 | 版本 |
|---|---|
| JDK | OpenJDK 17 |
| Android SDK | cmdline-tools |
| Emulator | 37.3.10 |
| 系统镜像 | Android 16 (API 36) `google_apis;x86_64` |
| AVD | `OSee_Test`，4 GB RAM，WHPX 加速 |

### 关键问题

**SDK 下载速度** —— 官方源仅约 160 KB/s。切换腾讯镜像后达到约 32 MB/s，
这是整个流程最大的提速点。

**`avdmanager` 不识别手动安装的组件** —— 参考既有 AVD 配置手工创建
`config.ini` 与 `userdata-qemu.img` 后正常。

### 结果

原 APK 安装成功，但冷启动即崩溃：

```
java.lang.NoClassDefFoundError: com/oplus/content/OplusFeatureConfigManager
```

**结论**：原版硬绑定 OPPO 框架，无法在通用设备运行。

---

## 阶段二：通用版移植（路线 A，给原 APK 打补丁）

### 目标

保留原应用，Stub 掉缺失的厂商类，让它至少能启动。

### 做法

1. apktool 反编译，识别出约 **64 个**外部 OPPO 类、**148 个**方法调用
2. 自动生成 smali Stub 骨架
3. 删除 OPPO signature 级权限与组件权限限制
4. 补充 ColorOS 自定义属性 `state_with_icon`（aapt2 编译资源必需）
5. 用新生成的 RSA 2048 密钥重新签名

### 踩坑

**Stub 数组返回类型错误导致 `VerifyError`**
smali 中数组类型的方法必须用 `return-object`，不是 `return`。且
`getLocationOnScreen()` 需要返回有效的 `int[2]`，否则调用方立即崩。

**冷启动仍缺 11 个内部类型**
`OplusAppSwitchManager$OnAppSwitchObserver` 这类嵌套类需要单独补齐，
否则类加载阶段就失败。

### 结果

通用版可以：安装 → 隐私协议 → 授权 → 进入扫描界面。

但**快门完全无响应**：

```
DetectTypeHelper runAction failed code=305 service no connected
```

`code=305` 说明 OCR 请求被路由到 OPPO AI 服务，该服务在非 OPPO 设备上不存在。

**结论**：路线 A 无法产生可用的扫描功能，UI 可演示但核心能力不可用。
这个结论直接催生了路线 B。

---

## 阶段三：JNI 直连（路线 B 的可行性验证）

### 目标

绕开整个应用层，直接调用 native 引擎，验证检测能力是否可独立使用。

### 做法

从 `DocRectifier` 的 smali 中还原出真实的 JNI 调用链：

```java
DocRectifier.getInstance().initModelSync(context);
QuadBox result = rectifier.docDetectAndRectify(bitmap, 0);
// result.points → int[8]
// result.bitmap → 矫正后的 Bitmap
```

编写一个极简的测试 Activity 只做这三件事：加载模型、读图、检测、显示结果。

### 踩坑

**javac 处理中文源码** —— 必须显式 `-encoding UTF-8`，否则字符串字面量乱码。

**裸 dex 无法直接被 apktool 反编译** —— 需先用 ZIP/APK 包装成合法 APK。

**`android.jar` 的真实路径** —— 平台包解压后存在嵌套目录，
实际位置是 `sdk/platforms/android-36/android-36/android.jar`。

### 结果

JNI 包装层在 x86_64 模拟器上通过 ARM 转译成功加载 arm64 native 库。

- 合成文档图：`DETECT OK in 1032ms`，四角 `[42,42,1163,42,1163,1556,42,1556]`，
  矫正输出 `1480x2000`
- 用户实拍图（8192×6144）：`DETECT OK in 1098ms`，
  四角 `[1456,1635,7488,981,7488,5376,1361,5232]`，矫正输出 `6098x4067`，
  透视完全消除、文字清晰

**结论**：检测与矫正能力完全独立于厂商框架。这一步证明了路线 B 的可行性，
也为正式版提供了逐字可参考的实现依据。

---

## 阶段四：正式版（全新独立应用）

### 目标

把验证过的能力做成一个真正可用的应用：零依赖、可安装、可日常使用。

### 关键决策

**放弃给原 APK 打补丁，改用全新构建**

理由见 [reverse-engineering.md](reverse-engineering.md#四决策)。既然 native 契约
只有 `QuadBox` + `Bitmap` 两个类型，就没有必要背负 64 个厂商类与整套混淆闭包。

### 实现要点

| 方面 | 选择 | 理由 |
|---|---|---|
| 相机 | Camera2 API | CameraX 会引入 androidx.camera 依赖族 |
| UI 控件 | 纯框架控件 | 去掉 AppCompat/Material |
| 构建 | aapt2 → javac → d8 → 手工打包 | 避免 Gradle 依赖下载，产物可控 |
| 打包 | Python `zipfile` | Git Bash 环境无 `zip` 命令 |
| 存储 | `ZIP_STORED` for `.so` / `resources.arsc` | 对齐要求 + targetSdk≥30 要求 |

### 构建链踩坑（Windows + Git Bash）

这一节的每一条都实际浪费过时间，记录下来供后续参考：

| 问题 | 原因 | 解决 |
|---|---|---|
| `aapt2 -R` 报目录无效 | `-R` 只接受编译后的资源文件 | 模型改为打包阶段直写 `assets/` |
| `aapt2 -R` 传 tflite 失败 | `.tflite` 缺 APKA 魔数，不是合法资源 | 同上 |
| 安装时报 `INSTALL_FAILED_INVALID_APK` | targetSdk≥30 要求 `resources.arsc` 未压缩存储 | 打包时对 `resources.arsc` 用 `ZIP_STORED` |
| `javac` 找不到 `.java` 文件 | Git Bash 把 `/d/...` 转成 `\d\...` | 改用 `-sourcepath` 让 javac 自行解析 |
| `-sourcepath` 分号被破坏 | Git Bash 路径分隔符转换 | 改为显式传入 `R.java` |
| `d8.bat` 报找不到 class | 同上 + `.bat` 需要 Windows 形式 `JAVA_HOME` | `cygpath -w` 转换 + `MSYS_NO_PATHCONV=1` |
| `apksigner` 同样失败 | 同上 | 同上 |
| `zip` 命令不存在 | Git Bash 环境精简 | Python `zipfile` |

### 运行时缺陷与修复

这四个是**真实的功能缺陷**，不是边缘情况：

**1. `ContentResolver` 流不支持 `mark`/`reset`**

相册导入**必然失败**。原实现用同一个流先读尺寸再读像素数据，第二次
`decodeStream` 因流位置在末尾而返回 null。

修复：每遍单独开流。

**2. 两条异步链路的状态竞争**

曾出现「日志显示检测成功、界面却显示图片读取失败」的矛盾现象。

根因：相机链路与图库链路都调用 `processBitmap`，但**没有机制区分是谁的结果**。
先完成的结果会被后到的旧结果覆盖 UI 状态。

修复：引入 `AtomicInteger requestToken`，每个请求分配唯一令牌，
回调时校验令牌，过期结果直接丢弃不触碰 UI。

**3. `ImageReader` 幽灵帧**

`ImageReader` 注册为捕获目标后，即使没有拍摄请求也会自发回传帧，
产生用户根本没拍过的「检测成功」。

修复：进入结果页即 `closeCamera()` 释放相机；拍摄时才分配令牌并触发 `capture()`。

**4. 拍摄后预览未恢复**

`captureSession.stopRepeating()` 之后没有重新提交预览请求，
导致**第二次拍摄必然失败**。

修复：新增 `restartPreview()`，拍摄完成后重提交 `TEMPLATE_PREVIEW` 请求。

### 验证结果

| 场景 | 结果 |
|---|---|
| 引擎加载 | `initModel -> true`，x86_64 经 ARM 转译成功 |
| 用户实拍图（8192×6144） | `detect ok, cost=2260ms, points=8`，矫正输出 6098×4067，透视完全消除 |
| 连续两次拍摄 | 均进入检测，预览自动恢复 |
| 保存到相册 | 落盘 `Pictures/DocumentScan/Scan_*.jpg`，MediaProvider 正确索引 |
| 重新扫描 | 正确恢复取景 |
| 状态一致性 | 日志与界面状态完全匹配，无覆盖现象 |

---

## 总结：三个决定性的判断

**1. 不要在崩溃点修补，要找到真正的耦合边界**

原版崩溃在 `NoClassDefFoundError`，最直觉的做法是补齐缺失类。补了 64 个之后
确实能启动，但核心能力依然不可用 —— 因为真正的问题（OCR 依赖厂商服务）
不在崩溃点，而在架构。**分析 native 契约比逐个补 Stub 更有价值。**

**2. 用数据说话**

「native 只回调两个类型」这个结论来自 ELF 符号表与字符串段的系统分析，
不是推测。它直接决定了「能不能重写 Java 层」这个根本问题。

**3. 缺陷要复现、根治、加回归**

四个运行时缺陷都是通过实际跑完整流程发现的。两个是必然触发的
（相册导入必失败、第二次拍摄必失败）。修复后都补了对应的验证步骤。

---

## 阶段报告索引

| 报告 | 阶段 |
|---|---|
| [模拟器测试报告](reports/01-模拟器测试报告.md) | 阶段一 |
| [通用版移植报告](reports/02-通用版移植报告.md) | 阶段二 |
| [JNI 引擎移植成功报告](reports/03-JNI引擎移植成功报告.md) | 阶段三 |
| [正式版交付报告](reports/04-正式版交付报告.md) | 阶段四 |
