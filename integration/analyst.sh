#!/usr/bin/env bash
# Analyst-mode end-to-end test on two emulators over (virtual) Wi-Fi: emulator A runs
# bugbane as an analyst and acquires emulator B through the Wi-Fi Direct wizard.
#
# Nothing in the app is faked. Emulators on one host share a virtual Wi-Fi network,
# so B sees A's group SSID as reachable, mDNS crosses, and the ADB pairing and TLS
# connection are the real ones. The only stand-ins are for the two physical steps:
#   - B "scans" the pairing QR through its virtual-scene camera, whose wall poster the
#     host sets to the QR decoded from A's screen, then the emulator's built-in
#     "Walk_to_image_room" macro brings the poster into view;
#   - B never joins the group (it's already on the same virtual network).
#
# Usage: analyst.sh <serial-A> <serial-B> <apk> [suspicious-fixture-apk]
# Needs: adb, maestro, zbarimg, qrencode, apksigner, python3 (+ integration/requirements.txt).
#
# The target sleeps for the whole acquisition (screen off once the first module runs), as
# a phone in a pocket does.
set -uo pipefail

A="${1:?usage: analyst.sh <serial-A> <serial-B> <apk> [fixture-apk]}"
B="${2:?serial of the target emulator}"
APK="${3:?apk}"
FIXTURE="${4:-}"
SUSPICIOUS_APPID=org.osservatorionessuno.fixture.suspicious
DIR="$(cd "$(dirname "$0")" && pwd)"
FLOWS="$DIR/maestro"
ART="${INTEGRATION_ARTIFACTS:-$DIR/artifacts}"
mkdir -p "$ART" "$ART/screenshots"
python3 "$DIR/strings_env.py" "$LOCALE" > "$ART/strings.tsv" || exit 1
export BUGBANE_STRINGS="$ART/strings.tsv"
MAESTRO_ENV=(); while IFS=$'\t' read -r k v; do MAESTRO_ENV+=(-e "$k=$v"); done < "$BUGBANE_STRINGS"
s() { awk -F'\t' -v k="$1" '$1==k{print $2}' "$BUGBANE_STRINGS"; }
PKG=org.osservatorionessuno.bugbane
LOCALE="${BUGBANE_LOCALE:-en}"  # see run.sh
MACRO="${ANDROID_HOME:-$ANDROID_SDK_ROOT}/emulator/resources/macros/Walk_to_image_room"

echo "sha=${GITHUB_SHA:-unknown} run=${GITHUB_RUN_NUMBER:-?} ref=${GITHUB_REF_NAME:-?} A=$A B=$B" > "$ART/RUN_INFO.txt"
exec > >(tee -a "$ART/harness.log") 2>&1

LOGCAT_PIDS=()
capture() {
  for s in "$A" "$B"; do
    adb -s "$s" exec-out screencap -p > "$ART/final-$s.png" 2>/dev/null || true
  done
  kill ${LOGCAT_PIDS[@]+"${LOGCAT_PIDS[@]}"} 2>/dev/null || true
  # Maestro keeps per-flow logs and hierarchies under ~/.maestro/tests.
  cp -r "$HOME/.maestro/tests" "$ART/maestro-debug" 2>/dev/null || true
  find "$HOME/.maestro/tests" -path '*/takeScreenshot/screenshots/*.png' \
    -exec cp {} "$ART/screenshots/" \; 2>/dev/null || true
}
trap capture EXIT

flow() {  # <serial> <flow-file> [maestro args...]
  local serial="$1" f="$2"; shift 2
  echo "::group::maestro [$serial] $f"
  maestro --device "$serial" test "${MAESTRO_ENV[@]}" "$@" "$FLOWS/$f"
  local rc=$?
  echo "::endgroup::"
  [ "$rc" -eq 0 ] || echo "FLOW FAILED: $f on $serial (rc=$rc)"
  return $rc
}

