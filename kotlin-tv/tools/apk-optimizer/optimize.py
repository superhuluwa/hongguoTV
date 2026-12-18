#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""标准发行包无损重压：保留完整运行时数据、ZIP 压缩方式及原签名证书。"""
import argparse
import gzip
import hashlib
import importlib.metadata
import json
import os
from pathlib import Path
import platform
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import urllib.request
import zipfile
import zlib


SUFFIX_DATABASE = "okhttp3/internal/publicsuffix/publicsuffixes.gz"
V1_SIGNATURE = re.compile(r"META-INF/(?:MANIFEST\.MF|[^/]+\.(?:SF|RSA|DSA|EC)|SIG-[^/]*)$", re.I)


def load_zopfli(cache, work):
    """复用固定版本二进制轮子；无需 pip、编译器或打包节点的全局 Python 安装权限。"""
    lock = json.loads(Path(__file__).with_name("zopfli-wheels.json").read_text(encoding="utf-8"))
    try:
        installed = importlib.metadata.version("zopfli")
    except importlib.metadata.PackageNotFoundError:
        installed = None
    if installed != lock["version"]:
        machine = platform.machine().lower()
        machine = {"amd64": "x86_64", "arm64": "aarch64"}.get(machine, machine)
        target = "darwin" if sys.platform == "darwin" else f"{sys.platform}-{machine}"
        tag = f"cp{sys.version_info.major}{sys.version_info.minor}/{target}"
        entry = lock["wheels"].get(tag) if sys.implementation.name == "cpython" else None
        if entry is None:
            raise RuntimeError(f"当前 Python 平台没有预置 Zopfli 轮子，请安装 zopfli=={lock['version']}：{tag}")
        cache.mkdir(parents=True, exist_ok=True)
        wheel = cache / entry["url"].rsplit("/", 1)[-1]
        if not wheel.is_file() or hashlib.sha256(wheel.read_bytes()).hexdigest() != entry["sha256"]:
            print(f"获取固定版本 Zopfli：{wheel.name}", flush=True)
            with tempfile.NamedTemporaryFile(dir=cache, delete=False) as stream:
                pending = Path(stream.name)
            try:
                # 网络只用于构建依赖；执行之前核对仓库锁定的 SHA-256。
                with urllib.request.urlopen(entry["url"], timeout=60) as response, pending.open("wb") as stream:
                    shutil.copyfileobj(response, stream)
                if hashlib.sha256(pending.read_bytes()).hexdigest() != entry["sha256"]:
                    raise RuntimeError("Zopfli 轮子 SHA-256 校验失败")
                os.replace(pending, wheel)
            finally:
                pending.unlink(missing_ok=True)
        module_dir = work / "zopfli-wheel"
        with zipfile.ZipFile(wheel) as archive:
            archive.extractall(module_dir)
        sys.path.insert(0, str(module_dir))
    import zopfli.gzip
    import zopfli.zlib
    return zopfli.gzip.compress, zopfli.zlib.compress


def original_deflate(stream, info):
    """读取原有 ZIP 压缩码流，Zopfli 未取得收益时直接复用。"""
    stream.seek(info.header_offset)
    header = struct.unpack("<I5H3I2H", stream.read(30))
    if header[0] != 0x04034B50:
        raise RuntimeError(f"无效的 APK 文件头：{info.filename}")
    stream.seek(header[-2] + header[-1], os.SEEK_CUR)
    return stream.read(info.compress_size)


def write_entry(stream, central, info, data, compressed):
    """写入普通 ZIP 本地文件头与中央目录；原对齐填充由 zipalign 重新生成。"""
    name = info.filename.encode("utf-8")
    flags = 0x800 if info.flag_bits & 0x800 or not info.filename.isascii() else 0
    year, month, day, hour, minute, second = info.date_time
    date = (year - 1980) << 9 | month << 5 | day
    time = hour << 11 | minute << 5 | second // 2
    crc = zlib.crc32(data) & 0xFFFFFFFF
    offset = stream.tell()
    version = max(20, info.extract_version)
    stream.write(struct.pack(
        "<I5H3I2H", 0x04034B50, version, flags, info.compress_type, time, date,
        crc, len(compressed), len(data), len(name), 0,
    ))
    stream.write(name)
    stream.write(compressed)
    central.append(struct.pack(
        "<I6H3I5H2I", 0x02014B50, info.create_system << 8 | info.create_version,
        version, flags, info.compress_type, time, date, crc, len(compressed), len(data),
        len(name), 0, len(info.comment), 0, info.internal_attr, info.external_attr, offset,
    ) + name + info.comment)


