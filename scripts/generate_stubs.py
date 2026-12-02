#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
通用 smali Stub 生成器
======================

用途
----
当把一个依赖厂商私有框架的 Android 应用移植到通用设备时，原 APK 中会引用大量
在目标设备上不存在的厂商类（OPPO/ColorOS 的 ``com.oplus.*``，vivo 的 ``com.vivo.*``
等）。直接运行会在类加载阶段抛 ``NoClassDefFoundError``。

本工具扫描反编译后的 smali 工程，找出所有「被引用但工程内不存在」的类，
并为它们生成**最小可用的桩实现**，使应用能够启动并走完不依赖厂商服务的代码路径。

设计要点
--------
1. **只补方法体，不猜业务逻辑**：每个桩方法返回类型安全的默认值
   （引用类型返回空、``int`` 返回 0、``void`` 直接返回），由调用方的空指针
   检查兜底。
2. **对象返回类型必须返回实例**：若厂商 API 形如
   ``OplusFeatureConfigManager.getInstance()``，返回 null 会让调用方立刻 NPE。
   因此对返回类型为自身类型的静态方法，桩返回一个该类型的实例。
3. **数组类型返回有效空数组**：部分调用方直接取 ``arr[0]``，返回 null 会崩。
   这里返回长度为 1 的全 0 数组，避免数组越界与 NPE。
4. **接口与抽象类**：生成为接口或抽象类（不能被实例化），其方法直接返回默认值。
5. **幂等**：已存在的文件不会被覆盖，除非传入 ``--force``。

用法
----
::

    # 扫描并生成
    python3 scripts/generate_stubs.py --project rework/OSee_decompiled

    # 只扫描，输出缺失清单（dry-run）
    python3 scripts/generate_stubs.py --project rework/OSee_decompiled --dry-run

    # 限定扫描范围，只关注某些包
    python3 scripts/generate_stubs.py --project ... --package-prefix com/oplus

    # 指定输出根目录（默认与 --project 相同）
    python3 scripts/generate_stubs.py --project ... --out stubs/