# The analyst's Wi-Fi Direct group must not share the virtual access point's channel
# (2437 MHz): when it did, the analyst's station never received one mDNS response from
# the target (runs 205, 214, 216, 217); on 2412 or 2462 MHz discovery worked at once. Pin
# the group's operating channel to 1 in the supplicant, which needs root on the analyst.
# adb root restarts adbd, so this runs before the logcat streams below are started.
adb -s "$A" wait-for-device
if adb -s "$A" root >/dev/null 2>&1; then
  sleep 3; adb -s "$A" wait-for-device
  adb -s "$A" shell 'ls /vendor/bin/hw/wpa_cli /system/bin/wpa_cli 2>&1; ls -la /data/vendor/wifi/wpa/ 2>&1' | tr -d '\r' | sed 's/^/  /'
  WPA=$(adb -s "$A" shell 'ls /vendor/bin/hw/wpa_cli /system/bin/wpa_cli 2>/dev/null | head -1' | tr -d '\r')
  pinned=""
  if [ -n "$WPA" ]; then
    for kv in "p2p_oper_reg_class 81" "p2p_oper_channel 1"; do
      out=$(adb -s "$A" shell "$WPA -g @android:wpa_wlan0 set $kv" 2>&1 | tr -d '\r' | tail -1)
      echo "wpa_cli set $kv: $out"; echo "$out" | grep -q "^OK" && pinned=1
    done
  fi
  CONF=/data/vendor/wifi/wpa/p2p_supplicant.conf
  if [ -z "$pinned" ] && ! adb -s "$A" shell "test -f $CONF"; then
    # The supplicant writes its P2P config the first time P2P is initialised: the Wi-Fi
    # Direct settings page does that.
    adb -s "$A" shell 'am start -n com.android.settings/.Settings\$WifiP2pSettingsActivity' >/dev/null 2>&1; sleep 6
    adb -s "$A" shell 'input keyevent KEYCODE_HOME' >/dev/null 2>&1
    adb -s "$A" shell 'find /data/vendor/wifi -type f 2>/dev/null' | tr -d '\r' | sed 's/^/  /'
  fi
  if [ -z "$pinned" ] && adb -s "$A" shell "test -f $CONF"; then
    # The supplicant re-reads its config when Wi-Fi restarts.
    adb -s "$A" shell "grep -q p2p_oper_channel $CONF || printf 'p2p_oper_reg_class=81\np2p_oper_channel=1\n' >> $CONF"
    adb -s "$A" shell 'svc wifi disable; sleep 3; svc wifi enable'; sleep 10
    echo "group channel pinned through $CONF: $(adb -s "$A" shell "grep -c p2p_oper_channel $CONF" | tr -d '\r') line(s)"
  elif [ -z "$pinned" ]; then
    echo "group channel not pinned: no wpa_cli and no $CONF"
  fi
else
  echo "no root on $A: group channel left to the supplicant"
fi

for s in "$A" "$B"; do
  adb -s "$s" wait-for-device
  adb -s "$s" shell settings put global hide_error_dialogs 1 || true
  adb -s "$s" shell settings put global stay_on_while_plugged_in 3 || true
  adb -s "$s" shell svc power stayon true || true
  # Maestro clears the device log at every flow start, so stream it for the whole run.
  adb -s "$s" logcat > "$ART/logcat-$s.txt" 2>&1 &
  LOGCAT_PIDS+=($!)
  "$DIR/wait_boot.sh" "$s"
done

# The idle emulator blanks its screen and shows the swipe keyguard; once the PIN is
# set that keyguard turns secure and the app launches behind it. Dismiss it while it
# is still insecure, and only type the PIN as a fallback while it is showing, so the
# digits never land in an app field.
keyguard_showing() { adb -s "$A" shell dumpsys window | grep -q 'isKeyguardShowing=true'; }
unlock_a() {
  adb -s "$A" shell input keyevent KEYCODE_WAKEUP
  for _ in 1 2 3; do
    keyguard_showing || return 0
    adb -s "$A" shell wm dismiss-keyguard; sleep 2
    keyguard_showing || return 0
    adb -s "$A" shell input swipe 540 1800 540 700; sleep 2
    adb -s "$A" shell input text 1234; adb -s "$A" shell input keyevent KEYCODE_ENTER; sleep 3
  done
  keyguard_showing && echo "WARNING: keyguard still showing on $A"
  return 0
}

# --- analyst (A): the app, a PIN for the lock gate, the Wi-Fi permission --------------
adb -s "$A" install -r -g "$APK"
[ "$LOCALE" = en ] || adb -s "$A" shell cmd locale set-app-locales $PKG --locales "$LOCALE" || true
unlock_a
adb -s "$A" shell locksettings set-pin 1234
unlock_a
# Nearby devices from API 33; fine location is only declared up to API 32.
if [ "$(adb -s "$A" shell getprop ro.build.version.sdk | tr -d '\r')" -ge 33 ]; then
  adb -s "$A" shell pm grant "$PKG" android.permission.NEARBY_WIFI_DEVICES
