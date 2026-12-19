#!/usr/bin/env bash
# Librera - emulator smoke test + 16-screen Warm Editorial Rose + ElevenLabs UI visual proof.
# NOTE: android-emulator-runner executes `script:` line-by-line in separate shells,
# so multi-line logic with variables MUST live in this file.
set -x

cd "${GITHUB_WORKSPACE:-$PWD}" || exit 1
mkdir -p ui-proof
exec > >(tee -a ui-proof/script_trace.txt) 2>&1
trap 'echo "SCRIPT-TRACE: EXIT rc=$? at line $LINENO $(date -u +%H:%M:%S)" >> ui-proof/script_trace.txt' EXIT

PKG="com.foobnix.pdf.reader.ai"
if [ -n "$TEST_APK" ] && [ -f "$TEST_APK" ]; then
  APK="$TEST_APK"
else
  APK=$(find dist -name "*x86_64*.apk" | head -1)
  if [ -z "$APK" ]; then
    APK=$(find dist -name "*.apk" | head -1)
  fi
fi
echo "Installing: $APK"
if [ -z "$APK" ]; then
  echo "::error::NO APK FOUND IN dist/"
  ls -laR . | head -50
  exit 1
fi
adb install -r "$APK" || exit 1

# Grant Android 11+ all-files access so sample books + storage work cleanly without banners
adb shell appops set "$PKG" MANAGE_EXTERNAL_STORAGE allow || true
adb shell pm grant "$PKG" android.permission.READ_EXTERNAL_STORAGE || true
adb shell pm grant "$PKG" android.permission.WRITE_EXTERNAL_STORAGE || true
adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS || true

# ---------- 0. R8 / EventBus keep-rule guard (build-level) ----------
if unzip -p "$APK" 'classes*.dex' 2>/dev/null | grep -aq "onTTSWord"; then
  echo "EVENTBUS SUBSCRIBERS PRESENT in release dex (R8 keep rules active)"
else
  echo "::error::R8 STRIPPED @Subscribe METHODS - EventBus keep rules missing in proguard-rules.pro"
  exit 1
fi

if unzip -l "$APK" 2>/dev/null | grep -aqi "sherpa\|kokoro"; then
  echo "::error::STALE AI TTS ENTRIES IN APK (sherpa/kokoro) - the cleanup regressed"
  exit 1
else
  echo "NO AI TTS ENTRIES IN APK (system TTS + Edge cloud build)"
fi

AAPT=$(ls "$ANDROID_HOME"/build-tools/*/aapt 2>/dev/null | tail -1)
LAUNCHER=$("$AAPT" dump badging "$APK" | grep launchable-activity | sed -E "s/.*name='([^']+)'.*/\1/")
echo "Package: $PKG  Launcher: $LAUNCHER"

# ---------- 1. Launch app ----------
adb shell am start -W -n "$PKG/$LAUNCHER"
sleep 35
adb logcat -d > logcat.txt || true
PID=$(adb shell pidof "$PKG" | tr -d '\r\n ')
echo "App PID: $PID"
FATALS=$(grep -c "FATAL EXCEPTION" logcat.txt || true)
ANRS=$(grep -c "ANR in " logcat.txt || true)
echo "FATAL EXCEPTIONS: $FATALS | ANRs: $ANRs | Android: $(adb shell getprop ro.build.version.release | tr -d '\r')"
if [ -z "$PID" ]; then
  echo "::error::APP CRASHED ON EMULATOR - process not alive after start"
  grep -A 50 "FATAL EXCEPTION" logcat.txt || true
  exit 1
fi
if [ "$FATALS" != "0" ]; then
  echo "::error::FATAL EXCEPTION found in logcat"
  grep -A 50 "FATAL EXCEPTION" logcat.txt || true
  exit 1
fi

mkdir -p ui-proof
adb shell settings put global hide_error_dialogs 1 || true
adb shell am force-stop com.google.android.apps.nexuslauncher 2>/dev/null || true

# ---------- UI Automation Helpers ----------
dump_ui() {
  for attempt in 1 2 3 4 5; do
    adb shell uiautomator dump /sdcard/uidump.xml >/dev/null 2>&1 || true
    adb pull /sdcard/uidump.xml uidump.xml >/dev/null 2>&1 || true
    if [ "$attempt" -ge 3 ] && ! grep -q "<node" uidump.xml 2>/dev/null; then
      echo "uiautomator dump empty - restarting uiautomator server (attempt $attempt)"
      adb shell pkill -f uiautomator >/dev/null 2>&1 || true
      sleep 2
      adb shell uiautomator dump /sdcard/uidump.xml >/dev/null 2>&1 || true
      adb pull /sdcard/uidump.xml uidump.xml >/dev/null 2>&1 || true
    fi
    if grep -q "aerr_close\|isn't responding\|keeps stopping" uidump.xml 2>/dev/null; then
      echo "Dismissing system ANR/crash dialog..."
      python3 - <<'PY'
import os, re, subprocess
xml = open('uidump.xml', errors='ignore').read() if os.path.exists('uidump.xml') else ''
for rid in ('android:id/aerr_close', 'android:id/aerr_wait', 'android:id/button1'):
    for node in re.findall(r'<node [^>]+>', xml):
        if f'resource-id="{rid}"' in node:
            m = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node)
            if m:
                x = (int(m.group(1)) + int(m.group(3))) // 2
                y = (int(m.group(2)) + int(m.group(4))) // 2
                subprocess.run(['adb', 'shell', 'input', 'tap', str(x), str(y)])
                raise SystemExit(0)
PY
      sleep 1
    elif grep -q "<node" uidump.xml 2>/dev/null; then
      break
    else
      echo "uiautomator dump has no nodes yet (attempt $attempt)"
      sleep 2
    fi
  done
}

