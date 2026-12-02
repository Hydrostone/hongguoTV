#!/usr/bin/env python3
"""把红果兼容层注入到 apktool 反编译目录（仅 smali，不改资源）。

用法:
  python apply_patches.py <decoded_dir> [--helper-src DIR] [--helper-out DIR]

脚本按语义定位补丁点，不依赖固定混淆名；若上游混淆名变化，
会把新类名写入 helper 源码副本，保证独立 classes3.dex 仍能反射调用。

0.16.28 起上游已内置完整分集目录（EpisodeDirectory），旧的详情补丁不再适用，
这里只保留启动自检与设备身份替换。
"""
import argparse
import json
import re
import shutil
import sys
from pathlib import Path

COMPAT_CALL = "Lcom/hongguotv/helper/OfficialCompat;->onStart(Landroid/content/Context;)V"

METHOD_RE = re.compile(r"(?ms)^\.method [^\n]*\n.*?^\.end method[ \t]*$")
CONST_STRING_RE = re.compile(r'^([ \t]*)const-string(?:/jumbo)?\s+(v\d+),\s*".*"\s*$')


def smali_files(root: Path):
    files = []
    for directory in sorted(root.iterdir()):
        if directory.is_dir() and (directory.name == "smali" or directory.name.startswith("smali_classes")):
            files.extend(directory.rglob("*.smali"))
    return sorted(files)


def dotted_class(text: str) -> str:
    m = re.search(r"^\.class[^\n]*?\bL([^;\s]+);", text, re.M)
    if not m:
        raise SystemExit("无法解析 .class 声明")
    return m.group(1).replace("/", ".")


def find_device_file(files):
    fallback = None
    for path in files:
        text = path.read_text("utf-8")
        if not all(s in text for s in ('"iid"', '"device_id"', '"update_64"')):
            continue
        if fallback is None:
            fallback = (path, text)
        # 静态参数表类：字段可以是任意名字，类型必须是 Map 家族。
        if re.search(
                r"^\.field (?:public |private |protected )?static final \w+:Ljava/util/(?:LinkedHashMap|Map|AbstractMap);",
                text, re.M):
            return path, text
    if fallback is not None:
        return fallback
    raise SystemExit("未找到设备参数类（iid/device_id/update_64）")


def patch_main_activity(files):
    call = "    invoke-static/range {p0 .. p0}, " + COMPAT_CALL
    for path in files:
        text = path.read_text("utf-8")
        if ".class public final Lcom/hongguotv/nativeapp/MainActivity;" not in text:
            continue
        if COMPAT_CALL in text:
            return path, 0
        changed = 0

        def repl(match):
            nonlocal changed
            block = match.group(0)
            if not re.match(r"^\.method public final onCreate\(Landroid/os/Bundle;\)V", block):
                return block
            sup = re.search(
                r"^([ \t]*)invoke-super/range \{[^}]+\}, Landroid/app/Activity;->onCreate\(Landroid/os/Bundle;\)V[ \t]*$",
                block, re.M)
            if not sup:
                return block
            changed += 1
            return block[:sup.end()] + "\n\n" + call + block[sup.end():]

        new = METHOD_RE.sub(repl, text)
        if changed:
            path.write_text(new, "utf-8")
            return path, changed
        raise SystemExit("MainActivity 未找到 onCreate/invoke-super 插入点")
    raise SystemExit("未找到 MainActivity")


def patch_identity(path, text):
    if "Lcom/hongguotv/helper/DeviceIdentity" in text:
        return 0
    lines = text.splitlines()
    changed = 0

    def next_const(start):
        for j in range(start + 1, len(lines)):
            m = CONST_STRING_RE.match(lines[j])
            if m:
                return j, m.group(1), m.group(2)
        return None

    for key, method in (("iid", "iid"), ("device_id", "deviceId")):
        idx = next((i for i, line in enumerate(lines)
                    if re.match(r'^[ \t]*const-string(?:/jumbo)?\s+v\d+,\s*"%s"\s*$' % re.escape(key), line)), None)
        if idx is None:
            raise SystemExit("设备参数类缺少 %s 常量" % key)
        found = next_const(idx)
        if found is None:
            raise SystemExit("设备参数类缺少 %s 值" % key)
        j, indent, reg = found
        lines[j:j + 1] = [
            '%sinvoke-static {}, Lcom/hongguotv/helper/DeviceIdentity;->%s()Ljava/lang/String;' % (indent, method),
            '%smove-result-object %s' % (indent, reg),
        ]
        changed += 1

    path.write_text("\n".join(lines) + ("\n" if text.endswith("\n") else ""), "utf-8")
    return changed


def copy_helper(helper_src: Path, helper_out: Path, device_class: str):
    shutil.rmtree(helper_out, ignore_errors=True)
    shutil.copytree(helper_src, helper_out)
    for java in helper_out.rglob("*.java"):
        text = java.read_text("utf-8")
        replaced = text.replace('"P0.y1"', '"%s"' % device_class)
        if replaced != text:
            java.write_text(replaced, "utf-8")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("decoded")
    parser.add_argument("--helper-src", default=str(Path(__file__).resolve().parent / "helper" / "src"))
    parser.add_argument("--helper-out")
    args = parser.parse_args()

    root = Path(args.decoded).resolve()
    if not (root / "smali").is_dir():
        raise SystemExit("缺少 smali 目录: %s" % root)
    files = smali_files(root)

    device_path, device_text = find_device_file(files)
    device_class = dotted_class(device_text)

    main_path, main_count = patch_main_activity(files)
    identity_count = patch_identity(device_path, device_text)

    if args.helper_out:
        copy_helper(Path(args.helper_src), Path(args.helper_out), device_class)

    print(json.dumps({
        "main_activity": str(main_path),
        "identity": str(device_path),
        "device_class": device_class,
        "patches": {"main": main_count, "identity": identity_count},
    }, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