else
  adb -s "$A" shell pm grant "$PKG" android.permission.ACCESS_FINE_LOCATION
fi

# --- target (B): developer options, the fixture and a planted IOC -----------------------
adb -s "$B" shell settings put global development_settings_enabled 1
adb -s "$B" shell settings put global verifier_verify_adb_installs 0 || true
[ -n "$FIXTURE" ] && adb -s "$B" install -r -g "$FIXTURE"
# bugbane itself is the second sideloaded package: a real-world APK with assets and
# native libraries for the differential check of the remote parser.
adb -s "$B" install -r -g "$APK"
SIDELOADED="$PKG${FIXTURE:+,$SUSPICIOUS_APPID}"
adb -s "$B" shell 'mkdir -p /data/local/tmp/wd && echo planted > /data/local/tmp/wd/pred.so' || true

unlock_a
# Emulators on one host share a virtual Wi-Fi network (netsim). Broadcast and mDNS
# always cross it, but unicast between the two stations only works when both are
# attached to the same netsim daemon: otherwise ARP never resolves and every pairing
# attempt fails with "Host unreachable" (runs 117-123). Prime the route both ways,
# re-associate B once if it does not come up, then fail here with diagnostics rather
# than minutes later in pairing.
ip_of() { adb -s "$1" shell ip -4 -o addr show wlan0 | awk '{print $4}' | cut -d/ -f1 | tr -d '\r' | head -1; }
IP_A="$(ip_of "$A")"; IP_B="$(ip_of "$B")"; echo "wlan0: A=$IP_A B=$IP_B"
[ -n "$IP_A" ] && [ "$IP_A" != "$IP_B" ] || { echo "UNUSABLE WLAN0 ADDRESSES: A=$IP_A B=$IP_B"; exit 1; }
reachable=""
for attempt in 1 2; do
  for _ in $(seq 1 12); do
    adb -s "$B" shell ping -c 1 -W 2 "$IP_A" >/dev/null 2>&1
    adb -s "$A" shell ping -c 1 -W 2 "$IP_B" >/dev/null 2>&1 && { reachable=1; break; }
    sleep 5
  done
  [ -n "$reachable" ] && break
  echo "A cannot reach B; re-associating B"
  adb -s "$B" shell svc wifi disable; sleep 3; adb -s "$B" shell svc wifi enable; sleep 10
  IP_B="$(ip_of "$B")"; echo "wlan0: A=$IP_A B=$IP_B"
done
if [ -z "$reachable" ]; then
  echo "A NEVER REACHED B"
  for s in "$A" "$B"; do echo "--- $s"; adb -s "$s" shell 'ip -4 addr show wlan0; ip neigh show dev wlan0'; done
  pgrep -a netsimd || echo "no netsimd on host"
  ls -la "${TMPDIR:-/tmp}"/android-*/netsimd* 2>/dev/null
  tail -n 60 "${TMPDIR:-/tmp}"/android-*/netsimd/netsim_stderr.log "${TMPDIR:-/tmp}"/android-*/netsimd/netsim_stdout.log 2>/dev/null
  exit 1
fi
echo "A reaches B"

# Restartable (clears app state): one retry absorbs a transient dialog or a slow start.
unlock_a; flow "$A" analyst-onboard.yaml || { unlock_a; flow "$A" analyst-onboard.yaml; } || exit 1
unlock_a; flow "$A" analyst-wifi.yaml || exit 1
echo "group: $(adb -s "$A" logcat -d 2>/dev/null | grep -o 'HotspotManager: group .* up on .* at [0-9]* MHz' | tail -1)"
for s in "$A" "$B"; do echo "station $s: $(adb -s "$s" shell dumpsys wifi 2>/dev/null | grep -o -m1 'mFrequency=[0-9]*\|Frequency: [0-9]*' | head -1)"; done

# The pairing QR is on A's screen: decode it, re-encode it, hang it on B's camera wall.
adb -s "$A" exec-out screencap -p > "$ART/pairing-qr.png"
PAYLOAD="$(zbarimg -q --raw "$ART/pairing-qr.png" | grep -m1 '^WIFI:T:ADB;')"
if [ -z "$PAYLOAD" ]; then echo "PAIRING QR DECODE FAILED"; exit 1; fi
echo "pairing payload = ${PAYLOAD%%P:*}P:…"
# The emulator caches poster textures by path, so the file name must be new each run.
POSTER="$ART/poster-$(date +%s).png"
qrencode -s 16 -m 4 -l M -o "$POSTER" "$PAYLOAD"
adb -s "$B" emu virtualscene-image wall "$POSTER"

