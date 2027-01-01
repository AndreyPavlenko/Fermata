"""Run from Linux: python3 tools/parakeet_bench.py {linux,android} MODEL_DIR.

Download the four files below from the pinned revision into MODEL_DIR first.
Android needs ANDROID_NDK_HOME and an authorized arm64 device on adb.
"""

import argparse
import hashlib
import os
import subprocess
import tempfile
import wave
from array import array
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ORT = ROOT / 'depends/install/onnxruntime'
# https://huggingface.co/istupakov/parakeet-tdt-0.6b-v3-onnx/tree/12905fe4f1766394867ef901b8ef4673a1f4fe2b
FILES = {
    'nemo128.onnx': (138778, '52a876971ab68a567d3654ae5790234601146ca2808381204e00fdc5b99a3c07'),
    'encoder-model.int8.onnx': (636386400, 'e8d4ad9e39f32d3fa75d7b688bd125fb9e4e471f84ef633254d8407982c80642'),
    'decoder_joint-model.int8.onnx': (30045854, 'f47653b884df8e3ff8fb8153140398c2e3cbc76ef90d1265e2051041e6822c2c'),
    'vocab.txt': (93939, 'd58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d'),
}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('platform', choices=['linux', 'android'])
    parser.add_argument('models', type=Path)
    args = parser.parse_args()
    android = args.platform == 'android'
    for name, (size, digest) in FILES.items():
        path = args.models / name
        sha = hashlib.sha256()
        with path.open('rb') as f:
            while chunk := f.read(1024 * 1024):
                sha.update(chunk)
        if path.stat().st_size != size or sha.hexdigest() != digest:
            raise SystemExit(f'Wrong Parakeet revision: {path}')

    if android:
        ndk = Path(os.environ['ANDROID_NDK_HOME'])
        compiler = ndk / 'toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang++'
        ort = ORT / 'android'
        lib = ort / 'jni/arm64-v8a/libonnxruntime.so'
        flags = ['-static-libstdc++']
    else:
        compiler = 'c++'
        ort = ORT / 'linux-x64'
        lib = ort / 'lib/libonnxruntime.so.1'
        flags = [f'-Wl,-rpath,{lib.parent}']

    with tempfile.TemporaryDirectory() as tmp:
        exe = Path(tmp) / 'bench'
        subprocess.run([compiler, '-std=c++20', '-O3', '-pthread', '-I', ort / 'include',
                        Path(__file__).with_suffix('.cpp'), lib, *flags, '-o', exe], check=True)
        with wave.open(str(ROOT / 'depends/src/whisper.cpp/samples/jfk.wav')) as wav:
            if (wav.getframerate(), wav.getnchannels(), wav.getsampwidth()) != (16000, 1, 2):
                raise SystemExit('Expected 16 kHz mono PCM16')
            speech = array('f', (x / 32768 for x in array('h', wav.readframes(wav.getnframes()))))
        samples = Path(tmp) / 'speech.f32'
        samples.write_bytes((speech * (1 + 28 * 16000 // len(speech)))[:28 * 16000].tobytes())
        if not android:
            for name in FILES:
                (Path(tmp) / name).symlink_to((args.models / name).resolve())
            subprocess.run([exe], cwd=tmp, check=True)
            return

        abi = subprocess.check_output(['adb', 'shell', 'getprop', 'ro.product.cpu.abi'], text=True).strip()
        if abi != 'arm64-v8a':
            raise SystemExit(f'Expected arm64-v8a, got {abi}')
        remote = f'/data/local/tmp/parakeet-{Path(tmp).name}'
        subprocess.run(['adb', 'shell', 'mkdir', remote], check=True)
        try:
            subprocess.run(['adb', 'push', exe, lib, samples, *(args.models / f for f in FILES), remote], check=True)
            subprocess.run(['adb', 'shell', f'cd {remote} && chmod 700 bench && LD_LIBRARY_PATH=. ./bench'], check=True)
        finally:
            subprocess.run(['adb', 'shell', 'rm', '-rf', remote], check=False)


if __name__ == '__main__':
    main()
