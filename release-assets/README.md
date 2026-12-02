# 发布资产说明

本目录存放要上传到 **GitHub Release** 的二进制附件。它们**不进入 git 版本库**
（见 `.gitignore`），因为其中的原生库与模型是 OPPO ColorOS 的专有资产。

## 资产清单

| 文件 | 说明 | 大小 |
|---|---|---|
| `docscan-native-v1.0.0.zip` | 原生依赖归档，供 `scripts/fetch_native.sh --from-release` 下载 | ~7.1 MB |
| `DocScan-v1.0.0.apk` | 预编译的正式版 APK | ~17 MB |

## native 归档内部结构

```
docscan-native-v1.0.0.zip
├── lib/arm64-v8a/
│   ├── libDocRectification.so     文档检测 + 透视矫正引擎
│   ├── libaiboost.so              推理加速运行时
│   └── libc++_shared.so           LLVM C++ 运行库
└── assets/
    └── v10_vamm_sig_norm_0408_8143-SIM_float.tflite   检测模型
```

解压后的路径与 `app/` 下的目标路径完全一致，因此 `fetch_native.sh` 解压后
直接复制即可，无需额外配置。

## 创建 Release

```bash
# 1. 打标签并推送
git tag -a v1.0.0 -m "v1.0.0 首个正式版本"
git push origin v1.0.0

# 2. 创建 Release 并上传资产
gh release create v1.0.0 \
  --title "v1.0.0" \
  --notes "首个正式版本：文档检测 + 透视矫正" \
  release-assets/docscan-native-v1.0.0.zip \
  release-assets/DocScan-v1.0.0.apk
```

若未安装 `gh`，可在 GitHub 仓库的 Releases 页面手动创建 Release 并拖拽上传。

## 版权提示

以上二进制受 OPPO / 广东欧珀移动通信有限公司的知识产权保护，
不在本仓库的 MIT 许可证范围内。详见根目录 [NOTICE](../NOTICE)。
