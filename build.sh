#!/usr/bin/env bash
# 不依赖 Gradle 的构建脚本：aapt2 -> javac -> d8 -> zipalign -> apksigner
set -euo pipefail
cd "$(dirname "$0")"

JDK="D:/Android studio/jbr"
SDK="D:/AndroidSDK"
BT="$SDK/build-tools/36.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
JAVA="$JDK/bin/java.exe"
JAVAC="$JDK/bin/javac.exe"
KEYTOOL="$JDK/bin/keytool.exe"

rm -rf build
mkdir -p build/flat build/classes build/stub build/dex build/gen
# 签名文件必须放在 build/ 外面！build/ 每次 rm -rf，签名放里面等于每次重新生成密钥，
# 覆盖安装会直接 INSTALL_FAILED_UPDATE_INCOMPATIBLE 失败，看起来就是「装了但什么都没变」。
KS_DIR="keystore"
KS="$KS_DIR/enh.jks"
mkdir -p "$KS_DIR"

# ---- 版本号：每次构建自动递增，方便确认装的是哪一版 ----
python - <<'PY'
import datetime, os, re
now = datetime.datetime.now()
# 同一天多次构建 versionCode 必须不同，否则部分安装器会当成「同版本」跳过安装。
# yymmdd * 1000 + 当天第几分钟 → 261128000 ~ 261129439，int 放得下且单调递增。
version_code = int(now.strftime("%y%m%d")) * 1000 + now.hour * 60 + now.minute
version_name = "1.1." + now.strftime("%m%d-%H%M")  # 1.1.1128-1905

src = open('AndroidManifest.xml', encoding='utf-8').read()
src = re.sub(r'android:versionCode="\d+"', 'android:versionCode="%d"' % version_code, src)
src = re.sub(r'android:versionName="[^"]*"', 'android:versionName="%s"' % version_name, src)
os.makedirs('build', exist_ok=True)
open('build/AndroidManifest.xml', 'w', encoding='utf-8').write(src)

os.makedirs('build/gen/com/zyb/padtoolbox', exist_ok=True)
with open('build/gen/com/zyb/padtoolbox/BuildInfo.java', 'w', encoding='utf-8') as f:
    f.write('/* SPDX-License-Identifier: GPL-3.0-or-later */\n')
    f.write('package com.zyb.padtoolbox;\n\n')
    f.write('/** 构建时自动生成，不要手改。 */\n')
    f.write('public final class BuildInfo {\n')
    f.write('    public static final int VERSION_CODE = %d;\n' % version_code)
    f.write('    public static final String VERSION = "%s";\n' % version_name)
    f.write('    private BuildInfo() {\n    }\n}\n')
print("[0/6] version %s (%d)" % (version_name, version_code))
# 把版本号交给 shell，产物文件名带上它，多个包放一起也能一眼区分
open('build/version.txt', 'w', encoding='utf-8').write(version_name)
PY

VER="$(cat build/version.txt)"
echo "      artifact -> Pad-Tool-Box-${VER}.apk"

echo "[1/6] aapt2 compile"
"$BT/aapt2.exe" compile --dir res -o build/flat/res.zip

echo "[2/6] aapt2 link"
# --java 让 aapt2 生成 R.java：竖屏设置页要 inflate 布局，必须有 R 才能引用
"$BT/aapt2.exe" link -o build/base.apk -I "$ANDROID_JAR" \
  --manifest build/AndroidManifest.xml -R build/flat/res.zip \
  -A assets --java build/gen --min-sdk-version 31 --target-sdk-version 31 --auto-add-overlay

echo "[3/6] javac xposed stubs"
# libxposed 的 XposedModuleInterface 引用了 ApplicationInfo / AppComponentFactory，
# XposedBridge 里也留了 android.util.Log 兜底 —— stub 必须能看见 android.jar。
"$JAVAC" -encoding UTF-8 -source 8 -target 8 -nowarn \
  -bootclasspath "$ANDROID_JAR" -d build/stub \
  $(find xposed-stub -name "*.java")