def repack(source, destination, gzip_compress, zlib_compress):
    """仅改变 Deflate 编码和公共后缀表的 gzip 编码，不改变 Android 资源及 DEX 内容。"""
    deflate_saved = 0
    suffix_saved = 0
    suffix_found = False
    central = []
    with zipfile.ZipFile(source) as archive, source.open("rb") as raw, destination.open("wb") as output:
        if len(set(archive.namelist())) != len(archive.infolist()):
            raise RuntimeError("APK 存在重名条目，拒绝重新打包")
        for info in archive.infolist():
            if V1_SIGNATURE.fullmatch(info.filename):
                continue
            if info.flag_bits & 1 or info.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
                raise RuntimeError(f"不支持的 APK 压缩或加密方式：{info.filename}")
            data = archive.read(info)
            changed = False
            if info.filename == SUFFIX_DATABASE:
                suffix_found = True
                suffixes = gzip.decompress(data)
                optimized = gzip_compress(suffixes, numiterations=10)
                if gzip.decompress(optimized) != suffixes:
                    raise RuntimeError("OkHttp 公共后缀数据发生变化")
                if len(optimized) < len(data):
                    suffix_saved = len(data) - len(optimized)
                    data = optimized
                    changed = True
            if info.compress_type == zipfile.ZIP_STORED:
                # 保持 resources.arsc、基线配置等原本未压缩的条目及读取语义。
                compressed = data
            else:
                compressed = zlib_compress(data, numiterations=5)[2:-4]
                if zlib.decompress(compressed, -15) != data:
                    raise RuntimeError(f"Zopfli 无损压缩校验失败：{info.filename}")
                if not changed and len(compressed) >= info.compress_size:
                    compressed = original_deflate(raw, info)
            if not changed:
                deflate_saved += info.compress_size - len(compressed)
            write_entry(output, central, info, data, compressed)
        if not suffix_found:
            raise RuntimeError("未找到 OkHttp 4.12.0 公共后缀数据，请检查依赖版本")
        directory_offset = output.tell()
        for entry in central:
            output.write(entry)
        directory_size = output.tell() - directory_offset
        output.write(struct.pack(
            "<I4H2IH", 0x06054B50, 0, 0, len(central), len(central),
            directory_size, directory_offset, len(archive.comment),
        ))
        output.write(archive.comment)
    print(f"Zopfli 无损 Deflate 节省：{deflate_saved} 字节；OkHttp gzip 节省：{suffix_saved} 字节", flush=True)


def signature(apksigner, apk, minimum_sdk):
    """使用 SDK 官方工具确认签名证书和签名方案，拒绝改变轮换签名或来源印章。"""
    result = subprocess.run(
        [str(apksigner), "verify", "--verbose", "--print-certs", "--min-sdk-version", str(minimum_sdk), str(apk)],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, check=False,
    )
    if result.returncode != 0:
        raise RuntimeError(f"APK 签名校验失败：{apk.name}\n{result.stdout}")
    certs = re.findall(r"Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]+)", result.stdout)
    schemes = dict(re.findall(r"Verified using v([123]) scheme [^\n]+: (true|false)", result.stdout))
    if len(certs) != 1 or set(schemes) != {"1", "2", "3"} or schemes["2"] != "true":
        raise RuntimeError("标准版签名配置不符合预期，拒绝重新签名")
    if re.search(r"(?:Verified using v3\.1 scheme [^\n]+|Verified for SourceStamp): true", result.stdout):
        raise RuntimeError("检测到轮换签名或来源印章，需要单独维护签名流程")
    return certs[0].lower(), schemes


