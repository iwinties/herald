"""End-to-end Home Assistant test against the live C# Herald Tizen HTTPS receiver."""

import asyncio
import json
import os
from pathlib import Path
import socket
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import fake_herald


def _free_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def _control(port, command):
    with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
        sock.sendall((command + "\n").encode("utf-8"))
        data = b""
        while not data.endswith(b"\n"):
            chunk = sock.recv(4096)
            if not chunk:
                break
            data += chunk
        return json.loads(data.decode("utf-8"))


async def check_info_and_tv_code(hass, ready, edition):
    """Check /v1/info, the certificate pin and a pairing code started on the TV. Returns the info."""
    from custom_components.herald.client import ApiError, HeraldClient

    host, port, cert_sha256 = ready["host"], int(ready["port"]), ready["cert_sha256"]
    probe = HeraldClient(hass, host, port)
    info = await probe.request("GET", "info")
    assert info["edition"] == edition, info
    assert info["api"] == 2, info
    assert info["id"] == ready["id"], info
    assert info["cert_sha256"] == cert_sha256, info

    wrong_pin = ("0" if cert_sha256[0] != "0" else "1") + cert_sha256[1:]
    bad_client = HeraldClient(hass, host, port, pin=wrong_pin)
    try:
        await bad_client.request("GET", "info")
    except ApiError as exc:
        assert exc.error == "certificate changed", exc.error
    else:
        raise AssertionError("Expected certificate pin mismatch rejection")

    tv_pair = _control(int(ready["control_port"]), "TV_PAIR")
    assert tv_pair.get("ok") is True and len(tv_pair.get("code", "")) == 6, tv_pair
    tv_client = HeraldClient(hass, host, port, pin=cert_sha256)
    tv_finish = await tv_client.request(
        "POST", "pair/finish", {"client": "TV Code Test", "code": tv_pair["code"]}
    )
    assert tv_finish.get("ok") is True and tv_finish.get("token"), tv_finish
    tv_client.token = tv_finish["token"]
    await tv_client.request("DELETE", "clients/self")
    return info


async def check_card_and_hud(box, control_port, *, check_card_shown=False):
    """Press a kept card button, confirm its receipt once, dismiss the card, then set chips and the HUD."""
    before_seq = int((await box.client.request("GET", "status"))["event_seq"])
    card_resp = await box.client.request(
        "POST",
        "cards",
        {
            "id": "e2e_doorbell",
            "title": "Front Door",
            "message": "Visitor at the front door",
            "category": "doorbell",
            "buttons": [
                {"id": "coming", "label": "Coming", "action": "event", "keep": True},
                {"id": "dismiss", "label": "Dismiss", "action": "dismiss"},
            ],
        },
    )
    assert card_resp.get("state") == "showing", card_resp

    press_res = _control(control_port, "PRESS e2e_doorbell 0")
    assert press_res.get("ok") is True and press_res.get("kept") is True, press_res

    ev_batch = await box.client.request("GET", "events", after=before_seq, wait=2)
    events = ev_batch.get("events", [])
    if check_card_shown:
        ev_types = [e.get("type") for e in events]
        assert "card.shown" in ev_types and "card.button" in ev_types, ev_batch
        assert ev_types.index("card.shown") < ev_types.index("card.button"), ev_batch
    btn_events = [e for e in events if e.get("type") == "card.button"]
    assert len(btn_events) == 1, ev_batch
    receipt = btn_events[0].get("receipt")
    assert isinstance(receipt, str) and receipt.startswith("h_") and len(receipt) == 34, btn_events

    confirm_once = await box.client.request("POST", "buttons/confirm", {"receipt": receipt})
    assert confirm_once.get("applied") is True, confirm_once
    confirm_replay = await box.client.request("POST", "buttons/confirm", {"receipt": receipt})
    assert confirm_replay.get("applied") is False, confirm_replay

    # Dismiss card cleanly via BACK control command and verify dismissal.
    back_res = _control(control_port, "BACK")
    assert back_res.get("ok") is True, back_res
    status_after_back = await box.client.request("GET", "status")
    assert status_after_back.get("cards_visible") == 0, status_after_back

    # Verify chips + HUD endpoints.
    await box.client.request(
        "PUT", "chips", {"chips": [{"id": "temp", "text": "72 F", "priority": "normal"}]}
    )
    chips_doc = await box.client.request("GET", "chips")
    assert len(chips_doc.get("chips", [])) == 1, chips_doc
    hud_on = await box.client.request("PUT", "hud", {"open": True})
    assert hud_on.get("open") is True, hud_on
    hud_off = await box.client.request("PUT", "hud", {"open": False})
    assert hud_off.get("open") is False, hud_off


