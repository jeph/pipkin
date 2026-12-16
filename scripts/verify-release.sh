#!/usr/bin/env bash
# Check the signed artifacts before either store receives a release. The tag, APK filename and both
# Android manifests use the same version code N and name 0.0.N, as expected by the in-app updater.
set -euo pipefail

: "${ANDROID_HOME:?is not set}"
: "${BUNDLETOOL:?is not set}"
: "${VERSION_CODE:?is not set}"
: "${VERSION_NAME:?is not set}"

if ! [[ $VERSION_CODE =~ ^[1-9][0-9]*$ && $VERSION_NAME == "0.0.$VERSION_CODE" ]]; then
  echo "Invalid release version $VERSION_NAME ($VERSION_CODE)" >&2
  exit 1
fi

manifest=$(mktemp)
trap 'rm -f "$manifest"' EXIT

require_manifest() {
  if [ "$(xmllint --xpath "boolean(/manifest[$1])" "$manifest")" != true ]; then
    echo "$artifact failed manifest check: $1" >&2
    exit 1
  fi
}

check_version() {
  require_manifest "@package='io.jeph.pipkin'"
  require_manifest "@*[local-name()='versionCode']='$VERSION_CODE'"
  require_manifest "@*[local-name()='versionName']='$VERSION_NAME'"
  require_manifest "application and not(application/@*[local-name()='debuggable' or local-name()='testOnly']='true')"
}

name="@*[local-name()='name']"
permission="uses-permission[$name='android.permission.REQUEST_INSTALL_PACKAGES']"
updates=io.jeph.pipkin.updates

artifact="dist/pipkin-v$VERSION_NAME.apk"
"$ANDROID_HOME/cmdline-tools/latest/bin/apkanalyzer" manifest print "$artifact" > "$manifest"
check_version
require_manifest "$permission"
require_manifest "application[$name='$updates.ApkApplication']"
require_manifest "application/activity[$name='$updates.UpdateActivity']"
require_manifest "application/service[$name='$updates.UpdateJob']"
require_manifest "application/receiver[$name='$updates.InstallResultReceiver']"

artifact="dist/pipkin-v$VERSION_NAME.aab"
java -jar "$BUNDLETOOL" dump manifest --bundle="$artifact" --module=base > "$manifest"
check_version
require_manifest "not($permission)"
require_manifest "application[$name='io.jeph.pipkin.PipkinApplication']"
require_manifest "not(application/*[starts-with($name, '$updates.')])"