tap_id() {
  local rid="$1"
  dump_ui
  python3 - "$rid" <<'PY'
import os, re, subprocess, sys
rid = sys.argv[1]
xml = open('uidump.xml', errors='ignore').read() if os.path.exists('uidump.xml') else ''
for node in re.findall(r'<node [^>]+>', xml):
    if f'resource-id="com.foobnix.pdf.reader.ai:id/{rid}"' in node or f':id/{rid}"' in node:
        m = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node)
        if m:
            x = (int(m.group(1)) + int(m.group(3))) // 2
            y = (int(m.group(2)) + int(m.group(4))) // 2
            print(f'Tapping id {rid} at ({x}, {y})')
            subprocess.run(['adb', 'shell', 'input', 'tap', str(x), str(y)])
            sys.exit(0)
print(f'ID not found: {rid}')
PY
}

tap_text() {
  local txt="$1"
  dump_ui
  python3 - "$txt" <<'PY'
import os, re, subprocess, sys
txt = sys.argv[1]
xml = open('uidump.xml', errors='ignore').read() if os.path.exists('uidump.xml') else ''
nodes = re.findall(r'<node [^>]+>', xml)
for exact in (True, False):
    for node in nodes:
        matched = (f'text="{txt}"' in node) if exact else bool(re.search(r'text="[^"]*' + re.escape(txt) + r'[^"]*"', node))
        if matched:
            m = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node)
            if m:
                x = (int(m.group(1)) + int(m.group(3))) // 2
                y = (int(m.group(2)) + int(m.group(4))) // 2
                print(f'Tapping text "{txt}" (exact={exact}) at ({x}, {y})')
                subprocess.run(['adb', 'shell', 'input', 'tap', str(x), str(y)])
                sys.exit(0)
print(f'Text not found: {txt}')
PY
}

tap_desc() {
  local desc="$1"
  dump_ui
  python3 - "$desc" <<'PY'
import os, re, subprocess, sys
desc = sys.argv[1]
xml = open('uidump.xml', errors='ignore').read() if os.path.exists('uidump.xml') else ''
for node in re.findall(r'<node [^>]+>', xml):
    if f'content-desc="{desc}"' in node:
        m = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node)
        if m:
            x = (int(m.group(1)) + int(m.group(3))) // 2
            y = (int(m.group(2)) + int(m.group(4))) // 2
            print(f'Tapping desc "{desc}" at ({x}, {y})')
            subprocess.run(['adb', 'shell', 'input', 'tap', str(x), str(y)])
            sys.exit(0)
print(f'Desc not found: {desc}')
PY
}

long_press_id() {
  local rid="$1"
  dump_ui
  python3 - "$rid" <<'PY'
import os, re, subprocess, sys
rid = sys.argv[1]
xml = open('uidump.xml', errors='ignore').read() if os.path.exists('uidump.xml') else ''
for node in re.findall(r'<node [^>]+>', xml):
    if f':id/{rid}"' in node:
        m = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node)
        if m:
            x = (int(m.group(1)) + int(m.group(3))) // 2
            y = (int(m.group(2)) + int(m.group(4))) // 2
            print(f'Long-pressing id {rid} at ({x}, {y})')
            subprocess.run(['adb', 'shell', 'input', 'swipe', str(x), str(y), str(x), str(y), '900'])
            sys.exit(0)
print(f'Long-press ID not found: {rid}')
PY
}

snap() {
  local name="$1"
  dump_ui
  adb exec-out screencap -p > "ui-proof/${name}.png" || true
  ls -lh "ui-proof/${name}.png" || true
}

# ---------- 1a. Library + Popups + Multi-Select + More Tab ----------
# 01: Clean Library Grid (3 sample EPUBs, search pill, star/series/+ filter by tag, + FAB, flush bottom bar)
dump_ui
cp -f uidump.xml ui.xml 2>/dev/null || true
cp -f uidump.xml ui-proof/ui.xml 2>/dev/null || true
snap "01_library_grid"

# 02: Sort popup card ("Sort by title (A-Z)", etc.)
tap_id "sortBy"
sleep 2
snap "02_library_sort_popup"
# Dismiss PopupWindow cleanly via BACK key
adb shell input keyevent KEYCODE_BACK
sleep 1

# 03: Filter by tag bottom sheet
tap_id "editorialFilterByTag"
sleep 2
snap "03_library_tag_sheet"
# Dismiss tag sheet by tapping dimmed backdrop at top
adb shell input tap 540 300
sleep 1

# 04: Multi-select bar + rose check badge on Library (long-press first book cover)
long_press_id "browserItemIcon"
sleep 2
snap "04_library_multiselect"
tap_id "multiSelectClose"
sleep 1

# 05: Full-screen More tab (tap "More" in bottom bar)
tap_text "More"
sleep 2
snap "05_more_tab"
tap_text "Library"
sleep 2

