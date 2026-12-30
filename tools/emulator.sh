#!/usr/bin/env bash
# shellcheck disable=SC2016 # Guest shell snippets must expand inside the container.
# start stays attached. In a second shell use "adb <device command>" or "stop".
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
image=herald-emu:36
name=herald-emu
label=co.tbrkr.herald.emulator
docker=(sudo -n docker)
d() { "${docker[@]}" "$@"; }
usage() { echo "usage: $0 start | stop | adb <args> | checks <out/apk> <evidence.md> [E01 ...] | ocr-pair --layout <sw> <sh> | ocr-pair <before.png> <code.png> [--mask N]" >&2; exit 2; }
owned() { d container inspect -f "{{index .Config.Labels \"$label\"}}" "$name"; }
serial=emulator-5554
cmd=${1:-}
# The pairing reader shared by ocr-pair and the live runner (plan.md "Unattended emulator runner").
# It never logs or stores a code: callers print it once to stdout or compare it in memory.
read -r -d '' reader_py <<'PYTHON' || true
import io
import subprocess
from PIL import Image, ImageChops

def px(size, thousandths):
    return (size * thousandths + 500) // 1000

def layout(sw, sh):
    width, height = px(sw, 340), px(sh, 352)
    left, top = (sw - width + 1) // 2, (sh - height + 1) // 2
    box_width, box_height = px(sh, 45), px(sh, 60)
    gap, group_gap = px(sh, 8), px(sh, 20)
    row_width = 6 * box_width + 4 * gap + group_gap
    x = left + (width - row_width + 1) // 2
    y = top + sum(px(sh, slot) for slot in (30, 40, 16, 45, 8, 30, 24))
    boxes = []
    for i in range(6):
        boxes.append((x, y, box_width, box_height))
        x += box_width + (group_gap if i == 2 else gap)
    return (left, top, width, height), boxes

def pairing_shown(before, frame, boxes):
    # Only the six digit boxes count: shadow and the rest of the screen are ignored.
    if before.size != frame.size:
        return False
    for x, y, w, h in boxes:
        area = (x, y, x + w, y + h)
        bands = [band.point(lambda v: 255 if v > 24 else 0)
                 for band in ImageChops.difference(before.crop(area), frame.crop(area)).split()]
        changed = ImageChops.lighter(ImageChops.lighter(bands[0], bands[1]), bands[2]).histogram()[255]
        if changed * 20 < w * h:
            return False
    return True

def read_digit(frame, box):
    x, y, w, h = box
    ix, iy = (w * 15 + 50) // 100, (h * 15 + 50) // 100
    gray = frame.crop((x + ix, y + iy, x + w - ix, y + h - iy)).convert("L")
    low, high = gray.getextrema()
    if high - low < 60:
        return None
    gray = gray.resize((gray.width * 4, gray.height * 4), Image.LANCZOS)
    cut = (low + high) // 2
    ink = gray.point(lambda v: 0 if v > cut else 255)
    page = Image.new("L", (ink.width + 40, ink.height + 40), 255)
    page.paste(ink, (20, 20))
    stream = io.BytesIO()
    page.save(stream, "PNG")
    # Single-character mode first; some glyphs need the single-word mode (psm 8).
    for mode in ("10", "8"):
        result = subprocess.run(["tesseract", "stdin", "stdout", "--psm", mode,
                                 "-c", "tessedit_char_whitelist=0123456789"],
                                input=stream.getvalue(), capture_output=True, timeout=30)
        text = result.stdout.decode().strip() if result.returncode == 0 else ""
        if len(text) == 1 and text in "0123456789":
            return text
    return None

def read_code(before, frame, mask=None):
    _, boxes = layout(*frame.size)
    if not pairing_shown(before, frame, boxes):
        return None
    if mask is not None:
        x, y, w, h = boxes[mask - 1]
        frame = frame.copy()
        frame.paste((0, 0, 0), (x, y, x + w, y + h))
    digits = [read_digit(frame, box) for box in boxes]
    return None if None in digits else "".join(digits)
