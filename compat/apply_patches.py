#!/usr/bin/env python3
"""把红果兼容层注入到 apktool 反编译目录（仅 smali，不改资源）。

用法:
  python apply_patches.py <decoded_dir> [--helper-src DIR] [--helper-out DIR]

脚本按语义定位补丁点，不依赖固定混淆名；若上游混淆名变化，
会把新类名写入 helper 源码副本，保证独立 classes3.dex 仍能反射调用。
"""
import argparse
import json
import re
import shutil
import sys
from pathlib import Path

COMPAT_CALL = "Lcom/hongguotv/helper/OfficialCompat;->onStart(Landroid/content/Context;)V"
DETAIL_CALL = "Lcom/hongguotv/helper/OfficialDetail;->episodeVids(Ljava/lang/String;)Ljava/util/ArrayList;"
IID_CALL = "Lcom/hongguotv/helper/DeviceIdentity;->iid()Ljava/lang/String;"
DID_CALL = "Lcom/hongguotv/helper/DeviceIdentity;->deviceId()Ljava/lang/String;"

METHOD_RE = re.compile(r"(?ms)^\.method [^\n]*\n.*?^\.end method[ \t]*$")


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
        # 详情请求使用的静态参数表，字段 a 必须是 Map。
        if re.search(r"^\.field public static final a:Ljava/util/(LinkedHashMap|Map);", text, re.M):
            return path, text
    if fallback is not None:
        return fallback
    raise SystemExit("未找到设备参数类（iid/device_id/update_64）")


def find_signer_file(files):
    candidates = []
    for path in files:
        text = path.read_text("utf-8")
        if re.search(r"^\.method public static b\(Ljava/util/Map;\)Ljava/util/LinkedHashMap;", text, re.M) \
                and re.search(r"^\.field public static final a:L[^;]+;", text, re.M):
            candidates.append((path, text))
    if not candidates:
        raise SystemExit("未找到签名门面类（static a + static b(Map)）")
    if len(candidates) > 1:
        print("警告: 签名门面候选 %d 个，使用第一个" % len(candidates), file=sys.stderr)
    return candidates[0]


def find_register_file(files):
    for path in files:
        text = path.read_text("utf-8")
        if (re.search(r"^\.method public static a\(\[BLjava/util/LinkedHashMap;\)Ljava/util/LinkedHashMap;", text, re.M)
                and re.search(r"^\.method public static b\(Ljava/lang/String;Ljava/util/List;\)L[^;]+;", text, re.M)
                and re.search(r"^\.method public static c\(Ljava/util/LinkedHashMap;\)\[B", text, re.M)):
            return path, text
    raise SystemExit("未找到设备注册类（static a/b/c 签名）")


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
            m = re.match(r'^([ \t]*)const-string\s+(v\d+),\s*".*"\s*$', lines[j])
            if m:
                return j, m.group(1), m.group(2)
        return None

    for key, method in (("iid", "iid"), ("device_id", "deviceId")):
        idx = next((i for i, line in enumerate(lines)
                    if re.match(r'^[ \t]*const-string\s+v\d+,\s*"%s"\s*$' % re.escape(key), line)), None)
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


def patch_detail(files):
    counted = [0]
    patched_paths = []

    def patch_block(block):
        if DETAIL_CALL in block:
            return block
        if "Ljava/util/ArrayList;->isEmpty()Z" not in block:
            return block
        # 详情方法独占该 URL，用它区分同文件内的其它 ArrayList 方法。
        if '"/detail?series_id="' not in block:
            return block
        if not re.search(r'const-string\s+v\d+,\s*"\[0-9\]\{1,30\}"', block) \
                and not re.search(r'const-string\s+v\d+,\s*"\[A-Za-z0-9_-\]\{1,64\}"', block):
            return block

        lines = block.splitlines()
        # 放宽剧集 ID 校验，兼容字母/下划线 ID。
        lines = [re.sub(r'(const-string\s+v\d+,\s*)"\[0-9\]\{1,30\}"',
                        r'\1"[A-Za-z0-9_-]{1,64}"', line) for line in lines]

        label = None
        target = None
        for i, line in enumerate(lines):
            if not re.match(r'^[ \t]*:cond_0\s*$', line):
                continue
            j = i + 1
            while j < len(lines) and (not lines[j].strip() or lines[j].strip().startswith(".line")):
                j += 1
            m = re.match(r'^([ \t]*)invoke-virtual \{v(\d+)\}, Ljava/util/ArrayList;->isEmpty\(\)Z', lines[j])
            if m:
                label, target = i, (j, m)
                break
        if label is None:
            return block
        j, m = target
        call_indent, list_reg = m.group(1), "v" + m.group(2)
        # 紧随 isEmpty 的 move-result 目标寄存器在此处必被覆盖，可安全复用。
        new_reg = None
        for k in range(j + 1, min(j + 6, len(lines))):
            mm = re.match(r'^[ \t]*move-result\s+(v\d+)\s*$', lines[k])
            if mm:
                new_reg = mm.group(1)
                break
            if lines[k].strip() and not lines[k].strip().startswith(".line"):
                break
        if not new_reg or new_reg == list_reg:
            new_reg = "v3"
        insert = [
            call_indent + "invoke-static {p1}, " + DETAIL_CALL,
            call_indent + "move-result-object " + new_reg,
            call_indent + "if-eqz " + new_reg + ", :cond_official_vids_skip",
            call_indent + "move-object " + list_reg + ", " + new_reg,
            call_indent + ":cond_official_vids_skip",
        ]
        lines[j:j] = insert
        counted[0] += 1
        return "\n".join(lines)

    for path in files:
        text = path.read_text("utf-8")
        if "Ljava/util/ArrayList;->isEmpty()Z" not in text:
            continue
        new = METHOD_RE.sub(lambda m: patch_block(m.group(0)), text)
        if counted[0] and new != text:
            path.write_text(new, "utf-8")
            patched_paths.append(path)
    if counted[0] != 1:
        raise SystemExit("详情补丁匹配 %d 处（期望 1 处）" % counted[0])
    return patched_paths[0], counted[0]


def copy_helper(helper_src: Path, helper_out: Path, device_class: str, signer_class: str, register_class: str):
    shutil.rmtree(helper_out, ignore_errors=True)
    shutil.copytree(helper_src, helper_out)
    replacements = (("P0.y1", device_class), ("P0.g0", signer_class), ("P0.G", register_class))
    for java in helper_out.rglob("*.java"):
        text = java.read_text("utf-8")
        original = text
        for old, new in replacements:
            text = text.replace('"%s"' % old, '"%s"' % new)
        if text != original:
            java.write_text(text, "utf-8")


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
    signer_path, _ = find_signer_file(files)
    register_path, register_text = find_register_file(files)
    device_class = dotted_class(device_text)
    signer_class = dotted_class(signer_path.read_text("utf-8"))
    register_class = dotted_class(register_text)

    main_path, main_count = patch_main_activity(files)
    identity_count = patch_identity(device_path, device_text)
    detail_path, detail_count = patch_detail(files)

    if args.helper_out:
        copy_helper(Path(args.helper_src), Path(args.helper_out), device_class, signer_class, register_class)

    print(json.dumps({
        "main_activity": str(main_path),
        "identity": str(device_path),
        "detail": str(detail_path),
        "device_class": device_class,
        "signer_class": signer_class,
        "register_class": register_class,
        "patches": {"main": main_count, "identity": identity_count, "detail": detail_count},
    }, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
