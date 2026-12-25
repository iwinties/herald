#!/usr/bin/env python3
"""Reference for the web card rules every receiver shares. Usage: python3 tests/fixtures/check_web_card.py"""
import ipaddress
import json
import math
from pathlib import Path
from urllib.parse import urlsplit

DOC = json.loads((Path(__file__).parent / "web_card_r1.json").read_text())
PRIVATE = [ipaddress.ip_network(n) for n in (
    "0.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "127.0.0.0/8", "169.254.0.0/16", "100.64.0.0/10",
    "::/128", "::1/128", "::ffff:0:0/96", "fc00::/7", "fe80::/10")]


def half_up(x):
    return math.floor(x + 0.5)


def origin(url):
    u = urlsplit(url)
    if u.scheme not in ("http", "https") or not u.hostname:
        return None
    return u.scheme, u.hostname.lower(), u.port or (443 if u.scheme == "https" else 80)


def private(host):
    host = host.rstrip(".")
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        return "." not in host or host.endswith((".local", ".lan", ".home", ".internal", ".home.arpa"))
    return any(ip in net for net in PRIVATE if net.version == ip.version)


def navigate(site, target, first):
    if target == "about:blank":
        return "stay"
    a, b = origin(site), origin(target)
    if b is None:
        return "block"
    if a == b:
        return "stay"
    if a[0] == "https" and b[0] == "http" or private(b[1]) and not private(a[1]):
        return "block"
    upgrade = a[1] == b[1] and a[0] == "http" and b[0] == "https"
    return "move" if first or upgrade else "block"


def scale(width, zoom):
    return width / 960 * zoom / 100


def start(raw, sh):
    return max(120, min(int(sh * 0.78), half_up((raw or 320) * sh / 1080)))


def measured(css, one, sh, now):
    if css <= 10:
        return now
    target = max(max(120, half_up(120 * sh / 1080)), min(half_up(sh * 0.72), math.ceil(css * one)))
    return target if abs(target - now) >= 6 else now


def live(cards, limit):
    return [name for name, _ in sorted(cards, key=lambda c: -c[1])[:limit]]


def page_limit(total_mb):
    return 3 if total_mb >= 1600 else 1


def limit_after_stop(live_pages, limit):
    return 1 if live_pages > 1 else limit


def reload(old, new):
    return any(old[k] != new[k] for k in ("url", "zoom", "interactive")) or (old["height"] == 0) != (new["height"] == 0)


def header_hidden(message_only, label, title, message, sender, metrics):
    return (message_only or label != "category") and not (title.strip() or message.strip() or sender.strip() or metrics)


def floats(bare, shown, see_through, expanded, asked):
    return bare and shown and see_through and not expanded and not asked


def message(result, status):
    if result == "status":
        return "{host} needs a sign-in" if status in (401, 403) else f"This page didn’t load ({status})"
    return {r: text for r, s, text in DOC["messages"]["cases"] if s is None}[result]


def main():
    n = 0
    for site, target, first, want in DOC["navigation"]["cases"]:
        assert navigate(site, target, first) == want, (site, target, first, want)
        n += 1
    for w, zoom, want in DOC["scale"]["cases"]:
        assert abs(scale(w, zoom) - want) < 0.001, (w, zoom, want)
        n += 1
    for raw, sh, want in DOC["height"]["start"]:
        assert start(raw, sh) == want, (raw, sh, want, start(raw, sh))
        n += 1
    for css, one, sh, now, want in DOC["height"]["measured"]:
        assert measured(css, one, sh, now) == want, (css, one, sh, now, want, measured(css, one, sh, now))
        n += 1
    for cards, limit, want in DOC["live"]["cases"]:
        assert live(cards, limit) == want, (cards, limit, want)
        n += 1
    for total_mb, want in DOC["limit"]["cases"]:
        assert page_limit(total_mb) == want, (total_mb, want)
        n += 1
    for pages, limit, want in DOC["stopped"]["cases"]:
        assert limit_after_stop(pages, limit) == want, (pages, limit, want)
        n += 1
    for old, new, want in DOC["reload"]["cases"]:
        assert reload(old, new) is want, (old, new, want)
        n += 1
    for *fields, want in DOC["header"]["cases"]:
        assert header_hidden(*fields) is want, (fields, want)
        n += 1
    assert set(DOC["floating"]["asks"]) == {"background", "border_color", *DOC["floating"]["style"]}
    for *fields, want in DOC["floating"]["cases"]:
        assert floats(*fields) is want, (fields, want)
        n += 1
    for result, status, want in DOC["messages"]["cases"]:
        assert message(result, status) == want, (result, status, want)
        n += 1
    print(f"PASS web card rules ({n} cases)")


if __name__ == "__main__":
    main()
