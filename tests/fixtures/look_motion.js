// Observe the real Web Animations calls from Studio and the bundled webOS receiver.
// The first move goes from Lamps (70%) to Shades (open). Distances are in 1080p
// units. Studio uses container units while the TV draws in native pixels.
(() => {
  const settle = "thread sidecar proof lowlight bookmark selvedge mist terrazzo reserve cove sprint cobalt halftone fringe satsuma monument matcha signal-box postcard deep-sea lilac-press speedway rosewater nocturne ink-wash".split(" ");
  const curve = "cubic-bezier(0.2,0.75,0.25,1)";
  const native = Element.prototype.animate;
  let trace = null;
  let changes = null;
  window.startChangeTrace = () => { changes = []; };
  window.checkChangeTrace = (name, kind) => {
    const actual = changes;
    changes = null;
    const want = [];
    if (name !== "odeon" && kind !== "still") {
      if (kind === "action") want.push(["action", 130, 0]);
      if (kind === "chip") {
        want.push(["chip", 320, 0]);
        if (name === "aperture") want.push(["motif-blades", 280, 0]);
        if (name === "stereo") want.push(["motif-needle", 360, 0]);
        if (name === "koi") want.push(["motif-tail", 370, 0]);
        if (name === "departures") want.push(["motif-digit", 170, 39]);
      }
    }
    if (JSON.stringify(want) !== JSON.stringify(actual))
      throw new Error(name + " " + kind + " expected " + JSON.stringify(want) + " received " + JSON.stringify(actual));
  };
  window.checkPanelSize = ref => {
    const tiles = [...document.querySelectorAll("[data-composition] .tile, [data-composition] [data-chip-id]")];
    if (ref.look === "cutout") {
      const panel = tiles[0].closest("[data-composition]");
      const clock = panel.querySelector("time");
      const label = clock.parentElement.querySelector("span").getBoundingClientRect();
      const bolt = panel.querySelector(".motif-hero-svg path").getBoundingClientRect();
      if (label.right >= bolt.left || bolt.right >= clock.getBoundingClientRect().left)
        throw new Error("Cutout bolt overlaps the panel title or clock");
    }
    const unit = t => parseFloat(t) * (t.endsWith("cqw") ? 19.2 : 1);
    const near = (a,b) => Math.abs(a - Number(b)) < .1;
    const ok = tiles.length === 4 && tiles.every((t, i) =>
      near(unit(t.style.width), ref.width) && near(unit(t.style.height), i ? ref.height : ref.focused_height));
    const gap = ref.arrangement === "column"
      ? unit(tiles[1].style.top) - unit(tiles[0].style.top) - unit(tiles[0].style.height)
      : unit(tiles[1].style.left) - unit(tiles[0].style.left) - unit(tiles[0].style.width);
    if (!ok || !near(gap, ref.spacing)) throw new Error(ref.look + " geometry " +
      JSON.stringify(tiles.map(t => [t.style.width, t.style.height, t.style.left, t.style.top])));
  };
  Element.prototype.animate = function (frames, timing) {
    const animation = native.call(this, frames, timing);
    if (changes && this.closest(".herald-chip,.tile,.herald-btn,.choice")) {
      const target = this.matches(".herald-btn,.choice") ? "action" : this.matches(".herald-chip,.tile")
        ? "chip" : [...this.classList].find(c => c.startsWith("motif-"));
      if (target) changes.push([target, timing.duration, timing.delay || 0]);
    }
    if (trace && this.closest("[data-composition]")) {
      const classes = this.classList;
      const target = classes.contains("tile") || classes.contains("herald-chip") ? "tile" :
        [...classes].find(c => c.startsWith("motif-"));
      trace.push({ target, frames, timing, origin: this.style.transformOrigin });
    }
    return animation;
  };

  window.startMotionTrace = () => { trace = []; };
  window.checkMotionTrace = name => {
    const actual = trace;
    trace = null;
    const expected = [];
    function step(target, ms, transforms, origin = "center center", easing = curve, delay = 0, opacity = null) {
      expected.push({target, ms, transforms, origin, easing, delay, opacity});
    }
    if (settle.includes(name)) {
      step("tile", 145, ["scale(.976)", "none"], undefined, curve, 0, [.88, 1]);
    } else switch (name) {
      case "fanfare":
        step("motif-rays", 230, ["rotate(-17deg) scale(.4)", "rotate(3deg) scale(1.09)", "none"], "left center");
        break;
      case "porcelain": step("tile", 235, ["scale(.964)", "scale(1.01)", "none"]); break;
      case "index": step("tile", 235, ["translateX(5px)", "translateX(-10px)"]); break;
      case "canopy": step("tile", 230, ["rotate(-2deg) scale(.91)", "none"], "left bottom"); break;
      case "whisper": step("tile", 220, ["scaleX(.26)", "none"], "right center"); break;
      case "stereo":
        step("motif-needle", 360, ["rotate(-27.3deg)", "rotate(1.2deg)", "none"], "left bottom", "ease-out");
        break;
      case "koi": step("motif-tail", 370, ["rotate(-13deg)", "rotate(17deg)", "none"], "50% 0%"); break;
      case "aperture": step("motif-blades", 280, ["rotate(-13deg) scale(.92)", "none"]); break;
      case "aperture-return": step("motif-blades", 280, ["rotate(13deg) scale(.92)", "none"]); break;
      case "bonbon": step("tile", 310, ["scale(1.035,.92)", "scale(.98,1.035)", "none"]); break;
      case "extra-life": step("motif-sprite", 240, ["translateX(-91px)", "translate(-42px,-13px)", "none"]); break;
      case "cutout": step("tile", 190, ["translate(-3px,2px) rotate(-3deg)", "none"]); break;
      case "louver":
        step("tile", 220, ["scaleY(2.13636)", "none"], "center top");
        step("tile", 220, ["translateY(75px) scaleY(.468085)", "none"], "center top");
        break;
      case "form-club": step("motif-hero-shape", 230, ["rotate(-8deg) scale(.36)", "none"]); break;
      case "departures-level":
        step("motif-digit", 170, ["scaleY(.18)", "none"], "center", "linear", 39, [.4, 1]);
        break;
      case "departures": case "odeon": case "still": break;
      default: throw new Error("Unspecified focus motion for " + name);
    }
    function matrix(transform) {
      const css = transform.replace(/(-?[\d.]+)cqw/g, (_, amount) => 19.2 * Number(amount) + "px");
      return (css === "none" ? new DOMMatrix() : new DOMMatrix(css)).toFloat64Array();
    }
    function check(ok) {
      if (!ok) throw new Error(name + " motion mismatch " + JSON.stringify({expected, actual}));
    }
    const probe = document.createElement("div");
    check(actual.length === expected.length);
    expected.forEach((want, i) => {
      const got = actual[i];
      probe.style.transformOrigin = want.origin;
      check(got.target === want.target && got.timing.duration === want.ms && got.timing.delay === want.delay &&
        got.timing.easing === want.easing && got.origin === probe.style.transformOrigin);
      check(got.frames.length === want.transforms.length);
      got.frames.forEach((frame, j) => {
        const end = matrix(want.transforms[j]);
        check(matrix(frame.transform).every((v, k) => Math.abs(v - end[k]) < .001));
        if (want.opacity) check(frame.opacity === want.opacity[j]);
      });
    });
  };
})();
