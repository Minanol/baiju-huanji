#!/bin/bash
# 白驹换机 · 无 Gradle 构建脚本：aapt2 -> javac -> d8 -> zipalign -> apksigner
# 环境要求：JDK 17、Android SDK build-tools（含 aapt2 / zipalign / d8.jar / apksigner.jar）、android-34 android.jar
# 可用环境变量覆盖：JAVA_HOME、ANDROID_BUILD_TOOLS、ANDROID_JAR
set -e
PROJ="$(cd "$(dirname "$0")" && pwd -W)"
PARENT="$(cd "$PROJ/.." && pwd -W)"
BT="${ANDROID_BUILD_TOOLS:-$PARENT/tools/sdk/android-14}"
AJAR="${ANDROID_JAR:-$PARENT/tools/sdk/android-34/android.jar}"
if [ -z "$JAVA_HOME" ] && [ -x "$PARENT/tools/jdk17/jdk-17.0.21.1+2/bin/java" ]; then
  export JAVA_HOME="$PARENT/tools/jdk17/jdk-17.0.21.1+2"
fi
if [ -n "$JAVA_HOME" ]; then
  JAVA="$JAVA_HOME/bin/java"
  JAVAC="$JAVA_HOME/bin/javac"
  JAR="$JAVA_HOME/bin/jar"
  KEYTOOL="$JAVA_HOME/bin/keytool"
else
  JAVA="java"; JAVAC="javac"; JAR="jar"; KEYTOOL="keytool"
fi
VERSION="1.20"
NAME="BaijuHuanji"

cd "$PROJ"
rm -rf out/classes out/dex out/gen out/res.zip out/*.apk
mkdir -p out/classes out/dex gen

echo "[1/6] aapt2 compile"
"$BT/aapt2.exe" compile --dir res -o out/res.zip

echo "[2/6] aapt2 link"
"$BT/aapt2.exe" link -o out/base.apk -I "$AJAR" --manifest AndroidManifest.xml -R out/res.zip \
  --java gen --auto-add-overlay --min-sdk-version 24 --target-sdk-version 34 \
  --version-code 21 --version-name "$VERSION"

echo "[3/6] javac"
find src gen -name "*.java" > out/sources.txt
"$JAVAC" -source 8 -target 8 -bootclasspath "$AJAR;$BT/core-lambda-stubs.jar" -classpath "$AJAR" -encoding UTF-8 -nowarn \
  -d out/classes @out/sources.txt

echo "[4/6] d8"
"$JAR" cf out/classes.jar -C out/classes .
"$JAVA" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --release --lib "$AJAR" --min-api 24 \
  --output out/dex out/classes.jar

echo "[5/6] package + zipalign"
python - <<'PY'
import zipfile, shutil
shutil.copyfile('out/base.apk', 'out/unaligned.apk')
with zipfile.ZipFile('out/unaligned.apk', 'a', zipfile.ZIP_DEFLATED) as z:
    z.write('out/dex/classes.dex', 'classes.dex')
PY
"$BT/zipalign.exe" -f 4 out/unaligned.apk out/aligned.apk

echo "[6/6] sign"
if [ ! -f keystore.jks ]; then
  "$KEYTOOL" -genkeypair -keystore keystore.jks -storepass android -keypass android -alias app \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Baiju, O=Minanol, C=CN" >/dev/null 2>&1
fi
mkdir -p dist
"$JAVA" -jar "$BT/lib/apksigner.jar" sign --ks keystore.jks --ks-pass pass:android --key-pass pass:android \
  --out "dist/$NAME-v$VERSION.apk" out/aligned.apk
"$JAVA" -jar "$BT/lib/apksigner.jar" verify --print-certs "dist/$NAME-v$VERSION.apk" | head -4
ls -l "dist/$NAME-v$VERSION.apk"
