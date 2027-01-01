#!/usr/bin/env python3
"""Regenerates the third-party licenses bundled with Fermata:

    python3 tools/licenses.py

Review the lists and rerun after changing bundled dependencies, plugins or
targets. Requires populated depends/src (including Meson subprojects), Cargo
and network access. No build needed.
"""

import base64
import json
import os
import pathlib
import subprocess
import tempfile
import time
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor

ROOT = pathlib.Path(__file__).resolve().parent.parent
SRC = ROOT / "depends/src"
GST = SRC / "gstreamer/subprojects"
TARGETS = ("x86_64-unknown-linux-gnu", "x86_64-pc-windows-msvc",
           "aarch64-linux-android", "x86_64-linux-android")
ADBLOCK = ROOT / "shared/src/jniMain/rust/adblock"
NATIVE = {
    "whisper.cpp": "whisper.cpp/LICENSE",
    "llama.cpp": "llama.cpp/LICENSE",
    "nlohmann/json": "llama.cpp/licenses/LICENSE-jsonhpp",
    "cpp-httplib (llama.cpp common)": "llama.cpp/vendor/cpp-httplib/LICENSE",
    "CTranslate2": "CTranslate2/LICENSE",
    "spdlog": "spdlog/LICENSE",
    "fmt (spdlog)": "spdlog/include/spdlog/fmt/bundled/fmt.license.rst",
    "cpu_features": "cpu_features/LICENSE",
    "ruy": "ruy/LICENSE",
    "cpuinfo": "cpuinfo/LICENSE",
    "clog (cpuinfo)": "cpuinfo/deps/clog/LICENSE",
    "SentencePiece": "sentencepiece/LICENSE",
    "protobuf-lite (SentencePiece)": "sentencepiece/third_party/protobuf-lite/LICENSE",
    "Abseil (SentencePiece)": "sentencepiece/third_party/absl/LICENSE",
    "Darts-clone (SentencePiece)": "sentencepiece/third_party/darts_clone/LICENSE",
    "Vulkan-Hpp": "Vulkan-Hpp/LICENSE.txt",
    "SPIRV-Headers": "SPIRV-Headers/LICENSE",
    "uBlock Origin": "uBlock/LICENSE.txt",
    "Piper (libpiper)": "piper1-gpl/COPYING",
    "eSpeak NG": "espeak-ng/COPYING espeak-ng/COPYING.APACHE espeak-ng/COPYING.BSD2 espeak-ng/COPYING.UCD",
    "libsmb2": "libsmb2/COPYING",
}
SUBPROJECTS = {
    "GStreamer": "gstreamer/COPYING",
    "gst-plugins-base": "gst-plugins-base/COPYING",
    "gst-plugins-good": "gst-plugins-good/COPYING",
    "gst-plugins-bad": "gst-plugins-bad/COPYING",
    "gst-plugins-ugly": "gst-plugins-ugly/COPYING",
    "gst-libav": "gst-libav/COPYING",
    "gst-plugins-rs": "gst-plugins-rs/LICENSE-MPL-2.0 gst-plugins-rs/LICENSE-MIT gst-plugins-rs/LICENSE-APACHE",
    "FFmpeg": "FFmpeg/COPYING.LGPLv2.1 FFmpeg/LICENSE.md",
    "cairo": "cairo-1.18.4/COPYING cairo-1.18.4/COPYING-LGPL-2.1 cairo-1.18.4/COPYING-MPL-1.1",
    "dav1d": "dav1d-1.4.1/COPYING",
    "Expat": "expat-2.7.5/COPYING",
    "FLAC": "flac-1.5.0/COPYING.Xiph",
    "Fontconfig": "fontconfig-2.15.0/COPYING",
    "FreeType": "freetype-2.14.1/LICENSE.TXT freetype-2.14.1/docs/FTL.TXT",
    "FriBidi": "fribidi-1.0.16/COPYING",
    "GLib": "glib-2.86.3/COPYING",
    "GVDB (GLib)": "glib-2.86.3/subprojects/gvdb/COPYING",
    "glib-networking": "glib-networking-2.80.1/COPYING glib-networking-2.80.1/LICENSE_EXCEPTION",
    "HarfBuzz": "harfbuzz-12.2.0/COPYING",
    "libffi": "libffi-meson-3.2.9999.5/LICENSE",
    "libgudev": "libgudev-238/COPYING",
    "libjpeg-turbo (IJG)": "libjpeg-turbo-3.1.4.1/LICENSE.md libjpeg-turbo-3.1.4.1/README.ijg",
    "libogg": "libogg-1.3.6/COPYING",
    "libpng": "libpng-1.6.58/LICENSE",
    "libpsl": "libpsl-0.21.5/COPYING",
    "libsoup": "libsoup-3.6.5/COPYING",
    "libtheora": "libtheora-1.2.0/COPYING libtheora-1.2.0/LICENSE",
    "libvorbis": "libvorbis-1.3.7/COPYING",
    "libvpx": "vpx/LICENSE vpx/PATENTS",
    "libxml2": "libxml2-2.15.3/Copyright",
    "nghttp2": "nghttp2-1.62.1/COPYING",
    "OpenH264": "openh264-2.6.0/LICENSE",
    "OpenSSL": "openssl-3.0.10/LICENSE.txt",
    "Opus": "opus-1.6.1/COPYING",
    "ORC": "orc/COPYING",
    "Pango": "pango-1.56.4/COPYING",
    "PCRE2": "pcre2-10.47/LICENCE.md",
    "pixman": "pixman-0.46.4/COPYING",
    "proxy-libintl": "proxy-libintl-0.5/COPYING",
    "zlib": "zlib-1.3.2/LICENSE",
}
APACHE = ("Kotlin", "kotlinx.atomicfu", "kotlinx.coroutines", "kotlinx.datetime", "kotlinx.io",
          "kotlinx.serialization", "Ktor", "Compose Multiplatform", "Skiko", "AndroidX", "Media3",
          "Material icons", "Okio", "AndroidHiddenApiBypass", "Guava", "JSpecify",
          "JetBrains annotations", "JBR API", "PIEX (Skia)")