echo "[4/6] javac module"
"$JAVAC" -encoding UTF-8 -source 8 -target 8 -nowarn \
  -bootclasspath "$ANDROID_JAR" -classpath build/stub \
  -d build/classes $(find src build/gen -name "*.java")

echo "[5/6] r8 (shrink + obfuscate)"
# 把 stub 打成 jar，只作为 R8 的 --lib（库），不会被打进 dex
(cd build/stub && "$JDK/bin/jar.exe" cf ../xposed-stub.jar .)
# 用 R8 而不是 D8：D8 只做 dex 转换，类名方法名原样保留，jadx 打开一览无余。
# --pg-map-output 留下混淆映射表，万一线上报错要靠它还原堆栈。
# -Xmx1g：这台机器页面文件小，R8 默认堆会直接 OutOfMemory（page file too small）
"$JAVA" -Xmx1024m -cp "$BT/lib/d8.jar" com.android.tools.r8.R8 --release --min-api 31 \
  --lib "$ANDROID_JAR" --lib build/xposed-stub.jar \
  --pg-conf proguard-rules.pro \
  --pg-map-output build/mapping.txt \
  --output build/dex $(find build/classes -name "*.class")

python - <<'PY'
import os, shutil, zipfile
shutil.copyfile('build/base.apk', 'build/unsigned.apk')
with zipfile.ZipFile('build/unsigned.apk', 'a', zipfile.ZIP_DEFLATED) as z:
    z.write('build/dex/classes.dex', 'classes.dex')
    # libxposed 的模块声明必须原样躺在 META-INF/xposed/ 下：
    #   java_init.list  入口类名
    #   module.prop     api 版本 / 作用域模式
    #   scope.list      推荐作用域
    # 这三样不在 assets 里，aapt2 link 带不进来，只能打包阶段手工塞。
    # apksigner 只会重写 MANIFEST.MF / *.SF / *.RSA，不会碰这个子目录。
    for root, _dirs, files in os.walk('META-INF/xposed'):
        for f in files:
            p = os.path.join(root, f)
            arc = os.path.relpath(p, '.').replace(os.sep, '/')
            z.write(p, arc)
PY

echo "[6/6] align + sign"
"$BT/zipalign.exe" -f 4 build/unsigned.apk build/aligned.apk
if [ ! -f "$KS" ]; then
  echo "     generating stable signing key -> $KS"
  "$KEYTOOL" -genkeypair -keystore "$KS" -alias enh -keyalg RSA \
    -keysize 2048 -validity 10000 -storepass android -keypass android \
    -dname "CN=SettingsEnhance, O=Hook, C=CN" >/dev/null 2>&1
fi
echo -n "     cert sha256: "
"$KEYTOOL" -list -v -keystore "$KS" -storepass android 2>/dev/null \
  | grep -m1 "SHA256:" | sed 's/.*SHA256: //'
OUT_NAME="Pad-Tool-Box-${VER}.apk"
rm -f "$OUT_NAME"
# --min-sdk-version 24 让 apksigner 同时产出 v1 + v2，老安装器/文件管理器也能装
"$JAVA" -jar "$BT/lib/apksigner.jar" sign --ks "$KS" \
  --ks-pass pass:android --key-pass pass:android --ks-key-alias enh \
  --min-sdk-version 24 \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --v4-signing-enabled false \
  --out "$OUT_NAME" build/aligned.apk
"$JAVA" -jar "$BT/lib/apksigner.jar" verify --verbose "$OUT_NAME" | head -5

# 目录里同时留一份固定名字的（Pad-Tool-Box.apk），方便脚本/工具链直接引用
rm -f Pad-Tool-Box.apk.idsig "$OUT_NAME.idsig"
cp -f "$OUT_NAME" Pad-Tool-Box.apk

echo "OK -> $OUT_NAME"