PYTHON
case "$cmd" in
    ocr-pair)
        if [[ $# == 4 && $2 == --layout ]]; then
            [[ $3 =~ ^[1-9][0-9]*$ && $4 =~ ^[1-9][0-9]*$ ]] || usage
            d run --rm --memory 1g --cpus 1 --pull=never -i --network none "$image" python3 -c "$reader_py
import sys
body, boxes = layout(int(sys.argv[1]), int(sys.argv[2]))
print('body', *body)
for number, box in enumerate(boxes, start=1):
    print('box', number, *box)" "$3" "$4"
            exit
        fi
        [[ $# == 3 || ($# == 5 && $4 == --mask && $5 =~ ^[1-6]$) ]] || usage
        before=$(realpath -e -- "$2") && frame=$(realpath -e -- "$3") || usage
        [[ -f $before && -f $frame ]] || usage
        # One offline extraction: no AVD, bridge or KVM; only the two frames are mounted.
        # --log-driver=none: the code goes to the caller's stdout only, never to a daemon log copy.
        d run --rm --memory 1g --cpus 1 --pull=never --network none --log-driver=none -v "$before:/frames/before.png:ro" -v "$frame:/frames/code.png:ro" \
            "$image" python3 -c "$reader_py
import sys
from PIL import Image
mask = int(sys.argv[1]) if sys.argv[1] else None
code = read_code(Image.open('/frames/before.png').convert('RGB'), Image.open('/frames/code.png').convert('RGB'), mask)
if code is None:
    sys.exit('pairing panel not shown or a box is unreadable')
print(code)" "${5:-}"
        exit ;;
    stop)
        [[ $# == 1 && $(owned) == "$root" ]] || exit 1
        d stop "$name" >/dev/null
        exit ;;
    adb)
        shift
        [[ $# -gt 0 && $(owned) == "$root" ]] || exit 1
        case "$1" in
            shell|exec-out|install|uninstall|logcat|push|pull|get-state|forward|reverse|bugreport|devices) ;;
            *) echo "expected a local emulator device command" >&2; exit 2 ;;
        esac
        exec "${docker[@]}" exec -i "$name" adb -s "$serial" "$@" ;;
    checks)
        [[ $# -ge 3 ]] || usage
        # Scenes named after the evidence file run alone, with the scenes they need. None named: all of them.
        scenes=("${@:4}")
        for scene in ${scenes[@]+"${scenes[@]}"}; do
            grep -qE "^    \\(\"$scene\", " -- "$0" && [[ $scene =~ ^E[0-9]+$ ]] || { echo "no scene $scene" >&2; usage; }
        done
        apk=$(realpath -e -- "$2")
        [[ -f $apk && $apk == "$root/out/"*.apk ]] || usage
        evidence=$(realpath -m -- "$3")
        [[ $evidence == *.md ]] || usage ;;
    start) [[ $# == 1 ]] || usage ;;
    *) usage ;;
esac

# Each checks run gets its own container, capped at 4 CPUs and 6 GB, so runs can overlap with
# builds, tests and each other. Wait only while the host is short of memory, at most 10 minutes.
quiet() {
    local attempt available
    for ((attempt=0; attempt<=20; attempt++)); do
        available=$(free -g | awk '/^Mem:/ {print $7}')
        ((available >= 8)) && return
        echo "Waiting for memory: ${available} GB available, 8 GB needed" >&2
        ((attempt < 20)) || return 1
        sleep 30
    done
}

umask 077
tmp=$(mktemp -d "${TMPDIR:-/tmp}/herald-emu.XXXXXX")
# start keeps the fixed name for stop and adb; each checks run gets its own.
if [[ $cmd == checks ]]; then name=herald-emu-${tmp##*.}; fi
network=
cid=
relay_pid=
cleanup() {
    local rc=$?
    trap - EXIT HUP INT TERM
    if [[ -n $relay_pid ]]; then
        kill "$relay_pid" 2>/dev/null || true
        wait "$relay_pid" 2>/dev/null || true
    fi
    if [[ -n $cid ]] && d container inspect "$cid" >/dev/null 2>&1; then
        d rm -f "$cid" >/dev/null || rc=1
    fi
    if [[ -n $network ]]; then d network rm "$network" >/dev/null || rc=1; fi
    rm -rf -- "$tmp"
    exit "$rc"
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

if [[ $cmd == checks ]]; then
    # Replace an older passing result even when setup fails before the first reading.
    mkdir -p "$(dirname "$evidence")"
    printf '# Herald Android TV emulator check\n\nAPK SHA-256: %s\n\n' "$(sha256sum "$apk" | cut -d' ' -f1)" > "$evidence"
    if ((${#scenes[@]})); then
        printf '**Partial run: only %s and the scenes they need. This is not a full check.**\n\n' "${scenes[*]}" >> "$evidence"
    fi
    # E31 to E33 install the Herald Remote Keys add-on from the same out/ (PLAN-20261215-remote-keys-addon T07).
    printf 'Herald Remote Keys add-on APK SHA-256 (out/herald-remote-keys.apk, installed by E31, E32 and E33): %s\n\n' \
        "$(sha256sum "$root/out/herald-remote-keys.apk" | cut -d' ' -f1)" >> "$evidence"
    if ((${#scenes[@]} == 0)) || [[ " ${scenes[*]-} " == *' E33 '* ]]; then
        printf 'Play edition with remote buttons APK SHA-256 (out/herald-play-remote-universal.apk, installed by E33): %s\n\n' \
            "$(sha256sum "$root/out/herald-play-remote-universal.apk" | cut -d' ' -f1)" >> "$evidence"
    fi
    printf '## Readings\n\n' >> "$evidence"
fi
pro=
if [[ $cmd == checks ]] && { ((${#scenes[@]} == 0)) || [[ " ${scenes[*]-} " == *' E32 '* ]] || [[ " ${scenes[*]-} " == *' E35 '* ]]; }; then
    # The signed fixture build is itself a heavy job. Recheck again before startup.
    quiet
    # E32 and E35's disposable Pro fixture (PLAN-20261215-remote-keys-addon T07): a temporary copy of this tree whose only
    # change is LicenseToken's public key, replaced by an ephemeral P-256 key that signs one test license. The copy
    # builds with tools/build.sh, so it is release-signed like out/: it updates the installed Herald and keeps the
    # add-on's signature match. Nothing in the repository accepts a test license. Key, token and copy stay in $tmp.
    pro=$tmp/pro
    mkdir -p "$pro/src"
    # Android compilation, offline Java tests and the cold build-image context.
    tar -C "$root" --exclude=node_modules --exclude=.venv --exclude=__pycache__ \
        --exclude=.gradle --exclude=.cache -cf - app addon tools tests/fixtures docs/WITHOUT_HOME_ASSISTANT.md \
        | tar -C "$pro/src" -xf -
    openssl ecparam -name prime256v1 -genkey -noout -out "$pro/key.pem"
    spki=$(openssl ec -in "$pro/key.pem" -pubout -outform DER 2>/dev/null | base64 -w0)
    python3 - "$pro/src/app/src/co/tbrkr/herald/LicenseToken.java" "$spki" <<'PY'
import re
import sys
path, key = sys.argv[1], sys.argv[2]
with open(path) as source:
    text = source.read()
text, count = re.subn(r'(PUBLIC_KEY_B64 =\s*")[A-Za-z0-9+/]+=*(")', lambda m: m.group(1) + key + m.group(2), text)
if count != 1:
    sys.exit("LicenseToken.PUBLIC_KEY_B64 not found once")
with open(path, "w") as source:
    source.write(text)
PY
    payload=$(printf '{"v":1,"tier":"pro","id":"emulator_fixture","iat":%s}' "$(date +%s)" | basenc --base64url -w0 | tr -d '=')
    signature=$(printf 'HRLD1.%s' "$payload" | openssl dgst -sha256 -sign "$pro/key.pem" | basenc --base64url -w0 | tr -d '=')
    printf 'HRLD1.%s.%s\n' "$payload" "$signature" > "$pro/token"
    rm -f "$pro/key.pem"
    if ! DOCKER="${docker[*]}" "$pro/src/tools/build.sh" > "$pro/build.log" 2>&1; then
        tail -20 "$pro/build.log" >&2
        echo 'Pro fixture build failed' >&2
        exit 1
    fi
    printf 'Pro fixture for E32 and E35: a temporary copy with an ephemeral license public key, universal APK SHA-256 %s, ' \
        "$(sha256sum "$pro/src/out/herald-universal.apk" | cut -d' ' -f1)" >> "$evidence"
    printf 'remote-shortcut APK SHA-256 %s.\n\n' \
        "$(sha256sum "$pro/src/out/herald-remote-shortcut.apk" | cut -d' ' -f1)" >> "$evidence"
fi
quiet
if ! d image inspect "$image" >/dev/null 2>&1; then
    d build --force-rm -t "$image" "$root/tools/emulator"
    quiet
fi
relay_mount=()
if [[ $cmd == checks ]] && { ((${#scenes[@]} == 0)) || [[ " ${scenes[*]-} " == *' E35 '* ]]; }; then
    mkdir -p "$tmp/relay"
    chmod 755 "$tmp/relay"
    node "$root/tests/away/stub_relay.mjs" --socket "$tmp/relay/relay.sock" >"$tmp/relay.log" 2>&1 &
    relay_pid=$!
    for ((i=0; i<50; i++)); do
        [[ -S "$tmp/relay/relay.sock" ]] && break
        sleep 0.1
    done
    if [[ ! -S "$tmp/relay/relay.sock" ]]; then
        cat "$tmp/relay.log" >&2
        echo 'stub_relay failed to create socket' >&2
        exit 1
    fi
    chmod 666 "$tmp/relay/relay.sock"
    relay_mount=(-v "$tmp/relay:/relay")
fi
network=$(d network create --driver bridge --internal --label "$label=$root" "herald-emu-${tmp##*.}")
cid=$(d create --init --name "$name" --label "$label=$root" --device /dev/kvm \
    --cpus 4 --memory 6g --network "$network" -v "$root/out:/apk:ro" "${relay_mount[@]}" "$image" sleep infinity)
d start "$cid" >/dev/null
inside() { d exec "$cid" "$@"; }
inside emulator -accel-check | tee "$tmp/accel"
grep -Ei 'KVM.*(usable|can be used)' "$tmp/accel" >/dev/null
inside adb start-server
emu_revision=$(inside awk -F= '/^Pkg.Revision/{print $2}' /opt/android-sdk/emulator/source.properties)
tv_revision=$(inside awk -F= '/^Pkg.Revision/{print $2}' /opt/android-sdk/system-images/android-36/android-tv/x86_64/source.properties)
[[ -n $emu_revision && -n $tv_revision ]]
printf 'Installed emulator %s, TV image %s\n' "$emu_revision" "$tv_revision" >&2
booted=false
# swiftshader_indirect crashes emulator 37.3.10 when Herald's Settings opens (E04, E05 and E34): HERALD_EMU_RENDERER=guest
# runs those scenes. E15 needs swiftshader_indirect.
for renderer in ${HERALD_EMU_RENDERER:-swiftshader_indirect guest}; do
    inside sh -c 'emulator -avd herald36 -port 5554 -accel on -no-window -no-audio -no-snapshot -wipe-data -memory 2048 -cores 2 -gpu "$1" >/tmp/emulator.log 2>&1 & echo $! >/tmp/emu.pid' sh "$renderer"
    if inside timeout 600 sh -c 'while kill -0 "$(cat /tmp/emu.pid)" 2>/dev/null; do
        if [ "$(timeout 5 adb -s emulator-5554 shell getprop sys.boot_completed 2>/dev/null | tr -d "\r")" = 1 ]; then exit 0; fi
        sleep 2
    done; exit 1'; then
        booted=true
        break
    fi
    echo "$renderer failed to reach sys.boot_completed=1" >&2
    inside sh -c 'grep -E "ERROR|FATAL|PANIC" /tmp/emulator.log | tail -5' >&2
    # Restart just this container to clear the failed renderer and its child processes.
    d restart -t 1 "$cid" >/dev/null
    inside adb start-server
done
$booted || { echo 'Neither renderer booted within its deadline' >&2; exit 1; }
# On a loaded host adb can drop the device to "offline" right after the boot reading.
inside timeout 60 adb -s "$serial" wait-for-device
inside adb -s "$serial" forward tcp:7979 tcp:7979
printf 'Emulator %s, TV image %s, renderer %s\n' "$emu_revision" "$tv_revision" "$renderer" >&2
if [[ $cmd == start ]]; then
    "${docker[@]}" wait "$cid" >/dev/null &
    wait "$!"
    exit
fi
printf 'Emulator revision %s, android-36 android-tv x86_64 revision %s, renderer %s.\n\n' \
    "$emu_revision" "$tv_revision" "$renderer" >> "$evidence"
# E19 streams this H.264 clip over RTSPS (tools/emulator/testsrc.h264).
d cp "$root/tools/emulator/testsrc.h264" "$cid:/tmp/herald-testsrc.h264"
# E26 registers this uinput Bluetooth remote (tools/emulator/uinput-remote.json).
d cp "$root/tools/emulator/uinput-remote.json" "$cid:/tmp/herald-uinput-remote.json"
# E32 installs the Pro fixture over the Play universal APK, then its Remote shortcut edition, with its license.
if [[ -n $pro ]]; then
    d cp "$pro/src/out/herald-universal.apk" "$cid:/tmp/herald-pro-universal.apk"
    d cp "$pro/src/out/herald-remote-shortcut.apk" "$cid:/tmp/herald-pro-remote-shortcut.apk"
    d cp "$pro/token" "$cid:/tmp/herald-pro-token"
fi
# E31 to E33 read each bound Accessibility service's live flags with this probe (tools/emulator/A11yFlags.java),
# compiled here against android.jar and run on the guest with app_process; it never enters a Herald build.
d cp "$root/tools/emulator/A11yFlags.java" "$cid:/tmp/A11yFlags.java"
inside sh -c 'set -e
jar=$ANDROID_SDK_ROOT/platforms/android-36/android.jar
mkdir -p /tmp/a11y/classes /tmp/a11y/dex
javac --release 17 -nowarn -cp "$jar" -d /tmp/a11y/classes /tmp/A11yFlags.java
"$ANDROID_SDK_ROOT/build-tools/36.1.0/d8" --lib "$jar" --min-api 26 --output /tmp/a11y/dex /tmp/a11y/classes/*.class
adb -s emulator-5554 push /tmp/a11y/dex/classes.dex /data/local/tmp/herald-a11y.dex >/dev/null'
readings_rc=0
{ printf '%s\n' "$reader_py"; cat <<'PY'; } | d exec -i "$cid" python3 - "/apk/${apk#"$root/out/"}" ${scenes[@]+"${scenes[@]}"} >>"$evidence" || readings_rc=$?
import base64
import hashlib
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import io
import json
import os
from pathlib import Path
import re
import shlex
import signal
import socket
import threading
import ssl
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
from PIL import Image, ImageChops, ImageFilter

pkg = "co.tbrkr.herald"
activity = pkg + "/.SettingsActivity"
# Remote shortcut providers (PLAN-20261215-remote-keys-addon): the Remote shortcut edition's own service and
# the Herald Remote Keys add-on's.
ADDON = "co.tbrkr.herald.remote"
ADDON_SERVICE = ADDON + "/" + ADDON + ".RemoteKeysService"
BUILTIN_SERVICE = pkg + "/" + pkg + ".MonitorShortcut"
adb = ["adb", "-s", "emulator-5554"]
os.umask(0o077)
private = tempfile.TemporaryDirectory()
auth = Path(private.name, "header")

class ReadingError(Exception):
    pass

def require(condition, message):
    if not condition:
        raise ReadingError(message)

def command(args, data=None, timeout=30):
    result = subprocess.run(args, input=data, capture_output=True, timeout=timeout)
    require(result.returncode == 0, f"{Path(args[0]).name} exited {result.returncode}")
    return result.stdout

def shell(*args):
    return command(adb + ["shell", shlex.join(args)]).decode().strip()

cert_sha256 = None

def certificate_digests(peer):
    der = command(["openssl", "x509", "-outform", "DER"], peer)
    pub = command(["openssl", "x509", "-pubkey", "-noout"], peer)
    spki = command(["openssl", "pkey", "-pubin", "-outform", "DER"], pub)
    fingerprint = hashlib.sha256(der).hexdigest()
    pin = base64.b64encode(hashlib.sha256(spki).digest()).decode()
    return fingerprint, pin

def bootstrap():
    global cert_sha256
    require(not auth.exists() and cert_sha256 is None, "bootstrap requires a fresh client")
    raw = command(["curl", "-q", "--noproxy", "*", "--insecure", "--silent", "--fail",
                   "--max-time", "8", "https://127.0.0.1:7979/v1/info"])
    info = json.loads(raw)
    peer = command(["openssl", "s_client", "-connect", "127.0.0.1:7979"], b"", timeout=8)
    fingerprint, pin = certificate_digests(peer)
    require(fingerprint == info.get("cert_sha256") and pin == info.get("pin_sha256"),
            "certificate mismatch")
    cert_sha256 = fingerprint
    return info

def request(path, method="GET", body=None):
    status, result = call(path, method, body)
    require(status == 200, f"{path} HTTP {status}")
    require(result.get("ok") is True, f"{path} response missing ok")
    return result

def call(path, method="GET", body=None, timeout=8):
    # Like request, but answers (HTTP status, JSON body) so scenes can check error replies.
    require(cert_sha256 is not None, "certificate mismatch")
    conn = http.client.HTTPSConnection("127.0.0.1", 7979, timeout=timeout,
                                       context=ssl._create_unverified_context())
    try:
        conn.connect()
        require(hashlib.sha256(conn.sock.getpeercert(binary_form=True)).hexdigest() == cert_sha256,
                "certificate mismatch")
        headers = {}
        if auth.exists():
            headers["Authorization"] = auth.read_text().strip().split(": ", 1)[1]
        if body is not None:
            headers["Content-Type"] = "application/json"
        conn.request(method, "/v1/" + path, json.dumps(body) if body is not None else None, headers)
        reply = conn.getresponse()
        return reply.status, json.loads(reply.read())
    finally:
        conn.close()

def key(name):
    shell("input", "keyevent", "KEYCODE_" + name)
    time.sleep(0.45)

def hold(name):
    shell("input", "keyevent", "--longpress", "KEYCODE_" + name)

def ui():
    # uiautomator writes XML separately from its informational stdout.
    shell("uiautomator", "dump", "/data/local/tmp/herald-ui.xml")
    return ET.fromstring(shell("cat", "/data/local/tmp/herald-ui.xml"))

def resumed():
    records = shell("dumpsys", "activity", "activities").splitlines()
    top = [r for r in records if re.search(r"\b(?:topResumedActivity|mResumedActivity)\s*[:=]", r)]
    require(top, "dumpsys returned no resumed activity record")
    return any(activity in row for row in top)

def screenshot():
    png = command(adb + ["exec-out", "screencap", "-p"])
    return png, Image.open(io.BytesIO(png)).convert("RGB")

def ocr(image, mode):
    stream = io.BytesIO()
    image.save(stream, "PNG")
    return command(["tesseract", "stdin", "stdout", "--psm", str(mode)],
                   stream.getvalue()).decode()

def install():
    require(shell("getprop", "ro.build.version.sdk") == "36", "guest SDK differs from 36")
    require("android.software.leanback" in shell("pm", "list", "features"), "missing Leanback")
    require(b"Success" in command(adb + ["install", "-g", sys.argv[1]], timeout=120), "install failed")
    shell("appops", "set", pkg, "SYSTEM_ALERT_WINDOW", "allow")
    require("allow" in shell("appops", "get", pkg, "SYSTEM_ALERT_WINDOW"), "overlay grant missing")
    key("WAKEUP")
    info = enable_receiving()
    return f"API 36 TV, APK installed, overlay allowed, headless enable, /v1/info herald {info['version']} API 2"

def enable_receiving():
    start_settings()
    result = shell("am", "broadcast", "-a", pkg + ".action.ENABLE_RECEIVING", "-n", pkg + "/.ShellReceiver")
    require("result=-1" in result, "start refused")

    return wait_info()

def wait_info():
    def expired(signum, frame):
        raise ReadingError("Herald did not start; the saved choice is On (switch it off in Setup to stop retrying)")

    previous = signal.signal(signal.SIGALRM, expired)
    signal.alarm(20)
    try:
        while True:
            try:
                if cert_sha256 is None:
                    bootstrap()
                info = request("info")
                break
            except ReadingError as error:
                if not str(error).startswith(("curl exited", "openssl exited")):
                    raise
                refused = str(error) == "curl exited 7"
            except (OSError, http.client.HTTPException, subprocess.TimeoutExpired) as error:
                refused = isinstance(error, ConnectionRefusedError)
            if refused:
                # adb can drop the forward right after a boot: then nothing listens on our side, although Herald runs.
                command(adb + ["forward", "tcp:7979", "tcp:7979"])
            time.sleep(0.25)
    finally:
        signal.alarm(0)
        signal.signal(signal.SIGALRM, previous)
    require(info.get("app") == "herald" and info.get("api") == 2, "unexpected info identity")
    require(info.get("cert_sha256") == cert_sha256, "reported certificate changed")
    return info

def pair():
    # Open a static screen, keep a before frame, then read two fresh code frames >= 1 s apart.
    start_settings()
    time.sleep(1)
    _, before = screenshot()
    request("pair/start", "POST", {"client": "Emulator"})
    codes = []
    for reading in range(2):
        time.sleep(1.2)
        code = None
        for attempt in range(10):
            _, frame = screenshot()
            code = read_code(before, frame)
            if code is not None:
                break
            time.sleep(0.5)
        require(code is not None, "pairing panel not shown or a digit box unreadable after 10 frames")
        codes.append(code)
    require(codes[0] == codes[1], "two fresh pairing reads disagree")
    reply = request("pair/finish", "POST", {"client": "Emulator", "code": codes[0]})
    require(isinstance(reply.get("token"), str) and reply["token"], "finish missing token")
    auth.write_text("Authorization: Bearer " + reply["token"] + "\n")
    time.sleep(5.2)  # paired confirmation overlay
    require(request("status").get("api") == 2, "pinned status missing API 2")
    return "two matching OCR reads, paired client authorized at pinned /v1/status"

def bounds(node):
    values = re.fullmatch(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", node.get("bounds", ""))
    require(values is not None, "missing UI node bounds")
    return tuple(map(int, values.groups()))

def card_back(expand):
    ident = "expand-test" if expand else "back-test"
    title = "Expand notice" if expand else "Close notice"
    status = request("status")
    request("cards/clear", "POST", {"all": True})
    request("cards", "POST", {"id": ident, "title": title, "style": {"duration": 0, "focus": "auto"},
            "buttons": [{"id":"action", "label":"Select", "action":"expand" if expand else "event"}]})
    time.sleep(1)
    def card_window():
        tree = ui()
        roots = [n for n in tree.findall("node") if n.get("package") == pkg and
                 any(child.get("text") == title for child in n.iter("node"))]
        require(len(roots) == 1, "buttoned card absent from active window")
        return bounds(roots[0])
    original = card_window()
    extra = ""
    if expand:
        key("DPAD_CENTER")
        enlarged = card_window()
        require(enlarged[2]-enlarged[0] > original[2]-original[0], "card width did not expand")
        extra = f"bounds {original} to {enlarged}, "
    key("BACK")
    time.sleep(1)
    events = request(f"events?after={status['event_seq']}&wait=0")
    require(not events["gap"] and not events["reset"] and events["stream"] == status["stream"],
            "event stream changed or lost records")
    relevant = [e for e in events["events"] if e.get("id") == ident]
    ended = [e["reason"] for e in relevant if e["type"] == "card.ended"]
    require(any(e["type"] == "card.shown" for e in relevant) and ended == ["dismissed"],
            f"after one BACK, card.ended reasons {ended}")
    return extra + "one BACK, one card.ended dismissed"

def start_settings():
    shell("am", "start", "-W", "-n", activity)
    require(resumed(), "SettingsActivity did not resume")

def focused():
    # Settings buttons and rows (0.7.0+) carry an accessible name "Title, value. help" as content-desc;
    # the visible text sits in child views. Compare the title.
    matches = [n.get("text") or (n.get("content-desc") or "").split(", ")[0] for n in ui().iter("node")
               if n.get("package") == pkg and n.get("focused") == "true"]
    require(len(matches) == 1, "missing unique focused Herald control")
    return matches[0]

def move_down_to(label):
    for step in range(13):
        if focused() == label:
            return
        if step < 12:
            key("DPAD_DOWN")
    raise ReadingError(f"did not reach {label} within 12 presses")

def navigation():
    start_settings()
    require(focused() == "Setup", "Setup section did not receive focus")
    move_down_to("Categories")
    key("DPAD_RIGHT")
    first = focused()
    require(first == "General", f"first category did not receive focus (focused {first!r})")
    key("DPAD_CENTER")
    require(focused().startswith("Look"), "category editor rows missing")
    key("BACK")
    require(resumed() and focused() == first, "first BACK did not restore category list")
    key("BACK")
    require(resumed() and focused() == "Categories", "second BACK did not restore sections")
    key("BACK")
    require(not resumed(), "third BACK left SettingsActivity resumed")
    return f"rows → list ({first}) → sections (Categories) → closed, three BACK presses"

def insets():
    shell("logcat", "-c")
    # Clear the task: a settings screen that is still open resumes and logs no metrics.
    shell("am", "start", "-W", "-f", "0x10008000", "-n", activity)
    require(resumed(), "SettingsActivity did not resume")
    tree = ui()
    text = shell("logcat", "-d", "-s", "Herald:I", "*:S")
    rows = re.findall(r"settings window ((?:-?\d+ ){3}-?\d+) insets (\d+,\d+,\d+,\d+)", text)
    require(rows, "no current SettingsActivity metrics/insets")
    x,y,r,b = map(int, rows[-1][0].split())
    left,top,right,bottom = map(int, rows[-1][1].split(","))
    limit = (x+left,y+top,r-right,b-bottom)
    columns = []
    for name in ("herald_rail", "herald_content"):
        matches = [bounds(n) for n in tree.iter("node") if n.get("resource-id") == pkg + ":id/" + name]
        require(len(matches) == 1, f"expected one {name}, saw {matches}")
        columns.append(matches[0])
    rail, content = columns
    # 0.7.0 layout: rail (weight 25) | divider (sh .0015) | right pane (weight 75) holding the content
    # scroll above a footer line and key-hint bar.
    height = limit[3] - limit[1]
    divider = content[0] - rail[2]
    require((rail[0], rail[1], rail[3]) == (limit[0], limit[1], limit[3])
            and (content[1], content[2]) == (limit[1], limit[2]) and 1 <= divider <= 4
            and limit[3] - .1 * height <= content[3] < limit[3],
            f"rail/content {columns} do not fill inset bounds {limit}")
    require(abs(rail[2] - rail[0] - .25 * (limit[2] - limit[0] - divider)) <= 1,
            f"rail width differs from 25 percent: {rail}")
    suffix = "" if any((left,top,right,bottom)) else ", non-zero insets not device-verified"
    return f"window {rows[-1][0]}, insets {rows[-1][1]}, content {columns}{suffix}"

def render():
    key("HOME")
    request("cards/clear", "POST", {"all": True})
    # Classic is the opaque look; translucent looks over the launcher defeat whole-frame OCR.
    request("cards", "POST", {"id":"render-test", "title":"Copper Lantern", "look":"classic", "style":{"duration":0}})
    request("chips/render-test", "PUT", {"text":"Silver Bell", "look":"classic"})
    for attempt in range(8):
        time.sleep(1)
        png, frame = screenshot()
        words = " ".join(ocr(frame, 11).casefold().split())
        if "copper lantern" in words and "silver bell" in words:
            break
    request("cards/render-test","DELETE")
    request("chips/render-test","DELETE")
    require("copper lantern" in words and "silver bell" in words, "card and chip text not both visible in screencap")
    return f"same {frame.width}×{frame.height} screencap contains Copper Lantern and Silver Bell, SHA-256 {hashlib.sha256(png).hexdigest()}"

def chip_motion():
    """Sample the composited pill face and the shadow immediately under it during insertion."""
    look = "shadow_check"
    def put(key, caption, fill, high=False):
        request("chips/"+key,"PUT",{"text":caption, "look":look, "position":"top_left",
            "priority":"high" if high else "normal", "style":{"background":fill, "opacity":100}})
    def green(frame):
        # Search only the synthetic strip. Use channel differences to allow for Android overlay opacity.
        region = frame.crop((0,0,frame.width//2,min(frame.height,background.height//8)))
        r,g,b = region.split()
        return ImageChops.darker(ImageChops.subtract(g,r),ImageChops.subtract(g,b)).point(
            lambda value: 255 if value > 70 else 0).getbbox()
    def strip():
        # Avoid PNG encoding full 1080p frames during a 300 ms move. The native
        # screencap header on this API 36 fixture includes the color space.
        w, h = background.size
        rows = h // 8
        count = 16 + 4 * w * rows
        pixels = command(adb + ["exec-out", f"screencap | head -c {count}"])
        require(len(pixels) == count and int.from_bytes(pixels[:4],"little") == w
                and int.from_bytes(pixels[4:8],"little") == h
                and int.from_bytes(pixels[8:12],"little") == 1, "unexpected RGBA screencap")
        return Image.frombytes("RGBA",(w,rows),pixels[16:]).convert("RGB")
    def strength(background,frame,box):
        cx,y = (box[0]+box[2])//2,box[3]+3
        return background.convert("L").getpixel((cx,y)) - frame.convert("L").getpixel((cx,y))
    measured = []
    display = request("settings")["display"]
    scale = shell("settings","get","global","animator_duration_scale")
    try:
        shell("settings","put","global","animator_duration_scale","4")
        request("settings","PUT",{"display":{"night_start":"00:00","night_end":"00:00","pixel_shift":False}})
        request("cards","POST",{"id":"shadow-backdrop","message":"Shadow test","style":{"placement":"fullscreen",
            "background":"#F5F5F5","opacity":100,"focus":"never","duration":0}})
        time.sleep(.8)
        _, background = screenshot()
        for shadow in ("soft","strong"):
            request("looks/"+look,"PUT",{"name":"Shadow check","style":{"shadow":shadow,"transition_in":"fade","transition_out":"fade"}})
            put("shadow-c","Charlie","#555566")
            put("shadow-b","Bravo","#00FF00")
            time.sleep(3)
            _, still = screenshot()
            still.crop((0,0,still.width//2,still.height//6)).save("/tmp/herald-chip-shadow-"+shadow+".png")
            box = green(still)
            require(box is not None, shadow+" shadow reference face missing")
            initial_x, rest = box[0], strength(background,still,box)
            require(rest > 2, "resting shadow missing")
            # Sample the uncompressed top strip immediately after publishing. Repeat
            # the same transition if the host missed the moving frames entirely.
            for attempt in range(3):
                put("shadow-a","Alpha","#FF2255",True)
                frames = [strip() for _ in range(20)]
                time.sleep(2.5)
                end = green(screenshot()[1])
                require(end is not None, "settled chip missing")
                moving = [(img,b) for img in frames if (b := green(img)) and initial_x+2 < b[0] < end[0]-2]
                if moving:
                    break
                request("chips/shadow-a","DELETE")
                time.sleep(2.5)
            require(moving, f"no intermediate moving face between {initial_x} and {end[0]}; sample x={[green(img)[0] for img in frames if green(img)]}")
            require(any(strength(background,img,b) >= max(2,rest//3) for img,b in moving),
                    "moving chip lost its exterior shadow")
            measured.append(f"{shadow} rest {rest}, travel {max(strength(background,img,b) for img,b in moving)}")
            request("chips/shadow-a","DELETE")
            time.sleep(.05)
            put("shadow-a","Alpha","#FF2255",True)
            time.sleep(.9)
            for ident in ("shadow-a","shadow-b","shadow-c"):
                request("chips/"+ident,"DELETE")
            time.sleep(.6)
        return "chip-insert-shadow: " + ", ".join(measured)
    finally:
        request("settings","PUT",{"display":{k:display[k] for k in ("night_start","night_end","pixel_shift")}})
        if scale == "null":
            shell("settings","delete","global","animator_duration_scale")
        else:
            shell("settings","put","global","animator_duration_scale",scale)
        for ident in ("shadow-a","shadow-b","shadow-c"):
            request("chips/"+ident,"DELETE")
        request("cards/shadow-backdrop","DELETE")
        request("looks/"+look,"DELETE")

def chip_tooltips():
    look = "reading_room"
    chip_id = "tip-example"
    before = request("settings")["display"]
    color = (39, 50, 65)
    labels = ("Unloaded", "View front door camera", "Open the camera and review this delivery")
    require(len(labels[-1]) == 40, "invalid maximum-label fixture")
    samples = []
    def frame_box(frame, idle, default):
        # A default hint is charcoal at 95% opacity. The custom look below uses a solid fill.
        surface = Image.new("RGB", frame.size, (39, 41, 44) if default else color)
        expected = Image.blend(idle, surface, .95) if default else surface
        diff = ImageChops.difference(frame, expected)
        r, g, b = diff.split()
        fill = ImageChops.lighter(ImageChops.lighter(r,g), b).point(lambda n: 255 if n <= 1 else 0)
        changed = ImageChops.difference(frame,idle).convert("L").point(lambda n: 255 if n > 3 else 0)
        return ImageChops.darker(fill,changed).getbbox()
    try:
        request("settings","PUT",{"display":{"night_start":"00:00","night_end":"00:00","pixel_shift":False}})
        request("looks/"+look,"PUT",{"name":"Reading room","style":{"chip_tooltip_background":"#273241","chip_tooltip_opacity":100}})
        for index, position in enumerate(("bottom_left","bottom_left","top_right","top_left","bottom_left","bottom_right")):
            label = labels[min(index,2)]
            request("hud","PUT",{"open":False})
            request("chips/"+chip_id,"PUT",{**({"look":look} if index else {}),"visibility":"on_demand","position":position,
                "text":"Delivery","icon":"mdi:package",
                "style":{"chip_tooltip_corner":"pill"} if index else {},
                "button":{"id":"confirm","label":label}})
            request("hud","PUT",{"open":True})
            time.sleep(1)
            _, rest = screenshot()
            if index == 0:
                crop = (0, int(.885*rest.height), int(.38*rest.height), rest.height)
                samples.append(rest.crop(crop))
            key("DPAD_UP" if position.startswith("top") else "DPAD_LEFT" if position.endswith("left") else "DPAD_RIGHT")
            time.sleep(1)
            _, frame = screenshot()
            half_w, half_h = frame.width//2, frame.height//2
            x = 0 if position.endswith("left") else half_w
            y = 0 if position.startswith("top") else half_h
            region = (x,y,x+half_w,y+half_h)
            box = frame_box(frame.crop(region),rest.crop(region),index == 0)
            if box:
                box = (box[0]+x,box[1]+y,box[2]+x,box[3]+y)
            require(box is not None and box[0] >= 0 and box[2] <= frame.width, "tooltip fill missing")
            require((box[1] < frame.height/2) == position.startswith("top"), f"tooltip on wrong edge: {position}, bounds {box}")
            width = box[2]-box[0]
            if index == 0:
                short = width
            elif index == 1:
                require(width > short * 1.4, "different action labels occupy a uniform tooltip width")
            if index < 2:
                samples.append(frame.crop(crop))
        gallery = Image.new("RGB",(samples[0].width,sum(pic.height for pic in samples)))
        for index,pic in enumerate(samples):
            gallery.paste(pic,(0,index*pic.height))
        gallery.save("/tmp/herald-hud-chip-focus.webp",lossless=True)
        return "measured short/long tooltips, 40-character label and mirrored edge placement"
    finally:
        request("hud","PUT",{"open":False})
        request("chips/"+chip_id,"DELETE")
        request("looks/"+look,"DELETE")
        request("settings","PUT",{"display":{k:before[k] for k in ("night_start","night_end","pixel_shift")}})

def chip_hud():
    # Keep all scene ids local to this synthetic fixture. Test the public API and normal remote path.
    ident = "hud-check-action"
    others = ["hud-check-%d" % i for i in range(2)]  # Free allows three chips.
    monitor = "hud-check-monitor"
    cursor = request("status")["event_seq"]
    display = request("settings")["display"]
    created_monitor = False
    def presses():
        return [e for e in request(f"events?after={cursor}&wait=0")["events"]
                if e["type"] == "chip.button" and e["id"] == ident]
    try:
        request("hud","PUT",{"open":False})
        request("settings","PUT",{"display":{"hud_close_visibility":"briefly","night_start":"00:00","night_end":"00:00"}})
        request("chips/"+ident,"PUT",{"text":"Library books","position":"top_right","visibility":"on_demand",
            "button":{"id":"return","label":"Mark books returned","keep":True},"occurrence":"loan-1"})
        for item in others:
            request("chips/"+item,"PUT",{"text":"Ready","position":"top_right","priority":"high","visibility":"on_demand"})
        request("hud","PUT",{"open":True})
        time.sleep(4.5)
        key("DPAD_UP")
        time.sleep(1)
        _, frame = screenshot()
        corner = frame.crop((frame.width//2,0,frame.width,frame.height//4))
        corner.save("/tmp/herald-chip-overflow.png")
        def readable_hint():
            for image in (corner,corner.resize((corner.width*2,corner.height*2))):
                words = " ".join(ocr(image,11).lower().split())
                if "books returned" in words:
                    return True
            return False
        hold("DPAD_CENTER")
        require(not presses(), "held OK triggered a chip action")
        key("DPAD_CENTER")
        require([(e["button"],e.get("occurrence")) for e in presses()] == [("return","loan-1")], "chip-overflow wrong action")
        require(readable_hint(), "chip button worked; tooltip text missing from the corner capture")
        # docs/EXAMPLES.md: with the Close HUD hint on classic bars, Back first leaves the chip, then closes.
        key("BACK")
        require(request("hud")["open"], "first Back closed the HUD instead of leaving the chip")
        key("BACK")
        require(not request("hud")["open"], "chip-hud-close left the HUD open after the second Back")
        request("monitors","POST",{"id":monitor,"visibility":"hud","streams":"http://127.0.0.1:9/synthetic.mp4",
                "style":{"placement":"bottom_left","focus":"auto"}})
        created_monitor = True
        request("chips/"+ident,"PUT",{"text":"Library books","position":"top_right","visibility":"on_demand",
            "style":{"chip_tooltip_background":"#25A96F","chip_tooltip_opacity":100},
            "button":{"id":"return","label":"Mark books returned","keep":True},"occurrence":"loan-1"})
        request("hud","PUT",{"open":True})
        time.sleep(1)
        key("DPAD_UP")  # Nothing lies above the chip: it keeps the focus.
        key("DPAD_CENTER")
        require(len(presses()) == 2 and request("hud")["open"], "chip-hud-monitor swallowed a press")
        marker = (37,169,111)
        def has_hint_color():
            frame = screenshot()[1]
            diff = ImageChops.difference(frame,Image.new("RGB",frame.size,marker))
            r,g,b = diff.split()
            return ImageChops.lighter(ImageChops.lighter(r,g),b).histogram()[0] > 800
        for _ in range(10):
            if has_hint_color():
                break
            time.sleep(.25)
        else:
            _, image = screenshot()
            detail = " ".join(ocr(image.crop((image.width//2,0,image.width,image.height//4)),11).split())
            raise ReadingError(f"monitor chip tooltip missing before expansion (corner text: {detail})")
        key("DPAD_DOWN")
        key("DPAD_CENTER")
        labels = [node.get("text","") for node in ui().iter("node")]
        require(any("Minimize" in label for label in labels), "monitor did not expand")
        require(not has_hint_color() and len(presses()) == 2,
                "expanded monitor retained the hint or activated its chip")
        key("BACK")
        require(request("hud")["open"], "monitor control did not regain focus for expansion")
        return "faded Close HUD, chip-overflow, edge tooltip, monitor actions and Back verified"
    finally:
        if created_monitor:
            request("cards/"+monitor,"DELETE")
        request("hud","PUT",{"open":False})
        for item in others + [ident]:
            request("chips/"+item,"DELETE")
        request("settings","PUT",{"display":{k:display[k] for k in ("hud_close_visibility","night_start","night_end")}})

def chip_navigation():
    display = request("settings")["display"]
    request("settings","PUT",{"display":{"hud_close_visibility":"always"}})
    ids = ["nav-west","nav-east","nav-expiry"]
    cursor = request("status")["event_seq"]
    def put(ident, position, **extra):
        request("chips/"+ident,"PUT",{"text":ident,"position":position,"visibility":"on_demand",
                "button":{"id":"choose","label":"Select "+ident,"keep":True}, **extra})
    def presses():
        return [e["id"] for e in request(f"events?after={cursor}&wait=0")["events"]
                if e["type"] == "chip.button" and e["id"] in ids]
    def close_face():
        frame = screenshot()[1]
        return frame.crop((frame.width*2//5,frame.height*9//10,frame.width*3//5,frame.height))
    def timed_enter():
        # Bracket Android's single key-down/key-up gesture with its own wall clock.
        output = shell("sh","-c","date +%s%3N; input keyevent --duration 320 KEYCODE_ENTER && date +%s%3N")
        return [int(stamp) for stamp in output.splitlines()]
    try:
        put(ids[0],"top_left")
        put(ids[1],"top_right")
        request("hud","PUT",{"open":True})
        time.sleep(1)
        focused = close_face()
        key("DPAD_LEFT")
        idle = close_face()
        key("DPAD_CENTER")
        key("DPAD_RIGHT")
        key("DPAD_CENTER")
        key("DPAD_DOWN")  # Nothing lies below the chip: it keeps the focus.
        key("DPAD_LEFT")
        key("DPAD_CENTER")
        require(presses() == [ids[0],ids[1],ids[0]], f"wrong chip after direction change: {presses()}")
        key("DPAD_UP")  # Nothing lies above either: Close HUD takes the focus back.
        restored = close_face()
        for label, face in (("focused", focused), ("idle", idle), ("restored", restored)):
            face.save(f"/tmp/herald-e16-{label}.png")
        def changed_pixels(a,b):
            return sum(ImageChops.difference(a,b).convert("L").histogram()[9:])
        left_px, back_px, kept_px = (changed_pixels(focused,idle), changed_pixels(restored,idle),
                                     changed_pixels(restored,focused))
        require(left_px > 100 and back_px > 100 and kept_px < back_px,
                f"Close HUD focus decoration did not leave and return (focused/idle {left_px}, "
                f"restored/idle {back_px}, restored/focused {kept_px})")
        # An empty HUD closes by design. Keep passive content to isolate the expiry gesture.
        request("chips/nav-status","PUT",{"text":"Ready","position":"bottom_left","visibility":"on_demand"})
        for ident in ids[:2]:
            request("chips/"+ident,"DELETE")
        put(ids[2],"top_left", expires=12)
        time.sleep(1)
        key("DPAD_LEFT")
        timed_enter()
        time.sleep(.2)
        before = presses()
        require(before == [ids[0],ids[1],ids[0],ids[2]], f"short Enter did not activate the expiring chip: {before}")
        deadline = next(row["expires_at"] for row in request("chips")["chips"] if row["id"] == ids[2])
        remaining = deadline - int(shell("date","+%s%3N")) / 1000
        require(remaining > .3, "missed the expiry fixture's input window")
        time.sleep(remaining - .18)
        earliest_down, latest_up = timed_enter()
        # Even allowing all command overhead on either side of the gesture, the
        # deadline falls strictly after down and before up.
        require(latest_up - 320 < deadline*1000 < earliest_down + 320,
                f"gesture missed expiry: bracket={earliest_down},{latest_up} deadline={deadline*1000}")
        require(all(row["id"] != ids[2] for row in request("chips")["chips"]), "chip still present after expiry")
        require(presses() == before, f"expired press fired: {presses()}")
        require(request("hud")["open"], "expired key-up closed HUD")
        time.sleep(.7)  # Let the display reconcile its expired selection.
        key("DPAD_CENTER")
        require(not request("hud")["open"], "expiry did not return control to Close HUD")
        return "Close HUD highlight leaves and returns, direction selects both chips, expiry between Enter down/up is ignored"
    finally:
        request("hud","PUT",{"open":False})
        for ident in ids + ["nav-status"]:
            request("chips/"+ident,"DELETE")
        request("settings","PUT",{"display":{"hud_close_visibility":display["hud_close_visibility"]}})

def chip_monitor_sides():
    # A top-right HUD monitor and top-left reminders: arrows go to the nearest chip or button and stop at the
    # edge (HudNav), without pressing Expand or Dismiss.
    monitor = "sides-monitor"
    ids = ["sides-washer", "sides-dogs"]
    display = request("settings")["display"]
    cursor = request("status")["event_seq"]
    def presses():
        return [e["id"] for e in request(f"events?after={cursor}&wait=0")["events"]
                if e["type"] == "chip.button" and e["id"] in ids]
    try:
        request("settings","PUT",{"display":{"hud_close_visibility":"briefly","night_start":"00:00","night_end":"00:00"}})
        request("monitors","POST",{"id":monitor,"visibility":"hud","streams":"http://127.0.0.1:9/synthetic.mp4",
                "style":{"placement":"top_right","focus":"auto"}})
        for ident in ids:
            request("chips/"+ident,"PUT",{"text":ident,"position":"top_left","visibility":"on_demand",
                    "button":{"id":"done","label":"Done "+ident,"keep":True}})
        request("chips/sides-status","PUT",{"text":"Passive","position":"top_left","visibility":"on_demand"})
        # A row draws newest first: left to right in the board's order.
        left, right = [row["id"] for row in request("chips")["chips"] if row["id"] in ids]
        request("hud","PUT",{"open":True})
        time.sleep(2)
        key("DPAD_CENTER")  # A camera that opens with the HUD leaves the focus on the first chip with a button.
        require(presses() == [left], f"the HUD did not start on the first chip: {presses()}")
        key("DPAD_RIGHT")   # -> the chip next to the camera
        key("DPAD_RIGHT")   # -> Expand
        key("DPAD_RIGHT")   # -> Dismiss
        key("DPAD_RIGHT")   # nothing to the right: Dismiss keeps the focus
        key("DPAD_LEFT")    # -> Expand
        key("DPAD_LEFT")    # -> the nearest chip, also the last one used
        key("DPAD_CENTER")
        require(presses() == [left, right], f"Left from Expand did not select the nearest chip: {presses()}")
        key("DPAD_LEFT")    # -> the first chip
        key("DPAD_LEFT")    # the passive chip takes no focus: the first chip keeps it
        key("DPAD_CENTER")
        require(presses() == [left, right, left], f"Left did not end on the first chip: {presses()}")
        key("DPAD_RIGHT")
        key("DPAD_RIGHT")   # -> Expand again
        labels = [node.get("text","") for node in ui().iter("node")]
        require(any("Expand" in label for label in labels) and not any("Minimize" in label for label in labels),
                "a sideways press expanded the monitor")
        require(request("cards/"+monitor)["focused"] and request("hud")["open"], "monitor lost the remote or the HUD closed")
        return "HUD starts on the first chip, arrows reach Expand and Dismiss and return to the nearest chip, both edges keep the focus; monitor stayed minimized"
    finally:
        request("hud","PUT",{"open":False})
        request("cards/"+monitor,"DELETE")
        for ident in ids + ["sides-status"]:
            request("chips/"+ident,"DELETE")
        request("settings","PUT",{"display":{k:display[k] for k in ("hud_close_visibility","night_start","night_end")}})

def camera_failures():
    # Real Media3 failures name their reason on the TV and in card.media (PLAN-20261204-camera-host-reach T04).
    address = socket.gethostbyname(socket.gethostname())
    stop = threading.Event()
    rtsp = socket.socket()
    rtsp.bind((address, 0))
    rtsp.listen(8)
    rtsp.settimeout(0.5)

    def answer(conn):
        with conn:
            conn.settimeout(15)
            data = b""
            try:
                while not stop.is_set():
                    while b"\r\n\r\n" not in data:
                        chunk = conn.recv(4096)
                        if not chunk:
                            return
                        data += chunk
                    head, data = data.split(b"\r\n\r\n", 1)
                    lines = head.decode("latin-1").split("\r\n")
                    method, target = lines[0].split(" ")[:2]
                    cseq = next((l.split(":", 1)[1].strip() for l in lines[1:] if l.lower().startswith("cseq:")), "0")
                    if method == "OPTIONS":
                        reply = f"RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\nPublic: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN\r\n\r\n"
                    elif target.endswith("/locked"):
                        reply = f'RTSP/1.0 401 Unauthorized\r\nCSeq: {cseq}\r\nWWW-Authenticate: Basic realm="herald"\r\n\r\n'
                    else:
                        reply = f"RTSP/1.0 404 Not Found\r\nCSeq: {cseq}\r\n\r\n"
                    conn.sendall(reply.encode())
            except OSError:
                return

    def accept():
        while not stop.is_set():
            try:
                conn, _ = rtsp.accept()
            except socket.timeout:
                continue
            except OSError:
                return  # The scene closed the socket.
            threading.Thread(target=answer, args=(conn,), daemon=True).start()

    class Missing(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_GET(self):
            self.send_error(404)

    rtsp_port = rtsp.getsockname()[1]
    readings = []
    with ThreadingHTTPServer((address, 0), Missing) as web:
        threads = [threading.Thread(target=accept, daemon=True), threading.Thread(target=web.serve_forever, daemon=True)]
        for thread in threads:
            thread.start()
        try:
            # (card id, source, failure key, caption line, word the screen must show)
            cases = [
                ("fail-host", "rtsp://no-such-camera.invalid:8554/front", "host", "Can't find no-such-camera.invalid", "find"),
                ("fail-port", f"rtsp://{address}:1/front", "connect", f"Can't connect to {address}:1", "connect"),
                ("fail-rtsp-404", f"rtsp://{address}:{rtsp_port}/missing", "not_found", "Stream not found", "not found"),
                ("fail-rtsp-401", f"rtsp://{address}:{rtsp_port}/locked", "login", "Login refused", "login refused"),
                ("fail-http-404", f"http://{address}:{web.server_port}/missing.mp4", "not_found", "Stream not found", "not found"),
                ("fail-monitor", "rtsp://no-such-camera.invalid:8554/front", "host", "Can't find no-such-camera.invalid", "find"),
            ]
            for ident, url, reason, line, keyword in cases:
                cursor = request("status")["event_seq"]
                if ident == "fail-monitor":
                    request("monitors", "POST", {"id": ident, "streams": [{"url": url, "timeout": 60}]})
                else:
                    request("cards", "POST", {"id": ident, "title": "Camera check", "video": {"url": url, "timeout": 60},
                                              "style": {"duration": 0}})
                try:
                    failed = None
                    for _ in range(90):
                        failed = next((e for e in request(f"events?after={cursor}&wait=0")["events"]
                                       if e["type"] == "card.media" and e.get("id") == ident and e.get("state") == "failed"), None)
                        if failed:
                            break
                        time.sleep(0.5)
                    require(failed, f"{ident}: no card.media failure")
                    require(failed.get("failure") == reason, f"{ident}: failure {failed.get('failure')!r}, want {reason}")
                    if ident == "fail-monitor":
                        # A monitor's window is in the accessibility tree: read its caption exactly.
                        shown = []
                        for _ in range(10):
                            shown = [n.get("text", "") for n in ui().iter("node") if line in n.get("text", "")]
                            if "Reconnecting…\n" + line in shown:
                                break
                            time.sleep(0.5)
                        require("Reconnecting…\n" + line in shown, f"{ident}: caption {shown!r}")
                    else:
                        # A pop-up card's window is not: read its caption from the screen.
                        words = ""
                        for _ in range(6):
                            _, frame = screenshot()
                            words = " ".join(re.sub(r"[^a-z0-9.:\- ]", "", ocr(frame.crop(
                                (frame.width // 2, 0, frame.width, frame.height // 2)), 11).casefold()).split())
                            if "unavailable" in words and keyword in words:
                                break
                            time.sleep(0.5)
                        require("unavailable" in words and keyword in words, f"{ident}: screen text {words!r}")
                    readings.append(f"{ident} {reason}")
                finally:
                    request("cards/" + ident, "DELETE")
            camera = request("status").get("last_camera") or {}
            require(camera.get("failure") == "host", f"camera status failure {camera.get('failure')!r}")
            return "captions and card.media failure: " + ", ".join(readings) + "; monitor keeps the reason under Reconnecting…"
        finally:
            stop.set()
            web.shutdown()
            rtsp.close()

def camera_rtsps():
    # rtsps plays on the TV through CameraTls: pinned to the certificate, or under the system's trust
    # (PLAN-20261204-rtsps-direct). The server streams tools/emulator/testsrc.h264
    # (ffmpeg testsrc, 320x180, 10 fps, baseline, repeat-headers) as RTP inside the TLS connection,
    # and names itself rtsps:// in Content-Base and RTP-Info, which Media3 must still match.
    require("rtsps" in request("status").get("video_schemes", []), "status does not list rtsps")
    address = socket.gethostbyname(socket.gethostname())
    folder = tempfile.mkdtemp()
    command(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes",
             "-subj", "/CN=camera", "-days", "2", "-keyout", f"{folder}/key.pem", "-out", f"{folder}/cert.pem"],
            b"", timeout=30)
    with open(f"{folder}/cert.pem") as pem:
        pin = hashlib.sha256(ssl.PEM_cert_to_DER_cert(pem.read())).hexdigest()
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(f"{folder}/cert.pem", f"{folder}/key.pem")
    with open("/tmp/herald-testsrc.h264", "rb") as clip:
        nals = [n for n in re.split(b"\x00\x00\x00\x01|\x00\x00\x01", clip.read()) if n]
    units, unit = [], []
    for nal in nals:
        unit.append(nal)
        if nal[0] & 0x1F in (1, 5):
            units.append(unit)
            unit = []
    sps = next(n for n in nals if n[0] & 0x1F == 7)
    pps = next(n for n in nals if n[0] & 0x1F == 8)
    sdp = ("v=0\r\no=- 0 0 IN IP4 {a}\r\ns=Herald camera\r\nc=IN IP4 0.0.0.0\r\nt=0 0\r\na=control:*\r\n"
           "m=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\n"
           "a=fmtp:96 packetization-mode=1;profile-level-id={p};sprop-parameter-sets={s},{q}\r\n"
           "a=control:trackID=0\r\n").format(a=address, p=sps[1:4].hex(), s=base64.b64encode(sps).decode(),
                                              q=base64.b64encode(pps).decode())
    stop = threading.Event()
    server = socket.socket()
    server.bind((address, 0))
    server.listen(8)
    server.settimeout(0.5)
    port = server.getsockname()[1]
    base = f"rtsps://{address}:{port}/front/"
    plays = []

    def packets(unit, seq, stamp):
        out = []
        for i, nal in enumerate(unit):
            last = i == len(unit) - 1
            if len(nal) <= 1400:
                parts = [nal]
            else:
                body = nal[1:]
                chunks = [body[o:o + 1398] for o in range(0, len(body), 1398)]
                parts = [bytes([(nal[0] & 0xE0) | 28, (nal[0] & 0x1F) | (0x80 if j == 0 else 0)
                                | (0x40 if j == len(chunks) - 1 else 0)]) + c for j, c in enumerate(chunks)]
            for j, part in enumerate(parts):
                marker = 0x80 if last and j == len(parts) - 1 else 0
                header = bytes([0x80, marker | 96]) + seq.to_bytes(2, "big") + stamp.to_bytes(4, "big") + b"HRLD"
                out.append(b"$\x00" + len(header + part).to_bytes(2, "big") + header + part)
                seq = (seq + 1) & 0xFFFF
        return out, seq

    def stream(conn, lock, done):
        seq, stamp = 1, 0
        while not stop.is_set() and not done.is_set():
            for unit in units:
                frames, seq = packets(unit, seq, stamp)
                stamp = (stamp + 9000) & 0xFFFFFFFF
                with lock:
                    for frame in frames:
                        conn.sendall(frame)
                time.sleep(0.1)
                if stop.is_set() or done.is_set():
                    return

    def answer(raw):
        try:
            conn = context.wrap_socket(raw, server_side=True)
        except (ssl.SSLError, OSError):
            raw.close()
            return
        lock, done = threading.Lock(), threading.Event()
        with conn:
            conn.settimeout(30)
            data = b""
            try:
                while not stop.is_set():
                    while True:
                        if data[:1] == b"$":
                            if len(data) >= 4 and len(data) >= 4 + int.from_bytes(data[2:4], "big"):
                                data = data[4 + int.from_bytes(data[2:4], "big"):]  # RTCP from the player
                                continue
                        elif b"\r\n\r\n" in data:
                            break
                        chunk = conn.recv(4096)
                        if not chunk:
                            return
                        data += chunk
                    head, data = data.split(b"\r\n\r\n", 1)
                    lines = head.decode("latin-1").split("\r\n")
                    method, target = lines[0].split(" ")[:2]
                    cseq = next((l.split(":", 1)[1].strip() for l in lines[1:] if l.lower().startswith("cseq:")), "0")
                    extra, body = "", ""
                    if method == "DESCRIBE" and not target.rstrip("/").endswith("/front"):
                        reply = f"RTSP/1.0 404 Not Found\r\nCSeq: {cseq}\r\n\r\n"
                        with lock:
                            conn.sendall(reply.encode())
                        continue
                    if method == "OPTIONS":
                        extra = "Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN, GET_PARAMETER\r\n"
                    elif method == "DESCRIBE":
                        body = sdp
                        extra = f"Content-Base: {base}\r\nContent-Type: application/sdp\r\n"
                    elif method == "SETUP":
                        extra = "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\nSession: 4F2A91;timeout=60\r\n"
                    elif method == "PLAY":
                        extra = f"Session: 4F2A91\r\nRange: npt=0.000-\r\nRTP-Info: url={base}trackID=0;seq=1;rtptime=0\r\n"
                    elif method == "TEARDOWN":
                        done.set()
                    reply = f"RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\n{extra}Content-Length: {len(body)}\r\n\r\n{body}"
                    with lock:
                        conn.sendall(reply.encode())
                    if method == "PLAY":
                        plays.append(target)
                        threading.Thread(target=stream, args=(conn, lock, done), daemon=True).start()
            except (OSError, ValueError):
                return
            finally:
                done.set()

    def accept():
        while not stop.is_set():
            try:
                conn, _ = server.accept()
            except socket.timeout:
                continue
            except OSError:
                return  # The scene closed the socket.
            threading.Thread(target=answer, args=(conn,), daemon=True).start()

    threading.Thread(target=accept, daemon=True).start()
    readings = []
    url = f"rtsps://{address}:{port}/front"
    try:
        # (card id, video source, expected state, failure key)
        cases = [
            ("rtsps-pinned", {"url": url, "cert_sha256": pin}, "playing", None),
            ("rtsps-monitor", {"url": url, "cert_sha256": pin}, "playing", None),
            ("rtsps-wrong-pin", {"url": url, "cert_sha256": "0" * 64}, "failed", "certificate"),
            ("rtsps-unchecked", {"url": url}, "failed", "certificate"),
        ]
        for ident, video, state, reason in cases:
            cursor = request("status")["event_seq"]
            if ident == "rtsps-monitor":
                request("monitors", "POST", {"id": ident, "streams": [dict(video, timeout=60)]})
            else:
                request("cards", "POST", {"id": ident, "title": "Camera check", "video": dict(video, timeout=60),
                                          "style": {"duration": 0}})
            try:
                seen = None
                for _ in range(120):
                    seen = next((e for e in request(f"events?after={cursor}&wait=0")["events"]
                                 if e["type"] == "card.media" and e.get("id") == ident
                                 and e.get("state") in ("playing", "failed")), None)
                    if seen:
                        break
                    time.sleep(0.5)
                require(seen, f"{ident}: no card.media playing or failed event")
                require(seen["state"] == state and seen.get("failure") == reason,
                        f"{ident}: {seen.get('state')} {seen.get('failure')!r}, want {state} {reason}")
                if ident == "rtsps-wrong-pin":
                    words = ""
                    for _ in range(6):
                        _, frame = screenshot()
                        words = " ".join(re.sub(r"[^a-z0-9.:\- ]", "", ocr(frame.crop(
                            (frame.width // 2, 0, frame.width, frame.height // 2)), 11).casefold()).split())
                        if "unavailable" in words and "certificate" in words:
                            break
                        time.sleep(0.5)
                    require("unavailable" in words and "certificate" in words, f"{ident}: screen text {words!r}")
                readings.append(f"{ident} {state}" + (f" {reason}" if reason else f" in {seen.get('ms')} ms"))
            finally:
                request("cards/" + ident, "DELETE")
        # Under TLS 1.3 the server finishes its handshake before the TV refuses the certificate, so only
        # the pinned players reach PLAY.
        require(len(plays) >= 2, f"PLAY requests {plays!r}")
        return "rtsps over TLS with RTP inside: " + ", ".join(readings)
    finally:
        stop.set()
        server.close()

def rtsp_setup():
    # RtspSetup (PLAN-20261209-camera-icons-and-rtsp-setup T04) fills in a missing H.264 setup from the
    # stream and drops AAC audio Media3 would refuse. Plain RTSP over TCP, one path per SDP variant:
    # sprop (complete), nosprop (fmtp without sprop), nofmtp (no fmtp line), once (no sprop, and SPS/PPS
    # only in each session's first access unit), badaudio (complete video plus AAC without fmtp),
    # never (no sprop and no SPS/PPS in the stream), which must fail with failure format, and slow (no fmtp
    # line and a first keyframe 7 s after PLAY, like a camera with slow keyframes; PLAN-20261209-rtsp-slow-keyframes).
    address = socket.gethostbyname(socket.gethostname())
    with open("/tmp/herald-testsrc.h264", "rb") as clip:
        nals = [n for n in re.split(b"\x00\x00\x00\x01|\x00\x00\x01", clip.read()) if n]
    units, unit = [], []
    for nal in nals:
        unit.append(nal)
        if nal[0] & 0x1F in (1, 5):
            units.append(unit)
            unit = []
    # Frames without a keyframe or parameter sets: what a slow-keyframe camera sends between keyframes.
    filler = [u for u in units if all(n[0] & 0x1F not in (5, 7, 8) for n in u)]
    sps = next(n for n in nals if n[0] & 0x1F == 7)
    pps = next(n for n in nals if n[0] & 0x1F == 8)
    head = ("v=0\r\no=- 0 0 IN IP4 {a}\r\ns=Herald camera\r\nc=IN IP4 0.0.0.0\r\nt=0 0\r\na=control:*\r\n"
            "m=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\n").format(a=address)
    full = "a=fmtp:96 packetization-mode=1;profile-level-id={p};sprop-parameter-sets={s},{q}\r\n".format(
        p=sps[1:4].hex(), s=base64.b64encode(sps).decode(), q=base64.b64encode(pps).decode())
    video_control = "a=control:trackID=0\r\n"
    sdps = {
        "sprop": head + full + video_control,
        "nosprop": head + "a=fmtp:96 packetization-mode=1\r\n" + video_control,
        "nofmtp": head + video_control,
        "once": head + "a=fmtp:96 packetization-mode=1\r\n" + video_control,
        "badaudio": head + full + video_control
                    + "m=audio 0 RTP/AVP 97\r\na=rtpmap:97 MPEG4-GENERIC/16000\r\na=control:trackID=1\r\n",
        "never": head + "a=fmtp:96 packetization-mode=1\r\n" + video_control,
        "slow": head + video_control,
        "stale": head + video_control,
    }
    stop = threading.Event()
    server = socket.socket()
    server.bind((address, 0))
    server.listen(16)
    server.settimeout(0.5)
    port = server.getsockname()[1]
    describes = {}
    dark = threading.Event()  # stale: while set, a new session answers PLAY and then sends nothing

    def packets(unit, seq, stamp):
        out = []
        for i, nal in enumerate(unit):
            last = i == len(unit) - 1
            if len(nal) <= 1400:
                parts = [nal]
            else:
                body = nal[1:]
                chunks = [body[o:o + 1398] for o in range(0, len(body), 1398)]
                parts = [bytes([(nal[0] & 0xE0) | 28, (nal[0] & 0x1F) | (0x80 if j == 0 else 0)
                                | (0x40 if j == len(chunks) - 1 else 0)]) + c for j, c in enumerate(chunks)]
            for j, part in enumerate(parts):
                marker = 0x80 if last and j == len(parts) - 1 else 0
                header = bytes([0x80, marker | 96]) + seq.to_bytes(2, "big") + stamp.to_bytes(4, "big") + b"HRLD"
                out.append(b"$\x00" + len(header + part).to_bytes(2, "big") + header + part)
                seq = (seq + 1) & 0xFFFF
        return out, seq

    def stream(conn, lock, done, variant):
        seq, stamp, first = 1, 0, True
        if variant == "stale" and dark.is_set():
            done.wait()  # a camera gone dark: the card times out with no player error
            return
        if variant == "slow":
            # Every session, the probe's and the player's, waits 7 s for its first keyframe.
            began, i = time.monotonic(), 0
            while time.monotonic() - began < 7.0 and not stop.is_set() and not done.is_set():
                frames, seq = packets(filler[i % len(filler)], seq, stamp)
                i += 1
                stamp = (stamp + 9000) & 0xFFFFFFFF
                try:
                    with lock:
                        for frame in frames:
                            conn.sendall(frame)
                except OSError:
                    return
                time.sleep(0.1)
        while not stop.is_set() and not done.is_set():
            for unit in units:
                keep = unit
                if variant == "never" or (variant == "once" and not first):
                    keep = [n for n in unit if n[0] & 0x1F not in (7, 8)]
                first = False
                frames, seq = packets(keep, seq, stamp)
                stamp = (stamp + 9000) & 0xFFFFFFFF
                try:
                    with lock:
                        for frame in frames:
                            conn.sendall(frame)
                except OSError:
                    return
                time.sleep(0.1)
                if stop.is_set() or done.is_set():
                    return

    def answer(conn):
        lock, done = threading.Lock(), threading.Event()
        with conn:
            conn.settimeout(30)
            data = b""
            variant = None
            try:
                while not stop.is_set():
                    while True:
                        if data[:1] == b"$":
                            if len(data) >= 4 and len(data) >= 4 + int.from_bytes(data[2:4], "big"):
                                data = data[4 + int.from_bytes(data[2:4], "big"):]  # RTCP from the player
                                continue
                        elif b"\r\n\r\n" in data:
                            break
                        chunk = conn.recv(4096)
                        if not chunk:
                            return
                        data += chunk
                    head_bytes, data = data.split(b"\r\n\r\n", 1)
                    lines = head_bytes.decode("latin-1").split("\r\n")
                    method, target = lines[0].split(" ")[:2]
                    cseq = next((l.split(":", 1)[1].strip() for l in lines[1:] if l.lower().startswith("cseq:")), "0")
                    extra, body = "", ""
                    path = target.split("://", 1)[-1].split("/", 1)[-1].split("/")[0].split("?")[0]
                    if method == "DESCRIBE":
                        if path not in sdps:
                            with lock:
                                conn.sendall(f"RTSP/1.0 404 Not Found\r\nCSeq: {cseq}\r\n\r\n".encode())
                            continue
                        variant = path
                        describes[path] = describes.get(path, 0) + 1
                        body = sdps[path]
                        extra = f"Content-Base: rtsp://{address}:{port}/{path}/\r\nContent-Type: application/sdp\r\n"
                    elif method == "OPTIONS":
                        extra = "Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN, GET_PARAMETER\r\n"
                    elif method == "SETUP":
                        extra = "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\nSession: 4F2A92;timeout=60\r\n"
                    elif method == "PLAY":
                        extra = (f"Session: 4F2A92\r\nRange: npt=0.000-\r\n"
                                 f"RTP-Info: url=rtsp://{address}:{port}/{variant}/trackID=0;seq=1;rtptime=0\r\n")
                    elif method == "TEARDOWN":
                        done.set()
                    reply = f"RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\n{extra}Content-Length: {len(body)}\r\n\r\n{body}"
                    with lock:
                        conn.sendall(reply.encode())
                    if method == "PLAY":
                        threading.Thread(target=stream, args=(conn, lock, done, variant), daemon=True).start()
                    if method == "TEARDOWN":
                        return
            except (OSError, ValueError):
                return
            finally:
                done.set()

    def accept():
        while not stop.is_set():
            try:
                conn, _ = server.accept()
            except socket.timeout:
                continue
            except OSError:
                return
            threading.Thread(target=answer, args=(conn,), daemon=True).start()

    threading.Thread(target=accept, daemon=True).start()
    readings = []
    try:
        # (ident, variant, state, reason, last_camera rtsp_setup). setup-slow-again reuses the found setup.
        cases = [("setup-sprop", "sprop", "playing", None, "complete"),
                 ("setup-nosprop", "nosprop", "playing", None, "added"),
                 ("setup-nofmtp", "nofmtp", "playing", None, "added"),
                 ("setup-once", "once", "playing", None, "added"),
                 ("setup-badaudio", "badaudio", "playing", None, "complete"),
                 ("setup-never", "never", "failed", "format", "failed"),
                 ("setup-slow", "slow", "playing", None, "added"),
                 ("setup-slow-again", "slow", "playing", None, "cached")]
        for ident, variant, state, reason, setup in cases:
            shell("logcat", "-c")
            cursor = request("status")["event_seq"]
            request("cards", "POST", {"id": ident, "title": "Camera check",
                                      "video": {"url": f"rtsp://{address}:{port}/{variant}", "timeout": 60},
                                      "style": {"duration": 0}})
            try:
                seen = None
                for _ in range(120):
                    seen = next((e for e in request(f"events?after={cursor}&wait=0")["events"]
                                 if e["type"] == "card.media" and e.get("id") == ident
                                 and e.get("state") in ("playing", "failed")), None)
                    if seen:
                        break
                    time.sleep(0.25)
                require(seen, f"{ident}: no card.media playing or failed event within 30 s")
                require(seen["state"] == state and seen.get("failure") == reason,
                        f"{ident}: {seen.get('state')} {seen.get('failure')!r}, want {state} {reason}")
                camera = request("status").get("last_camera") or {}
                require(camera.get("rtsp_setup") == setup,
                        f"{ident}: last_camera rtsp_setup {camera.get('rtsp_setup')!r}, want {setup}: {camera}")
                probe_ms = camera.get("rtsp_setup_ms")
                if ident == "setup-slow":
                    require(isinstance(probe_ms, int) and 6500 <= probe_ms <= 10000,
                            f"setup-slow: probe took {probe_ms!r} ms, want 6500-10000")
                    log = shell("logcat", "-d", "-s", "Herald:I", "*:S")
                    require("video setup-slow software decoder retry" not in log,
                            "setup-slow: the probe's wait sent the card to the software decoder")
                if ident == "setup-never":
                    require(camera.get("rtsp_setup_failure") == "timeout" and isinstance(probe_ms, int) and probe_ms >= 9500,
                            f"setup-never: {camera.get('rtsp_setup_failure')!r} after {probe_ms!r} ms, want timeout after >= 9500")
                if ident == "setup-badaudio":
                    require(camera.get("rtsp_audio_dropped") is True, f"setup-badaudio: audio not reported dropped: {camera}")
                readings.append(f"{ident} {state}" + (f" {reason}" if reason else f" in {seen.get('ms')} ms")
                                + f" ({setup}" + (f" {probe_ms} ms" if probe_ms is not None else "") + ")")
            finally:
                request("cards/" + ident, "DELETE")
        # A complete SDP is never probed; a missing setup is probed once on a second connection, and a found
        # setup is reused (slow: probe plus session for the first card, session only for the second).
        require(describes.get("sprop") == 1 and describes.get("badaudio") == 1, f"probed a complete SDP: {describes}")
        require(all(describes.get(v, 0) >= 2 for v in ("nosprop", "nofmtp", "once")), f"no probe: {describes}")
        require(describes.get("slow") == 3, f"slow: want 3 DESCRIBEs (probe, session, cached session): {describes}")
        # Any failed play drops a cached setup, also a timeout with no player error: after a camera goes dark
        # and its card or camera wall cell times out, the next card reads the setup from the stream again.
        for ident, go_dark, timeout, state, setup in (("setup-stale", False, 60, "playing", "added"),
                                                      ("setup-stale-cached", False, 60, "playing", "cached"),
                                                      ("setup-stale-dark", True, 4, "failed", None),
                                                      ("setup-stale-again", False, 60, "playing", "added"),
                                                      ("setup-stale-wall", True, 4, "failed", None),
                                                      ("setup-stale-after-wall", False, 60, "playing", "added")):
            if go_dark:
                dark.set()
            cursor = request("status")["event_seq"]
            video = {"url": f"rtsp://{address}:{port}/stale", "timeout": timeout}
            wall = ident == "setup-stale-wall"
            if wall:
                # Wall mode, so the stream plays in a WallCell (a one-stream monitor otherwise plays as a card).
                request("monitors", "POST", {"id": ident, "mode": "wall", "streams": [video]})
            else:
                request("cards", "POST", {"id": ident, "title": "Camera check", "video": video,
                                          "style": {"duration": 0}})
            try:
                seen = None
                for _ in range(120):
                    seen = next((e for e in request(f"events?after={cursor}&wait=0")["events"]
                                 if e["type"] == "card.media" and e.get("id") == ident
                                 and e.get("state") in ("playing", "failed")), None)
                    if seen:
                        break
                    time.sleep(0.25)
                # A dark card fails with no_picture; for the wall only the failure itself matters here.
                want = (state, "no_picture" if state == "failed" and not wall else None)
                require(seen and (seen["state"], None if wall else seen.get("failure")) == want,
                        f"{ident}: {seen and seen.get('state')} {seen and seen.get('failure')!r}, want {want}")
                if setup:
                    camera = request("status").get("last_camera") or {}
                    require(camera.get("rtsp_setup") == setup,
                            f"{ident}: last_camera rtsp_setup {camera.get('rtsp_setup')!r}, want {setup}")
                readings.append(f"{ident} {state}" + ((" no_picture" if not wall else "") if state == "failed"
                                                      else f" ({setup})"))
            finally:
                request("cards/" + ident, "DELETE")
                if go_dark:
                    time.sleep(1.0)
                    dark.clear()
        return "rtsp setup: " + ", ".join(readings) + f"; DESCRIBE counts {describes}"
    finally:
        stop.set()
        server.close()

SOLID = (40, 120, 200)

def solid_mjpeg(rgb=SOLID):
    """An MJPEG camera that streams one solid 1280x720 frame, for pixel checks."""
    frame = io.BytesIO()
    Image.new("RGB", (1280, 720), rgb).save(frame, "JPEG", quality=95)
    jpeg = frame.getvalue()

    class Camera(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_GET(self):
            self.send_response(200)
            self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
            self.end_headers()
            try:
                while True:
                    self.wfile.write(b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: %d\r\n\r\n" % len(jpeg)
                                     + jpeg + b"\r\n")
                    self.wfile.flush()
                    time.sleep(0.25)
            except OSError:
                return

    server = ThreadingHTTPServer((socket.gethostbyname(socket.gethostname()), 0), Camera)
    server.daemon_threads = True
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, f"http://{server.server_address[0]}:{server.server_address[1]}/camera.mjpg"

def wait_event(cursor, match, seconds):
    for _ in range(int(seconds * 4)):
        found = next((e for e in request(f"events?after={cursor}&wait=0")["events"] if match(e)), None)
        if found:
            return found
        time.sleep(0.25)
    return None

def frame_box(image, rgb=SOLID, tolerance=24):
    """Box (left, top, right, bottom) of the camera frame: the dense region of frame-coloured pixels.
    Thin UI accents in a similar blue (the sidebar's selected-row outline) must not widen it, so keep
    the columns holding >= 30% of the busiest column's matches, then the rows within that span."""
    width, height = image.size
    data = list(image.getdata())
    near = [all(abs(a - b) <= tolerance for a, b in zip(p, rgb)) for p in data]
    columns = [sum(near[y * width + x] for y in range(height)) for x in range(width)]
    if not max(columns):
        return None
    dense = [x for x, n in enumerate(columns) if n >= 0.3 * max(columns)]
    left, right = dense[0], dense[-1] + 1
    rows = [sum(near[y * width + left:y * width + right]) for y in range(height)]
    dense = [y for y, n in enumerate(rows) if n >= 0.3 * max(rows)]
    return left, dense[0], right, dense[-1] + 1

def show_camera(ident, video, style, buttons=None, title=""):
    request("cards/clear", "POST", {"all": True})
    time.sleep(1.0)
    cursor = request("status")["event_seq"]
    card = {"id": ident, "title": title, "look": "viewport", "video": video, "style": dict({"duration": 0}, **style)}
    if buttons:
        card["buttons"] = buttons
    request("cards", "POST", card)
    playing = wait_event(cursor, lambda e: e["type"] == "card.media" and e.get("id") == ident
                         and e.get("state") in ("playing", "failed"), 15)
    require(playing and playing["state"] == "playing", f"{ident}: {playing and playing.get('state')!r}, want playing")
    return playing

def white_pixels(image, box):
    return sum(1 for p in image.crop(box).getdata() if min(p) >= 235)

def camera_title():
    # PLAN-20261209-camera-icons-and-rtsp-setup T02: on a camera card whose header sits over the video, a
    # centered title keeps its icon on the same line instead of stacking the icon above it.
    server, url = solid_mjpeg()
    shots = {}
    try:
        for name, icon in (("icon", "mdi:doorbell-video"), ("plain", "none")):
            style = {"focus": "never", "camera_header": "overlay", "live_badge": "hide", "text_align": "center",
                     "icon": icon}
            show_camera("title", {"mjpeg": url}, style, title="Front Porch")
            time.sleep(1.0)
            png, frame = screenshot()
            if name == "icon":
                with open("/tmp/herald-e21-camera-title.png", "wb") as out:
                    out.write(png)
            box = frame_box(frame)
            require(box and box[2] - box[0] >= 400, f"{name}: camera frame not found: {box}")
            # The header's scrim darkens the top of the picture, so take the top from the 16:9 frame's width.
            left, _, right, bottom = box
            top = bottom - round((right - left) * 9 / 16)
            region = (left, top, right, top + 3 * (bottom - top) // 10)
            crop = frame.crop(region)
            white = [(x, y) for y in range(crop.height) for x in range(crop.width) if min(crop.getpixel((x, y))) >= 235]
            require(len(white) >= 150, f"{name}: only {len(white)} white title pixels")
            ys = [y for _, y in white]
            xs = [x for x, _ in white]
            shots[name] = (max(ys) - min(ys) + 1, (min(xs) + max(xs)) / 2, right - left)
        # Stacked, the icon adds its own line above the title, so the white group gets about twice as tall.
        icon_span, icon_centre, width = shots["icon"]
        plain_span = shots["plain"][0]
        require(icon_span <= 1.4 * plain_span,
                f"title group {icon_span} px tall with an icon vs {plain_span} px without: the icon stacks above the title")
        require(abs(icon_centre - width / 2) <= 0.06 * width,
                f"title group centre {icon_centre:.0f} of {width}: not centred")
        return (f"centered overlay title: group {icon_span} px tall with icon, {plain_span} px without; "
                f"centre {icon_centre:.0f} of {width}")
    finally:
        request("cards/clear", "POST", {"all": True})
        server.shutdown()

def camera_fallback():
    # PLAN-20261209-camera-icons-and-rtsp-setup T05: a card whose url fails before its first frame switches to
    # video.fallback.mjpeg, plays it with a Backup view label in a corner, and reports the first failure as fallback.
    server, url = solid_mjpeg()
    address = socket.gethostbyname(socket.gethostname())
    # An http source that accepts and never answers: the card times out while the TV's HTTP probe still waits.
    hang = socket.socket()
    hang.bind((address, 0))
    hang.listen(8)
    hang.settimeout(0.5)
    held, stop = [], threading.Event()

    def hold():
        while not stop.is_set():
            try:
                conn, _ = hang.accept()
            except socket.timeout:
                continue
            except OSError:
                return
            held.append(conn)

    threading.Thread(target=hold, daemon=True).start()

    def backup(ident, source, timeout):
        request("cards/clear", "POST", {"all": True})
        time.sleep(1.0)
        cursor = request("status")["event_seq"]
        request("cards", "POST", {"id": ident, "title": "Backup", "look": "viewport",
                                  "style": {"duration": 0, "camera_header": "overlay"},
                                  "video": {"url": source, "timeout": timeout, "fallback": {"mjpeg": url}}})
        return cursor, wait_event(cursor, lambda e: e["type"] == "card.media" and e.get("id") == ident
                                  and e.get("state") in ("playing", "failed"), 15)

    try:
        transports = request("status").get("video_transports") or []
        require("fallback" in transports, f"video_transports {transports} lacks fallback")
        _, seen = backup("fallback", f"rtsp://{address}:1/x", 12)
        require(seen and seen["state"] == "playing" and seen.get("fallback") == "connect",
                f"fallback card: {seen}, want playing with fallback connect")
        # After the stall watch has started: the label is still there, in the bottom start corner (a header over
        # the video keeps the top), and the middle is picture.
        time.sleep(2.5)
        png, frame = screenshot()
        with open("/tmp/herald-e23-camera-fallback.png", "wb") as out:
            out.write(png)
        box = frame_box(frame)
        require(box and box[2] - box[0] >= 400, f"backup MJPEG frame not on screen: {box}")
        left, top, right, bottom = box
        width, height = right - left, bottom - top
        label = white_pixels(frame, (left, bottom - height // 4, left + width // 2, bottom))
        require(label >= 40, f"Backup view label not in the bottom start corner ({label} white pixels)")
        middle = frame.getpixel(((left + right) // 2, (top + bottom) // 2))
        require(all(abs(a - b) <= 24 for a, b in zip(middle, SOLID)), f"middle of the picture covered: {middle}")
        camera = request("status").get("last_camera") or {}
        require(camera.get("fallback") == "connect", f"last_camera {camera} lacks fallback connect")
        first_ms = seen.get("ms")
        # A probe still waiting on the first source when the backup takes over must not start a second player.
        cursor, seen = backup("fallback-http", f"http://{address}:{hang.getsockname()[1]}/live", 3)
        require(seen and seen["state"] == "playing" and seen.get("fallback") == "no_picture",
                f"hanging http card: {seen}, want playing with fallback no_picture")
        time.sleep(8)
        failed = [e for e in request(f"events?after={cursor}&wait=0")["events"]
                  if e["type"] == "card.media" and e.get("id") == "fallback-http" and e.get("state") == "failed"]
        require(len(held) == 1 and not failed,
                f"after the probe gave up: {len(held)} connections to the first source (want 1), failed events {failed}")
        return (f"backup view playing in {first_ms} ms; label {label} px in the corner, middle clear; "
                f"hanging http source: backup in {seen.get('ms')} ms, one connection, no second player")
    finally:
        request("cards/clear", "POST", {"all": True})
        stop.set()
        hang.close()
        for conn in held:
            conn.close()
        server.shutdown()

def shortcut_health():
    # PLAN-20261209-reliability-pack T07: /v1/status reports the remote shortcut's Accessibility state whenever a
    # provider exists (the Remote shortcut edition's MonitorShortcut, or the Herald Remote Keys add-on since
    # PLAN-20261215-remote-keys-addon) and omits it otherwise, and a force-stopped Herald starts again from the
    # ADB broadcast Home Assistant sends (T03) without its activity being opened.
    status = request("status")
    require(status.get("shortcut_status_v1") is True, "shortcut_status_v1 missing")
    notes = []
    if "remote_shortcut" in status:
        provider = status["remote_shortcut"].get("provider")
        require(provider in ("builtin", "addon"), f"unexpected remote_shortcut provider {provider!r}")
        service = BUILTIN_SERVICE if provider == "builtin" else ADDON_SERVICE
        saved = shell("settings", "get", "secure", "enabled_accessibility_services")
        saved_on = shell("settings", "get", "secure", "accessibility_enabled")
        others = [entry for entry in saved.split(":") if entry and entry != "null"
                  and not entry.startswith(service.split("/")[0] + "/")]

        def put_services(entries):
            if entries:
                shell("settings", "put", "secure", "enabled_accessibility_services", ":".join(entries))
            else:
                shell("settings", "delete", "secure", "enabled_accessibility_services")

        def shortcut_until(test, seconds, label):
            deadline = time.monotonic() + seconds
            while True:
                found = request("status").get("remote_shortcut")
                if isinstance(found, dict) and test(found):
                    return found
                require(time.monotonic() < deadline, f"remote_shortcut did not become {label}")
                time.sleep(0.5)

        try:
            put_services(others + [service])
            shell("settings", "put", "secure", "accessibility_enabled", "1")
            on = shortcut_until(lambda r: r.get("enabled") is True and r.get("bound") is True, 10, "bound")
            require(on.get("mode") in ("off", "mute", "hold_back", "hold_ok"), "unexpected remote_shortcut mode")
            require(on.get("target") in ("hud", "monitor"), "unexpected remote_shortcut target")
            put_services(others)
            shortcut_until(lambda r: r.get("enabled") is False and r.get("bound") is False, 10, "unbound")
            notes.append(f"{provider} remote_shortcut bound then unbound (mode {on.get('mode')}, "
                         f"target {on.get('target')})")
        finally:
            if saved == "null":
                shell("settings", "delete", "secure", "enabled_accessibility_services")
            else:
                shell("settings", "put", "secure", "enabled_accessibility_services", saved)
            if saved_on == "null":
                shell("settings", "delete", "secure", "accessibility_enabled")
            else:
                shell("settings", "put", "secure", "accessibility_enabled", saved_on)
    else:
        require("remote_keys_v1" not in status, f"{status.get('edition')} without a provider reports remote_keys_v1")
        notes.append(f"{status.get('edition')} edition without a provider omits remote_shortcut")
    key("HOME")
    shell("am", "force-stop", pkg)
    time.sleep(1.0)
    started = time.monotonic()
    # The exact RESTART_COMMAND custom_components/herald/adb_updater.py sends (T03).
    result = command(adb + ["shell", f"cmd deviceidle tempwhitelist -d 10000 {pkg}; am broadcast -a "
                            f"{pkg}.action.ENABLE_RECEIVING -n {pkg}/.ShellReceiver -f 32"]).decode()
    require("result=0" not in result, "restart broadcast refused (result=0) after force-stop")
    require("result=-1" in result, "restart broadcast gave no result")
    wait_info()
    notes.append(f"force-stop then temp allowlist + broadcast -f 32 result=-1, /v1/info in "
                 f"{time.monotonic() - started:.1f} s")
    return "; ".join(notes)

def herald_focus_entries():
    """Herald's lines in dumpsys audio's current focus stack (not the focus history further down)."""
    lines = shell("dumpsys", "audio").splitlines()
    start = next((i for i, line in enumerate(lines) if "Audio Focus stack entries" in line), None)
    require(start is not None, "dumpsys audio has no focus stack")
    stack = []
    for line in lines[start + 1:]:
        if " -- pack: " not in line:
            break
        stack.append(line)
    return [line for line in stack if f" -- pack: {pkg} " in line]

def answer_mode():
    # PLAN-20261209-doorbell-answer-mode T06: focus_while_shown holds audio focus while the card is on screen and
    # releases it on Dismiss; POST /v1/monitors/{id}/select switches a monitor's feed.
    request("cards/clear", "POST", {"all": True})
    deadline = time.monotonic() + 3
    while herald_focus_entries():
        require(time.monotonic() < deadline, "Herald still holds audio focus before the scene")
        time.sleep(0.25)
    request("cards", "POST", {"id": "answer", "title": "Answer", "message": "Someone is at the door",
                              "style": {"duration": 0, "sound": "none", "audio_focus": "pause",
                                        "focus_while_shown": True}})
    shown = time.monotonic()
    while not herald_focus_entries():
        require(time.monotonic() - shown < 5, "no Herald focus entry within 5 s of the card")
        time.sleep(0.25)
    held_after = time.monotonic() - shown
    gain = next((part.split(":", 1)[1].strip() for part in herald_focus_entries()[0].split(" -- ")
                 if part.strip().startswith("gain:")), "?")
    request("cards/answer", "DELETE")
    dismissed = time.monotonic()
    while herald_focus_entries():
        require(time.monotonic() - dismissed < 2, "Herald focus entry still there 2 s after Dismiss")
        time.sleep(0.2)
    released_after = time.monotonic() - dismissed
    # Each feed streams its own solid colour, so the screen shows which feed is up.
    garden_rgb = (200, 40, 40)
    server, url = solid_mjpeg()
    garden_server, garden_url = solid_mjpeg(garden_rgb)

    def feed_boxes():
        frame = screenshot()[1]
        return frame_box(frame), frame_box(frame, garden_rgb)

    try:
        request("cards/clear", "POST", {"all": True})
        time.sleep(1.0)
        cursor = request("status")["event_seq"]
        request("monitors", "POST", {"id": "answer-cams", "start": "expanded",
                                     "streams": [{"mjpeg": url, "name": "Porch"},
                                                 {"mjpeg": garden_url, "name": "Garden"}]})
        first = wait_event(cursor, lambda e: e["type"] == "card.media" and e.get("id") == "answer-cams"
                           and e.get("state") in ("playing", "failed"), 15)
        require(first and first["state"] == "playing", f"first feed {first and first.get('state')!r}, want playing")
        time.sleep(1.0)
        porch, garden = feed_boxes()
        require(porch and porch[2] - porch[0] >= 400 and not garden, f"first feed not on screen: {porch} {garden}")
        if not request("status").get("pro"):
            # The emulator runs Herald Free: switching feeds needs Pro (PureTest and tests/ha cover the Pro path).
            status, body = call("monitors/answer-cams/select", "POST", {"index": 1})
            require(status == 402 and "Herald Pro required for switching monitor feeds" in str(body.get("error")),
                    f"select without Pro gave {status} {body}")
            require(request("cards/answer-cams").get("stream_index") == 0, "a refused select moved the feed")
            return (f"focus held ({gain}) {held_after:.1f} s after the card, released {released_after:.1f} s after "
                    f"Dismiss; select without Pro -> 402, feed unchanged")
        cursor = request("status")["event_seq"]
        picked = request("monitors/answer-cams/select", "POST", {"index": 1})
        require(picked.get("stream_index") == 1 and picked.get("id") == "answer-cams", f"select answered {picked}")
        require(request("cards/answer-cams").get("stream_index") == 1, "card detail stream_index is not 1")
        second = wait_event(cursor, lambda e: e["type"] == "card.media" and e.get("id") == "answer-cams"
                            and e.get("state") in ("playing", "failed"), 15)
        require(second and second["state"] == "playing", f"second feed {second and second.get('state')!r}")
        time.sleep(1.0)
        porch, garden = feed_boxes()
        require(garden and garden[2] - garden[0] >= 400 and not porch, f"second feed not on screen: {porch} {garden}")
        status, body = call("monitors/answer-cams/select", "POST", {"index": 5})
        require(status == 400 and body.get("error") == "bad index", f"index 5 gave {status} {body}")
    finally:
        request("cards/clear", "POST", {"all": True})
        server.shutdown()
        garden_server.shutdown()
    return (f"focus held ({gain}) {held_after:.1f} s after the card, released {released_after:.1f} s after "
            f"Dismiss; select index 1 -> stream_index 1 and the second feed's frame "
            f"{garden[2] - garden[0]}x{garden[3] - garden[1]} on screen; index 5 -> 400 bad index")

# PLAN-20261209-remote-key-triggers T08: a uinput Bluetooth remote (tools/emulator/uinput-remote.json registers
# it; each session adds key events and ends, which removes the device).
REMOTE_KEYS = {"KEY_RED": 398, "KEY_GREEN": 399, "KEY_VOLUMEUP": 115, "KEY_BACK": 158, "KEY_SELECT": 353}

def remote_session(events):
    register = json.loads(Path("/tmp/herald-uinput-remote.json").read_text())
    # The remote declares every key a session presses (E31 adds Back and Select to the colour keys).
    bits = next(entry for entry in register["configuration"] if entry["type"] == "UI_SET_KEYBIT")["data"]
    for event in events:
        if event.get("command") == "inject" and event["events"][1] not in bits:
            bits.append(event["events"][1])
    # uinput stamps the first event it injects with the device's creation time, so the first key after the 1.5 s
    # settle delay would carry a down time 1.5 s old and a short Back or OK would look like a hold. A bare
    # SYN_REPORT takes that stale stamp (no key), and the real presses get their own times.
    lines = [register, {"id": 1, "command": "delay", "duration": 1500}, {"id": 1, "command": "inject", "events": [0, 0, 0]},
            {"id": 1, "command": "delay", "duration": 100}] + events + [
        {"id": 1, "command": "delay", "duration": 500}]
    Path("/tmp/herald-uinput-run.json").write_text("\n".join(json.dumps(x) for x in lines) + "\n")
    command(adb + ["push", "/tmp/herald-uinput-run.json", "/data/local/tmp/herald-uinput-run.json"])
    command(adb + ["shell", "uinput /data/local/tmp/herald-uinput-run.json"], timeout=40)

def remote_press(name, held=150):
    code = REMOTE_KEYS[name]
    return [{"id": 1, "command": "inject", "events": [1, code, 1, 0, 0, 0]},
            {"id": 1, "command": "delay", "duration": held},
            {"id": 1, "command": "inject", "events": [1, code, 0, 0, 0, 0]}]

def learn_while(events, seconds=8):
    reply = {}
    def ask():
        reply["learn"] = call("remote_keys/learn", "POST", {"timeout": seconds}, timeout=seconds + 6)
    asking = threading.Thread(target=ask)
    asking.start()
    time.sleep(0.5)
    remote_session(events)
    asking.join(seconds + 8)
    require("learn" in reply, "learn did not answer")
    return reply["learn"]

def music_index():
    match = re.search(r"volume is (\d+)", shell("cmd", "media_session", "volume", "--stream", "3", "--get"))
    require(match is not None, "no music volume reading")
    return int(match.group(1))

def remote_keys():
    # Learned remote keys with a provider (the Remote shortcut edition's MonitorShortcut, or the Herald Remote Keys
    # add-on): learn from a uinput remote, the free rule over the API, a learned key opening the HUD, and what a
    # held Volume Up does while keys are filtered (T09). Without a provider the capability flag and routes are absent.
    status = request("status")
    if status.get("remote_keys_v1") is not True:
        code, reply = call("remote_keys")
        require(code == 404 and reply.get("error") == "not available",
                f"{status.get('edition')} without a provider: remote_keys HTTP {code}")
        require("remote_shortcut" not in status, f"{status.get('edition')} without remote_keys_v1 reports remote_shortcut")
        return f"{status.get('edition')} edition without a provider: no remote_keys_v1, /v1/remote_keys 404"
    provider = (status.get("remote_shortcut") or {}).get("provider")
    require(provider in ("builtin", "addon"), f"remote_keys_v1 with remote_shortcut provider {provider!r}")
    service = BUILTIN_SERVICE if provider == "builtin" else ADDON_SERVICE
    saved = shell("settings", "get", "secure", "enabled_accessibility_services")
    saved_on = shell("settings", "get", "secure", "accessibility_enabled")
    others = [entry for entry in saved.split(":") if entry and entry != "null"
              and not entry.startswith(service.split("/")[0] + "/")]

    def shortcut_until(test, seconds, label):
        deadline = time.monotonic() + seconds
        while True:
            found = request("status").get("remote_shortcut")
            if isinstance(found, dict) and test(found):
                return found
            require(time.monotonic() < deadline, f"remote_shortcut did not become {label}")
            time.sleep(0.5)

    def put_keys(keys):
        revision = request("remote_keys")["revision"]
        return call("remote_keys", "PUT", {"revision": revision, "keys": keys})

    def mapping(ident, name, code, press):
        return {"id": ident, "name": name, "key_code": code, "device": None, "device_name": None,
                "press": press, "hold": "none", "double": "none", "keep_normal": False}

    notes = []
    try:
        shell("settings", "put", "secure", "enabled_accessibility_services", ":".join(others + [service]))
        shell("settings", "put", "secure", "accessibility_enabled", "1")
        shortcut_until(lambda r: r.get("bound") is True, 10, "bound")
        request("chips/e26-ready", "PUT", {"text": "Ready", "position": "top_right", "visibility": "on_demand"})
        doc = request("remote_keys")
        require(doc.get("keys") == [] and isinstance(doc.get("revision"), int), "remote_keys not empty at start")
        code, learned = learn_while(remote_press("KEY_RED"))
        require(code == 200 and learned.get("key_code") == 183, f"learn KEY_RED: HTTP {code} {learned.get('key_code')}")
        notes.append(f"learned KEY_RED as {learned.get('key_code')} {learned.get('key_name')}")
        code, reply = put_keys([mapping("red", "Red", 183, "event")])
        require(code == 402, f"event action without Pro answered HTTP {code}")
        notes.append("event actions: 402 without Pro (emission covered by PureTest and tests/ha)")
        code, reply = put_keys([mapping("red", "Red", 183, "hud")])
        require(code == 200, f"free hud key answered HTTP {code}")
        shortcut_until(lambda r: r.get("active") == 1 and r.get("keys") == 1, 5, "active 1")
        require(request("status").get("hud_open") is False, "HUD open before the key")
        remote_session(remote_press("KEY_RED"))
        deadline = time.monotonic() + 3
        while request("status").get("hud_open") is not True:
            require(time.monotonic() < deadline, "KEY_RED did not open the HUD within 3 s")
            time.sleep(0.25)
        request("hud", "PUT", {"open": False})
        notes.append("KEY_RED opened the HUD")
        code, reply = put_keys([mapping("green", "Green", 184, "hud")])
        require(code == 200, f"green key answered HTTP {code}")
        shortcut_until(lambda r: r.get("filtering") is True, 10, "filtering")
        shell("cmd", "media_session", "volume", "--stream", "3", "--set", "5")
        before = music_index()
        remote_session(remote_press("KEY_VOLUMEUP", 2000))
        time.sleep(1.0)
        after = music_index()
        # Android TV's key interceptor hands volume keys to the window manager, which consumes them on TVs, so a
        # filtering service never sees them and no repeats follow: one step per press (T09 evidence/volume-keys.md).
        require(after - before >= 1, f"Volume Up hold did not change the volume while filtering ({before} -> {after})")
        notes.append(f"Volume Up hold rose by {after - before} steps ({before} -> {after}) with filtering on")
        code, reply = put_keys([])
        require(code == 200, f"empty list answered HTTP {code}")
        shortcut_until(lambda r: r.get("active") == 0 and r.get("keys") == 0, 5, "active 0")
    finally:
        code, doc = call("remote_keys")
        if code == 200 and doc.get("keys"):
            call("remote_keys", "PUT", {"revision": doc["revision"], "keys": []})
        call("chips/e26-ready", "DELETE")
        call("hud", "PUT", {"open": False})
        if saved == "null":
            shell("settings", "delete", "secure", "enabled_accessibility_services")
        else:
            shell("settings", "put", "secure", "enabled_accessibility_services", saved)
        if saved_on == "null":
            shell("settings", "delete", "secure", "accessibility_enabled")
        else:
            shell("settings", "put", "secure", "accessibility_enabled", saved_on)
    return "; ".join(notes)

def fire_tv_overlay_pair():
    # PLAN-20261209-fire-tv-support T04: Fire OS has no overlay setting, so pairing has to work without it.
    # A code started on the TV comes first (409 pairing in progress). No client finishes here, so nothing is
    # left behind: the TV code lapses after Auth.LIFETIME (120 s) and only shows inside Settings.
    def overlay_until(allowed, seconds=5):
        deadline = time.monotonic() + seconds
        while request("status").get("overlay_allowed") is not allowed:
            require(time.monotonic() < deadline, f"overlay_allowed did not become {allowed}")
            time.sleep(0.5)

    notes = []
    try:
        shell("appops", "set", pkg, "SYSTEM_ALERT_WINDOW", "ignore")
        overlay_until(False)
        notes.append("appops ignore: overlay_allowed false")
        code, reply = call("pair/start", "POST", {"client": "FireTest"})
        require(code == 409 and reply.get("error") == "overlay not allowed",
                f"client pair/start without overlay: HTTP {code} {reply.get('error')}")
        notes.append("client pair/start 409 overlay not allowed")
        start_settings()
        require(focused() == "Setup", "Setup section did not receive focus")
        move_down_to("Pairing & clients")
        key("DPAD_RIGHT")
        for _ in range(8):
            if focused() == "Pair an app or script":
                break
            key("DPAD_DOWN")
        require(focused() == "Pair an app or script", "Pair an app or script row not reached")
        key("DPAD_CENTER")
        time.sleep(1)
        code, reply = call("pair/start", "POST", {"client": "FireTest"})
        require(code == 409 and reply.get("error") == "pairing in progress",
                f"client pair/start after a TV-started code: HTTP {code} {reply.get('error')}")
        notes.append("Pair an app or script without overlay, then client pair/start 409 pairing in progress")
    finally:
        # Restore the grant before leaving Settings, so a failure while backing out cannot leave it off.
        shell("appops", "set", pkg, "SYSTEM_ALERT_WINDOW", "allow")
        shell("cmd", "appops", "write-settings")
        for _ in range(4):
            if not resumed():
                break
            key("BACK")
        require("allow" in shell("appops", "get", pkg, "SYSTEM_ALERT_WINDOW"), "overlay grant not restored")
        overlay_until(True)
    notes.append("overlay restored with appops set + write-settings, overlay_allowed true")
    return "; ".join(notes)

def media_gaps():
    # PLAN-20261210-media-gaps T06: verify custom request headers, live animated GIF, and focus_ring large.
    def put_bytes(path, raw, content_type):
        require(cert_sha256 is not None, "certificate mismatch")
        conn = http.client.HTTPSConnection("127.0.0.1", 7979, timeout=10,
                                           context=ssl._create_unverified_context())
        try:
            conn.connect()
            require(hashlib.sha256(conn.sock.getpeercert(binary_form=True)).hexdigest() == cert_sha256,
                    "certificate mismatch")
            headers = {"Content-Type": content_type}
            if auth.exists():
                headers["Authorization"] = auth.read_text().strip().split(": ", 1)[1]
            conn.request("PUT", "/v1/" + path, raw, headers)
            reply = conn.getresponse()
            return reply.status, json.loads(reply.read())
        finally:
            conn.close()

    png_buf = io.BytesIO()
    Image.new("RGB", (160, 90), (20, 180, 90)).save(png_buf, "PNG")
    secret_png = png_buf.getvalue()
    jpg_buf = io.BytesIO()
    Image.new("RGB", (320, 180), (40, 120, 200)).save(jpg_buf, "JPEG", quality=90)
    secret_jpg = jpg_buf.getvalue()

    expected_auth = "Bearer e28-tok-check"
    expected_key = "e28-key-check"

    class AuthMedia(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_GET(self):
            if (self.headers.get("Authorization") != expected_auth
                    or self.headers.get("X-Custom-Key") != expected_key):
                self.send_response(401)
                self.end_headers()
                return
            if self.path == "/secret.png":
                self.send_response(200)
                self.send_header("Content-Type", "image/png")
                self.send_header("Content-Length", str(len(secret_png)))
                self.end_headers()
                self.wfile.write(secret_png)
                return
            if self.path == "/secret.mjpeg":
                self.send_response(200)
                self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
                self.end_headers()
                try:
                    while True:
                        self.wfile.write(
                            b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: %d\r\n\r\n" % len(secret_jpg)
                            + secret_jpg + b"\r\n"
                        )
                        self.wfile.flush()
                        time.sleep(0.2)
                except OSError:
                    return
            self.send_response(404)
            self.end_headers()

    server = ThreadingHTTPServer((socket.gethostbyname(socket.gethostname()), 0), AuthMedia)
    server.daemon_threads = True
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://{server.server_address[0]}:{server.server_address[1]}"
    try:
        # (1) Auth headers on image URL and MJPEG stream + 401 without header + redaction.
        request("cards/clear", "POST", {"all": True})
        cursor = request("status")["event_seq"]
        request("cards", "POST", {
            "id": "e28-unauth", "title": "Unauth",
            "image": {"url": f"{base}/secret.png"},
            "style": {"duration": 15},
        })
        ev_fail = wait_event(cursor, lambda e: e["type"] == "card.media"
                             and e.get("id") == "e28-unauth" and e.get("state") == "failed", 10)
        require(ev_fail is not None, "unauthenticated image URL did not fail")
        request("cards/clear", "POST", {"all": True})

        hdrs = {"Authorization": expected_auth, "X-Custom-Key": expected_key}
        cursor = request("status")["event_seq"]
        request("cards", "POST", {
            "id": "e28-auth-img", "title": "AuthImg",
            "image": {"url": f"{base}/secret.png", "headers": hdrs},
            "style": {"duration": 15},
        })
        ev_img = wait_event(cursor, lambda e: e["type"] == "card.media"
                            and e.get("id") == "e28-auth-img" and e.get("state") == "shown", 10)
        require(ev_img is not None, "authenticated image URL did not show")
        request("cards/clear", "POST", {"all": True})

        cursor = request("status")["event_seq"]
        request("cards", "POST", {
            "id": "e28-auth-vid", "title": "AuthVid",
            "video": {"mjpeg": f"{base}/secret.mjpeg", "headers": hdrs},
            "style": {"duration": 15},
        })
        ev_vid = wait_event(cursor, lambda e: e["type"] == "card.media"
                            and e.get("id") == "e28-auth-vid" and e.get("state") == "playing", 10)
        require(ev_vid is not None, "authenticated mjpeg stream did not play")

        status_doc = request("status")
        for flag in ("media_headers_v1", "animated_gif_v1", "focus_ring_v1"):
            require(status_doc.get(flag) is True, f"/v1/status missing {flag}=True")
        inspected = [
            status_doc,
            request("cards"),
            request("cards/e28-auth-vid"),
            request("events?after=0&wait=0"),
        ]
        blob = json.dumps(inspected)
        require("e28-tok-check" not in blob and "e28-key-check" not in blob,
                "secret header value leaked in API response")
        request("cards/clear", "POST", {"all": True})

        # (2) Animated GIF: 2-frame looping red/green GIF89a renders both frames live on API 36.
        # Non-touchable overlay windows are clamped to 0.8 alpha on Android 12+, so pure 255 renders ~204.
        gif_buf = io.BytesIO()
        red_frame = Image.new("RGB", (160, 160), (255, 0, 0))
        green_frame = Image.new("RGB", (160, 160), (0, 255, 0))
        red_frame.save(gif_buf, format="GIF", save_all=True, append_images=[green_frame],
                       duration=[250, 250], loop=0, disposal=2)
        put_code, put_body = put_bytes("images/e28-gif", gif_buf.getvalue(), "image/gif")
        require(put_code == 200 and put_body.get("ok") is True, f"PUT images/e28-gif failed: {put_code} {put_body}")

        cursor = request("status")["event_seq"]
        request("cards", "POST", {
            "id": "e28-gif-card", "title": "GIF",
            "image": {"key": "e28-gif"},
            "style": {"duration": 0, "placement": "center"},
        })
        ev_gif = wait_event(cursor, lambda e: e["type"] == "card.media"
                            and e.get("id") == "e28-gif-card" and e.get("state") == "shown", 10)
        require(ev_gif is not None, "GIF card did not emit shown")

        saw_red = False
        saw_green = False
        max_red = 0
        max_green = 0
        for turn in range(16):
            _, shot = screenshot()
            w, h = shot.size
            crop = shot.crop((w // 4, h // 4, 3 * w // 4, 3 * h // 4))
            px = list(crop.getdata())
            reds = sum(1 for r, g, b in px if r >= 150 and g <= 70 and b <= 70)
            greens = sum(1 for r, g, b in px if g >= 150 and r <= 70 and b <= 70)
            max_red = max(max_red, reds)
            max_green = max(max_green, greens)
            if reds >= 500:
                saw_red = True
            if greens >= 500:
                saw_green = True
            if saw_red and saw_green:
                break
            # The GIF repeats every 0.50 s. A fixed pause can meet the same frame each time when a loaded host makes
            # screencap slower, so the pause grows by a tenth of the period.
            time.sleep(0.05 * (turn % 10 + 1))
        require(saw_red and saw_green, f"animated GIF did not alternate red/green (max red={max_red}, green={max_green})")
        request("cards/e28-gif-card", "DELETE")
        require(request("status").get("ok") is True, "status failed after deleting GIF card")

        # (3) Visible remote focus ring: focus_ring large vs normal white pixel count.
        request("cards/clear", "POST", {"all": True})
        time.sleep(0.3)
        focus_card = {
            "id": "e28-focus", "title": "Focus",
            "buttons": [{"id": "ok", "label": "OK", "action": "dismiss"}],
            "style": {
                "duration": 0, "placement": "center", "focus": "auto",
                "focus_ring": "normal",
                "button_focus_background": "#223344",
                "button_focus_text_color": "#FFFFFF",
            },
        }
        request("cards", "POST", focus_card)
        time.sleep(0.8)
        _, shot_a = screenshot()
        w, h = shot_a.size
        region = (w // 4, h // 4, 3 * w // 4, 3 * h // 4)
        white_a = sum(1 for r, g, b in shot_a.crop(region).getdata() if r >= 240 and g >= 240 and b >= 240)

        focus_card["style"]["focus_ring"] = "large"
        request("cards", "POST", focus_card)
        time.sleep(0.8)
        png_b, shot_b = screenshot()
        with open("/tmp/herald-e28-focus-large.png", "wb") as out:
            out.write(png_b)
        white_b = sum(1 for r, g, b in shot_b.crop(region).getdata() if r >= 240 and g >= 240 and b >= 240)
        require(white_b > white_a + 200, f"focus_ring large did not grow ring ({white_a} -> {white_b})")
        request("cards/clear", "POST", {"all": True})
        return f"headers 401/200+mjpeg+redacted; GIF red={max_red}/green={max_green}; focus_ring white {white_a}->{white_b}"
    finally:
        try:
            request("cards/clear", "POST", {"all": True})
        except Exception:
            pass
        server.shutdown()
        server.server_close()

def camera_receipt(url, icons):
    # Exercise 0.8.0 on the signed app with the same synthetic MJPEG source as E20.
    # Never print a receipt or a session, even on a failed check.
    status = request("status")
    for flag in ("floating_icons_v1", "button_receipts_v1", "shared_replies_v1", "surface_detail_v1"):
        require(status.get(flag) is True, f"missing {flag}")
    require(status.get("pro") is False, "expected a clean Free receiver")
    looks = ("pit-lane pink-press lunar-tide mint-grid northern-lights marquee prism after-rain golden-hour "
             "ridgeline soundcheck atlas orbit weave aurora-glass tidal-glass fluted-glass glass-orchid "
             "liquid-pearl levitate").split()
    for look in looks:
        code, _ = call("cards", "POST", {"id": "sample", "title": "Example", "look": look})
        require(code == 402, f"Free {look} returned HTTP {code}")
    code, _ = call("cards", "POST", {"id": "arrival", "video": {"mjpeg": url},
                                     "reply_session": "r_" + os.urandom(16).hex(), "buttons": icons[:1]})
    require(code == 402, f"Free shared reply returned HTTP {code}")
    style = {"focus": "auto", "camera_buttons": "floating", "camera_header": "none"}
    show_camera("floating", {"mjpeg": url}, style, icons)
    time.sleep(1.5)
    _, frame = screenshot()
    left, top, right, bottom = frame_box(frame)
    corner = (right - (right-left)//4, bottom - 3*(bottom-top)//10, right, bottom)
    require(white_pixels(frame, corner) >= 300, "floating icon missing from picture corner")
    cursor = request("status")["event_seq"]
    key("DPAD_CENTER")
    def matches(event):
        return event["type"] == "card.button" and event.get("id") == "floating"
    pressed = wait_event(cursor, matches, 3)
    require(pressed and pressed.get("button") == "a", "missing kept press")
    receipt = pressed.get("receipt")
    require(isinstance(receipt, str) and re.fullmatch(r"h_[0-9a-f]{32}", receipt), "missing receipt")
    def confirm():
        return request("buttons/confirm", "POST", {"receipt": receipt})["applied"]
    require(confirm() is True, "first confirmation was refused")
    # The check mark has a green disc behind it for 1.5 seconds.
    time.sleep(.25)
    _, marked = screenshot()
    green = sum(1 for p in marked.crop(corner).getdata()
                if all(abs(a-b) <= 18 for a, b in zip(p, (0,96,77))))
    require(green >= 60, f"confirmed floating icon has only {green} green pixels")
    require(confirm() is False, "second confirmation accepted")
    events = request(f"events?after={cursor}&wait=0")["events"]
    require(sum(1 for event in events if matches(event)) == 1, "confirmation repeated the press")
    return f"floating icon confirmed ({green} green pixels), duplicate ignored, 20 paid Looks and shared reply gated"

def camera_icons():
    # iwinties/herald#8 (PLAN-20261209-camera-icons-and-rtsp-setup T01): icon-only on_focus buttons are
    # small faces in the card's corner, not a bar across the picture; Right moves, OK presses, Back dismisses.
    server, url = solid_mjpeg()
    try:
        icons = [{"id": "a", "icon": "mdi:arrow-expand", "action": "event", "keep": True},
                 {"id": "b", "icon": "mdi:close", "action": "event"}]
        style = {"focus": "auto", "camera_buttons": "on_focus", "camera_header": "none"}
        show_camera("icons", {"mjpeg": url}, style, icons)
        time.sleep(1.5)
        png, frame = screenshot()
        with open("/tmp/herald-e20-camera-icons.png", "wb") as out:
            out.write(png)
        box = frame_box(frame)
        require(box and box[2] - box[0] >= 400, f"camera frame not found: {box}")
        left, top, right, bottom = box
        width, height = right - left, bottom - top
        row = bottom - round(0.12 * height)
        strip = [frame.getpixel((x, row)) for x in range(left + width // 10, left + 6 * width // 10)]
        clear = sum(1 for p in strip if all(abs(a - b) <= 24 for a, b in zip(p, SOLID))) / len(strip)
        require(clear >= 0.95, f"bottom strip only {clear:.0%} picture: a bar covers the video")
        corner = white_pixels(frame, (right - width // 4, bottom - 3 * height // 10, right, bottom))
        require(corner >= 300, f"selected corner button not found ({corner} white pixels)")
        cursor = request("status")["event_seq"]
        key("DPAD_RIGHT")
        time.sleep(0.8)
        key("DPAD_CENTER")
        pressed = wait_event(cursor, lambda e: e["type"] == "card.button" and e.get("id") == "icons", 3)
        require(pressed and pressed.get("button") == "b", f"press after Right: {pressed!r}")
        show_camera("icons", {"mjpeg": url}, style, icons)
        cursor = request("status")["event_seq"]
        key("BACK")
        ended = wait_event(cursor, lambda e: e["type"] == "card.ended" and e.get("id") == "icons", 3)
        require(ended and ended.get("reason") == "dismissed", f"Back: {ended!r}")
        # T09: camera_icon_buttons moves the faces to the start corner, or opts back into the bar.
        show_camera("icons", {"mjpeg": url}, dict(style, camera_icon_buttons="bottom_start"), icons)
        time.sleep(1.5)
        _, frame = screenshot()
        left, top, right, bottom = frame_box(frame)
        width, height = right - left, bottom - top
        start = white_pixels(frame, (left, bottom - 3 * height // 10, left + width // 4, bottom))
        require(start >= 300, f"bottom_start: selected button not in the start corner ({start} white pixels)")
        # top_end under the default header bar: the faces sit in the picture's top corner, below the bar.
        show_camera("icons", {"mjpeg": url}, dict(style, camera_header="bar", camera_icon_buttons="top_end"), icons,
                    title="Porch")
        time.sleep(1.5)
        _, frame = screenshot()
        left, top, right, bottom = frame_box(frame)
        width, height = right - left, bottom - top
        top_end = white_pixels(frame, (right - width // 4, top, right, top + 3 * height // 10))
        require(top_end >= 1500, f"top_end under a header bar: only {top_end} selected pixels inside the picture's top corner")
        # PLAN-20261209-button-color-alpha T04: a #AARRGGBB selected face lets the picture through.
        show_camera("icons", {"mjpeg": url}, dict(style, button_focus_background="#4DFFFFFF"), icons)
        time.sleep(1.5)
        _, frame = screenshot()
        left, top, right, bottom = frame_box(frame)
        width, height = right - left, bottom - top
        seen = (right - width // 4, bottom - 3 * height // 10, right, bottom)
        see_white = white_pixels(frame, seen)
        mix = tuple(round(c + .3 * (255 - c)) for c in SOLID)
        see_blend = sum(1 for p in frame.crop(seen).getdata() if all(abs(a - b) <= 24 for a, b in zip(p, mix)))
        require(see_white < 100, f"see-through face: still {see_white} white pixels")
        require(see_blend >= 300, f"see-through face: only {see_blend} picture-through-white pixels (want {mix})")
        show_camera("icons", {"mjpeg": url}, dict(style, camera_icon_buttons="bar"), icons)
        time.sleep(1.5)
        _, frame = screenshot()
        left, top, right, bottom = frame_box(frame)
        width, height = right - left, bottom - top
        row = bottom - round(0.12 * height)
        strip = [frame.getpixel((x, row)) for x in range(left + width // 10, left + 6 * width // 10)]
        barred = sum(1 for p in strip if all(abs(a - b) <= 24 for a, b in zip(p, SOLID))) / len(strip)
        require(barred < 0.6, f"bar: bottom strip still {barred:.0%} picture, want the bar across it")
        receipt_result = camera_receipt(url, icons)
        return (f"corner faces: bottom strip {clear:.0%} picture, {corner} selected pixels in the corner, "
                f"Right then OK pressed b, Back dismissed; bottom_start {start} pixels in the start corner, "
                f"top_end under a header bar {top_end} pixels in the picture's top corner, "
                f"#4DFFFFFF face {see_white} white and {see_blend} see-through pixels, "
                f"bar leaves {barred:.0%} picture in the strip, {receipt_result}")
    finally:
        request("cards/clear", "POST", {"all": True})
        server.shutdown()

def tls():
    info = request("info")
    for flag in ("-tls1_2", "-tls1_3"):  # Both supported by the API 36 image.
        peer = command(["openssl", "s_client", flag, "-connect", "127.0.0.1:7979"], b"", timeout=8)
        require(certificate_digests(peer) == (cert_sha256, info["pin_sha256"]),
                "forced handshake digest mismatch")
    with socket.create_connection(("127.0.0.1", 7979), timeout=8) as plain:
        plain.sendall(b"GET /v1/info HTTP/1.0\r\n\r\n")
        try:
            first = plain.recv(1)
        except ConnectionResetError:
            first = b""
        require(first in (b"", b"\x15"), "plain request received an unexpected reply")
    shell("am", "force-stop", pkg)
    enable_receiving()  # Keeps the existing DER pin.
    return "TLS 1.2 and 1.3, DER and SPKI match, no plain HTTP reply, force-stop and enable retained fingerprint"

def listener_closed():
    start = time.monotonic()
    for index in range(16):
        time.sleep(max(0, start + index * 2 - time.monotonic()))
        for table in ("tcp", "tcp6"):
            rows = shell("cat", "/proc/net/" + table).splitlines()
            require(rows and rows[0].split()[:4] in (["sl", "local_address", "rem_address", "st"],
                                                      ["sl", "local_address", "remote_address", "st"]),
                    f"missing {table} header at sample {index + 1}")
            for row in rows[1:]:
                fields = row.split()
                require(len(fields) >= 4, f"malformed {table} row")
                require(not (fields[1].upper().endswith(":1F2B") and fields[3] == "0A"),
                        f"{table} shows LISTEN on 7979 at sample {index + 1}")

def fresh_state():
    global cert_sha256
    original = cert_sha256
    require(shell("pm", "clear", pkg) == "Success", "pm clear failed")
    auth.unlink()
    cert_sha256 = None
    shell("appops", "set", pkg, "SYSTEM_ALERT_WINDOW", "allow")
    start_settings()
    require(focused() == "Setup", "fresh install did not open Setup")
    listener_closed()
    enable_receiving()
    require(cert_sha256 != original, "pm clear retained the old identity")
    pair()
    return "pm clear, client credentials dropped, Setup, tcp/tcp6 closed for 30 s, enabled, new identity pinned and paired"

def reboot():
    boot_id = shell("cat", "/proc/sys/kernel/random/boot_id")
    require(bool(boot_id), "missing original boot ID")
    command(adb + ["reboot"])
    deadline = time.monotonic() + 600
    while time.monotonic() < deadline:
        try:
            if (shell("getprop", "sys.boot_completed") == "1"
                    and shell("cat", "/proc/sys/kernel/random/boot_id") not in ("", boot_id)):
                break
        except (ReadingError, subprocess.TimeoutExpired):
            pass
        time.sleep(2)
    else:
        raise ReadingError("new boot did not complete")
    command(adb + ["forward", "tcp:7979", "tcp:7979"])
    mappings = command(adb + ["forward", "--list"]).decode().splitlines()
    require(any(line.split() == [adb[2], "tcp:7979", "tcp:7979"] for line in mappings),
            "7979 forward missing after reboot")

def stop_receiving():
    start_settings()
    require(focused() == "Setup", "Stop requires Setup")
    key("DPAD_RIGHT")
    move_down_to("Stop receiving")
    key("DPAD_CENTER")
    labels = {n.get("text", "") for n in ui().iter("node")}
    require("3. Start receiving" in labels and "Stop receiving" not in labels,
            "Setup did not switch back to Start receiving")

def boot_checks():
    reboot()
    wait_info()
    stop_receiving()
    reboot()
    listener_closed()
    enable_receiving()
    return "On reboot retained pin, both new boots completed with verified forwards, Off tcp/tcp6 closed for 30 s, enabled again"

def ntfy():
    delivered = threading.Event()
    stop = threading.Event()
    class Stream(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_GET(self):
            if self.path.split("?", 1)[0] != "/emulator/json":
                self.send_error(404)
                return
            self.send_response(200)
            self.send_header("Content-Type", "application/x-ndjson")
            self.end_headers()
            if not delivered.is_set():
                event = {"event": "message", "id": "test1", "topic": "emulator",
                         "time": int(time.time()), "message": "Parcel received"}
                self.wfile.write(json.dumps(event).encode() + b"\n")
                delivered.set()
            while not stop.wait(1):
                self.wfile.write(b'{"event":"keepalive"}\n')

    key("HOME")
    address = socket.gethostbyname(socket.gethostname())
    with ThreadingHTTPServer((address, 0), Stream) as server:
        thread = threading.Thread(target=server.serve_forever)
        thread.start()
        try:
            request("settings", "PUT", {"ntfy": {"enabled": True, "server": f"http://{address}:{server.server_port}",
                    "topics": [{"topic": "emulator", "label": "Amber Parcel", "look": "classic"}]}})
            require(delivered.wait(20), "no ntfy subscription reached the fake server")
            for _ in range(8):
                _, frame = screenshot()
                if "amber parcel" in " ".join(ocr(frame, 11).lower().split()):
                    return "one untitled ntfy message, mapped topic label Amber Parcel visible in screencap"
                time.sleep(0.5)
            raise ReadingError("mapped ntfy title absent from screencap")
        finally:
            stop.set()
            server.shutdown()
            thread.join()
            request("settings", "PUT", {"ntfy": {"enabled": False}})

def update():
    def replace():
        require(b"Success" in command(adb + ["install", "-r", "/apk/herald-universal.apk"], timeout=120),
                "universal APK update failed")
    replace()
    wait_info()  # No launch or enable after replacement. The post-clear pin remains active.
    play_dump = shell("dumpsys", "package", pkg)
    require("PACKAGE_USAGE_STATS" not in play_dump, "Play universal APK unexpectedly declares PACKAGE_USAGE_STATS")
    require("TvStateNotificationListener" not in play_dump, "Play universal APK unexpectedly declares TvStateNotificationListener")
    stop_receiving()
    replace()
    listener_closed()
    return "universal APK installed twice (Play manifest omits TV-state grants), On answered within 20 s with post-clear pin, Off tcp/tcp6 closed for 30 s"

def play_billing():
    dump = shell("dumpsys", "package", pkg)
    require("com.android.vending.BILLING" in dump, "Play universal APK missing com.android.vending.BILLING")
    proxy = shell("cmd", "package", "resolve-activity", "-n", f"{pkg}/com.android.billingclient.api.ProxyBillingActivity")
    require("com.android.billingclient.api.ProxyBillingActivity" in proxy,
            "Play universal APK missing ProxyBillingActivity")
    shell("logcat", "-c")
    launched = time.monotonic()
    shell("am", "start", "-n", f"{pkg}/.SettingsActivity")
    code = None
    deadline = launched + 20.0
    while time.monotonic() < deadline:
        logs = shell("logcat", "-d", "-s", "HeraldPlay:I")
        m = re.search(r"setup result=(-?\d+)", logs)
        if m:
            code = m.group(1)
            break
        time.sleep(0.5)
    require(code is not None, "HeraldPlay setup result line not logged within 20 s")
    rem = 20.0 - (time.monotonic() - launched)
    if rem > 0:
        time.sleep(rem)
    try:
        pid = shell("pidof", pkg).strip()
    except ReadingError:
        pid = ""
    require(pid != "", "Herald process died after billing setup")
    return f"Play universal APK declares billing; setup result={code}; process alive 20 s"

REMINDER_BUTTONS = ["Continue Free", "Try it", "Activate by phone", "Restore purchase", "Don’t remind me"]
REMINDER_SCENES = [("Cinema", "Laundry ready"), ("Saved panels", "Shades"), ("Saved camera tours", "Evening")]
CODE_WAIT = "Getting an activation code from herald.tbrkr.co…"
CODE_FAILED = "Could not reach herald.tbrkr.co"
DAY = 86400

def set_clock(seconds):
    shell("cmd", "alarm", "set-time", str(int(seconds) * 1000))
    require(abs(int(shell("date", "+%s")) - int(seconds)) < 60, "the guest clock did not follow set-time")

def settings_texts():
    return [n.get("text") for n in ui().iter("node") if n.get("package") == pkg and n.get("text")]

def close_settings():
    for _ in range(6):
        if not resumed():
            return
        key("BACK")
    require(not resumed(), "Back did not close Herald settings")

def launcher_start():
    # What a TV launcher sends: MAIN, LEANBACK_LAUNCHER, a new task, to a settings screen that is not open.
    # Herald considers its reminder on no other start.
    close_settings()
    out = shell("am", "start", "-W", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LEANBACK_LAUNCHER",
                "-f", "0x10200000", "-n", activity)
    require("Status: ok" in out and resumed(), "the launcher start did not open Herald settings")

def open_reminder(now, scene):
    """Opens settings from the launcher at that time and reads the reminder panel: its texts and the starts it took."""
    set_clock(now)
    for attempt in range(1, 6):
        launcher_start()
        texts = settings_texts()
        if REMINDER_BUTTONS[0] in texts:
            break
        # Herald decides within a second of creating the screen. A start this guest drew too slowly shows
        # nothing and uses nothing up, so the next start may still remind.
    else:
        raise ReadingError(f"no reminder in five launcher starts ({scene[0]})")
    require([t for t in texts if t in REMINDER_BUTTONS] == REMINDER_BUTTONS, f"reminder buttons {texts}")
    require(scene[0] in texts and "One purchase covers every TV in your home." in texts,
            f"reminder for {scene[0]} lacks its heading or the line that says what Pro is: {texts}")
    # No price, no code and no address on the panel: the page behind the activation code names the price.
    require(not any(re.search(r"[$€£]|\d[.,]\d\d|https?:|tbrkr", t) for t in texts), f"reminder names a price or an address: {texts}")
    found = focused()
    require(found == REMINDER_BUTTONS[0], f"the reminder opened with {found!r} focused")
    return attempt

def no_reminder(now, label):
    set_clock(now)
    launcher_start()
    time.sleep(1.5)  # Herald decides within one second of creating the screen: read once that second is over.
    texts = settings_texts()
    require(REMINDER_BUTTONS[0] not in texts and focused() == "Setup", f"{label}: {texts}")

def code_requested(label):
    """After a press on one of the reminder's two code buttons: the Pro page has asked for a code, with no press between."""
    state = until(lambda: next((t for t in settings_texts() if t == CODE_WAIT or t.startswith(CODE_FAILED)), None),
                  30, f"{label}: no activation code request on screen")
    # This network is closed on purpose: a code that arrived here would be a real one on the live website.
    until(lambda: any(t.startswith(CODE_FAILED) for t in settings_texts()), 30, f"{label}: the request did not end")
    return ("waiting line seen, then " if state == CODE_WAIT else "") + f"no network, focus on {focused()!r}"

def reminder():
    # The TV image is a user build and Herald is not debuggable: no root and no run-as, so nothing outside the
    # app can write its showcase-v1.json. The shell may set the clock, so Herald earns the record the way a
    # household does: real cards on three dates, then seven days. Each later reminder needs a later month.
    start = int(shell("date", "+%s"))
    auto_time = shell("settings", "get", "global", "auto_time")
    notes = []
    try:
        shell("settings", "put", "global", "auto_time", "0")
        key("WAKEUP")
        close_settings()
        key("HOME")
        request("cards/clear", "POST", {"all": True})
        for number in range(3):
            set_clock(start + number * DAY)
            ident = f"reminder-day-{number + 1}"
            cursor = request("status")["event_seq"]
            request("cards", "POST", {"id": ident, "title": f"Day {number + 1}", "style": {"duration": 0}})
            require(wait_event(cursor, lambda e: e.get("id") == ident and e["type"] == "card.shown", 10),
                    f"card {number + 1} of 3 was not shown")
            request("cards/clear", "POST", {"all": True})
            require(wait_event(cursor, lambda e: e.get("id") == ident and e["type"] == "card.ended", 10),
                    f"card {number + 1} of 3 did not end")
        no_reminder(start + 6 * DAY, "a reminder before seven days had passed")

        first = start + 8 * DAY
        starts = open_reminder(first, REMINDER_SCENES[0])
        notes.append(f"three cards on three dates and eight days: reminder 1 of 3 ({REMINDER_SCENES[0][0]}) on launcher "
                     f"start {starts}, Continue Free focused, buttons {', '.join(REMINDER_BUTTONS)}, the line "
                     "'One purchase covers every TV in your home.', no price")
        key("DPAD_DOWN")
        key("DPAD_DOWN")
        found = focused()
        require(found == REMINDER_BUTTONS[2], f"two presses down reached {found!r}")
        key("DPAD_CENTER")
        notes.append("Activate by phone (third button, three presses from the panel) asked for a code at once: "
                     + code_requested("Activate by phone"))
        no_reminder(first + 600, "a second reminder on the same day")
        no_reminder(first + 29 * DAY, "a second reminder within 30 days")

        open_reminder(first + 31 * DAY, REMINDER_SCENES[1])
        key("DPAD_CENTER")
        until(lambda: REMINDER_BUTTONS[0] not in settings_texts(), 5, "Continue Free did not close the reminder")
        notes.append(f"next month, reminder 2 of 3 ({REMINDER_SCENES[1][0]}): Continue Free closed it, focus on {focused()!r}")

        open_reminder(first + 62 * DAY, REMINDER_SCENES[2])
        for _ in range(3):
            key("DPAD_DOWN")
        found = focused()
        require(found == REMINDER_BUTTONS[3], f"three presses down reached {found!r}")
        key("DPAD_CENTER")
        notes.append(f"reminder 3 of 3 ({REMINDER_SCENES[2][0]}): Restore purchase asked for a code at once: "
                     + code_requested("Restore purchase"))

        open_reminder(first + 93 * DAY, REMINDER_SCENES[0])
        key("DPAD_DOWN")
        key("DPAD_CENTER")
        until(lambda: any(REMINDER_SCENES[0][1] in t for t in settings_texts()), 8, "Try it showed no sample frame")
        found = focused()
        require(found == REMINDER_BUTTONS[1], f"Try it left {found!r} focused")
        for _ in range(3):
            key("DPAD_DOWN")
        found = focused()
        require(found == REMINDER_BUTTONS[4], f"three presses down from Try it reached {found!r}")
        key("DPAD_CENTER")
        until(lambda: REMINDER_BUTTONS[0] not in settings_texts(), 5, "Don’t remind me did not close the reminder")
        notes.append(f"the first scene again: Try it played its sample in place and kept focus; Don’t remind me closed "
                     f"the panel, focus on {focused()!r}")
        no_reminder(first + 124 * DAY, "a reminder after Don’t remind me")
        goto_section("Herald Pro")
        key("DPAD_RIGHT")
        found = focused()
        require(found == "Turn on Pro reminders", f"Herald Pro opened on {found!r} after Don’t remind me")
        notes.append("no reminder the month after; Herald Pro offers Turn on Pro reminders")
    finally:
        # The container's clock is the host's. Leave the guest on it for the scenes that follow.
        set_clock(time.time())
        shell("settings", "put", "global", "auto_time", auto_time if auto_time in ("0", "1") else "1")
        try:
            request("cards/clear", "POST", {"all": True})
            close_settings()
        except Exception:
            pass
    return "; ".join(notes)

def tv_state_control():
    st = request("status")
    require(st.get("tv_control_v1") is True, f"tv_control_v1 not true: {st.get('tv_control_v1')}")
    tv = st.get("tv")
    require(isinstance(tv, dict), f"missing tv status object: {tv}")
    require(tv.get("app_launch_supported") is True, f"tv.app_launch_supported not true: {tv}")

    def check_shared_tv_routes():
        apps_reply = request("tv/apps")
        apps = apps_reply.get("apps") or []
        require(isinstance(apps, list) and len(apps) > 0, f"empty tv/apps: {apps_reply}")
        pkgs = {row.get("package"): row for row in apps if isinstance(row, dict)}
        require(pkg not in pkgs, "co.tbrkr.herald unexpectedly present in tv/apps")
        settings_row = pkgs.get("com.android.tv.settings")
        require(settings_row is not None and settings_row.get("leanback") is True,
                f"com.android.tv.settings missing or not leanback in tv/apps: {settings_row}")

        art_status, art_body = call("tv/artwork", "GET")
        require(art_status == 404 and art_body.get("error") == "no artwork",
                f"tv/artwork expected 404 no artwork, got {art_status} {art_body}")

        s_empty, b_empty = call("tv/launch", "POST", {})
        require(s_empty == 400, f"tv/launch empty expected 400, got {s_empty} {b_empty}")
        s_uri, b_uri = call("tv/launch", "POST", {"uri": "file:///etc/hosts"})
        require(s_uri == 400 and b_uri.get("error") == "bad uri",
                f"tv/launch file:// expected 400 bad uri, got {s_uri} {b_uri}")
        s_pro_l, b_pro_l = call("tv/launch", "POST", {"package": "com.android.tv.settings"})
        require(s_pro_l == 402 and "Herald Pro required for TV app launch" in str(b_pro_l.get("error")),
                f"tv/launch without Pro expected 402, got {s_pro_l} {b_pro_l}")

        s_bad_m, b_bad_m = call("tv/media", "POST", {"command": "bogus"})
        require(s_bad_m == 400 and b_bad_m.get("error") == "bad command",
                f"tv/media bogus expected 400 bad command, got {s_bad_m} {b_bad_m}")
        s_pro_m, b_pro_m = call("tv/media", "POST", {"command": "volume_up"})
        require(s_pro_m == 402 and "Herald Pro required for TV media control" in str(b_pro_m.get("error")),
                f"tv/media without Pro expected 402, got {s_pro_m} {b_pro_m}")
        return apps

    # Home/Back follow the remote shortcut's provider (built in, or the Herald Remote Keys add-on); the TV-state
    # grants exist only in the Remote shortcut edition, which reports tv_state_v1.
    require(tv.get("navigation_supported") is ("remote_shortcut" in st),
            f"tv.navigation_supported {tv.get('navigation_supported')!r} with remote_shortcut "
            f"{'present' if 'remote_shortcut' in st else 'absent'}")
    if st.get("tv_state_v1") is not True:
        require(st.get("edition") != "remote_shortcut", "remote_shortcut edition reports tv_state_v1 false")
        for key_name in ("usage_stats_supported", "notification_listener_supported"):
            require(tv.get(key_name) is False, f"tv.{key_name} not false: {tv}")
        pkg_dump = shell("dumpsys", "package", pkg)
        for token in (
            "PACKAGE_USAGE_STATS",
            "READ_TV_LISTINGS",
            "TvStateNotificationListener",
            "BIND_NOTIFICATION_LISTENER_SERVICE",
            "MonitorShortcut",
            "BIND_ACCESSIBILITY_SERVICE",
        ):
            require(token not in pkg_dump, f"{st.get('edition')} edition unexpectedly declares {token}")
        apps = check_shared_tv_routes()
        return (f"{st.get('edition')} edition: tv_state_v1 false, navigation_supported "
                f"{str(tv.get('navigation_supported')).lower()} (remote_shortcut "
                f"{'present' if 'remote_shortcut' in st else 'absent'}), manifest omits TV-state and shortcut grants, "
                f"tv/apps listed {len(apps)} apps (self excluded), tv/artwork 404, 400/402 gates enforced")

    require(st.get("tv_state_v1") is True, f"tv_state_v1 not true: {st.get('tv_state_v1')}")
    for key_name in ("usage_stats_supported", "notification_listener_supported"):
        require(tv.get(key_name) is True, f"tv.{key_name} not true: {tv}")

    prev_listeners = shell("settings", "get", "secure", "enabled_notification_listeners")
    try:
        shell("appops", "set", pkg, "GET_USAGE_STATS", "allow")
        try:
            shell("cmd", "appops", "write-settings")
        except Exception:
            pass
        shell("cmd", "notification", "allow_listener", f"{pkg}/{pkg}.TvStateNotificationListener")

        granted = False
        deadline = time.monotonic() + 10.0
        while time.monotonic() < deadline:
            st = request("status")
            tv = st.get("tv") or {}
            if tv.get("usage_stats_allowed") is True and tv.get("notification_listener_connected") is True:
                granted = True
                break
            time.sleep(0.5)
        require(granted, f"TV state grants not active within 10 s: {st.get('tv')}")

        cursor = st["event_seq"]
        shell("am", "start", "-a", "android.settings.SETTINGS")
        app_seen = False
        deadline = time.monotonic() + 8.0
        while time.monotonic() < deadline:
            st = request("status")
            app = (st.get("tv") or {}).get("app") or {}
            if app.get("package") == "com.android.tv.settings":
                app_seen = True
                break
            time.sleep(0.5)
        require(app_seen, f"foreground com.android.tv.settings not reported: {(st.get('tv') or {}).get('app')}")

        ev_reply = request(f"events?after={cursor}&wait=0")
        tv_app_events = [
            e for e in (ev_reply.get("events") or [])
            if e.get("type") == "tv.app" and e.get("package") == "com.android.tv.settings"
        ]
        require(bool(tv_app_events), f"missing tv.app event for com.android.tv.settings: {ev_reply.get('events')}")

        apps = check_shared_tv_routes()

        st_after = request("status")
        rs = st_after.get("remote_shortcut") or {}
        require(rs.get("filtering") is False, f"remote_shortcut.filtering flipped true: {rs}")

        return (f"grants active, tv.app tracked com.android.tv.settings, tv/apps listed {len(apps)} apps "
                f"(self excluded), tv/artwork 404, 400/402 gates enforced")
    finally:
        try:
            key("HOME")
        except Exception:
            pass
        try:
            shell("appops", "set", pkg, "GET_USAGE_STATS", "default")
        except Exception:
            pass
        try:
            shell("cmd", "notification", "disallow_listener", f"{pkg}/{pkg}.TvStateNotificationListener")
        except Exception:
            pass
        try:
            if not prev_listeners or prev_listeners == "null":
                shell("settings", "delete", "secure", "enabled_notification_listeners")
            else:
                shell("settings", "put", "secure", "enabled_notification_listeners", prev_listeners)
        except Exception:
            pass

# PLAN-20261215-remote-keys-addon T07: the Herald Remote Keys add-on (co.tbrkr.herald.remote) next to the Play
# universal APK. E31 uses only the production artifacts in out/ (Herald Free). E32 uses the disposable Pro fixture
# the runner builds from a temporary copy whose only change is an ephemeral license public key, with a token signed
# by its private key; nothing in the app accepts a test license.
PRO_UNIVERSAL = "/tmp/herald-pro-universal.apk"
PRO_REMOTE_SHORTCUT = "/tmp/herald-pro-remote-shortcut.apk"
PRO_TOKEN = Path("/tmp/herald-pro-token")
SETUP = ADDON + "/.SetupActivity"
SETUP_HEADINGS = {"Install Herald first", "Herald comes from a different source", "Update Herald and Herald Remote Keys",
                  "Turn on Herald Remote Keys", "Android did not turn it on", "Agree before Remote Keys starts",
                  "Connecting to Herald", "Herald is not running", "Herald's own shortcut is in charge",
                  "Remote Keys is on"}
# SetupActivity's AccessibilityService API disclosure: a dialog over Setup whose two equal buttons share one row,
# "No, thanks" left of centre (focused when it opens) and "Agree" right of it. A focused button is filled with
# Setup's accent, the other with its slate.
DISCLOSURE = "Use of the AccessibilityService API"
SETUP_ACCENT = (0x2E, 0xC4, 0xB6)
SETUP_BUTTON = (0x33, 0x45, 0x5A)
# Ids AccessibilityServiceInfo.getId() gives the two remote shortcut services (tools/emulator/A11yFlags.java).
ADDON_ID = ADDON + "/.RemoteKeysService"
BUILTIN_ID = pkg + "/.MonitorShortcut"
ADDON_LABEL = "Service[label=Herald Remote Keys,"

def addon_bound_by_android():
    """Whether AccessibilityManager lists Herald Remote Keys among its bound services (dumpsys accessibility).

    Bound services run from "Bound services:{" to "Enabled services:{"; a second service starts a new line."""
    found = re.search(r"Bound services:\{(.*?)Enabled services:\{", shell("dumpsys", "accessibility"), re.S)
    return found is not None and ADDON_LABEL in found.group(1)

def package_installed(package):
    return f"package:{package}" in shell("pm", "list", "packages", package).split()

def uninstall(package):
    if package_installed(package):
        require(b"Success" in command(adb + ["uninstall", package], timeout=60), f"uninstall {package} failed")

def install_apk(path, *flags):
    require(b"Success" in command(adb + ["install", *flags, path], timeout=120), f"install {Path(path).name} failed")

def bridge_granted():
    # A signature permission is an install-time grant in the holder's package dump.
    return re.search(r"co\.tbrkr\.herald\.permission\.REMOTE_BRIDGE: granted=true",
                     shell("dumpsys", "package", ADDON)) is not None

def accessibility_saved():
    return (shell("settings", "get", "secure", "enabled_accessibility_services"),
            shell("settings", "get", "secure", "accessibility_enabled"))

def accessibility_restore(saved):
    for name, value in zip(("enabled_accessibility_services", "accessibility_enabled"), saved):
        if value == "null":
            shell("settings", "delete", "secure", name)
        else:
            shell("settings", "put", "secure", name, value)

def accessibility_others(saved):
    return [entry for entry in saved[0].split(":") if entry and entry != "null"
            and not entry.startswith((pkg + "/", ADDON + "/"))]

def set_services(entries):
    if entries:
        shell("settings", "put", "secure", "enabled_accessibility_services", ":".join(entries))
        shell("settings", "put", "secure", "accessibility_enabled", "1")
    else:
        shell("settings", "delete", "secure", "enabled_accessibility_services")

def shortcut_wait(test, seconds, label):
    """The /v1/status whose remote_shortcut passes test within seconds."""
    deadline = time.monotonic() + seconds
    while True:
        status = request("status")
        found = status.get("remote_shortcut")
        if isinstance(found, dict) and test(found):
            return status
        require(time.monotonic() < deadline, f"remote_shortcut did not become {label}: {found}")
        time.sleep(0.25)

def until(test, seconds, label, step=0.25):
    deadline = time.monotonic() + seconds
    while True:
        value = test()
        if value:
            return value
        require(time.monotonic() < deadline, f"{label} within {seconds} s")
        time.sleep(step)

def addon_pid():
    try:
        return shell("pidof", ADDON)
    except ReadingError:
        return ""

def words(text):
    return " ".join(re.sub(r"[^a-z]+", " ", text.lower()).split())

def setup_heading():
    # Read from the screen, never through uiautomator: its UiAutomation service suppresses every Accessibility
    # service while it dumps, so a dump unbinds RemoteKeysService and catches Setup mid-reconnect.
    window = re.escape(ADDON + "/" + ADDON + ".SetupActivity")
    if not re.search(r"mCurrentFocus=Window\{\w+ u0 " + window + r"\}", shell("dumpsys", "window")):
        return None
    _, image = screenshot()
    text = words(ocr(image, 11))
    found = [h for h in SETUP_HEADINGS if words(h) in text]
    return found[0] if len(found) == 1 else None

def near(pixel, colour, tolerance):
    return all(abs(a - b) < tolerance for a, b in zip(pixel, colour))

def disclosure_buttons(image):
    """[(label, focused)] for the two buttons in the bottom quarter, left of centre then right of it.

    A button is the rows its fill dominates: Setup's accent when focused, its slate otherwise (anti-aliased text
    never fills a row). Tesseract misses dark text on the accent in a full-screen read, so each label is read
    alone from a mask of everything that is not its button's fill."""
    width, height = image.size
    found = []
    for x0, x1 in ((0, width // 2), (width // 2, width)):
        half = image.crop((x0, height * 3 // 4, x1, height))
        pixels = half.load()
        best = None
        for fill, tolerance in ((SETUP_ACCENT, 24), (SETUP_BUTTON, 8)):
            rows = {}
            for y in range(0, half.height, 2):
                xs = [x for x in range(0, half.width, 2) if near(pixels[x, y], fill, tolerance)]
                if len(xs) > 100:
                    rows[y] = (xs[0], xs[-1])
            if rows and (best is None or len(rows) > len(best[1])):
                best = (fill, rows)
        if best is None or len(best[1]) < 10:
            found.append((None, False))
            continue
        fill, rows = best
        left, right = min(a for a, _ in rows.values()), max(b for _, b in rows.values())
        button = half.crop((left, min(rows), right + 1, max(rows) + 1))
        mask = Image.new("L", button.size, 255)
        source, target = button.load(), mask.load()
        for y in range(button.height):
            for x in range(button.width):
                if not near(source[x, y], fill, 60):
                    target[x, y] = 0
        found.append((words(ocr(mask, 7)), fill == SETUP_ACCENT))
    return found

def disclosure_reading():
    """What Setup's AccessibilityService API disclosure shows: (focused button or None, why it is None).

    Read from the screen like setup_heading: the dialog's window carries SetupActivity's title, its title is read by
    OCR, and the two buttons by disclosure_buttons."""
    window = re.escape(ADDON + "/" + ADDON + ".SetupActivity")
    if not re.search(r"mCurrentFocus=Window\{\w+ u0 " + window + r"\}", shell("dumpsys", "window")):
        return None, "Setup has no input focus"
    _, image = screenshot()
    width, height = image.size
    if words(DISCLOSURE) not in words(ocr(image.crop((0, 0, width, height // 4)), 11)):
        return None, "no disclosure title"
    buttons = disclosure_buttons(image)
    if [label for label, _ in buttons] != ["no thanks", "agree"]:
        return None, f"buttons read {[label for label, _ in buttons]}"
    focused = [label for label, on in buttons if on]
    if len(focused) != 1:
        return None, f"{len(focused)} buttons focused"
    return ("No, thanks" if focused[0] == "no thanks" else "Agree"), ""

def setup_disclosure():
    """The focused button of Setup's AccessibilityService API disclosure ("No, thanks" or "Agree"), or None."""
    return disclosure_reading()[0]

def a11y_flags():
    """{service id: FLAG_REQUEST_FILTER_KEY_EVENTS requested now} for every Accessibility service Android has bound.

    dumpsys accessibility lists bound services with their capabilities only; the probe reads the live
    AccessibilityServiceInfo flags Android filters keys by. A UiAutomation (uiautomator dump) hides every service
    for about 2 s, so callers read it outside a dump."""
    out = command(adb + ["shell", "CLASSPATH=/data/local/tmp/herald-a11y.dex app_process / A11yFlags"]).decode()
    lines = out.strip().splitlines()
    count = re.fullmatch(r"bound (\d+)", lines[0].strip()) if lines else None
    require(count is not None, "A11yFlags printed no count")
    flags = {}
    for line in lines[1:]:
        found = re.fullmatch(r"service (\S+) flags=-?\d+ capabilities=\d+ filter_key_events=(true|false)", line.strip())
        require(found is not None, "A11yFlags printed an unexpected line")
        flags[found.group(1)] = found.group(2) == "true"
    require(len(flags) == int(count.group(1)), "A11yFlags count and lines differ")
    return flags

def filter_flag(ident, expected, seconds=5):
    """Waits until the bound service ident requests key filtering exactly as expected; returns every flag."""
    deadline = time.monotonic() + seconds
    while True:
        flags = a11y_flags()
        if flags.get(ident) is expected:
            return flags
        require(time.monotonic() < deadline, f"{ident} filter_key_events {flags.get(ident)}, want {expected} ({flags})")
        time.sleep(0.25)

def accessibility_none():
    """Requires that no Accessibility service is enabled or bound on the guest; returns what was read."""
    listed = shell("settings", "get", "secure", "enabled_accessibility_services")
    require(listed in ("null", ""), f"enabled_accessibility_services is {listed!r}")
    master = shell("settings", "get", "secure", "accessibility_enabled")
    require(master in ("null", "", "0"), f"accessibility_enabled is {master!r}")
    def empty():
        dump = shell("dumpsys", "accessibility")
        return all(f"{part}:{{}}" in dump for part in ("Bound services", "Enabled services", "Binding services"))
    until(empty, 5, "AccessibilityManager still lists an enabled, bound or binding service")
    require(a11y_flags() == {}, "a bound Accessibility service is reported")
    require(not input_filter_enabled(), "an Accessibility input filter is on")
    return (f"enabled_accessibility_services {listed}, accessibility_enabled {master}, dumpsys accessibility "
            "Bound/Enabled/Binding services {}, A11yFlags bound 0, InputFilterEnabled false")

def bridge_bound():
    """Whether Herald's RemoteBridgeService has a live binding (the add-on's session runs over it)."""
    return ".RemoteBridgeService" in shell("dumpsys", "activity", "services", pkg)

def addon_service_record():
    """The ServiceRecord id of RemoteKeysService: Android makes a new one when it unbinds and binds the service again."""
    found = re.search(r"ServiceRecord\{(\w+) u0 " + re.escape(ADDON) + r"/\.RemoteKeysService",
                      shell("dumpsys", "activity", "services", ADDON))
    return found.group(1) if found else None

def addon_dormant(seconds, label):
    """For seconds: Herald sees the add-on enabled but never bound or filtering, nothing binds Herald's bridge, and
    Android's live flags for RemoteKeysService have no key filtering. Returns how many readings agreed."""
    deadline = time.monotonic() + seconds
    readings = 0
    while True:
        status = request("status")
        found = status.get("remote_shortcut") or {}
        require(found.get("provider") == "addon" and found.get("enabled") is True and found.get("bound") is False
                and found.get("filtering") is False, f"{label}: remote_shortcut {found}")
        require(not bridge_bound(), f"{label}: RemoteBridgeService is bound")
        require(a11y_flags().get(ADDON_ID) is False, f"{label}: RemoteKeysService not bound or filtering keys")
        require(not input_filter_enabled(), f"{label}: an Accessibility input filter is on")
        readings += 1
        if time.monotonic() >= deadline:
            return readings
        time.sleep(0.5)

def disclosure_focus(expected, seconds=15):
    deadline = time.monotonic() + seconds
    while True:
        found, why = disclosure_reading()
        if found == expected:
            return
        require(time.monotonic() < deadline,
                f"the disclosure did not show with {expected!r} focused within {seconds} s ({found or why})")
        time.sleep(0.5)

def agree_in_setup():
    """Agrees to the disclosure that Setup shows by itself for a turned-on, dormant service, with the D-pad only.

    Returns the seconds from the Agree press to Herald reporting the add-on bound. No uiautomator dump runs here:
    its UiAutomation would unbind the service and blur whether Agree alone activated it."""
    shell("am", "start", "-W", "-n", SETUP)
    disclosure_focus("No, thanks")
    key("DPAD_RIGHT")
    disclosure_focus("Agree")
    started = time.monotonic()
    shell("input", "keyevent", "KEYCODE_DPAD_CENTER")
    shortcut_wait(lambda r: r.get("provider") == "addon" and r.get("enabled") is True and r.get("bound") is True,
                  5, "addon bound after Agree")
    return time.monotonic() - started

def overlay_focused():
    # CardBoard reports a monitor focused before Android moves input focus to the overlay window; a Back sent in
    # between reaches the app underneath. Asks the input dispatcher, which decides where a key goes: WindowManager's
    # mCurrentFocus can name the overlay earlier.
    return re.search(r"FocusedWindows:\s+displayId=0, name='\w+ " + re.escape(pkg) + r"'", shell("dumpsys", "input")) is not None

def focus_card(ident, seconds):
    until(lambda: card_focused(ident), seconds, f"{ident} did not take focus")
    until(overlay_focused, 3, f"{ident} focused but the overlay has no input focus")

def addon_settled(label, filtering=None):
    """Bound again after a uiautomator dump (focused(), Settings navigation) suppressed the Accessibility service."""
    return shortcut_wait(lambda r: r.get("bound") is True and (filtering is None or r.get("filtering") is filtering),
                         10, label)

def open_setup(expected, seconds=8):
    shell("am", "start", "-W", "-n", SETUP)
    return until(lambda: setup_heading() == expected and expected, seconds, f"Herald Remote Keys did not show {expected!r}",
                 step=0.5)

def shortcut_intent(action):
    out = shell("am", "start", "-W", "-a", "co.tbrkr.herald.action." + action)
    require("Error" not in out and "Status: ok" in out, f"am start {action}: {out.splitlines()[-1:]}")

def hud_open():
    return request("hud")["open"]

def card_focused(ident):
    return request("cards/" + ident)["focused"]

def park_monitor(ident, url):
    # An independent corner monitor takes the remote; Back returns control to the program and parks it.
    request("monitors", "POST", {"id": ident, "streams": [{"mjpeg": url, "name": "Porch"}],
                                 "style": {"focus": "auto"}})
    focus_card(ident, 10)
    key("BACK")
    until(lambda: not card_focused(ident), 5, f"Back did not park {ident}")
    require(request("cards/" + ident).get("state") == "showing", f"{ident} left the screen when parked")

def mapping(ident, name, code, press):
    return {"id": ident, "name": name, "key_code": code, "device": None, "device_name": None,
            "press": press, "hold": "none", "double": "none", "keep_normal": False}

def put_keys(keys):
    revision = request("remote_keys")["revision"]
    return call("remote_keys", "PUT", {"revision": revision, "keys": keys})

def fresh_pairing():
    # A reinstalled Herald has a new TLS identity: drop the old pin and token, enable and pair again.
    global cert_sha256
    if auth.exists():
        auth.unlink()
    cert_sha256 = None
    shell("appops", "set", pkg, "SYSTEM_ALERT_WINDOW", "allow")
    key("WAKEUP")
    enable_receiving()
    pair()

def port_listening():
    for table in ("tcp", "tcp6"):
        for row in shell("cat", "/proc/net/" + table).splitlines()[1:]:
            fields = row.split()
            if len(fields) >= 4 and fields[1].upper().endswith(":1F2B") and fields[3] == "0A":
                return True
    return False

def herald_service_running():
    return ".HeraldService" in shell("dumpsys", "activity", "services", pkg)

SECTIONS = ["Setup", "Pairing & clients", "Looks", "Categories", "Display", "Remote", "Sound & voice", "Integrations",
            "Status", "Herald Pro", "About"]

def goto_section(name):
    """Herald Settings in front with the rail's focus on section name, from wherever its focus was left."""
    start_settings()
    for _ in range(6):
        current = focused()
        if current in SECTIONS:
            break
        key("DPAD_LEFT")
        if focused() == current:
            key("BACK")  # A pane Left cannot leave (an editor's rows): Back returns to the list it came from.
    for _ in range(len(SECTIONS)):
        current = focused()
        require(current in SECTIONS, f"Settings focus {current!r} is not on the sections")
        if current == name:
            return
        key("DPAD_DOWN" if SECTIONS.index(name) > SECTIONS.index(current) else "DPAD_UP")
    require(focused() == name, f"section {name} not reached")

def settings_category_editor():
    # Settings → Categories → General opens the category editor: one Back returns to the list, a second to the
    # sections, so the focused row shows exactly how many Backs arrived.
    goto_section("Categories")
    key("DPAD_RIGHT")
    require(focused() == "General", "General category not focused")
    key("DPAD_CENTER")
    require(focused().startswith("Look"), "category editor did not open")

def select_shortcut_mode(label):
    # Remote → Remote shortcut → the mode list (the API has no route for the classic mode).
    goto_section("Remote")
    key("DPAD_RIGHT")
    for step in range(20):
        if focused() == "Remote shortcut":
            break
        require(step < 19, "Remote shortcut row not reached")
        key("DPAD_DOWN")
    key("DPAD_CENTER")
    time.sleep(0.5)
    rows = [n for n in ui().iter("node") if n.get("package") == pkg and n.get("content-desc") in
            ("Off", "Mute", "Hold Back", "Hold OK")]
    offered = [n.get("content-desc") for n in rows]
    if label not in offered:
        key("BACK")
        return offered
    for _ in range(len(offered) + 1):
        if focused() == label:
            break
        key("DPAD_DOWN" if offered.index(label) > offered.index(focused()) else "DPAD_UP")
    require(focused() == label, f"{label} not focused in the mode list")
    key("DPAD_CENTER")
    time.sleep(0.5)
    return offered

def addon_free():
    notes = []
    saved = accessibility_saved()
    others = accessibility_others(saved)
    server = None
    try:
        # 1. Reverse install order: the add-on first, then the Herald that declares REMOTE_BRIDGE.
        set_services(others)
        uninstall(ADDON)
        uninstall(pkg)
        install_apk("/apk/herald-remote-keys.apk")
        require(not bridge_granted(), "REMOTE_BRIDGE granted before Herald declared it")
        install_apk("/apk/herald-universal.apk", "-g")
        require(bridge_granted(), "REMOTE_BRIDGE not granted to the add-on installed before Herald")
        fresh_pairing()
        status = request("status")
        found = status.get("remote_shortcut") or {}
        require(status.get("remote_keys_v1") is True and found.get("provider") == "addon"
                and found.get("enabled") is False and found.get("bound") is False,
                f"add-on installed first, Accessibility off: {found}")
        notes.append("add-on installed before Herald: REMOTE_BRIDGE granted=true once Herald installed; "
                     "provider addon, enabled/bound false")

        # 2. Play baseline without the add-on.
        uninstall(ADDON)
        status = request("status")
        require(status.get("edition") == "play", f"edition {status.get('edition')!r}, want play")
        require("remote_keys_v1" not in status and "remote_shortcut" not in status,
                "Play without the add-on reports remote keys")
        require((status.get("tv") or {}).get("navigation_supported") is False, "navigation_supported without the add-on")
        for path, method, body in (("remote_keys", "GET", None), ("remote_keys/learn", "POST", {})):
            code, reply = call(path, method, body)
            require(code == 404 and reply.get("error") == "not available", f"{method} /v1/{path} HTTP {code}")
        # The Remote page offers the add-on on Google Play. OK is not pressed: the emulator's Play Store has no account.
        goto_section("Remote")
        offered = [n.get("text") or (n.get("content-desc") or "").split(", ")[0] for n in ui().iter("node")
                   if n.get("package") == pkg]
        require("Get Herald Remote Keys on Google Play" in offered, "the Remote page does not offer the add-on on Google Play")
        key("HOME")
        notes.append("Play without the add-on: edition play, no remote_keys_v1/remote_shortcut, "
                     "navigation_supported false, /v1/remote_keys and /learn 404, Remote page offers "
                     "Herald Remote Keys on Google Play")

        # 3. ShortcutActivity with a populated HUD, a parked monitor and no Accessibility service at all: every
        #    service on the guest is turned off (finally restores them), and the setting, AccessibilityManager, the
        #    live service flags and the input filter all agree before and after the intents.
        set_services([])
        shell("settings", "put", "secure", "accessibility_enabled", "0")
        baseline = accessibility_none()
        key("HOME")
        request("cards/clear", "POST", {"all": True})
        request("chips/e31-hud", "PUT", {"text": "Ready", "position": "top_right", "visibility": "on_demand"})
        server, url = solid_mjpeg()
        park_monitor("e31-cam", url)
        require(hud_open() is False, "HUD open before the intents")
        shortcut_intent("OPEN_HUD")
        until(hud_open, 3, "OPEN_HUD did not open the HUD")
        shortcut_intent("OPEN_HUD")
        time.sleep(0.5)
        require(hud_open() is True, "a second OPEN_HUD closed the HUD")
        shortcut_intent("TOGGLE_HUD")
        until(lambda: hud_open() is False, 3, "TOGGLE_HUD did not close the HUD")
        shortcut_intent("TOGGLE_HUD")
        until(hud_open, 3, "TOGGLE_HUD did not open the HUD")
        shortcut_intent("TOGGLE_HUD")
        until(lambda: hud_open() is False, 3, "TOGGLE_HUD did not close the HUD again")
        require(card_focused("e31-cam") is False, "monitor not parked before FOCUS_MONITOR")
        shortcut_intent("FOCUS_MONITOR")
        focus_card("e31-cam", 3)
        key("BACK")
        until(lambda: not card_focused("e31-cam"), 3, "Back did not park the monitor again")
        accessibility_none()
        goto_section("Setup")
        stop_receiving()
        key("HOME")
        until(lambda: not herald_service_running(), 5, "HeraldService still running after Stop receiving")
        shortcut_intent("OPEN_HUD")
        time.sleep(2)
        require(not herald_service_running() and not port_listening(),
                "OPEN_HUD with receiving off started HeraldService")
        enable_receiving()
        notes.append(f"zero-Accessibility baseline before ShortcutActivity: {baseline}; ShortcutActivity: OPEN_HUD "
                     "opened (twice stays open), TOGGLE_HUD closed/opened/closed, FOCUS_MONITOR focused the parked "
                     "monitor, and the same zero-Accessibility reading held after the intents; receiving off: "
                     "OPEN_HUD left HeraldService stopped and 7979 closed; receiving on again")

        # 4. The add-on after Herald: Setup screen, Accessibility discovery, enabled and bound.
        shell("logcat", "-b", "all", "-c")
        services_before = installed_accessibility_services()
        install_apk("/apk/herald-remote-keys.apk")
        require(bridge_granted(), "REMOTE_BRIDGE not granted to the add-on installed after Herald")
        status = request("status")
        found = status.get("remote_shortcut") or {}
        require(status.get("remote_keys_v1") is True and found.get("provider") == "addon"
                and found.get("bound") is False and (status.get("tv") or {}).get("navigation_supported") is True,
                f"add-on installed, Accessibility off: {found}")
        # AccessibilityManager counts the services it found (dumpsys names only bound ones); PackageManager names them.
        require(ADDON + "/.RemoteKeysService" in shell("cmd", "package", "query-services", "--brief", "-a",
                                                       "android.accessibilityservice.AccessibilityService"),
                "RemoteKeysService does not resolve as an AccessibilityService")
        until(lambda: installed_accessibility_services() == services_before + 1, 5,
              "AccessibilityManager did not discover RemoteKeysService")
        open_setup("Turn on Herald Remote Keys")
        png, _ = screenshot()
        Path("/tmp/herald-e31-addon-setup.png").write_bytes(png)
        key("HOME")
        notes.append(f"add-on after Herald: granted, AccessibilityManager installed services {services_before} → "
                     f"{services_before + 1}, Setup 'Turn on Herald Remote Keys'")

        # 4b. Turned on over ADB before anyone agreed to the disclosure (no Android confirmation either): Android binds
        #     RemoteKeysService, which must stay dormant until the person agrees in Setup (review finding 2).
        set_services(others + [ADDON_SERVICE])
        listed = shell("settings", "get", "secure", "enabled_accessibility_services")
        until(addon_bound_by_android, 10, "Android did not bind RemoteKeysService")
        filter_flag(ADDON_ID, False)
        readings = addon_dormant(3, "enabled over ADB, no consent")
        shell("am", "start", "-W", "-n", SETUP)
        disclosure_focus("No, thanks")
        png, _ = screenshot()
        Path("/tmp/herald-e31-addon-disclosure.png").write_bytes(png)
        key("DPAD_CENTER")  # No, thanks
        until(lambda: setup_heading() == "Agree before Remote Keys starts", 10,
              "declining did not leave Setup on 'Agree before Remote Keys starts'", step=0.5)
        declined = addon_dormant(2, "disclosure declined")
        notes.append(f"enabled over ADB before consent: Android bound it (dumpsys accessibility Bound services "
                     f"lists Herald Remote Keys), dormant for 3 s ({readings} readings: Herald provider addon, enabled true, bound false, filtering false; no "
                     f"RemoteBridgeService binding; A11yFlags RemoteKeysService filter_key_events false; "
                     f"InputFilterEnabled false); Setup opened on the AccessibilityService API disclosure by itself "
                     f"with 'No, thanks' focused; No, thanks → Setup 'Agree before Remote Keys starts', still dormant "
                     f"({declined} readings)")

        # 4c. Agree in Setup with the D-pad: the service Android already bound activates in its process at once. Nothing
        #     touches Accessibility, so the same RemoteKeysService (pid and ServiceRecord) serves the session.
        pid, record = addon_pid(), addon_service_record()
        require(pid and record, "RemoteKeysService has no process or ServiceRecord before Agree")
        key("DPAD_CENTER")  # Review and agree, Setup's first button
        took = agree_in_setup()
        status = request("status")
        require(status.get("edition") == "play" and status.get("remote_keys_v1") is True
                and (status.get("tv") or {}).get("navigation_supported") is True, "Play + add-on capability flags")
        require(bridge_bound(), "RemoteBridgeService not bound after Agree")
        require(shell("settings", "get", "secure", "enabled_accessibility_services") == listed,
                "enabled_accessibility_services changed during consent")
        require(addon_pid() == pid and addon_service_record() == record and
                addon_bound_by_android(),
                "RemoteKeysService was unbound or re-created instead of activated in place")
        open_setup("Remote Keys is on")
        crashes = shell("logcat", "-d", "-b", "crash")
        require(f"Process: {ADDON}," not in crashes and f"Process: {pkg}," not in crashes,
                "a Herald or add-on crash was logged")
        notes.append(f"Review and agree → disclosure ('No, thanks' focused) → Right → 'Agree' focused → OK: Herald "
                     f"provider addon, enabled+bound {took:.1f} s after OK, edition play, remote_keys_v1, "
                     f"navigation_supported true, RemoteBridgeService bound; enabled_accessibility_services untouched, "
                     f"same RemoteKeysService pid {pid} and ServiceRecord {record} (activated in place, no Accessibility "
                     f"toggle); Setup 'Remote Keys is on', no crash in the crash log")

        # 5. Herald Free through the add-on.
        code, reply = put_keys([mapping("red", "Red", 183, "event")])
        require(code == 402 and "Herald Pro required" in str(reply.get("error")), f"Free event key: HTTP {code} {reply}")
        code, reply = call("tv/media", "POST", {"command": "back"})
        require(code == 402 and "Herald Pro required for TV media control" in str(reply.get("error")),
                f"Free tv/media back: HTTP {code} {reply}")
        shortcut = request("status")["remote_shortcut"]
        require(shortcut.get("mode") == "hold_back" and shortcut.get("target") == "monitor",
                f"default shortcut {shortcut.get('mode')}/{shortcut.get('target')}")
        request("chips/e31-hud", "PUT", {"text": "Ready", "position": "top_right", "visibility": "on_demand"})
        park_monitor("e31-cam", url)
        settings_category_editor()
        addon_settled("filtering for Hold Back", filtering=True)
        # The probe's positive control: with a parked monitor for Hold Back, Android's live flags show the filter on.
        filter_flag(ADDON_ID, True)
        remote_session(remote_press("KEY_BACK"))
        time.sleep(1.0)
        after_short = focused()
        require(after_short == "General", f"one short Back through the add-on left {after_short!r} focused")
        addon_settled("filtering again after reading Settings focus", filtering=True)
        remote_session(remote_press("KEY_BACK", 1500))
        focus_card("e31-cam", 3)
        time.sleep(1.0)
        key("BACK")
        until(lambda: not card_focused("e31-cam"), 3, "Back did not park the monitor after Hold Back")
        after_long = focused()
        require(after_long == "General", f"Hold Back also went back in Settings ({after_long!r} focused)")
        hold_back = "Hold Back: a short press went back exactly once, a hold focused the parked monitor and sent no Back"
        offered = select_shortcut_mode("Hold OK")
        if "Hold OK" in offered:
            require(request("status")["remote_shortcut"].get("mode") == "hold_ok", "Hold OK not selected")
            key("BACK")
            require(focused() == "Remote", "Back from Remote rows did not return to the sections")
            key("DPAD_UP")
            require(focused() == "Display", "Display not above Remote")
            key("DPAD_UP")
            require(focused() == "Categories", "Categories not above Display")
            key("DPAD_RIGHT")
            require(focused() == "General", "General category not focused")
            addon_settled("filtering for Hold OK", filtering=True)
            remote_session(remote_press("KEY_SELECT"))
            time.sleep(1.0)
            after_ok = focused()
            require(after_ok.startswith("Look"), f"one short OK through the add-on left {after_ok!r} focused")
            addon_settled("filtering again after reading Settings focus", filtering=True)
            remote_session(remote_press("KEY_SELECT", 1500))
            focus_card("e31-cam", 3)
            time.sleep(1.0)
            key("BACK")
            until(lambda: not card_focused("e31-cam"), 3, "Back did not park the monitor after Hold OK")
            after_hold = focused()
            require(after_hold.startswith("Look"), f"Hold OK also pressed OK in Settings ({after_hold!r} focused)")
            hold_ok = "Hold OK: a short press selected exactly once, a hold focused the monitor and sent no OK"
        else:
            hold_ok = f"Hold OK not offered by the add-on on this image (modes {offered})"
        key("HOME")
        addon_settled("bound before learning")
        code, learned = learn_while(remote_press("KEY_RED"))
        require(code == 200 and learned.get("key_code") == 183, f"learn KEY_RED: HTTP {code} {learned}")
        code, reply = put_keys([mapping("red", "Red", 183, "hud")])
        require(code == 200, f"Free hud key: HTTP {code} {reply}")
        shortcut_wait(lambda r: r.get("active") == 1 and r.get("keys") == 1 and r.get("mode") == "off"
                      and r.get("filtering") is True, 5, "one active hud key replacing the classic mode")
        require(hud_open() is False, "HUD open before KEY_RED")
        remote_session(remote_press("KEY_RED"))
        until(hud_open, 3, "KEY_RED did not open the HUD")
        request("hud", "PUT", {"open": False})
        notes.append(f"Free: event key PUT 402, tv/media back 402; Hold Back with a parked monitor: A11yFlags "
                     f"RemoteKeysService filter_key_events true (the probe's positive control); {hold_back}; {hold_ok}; "
                     f"learned KEY_RED "
                     f"(183 {learned.get('key_name')}), Free hud key PUT 200 (mode off), KEY_RED opened the HUD")

        # 6. Accessibility off while the add-on's process stays up (Setup open). RemoteKeysService.onUnbind sends
        #    MSG_BYE and then unbinds the bridge, so RemoteBridgeService.onUnbind runs too: this reading shows the
        #    session ends at once with the process alive, not which of the two ended it. MSG_BYE on its own, with the
        #    add-on's binder still alive, is proven by the JVM BridgeHostTest in tools/build.sh.
        open_setup("Remote Keys is on")
        before = addon_pid()
        require(before, "add-on process not running with Setup open")
        started = time.monotonic()
        set_services(others)
        shortcut_wait(lambda r: r.get("bound") is False and r.get("enabled") is False, 3, "unbound")
        took = time.monotonic() - started
        require(addon_pid() == before, "the add-on's process restarted or died")
        until(lambda: not bridge_bound(), 3, "RemoteBridgeService still bound after Accessibility off")
        open_setup("Turn on Herald Remote Keys")
        notes.append(f"Accessibility off with Setup open (add-on pid {before} alive throughout): Herald bound false "
                     f"{took:.1f} s later and RemoteBridgeService unbound; onUnbind sends MSG_BYE and unbinds, so this "
                     f"run does not separate MSG_BYE from RemoteBridgeService.onUnbind (the JVM BridgeHostTest 'MSG_BYE "
                     f"alone ends the session while the add-on's binder lives' does)")

        # 7. On again over ADB, then HeraldService stopped and restarted: consent_accepted is stored, so every
        #    reconnect happens without the disclosure coming back.
        set_services(others + [ADDON_SERVICE])
        shortcut_wait(lambda r: r.get("bound") is True, 10, "bound again")
        open_setup("Remote Keys is on")
        require(setup_disclosure() is None, "the disclosure came back after Accessibility off and on")
        goto_section("Setup")
        stop_receiving()
        open_setup("Herald is not running")
        enable_receiving()
        shortcut_wait(lambda r: r.get("bound") is True and r.get("enabled") is True, 10, "bound after Start receiving")
        open_setup("Remote Keys is on")
        key("HOME")
        since = shell("date", "+%Y-%m-%d %H:%M:%S")
        command(adb + ["shell", f"am force-stop {pkg}"])
        result = command(adb + ["shell", f"cmd deviceidle tempwhitelist -d 10000 {pkg}; am broadcast -a "
                                f"{pkg}.action.ENABLE_RECEIVING -n {pkg}/.ShellReceiver -f 32"]).decode()
        require("result=-1" in result, "restart broadcast refused after force-stop")
        wait_info()
        started = time.monotonic()
        shortcut_wait(lambda r: r.get("bound") is True, 15, "bound after Herald's process restarted")
        rebound = time.monotonic() - started
        require(any(at >= since for at in bridge_wakes()), "no BRIDGE_WAKE delivered to the add-on after Herald started")
        open_setup("Remote Keys is on")
        require(setup_disclosure() is None, "the disclosure came back after Herald restarted")
        notes.append(f"Accessibility on again over ADB: bound, Setup 'Remote Keys is on' with no disclosure (consent "
                     f"kept); Stop receiving: bridge kept, Setup 'Herald is not running'; Start receiving: bound; "
                     f"force-stop + ENABLE_RECEIVING: BRIDGE_WAKE sent, bound {rebound:.1f} s after /v1/info, Setup "
                     f"'Remote Keys is on' with no disclosure")
        return "; ".join(notes)
    finally:
        if server is not None:
            server.shutdown()
        for path, method, body in (("remote_keys", None, None), ("hud", "PUT", {"open": False}),
                                   ("cards/e31-cam", "DELETE", None), ("chips/e31-hud", "DELETE", None)):
            try:
                if path == "remote_keys":
                    code, doc = call("remote_keys")
                    if code == 200 and doc.get("keys"):
                        call("remote_keys", "PUT", {"revision": doc["revision"], "keys": []})
                else:
                    call(path, method, body)
            except Exception:
                pass
        accessibility_restore(saved)
        uninstall(ADDON)

def bridge_wakes():
    """Enqueue times of the BRIDGE_WAKE broadcasts Android delivered to the add-on's WakeReceiver (newest kept)."""
    times, record = [], None
    for line in shell("dumpsys", "activity", "broadcasts").splitlines():
        line = line.strip()
        if line.startswith("BroadcastRecord{"):
            record = {"wake": line.endswith(" co.tbrkr.herald.action.BRIDGE_WAKE/u0} to user 0")}
        elif record is None:
            continue
        elif line.startswith("enqueueClockTime="):
            record["at"] = line[len("enqueueClockTime="):][:23]
        elif line.startswith("DELIVERED"):
            record["delivered"] = True
        elif (line == f"name={ADDON}.WakeReceiver" and record.get("wake") and record.get("delivered")
              and "at" in record):
            times.append(record["at"])
    return times

def installed_accessibility_services():
    found = re.search(r"installedServiceCount=(\d+)", shell("dumpsys", "accessibility"))
    require(found is not None, "dumpsys accessibility has no installedServiceCount")
    return int(found.group(1))

def input_filter_enabled():
    """Whether any Accessibility service has Android route key events through its filter (dumpsys input)."""
    found = re.search(r"InputFilterEnabled: (true|false)", shell("dumpsys", "input"))
    require(found is not None, "dumpsys input has no InputFilterEnabled")
    return found.group(1) == "true"

def addon_pro():
    notes = []
    saved = accessibility_saved()
    others = accessibility_others(saved)
    token = PRO_TOKEN.read_text().strip()
    try:
        set_services(others)
        uninstall(ADDON)
        install_apk(PRO_UNIVERSAL, "-r", "-g")
        wait_info()
        install_apk("/apk/herald-remote-keys.apk")
        require(bridge_granted(), "REMOTE_BRIDGE not granted with the Pro fixture")
        license = request("license", "POST", {"token": token})
        require(license.get("pro") is True or request("status").get("pro") is True, "fixture license not active")
        status = request("status")
        require(status.get("pro") is True and status.get("edition") == "play", "Play fixture not Pro")
        set_services(others + [ADDON_SERVICE])
        # The add-on was installed again (E31's finally removed it with its data): dormant until Agree in Setup.
        until(addon_bound_by_android, 10, "Android did not bind RemoteKeysService")
        addon_dormant(1, "Pro fixture, no consent yet")
        took = agree_in_setup()
        key("HOME")
        code, reply = put_keys([mapping("red", "Red", 183, "event")])
        require(code == 200, f"Pro event key: HTTP {code} {reply}")
        shortcut_wait(lambda r: r.get("active") == 1 and r.get("filtering") is True, 5, "filtering the event key")
        key("HOME")
        before = request("status")
        remote_session(remote_press("KEY_RED"))
        event = wait_event(before["event_seq"], lambda e: e["type"] == "remote.key", 3)
        require(event is not None, "no remote.key event within 3 s")
        require((event.get("key"), event.get("name"), event.get("gesture")) == ("red", "Red", "single_press"),
                f"remote.key {event}")
        code, reply = call("tv/media", "POST", {"command": "back"})
        require(code == 200 and reply.get("method") == "accessibility" and reply.get("command") == "back",
                f"bound tv/media back: HTTP {code} {reply}")
        set_services(others)
        shortcut_wait(lambda r: r.get("bound") is False, 5, "unbound")
        code, reply = call("tv/media", "POST", {"command": "back"})
        require(code == 409 and reply.get("error") == "shortcut off", f"unbound tv/media back: HTTP {code} {reply}")
        notes.append(f"Pro (fixture license) on Play + add-on: dormant until Agree in Setup, bound {took:.1f} s after "
                     "it; event key PUT 200, one KEY_RED → remote.key {key red, name Red, gesture single_press}; "
                     "tv/media back 200 method accessibility bound, 409 shortcut off unbound")

        # Both providers on: the Remote shortcut edition's built-in service wins and the add-on idles.
        install_apk(PRO_REMOTE_SHORTCUT, "-r", "-g")
        wait_info()
        set_services(others + [BUILTIN_SERVICE, ADDON_SERVICE])
        status = shortcut_wait(lambda r: r.get("provider") == "builtin" and r.get("enabled") is True
                               and r.get("bound") is True and r.get("active") == 1 and r.get("filtering") is True,
                               10, "builtin bound and filtering")
        require(status.get("edition") == "remote_shortcut" and status.get("pro") is True,
                f"edition {status.get('edition')}, pro {status.get('pro')}")
        listed = shell("settings", "get", "secure", "enabled_accessibility_services").split(":")
        require(BUILTIN_SERVICE in listed and ADDON_SERVICE in listed, "both services not enabled")
        open_setup("Herald's own shortcut is in charge")
        require(input_filter_enabled(), "no key filter with the built-in shortcut filtering")
        # Both bound at once, before MonitorShortcut is turned off: Android's live flags show only the built-in
        # service asking for key events; the add-on, told builtin_active, keeps FLAG_REQUEST_FILTER_KEY_EVENTS off.
        both = filter_flag(ADDON_ID, False)
        require(both.get(BUILTIN_ID) is True, f"MonitorShortcut not filtering while both are bound ({both})")
        require(set(both) >= {ADDON_ID, BUILTIN_ID}, f"both services not bound ({both})")
        require(bridge_bound(), "the add-on has no session with Herald while both are bound")
        found = request("status").get("remote_shortcut") or {}
        require(found.get("provider") == "builtin" and found.get("filtering") is True,
                f"remote_shortcut while both are bound: {found}")
        key("HOME")
        time.sleep(1.0)
        before = request("status")
        remote_session(remote_press("KEY_RED"))
        time.sleep(3.0)
        window = request(f"events?after={before['event_seq']}&wait=0")
        require(not window["gap"] and not window["reset"] and window["stream"] == before["stream"],
                "event stream reset or lost records")
        presses = [e for e in window["events"] if e["type"] == "remote.key"]
        require(len(presses) == 1 and presses[0].get("key") == "red",
                f"{len(presses)} remote.key events for one press with both providers on")
        # MonitorShortcut off, the add-on still on and bound: the built-in provider stays in charge, so the add-on
        # must hold no key. Nothing filters keys and a press produces no event.
        set_services(others + [ADDON_SERVICE])
        shortcut_wait(lambda r: r.get("provider") == "builtin" and r.get("bound") is False, 5, "builtin unbound")
        until(lambda: not input_filter_enabled(), 5, "a key filter stayed on with only the idle add-on enabled")
        alone = filter_flag(ADDON_ID, False)
        require(BUILTIN_ID not in alone, f"MonitorShortcut still bound after it was turned off ({alone})")
        open_setup("Herald's own shortcut is in charge")
        key("HOME")
        before = request("status")
        remote_session(remote_press("KEY_RED"))
        time.sleep(3.0)
        window = request(f"events?after={before['event_seq']}&wait=0")
        idle = [e for e in window["events"] if e["type"] == "remote.key"]
        require(not idle, f"{len(idle)} remote.key events from the idle add-on")
        notes.append("Remote shortcut fixture with MonitorShortcut and RemoteKeysService both enabled and bound: "
                     "provider builtin (filtering true), add-on Setup 'Herald's own shortcut is in charge' over a live "
                     "RemoteBridgeService session, A11yFlags MonitorShortcut filter_key_events true and "
                     "RemoteKeysService filter_key_events false at the same time; one KEY_RED → exactly 1 remote.key in 3 s, no gap or reset; MonitorShortcut off with the "
                     "add-on on: A11yFlags RemoteKeysService alone, filter_key_events false, InputFilterEnabled false, "
                     "Setup still 'Herald's own shortcut is in charge', KEY_RED → 0 events")
        return "; ".join(notes)
    finally:
        try:
            code, doc = call("remote_keys")
            if code == 200 and doc.get("keys"):
                call("remote_keys", "PUT", {"revision": doc["revision"], "keys": []})
        except Exception:
            pass
        accessibility_restore(saved)
        uninstall(ADDON)

# PLAN-20261226-play-remote-keys-rollout T12: the Google Play edition with Herald's own remote buttons
# (herald-play-remote, the play AAB plus tools/shortcut-service.xml), with and without the add-on. Herald Free.
PLAY_REMOTE = "/apk/herald-play-remote-universal.apk"
MOVE_ROW = "Use remote buttons without the add-on"

def remote_row(label):
    """Herald Settings → Remote with the row that starts with label focused."""
    goto_section("Remote")
    key("DPAD_RIGHT")
    for step in range(20):
        if focused().startswith(label):
            return
        require(step < 19, f"Remote row {label!r} not reached")
        key("DPAD_DOWN")

def herald_disclosure(agree):
    """Answers Herald's own Accessibility disclosure, which must open with "No, thanks" focused, with the D-pad."""
    until(lambda: focused() == "No, thanks", 5, "Herald's disclosure did not open with 'No, thanks' focused")
    if agree:
        key("DPAD_RIGHT")
        require(focused() == "Agree & open settings", "Right did not focus 'Agree & open settings'")
        # focused() is a uiautomator dump, which unbinds every Accessibility service for about 2 s.
        listed = shell("settings", "get", "secure", "enabled_accessibility_services").split(":")
        if BUILTIN_SERVICE in listed:
            until(lambda: BUILTIN_ID in a11y_flags(), 10, "Android did not bind MonitorShortcut again")
    key("DPAD_CENTER")

def hold_back(label):
    """Hold Back with a parked monitor: a short press goes back exactly once, a hold focuses the monitor only."""
    settings_category_editor()
    addon_settled(f"filtering for Hold Back ({label})", filtering=True)
    remote_session(remote_press("KEY_BACK"))
    time.sleep(1.0)
    found = focused()
    require(found == "General", f"{label}: one short Back left {found!r} focused")
    addon_settled(f"filtering again ({label})", filtering=True)
    remote_session(remote_press("KEY_BACK", 1500))
    focus_card("e33-cam", 3)
    time.sleep(1.0)
    key("BACK")
    until(lambda: not card_focused("e33-cam"), 3, f"{label}: Back did not park the monitor again")
    found = focused()
    require(found == "General", f"{label}: Hold Back also went back in Settings ({found!r} focused)")
    key("HOME")
    addon_settled(f"filtering on the home screen ({label})", filtering=True)

def play_builtin():
    notes = []
    saved = accessibility_saved()
    others = accessibility_others(saved)
    server = None
    def shortcut():
        return request("status").get("remote_shortcut") or {}
    try:
        # 1. Google Play updates a TV whose add-on runs the buttons: nothing may change for its owner.
        set_services(others)
        uninstall(ADDON)
        uninstall(pkg)
        install_apk("/apk/herald-universal.apk", "-g")
        install_apk("/apk/herald-remote-keys.apk")
        fresh_pairing()
        set_services(others + [ADDON_SERVICE])
        until(addon_bound_by_android, 10, "Android did not bind RemoteKeysService")
        agree_in_setup()
        install_apk(PLAY_REMOTE, "-r")
        wait_info()
        status = shortcut_wait(lambda r: r.get("provider") == "addon" and r.get("enabled") is True
                               and r.get("bound") is True, 15, "the add-on, bound again after the update")
        require(status.get("edition") == "play" and status["remote_shortcut"].get("mode") == "hold_back",
                f"after the update: edition {status.get('edition')}, {status['remote_shortcut']}")
        server, url = solid_mjpeg()
        park_monitor("e33-cam", url)
        hold_back("add-on after the update")
        flags = filter_flag(ADDON_ID, True)
        require(BUILTIN_ID not in flags, f"MonitorShortcut is bound although nobody turned it on ({flags})")
        open_setup("Remote Keys is on")
        # Android turns the add-on off, for example after an update: Home Assistant must still see it as the one in use.
        set_services(others)
        found = shortcut_wait(lambda r: r.get("enabled") is False and r.get("bound") is False, 5, "off")["remote_shortcut"]
        require(found.get("provider") == "addon" and found.get("mode") == "hold_back", f"add-on turned off: {found}")
        set_services(others + [ADDON_SERVICE])
        shortcut_wait(lambda r: r.get("provider") == "addon" and r.get("bound") is True, 10, "the add-on on again")
        notes.append("Play update with a working add-on: provider addon, bound, Hold Back works (short press back once, "
                     "hold focuses the parked monitor), MonitorShortcut not bound, Setup 'Remote Keys is on'; add-on "
                     "turned off: still provider addon, mode hold_back")

        # 2. Handover on request, and back.
        remote_row(MOVE_ROW)
        Path("/tmp/herald-e33-move.png").write_bytes(screenshot()[0])
        key("DPAD_CENTER")
        herald_disclosure(agree=False)
        until(lambda: focused().startswith(MOVE_ROW), 5, "No, thanks did not return to the Remote page")
        key("DPAD_CENTER")
        herald_disclosure(agree=True)
        until(lambda: not resumed(), 5, "Agree did not leave Herald for Android's Accessibility settings")
        key("BACK")  # Android's page opened in Herald's task: after Home, opening Herald would show that page again.
        until(resumed, 5, "Back did not return from Android's Accessibility settings to Herald")
        key("HOME")
        found = shortcut_wait(lambda r: r.get("bound") is True, 10, "bound with consent only")["remote_shortcut"]
        require(found.get("provider") == "addon", f"consent alone moved the buttons: {found}")
        set_services(others + [ADDON_SERVICE, BUILTIN_SERVICE])
        shortcut_wait(lambda r: r.get("provider") == "builtin" and r.get("enabled") is True and r.get("bound") is True
                      and r.get("filtering") is True, 10, "the built-in service, filtering")
        both = filter_flag(ADDON_ID, False)
        require(both.get(BUILTIN_ID) is True, f"MonitorShortcut does not filter keys ({both})")
        hold_back("built-in with both services on")
        open_setup("Herald's own shortcut is in charge")
        key("HOME")
        set_services(others + [ADDON_SERVICE])
        started = time.monotonic()
        shortcut_wait(lambda r: r.get("provider") == "addon" and r.get("bound") is True and r.get("filtering") is True,
                      5, "the add-on after the built-in service was turned off")
        took = time.monotonic() - started
        filter_flag(ADDON_ID, True)
        hold_back("add-on again")
        notes.append(f"'{MOVE_ROW}' opens Herald's disclosure on 'No, thanks'; No, thanks changes nothing; Agree opens "
                     "Android's settings and leaves the add-on in charge until MonitorShortcut is on; then provider "
                     "builtin, only MonitorShortcut filters, each press once, Setup 'Herald's own shortcut is in "
                     f"charge'; MonitorShortcut off: the add-on filters again {took:.1f} s later")

        # 3. A new TV without the add-on: nothing is reported as in use, and nothing runs without consent.
        set_services(others)
        uninstall(ADDON)
        uninstall(pkg)
        install_apk(PLAY_REMOTE, "-g")
        fresh_pairing()
        status = request("status")
        found = status.get("remote_shortcut") or {}
        want = {"provider": "builtin", "mode": "off", "active": 0, "enabled": False, "bound": False, "filtering": False}
        require(status.get("edition") == "play" and all(found.get(k) == v for k, v in want.items()),
                f"new TV: edition {status.get('edition')}, {found}")
        park_monitor("e33-cam", url)
        set_services(others + [BUILTIN_SERVICE])
        shortcut_wait(lambda r: r.get("enabled") is True, 5, "enabled over ADB")
        until(lambda: BUILTIN_ID in a11y_flags(), 10, "Android did not bind MonitorShortcut")
        for _ in range(6):
            found = shortcut()
            require(found.get("bound") is False and found.get("filtering") is False and found.get("mode") == "off",
                    f"MonitorShortcut acts without consent: {found}")
            require(a11y_flags().get(BUILTIN_ID) is False and not input_filter_enabled(), "a key filter without consent")
            time.sleep(0.5)
        settings_category_editor()
        remote_session(remote_press("KEY_BACK"))
        time.sleep(1.0)
        require(focused() == "General", "Back did not pass through a service without consent")
        notes.append("new TV without the add-on: provider builtin, mode off, active 0, off; MonitorShortcut on over ADB "
                     "without consent: Android binds it, bound false, no key filter for 3 s, Back passes through")

        # 4. The disclosure on that TV: declining keeps it dormant, agreeing starts the service Android already runs.
        remote_row("Remote shortcut")
        key("DPAD_CENTER")
        until(lambda: focused() == "No, thanks", 5, "Herald's disclosure did not open")
        Path("/tmp/herald-e33-disclosure.png").write_bytes(screenshot()[0])
        herald_disclosure(agree=False)
        until(lambda: focused().startswith("Remote shortcut"), 5, "No, thanks did not return to the Remote page")
        require(resumed(), "No, thanks left Herald's settings")
        until(lambda: BUILTIN_ID in a11y_flags(), 10, "Android did not bind MonitorShortcut again")
        found = shortcut()
        require(found.get("bound") is False and found.get("mode") == "off", f"after No, thanks: {found}")
        listed = shell("settings", "get", "secure", "enabled_accessibility_services")
        key("DPAD_CENTER")
        herald_disclosure(agree=True)
        shortcut_wait(lambda r: r.get("provider") == "builtin" and r.get("bound") is True and r.get("mode") == "hold_back"
                      and r.get("filtering") is True, 5, "the built-in service after Agree")
        require(resumed(), "Agree opened Android's settings although the service is already on")
        require(shell("settings", "get", "secure", "enabled_accessibility_services") == listed,
                "enabled_accessibility_services changed during consent")
        hold_back("built-in after Agree")
        set_services(others)
        found = shortcut_wait(lambda r: r.get("bound") is False, 5, "off after use")["remote_shortcut"]
        require(found.get("provider") == "builtin" and found.get("mode") == "hold_back", f"turned off after use: {found}")
        notes.append("disclosure with the D-pad: No, thanks returns to the Remote page and stores nothing; Agree starts "
                     "the running service in place, Hold Back works; turned off after use: mode hold_back, so Home "
                     "Assistant can offer to turn it on")

        # 5. Nothing else came with the service.
        package = shell("dumpsys", "package", pkg)
        extra = [name for name in ("PACKAGE_USAGE_STATS", "READ_TV_LISTINGS", "QUERY_ALL_PACKAGES", "REQUEST_INSTALL_PACKAGES",
                                   "TvStateNotificationListener", "BIND_NOTIFICATION_LISTENER_SERVICE") if name in package]
        require(not extra, f"the Play package declares {extra}")
        crashes = shell("logcat", "-d", "-b", "crash")
        require(f"Process: {ADDON}," not in crashes and f"Process: {pkg}," not in crashes, "a Herald crash was logged")
        notes.append("no usage access, TV listings, package query, install or notification listener in the package; no crash")
        return "; ".join(notes)
    finally:
        if server is not None:
            server.shutdown()
        try:
            call("cards/e33-cam", "DELETE")
        except Exception:
            pass
        accessibility_restore(saved)
        uninstall(ADDON)

def away():
    def b64url(raw):
        return base64.urlsafe_b64encode(raw).decode("ascii").rstrip("=")

    def screen_is_on():
        dump = shell("dumpsys", "power")
        return "mWakefulness=Awake" in dump

    def wait_for(pred, timeout_s, message):
        deadline = time.monotonic() + timeout_s
        while time.monotonic() < deadline:
            val = pred()
            if val:
                return val
            time.sleep(0.25)
        raise ReadingError(message)

    address = socket.gethostbyname(socket.gethostname())
    try:
        probe_unix = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        probe_unix.connect("/relay/relay.sock")
        probe_unix.close()
    except OSError as exc:
        raise ReadingError(f"relay unix socket unavailable: {exc}")

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((address, 0))
    srv.listen(32)
    relay_port = srv.getsockname()[1]
    bridge_stop = threading.Event()
    bridge_conns = []
    bridge_lock = threading.Lock()

    def pipe(src, dst):
        try:
            while True:
                chunk = src.recv(65536)
                if not chunk:
                    break
                dst.sendall(chunk)
        except OSError:
            pass
        finally:
            try:
                dst.shutdown(socket.SHUT_WR)
            except OSError:
                pass

    def accept_bridge():
        srv.settimeout(0.5)
        while not bridge_stop.is_set():
            try:
                client, _ = srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            try:
                upstream = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
                upstream.connect("/relay/relay.sock")
            except OSError:
                client.close()
                continue
            with bridge_lock:
                bridge_conns.append(client)
                bridge_conns.append(upstream)
            threading.Thread(target=pipe, args=(client, upstream), daemon=True).start()
            threading.Thread(target=pipe, args=(upstream, client), daemon=True).start()

    bridge_thread = threading.Thread(target=accept_bridge, daemon=True)
    bridge_thread.start()
    edge_client_id = None
    mgr_token = None
    mgr_client_id = None

    def call_as(token, path, method="GET", body=None, timeout=8):
        require(cert_sha256 is not None, "certificate mismatch")
        conn = http.client.HTTPSConnection("127.0.0.1", 7979, timeout=timeout,
                                           context=ssl._create_unverified_context())
        try:
            conn.connect()
            require(hashlib.sha256(conn.sock.getpeercert(binary_form=True)).hexdigest() == cert_sha256,
                    "certificate mismatch")
            headers = {}
            if token:
                headers["Authorization"] = f"Bearer {token}"
            if body is not None:
                headers["Content-Type"] = "application/json"
            conn.request(method, "/v1/" + path, json.dumps(body) if body is not None else None, headers)
            reply = conn.getresponse()
            return reply.status, json.loads(reply.read())
        finally:
            conn.close()

    def stub(path, method="GET", body=None):
        conn = http.client.HTTPConnection(address, relay_port, timeout=10)
        try:
            headers = {"Content-Type": "application/json"} if body is not None else {}
            conn.request(method, path, json.dumps(body) if body is not None else None, headers)
            resp = conn.getresponse()
            data = json.loads(resp.read())
            require(resp.status == 200, f"stub {path} HTTP {resp.status}: {data}")
            return data
        except (OSError, http.client.HTTPException) as exc:
            raise ReadingError(f"stub {path} failed: {type(exc).__name__}: {exc}")
        finally:
            conn.close()

    step = "init"
    try:
        step = "stub_init"
        wait_for(lambda: stub("/_stub/status").get("ok") is True, 10, "stub relay bridge did not answer")
        stub("/_stub/reset", "POST", {})

        # Ensure Pro is active so the edge-glow-only look (ambient-glow) is allowed without changing Free limits.
        step = "pro_install"
        if request("status").get("pro") is not True:
            install_apk(PRO_UNIVERSAL, "-r", "-g")
            wait_info()
            token = PRO_TOKEN.read_text().strip()
            lic = request("license", "POST", {"token": token})
            require(lic.get("pro") is True or request("status").get("pro") is True, "Pro fixture license not active")

        step = "setup_away"
        comp0 = request("companion")
        require(comp0.get("away_v1", {}).get("state") == "off", f"expected dormant away_v1 off, got {comp0.get('away_v1')}")

        relay_url = f"http://{address}:{relay_port}"
        request("settings", "PUT", {"away": {"server": relay_url}})
        now_s = int(time.time())
        pass_payload = json.dumps({
            "v": 1, "env": "test", "sub": "0123456789abcdef0123456789abcdef",
            "plan": "monthly", "paid": now_s + 86400, "iat": now_s - 60, "exp": now_s + 86400,
        }, separators=(",", ":")).encode("utf-8")
        pass_str = f"HRAP1.{b64url(pass_payload)}.{b64url(bytes([0x30] * 64))}"
        ticket_str = f"HRAH1.{b64url(bytes([0x5a] * 48))}"
        request("companion/away/pass", "POST", {"pass": pass_str, "ticket": ticket_str})
        # POST /v1/companion/away requires role Manager itself (Admin gets 403).
        admin_code, _ = call("companion/away", "POST", {"enabled": True})
        require(admin_code == 403, f"expected 403 for Admin on companion/away, got {admin_code}")
        invite = request("clients/invite", "POST", {"role": "manager", "client": "E35 Manager"})
        redeemed = call_as(None, "pair/redeem", "POST", {"client": "E35 Manager", "secret": invite["invite"]})
        require(redeemed[0] == 200 and redeemed[1].get("role") == "manager", f"E35 manager redeem failed: {redeemed}")
        mgr_token = redeemed[1]["token"]
        clients_list = request("companion/clients").get("clients", [])
        mgr_row = next((c for c in clients_list if c.get("name") == "E35 Manager"), None)
        mgr_client_id = mgr_row["id"] if mgr_row else None
        on_code, on_res = call_as(mgr_token, "companion/away", "POST", {"enabled": True})
        require(on_code == 200 and on_res.get("state") == "on", f"expected away on, got {on_code} {on_res}")
        wait_for(lambda: stub("/_stub/status").get("tv_online") is True, 15, "TV did not connect to stub relay")

        step = "link_create"
        link_res = request("companion/away/link", "POST", {})
        box = link_res["box"]
        link = link_res["link"]
        secret = link_res["secret"]
        link_key = link_res["key"]

        def answers_for(ref_id):
            rows = stub("/_stub/answers", "POST", {"box": box, "link": link, "key": link_key})["answers"]
            return [a for a in rows if a.get("ref") == ref_id]

        key("HOME")
        request("cards/clear", "POST", {"all": True})

        # 1. Screen off -> card arrives -> waiting -> stub drops ack & reconnects -> screen on -> exactly 1 card & shown.
        step = "case1_dropped_ack"
        key("SLEEP")
        wait_for(lambda: not screen_is_on(), 10, "screen did not turn off for case 1")
        stub("/_stub/fault", "POST", {"drop_next_ack": 1})
        m1 = "11111111111111111111111111111101"
        stub("/_stub/send", "POST", {
            "box": box, "link": link, "secret": secret, "key": link_key, "id": m1, "seq": 1,
            "body": {"title": "Away One", "message": "Dropped ack card", "duration": 30},
        })
        wait_for(lambda: any(a.get("state") == "waiting" for a in answers_for(m1)), 12, "m1 waiting answer missing")
        wait_for(lambda: any(a.get("id") == m1 for a in stub("/_stub/status")["dropped_acks"]), 10, "m1 ack not dropped")
        connects1 = stub("/_stub/status")["connects"]
        stub("/_stub/close", "POST", {"box": box, "retry_now": True})
        wait_for(lambda: stub("/_stub/status")["connects"] > connects1 and any(a.get("id") == m1 for a in stub("/_stub/status")["acks"]),
                 15, "TV did not reconnect and ack replayed m1")
        key("WAKEUP")
        wait_for(screen_is_on, 10, "screen did not wake for case 1")
        wait_for(lambda: any(a.get("state") == "shown" for a in answers_for(m1)), 12, "m1 shown answer missing")
        st1 = request("status")
        require(st1["cards_visible"] == 1 and st1["cards_queued"] == 0, f"expected 1 card on screen, got {st1}")
        shown_count = sum(1 for a in answers_for(m1) if a.get("state") == "shown")
        require(shown_count == 1, f"expected 1 shown answer for m1, got {shown_count}")
        request("cards/clear", "POST", {"all": True})

        # 2. Same with cancel after lost ack -> no card on screen & taken_back.
        step = "case2_cancel_after_dropped_ack"
        key("SLEEP")
        wait_for(lambda: not screen_is_on(), 10, "screen did not turn off for case 2")
        stub("/_stub/fault", "POST", {"drop_next_ack": 1})
        m2 = "22222222222222222222222222222202"
        c2 = "22222222222222222222222222222299"
        stub("/_stub/send", "POST", {
            "box": box, "link": link, "secret": secret, "key": link_key, "id": m2, "seq": 2,
            "body": {"title": "Away Two", "message": "Cancel after dropped ack", "duration": 30},
        })
        wait_for(lambda: any(a.get("state") == "waiting" for a in answers_for(m2)), 12, "m2 waiting answer missing")
        wait_for(lambda: any(a.get("id") == m2 for a in stub("/_stub/status")["dropped_acks"]), 10, "m2 ack not dropped")
        stub("/_stub/cancel", "POST", {
            "box": box, "link": link, "secret": secret, "key": link_key,
            "id": c2, "target_id": m2, "target_seq": 2,
        })
        connects2 = stub("/_stub/status")["connects"]
        stub("/_stub/close", "POST", {"box": box, "retry_now": True})
        wait_for(lambda: stub("/_stub/status")["connects"] > connects2
                 and any(a.get("id") == m2 for a in stub("/_stub/status")["acks"])
                 and any(a.get("state") == "taken_back" for a in answers_for(m2)),
                 15, "m2 taken_back or replay ack missing after cancel and reconnect")
        key("WAKEUP")
        wait_for(screen_is_on, 10, "screen did not wake for case 2")
        time.sleep(1.5)
        st2 = request("status")
        require(st2["cards_visible"] == 0 and st2["cards_queued"] == 0, f"cancelled card appeared on screen: {st2}")
        require(not any(a.get("state") == "shown" for a in answers_for(m2)), "cancelled card was answered shown")

        # 3. Edge-glow-only card (ambient-glow) while pairing screen is open -> waiting and NOT shown, then shown once pairing closes.
        step = "case3_open_pairing"
        key("HOME")
        time.sleep(1)
        _, before_pair = screenshot()
        p_code, _ = call("pair/start", "POST", {"client": "AwayEdge"})
        require(p_code == 200, f"pair/start failed HTTP {p_code}")
        pair_digits = wait_for(lambda: read_code(before_pair, screenshot()[1]), 15, "pairing screen did not appear")
        step = "case3_edge_glow_waiting"
        m3 = "33333333333333333333333333333303"
        stub("/_stub/send", "POST", {
            "box": box, "link": link, "secret": secret, "key": link_key, "id": m3, "seq": 3,
            "body": {"title": "Glow", "message": "Edge only", "look": "ambient-glow", "duration": 60},
        })
        wait_for(lambda: any(a.get("state") == "waiting" for a in answers_for(m3)), 12, "m3 waiting answer missing")
        time.sleep(2.0)
        require(not any(a.get("state") == "shown" for a in answers_for(m3)),
                f"edge-glow card was shown while pairing was open: {answers_for(m3)}")
        step = "case3_finish_pairing"
        f_code, _ = call("pair/finish", "POST", {"client": "AwayEdge", "code": pair_digits})
        require(f_code == 200, f"pair/finish failed HTTP {f_code}")
        # Track the temporary client id for cleanup.
        for c in request("companion/clients")["clients"]:
            if c.get("client") == "AwayEdge":
                edge_client_id = c.get("id")
        # PairingWindow shows paired banner for 5 s, then removes itself and triggers overlay redraw -> edge glow attaches.
        step = "case3_edge_glow_shown"
        wait_for(lambda: any(a.get("state") == "shown" for a in answers_for(m3)), 15,
                 f"edge-glow card not shown after pairing closed: {answers_for(m3)}")
        request("cards/clear", "POST", {"all": True})

        # 4. `left` from stub while card is waiting -> screen turns on -> card does NOT come up, and unlink arrives.
        step = "case4_left"
        key("SLEEP")
        wait_for(lambda: not screen_is_on(), 10, "screen did not turn off for case 4")
        m4 = "44444444444444444444444444444404"
        stub("/_stub/send", "POST", {
            "box": box, "link": link, "secret": secret, "key": link_key, "id": m4, "seq": 4,
            "body": {"title": "Away Four", "message": "Dropped by left", "duration": 30},
        })
        wait_for(lambda: any(a.get("state") == "waiting" for a in answers_for(m4)), 12, "m4 waiting answer missing")
        stub("/_stub/left", "POST", {"box": box, "link": link})
        wait_for(lambda: any(u.get("link") == link for u in stub("/_stub/status")["unlinks"]), 12, "unlink did not arrive after left")
        key("WAKEUP")
        wait_for(screen_is_on, 10, "screen did not wake for case 4")
        time.sleep(1.5)
        st4 = request("status")
        require(st4["cards_visible"] == 0 and st4["cards_queued"] == 0, f"card after left appeared on screen: {st4}")
        require(not any(a.get("state") == "shown" for a in answers_for(m4)), "card after left was answered shown")

        return "dropped-ack replay showed 1 card, cancel after dropped ack showed 0, edge-glow waited for pairing then showed, left dropped card and sent unlink"
    except ReadingError as exc:
        raise ReadingError(f"{step}: {exc}")
    finally:
        try:
            key("WAKEUP")
        except Exception:
            pass
        try:
            if mgr_token:
                call_as(mgr_token, "companion/away", "POST", {"enabled": False})
            call("settings", "PUT", {"away": {"server": "https://anywhere.tbrkr.co"}})
            call("cards/clear", "POST", {"all": True})
            if edge_client_id:
                call(f"companion/clients/{edge_client_id}", "DELETE")
            if mgr_client_id:
                call(f"companion/clients/{mgr_client_id}", "DELETE")
        except Exception:
            pass
        bridge_stop.set()
        try:
            srv.close()
        except OSError:
            pass
        with bridge_lock:
            for s in bridge_conns:
                try:
                    s.close()
                except OSError:
                    pass
        bridge_thread.join(timeout=2)

failures = []
def check(k, fn):
    try:
        reading = fn()
    except Exception as exc:
        # Only our controlled readings may reach evidence. Library exceptions can contain inputs.
        message = str(exc) if isinstance(exc, ReadingError) else type(exc).__name__
        print(f"- {k} — {message} (exit 1) — fail", flush=True)
        failures.append(k)
        return False
    print(f"- {k} — {reading} (exit 0) — pass", flush=True)
    return True

def when(ready, k, fn):
    if ready:
        return check(k, fn)
    print(f"- {k} — prerequisite failed (no exit code) — n/a", flush=True)
    failures.append(k)
    return False

# Scene, the scene that must pass first, its check. They run in this order.
SCENES = [
    ("E01", None, install),
    ("E07", "E01", tls),
    ("E08", "E07", pair),
    ("E16", "E08", chip_navigation),
    ("E17", "E08", chip_monitor_sides),
    ("E18", "E08", camera_failures),
    ("E19", "E08", camera_rtsps),
    ("E20", "E08", camera_icons),
    ("E21", "E08", camera_title),
    ("E22", "E08", rtsp_setup),
    ("E23", "E08", camera_fallback),
    ("E24", "E08", shortcut_health),
    ("E25", "E08", answer_mode),
    ("E26", "E08", remote_keys),
    ("E27", "E08", fire_tv_overlay_pair),
    ("E28", "E08", media_gaps),
    ("E29", "E08", tv_state_control),
    ("E02", "E08", lambda: card_back(False)),
    ("E03", "E08", lambda: card_back(True)),
    ("E04", "E01", navigation),
    ("E05", "E01", insets),
    ("E06", "E08", render),
    ("E13", "E08", chip_hud),
    ("E14", "E08", chip_tooltips),
    ("E15", "E08", chip_motion),
    ("E34", "E08", reminder),  # Moves the guest clock and sets it back; E09 then clears what Herald stored meanwhile
    ("E09", "E08", fresh_state),
    ("E10", "E09", boot_checks),
    ("E11", "E10", ntfy),
    ("E12", "E10", update),
    ("E30", "E12", play_billing),  # E12 installs the Play edition
    ("E31", "E08", addon_free),
    ("E32", "E31", addon_pro),
    ("E33", "E08", play_builtin),  # Installs its own Herald and add-on
    ("E35", "E08", away),
]
needs = {k: ready for k, ready, _ in SCENES}
chosen = set()
for k in sys.argv[2:] or needs:
    while k:
        chosen.add(k)
        k = needs[k]
passed = {None}
for k, ready, fn in SCENES:
    if k in chosen and when(ready in passed, k, fn):
        passed.add(k)
private.cleanup()
sys.exit(int(bool(failures)))
PY
for style in soft strong; do
    if inside test -s "/tmp/herald-chip-shadow-$style.png"; then
        inside cat "/tmp/herald-chip-shadow-$style.png" > "$root/out/hud-chip-shadow-$style.png"
    fi
done
if inside test -s /tmp/herald-chip-overflow.png; then
    inside cat /tmp/herald-chip-overflow.png > "$root/out/hud-chip-overflow.png"
fi
for label in focused idle restored; do
    if inside test -s "/tmp/herald-e16-$label.png"; then
        inside cat "/tmp/herald-e16-$label.png" > "$root/out/e16-close-$label.png"
    fi
done
for shot in e20-camera-icons e21-camera-title e23-camera-fallback e28-focus-large e31-addon-setup e33-move e33-disclosure; do
    if inside test -s "/tmp/herald-$shot.png"; then
        inside cat "/tmp/herald-$shot.png" > "$root/out/$shot.png"
    fi
done
if inside test -s /tmp/herald-hud-chip-focus.webp; then
    inside cat /tmp/herald-hud-chip-focus.webp > "$root/out/hud-chip-focus.webp"
fi
exit "$readings_rc"
