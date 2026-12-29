"""用仓库锁定的 FFmpeg 头文件、SoundTouch 和 NDK r21e 重建 32 位点播内核。"""
import argparse
import hashlib
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
SOURCES = {
    "ff-full.tar.gz": "58f01eaa93c91db3ed42a687f2489dcd937ecd0f443c261fb976fac30d114ad9",
    "sound.tar.gz": "a8850dd7e1465681b55b2ab12fe86d593b6a9198e77b08bb99b6ec58d5f64a44",
}
TARGETS = {
    "armeabi-v7a": ["--target=armv7a-linux-androideabi19", "-mfpu=vfpv3-d16", "-mthumb"],
    "x86": ["--target=i686-linux-android19"],
}


def extract(archives, work):
    for name, digest in SOURCES.items():
        path = archives / name
        if hashlib.sha256(path.read_bytes()).hexdigest() != digest:
            raise SystemExit(f"归档校验失败 {name}")
        with tarfile.open(path, "r:gz") as source:
            files = (entry for entry in source if entry.isfile())
            source.extractall(work, members=files, filter="data")
    config = work / "libavutil/avconfig.h"
    config.parent.mkdir()
    config.write_text("#define AV_HAVE_BIGENDIAN 0\n#define AV_HAVE_FAST_UNALIGNED 1\n",
                      encoding="utf-8")


def build(ndk, abi, work):
    host = {"win32": "windows-x86_64", "linux": "linux-x86_64", "darwin": "darwin-x86_64"}
    llvm = ndk / "toolchains/llvm/prebuilt" / host[sys.platform]
    suffix = ".exe" if sys.platform == "win32" else ""
    ff = work / "FFmpeg-ff3.4-ijk0.8.7-20180103-001"
    sound = work / "soundtouch-ijk-r0.1.2-dev"
    sources = [HERE / "player.cpp", HERE / "video.cpp", HERE / "audio.cpp"]
    for line in (sound / "Android.mk").read_text(encoding="utf-8").splitlines():
        if line.startswith("LOCAL_SRC_FILES += source/SoundTouch/"):
            sources.append(sound / line.split()[-1])
    result = work / "libwatchplayer.so"
    subprocess.run([
        llvm / ("bin/clang++" + suffix), *TARGETS[abi], "--sysroot=" + str(llvm / "sysroot"),
        "-std=c++17", "-DANDROID", "-DNDEBUG", "-DSOUNDTOUCH_DISABLE_X86_OPTIMIZATIONS",
        "-fPIC", "-fno-exceptions", "-fno-rtti", "-fvisibility=hidden", "-fvisibility-inlines-hidden",
        "-O2", "-ffunction-sections", "-fdata-sections", "-fstack-protector-strong",
        "-I" + str(work), "-I" + str(ff), "-I" + str(sound / "include"),
        *sources, "-shared", "-static-libstdc++", "-fuse-ld=lld",
        "-Wl,--gc-sections,--no-undefined,--exclude-libs,ALL,-soname,libwatchplayer.so",
        "-Wl,-z,relro,-z,now,--build-id=sha1,--hash-style=both",
        "-L" + str(ROOT / "app/libs" / abi), "-lijkffmpeg", "-landroid", "-lm", "-latomic",
        "-o", result,
    ], check=True)
    subprocess.run([llvm / ("bin/llvm-strip" + suffix), "--strip-unneeded", result], check=True)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ndk", type=Path, required=True)
    parser.add_argument("--sources", type=Path, required=True)
    parser.add_argument("--install", action="store_true", help="验证通过后写入 app/libs")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="watch-") as directory:
        work = Path(directory)
        extract(args.sources, work)
        products = {}
        for abi in TARGETS:
            binary = build(args.ndk.resolve(), abi, work)
            dest = ROOT / "outputs/watch-player" / abi / binary.name
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(binary, dest)
            products[abi] = dest
            print(abi, hashlib.sha256(dest.read_bytes()).hexdigest(), dest.stat().st_size)
        if args.install:
            for abi, binary in products.items():
                shutil.copyfile(binary, ROOT / "app/libs" / abi / binary.name)


if __name__ == "__main__":
    main()
