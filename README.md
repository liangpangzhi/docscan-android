# DocScan — Android 文档检测与透视矫正

一个轻量的 Android 文档扫描应用：**自动检测照片中的文档边界，并做透视矫正（拉正）**。

无账号、无广告、无网络请求。纯本地推理。

<p align="center">
  <img src="screenshots/01-camera.webp" width="220" alt="取景界面" />
  <img src="screenshots/02-result.webp" width="220" alt="矫正结果" />
  <img src="screenshots/03-saved.webp" width="220" alt="保存到相册" />
</p>

---

## 特性

- **相机取景实时扫描** —— 拍摄后自动检测文档四角
- **相册导入** —— 支持已有照片批量处理
- **透视矫正** —— 自动拉正倾斜拍摄的文档，输出平整矩形
- **一键保存** —— 结果写入系统相册 `Pictures/DocumentScan/`
- **零第三方依赖** —— 不依赖 AndroidX / Material / CameraX，APK 仅 17 MB
- **完全离线** —— 推理在设备本地完成，无网络权限

| 指标 | 数值 |
|---|---|
| APK 体积 | 16.9 MB |
| 最低系统 | Android 7.0 (API 24) |
| 目标系统 | Android 14 (API 34) |
| 原生架构 | arm64-v8a |
| 检测耗时 | 800 – 2300 ms（取决于分辨率） |

---

## 关于本项目

DocScan 的文档检测与透视矫正能力来自一个经过逆向分析后**重新封装**的原生引擎
（`libDocRectification.so`）。该引擎及配套的 tflite 检测模型是 OPPO ColorOS 的专有资产，
**不包含在本仓库中**，需按下方说明自行获取。

我们做的事：

1. 逆向分析原厂实现的 JNI 契约，确认其与厂商框架的耦合边界
2. 用纯 Java 重写绑定层，剥离全部厂商依赖
3. 重写应用层（相机、图库、结果预览、保存分享），实现零依赖构建
4. 修复若干并发与资源管理缺陷

最终产物从原厂 APK 的 **57.8 MB 降到 16.9 MB（↓71%）**，并从「界面可演示但无法识别」
变为「真实可用的扫描应用」。

> 详细的逆向分析过程与技术决策依据，见 [`docs/`](docs/) 目录。
>
> **本项目仅供学习与技术研究。** 请遵守所在地法律法规，勿将其用于商业分发或侵犯他人权益。

---

## 快速开始

### 1. 获取原生依赖

检测引擎与模型不从仓库分发，两条路径任选其一：

```bash
# 路径 A：从本项目 GitHub Release 下载（推荐，版本对齐）
./scripts/fetch_native.sh --from-release

# 路径 B：从本地 OSee APK 现场提取（离线可用）
./scripts/fetch_native.sh --from-apk /path/to/com.coloros.ocrscanner.apk
```

脚本会把依赖安装到 `app/lib/arm64-v8a/` 与 `app/assets/`。

### 2. 构建

```bash
export ANDROID_SDK_ROOT=/path/to/android-sdk
export JAVA_HOME=/path/to/jdk-17
export KEYSTORE=~/keystore/docscan.jks
export KEYSTORE_PASS=your-password
export KEY_ALIAS=docscan

./build.sh
```

产物：`app/build/out/DocScan.apk`

构建过程为 `aapt2 compile → aapt2 link → javac → d8 → 打包 → zipalign → apksigner`，
不依赖 Gradle，无需联网拉取依赖。

### 3. 安装

```bash
adb install -r app/build/out/DocScan.apk
```

---

## 项目结构

```
docscan-android/
├── app/                        # 应用工程
│   ├── AndroidManifest.xml
│   ├── build.sh                # 顶层构建入口
│   ├── assets/                 # tflite 检测模型（需自行获取）
│   ├── lib/arm64-v8a/          # 原生引擎（需自行获取）
│   ├── res/                    # 布局、主题、图标
│   └── src/
│       ├── com/coloros/docrectification/   # 原生引擎绑定层
│       │   ├── DocRectifier.java           # JNI 声明与模型初始化
│       │   └── QuadBox.java                 # 检测结果容器
│       └── com/docscan/app/                 # 应用层
│           ├── MainActivity.java            # 相机取景、结果预览、按钮流转
│           ├── ScanEngine.java              # 引擎封装与结果封装
│           └── ImageStore.java              # 图片加载、采样、EXIF 旋转
├── scripts/
│   ├── fetch_native.sh         # 获取原生依赖
│   └── generate_stubs.py       # 厂商类 Stub 生成器（移植工具）
├── docs/                       # 技术文档与阶段报告
├── screenshots/                # 界面截图
└── build.sh                    # 构建脚本
```