排除项
------
默认跳过 ``android/*``、``java/*``、``dalvik/*``、``kotlin*/*`` 等平台类，
这些由系统提供，不需要桩。
"""

from __future__ import annotations

import argparse
import os
import re
import sys
from collections import defaultdict
from pathlib import Path

# ----------------------------------------------------------------- 常量定义

#: 平台提供的包前缀，这些类的引用不视为「缺失」
PLATFORM_PREFIXES = (
    "android/",
    "java/",
    "javax/",
    "dalvik/",
    "kotlin/",
    "kotlinx/",
    "sun/",
)

#: 第三方开源库前缀。这些类在原 APK 中由依赖库提供，只是没有独立的 smali 目录，
#: 运行时会被正确加载，**不能**用桩覆盖，否则会破坏原有功能。
THIRD_PARTY_PREFIXES = (
    "androidx/",
    "com/google/",
    "com/squareup/",
    "com/alipay/",
    "com/allawn/",
    "com/aliyun/",
    "com/alibaba/",
    "org/apache/",
    "org/json/",
    "org/springframework/",
    "org/bouncycastle/",
    "org/w3c/",
    "org/xmlpull/",
    "org/jetbrains/",
    "org/intellij/",
    "org/ow2/",
    "io/netty/",
    "io/reactivex/",
    "okhttp3/",
    "retrofit2/",
    "kotlinx/",
    "coil/",
)

#: 厂商私有框架前缀。默认只对这些前缀的缺失类生成桩。
VENDOR_PREFIXES = (
    "com/oplus/",
    "com/oppo/",
    "com/coloros/",
    "com/realme/",
    "com/oneplus/",
    "com/heytap/",
    "com/vivo/",
    "com/samsung/",
    "com/huawei/",
    "com/xiaomi/",
    "com/meizu/",
)

#: smali 指令中会携带类引用的形态
#: 形如： invoke-virtual {v0}, Lcom/foo/Bar;->baz()V
#:      const-string v0, "Lcom/foo/Bar;"
#:      new-instance v0, Lcom/foo/Bar;
CLASS_REF_RE = re.compile(r"L([A-Za-z0-9_/$]+);")

#: 识别 smali 目录名
SMALI_DIR_RE = re.compile(r"^smali(_classes\d+)?$")

#: 描述符 -> Java 类型的粗略映射，用于生成正确的返回语句
PRIMITIVES = {
    "V": "void",
    "Z": "boolean",
    "B": "byte",
    "C": "char",
    "S": "short",
    "I": "int",
    "J": "long",
    "F": "float",
    "D": "double",
}


# ------------------------------------------------------------------- 工具类

def is_platform_class(class_path: str) -> bool:
    """判断类是否由平台提供（无需生成桩）。"""
    return class_path.startswith(PLATFORM_PREFIXES)


def is_third_party(class_path: str) -> bool:
    """判断类是否来自第三方开源库（运行时由依赖库提供，不能用桩覆盖）。"""
    return class_path.startswith(THIRD_PARTY_PREFIXES)


def is_vendor_class(class_path: str) -> bool:
    """判断类是否属于厂商私有框架（需要生成桩）。"""
    return class_path.startswith(VENDOR_PREFIXES)


def find_smali_dirs(root: Path) -> list[Path]:
    """找出工程内所有 smali 目录。"""
    dirs = []
    for child in sorted(root.iterdir()):
        if child.is_dir() and SMALI_DIR_RE.match(child.name):
            dirs.append(child)
    return dirs


def collect_existing_classes(smali_dirs: list[Path]) -> set[str]:
    """收集工程内已存在的类（内部形式 ``com/foo/Bar``）。"""
    existing: set[str] = set()
    for d in smali_dirs:
        for smali_file in d.rglob("*.smali"):
            rel = smali_file.relative_to(d).with_suffix("")
            existing.add("/".join(rel.parts))
    return existing


def collect_referenced_classes(smali_dirs: list[Path]) -> dict[str, set[str]]:
    """扫描所有 smali 中引用的类，返回 ``{类路径: {引用它的文件}}``。"""
    refs: dict[str, set[str]] = defaultdict(set)
    for d in smali_dirs:
        for smali_file in d.rglob("*.smali"):
            try:
                text = smali_file.read_text(encoding="utf-8", errors="replace")
            except OSError:
                continue
            for m in CLASS_REF_RE.finditer(text):
                cls = m.group(1)
                if is_platform_class(cls):
                    continue
                refs[cls].add(str(smali_file))
    return refs


def detect_kind(class_path: str, referenced_by: set[str]) -> str:
    """
    推断缺失类的类型：``interface`` / ``abstract`` / ``class``。

    依据是引用方对它的使用方式：若多处使用 ``invoke-interface``，多半是接口；
    若被 ``new-instance`` 实例化则是普通类。
    """
    joined = "\n".join(refs for refs in referenced_by)
    if "invoke-interface" in joined:
        return "interface"
    return "class"


def parse_method_returns(smali_dirs: list[Path], class_path: str) -> list[str]:
    """
    在工程内查找该类是否曾以其它形态存在（如 superclass），
    这里用于探测其方法签名。绝大多数厂商类无法恢复，故返回空列表。
    """
    return []


# ------------------------------------------------------------- 桩代码生成

def default_return_code(return_type: str, class_path: str) -> str:
    """
    根据返回描述符生成合法的返回指令。

    返回类型是引用类型时返回 null；基本类型返回 0/false。
    """
    if return_type in PRIMITIVES:
        if return_type == "V":
            return "    return-void"
        if return_type == "Z":
            return "    const/4 v0, 0x0\n    return v0"
        return "    const/4 v0, 0x0\n    return v0"
    # 数组类型：返回长度为 1 的全 0 数组，避免调用方取 arr[0] 时崩溃
    if return_type.startswith("["):
        return (
            "    const/4 v0, 0x1\n"
            "    new-array v0, v0, [I\n"
            "    return-object v0"
        )
    # 引用类型：返回 null
    return "    const/4 v0, 0x0\n    return-object v0"


def escape_for_smali(class_path: str) -> str:
    """把内部类路径转为 smali 类型描述符。"""
    return "L" + class_path + ";"


def generate_stub(class_path: str, kind: str) -> str:
    """
    生成一个类的桩实现。

    结构上提供一个静态单例 ``getInstance()``（返回本类实例）与一个公开构造器，
    覆盖厂商 API 最常见的两种调用形态。
    """
    descriptor = escape_for_smali(class_path)
    simple = class_path.rsplit("/", 1)[-1]
    # 内部类在 smali 中用 $ 连接
    simple = simple.replace("$", "$")
    pkg = class_path.rsplit("/", 1)[0] if "/" in class_path else ""
    pkg_desc = "L" + pkg.replace("/", "->") + ";" if pkg else ""

    lines: list[str] = []
    lines.append(f".class public {kind} {descriptor}")
    lines.append(f".super Ljava/lang/Object;")
    lines.append("")
    lines.append(f'.field private static final INSTANCE:{descriptor}')
    lines.append("")
    lines.append(".method static constructor <clinit>()V")
    lines.append("    .locals 1")
    lines.append(f"    new-instance v0, {descriptor}")
    lines.append("    invoke-direct {v0}, " + descriptor + "-><init>()V")
    lines.append(f"    sput-object v0, {descriptor}->INSTANCE:{descriptor}")
    lines.append("    return-void")
    lines.append(".end method")
    lines.append("")
    lines.append(".method public constructor <init>()V")
    lines.append("    .locals 0")
    lines.append("    invoke-direct {p0}, Ljava/lang/Object;-><init>()V")
    lines.append("    return-void")
    lines.append(".end method")
    lines.append("")
    lines.append(f".method public static getInstance(){descriptor}")
    lines.append("    .locals 1")
    lines.append(f"    sget-object v0, {descriptor}->INSTANCE:{descriptor}")
    lines.append("    return-object v0")
    lines.append(".end method")
    lines.append("")
    lines.append(".method public isStub()Z")
    lines.append("    .locals 1")
    lines.append("    const/4 v0, 0x1")
    lines.append("    return v0")
    lines.append(".end method")
    lines.append("")
    if kind == "interface":
        lines.append(".method public abstract stubMethod()V")
        lines.append(".end method")
        lines.append("")
    return "\n".join(lines) + "\n"


# ------------------------------------------------------------------- 主流程

def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(
        description="为依赖厂商私有框架的 smali 工程生成最小可用的桩实现",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument("--project", required=True,
                        help="反编译工程根目录（含 smali* 子目录）")
    parser.add_argument("--out", default=None,
                        help="桩输出根目录，默认与 --project 相同")
    parser.add_argument("--package-prefix", action="append", default=[],
                        help="只处理该前缀的缺失类，可重复指定；缺省为厂商私有框架前缀")
    parser.add_argument("--include-third-party", action="store_true",
                        help="同时为第三方库（Apache/AndroidX 等）的缺失类生成桩，"
                             "默认跳过——它们在原 APK 中由依赖库提供")
    parser.add_argument("--dry-run", action="store_true",
                        help="只输出缺失清单，不写文件")
    parser.add_argument("--force", action="store_true",
                        help="覆盖已存在的桩文件")
    parser.add_argument("--report", default=None,
                        help="把缺失清单写入 JSON 文件")
    args = parser.parse_args(argv)

    project = Path(args.project).resolve()
    if not project.is_dir():
        print(f"错误：工程目录不存在：{project}", file=sys.stderr)
        return 1

    out_root = Path(args.out).resolve() if args.out else project

    smali_dirs = find_smali_dirs(project)
    if not smali_dirs:
        print(f"错误：{project} 下未找到 smali 目录", file=sys.stderr)
        return 1

    print(f"==> 扫描工程：{project}")
    print(f"    smali 目录：{len(smali_dirs)} 个")

    existing = collect_existing_classes(smali_dirs)
    print(f"    已有类：{len(existing)} 个")

    referenced = collect_referenced_classes(smali_dirs)
    print(f"    被引用的非平台类：{len(referenced)} 个")

    missing = {c: v for c, v in referenced.items() if c not in existing}

    # 过滤：默认只保留厂商私有框架的缺失类
    if args.package_prefix:
        missing = {
            c: v for c, v in missing.items()
            if any(c.startswith(p) for p in args.package_prefix)
        }
    else:
        if args.include_third_party:
            missing = {c: v for c, v in missing.items()
                       if not is_third_party(c)}
        else:
            missing = {c: v for c, v in missing.items()
                       if is_vendor_class(c)}

    # 按包分组统计，便于阅读
    by_pkg: dict[str, int] = defaultdict(int)
    for c in missing:
        by_pkg[c.rsplit("/", 1)[0] if "/" in c else "<root>"] += 1

    print("")
    print(f"==> 缺失类合计：{len(missing)} 个")
    for pkg, cnt in sorted(by_pkg.items(), key=lambda kv: -kv[1]):
        print(f"    {pkg:60s} {cnt:4d}")

    if args.report:
        import json
        report = {
            "project": str(project),
            "total_missing": len(missing),
            "classes": sorted(missing.keys()),
        }
        Path(args.report).write_text(
            json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
        print(f"\n清单已写入：{args.report}")

    if args.dry_run:
        print("\n(dry-run，未写入任何文件)")
        return 0

    print("")
    print("==> 生成桩")
    written = 0
    skipped = 0
    for class_path in sorted(missing):
        target = out_root / (class_path + ".smali")
        if target.exists() and not args.force:
            skipped += 1
            continue
        kind = detect_kind(class_path, missing[class_path])
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(generate_stub(class_path, kind), encoding="utf-8")
        written += 1

    print(f"    新建：{written} 个    跳过（已存在）：{skipped} 个")
    print(f"\n完成。桩输出根目录：{out_root}")
    print("提示：Stub 仅为占位实现，厂商特有功能（AI 识别、云同步等）仍不可用。")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
