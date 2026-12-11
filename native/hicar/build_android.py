"""Build HSD's HiChain library for Android from pinned, public source."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import urllib.request

ROOT = Path(__file__).resolve().parent
LOCK = json.loads((ROOT / "dependency-lock.json").read_text())


def acquire(name, cache):
    dependency = LOCK[name]
    digest = dependency["archive_sha256"]
    archive = cache / (name + ".archive")
    if not archive.exists():
        url = dependency.get("archive") or (
            dependency["repository"].replace("github.com", "codeload.github.com") +
            "/tar.gz/refs/tags/" + dependency["tag"])
        temporary = archive.with_suffix(".part")
        with urllib.request.urlopen(url, timeout=90) as response, temporary.open("wb") as out:
            shutil.copyfileobj(response, out)
        temporary.replace(archive)
    with archive.open("rb") as source:
        if hashlib.file_digest(source, "sha256").hexdigest() != digest:
            raise RuntimeError(f"{name} archive differs from its pinned SHA-256")
    path = cache / name
    if not path.exists():
        staging = cache / (name + "-staging")
        staging.mkdir(exist_ok=True)
        with tarfile.open(archive) as source:
            source.extractall(staging, filter="data")
        next(staging.iterdir()).rename(path)
        staging.rmdir()
    return path


def build(abi, openssl_target, args, dependencies):
    directory = args.cache / abi
    directory.mkdir(exist_ok=True)
    env = os.environ.copy()
    env["ANDROID_NDK_ROOT"] = str(args.ndk)
    llvm = args.ndk / "toolchains/llvm/prebuilt/linux-x86_64/bin"
    env["PATH"] = str(llvm) + os.pathsep + env["PATH"]

    def run(command, cwd=directory):
        subprocess.run([str(item) for item in command], cwd=cwd, env=env, check=True)

    def cmake(name, source, target, *flags):
        build_dir = directory / name
        run(["cmake", "-G", "Ninja", "-S", source, "-B", build_dir,
             f"-DCMAKE_TOOLCHAIN_FILE={args.ndk}/build/cmake/android.toolchain.cmake",
             f"-DANDROID_ABI={abi}", "-DANDROID_PLATFORM=android-26", "-DCMAKE_BUILD_TYPE=Release",
             "-DCMAKE_POSITION_INDEPENDENT_CODE=ON", *flags])
        run(["cmake", "--build", build_dir, "--target", target, "--parallel", str(args.jobs)])
        return build_dir

    openssl, mbedtls, cjson = (dependencies[name] for name in ("openssl", "mbedtls", "cjson"))
    ssl = directory / "openssl"
    ssl.mkdir(exist_ok=True)
    if not (ssl / "Makefile").exists():
        run(["perl", openssl / "Configure", openssl_target, "-D__ANDROID_API__=26",
             "no-shared", "no-module", "no-tests", "no-asm", "no-apps"], ssl)
    run(["make", f"-j{args.jobs}", "build_generated", "libcrypto.a"], ssl)
    mbed = cmake("mbedtls", mbedtls, "mbedcrypto", "-DENABLE_TESTING=OFF", "-DENABLE_PROGRAMS=OFF")
    cj = cmake("cjson", cjson, "cjson", "-DBUILD_SHARED_LIBS=OFF", "-DENABLE_CJSON_TEST=OFF",
               "-DENABLE_CJSON_UNINSTALL=OFF")
    auth = cmake("auth", ROOT, "hsd_hicar_auth",
                 f"-DCRYPTO_LIB={ssl}/libcrypto.a",
                 f"-DCRYPTO_INCLUDE={ssl}/include;{openssl}/include",
                 f"-DMBEDTLS_INCLUDE={mbedtls}/include",
                 f"-DMBEDCRYPTO_LIB={mbed}/library/libmbedcrypto.a",
                 f"-DCJSON_INCLUDE={cjson}", f"-DCJSON_LIB={cj}/libcjson.a")
    output = args.output / abi
    output.mkdir(parents=True, exist_ok=True)
    run([llvm / "llvm-strip", "--strip-unneeded", "-o", output / "libhsd_hicar_auth.so",
         auth / "libhsd_hicar_auth.so"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ndk", type=Path, required=True)
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--licenses", type=Path, required=True)
    parser.add_argument("--abi", choices=("arm64-v8a", "x86_64"), action="append")
    parser.add_argument("--jobs", type=int, default=2)
    args = parser.parse_args()
    for key in ("ndk", "cache", "output", "licenses"):
        setattr(args, key, getattr(args, key).resolve())
    args.cache.mkdir(parents=True, exist_ok=True)
    args.licenses.mkdir(parents=True, exist_ok=True)
    dependencies = {name: acquire(name, args.cache) for name in ("openssl", "mbedtls", "cjson")}
    for name, source in dependencies.items():
        shutil.copy2(source / ("LICENSE.txt" if name == "openssl" else "LICENSE"),
                     args.licenses / f"{name}-LICENSE.txt")
    for name in ("deviceauth", "huks", "securec"):
        shutil.copy2(ROOT / "sources" / name / "LICENSE", args.licenses / f"{name}-LICENSE.txt")
    shutil.copy2(ROOT.parents[1] / "app/src/main/python/hu_lab/hicar/LICENSE-CarLink",
                 args.licenses / "CarLink-LICENSE.txt")
    shutil.copy2(ROOT / "UPSTREAM-NOTICES.txt", args.licenses)
    shutil.copy2(ROOT / "dependency-lock.json", args.licenses)
    targets = {"arm64-v8a": "android-arm64", "x86_64": "android-x86_64"}
    for abi in args.abi or targets:
        build(abi, targets[abi], args, dependencies)


if __name__ == "__main__":
    main()
