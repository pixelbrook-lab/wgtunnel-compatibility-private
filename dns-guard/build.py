import glob, hashlib, os, shutil, subprocess, sys, zipfile

ROOT = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(ROOT, 'src', 'wg_dnsproxyd.c')
MOD = os.path.join(ROOT, 'module')
OUT_DIR = os.path.join(ROOT, 'dist')
BIN_DST = os.path.join(MOD, 'bin', 'wg-dnsproxyd')

def find_clang():
    if os.environ.get('ANDROID_ARM64_CLANG'):
        return os.environ['ANDROID_ARM64_CLANG']
    for env_key in ('ANDROID_NDK_HOME', 'ANDROID_NDK_ROOT', 'ANDROID_HOME', 'ANDROID_SDK_ROOT'):
        base = os.environ.get(env_key, '')
        if not base:
            continue
        for pat in (
            os.path.join(base, 'toolchains', 'llvm', 'prebuilt', '*', 'bin', 'aarch64-linux-android31-clang*'),
            os.path.join(base, 'ndk', '*', 'toolchains', 'llvm', 'prebuilt', '*', 'bin', 'aarch64-linux-android31-clang*'),
        ):
            hits = sorted(glob.glob(pat))
            if hits:
                return hits[-1]
    c = shutil.which('aarch64-linux-android31-clang')
    if c:
        return c
    sys.exit('ERROR: set ANDROID_ARM64_CLANG or ANDROID_NDK_HOME before building.')

CLANG = find_clang()

os.makedirs(os.path.dirname(BIN_DST), exist_ok=True)
os.makedirs(OUT_DIR, exist_ok=True)

cmd = [CLANG, '-std=c11', '-O2', '-Wall', '-Wextra', '-Werror', '-fPIE', '-pie', SRC, '-o', BIN_DST]
print('Compiling:', ' '.join(cmd))
subprocess.run(cmd, check=True)

# Strip binary if llvm-strip exists alongside clang (Windows / Linux / macOS)
for strip_name in ('llvm-strip.exe', 'llvm-strip'):
    strip = os.path.join(os.path.dirname(CLANG), strip_name)
    if os.path.exists(strip):
        subprocess.run([strip, BIN_DST], check=True)
        break

zip_path = os.path.join(OUT_DIR, 'wg-dns-guard-v1.0.0-arm64.zip')
with zipfile.ZipFile(zip_path, 'w', compression=zipfile.ZIP_DEFLATED) as zf:
    for base, _, files in os.walk(MOD):
        for fn in sorted(files):
            full = os.path.join(base, fn)
            rel = os.path.relpath(full, MOD).replace('\\', '/')
            data = open(full, 'rb').read()
            if rel.endswith(('.sh', '.prop', '.rule', '.example')):
                data = data.replace(b'\r\n', b'\n')
            zi = zipfile.ZipInfo(rel)
            zi.compress_type = zipfile.ZIP_DEFLATED
            # Set executable mode for scripts and binary
            if rel.endswith('.sh') or rel.startswith('bin/'):
                zi.external_attr = 0o100755 << 16
            else:
                zi.external_attr = 0o100644 << 16
            zf.writestr(zi, data)

sha_bin = hashlib.sha256(open(BIN_DST, 'rb').read()).hexdigest()
sha_zip = hashlib.sha256(open(zip_path, 'rb').read()).hexdigest()
with open(os.path.join(OUT_DIR, 'SHA256SUMS.txt'), 'w', encoding='utf-8', newline='\n') as f:
    f.write(f'{sha_zip}  wg-dns-guard-v1.0.0-arm64.zip\n')
    f.write(f'{sha_bin}  bin/wg-dnsproxyd\n')

print(f'OK bin={os.path.getsize(BIN_DST)} bytes sha256={sha_bin}')
print(f'OK zip={zip_path} ({os.path.getsize(zip_path)} bytes) sha256={sha_zip}')
