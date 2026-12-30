#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
AND="$ROOT/android"
SDK_JAR="$ROOT/sdk/android-34.jar"
BUILD="$ROOT/build"
DIST="$ROOT/dist"
KEYSTORE="$ROOT/sdk/aurawave.keystore"

if [ ! -f "$SDK_JAR" ]; then
  echo "Falta $SDK_JAR"
  exit 1
fi

rm -rf "$BUILD"
mkdir -p "$BUILD/res_compiled" "$BUILD/gen" "$BUILD/classes" "$BUILD/dex" "$DIST"

echo "[1/6] Compilando recursos con aapt2..."
aapt2 compile --dir "$AND/res" -o "$BUILD/res_compiled/res.zip"

echo "[2/6] Enlazando manifiesto, recursos y assets..."
aapt2 link \
  -I "$SDK_JAR" \
  --manifest "$AND/AndroidManifest.xml" \
  -A "$AND/assets" \
  --java "$BUILD/gen" \
  -o "$BUILD/unsigned.apk" \
  "$BUILD/res_compiled/res.zip"

echo "[3/6] Compilando código Java nativo..."
javac -source 11 -target 11 \
  -classpath "$SDK_JAR" \
  -d "$BUILD/classes" \
  "$BUILD/gen/com/aurawave/music/R.java" \
  "$AND/src/com/aurawave/music/ApkFileProvider.java" \
  "$AND/src/com/aurawave/music/EmbeddedServer.java" \
  "$AND/src/com/aurawave/music/YouTubeNativeEngine.java" \
  "$AND/src/com/aurawave/music/QuickPlayTileService.java" \
  "$AND/src/com/aurawave/music/MediaButtonReceiver.java" \
  "$AND/src/com/aurawave/music/MusicService.java" \
  "$AND/src/com/aurawave/music/MainActivity.java"

echo "[4/6] Convirtiendo bytecode a DEX con d8..."
d8 --lib "$SDK_JAR" --min-api 24 --output "$BUILD/dex" $(find "$BUILD/classes" -name "*.class")

echo "[5/6] Empaquetando classes.dex y alineando a 4 bytes..."
python3 - "$BUILD/unsigned.apk" "$BUILD/dex/classes.dex" "$BUILD/aligned.apk" <<'PY'
import sys, zipfile

src_apk, dex_path, out_apk = sys.argv[1], sys.argv[2], sys.argv[3]

with zipfile.ZipFile(src_apk, 'r') as zin, zipfile.ZipFile(out_apk, 'w') as zout:
    for item in zin.infolist():
        data = zin.read(item.filename)
        # Keep resources.arsc uncompressed for Android 11+ compatibility
        if item.filename == 'resources.arsc':
            zi = zipfile.ZipInfo(item.filename)
            zi.compress_type = zipfile.ZIP_STORED
            # Compute 4-byte alignment padding via extra field
            header_len = 30 + len(item.filename.encode('utf-8'))
            pos = zout.fp.tell() + header_len
            pad = (4 - (pos % 4)) % 4
            if pad:
                zi.extra = b'\x00' * pad
            zout.writestr(zi, data)
        else:
            zi = zipfile.ZipInfo(item.filename)
            zi.compress_type = item.compress_type
            zout.writestr(zi, data)
    with open(dex_path, 'rb') as df:
        zi = zipfile.ZipInfo('classes.dex')
        zi.compress_type = zipfile.ZIP_DEFLATED
        zout.writestr(zi, df.read())
PY

echo "[6/6] Firmando APK con apksigner..."
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -alias aurawave \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass aurawave123 -keypass aurawave123 \
    -dname "CN=AuraWave, OU=Music, O=AuraWave, L=Local, S=Local, C=DO"
fi

apksigner sign \
  --ks "$KEYSTORE" \
  --ks-key-alias aurawave \
  --ks-pass pass:aurawave123 \
  --key-pass pass:aurawave123 \
  --out "$DIST/AuraWaveMusic.apk" \
  "$BUILD/aligned.apk"

apksigner verify --verbose "$DIST/AuraWaveMusic.apk"

if [ -d "/storage/emulated/0/Download" ]; then
  cp "$DIST/AuraWaveMusic.apk" "/storage/emulated/0/Download/AuraWaveMusic.apk"
  echo "Copiado a /storage/emulated/0/Download/AuraWaveMusic.apk"
fi

ls -lh "$DIST/AuraWaveMusic.apk"
echo "¡APK COMPILADO Y FIRMADO EXITOSAMENTE!"