WEB = {
    "bshoshany/thread-pool/v5.1.0/LICENSE.txt": "BS::thread_pool",
    "microsoft/DirectX-Headers/v1.619.1/LICENSE": "DirectX-Headers",
    "microsoft/DirectXMath/feb2024/LICENSE": "DirectXMath",
    "JetBrains/kotlin/v2.5.0/license/NOTICE.txt": "Kotlin",
    "qos-ch/slf4j/v_2.0.20/LICENSE.txt": "SLF4J",
    "JetBrains/skia/m156-6416302ae5/LICENSE": "Skia",
    "unicode-org/icu/release-78.2/LICENSE": "ICU (Skia)",
    "webmproject/libwebp/845d5476a866141ba35ac133f856fa62f0b7445f/COPYING": "libwebp (Skia)",
    "webmproject/libwebp/845d5476a866141ba35ac133f856fa62f0b7445f/PATENTS": "libwebp (Skia)",
    "google/wuffs-mirror-release-c/e3f919ccfe3ef542cfc983a82146070258fb57f8/LICENSE": "Wuffs (Skia)",
    "GPUOpen-LibrariesAndSDKs/VulkanMemoryAllocator/eb744ea7a2b17040121b4bbb4d6f9e8a77e3cae7/LICENSE.txt":
        "Vulkan Memory Allocator (Skia)",
    "GPUOpen-LibrariesAndSDKs/D3D12MemoryAllocator/169895d529dfce00390a20e69c2f516066fe7a3b/LICENSE.txt":
        "D3D12 Memory Allocator (Skia)",
    "tukaani-project/xz-java/v1.12/COPYING": "XZ for Java",
    "sqlite/sqlite/version-3.53.1/LICENSE.md": "SQLite (AndroidX and libsoup)",
    "llvm/llvm-project/llvmorg-21.1.8/libcxx/LICENSE.TXT": "LLVM libc++ (Android NDK)",
    "rust-lang/rust/1.94.0/LICENSE-MIT": "Rust standard library",
    "rust-lang/rust/1.94.0/LICENSE-APACHE": "Rust standard library",
    "JetBrains/jcef/9df0879ddc3d775be97eb5bcc5cc834985a7e7e6/LICENSE.txt": "JCEF",
    "chromiumembedded/cef/0b90c4d83ffa46c74dade86a4b1c8e89f057978f/LICENSE.txt": "CEF",
    "JogAmp/jogl/81433daefcba76fe56d19fa008c675e9d2cc44b4/LICENSE.txt": "JOGL",
    "JogAmp/gluegen/0e7903556908438018a00f71c74c200b58776af4/LICENSE.txt": "GlueGen",
    "apache/thrift/3482c733b8bc7be173087582912c1974cfd48080/LICENSE": "Apache Thrift",
    "apache/thrift/3482c733b8bc7be173087582912c1974cfd48080/NOTICE": "Apache Thrift",
    "snakers4/silero-vad/446da2ad95fc90d67a3b12e12ea3f5410b9b3ec4/LICENSE": "Silero VAD",
    "microsoft/onnxruntime/v1.31.1/LICENSE": "ONNX Runtime 1.31.1",
    "microsoft/onnxruntime/v1.31.1/ThirdPartyNotices.txt": "ONNX Runtime 1.31.1",
}

DNG = ("https://android.googlesource.com/platform/external/dng_sdk/+/"
       "dbe0a676450d9b8c71bf00688bb306409b779e90/LICENSE?format=TEXT")


def download(path):
    url = urllib.parse.urljoin("https://raw.githubusercontent.com/", path)
    for attempt in range(3):
        try:
            with urllib.request.urlopen(url, timeout=60) as response:
                return response.read().decode("utf-8")
        except OSError as error:
            if attempt == 2:
                raise RuntimeError(url) from error
            time.sleep(2 ** attempt)


