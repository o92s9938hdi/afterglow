"""Install the pinned Android native core. Optional argument: path to the universal APK."""
import hashlib
from pathlib import Path
import sys
import tempfile
import urllib.request
import zipfile
import shutil

TAG = 'v0.8.0-beta.12'
URL = f'https://github.com/kushiemoon-dev/flacidal-mobile/releases/download/{TAG}/FLACidal-{TAG}-universal.apk'
SHA = '1c5a40bab124fd47a15fd2a6408118e17efbeed56553654397b53f1d8870e3d2'
ROOT = Path(__file__).resolve().parents[1] / 'app/src/main/jniLibs'

with tempfile.TemporaryDirectory() as tmp:
    if len(sys.argv) == 2:
        apk = Path(sys.argv[1])
    else:
        apk = Path(tmp) / 'release.apk'
        with urllib.request.urlopen(URL, timeout=90) as src, apk.open('wb') as dst:
            shutil.copyfileobj(src, dst)
    if hashlib.sha256(apk.read_bytes()).hexdigest() != SHA:
        sys.exit('Unexpected universal APK SHA-256. Nothing installed.')
    with zipfile.ZipFile(apk) as archive:
        for abi in ('arm64-v8a', 'armeabi-v7a', 'x86_64'):
            data = archive.read(f'lib/{abi}/libflacidal.so')
            target = ROOT / abi / 'libflacidal.so'
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
            print(abi, hashlib.sha256(data).hexdigest())