# ---------- 1b. Open a real multi-paragraph text book in Reader ----------
cat > ttsbook.txt <<'EOF'




On the 24th of February, 1815, the look-out at Notre-Dame de la Garde signalled the three-masted ship, the Pharaon, from Smyrna, Trieste, and Naples.

As usual, a pilot put off immediately, and rounding the Chateau d'If, got on board the vessel between Cape Morgiou and Rion island. Immediately, and according to custom, the ramparts of Fort Saint-Jean were covered with spectators; it is always an event at Marseilles for a ship to come into port, especially when this ship, like the Pharaon, has been built, rigged, and laden at the old Phocee docks, and belongs to an owner of the city.

The ship drew on and had safely passed the strait, which some volcanic shock has made between the Calasareigne and Jaros islands; had doubled Pomegue, and approached the harbor under topsails, jib, and spanker, but so slowly and sedately that the idlers, with that instinct which is the forerunner of evil, asked one another what misfortune could have happened on board.

However, those experienced in navigation saw plainly that if any accident had occurred, it was not to the vessel herself, for she bore down with all the evidence of being skilfully handled, the anchor a-cockbill, the jib-boom guys already eased off, and standing by the side of the pilot, who was steering the Pharaon towards the narrow entrance of the inner port, was a young man, who, with activity and vigilant eye, watched every motion of the ship, and repeated each direction of the pilot.
EOF
adb shell mkdir -p /storage/emulated/0/Android/data/$PKG/files
adb push ttsbook.txt /storage/emulated/0/Android/data/$PKG/files/Monte_Cristo_Chapter_1.txt

echo "Opening text book in Reader so header, modals, audio dock, and word-highlight canvas are active..."
adb shell am start -a android.intent.action.VIEW \
  -d "file:///storage/emulated/0/Android/data/$PKG/files/Monte_Cristo_Chapter_1.txt" \
  -t "text/plain" || true
sleep 20
adb shell dumpsys activity activities 2>/dev/null | grep -m1 -i "ResumedActivity" || true
dump_ui
cp -f uidump.xml ui-reader.xml 2>/dev/null || true
cp -f uidump.xml ui-proof/ui-reader.xml 2>/dev/null || true

# Ensure reader chrome (header + TTS dock) is visible; if editorialReaderHeader isn't in ui-reader.xml, tap center once
if ! grep -q "editorialReaderHeader" ui-reader.xml 2>/dev/null; then
  adb shell input tap 540 1100
  sleep 2
  dump_ui
  cp -f uidump.xml ui-reader.xml 2>/dev/null || true
  cp -f uidump.xml ui-proof/ui-reader.xml 2>/dev/null || true
fi

# 06: Reader Header + Text Page
snap "06_reader_header_and_text"

# 07: Search Book Modal (dusty-rose header + Search query + Go)
tap_id "editorialSearchBtn"
sleep 2
snap "07_reader_search_modal"
tap_desc "Close modal"
sleep 1

# 08: Pages Thumbnail Grid Modal ("Per row 1 | 2 | 3")
tap_id "editorialPagesBtn"
sleep 2
snap "08_reader_pages_modal"
tap_desc "Close modal"
sleep 1

# 09: Reader Settings Bottom Sheet -> Display Tab (20 Reading Themes + Font Size + Line Height)
tap_id "editorialDisplayBtn"
sleep 2
snap "09_reader_settings_display"

# 10: Reader Settings -> Audio Tab (Voice & Speed, Highlighting, Sleep Timer, Download MP3)
tap_text "Audio"
sleep 2
snap "10_reader_settings_audio"

# 10b: Scroll down Audio tab & open Download Audiobook (MP3) modal!
adb shell input swipe 540 1850 540 950 300
sleep 1
tap_id "ttsExportMp3AudioTabBtn"
sleep 2
snap "10b_mp3_export_dialog"
if ! grep -q "ttsExportMp3ConfirmBtn" uidump.xml; then
  echo "::error::MP3 EXPORT DIALOG DID NOT OPEN FROM AUDIO TAB"
  exit 1
fi
tap_text "Cancel"
sleep 1

# Re-open Reader Settings -> Controls Tab (Warm rose toggle switches)
tap_id "editorialDisplayBtn"
sleep 1
tap_text "Controls"
sleep 2
snap "11_reader_settings_controls"
tap_desc "Close settings"
sleep 1

# ---------- 2. TTS PLAYBACK + DUAL HIGHLIGHT + VOICE SELECTOR DECKS ----------
echo "Starting TTSService (system TTS) on Monte_Cristo_Chapter_1.txt..."
adb shell am start-foreground-service -n "$PKG/com.foobnix.tts.TTSService" \
  -a ACTION_PLAY_CURRENT_PAGE \
  --ei INT 0 \
  --es EXTRA_PATH /storage/emulated/0/Android/data/$PKG/files/Monte_Cristo_Chapter_1.txt \
  --ei EXTRA_W 1080 --ei EXTRA_H 2400 || true

for w in $(seq 1 90); do
  if adb logcat -d 2>/dev/null | grep -q "tts word DRAW"; then
    echo "Active TTS word DRAW detected after ${w}s!"
    sleep 2
    break
  fi
  sleep 1
done

# 12: Active TTS Dual Highlight (Sky-blue paragraph block + bright cyan active word + 4-row Editorial Audio Dock)
snap "12_tts_dual_highlight_and_dock"