flow "$B" target-wireless-qr.yaml || { adb -s "$B" wait-for-device; flow "$B" target-wireless-qr.yaml; } || exit 1

# The emulator camera sometimes fails to start, and the analyst can miss the target's
# mDNS announcement on the virtual Wi-Fi (run 117: advertised, never seen). Scanning
# again re-announces the pairing service, so rescan until the analyst leaves the QR step.
a_waiting() { maestro --device "$A" hierarchy 2>/dev/null | grep -q "$(s s_remote_wifi_waiting)"; }
paired=""
for attempt in 1 2 3 4; do
  # Clear first: the reopened scanner often decodes the poster before the macro plays.
  adb -s "$B" logcat -c
  if [ "$attempt" -gt 1 ]; then
    adb -s "$B" shell input keyevent KEYCODE_BACK; sleep 2
    flow "$B" target-qr-reopen.yaml || exit 1
  fi
  adb -s "$B" emu automation play "$MACRO"
  scanned=""
  for _ in $(seq 1 15); do
    sleep 3
    if adb -s "$B" logcat -d | grep -q 'Got Qr pairing code'; then scanned=1; break; fi
  done
  [ -n "$scanned" ] || { echo "QR not scanned on attempt $attempt; reopening the scanner"; continue; }
  for _ in $(seq 1 12); do
    sleep 5
    unlock_a; a_waiting || { paired=1; break; }
  done
  [ -n "$paired" ] && break
  echo "analyst did not react to scan $attempt; rescanning"
done
[ -n "$paired" ] || { echo "ANALYST NEVER LEFT THE QR STEP"; exit 1; }

# Once the acquisition runs (A's log shows the first module), the target goes dark.
inject() {
  until grep -q "AcquisitionRunner: Running module" "$ART/logcat-$A.txt"; do sleep 2; done
  adb -s "$B" shell input keyevent KEYCODE_SLEEP
  echo "target screen off during the acquisition"
}
inject &
LOGCAT_PIDS+=($!)

# A pairs and connects on its own once B advertises, then shows the device to confirm.
unlock_a; flow "$A" analyst-export.yaml || exit 1

PASSPHRASE="$(maestro --device "$A" hierarchy 2>/dev/null | python3 "$DIR/scrape.py" passphrase)"
if [ -z "$PASSPHRASE" ]; then echo "PASSPHRASE SCRAPE FAILED"; exit 1; fi
printf '%s' "$PASSPHRASE" > "$ART/passphrase.txt"

# The archive is moved into Download a moment after the passphrase dialog shows.
for _ in $(seq 1 10); do
  NAME="$(adb -s "$A" shell 'ls -t /sdcard/Download/' | tr -d '\r' | grep -m1 '\.zip\.age$')"
  [ -n "$NAME" ] && break; sleep 3
done
if [ -z "$NAME" ]; then echo "NO EXPORT IN DOWNLOADS"; exit 1; fi
adb -s "$A" pull "/sdcard/Download/$NAME" "$ART/$NAME"
# The acquired device is B. Maestro removes its driver from B when B's flow ends, so
# the only sideloaded package left is the fixture.
python3 "$DIR/verify_export.py" "$ART/$NAME" "$PASSPHRASE" ${FIXTURE:+"$SUSPICIOUS_APPID"} \
  --sideloaded "$SIDELOADED" --transport wifi_direct || exit 1
# Nothing was written on the target; packages stayed batched; what the app parsed on the
# target matches the APKs pulled here.
python3 "$DIR/check_log.py" "$ART/$NAME" "$PASSPHRASE" --no-writes --budget || exit 1
python3 "$DIR/diff_packages.py" "$ART/$NAME" "$PASSPHRASE" --serial "$B" --min 2 || exit 1

cp "$(dirname "$DIR")/app/src/main/assets/bundled-indicators/indicators.json" "$ART/indicators.stix2"
python3 "$DIR/mvt_crosscheck.py" "$ART/$NAME" "$PASSPHRASE" -i "$ART/indicators.stix2" -e "/data/local/tmp/wd/pred.so" || exit 1
adb -s "$B" shell 'rm -rf /data/local/tmp/wd' || true

echo "ANALYST WIFI E2E PASS"