---

## 架构

```
┌─────────────────────────────────────────────┐
│  MainActivity                                │
│  Camera2 取景 / 图库导入 / 结果预览 / 保存分享  │
└──────────────────┬──────────────────────────┘
                   │
┌──────────────────▼──────────────────────────┐
│  ScanEngine                                 │
│  引擎就绪检查、检测调度、结果封装              │
└──────────────────┬──────────────────────────┘
                   │
┌──────────────────▼──────────────────────────┐
│  DocRectifier  (com.coloros.docrectification)│
│  JNI 绑定层：模型初始化 + 检测/矫正调用         │
└──────────────────┬──────────────────────────┘
                   │ JNI
┌──────────────────▼──────────────────────────┐
│  libDocRectification.so  →  libaiboost.so    │
│  文档检测 + 透视矫正（本地推理，无网络）        │
└─────────────────────────────────────────────┘
```

### 绑定层契约

`DocRectifier` 是 native 引擎的唯一绑定点，暴露四个方法：

| 方法 | 说明 |
|---|---|
| `initModelSync(Context)` | 从 assets 复制模型到 `filesDir`，初始化 native 模型 |
| `docDetectAndRectify(Bitmap, int)` | 检测文档四角并返回矫正后的位图 |
| `docDetectPoint(Bitmap, int)` | 仅检测四角坐标（8 个 int） |
| `docRectifyByPoint(Bitmap, int[])` | 按指定四角做透视矫正 |

`QuadBox` 承载结果：`int[] points`（四角坐标）+ `Bitmap bitmap`（矫正结果）。

> **包名约束**：`DocRectifier` 与 `QuadBox` 的包名必须是
> `com.coloros.docrectification`，因为 native 侧通过
> `Java_com_coloros_docrectification_*` 符号绑定。改名会导致 `UnsatisfiedLinkError`。

---

## 构建脚本踩坑记录

本项目的构建链不依赖 Gradle，代价是要手工处理几个平台细节。以下问题在
Windows + Git Bash 环境下均已验证：

| 问题 | 原因 | 处理 |
|---|---|---|
| `aapt2 -R` 无法传入模型 | `.tflite` 不是 Android 资源，缺 APKA 魔数 | 改为打包阶段直接写入 `assets/` |
| `targetSdk ≥ 30` 安装失败 | `resources.arsc` 被压缩存储 | 打包时对 `.so` 与 `resources.arsc` 用 `ZIP_STORED` |
| `javac` / `d8` 找不到文件 | Git Bash 把 `/d/...` 转成 `\d\...` | `cygpath -w` 转换 + `MSYS_NO_PATHCONV=1` |
| `-sourcepath` 分号被破坏 | Git Bash 路径分隔符转换 | 改为显式传入 `R.java` |
| 无 `zip` 命令 | Git Bash 环境精简 | 用 Python `zipfile` 打包 |

---

## 已知限制

- **仅 arm64-v8a** —— 原生引擎只有 arm64 版本，覆盖 2017 年后的主流机型。
  如需 armeabi-v7a / x86_64 需交叉编译原生库。
- **不含 OCR** —— 原厂实现的文字识别依赖厂商 AI 服务（离线包 + 云端混合），
  无法移植。本项目聚焦边界检测与几何矫正。
- **无手动四角调整** —— 引擎已导出 `docRectifyByPointJNI`，接入交互式四角拖拽
  是自然的下一步。
- **签名** —— 仓库不含签名密钥，请使用自己的密钥库构建。

---

## 文档索引

| 文档 | 内容 |
|---|---|
| [架构说明](docs/architecture.md) | 模块划分、数据流、绑定层契约 |
| [逆向分析](docs/reverse-engineering.md) | JNI 契约逆向、依赖闭包分析、关键决策依据 |
| [移植复盘](docs/porting-log.md) | 四个阶段的完整过程与踩坑记录 |
| [阶段报告](docs/reports/) | 模拟器测试、通用版移植、JNI 移植、交付报告 |

---

## 许可证

本仓库的**源代码**以 MIT 许可证发布，见 [LICENSE](LICENSE)。

**注意**：`app/lib/arm64-v8a/` 下的原生库与 `app/assets/` 下的 tflite 模型
是 OPPO ColorOS 的专有资产，**不在 MIT 授权范围内**，需自行从合法来源获取。
详见 [NOTICE](NOTICE)。