async def check_diagnostics_download(hass, box, entry, edition, cert_sha256):
    """Check the downloaded diagnostics and a collection without the probe."""
    from custom_components.herald import diagnostics

    dl_diag = await diagnostics.async_get_config_entry_diagnostics(hass, entry)
    assert dl_diag.get("receiver_diagnostics_meta") == {"source": "live"}, dl_diag
    rec_diag = dl_diag.get("receiver_diagnostics") or {}
    assert rec_diag.get("schema") == "herald_diag_v1", rec_diag
    assert rec_diag.get("platform", {}).get("edition") == edition, rec_diag
    assert (rec_diag.get("last_probe") or {}).get("ok") is True, rec_diag
    dl_blob = json.dumps(dl_diag)
    assert cert_sha256 not in dl_blob and entry.data["token"] not in dl_blob

    collected_no_probe = await fake_herald.action(
        hass, "collect_diagnostics", device_id=[box.device_id], run_probe=False
    )
    c0 = collected_no_probe[box.device_id]
    assert c0["ok"] is True and "probe_status" not in c0 and "probe" not in c0, c0
    assert c0["diagnostics"]["receiver_diagnostics"]["schema"] == "herald_diag_v1", c0


async def _run_e2e(ready_path):
    ready = json.loads(Path(ready_path).read_text(encoding="utf-8"))
    host = ready["host"]
    port = int(ready["port"])
    control_port = int(ready["control_port"])
    cert_sha256 = ready["cert_sha256"]

    ha_port = _free_port()
    with tempfile.TemporaryDirectory() as tmp:
        async with fake_herald.environment(Path(tmp), port=ha_port) as hass:
            from homeassistant.helpers import issue_registry as ir

            from custom_components.herald import diagnostics
            from custom_components.herald.const import DOMAIN
            from custom_components.herald.coordinator import is_tizen_edition

            # 1-2. Verify /v1/info, wrong cert pin rejection and a TV-started pairing code over real HTTPS.
            await check_info_and_tv_code(hass, ready, "tizen")

            # 3. Full Home Assistant HeraldFlow network-started pairing -> Box coordinator setup.
            flow = await fake_herald.begin(hass, host, port)
            assert flow.get("step_id") == "code", flow
            last_code = _control(control_port, "LAST_PAIR_CODE")
            assert last_code.get("ok") is True and len(last_code.get("code") or "") == 6, last_code
            flow = await fake_herald.step(hass, flow, {"code": last_code["code"]})
            assert flow["type"] == "create_entry", flow
            entry = flow["result"]
            assert entry.state.value == "loaded", entry.state

            box = entry.runtime_data
            assert is_tizen_edition(box.data) is True, box.data
            assert box.data.get("edition") == "tizen", box.data
            assert box.data.get("button_receipts_v1") is True, box.data
            assert box.data.get("tv_state_v1") is False, box.data
            assert box.data.get("tv_control_v1") is False, box.data
            assert "remote_keys_v1" not in box.data, box.data
            await fake_herald.until(lambda: bool(box.snapshots), timeout=10)
            snap_settings = box.snapshots[-1]["settings"]
            assert snap_settings.get("schema") == 2, snap_settings
            assert isinstance(box.display, dict) and box.display.get("chip_visibility") == "always", box.display

            # 4. Verify /v1/webrtc returns an object {} (compatible with HA reconcile).
            webrtc = await box.client.request("GET", "webrtc")
            assert isinstance(webrtc.get("tokens"), dict) and webrtc["tokens"] == {}, webrtc

            # 5-6. Post a card with a kept button, press it via control socket, receive card.button via
            #      /v1/events, verify single-use POST /v1/buttons/confirm, then chips + HUD endpoints.
            await check_card_and_hud(box, control_port)

            # 7. Verify clip upload + /v1/announce + /v1/stop.
            clip_res = await box.client.request("PUT", "clips/e2e_chime", b"RIFF\x00\x00\x00\x00WAVE")
            assert clip_res.get("size") == 12, clip_res
            ann_res = await box.client.request(
                "POST", "announce", {"clip": "e2e_chime", "request_id": "e2e_ann_1"}
            )
            assert ann_res.get("ok") is True and ann_res.get("job"), ann_res
            stop_res = await box.client.request("POST", "stop", {})
            assert stop_res.get("ok") is True, stop_res

            # 8. Diagnostics & zero ADB/overlay repairs.
            await box.async_refresh()
            diag = diagnostics.receiver_status(box.data)
            assert diag.get("edition") == "tizen", diag
            assert diag.get("diagnostics_v1") is True, diag
            assert box.data.get("diagnostics_v1") is True, box.data

            # 8b. Live GET /v1/diagnostics, POST /v1/diagnostics/probe, Download Diagnostics,
            #     and herald.collect_diagnostics against the real C# Tizen host.
            raw_diag = await box.request("GET", "diagnostics")
            assert raw_diag.get("ok") is True and raw_diag.get("schema") == "herald_diag_v1", raw_diag
            assert raw_diag.get("platform", {}).get("edition") == "tizen", raw_diag
            assert raw_diag.get("platform", {}).get("tizen_profile") == "host", raw_diag

            raw_probe = await box.request("POST", "diagnostics/probe", {})
            assert raw_probe.get("ok") is True and raw_probe.get("schema") == "herald_diag_v1", raw_probe
            probe_body = raw_probe.get("probe") or {}
            assert probe_body.get("ok") is True, raw_probe
            assert probe_body.get("checks", {}).get("loopback_hls") == "ok", raw_probe
            assert probe_body.get("checks", {}).get("player_prepare") == "skipped", raw_probe

            await check_diagnostics_download(hass, box, entry, "tizen", cert_sha256)

            collected_probe = await fake_herald.action(
                hass, "collect_diagnostics", device_id=[box.device_id], run_probe=True
            )
            c1 = collected_probe[box.device_id]
            assert c1["ok"] is True and c1["probe_status"] == "ok", c1
            assert c1["probe"]["ok"] is True and c1["probe"]["checks"]["loopback_hls"] == "ok", c1
            assert c1["diagnostics"]["receiver_diagnostics"]["last_probe"]["ok"] is True, c1

            registry = ir.async_get(hass)
            for issue_id in (
                box.overlay_issue_id(),
                box.adb_issue_id(),
                box.shortcut_issue_id(),
                box.usage_stats_issue_id(),
                box.media_listener_issue_id(),
            ):
                assert registry.async_get_issue(DOMAIN, issue_id) is None, issue_id

            print(
                "PASS tizen_receiver_e2e: pinned HTTPS, TV & network pairing, Box setup, "
                "cards/receipts, chips/HUD, announce/stop, diagnostics_v1/probe/collect_diagnostics, zero ADB repairs"
            )


def main():
    ready_path = sys.argv[1] if len(sys.argv) > 1 else os.environ.get("HERALD_TIZEN_READY")
    if not ready_path:
        raise SystemExit("Usage: tizen_receiver_e2e.py <ready.json>")
    asyncio.run(_run_e2e(ready_path))


if __name__ == "__main__":
    main()
