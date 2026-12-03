#!/bin/bash
set -euo pipefail

cd "$(dirname "$0")"

BASE_DIR=./app/build/outputs
case "${1:-}" in
  beta)
    GRADLE_TASKS="bundleBetaRelease assembleBetaRelease"
    AAB=$BASE_DIR/bundle/betaRelease/app-beta-release.aab
    APK=$BASE_DIR/apk/beta/release/app-beta-release-unsigned.apk
    TAG_SUFFIX="-beta"
    ;;
  production)
    GRADLE_TASKS="bundleProductionRelease assembleProductionRelease"
    AAB=$BASE_DIR/bundle/productionRelease/app-production-release.aab
    APK=$BASE_DIR/apk/production/release/app-production-release-unsigned.apk
    TAG_SUFFIX=""
    ;;
  *)
    echo "Usage: $0 <beta|production>"
    echo ""
    echo "Export the following environment variables to automate the build process:"
    echo "export TAG_RELEASE=true # tag and push the release"
    echo "export BUILD=true # build current commit without tagging"
    exit 1
    ;;
esac

# Get the version we are trying to build
VERSION=$(sed -n 's/.*versionName = "\(.*\)"/\1/p' app/build.gradle.kts)
if [[ -z "$VERSION" ]]; then
  echo "Error: could not read versionName from app/build.gradle.kts"
  exit 1
fi

# Check that the version we are trying to build has a matching version in F-Droid
FILE_TAG_SUFFIX="${TAG_SUFFIX//-/.}"
FDROID_VERSION=$(sed -n 's/.*versionName: \(.*\)/\1/p' fastlane/fdroid/org.osservatorionessuno.bugbane${FILE_TAG_SUFFIX}.yml)
if [[ -z "$FDROID_VERSION" ]]; then
  echo "Error: could not read versionName from fastlane/fdroid/org.osservatorionessuno.bugbane${FILE_TAG_SUFFIX:-}.yml"
  exit 1
fi
if [[ "$FDROID_VERSION" != *"$VERSION"* ]]; then
  echo "Error: versionName in app/build.gradle.kts ($VERSION) is not contained in versionName in fastlane/fdroid/org.osservatorionessuno.bugbane${FILE_TAG_SUFFIX:-}.yml ($FDROID_VERSION)"
  exit 1
fi
TAG="${VERSION}${TAG_SUFFIX}"
TAG_RELEASE="${TAG_RELEASE:-false}"
BUILD="${BUILD:-false}"

# Check that the version we are trying to build has a git tag
if ! git rev-parse "refs/tags/$TAG" >/dev/null 2>&1; then
  echo "Missing git tag $TAG."
  if [[ "$TAG_RELEASE" != "true" ]]; then
    read -p "Do you want to tag the release now? [y/N] " confirm
    case "$confirm" in
        [yY][eE][sS]|[yY]) TAG_RELEASE=true;;
        *) TAG_RELEASE=false;;
    esac
  fi
else
  echo "Git tag $TAG already exists."
  TAG_RELEASE=false
  if [[ "$BUILD" != "true" ]]; then
    read -p "Do you want to checkout the tag? [y/N] " confirm
    case "$confirm" in
      [yY][eE][sS]|[yY])
        git checkout "refs/tags/$TAG"
        ;;
      *)
        read -p "[!] Warning: Building on untagged commit! Continue anyway? [y/N] " confirm
        case "$confirm" in
          [yY][eE][sS]|[yY]) ;;
          *)
            echo "[!] Aborted by user."
            exit 1
            ;;
        esac
        ;;
    esac
  fi
fi

# Tag and push the release
if [[ "$TAG_RELEASE" == "true" ]]; then
  echo "==> signed tag $TAG"
  git tag -s "$TAG" -m "Release $TAG"
  echo "==> pushed tag $TAG"
  git push origin "refs/tags/$TAG"
fi

# Build the release
mkdir -p ./build

# Reproducibility guard: the JetBrains Runtime (Android Studio's bundled JDK)
# orders merged baseline profiles differently than standard OpenJDK builds, so
# F-Droid's rebuild of assets/dexopt/baseline.prof would not match a
# JBR-built release. Require a standard JDK (e.g. Temurin 17).
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"
JVM_VENDOR="$("$JAVA_BIN" -XshowSettings:properties -version 2>&1 | sed -n 's/.*java\.vendor = //p')"
if grep -qi "jetbrains" <<<"$JVM_VENDOR"; then
  echo "Error: release builds must not use the JetBrains Runtime (java.vendor = $JVM_VENDOR)."
  echo "Point JAVA_HOME at a standard OpenJDK (e.g. Temurin 17)."
  exit 1
fi
echo "==> JDK vendor: $JVM_VENDOR"

# F-Droid builds a clean checkout. ArtProfile tasks are disabled, but a previous
# build's intermediates (and the Gradle build cache) still package
# assets/dexopt/baseline.prof and a different classes.dex. That APK will not
# match the rebuild. Always clean, and do not restore outputs from the cache.
echo "==> ./gradlew clean $GRADLE_TASKS --no-build-cache"
./gradlew clean $GRADLE_TASKS --no-build-cache

if unzip -l "$APK" | grep -q 'assets/dexopt/'; then
  echo "Error: $APK contains assets/dexopt/. A clean build of this tree does not."
  echo "Refusing to sign an APK that will fail F-Droid reproducible-build verification."
  exit 1
fi

# Sign the release AAB if present
if [[ -f "$AAB" ]]; then
  echo "==> ./apksigner-pkcs11.sh $AAB"
  ./apksigner-pkcs11.sh "$AAB"
  mv "$AAB" ./build/bugbane-${VERSION}${TAG_SUFFIX}.aab
  mv "$AAB.idsig" ./build/bugbane-${VERSION}${TAG_SUFFIX}.aab.idsig
  echo "Done: ./build/bugbane-${VERSION}${TAG_SUFFIX}.aab"
else
  echo "Error: $AAB not found."
  exit 1
fi

# Sign the release APK if present
if [[ -f "$APK" ]]; then
  echo "==> ./apksigner-pkcs11.sh $APK"
  ./apksigner-pkcs11.sh "$APK"
  mv "$APK" ./build/bugbane-${VERSION}${TAG_SUFFIX}.apk
  mv "$APK.idsig" ./build/bugbane-${VERSION}${TAG_SUFFIX}.apk.idsig
  echo "Done: ./build/bugbane-${VERSION}${TAG_SUFFIX}.apk"
else
  echo "Error: $APK not found."
  exit 1
fi

sha256sum ./build/bugbane-${VERSION}${TAG_SUFFIX}.aab | tee ./build/bugbane-${VERSION}${TAG_SUFFIX}.aab.sha256
sha256sum ./build/bugbane-${VERSION}${TAG_SUFFIX}.apk | tee ./build/bugbane-${VERSION}${TAG_SUFFIX}.apk.sha256

echo "Finished."