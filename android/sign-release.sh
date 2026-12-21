#!/usr/bin/env bash
# Signs the release build for publishing.
#
#   RELEASE_KEYSTORE           path to the private release keystore (PKCS12, alias "bspeed")
#   RELEASE_KEYSTORE_PASSWORD  its password
#
# Versions up to 1.15 were signed with the public key in debug.keystore. So that this build installs over
# them, it carries both signatures plus signing/lineage.bin, the proof that the old key hands over to the
# release key. Android 13 and later then accept only the release key for later updates; older Android
# versions keep recognising the old key.
set -euo pipefail
cd "$(dirname "$0")"
: "${RELEASE_KEYSTORE:?set RELEASE_KEYSTORE to the keystore file}"
: "${RELEASE_KEYSTORE_PASSWORD:?set RELEASE_KEYSTORE_PASSWORD}"
BT="${ANDROID_HOME:?}/build-tools/34.0.0"
IN=app/build/outputs/apk/release/app-release-unsigned.apk
OUT=app/build/outputs/apk/release/app-release.apk

"$BT/zipalign" -f -p 4 "$IN" "$OUT.aligned"
"$BT/apksigner" sign \
  --ks debug.keystore --ks-pass pass:android --ks-key-alias androiddebugkey \
  --next-signer --ks "$RELEASE_KEYSTORE" --ks-pass env:RELEASE_KEYSTORE_PASSWORD --ks-key-alias bspeed \
  --lineage signing/lineage.bin \
  --out "$OUT" "$OUT.aligned"
rm -f "$OUT.aligned"
"$BT/apksigner" verify --min-sdk-version 33 --print-certs "$OUT" | grep "certificate SHA-256"
echo "signed: $OUT"