def verify_contents(source, destination):
    """交付前逐项比较解压数据，唯一允许的内容变化是等价的 OkHttp gzip 码流。"""
    with zipfile.ZipFile(source) as original, zipfile.ZipFile(destination) as optimized:
        before = {i.filename: i for i in original.infolist() if not V1_SIGNATURE.fullmatch(i.filename)}
        after = {i.filename: i for i in optimized.infolist() if not V1_SIGNATURE.fullmatch(i.filename)}
        if before.keys() != after.keys():
            raise RuntimeError("重新打包后的 APK 文件清单发生变化")
        for name, info in before.items():
            a, b = original.read(info), optimized.read(after[name])
            if name == SUFFIX_DATABASE:
                a, b = gzip.decompress(a), gzip.decompress(b)
            if a != b or info.compress_type != after[name].compress_type:
                raise RuntimeError(f"重新打包后的 APK 文件发生非预期变化：{name}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("input-dir", "output-dir", "build-tools", "wheel-cache", "keystore"):
        parser.add_argument(f"--{arg}", type=Path, required=True)
    parser.add_argument("--min-sdk", type=int, required=True)
    parser.add_argument("--key-alias", required=True)
    args = parser.parse_args()
    input_dir, output_dir = args.input_dir.resolve(), args.output_dir.resolve()
    if input_dir == output_dir or input_dir in output_dir.parents or output_dir in input_dir.parents:
        raise RuntimeError("输入及输出制品目录必须相互独立")
    metadata = json.loads((input_dir / "output-metadata.json").read_text(encoding="utf-8"))
    elements = metadata["elements"]
    if len(elements) != 1:
        raise RuntimeError("标准版无损重压仅支持单一通用 APK")
    name = elements[0]["outputFile"]
    if Path(name).name != name or not name.endswith(".apk"):
        raise RuntimeError("无效的标准版 APK 制品名称")
    source = input_dir / name
    suffix = ".bat" if os.name == "nt" else ""
    apksigner = args.build_tools / f"apksigner{suffix}"
    zipalign = args.build_tools / ("zipalign.exe" if os.name == "nt" else "zipalign")
    original_signature = signature(apksigner, source, args.min_sdk)
    schemes = original_signature[1]
    idsig = source.with_name(source.name + ".idsig")
    output_dir.parent.mkdir(parents=True, exist_ok=True)
    # 临时目录与输出同盘，只有内容、签名和对齐全部正确才替换制品。
    with tempfile.TemporaryDirectory(prefix="apk-optimizer-", dir=output_dir.parent, ignore_cleanup_errors=True) as tmp:
        work = Path(tmp)
        gzip_compress, zlib_compress = load_zopfli(args.wheel_cache, work)
        unsigned, aligned, signed = (work / filename for filename in ("unsigned.apk", "aligned.apk", "signed.apk"))
        repack(source, unsigned, gzip_compress, zlib_compress)
        subprocess.run([str(zipalign), "-f", "-P", "16", "4", str(unsigned), str(aligned)], check=True)
        # 仅通过环境变量传递口令，沿用原包启用的签名方案。
        subprocess.run([
            str(apksigner), "sign", "--ks", str(args.keystore), "--ks-key-alias", args.key_alias,
            "--ks-pass", "env:HONGGUOTV_OPTIMIZER_STORE_PASSWORD",
            "--key-pass", "env:HONGGUOTV_OPTIMIZER_KEY_PASSWORD", "--min-sdk-version", str(args.min_sdk),
            "--v1-signing-enabled", schemes["1"], "--v2-signing-enabled", schemes["2"],
            "--v3-signing-enabled", schemes["3"], "--v4-signing-enabled", str(idsig.is_file()).lower(),
            "--out", str(signed), str(aligned),
        ], check=True)
        subprocess.run([str(zipalign), "-c", "-P", "16", "4", str(signed)], check=True)
        if signature(apksigner, signed, args.min_sdk) != original_signature:
            raise RuntimeError("重新签名后的证书或签名方案与原包不一致")
        verify_contents(source, signed)
        staged = work / "output"
        shutil.copytree(input_dir, staged)
        old_size, new_size = source.stat().st_size, signed.stat().st_size
        if new_size < old_size:
            shutil.copy2(signed, staged / name)
            if idsig.is_file():
                shutil.copy2(signed.with_name(signed.name + ".idsig"), staged / idsig.name)
            print(f"标准版无损重压及重新签名：{old_size} -> {new_size} 字节，减少 {old_size - new_size} 字节", flush=True)
        else:
            print("重新签名后的体积没有减少，保留原有正式包", flush=True)
        if output_dir.exists():
            shutil.rmtree(output_dir)
        staged.rename(output_dir)


if __name__ == "__main__":
    main()
