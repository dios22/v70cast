#!/bin/zsh
# Builds v70cast.apk with the Android SDK tools directly (no Gradle).
set -e
cd "${0:A:h}"
SDK=${ANDROID_HOME:-$HOME/Library/Android/sdk}
export JAVA_HOME=${JAVA_HOME:-/opt/homebrew/opt/openjdk}
export PATH=$JAVA_HOME/bin:$PATH
BT=$SDK/build-tools/35.0.0 JAR=$SDK/platforms/android-35/android.jar SRC=app/src/main
rm -rf build && mkdir -p build/gen build/classes build/dex
$BT/aapt2 compile --dir $SRC/res -o build/res.zip
$BT/aapt2 link -o build/base.apk -I $JAR --manifest $SRC/AndroidManifest.xml --java build/gen build/res.zip
javac --release 17 -nowarn -classpath $JAR -d build/classes $(find $SRC/java build/gen -name '*.java')
$BT/d8 --release --min-api 29 --lib $JAR --output build/dex $(find build/classes -name '*.class')
(cd build/dex && zip -qj ../base.apk classes.dex)
$BT/zipalign -f 4 build/base.apk build/aligned.apk
KEY=$HOME/.android/v70cast.keystore
[[ -f $KEY ]] || { mkdir -p ~/.android; keytool -genkeypair -keystore $KEY -storepass android -keypass android -alias v70 -keyalg RSA -validity 10000 -dname CN=v70cast; }
$BT/apksigner sign --ks $KEY --ks-pass pass:android --out v70cast.apk build/aligned.apk
$BT/apksigner verify v70cast.apk && ls -lh v70cast.apk