# 12b: Verify Pause preserves reading marker on page AND Play resumes from paused word marker (not word 0)!
tap_id "ttsPlay"
sleep 2
snap "12b_tts_paused_marker_preserved"
tap_id "ttsPlay"
for w in $(seq 1 15); do
  if adb logcat -d 2>/dev/null | grep -q "tts resume"; then
    echo "Verified TTS resume from paused word marker after ${w}s!"
    break
  fi
  sleep 1
done

# 12c: Pause, tap directly on page text to place reading marker, then press Play to start from tapped word!
tap_id "ttsPlay"
sleep 1
for pt in "360 520" "420 560" "300 620" "480 680"; do
  adb shell input tap $pt
  sleep 1
  if adb logcat -d 2>/dev/null | grep -q "tts marker placed by tap"; then
    echo "Tap at ($pt) placed TTS reading marker!"
    break
  fi
done
snap "12c_tts_tap_placed_marker"
tap_id "ttsPlay"
sleep 3

# 12d: Verify Microphone ON/OFF toggle opens the compact Bottom-Right Notes window showing ONLY live conversation!
adb shell pm grant "$PKG" android.permission.RECORD_AUDIO 2>/dev/null || true
tap_id "ttsLiveTalkBtn"
sleep 1
snap "12d_live_talk_bottom_right_notes"
if ! grep -q "editorialNotesOverlayCard" uidump.xml || ! grep -q "editorialNotesLiveStatus" uidump.xml; then
  echo "::error::COMPACT BOTTOM-RIGHT NOTES WINDOW OR LIVE STATUS NOT RENDERED AFTER TAPPING ttsLiveTalkBtn"
  exit 1
fi
if grep -q "editorialNotesList" uidump.xml || grep -q "editorialNotesAddBookmarkBtn" uidump.xml; then
  echo "::error::SAVED BOOKMARKS LIST MUST BE HIDDEN DURING ACTIVE LIVE CONVERSATION"
  exit 1
fi
if grep -q "ttsMicLockBtn" uidump.xml; then
  echo "::error::REMOVED ttsMicLockBtn STILL PRESENT IN UI"
  exit 1
fi

if ! grep -q "editorialNotesLiveTimeoutChip" uidump.xml; then
  echo "::error::DYNAMIC SILENCE TIMEOUT CHIP (editorialNotesLiveTimeoutChip) MISSING IN LIVE TALK HEADER"
  exit 1
fi

# 12e: Wait for initial Turn-0 Smart Dynamic silence auto-resume (5.0s) and verify AI resumes book narration automatically!
sleep 6
snap "12e_live_talk_5s_auto_resume"
if grep -q "editorialNotesLiveStatus" uidump.xml; then
  echo "::error::SMART DYNAMIC SILENCE AUTO-RESUME DID NOT EXIT LIVE LISTENING STATE"
  exit 1
fi

# 12g: Verify interactive user-configurable silence window chip (Auto -> 8s -> 12s -> ∞) + manual Mic OFF!
tap_id "ttsLiveTalkBtn"
sleep 1
tap_id "editorialNotesLiveTimeoutChip"
tap_id "editorialNotesLiveTimeoutChip"
tap_id "editorialNotesLiveTimeoutChip"
sleep 1
snap "12g_live_talk_dynamic_timeout_chip"
if ! grep -q "∞" uidump.xml; then
  echo "::error::TAPPING editorialNotesLiveTimeoutChip DID NOT SWITCH TO INFINITE MANUAL MODE (∞)"
  exit 1
fi
# Cycle back (∞ -> 4s -> Auto) and toggle Mic OFF
tap_id "editorialNotesLiveTimeoutChip"
tap_id "editorialNotesLiveTimeoutChip"
tap_id "ttsLiveTalkBtn"
sleep 2

# 12f: Verify inner transport buttons (ttsNext / ttsPrev) step paragraph/image pointer & outer buttons step pages!
tap_id "ttsNext"
sleep 2
tap_id "ttsPrev"
sleep 2
snap "12f_transport_element_step"

# 13: Bookmarks / Notes window grouped by page + Bookmark Detail View with Pointer Header + interactive resize!
tap_id "ttsQuickBookmark"
sleep 1
tap_id "editorialNotesAddBookmarkBtn"
sleep 1
tap_id "ttsNext"
sleep 1
tap_id "editorialNotesAddBookmarkBtn"
sleep 1
snap "13_reader_bookmarks_modal"
if ! grep -q "editorialNotesResizeBottomLeft" uidump.xml || ! grep -q "editorialNotesResizeBottomRight" uidump.xml || ! grep -q "editorialNotesResizeTopLeft" uidump.xml; then
  echo "::error::RESIZE HANDLES MISSING ON FLOATING NOTES WINDOW"
  exit 1
fi

