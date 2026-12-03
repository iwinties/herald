"""Isolated, generated camera geometry and encoded-media controls."""

import base64
import hashlib
import json
import math
import os
from pathlib import Path
import re
import select
import signal
import subprocess
import tempfile
import time

SEED = 2602


def chart(width, height, sar):
    """PPM fiducials with a display-space circle, including anamorphic source pixels."""
    background = bytes((55, 71, 101))
    rows = [bytearray(background * width) for _ in range(height)]
    radius = min(width * sar, height) * 0.25
    for y, row in enumerate(rows):
        offset = (y + 0.5 - height / 2) / radius
        if abs(offset) < 1:
            span = math.sqrt(1 - offset * offset) * radius / sar
            left, right = round(width / 2 - span), round(width / 2 + span)
            row[left * 3 : right * 3] = bytes((248, 230, 16)) * (right - left)
    colors = [(255, 60, 60), (50, 235, 75), (50, 120, 255), (235, 235, 235)]
    side = min(width, height) // 9
    for i, color in enumerate(colors):
        x, y = (width - side if i % 2 else 0), (height - side if i // 2 else 0)
        for row in rows[y : y + side]:
            row[x * 3 : (x + side) * 3] = bytes(color) * side
    return f"P6\n{width} {height}\n255\n".encode() + b"".join(rows)


def generate_fixtures(directory):
    """Generate numbered H.264 controls without a server or household configuration."""
    directory.mkdir(parents=True, exist_ok=True)
    specs = [
        ("wide", 1280, 720, 15, "1/1", 15),
        ("classic", 960, 720, 15, "1/1", 15),
        ("square", 720, 720, 15, "1/1", 15),
        ("portrait", 720, 1280, 15, "1/1", 15),
        ("anamorphic", 720, 576, 15, "16/15", 15),
        ("full-hd", 1920, 1080, 30, "1/1", 30),
        ("intra", 1280, 720, 15, "1/1", 1),
        ("static", 1280, 720, 15, "1/1", 15),
    ]
    # Use an explicit font in the offline Linux image, which has no Fontconfig configuration.
    font = Path("/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf")
    font_option = f"fontfile={font}:" if font.is_file() else ""
    manifest = {
        "font_sha256": hashlib.sha256(font.read_bytes()).hexdigest() if font_option else None,
        "seed": SEED,
        "encoder": "libx264",
        "profile": "baseline",
        "pix_fmt": "yuv420p",
        "preset": "veryfast",
        "crf": 20,
        "threads": 1,
        "seconds": 2,
        "ffmpeg": subprocess.check_output(
            ["ffmpeg", "-version"], text=True
        ).splitlines()[0],
        "fixtures": [],
    }
    with tempfile.TemporaryDirectory(prefix="herald-chart-") as temporary:
        ppm = Path(temporary) / "pattern.ppm"
        for name, width, height, fps, sar, gop in specs:
            path = directory / (name + ".mp4")
            if path.exists():
                raise FileExistsError(path)
            num, den = map(int, sar.split("/"))
            ppm.write_bytes(chart(width, height, num / den))
            text = "still" if name == "static" else "%{n}   %{pts}"
            vf = (
                f"setsar={sar},drawtext={font_option}text='{text}':fontcolor=white:fontsize={height // 24}"
                ":x=w/5:y=h*0.84"
            )
            if name != "static":
                vf += (f",drawtext={font_option}text='+':fontcolor=white:fontsize={height // 12}"
                       f":x='mod(n*17+{SEED},w-tw)':y=h*0.18")
            subprocess.run(
                [
                    "ffmpeg",
                    "-nostdin",
                    "-v",
                    "error",
                    "-loop",
                    "1",
                    "-framerate",
                    str(fps),
                    "-i",
                    str(ppm),
                    "-t",
                    "2",
                    "-filter_threads",
                    "1",
                    "-vf",
                    vf,
                    "-an",
                    "-c:v",
                    "libx264",
                    "-threads",
                    "1",
                    "-profile:v",
                    "baseline",
                    "-preset",
                    "veryfast",
                    "-crf",
                    "20",
                    "-pix_fmt",
                    "yuv420p",
                    "-g",
                    str(gop),
                    "-keyint_min",
                    str(gop),
                    "-sc_threshold",
                    "0",
                    "-bf",
                    "0",
                    str(path),
                ],
                check=True,
            )
            probe = json.loads(
                subprocess.check_output(
                    [
                        "ffprobe",
                        "-v",
                        "error",
                        "-select_streams",
                        "v:0",
                        "-show_entries",
                        "stream=width,height,codec_name,avg_frame_rate,pix_fmt,sample_aspect_ratio:frame=key_frame,pts_time",
                        "-of",
                        "json",
                        str(path),
                    ]
                )
            )
            track = probe["streams"][0]
            frames = probe["frames"]
            keys = [i for i, frame in enumerate(frames) if frame["key_frame"]]
            assert (
                track["width"],
                track["height"],
                track["pix_fmt"],
                track["codec_name"],
            ) == (width, height, "yuv420p", "h264")
            assert (
                track["sample_aspect_ratio"] == sar.replace("/", ":")
                and track["avg_frame_rate"] == f"{fps}/1"
            )
            assert len(frames) == 2 * fps and keys == list(range(0, len(frames), gop))
            assert all(
                abs(float(frame["pts_time"]) - i / fps) < 0.00001
                for i, frame in enumerate(frames)
            )
            manifest["fixtures"].append(
                dict(
                    name=name,
                    width=width,
                    height=height,
                    sar=sar,
                    fps=fps,
                    gop=gop,
                    frames=len(frames),
                    sha256=hashlib.sha256(path.read_bytes()).hexdigest(),
                )
            )
    (directory / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    return manifest


def measure_pixels(rgb, width, height, aspect):
    """Check the observed picture edges, corner colors and circle in display pixels."""

    if len(rgb) != width * height * 3:
        raise ValueError("unexpected RGB buffer size")

    def color(x, y):
        i = (y * width + x) * 3
        return rgb[i : i + 3]

    def close(pixel, expected):
        return all(abs(a - b) < 40 for a, b in zip(pixel, expected))

    def span(coords):
        points = list(coords)
        return min(points), max(points) + 1

    scale = min(width / aspect, height)
    dw, dh = aspect * scale, scale
    left, top = (width - dw) / 2, (height - dh) / 2
    # Scan lines cross the background or the bright circle. Black bars have no channel above 30.
    bounds = (
        *span(x for x in range(width) if max(color(x, height // 2)) > 30),
        *span(y for y in range(height) if max(color(width // 2, y)) > 30),
    )
    expected = (left, left + dw, top, top + dh)
    if max(abs(a - b) for a, b in zip(bounds, expected)) > 1:
        raise ValueError(f"unexpected picture bounds {bounds} for {expected}")
    for i, target in enumerate(
        ((255, 60, 60), (50, 235, 75), (50, 120, 255), (235, 235, 235))
    ):
        x = round(left + dw * (0.98 if i % 2 else 0.02))
        y = round(top + dh * (0.98 if i // 2 else 0.02))
        if not close(color(x, y), target):
            raise ValueError(f"corner marker {i} missing at {x}, {y}")
    cx, cy = width // 2, height // 2
    xs = span(x for x in range(width) if close(color(x, cy), (248, 230, 16)))
    ys = span(y for y in range(height) if close(color(cx, y), (248, 230, 16)))
    axes = (xs[1] - xs[0], ys[1] - ys[0])
    if 100 * abs(axes[0] - axes[1]) > 2 * axes[1]:
        raise ValueError(f"distorted circle axes {axes}")
    return dict(edges=bounds, circle_axes=axes)


def checked_aspect(expected, stream):
    sar = stream.get("sample_aspect_ratio")
    if (stream["width"], stream["height"], sar) != (expected["width"], expected["height"], expected["sar"].replace("/", ":")):
        raise ValueError("coded dimensions or sample aspect differ from the fixture contract")
    n, d = map(int, sar.split(":"))
    return stream["width"] * n / (stream["height"] * d)


def encoded_geometry(directory, manifest):
    output = {}
    for f in manifest["fixtures"][:5]:
        clip = directory / (f["name"] + ".mp4")
        stream = json.loads(subprocess.check_output(["ffprobe", "-v", "error", "-select_streams", "v:0",
            "-show_entries", "stream=width,height,sample_aspect_ratio", "-of", "json", str(clip)]))["streams"][0]
        aspect = checked_aspect(f, stream)
        dw, dh = round(min(640, 360 * aspect)), round(min(360, 640 / aspect))
        vf = f"scale={dw}:{dh},setsar=1,format=rgb24,pad=640:360:(ow-iw)/2:(oh-ih)/2"
        raw = subprocess.check_output(
            [
                "ffmpeg",
                "-v",
                "error",
                "-threads",
                "1",
                "-i",
                str(directory / (f["name"] + ".mp4")),
                "-filter_threads",
                "1",
                "-vf",
                vf,
                "-frames:v",
                "1",
                "-threads",
                "1",
                "-pix_fmt",
                "rgb24",
                "-f",
                "rawvideo",
                "-",
            ]
        )
        output[f["name"]] = measure_pixels(raw, 640, 360, aspect)
    return output


def browser_geometry(binary, page, isolated, clip):
    """Inspect the compositor's pixels for the bundled video CSS as one live track changes shape."""
    style = re.search(r"<style>.*?</style>", page.decode(), re.S).group()
    html = """<!doctype html><meta charset=utf-8>STYLE
<div style="width:640px;height:360px"><video muted autoplay playsinline></video></div>
<script>
const c=document.createElement('canvas'),v=document.querySelector('video');
let stream,track;
function paint(){
  const w=c.width,h=c.height,ctx=c.getContext('2d'),side=Math.floor(Math.min(w,h)/9);
  ctx.fillStyle='rgb(55,71,101)';ctx.fillRect(0,0,w,h);
  ['rgb(255,60,60)','rgb(50,235,75)','rgb(50,120,255)','rgb(235,235,235)'].forEach((color,i)=>{
    ctx.fillStyle=color;ctx.fillRect(i%2?w-side:0,i>1?h-side:0,side,side);
  });
  ctx.fillStyle='rgb(248,230,16)';ctx.beginPath();ctx.arc(w/2,h/2,Math.min(w,h)/4,0,2*Math.PI);ctx.fill();
}
async function shape(w,h){
  c.width=w;c.height=h;paint();
  const drawing=setInterval(paint,40);
  try{
    if(!stream){stream=c.captureStream(15);track=stream.getVideoTracks()[0];v.srcObject=stream;await v.play();}
    await new Promise((resolve,reject)=>{
      const timer=setTimeout(()=>reject(Error('no live geometry frame')),7000);
      function frame(now,meta){
        if(meta.width===w && meta.height===h && v.videoWidth===w && v.videoHeight===h){
          clearTimeout(timer);requestAnimationFrame(()=>requestAnimationFrame(resolve));return;
        }
        v.requestVideoFrameCallback(frame);
      }
      v.requestVideoFrameCallback(frame);
    });
  }finally{clearInterval(drawing);}
  return track===v.srcObject.getVideoTracks()[0] && getComputedStyle(v).objectFit==='contain';
}
async function encoded(){
  if(!v.canPlayType('video/mp4; codecs="avc1.42E01E"')) return "unsupported";
  stream.getTracks().forEach(t=>t.stop());v.srcObject=null;v.src="anamorphic.mp4";v.loop=true;
  await v.play();
  await new Promise(resolve=>v.requestVideoFrameCallback(()=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
  return [v.videoWidth,v.videoHeight];
}
</script>""".replace("STYLE", style)
    with tempfile.TemporaryDirectory(prefix="herald-browser-pixels-") as tmp:
        folder = Path(tmp)
        document = folder / "geometry.html"
        document.write_text(html)
        (folder / "anamorphic.mp4").write_bytes(clip.read_bytes())
        args = [
            str(binary),
            "--headless",
            "--remote-debugging-pipe",
            "--disable-background-networking",
            "--hide-scrollbars",
            "--force-device-scale-factor=1",
            "--window-size=800,600",
            "--autoplay-policy=no-user-gesture-required",
            "--user-data-dir=" + str(folder / "profile"),
        ]
        if isolated:
            args.append("--no-sandbox")
        # Chromium's local debugging pipe reads fd 3 and writes fd 4. There is no debugging socket.
        proc = subprocess.Popen(
            ["sh", "-c", 'exec 3<&0 4>&1; exec "$@"', "pixel-fixture", *args],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            start_new_session=True,
        )
        buffer = bytearray()
        sequence = 0

        def call(method, params=None, session=None):
            nonlocal sequence
            sequence += 1
            req = {"id": sequence, "method": method, "params": params or {}}
            if session:
                req["sessionId"] = session
            proc.stdin.write(json.dumps(req).encode() + b"\0")
            proc.stdin.flush()
            until = time.monotonic() + 12
            while time.monotonic() < until:
                if 0 not in buffer:
                    if not select.select(
                        [proc.stdout], [], [], max(0, until - time.monotonic())
                    )[0]:
                        break
                    data = os.read(proc.stdout.fileno(), 131072)
                    if not data:
                        raise RuntimeError("geometry browser exited")
                    buffer.extend(data)
                    continue
                cut = buffer.index(0)
                msg = json.loads(buffer[:cut])
                del buffer[: cut + 1]
                if msg.get("id") == sequence:
                    if "error" in msg:
                        raise ValueError("browser geometry command failed: " + method)
                    return msg["result"]
            raise TimeoutError("browser geometry deadline: " + method)

        try:
            target = call("Target.createTarget", {"url": document.as_uri()})["targetId"]
            sess = call("Target.attachToTarget", {"targetId": target, "flatten": True})[
                "sessionId"
            ]
            for _ in range(40):
                ready = call(
                    "Runtime.evaluate",
                    {
                        "expression": "typeof shape === 'function'",
                        "returnByValue": True,
                    },
                    sess,
                )
                if ready["result"].get("value"):
                    break
                time.sleep(0.05)
            def pixels(aspect):
                capture = call(
                    "Page.captureScreenshot",
                    {
                        "format": "png",
                        "clip": {
                            "x": 0,
                            "y": 0,
                            "width": 640,
                            "height": 360,
                            "scale": 1,
                        },
                    },
                    sess,
                )
                rgb = subprocess.run(
                    [
                        "ffmpeg",
                        "-nostdin",
                        "-v",
                        "error",
                        "-threads",
                        "1",
                        "-i",
                        "pipe:0",
                        "-frames:v",
                        "1",
                        "-threads",
                        "1",
                        "-pix_fmt",
                        "rgb24",
                        "-f",
                        "rawvideo",
                        "-",
                    ],
                    input=base64.b64decode(capture["data"]),
                    stdout=subprocess.PIPE,
                    check=True,
                ).stdout
                return measure_pixels(rgb, 640, 360, aspect)

            result = []
            for w, h in [(640, 360), (480, 360), (360, 360), (360, 640), (640, 360)]:
                ready = call(
                    "Runtime.evaluate",
                    {
                        "expression": f"shape({w},{h})",
                        "awaitPromise": True,
                        "returnByValue": True,
                    },
                    sess,
                )
                if ready["result"].get("value") is not True:
                    raise ValueError("live track or contain geometry changed")
                result.append(
                    dict(width=w, height=h, **pixels(w / h))
                )
            opened = call("Runtime.evaluate", {"expression":"encoded()","awaitPromise":True,
                          "returnByValue":True}, sess)["result"].get("value")
            if opened == "unsupported":
                url = {"status": "unsupported"}
            elif opened == [768, 576]:
                url = {"status": "rendered", "element_size": opened, **pixels(4 / 3)}
            else:
                raise ValueError("supported generated H.264 clip failed to render")
            return result, url
        finally:
            if proc.poll() is None:
                os.killpg(proc.pid, signal.SIGTERM)
            try:
                proc.wait(3)
            except subprocess.TimeoutExpired:
                os.killpg(proc.pid, signal.SIGKILL)
                proc.wait()
            proc.stdin.close()
            proc.stdout.close()