def crates(directory, packages):
    with tempfile.TemporaryDirectory() as target:
        def cargo(command, *args):
            return subprocess.check_output(
                ["cargo", command, "--locked", *args], cwd=directory,
                env=dict(os.environ, CARGO_TARGET_DIR=target), encoding="utf-8")

        # Metadata alone includes build, dev and inactive optional dependencies.
        selected = set()
        for triple in TARGETS:
            tree = cargo("tree", "--target", triple, "-e", "normal", "--prefix", "none", *packages)
            for line in tree.splitlines():
                if not line:
                    continue
                name, version, *_ = line.split()
                selected.add((name, version[1:]))
        metadata = json.loads(cargo("metadata", "--format-version", "1"))
        index = {(p["name"], p["version"]): p for p in metadata["packages"]}
        for key in sorted(selected):
            if key[0] != "fermata_adblock":
                yield index[key]


def main():
    entries = {}
    gpl = (ROOT / "LICENSE").read_text(encoding="utf-8").split()

    def add(name, text):
        text = text.replace("\ufeff", "")
        text = "\n".join(line.rstrip() for line in text.splitlines()).strip()
        if not text:
            raise ValueError(f"Empty license: {name}")
        words = text.split()
        if words == gpl:
            text = "See the GNU General Public License v3 above."
        entries.setdefault(" ".join(words), (set(), text))[0].add(name)

    for base, files in ((SRC, NATIVE), (GST, SUBPROJECTS)):
        for name, paths in files.items():
            for path in paths.split():
                add(name, (base / path).read_text(encoding="utf-8"))

    for name, path in (
        ("OpenGL headers", "gl-headers/glext/GL/glext.h"),
        ("OpenGL headers", "gl-headers/wglext/GL/wglext.h"),
        ("Khronos platform headers", "gl-headers/khrplatform/KHR/khrplatform.h"),
        ("NVIDIA codec headers", "gst-plugins-bad/sys/nvcodec/nvEncodeAPI.h"),
        ("NVIDIA codec headers", "gst-plugins-bad/sys/nvcodec/cuviddec.h"),
        ("NVIDIA codec headers", "gst-plugins-bad/sys/nvcodec/nvcuvid.h"),
        ("libjpeg-turbo", "libjpeg-turbo-3.1.4.1/src/turbojpeg.h"),
    ):
        header = (GST / path).read_text(encoding="utf-8")
        start = header.index("Copyright")
        text = header[start:header.index("*/", start)]
        add(name, "\n".join(line.lstrip(" *") for line in text.splitlines()))

    add("FreeType", "Portions of this software are copyright The FreeType Project "
                    "(https://freetype.org). All rights reserved.")
    add("libjpeg-turbo (IJG)", "This software is based in part on the work of the Independent JPEG Group.")
    apache = (GST / "gst-plugins-rs/LICENSE-APACHE").read_text(encoding="utf-8")
    mit = download("spdx/license-list-data/v3.26.0/text/MIT.txt")
    for name in APACHE:
        add(name, apache)

    plugins = ["-p", "gst-plugin-dav1d", "-p", "gst-plugin-isobmff", "-p", "gst-plugin-hlssink3"]
    for directory, packages in ((ADBLOCK, []), (GST / "gst-plugins-rs", plugins)):
        for crate in crates(directory, packages):
            name = f'{crate["name"]} {crate["version"]}'
            root = pathlib.Path(crate["manifest_path"]).parent
            files = sorted(p for p in root.iterdir() if p.is_file() and
                           p.name.upper().startswith(("LICENSE", "COPYING", "UNLICENSE", "NOTICE", "COPYRIGHT")))
            if crate["name"] == "regex-syntax":
                files.append(root / "src/unicode_tables/LICENSE-UNICODE")
            if name in ("cesu8 1.1.0", "flatbuffers 25.12.19", "jni-sys-macros 0.4.1", "seahash 4.1.0"):
                authors = ", ".join(crate["authors"])
                license = crate["license"]
                add(name, f"Authors: {authors}\nSPDX: {license}")
                if "MIT" in license:
                    add(name, mit)
                if "Apache-2.0" in license:
                    add(name, apache)
            elif not any(p.name.upper().startswith(("LICENSE", "COPYING", "UNLICENSE")) for p in files):
                raise ValueError(f"Missing license: {name}")
            for path in files:
                add(name, path.read_text(encoding="utf-8"))

    with ThreadPoolExecutor(6) as pool:
        for name, text in zip(WEB.values(), pool.map(download, WEB)):
            add(name, text)
    add("Adobe DNG SDK (Skia)", base64.b64decode(download(DNG)).decode("utf-8"))

    separator = "=" * 72
    blocks = []
    for names, text in entries.values():
        title = "\n".join(sorted(names))
        blocks.append(f"{separator}\n{title}\n{separator}\n{text}\n")
    output = "\n".join(sorted(blocks))
    (ROOT / "THIRD_PARTY_LICENSES.txt").write_bytes(output.encode("utf-8"))
    print(f"{len(blocks)} entries")


if __name__ == "__main__":
    main()