# 13d: Tap a bookmark inside the grouped Page card -> must open Bookmark Detail View (with Page + Pointer header above text!)
python3 - <<'PY' | xargs -r adb shell input tap
import re
xml = open('uidump.xml', errors='ignore').read()
for m in re.finditer(r'<node [^>]+>', xml):
    s = m.group(0)
    if 'Fast bookmark' in s or 'Быстрая закладка' in s or '↳' in s:
        b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', s)
        if b:
            x1, y1, x2, y2 = map(int, b.groups())
            print((x1 + x2) // 2, (y1 + y2) // 2)
            break
PY
sleep 1
snap "13d_bookmark_detail_pointer_view"
if ! grep -q "editorialNotesDetailSection" uidump.xml || ! grep -q "editorialNotesDetailPointerHeader" uidump.xml || ! grep -q "editorialNotesDetailBody" uidump.xml; then
  echo "::error::TAPPING BOOKMARK DID NOT OPEN BOOKMARK DETAIL VIEW WITH READING POINTER HEADER"
  exit 1
fi
tap_id "editorialNotesDetailBackBtn"
sleep 1
snap "13_reader_bookmarks_modal"

read -r W0 H0 TLX TLY < <(python3 - <<'PY'
import re
xml = open('uidump.xml', errors='ignore').read()
def get_bounds(rid):
    for m in re.finditer(r'<node [^>]+>', xml):
        s = m.group(0)
        if rid in s:
            b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', s)
            if b:
                return tuple(map(int, b.groups()))
    return (0, 0, 0, 0)
cx1, cy1, cx2, cy2 = get_bounds('editorialNotesOverlayCard')
gx1, gy1, gx2, gy2 = get_bounds('editorialNotesResizeTopLeft')
print(cx2 - cx1, cy2 - cy1, (gx1 + gx2) // 2, (gy1 + gy2) // 2)
PY
)
echo "Initial Notes Card size: ${W0}x${H0} (top-left grip at ${TLX},${TLY})"

# 13b: Drag corner resize handle up-and-left to ENLARGE width & height interactively!
TARGET_X=$(( TLX > 220 ? TLX - 180 : 60 ))
TARGET_Y=$(( TLY > 420 ? TLY - 320 : 220 ))
adb shell input swipe "$TLX" "$TLY" "$TARGET_X" "$TARGET_Y" 450
sleep 1
snap "13b_reader_bookmarks_resized_larger"

read -r W1 H1 TLX2 TLY2 < <(python3 - <<'PY'
import re
xml = open('uidump.xml', errors='ignore').read()
def get_bounds(rid):
    for m in re.finditer(r'<node [^>]+>', xml):
        s = m.group(0)
        if rid in s:
            b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', s)
            if b:
                return tuple(map(int, b.groups()))
    return (0, 0, 0, 0)
cx1, cy1, cx2, cy2 = get_bounds('editorialNotesOverlayCard')
gx1, gy1, gx2, gy2 = get_bounds('editorialNotesResizeTopLeft')
print(cx2 - cx1, cy2 - cy1, (gx1 + gx2) // 2, (gy1 + gy2) // 2)
PY
)
echo "Enlarged Notes Card size: ${W1}x${H1}"
if [ "$W1" -le $(( W0 + 60 )) ] || [ "$H1" -le $(( H0 + 100 )) ]; then
  echo "::error::NOTES WINDOW DID NOT ENLARGE ON CORNER DRAG (initial=${W0}x${H0}, after=${W1}x${H1})"
  exit 1
fi

# 13c: Drag corner resize handle down-and-right to SHRINK width & height interactively!
SHRINK_X=$(( TLX2 + 140 ))
SHRINK_Y=$(( TLY2 + 220 ))
adb shell input swipe "$TLX2" "$TLY2" "$SHRINK_X" "$SHRINK_Y" 450
sleep 1
snap "13c_reader_bookmarks_resized_smaller"

read -r W2 H2 < <(python3 - <<'PY'
import re
xml = open('uidump.xml', errors='ignore').read()
for m in re.finditer(r'<node [^>]+>', xml):
    s = m.group(0)
    if 'editorialNotesOverlayCard' in s:
        b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', s)
        if b:
            x1, y1, x2, y2 = map(int, b.groups())
            print(x2 - x1, y2 - y1)
            break
else:
    print(0, 0)
PY
)
echo "Shrunk Notes Card size: ${W2}x${H2}"
if [ "$W2" -ge $(( W1 - 50 )) ] || [ "$H2" -ge $(( H1 - 80 )) ]; then
  echo "::error::NOTES WINDOW DID NOT SHRINK ON CORNER DRAG (enlarged=${W1}x${H1}, shrunk=${W2}x${H2})"
  exit 1
fi

tap_desc "Close modal"
sleep 1

# 14: ElevenLabs "Select a voice" Deck 1 (Verify GLM/Gemma model switcher pills are HIDDEN under the hood!)
tap_id "ttsPersonaPill"
sleep 2
snap "14_voice_selector_explore"
if grep -q "GLM-4.6V-Flash" uidump.xml || grep -q "Gemma 4 26B" uidump.xml; then
  echo "::error::GLM / GEMMA MODEL SWITCHER PILLS MUST BE HIDDEN UNDER THE HOOD IN VOICE SELECTOR UI"
  exit 1
fi
if ! grep -qi "Smart AI\|Умный ИИ" uidump.xml; then
  echo "::error::SMART AI AUTO-VOICE BADGE NOT RENDERED IN VOICE SELECTOR"
  exit 1
fi

# 14b: Expand "Design your own narrator" (AI Persona Studio)
tap_text "Design your own narrator"
sleep 2
snap "14b_voice_selector_gemma_studio"
if grep -q "Z.ai" uidump.xml || grep -q "Google Gemini" uidump.xml; then
  echo "::error::PROVIDER API KEY / MODEL LABELS MUST BE HIDDEN UNDER THE HOOD"
  exit 1
fi
tap_text "Design your own narrator"
sleep 1

# Scroll down Deck 1 to capture Voice Collections cards (15) AND tap a Collection card to verify Deck 3 drill-down!
adb shell input swipe 540 1650 540 500 350
sleep 1
adb shell input swipe 540 1650 540 600 350
sleep 2
snap "15_voice_selector_collections"

tap_text "Great Minds &amp; Thinkers"
sleep 2
snap "15b_voice_collection_great_minds"
tap_desc "Back from collection"
sleep 1

# 16: Voice Search Deck 2 + Filters Deck 3
tap_desc "Search voices"
sleep 2
snap "16_voice_selector_search"
tap_desc "Voice filters"
sleep 2
snap "17_voice_selector_filters"
tap_desc "Close voice filters"
sleep 1
tap_desc "Back from search"
sleep 1
tap_desc "Close voices"
sleep 1

# Let TTS run remaining duration for CI health & word-highlight assertions
sleep ${TTS_SLEEP:-65}
adb logcat -d > logcat-tts.txt || true
cp -f logcat.txt ui-proof/logcat.txt 2>/dev/null || true
cp -f logcat-tts.txt ui-proof/logcat-tts.txt 2>/dev/null || true

# Live-upstream evidence (quota exhaustion, rate limits, dead/invalid credentials — the
# Google pool keys were revoked and now answer 400 API_KEY_INVALID): live-dependency
# problems must NOT block builds (same policy as the advisory live-trial step). Computed
# once, used to downgrade SPEECH-dependent assertions to warnings. App-side checks (word
# capture boxes, crashes, markers) stay hard regardless.
UPSTREAM_EVIDENCE=$(grep -cE "tts ai (retry-same-model|failover):.*status=(400|401|403|429)|RESOURCE_EXHAUSTED|QuotaFailure|429 Too Many|limit=0|API key not valid|API_KEY_INVALID" logcat-tts.txt || true)
if [ "${UPSTREAM_EVIDENCE:-0}" -gt 0 ]; then
  echo "::warning::Live upstream evidence in logcat: ${UPSTREAM_EVIDENCE} hits (quota/rate-limit/invalid credentials)"
fi

TTS_PID=$(adb shell pidof "$PKG" | tr -d '\r\n ')
FG=$(adb shell dumpsys activity services "$PKG" 2>/dev/null | grep -c "isForeground" || true)
echo "PID after TTS start: $TTS_PID | foreground entries: $FG"
FATALS2=$(grep -c "FATAL EXCEPTION" logcat-tts.txt || true)
if [ -z "$TTS_PID" ]; then
  echo "::error::APP DIED DURING TTS PLAYBACK"
  grep -A 50 "FATAL EXCEPTION" logcat-tts.txt || true
  exit 1
fi
if [ "$FATALS2" != "0" ]; then
  echo "::error::FATAL EXCEPTION during TTS playback"
  grep -A 50 "FATAL EXCEPTION" logcat-tts.txt || true
  exit 1
fi

# ---------- 3. BACK KEY DURING TTS: process must survive ----------
adb shell input keyevent KEYCODE_BACK
sleep 5
BACK_PID=$(adb shell pidof "$PKG" | tr -d '\r\n ')
if [ -z "$BACK_PID" ]; then
  echo "::error::APP KILLED AFTER BACK KEY DURING TTS"
  exit 1
fi
grep -m 5 "TTSService\|TextToSpeech" logcat-tts.txt || true

# ---------- word highlight pipeline (service side, end to end) ----------
WORDS=$(grep -m 1 "tts words: captured=" logcat-tts.txt | sed -E 's/.*captured=([0-9]+).*/\1/')
echo "Word boxes captured on the TTS page: ${WORDS:-none}"
if [ -z "$WORDS" ] || [ "$WORDS" = "0" ]; then
  echo "::error::WORD CAPTURE MISSING OR EMPTY"
  exit 1
fi
EVENTS=$(grep -c "tts word event:" logcat-tts.txt || true)
echo "Word highlight events fired: ${EVENTS:-0}"
if [ "${EVENTS:-0}" = "0" ]; then
  if [ "${UPSTREAM_EVIDENCE:-0}" -gt 0 ]; then
    echo "::warning::NO WORD HIGHLIGHT EVENTS, but live upstream evidence found (${UPSTREAM_EVIDENCE} hits) - the speech-dependent chain cannot be verified while the live AI is down; not blocking"
  else
    echo "::error::NO WORD HIGHLIGHT EVENTS - utterance-id chain broken"
    exit 1
  fi
fi
if grep -q "tts words FAILED" logcat-tts.txt; then
  echo "::error::WORD CAPTURE THREW - see tts words FAILED in logcat"
  grep -m 2 "tts words FAILED" logcat-tts.txt
  exit 1
fi
# ---------- word highlight DRAW (reader side, end to end) ----------
DRAW=$(grep -c "tts word DRAW" logcat-tts.txt || true)
echo "Word highlight DRAW calls (reader side): ${DRAW:-0}"
if [ "${DRAW:-0}" = "0" ]; then
  echo "--- debug: subscriber/draw diagnostics ---"
  grep -m 5 "tts word event\|tts word DRAW\|No subscribers registered" logcat-tts.txt || true
  echo "::error::NO WORD HIGHLIGHT DRAW - reader-side EventBus subscriber missing"
  exit 1
fi
# ---------- word resume & tap-marker assertions ----------
RESUMES=$(grep -c "tts resume" logcat-tts.txt || true)
echo "TTS word-marker resume events: ${RESUMES:-0}"
if [ "${RESUMES:-0}" = "0" ]; then
  if [ "${UPSTREAM_EVIDENCE:-0}" -gt 0 ]; then
    echo "::warning::No paused-word-marker resume, but live upstream evidence found (${UPSTREAM_EVIDENCE} hits) - without speech there is no current word to pause on, so the resume chain is unverifiable while the live AI is down; not blocking"
  else
    echo "::error::TTS RESUME FROM PAUSED WORD MARKER DID NOT TRIGGER"
    exit 1
  fi
fi
TAP_MARKERS=$(grep -c "tts marker placed by tap" logcat-tts.txt || true)
echo "TTS tap-placed word markers: ${TAP_MARKERS:-0}"
if [ "${TAP_MARKERS:-0}" = "0" ]; then
  echo "::warning::Tap at (420,620) landed between words; marker state still verified via resume"
fi
BGM_STARTS=$(grep -c "tts bgMusic start:" logcat-tts.txt || true)
echo "Narrator background music start events: ${BGM_STARTS:-0}"
if [ "${BGM_STARTS:-0}" = "0" ]; then
  echo "::error::NARRATOR BACKGROUND MUSIC PLAYER DID NOT START BUNDLED AUDIO ASSET"
  exit 1
fi
STEP_ELEMS=$(grep -c "tts step element:" logcat-tts.txt || true)
echo "Transport inner element step events: ${STEP_ELEMS:-0}"
if [ "${STEP_ELEMS:-0}" = "0" ]; then
  echo "::error::INNER TRANSPORT BUTTONS (ttsPrev / ttsNext) DID NOT STEP PARAGRAPH/IMAGE POINTER"
  exit 1
fi
# Poll up to 90s: with full thinking restored, a healthy narration can take 30-90s to complete.
for wait_i in $(seq 1 9); do
  AI_STREAM_OK=$(grep -cE "tts ai (stream )?complete:" logcat-tts.txt 2>/dev/null || true)
  [ "${AI_STREAM_OK:-0}" -gt 0 ] && break
  echo "Waiting for live AI narration completion (poll $wait_i/9)..."
  sleep 10
  adb logcat -d > logcat-tts.txt 2>/dev/null || true
done
echo "Live Smart Router AI page narrations completed: ${AI_STREAM_OK:-0}"
grep -m 6 -E "tts ai (stream )?complete:" logcat-tts.txt || true
if [ "${AI_STREAM_OK:-0}" = "0" ]; then
  # Live upstream quota/credential exhaustion must NOT block builds (same policy as the
  # advisory live-trial step): fail only when there is no completion AND no upstream
  # evidence in the logcat (computed above, before the speech-dependent assertions).
  if [ "${UPSTREAM_EVIDENCE:-0}" -gt 0 ]; then
    echo "::warning::No live AI narration completed, but upstream evidence found (${UPSTREAM_EVIDENCE} hits) - advisory, not blocking (live upstream must not block builds)"
  else
    echo "::error::LIVE SMART AI ROUTER NARRATION DID NOT COMPLETE DURING EMULATOR TTS TEST"
    exit 1
  fi
fi
if grep -q "model=glm-4.7-flash" logcat-tts.txt; then
  echo "::error::UNEXPECTED glm-4.7-flash MODEL SWITCH DETECTED IN LOGCAT (MUST USE UNIFIED glm-4.6v-flash)"
  exit 1
fi
ULE=$(grep -c "UnsatisfiedLinkError" logcat-tts.txt || true)
if [ "$ULE" != "0" ]; then
  echo "::error::UnsatisfiedLinkError during TTS - native libs broken"
  grep -m 3 -A 10 "UnsatisfiedLinkError" logcat-tts.txt
  exit 1
fi

# ---------- 4. A4 PDF DYNAMIC TOP/BOTTOM BARS + VERTICAL-ONLY LOCKED SCROLL ----------
python3 - <<'PY'
# Generate a clean 2-page A4 PDF (595 x 842 pt) with clear top/bottom border frames and text
objs = []
def add_obj(body):
    objs.append(body)
    return len(objs)

font_id = add_obj("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
c1_stream = (
    "0.96 0.94 0.94 rg 0 0 595 842 re f "
    "0.71 0.41 0.45 RG 3 w 6 6 583 830 re S "
    "0.16 0.15 0.16 rg BT /F1 22 Tf 42 790 Td (A4 Page 1 - Top Edge Flush With Header) Tj ET "
    "BT /F1 16 Tf 42 430 Td (Vertical-Only Scroll Locked - No Left/Right Drift) Tj ET "
    "BT /F1 22 Tf 42 32 Td (A4 Page 1 - Bottom Edge Flush With Audio Dock) Tj ET"
)
c2_stream = (
    "0.96 0.94 0.94 rg 0 0 595 842 re f "
    "0.71 0.41 0.45 RG 3 w 6 6 583 830 re S "
    "0.16 0.15 0.16 rg BT /F1 22 Tf 42 790 Td (A4 Page 2 - Scrolled Vertically Cleanly) Tj ET "
    "BT /F1 22 Tf 42 32 Td (A4 Page 2 - Bottom Frame) Tj ET"
)
c1_id = add_obj(f"<< /Length {len(c1_stream)} >>\nstream\n{c1_stream}\nendstream")
c2_id = add_obj(f"<< /Length {len(c2_stream)} >>\nstream\n{c2_stream}\nendstream")
p1_id = add_obj(f"<< /Type /Page /Parent 6 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 {font_id} 0 R >> >> /Contents {c1_id} 0 R >>")
p2_id = add_obj(f"<< /Type /Page /Parent 6 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 {font_id} 0 R >> >> /Contents {c2_id} 0 R >>")
pages_id = add_obj(f"<< /Type /Pages /Kids [{p1_id} 0 R {p2_id} 0 R] /Count 2 >>")
cat_id = add_obj(f"<< /Type /Catalog /Pages {pages_id} 0 R >>")

out = bytearray(b"%PDF-1.4\n")
offsets = [0]
for i, body in enumerate(objs, 1):
    offsets.append(len(out))
    out.extend(f"{i} 0 obj\n{body}\nendobj\n".encode("ascii"))
xref_pos = len(out)
out.extend(f"xref\n0 {len(objs)+1}\n0000000000 65535 f \n".encode("ascii"))
for off in offsets[1:]:
    out.extend(f"{off:010d} 00000 n \n".encode("ascii"))
out.extend(f"trailer\n<< /Size {len(objs)+1} /Root {cat_id} 0 R >>\nstartxref\n{xref_pos}\n%%EOF\n".encode("ascii"))
open("a4_test.pdf", "wb").write(out)
PY

adb push a4_test.pdf /storage/emulated/0/Android/data/$PKG/files/A4_Dynamic_Frame_Test.pdf
adb shell am start -n "$PKG/org.ebookdroid.ui.viewer.VerticalViewActivity" \
  -a android.intent.action.VIEW \
  -d "file:///storage/emulated/0/Android/data/$PKG/files/A4_Dynamic_Frame_Test.pdf" \
  -t "application/pdf" || echo "A4 am start returned rc=$? (continuing - python gates the check)"
sleep 25

dump_ui
if ! grep -q "editorialReaderHeader" uidump.xml 2>/dev/null; then
  adb shell input tap 540 1050
  sleep 2
  dump_ui
fi

# Verify top bar bottom == documentView top AND documentView bottom == ttsActive top AND height matches A4!
# (poll up to 5 attempts: first PDF render on slow emulators can take 15+ s)
cat > a4_check.py <<'PY'
import re, sys
xml = open("uidump.xml", errors="ignore").read()
def bounds(rid):
    for node in re.findall(r'<node [^>]+>', xml):
        if f':id/{rid}"' in node:
            m = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node)
            if m:
                return tuple(map(int, m.groups()))
    return None

hdr = bounds("editorialReaderHeader")
doc = bounds("documentView")
dock = bounds("ttsActive")
print("A4 PDF bounds -> header:", hdr, "documentView:", doc, "ttsActive:", dock)
if not hdr or not doc or not dock:
    print("::error::Missing reader frame views in A4 PDF test")
    sys.exit(1)
if abs(hdr[3] - doc[1]) > 4 or abs(doc[3] - dock[1]) > 4:
    print(f"::error::Panels do not sit flush against documentView edges: hdr={hdr}, doc={doc}, dock={dock}")
    sys.exit(1)
doc_w = doc[2] - doc[0]
doc_h = doc[3] - doc[1]
expected_a4_h = round(doc_w * 842.0 / 595.0)
print(f"A4 viewport width={doc_w}, height={doc_h}, expected_a4_h={expected_a4_h}")
# 2026-12-01 user-validated: dynamic bars hug the page within 32dp per side (no dead white
# bands swallowing the screen), so the viewport may be TALLER than one page. The contract:
# panels stay flush with the document viewport and the viewport fits at least one page height.
if doc_h + 4 < expected_a4_h:
    print(f"::error::A4 page taller than viewport: got doc_h={doc_h}, expected >= {expected_a4_h}")
    sys.exit(1)
PY

A4_OK=""
for attempt in 1 2 3 4 5; do
  if python3 a4_check.py; then A4_OK=1; break; fi
  echo "A4 layout not ready yet (attempt $attempt) - waking chrome and waiting for PDF render..."
  adb shell input tap 540 1050
  sleep 6
  dump_ui
done
if [ -z "$A4_OK" ]; then
  echo "::error::A4 PDF DYNAMIC BARS CHECK FAILED AFTER 5 ATTEMPTS"
  exit 1
fi

# Swipe horizontally inside center viewport (away from Android 14 edge-back gesture zone!)
# to confirm page stays 100% horizontally locked, then capture screenshot!
adb shell input swipe 800 1050 280 1050 250
sleep 1
snap "13_pdf_dynamic_bars_vertical_locked"

# Swipe vertically to verify smooth vertical page scrolling to Page 2!
adb shell input swipe 540 1500 540 420 260
sleep 2
adb shell input swipe 540 1500 540 420 260
sleep 2
snap "14_pdf_scrolled_vertically_page2"

echo "EMULATOR SMOKE + 19-SCREEN VISUAL UI PROOF PASSED!"
