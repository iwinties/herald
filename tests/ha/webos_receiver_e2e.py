"""End-to-end Home Assistant test against the live Node.js Herald webOS HTTPS receiver."""

import asyncio
import base64
import json
import os
from pathlib import Path
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import fake_herald
from tizen_receiver_e2e import (
    _control, _free_port, check_card_and_hud, check_diagnostics_download, check_info_and_tv_code,
)

# Valid 1x1 transparent RGBA PNG (67 bytes).
PNG_1X1 = base64.b64decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGNgYGBgAAAABQABpfZFQAAAAABJRU5ErkJggg=="
)


async def _check_push_playback(box, ready, peer):
    """Exercise real opening events, the HA JPEG pump, HTTPS and the UI socket."""
    from io import BytesIO
    from types import SimpleNamespace
    from unittest.mock import AsyncMock, patch

    from PIL import Image

    from custom_components.herald import push_stream
    from custom_components.herald.client import ApiError

    data = BytesIO()
    Image.new("RGB", (16, 16), "navy").save(data, format="JPEG")
    jpeg = data.getvalue()
    card_id = "e2e_push_sink"
    video = push_stream.bind(box, {"push": {"camera": "camera.synthetic"}})
    token = video["push"]["token"]
    doc = {"id": card_id, "title": "Test", "video": video, "style": {"duration": 25}}
    async def refused(client, body, status, **query):
        try:
            await client.request("POST", f"streams/{token}/frame", body, **query)
        except ApiError as error:
            # The HA client intentionally redacts arbitrary receiver error text.
            assert error.status == status, error.status
        else:
            raise AssertionError(f"Expected HTTP {status} when posting a JPEG")

    await box.client.request("POST", "cards", doc)
    push_stream.sent(box, doc, "accepted")
    try:
        assert (await box.client.request("GET", "streams"))["tokens"][token] is None
        assert token not in (await peer.request("GET", "streams"))["tokens"]
        await refused(peer, jpeg, 404)
        await refused(box.client, jpeg, 409)
        source = AsyncMock(return_value=None)
        snapshot = AsyncMock(return_value=SimpleNamespace(content=jpeg))
        url = f"ws://127.0.0.1:{ready['ipc_port']}/ui/ws"
        with (
            patch("homeassistant.components.camera.async_get_stream_source", source),
            patch("homeassistant.components.camera.async_get_image", snapshot),
        ):
            async with (
                asyncio.timeout(10),
                box.client.session.ws_connect(url, params={"token": ready["ipc_token"]}) as ws,
            ):
                while True:
                    message = await ws.receive_json()
                    cards = message.get("state", {}).get("cards", [])
                    card = next((item for item in cards if item["id"] == card_id), None)
                    if card:
                        break
                await ws.send_json({
                    "type": "push_open",
                    "card_id": card_id,
                    "token": card["video"]["push"]["token"],
                    "req_id": "testpush01", "role": "primary",
                    "epoch": message["state"]["state_epoch"],
                    "render_order": card["render_order"],
                })
                while True:
                    frame = await ws.receive_json()
                    if frame.get("type") == "push_frame":
                        break
                async with box.client.session.get(
                    f"http://127.0.0.1:{ready['ipc_port']}/ui/push/{frame['session_id']}",
                    params={"token": ready["ipc_token"], "seq": frame["seq"]},
                ) as response:
                    assert response.status == 200
                    assert response.content_type == "image/jpeg"
                    assert await response.read() == jpeg
                current = (await box.client.request("GET", "streams"))["tokens"][token]
                assert type(current) is int and current > 0
                await refused(box.client, jpeg, 409, attempt=current + 1)
                await refused(box.client, jpeg, 400, attempt="nope")
                await refused(box.client, b"invalid", 400, attempt=current)
                await refused(box.client, bytes(524289), 413, attempt=current)
        await fake_herald.until(lambda: box.push_streams.get(token, {}).get("task") is None)
    finally:
        await box.client.request("DELETE", f"cards/{card_id}")
    await fake_herald.until(lambda: token not in box.push_streams)
    assert token not in (await box.client.request("GET", "streams"))["tokens"]
    await refused(box.client, jpeg, 404)
    return token


async def _check_webrtc_push_replacement(box, ready):
    """Replace one alert during its JPEG backup, then again during live WebRTC."""
    from io import BytesIO
    from types import SimpleNamespace
    from unittest.mock import AsyncMock, patch

    from PIL import Image

    from custom_components.herald import push_stream, webrtc

    request = box.client.request
    card_id = "e2e_rtc_fb_push"
    sdp = "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\n"
    opened, closed = [], []

    class Camera:
        entity_id = "camera.synthetic"
        webrtc_provider = None
        supported_features = 0

        def async_get_webrtc_client_configuration(self):
            return SimpleNamespace(data_channel=None, to_frontend_dict=lambda: {"configuration": {"iceServers": []}})

        async def async_handle_async_webrtc_offer(self, offer_sdp, session_id, send_message):
            assert "m=video" in offer_sdp
            opened.append(session_id)
            send_message(SimpleNamespace(as_dict=lambda: {"type": "answer", "answer": sdp}))

        def close_webrtc_session(self, session_id):
            closed.append(session_id)

    async def receive(kind, **fields):
        while True:
            msg = await ws.receive_json()
            if msg.get("type") == kind and all(msg.get(k) == v for k, v in fields.items()):
                return msg

    async def show(n, previous=None):
        video = webrtc.bind(box, {"webrtc": {"camera": Camera.entity_id},
                                  "fallback": {"push": {"camera": Camera.entity_id}}})
        video = push_stream.bind(box, video)
        doc = {"id": card_id, "title": f"Porch {n}", "category": "camera", "video": video,
               "style": {"duration": 25}}
        assert (await request("POST", "cards", doc))["state"] == "showing"
        webrtc.sent(box, doc, "accepted")
        push_stream.sent(box, doc, "accepted")
        await webrtc.reconcile(box)
        await push_stream.reconcile(box)
        rtc, push = video["webrtc"]["token"], video["fallback"]["push"]["token"]
        assert (await request("GET", "webrtc"))["tokens"] == {rtc: None}
        assert (await request("GET", "streams"))["tokens"] == {push: None}
        # The UI receives client-scoped keys. Only the HA API uses the bare tokens.
        while True:
            state = (await receive("state"))["state"]
            for card in state["cards"]:
                if card["id"] == card_id and card["title"] == doc["title"]:
                    media = card["video"]
                    if previous:
                        assert card["render_order"] > previous.order
                    return SimpleNamespace(
                        rtc=rtc, push=push, ui_rtc=media["webrtc"]["token"],
                        ui_push=media["fallback"]["push"]["token"], epoch=state["state_epoch"],
                        order=card["render_order"], session=f"e2e_rtc_{n}",
                    )

    async def offer(card):
        await ws.send_json({"type": "webrtc_offer", "card_id": card_id, "token": card.ui_rtc,
                            "sdp": sdp, "muted": True, "session_id": card.session})

    async def connect(card):
        await offer(card)
        answer = await receive("webrtc_cmd", token=card.ui_rtc, session_id=card.session)
        assert answer["cmd"] == "answer" and answer["attempt"] > 0
        assert (await request("GET", "webrtc"))["tokens"] == {card.rtc: answer["attempt"]}
        assert len(opened) == len(closed) + 1
        return answer["attempt"]

    async def open_backup(card, token):
        await ws.send_json({"type": "push_open", "card_id": card_id, "token": token, "role": "fallback",
                            "req_id": card.session, "epoch": card.epoch, "render_order": card.order})

    async def backup(card, color):
        data = BytesIO()
        Image.new("RGB", (16, 16), color).save(data, format="JPEG")
        snapshot.return_value = SimpleNamespace(content=data.getvalue())
        await open_backup(card, card.ui_push)
        opened_push = await receive("push_opened", req_id=card.session)
        sid = opened_push["session_id"]
        frame = await receive("push_frame", session_id=sid)
        async with box.client.session.get(
            f"http://127.0.0.1:{ready['ipc_port']}/ui/push/{sid}",
            params={"token": ready["ipc_token"], "seq": frame["seq"]},
        ) as response:
            assert response.status == 200 and response.content_type == "image/jpeg"
            assert await response.read() == data.getvalue()
        assert (await request("GET", "streams"))["tokens"][card.push] > 0
        return sid

    async def retired(card, after, *, had_backup=False):
        await fake_herald.until(lambda: card.rtc not in box.webrtc and card.push not in box.push_streams
                                and not box.push_stream_tasks and not box.webrtc_tasks and opened == closed)
        events = (await request("GET", "events", after=after, wait=1))["events"]
        for kind, token in (("video.retired", card.rtc), ("stream.retired", card.push)):
            assert sum(e["type"] == kind and token in e.get("tokens", []) for e in events) == 1
        if had_backup:
            assert sum(e["type"] == "stream.closed" and e.get("token") == card.push for e in events) == 1

    async def sequence():
        return int((await request("GET", "status"))["event_seq"])

    snapshot = AsyncMock()
    url = f"ws://127.0.0.1:{ready['ipc_port']}/ui/ws"
    with (
        patch("custom_components.herald.webrtc.get_camera_from_entity_id", return_value=Camera()),
        patch("homeassistant.components.camera.async_get_stream_source", AsyncMock(return_value=None)),
        patch("homeassistant.components.camera.async_get_image", snapshot),
    ):
        async with asyncio.timeout(20), box.client.session.ws_connect(url, params={"token": ready["ipc_token"]}) as ws:
            first = await show(1)
            attempt = await connect(first)
            await ws.send_json({"type": "webrtc_state", "card_id": card_id, "token": first.ui_rtc,
                                "session_id": first.session, "attempt": attempt, "state": "failed"})
            await fake_herald.until(lambda: closed == opened and box.webrtc[first.rtc]["session"] is None)
            old_session = await backup(first, "navy")

            before = await sequence()
            second = await show(2, first)
            await retired(first, before, had_backup=True)
            await connect(second)
            before = await sequence()
            third = await show(3, second)
            await retired(second, before)

            # Late callbacks cannot reopen a retired camera, even with the current card ID.
            await offer(second)
            await open_backup(third, second.ui_push)
            assert (await receive("push_error", req_id=third.session))["error"] == "stale"
            assert await backup(third, "teal") != old_session
            before = await sequence()
            await request("DELETE", f"cards/{card_id}")
            await retired(third, before, had_backup=True)
            assert len(opened) == 2 and opened == closed
            assert not (await request("GET", "webrtc"))["tokens"]
            assert not (await request("GET", "streams"))["tokens"]


async def _run_e2e(ready_path):
    ready = json.loads(Path(ready_path).read_text(encoding="utf-8"))
    host = ready["host"]
    port = int(ready["port"])
    control_port = int(ready["control_port"])
    cert_sha256 = ready["cert_sha256"]

    ha_port = _free_port()
    with tempfile.TemporaryDirectory() as tmp:
        async with fake_herald.environment(Path(tmp), port=ha_port) as hass:
            from homeassistant.helpers import entity_registry as er
            from homeassistant.helpers import issue_registry as ir

            from custom_components.herald import diagnostics
            from custom_components.herald.client import ApiError, HeraldClient
            from custom_components.herald.const import DOMAIN
            from custom_components.herald.coordinator import (
                NON_ANDROID_EDITIONS,
                is_non_android_edition,
                is_tizen_edition,
            )

            # 1-2. Verify /v1/info (including Phase 2 companion_v1), wrong cert pin rejection and a
            #      TV-started pairing code over real HTTPS.
            info = await check_info_and_tv_code(hass, ready, "webos")
            assert info["companion_v1"] is True, info

            # 3a. A code started in the TV's Settings pairs through Home Assistant's own step.
            tv_pair = _control(control_port, "TV_PAIR")
            flow = await fake_herald.begin(hass, host, port)
            assert flow.get("step_id") == "code_shown" and flow["errors"] == {}, flow
            flow = await fake_herald.step(hass, flow, {"code": tv_pair["code"]})
            assert flow["type"] == "create_entry", flow
            await hass.config_entries.async_remove(flow["result"].entry_id)

            # 3b. Full Home Assistant HeraldFlow network-started pairing -> Box setup & reload.
            flow = await fake_herald.begin(hass, host, port)
            assert flow.get("step_id") == "code", flow
            last_code = _control(control_port, "LAST_PAIR_CODE")
            assert last_code.get("ok") is True and len(last_code.get("code") or "") == 6, last_code
            flow = await fake_herald.step(hass, flow, {"code": last_code["code"]})
            assert flow["type"] == "create_entry", flow
            entry = flow["result"]
            assert entry.state.value == "loaded", entry.state

            box = entry.runtime_data
            assert box.data.get("edition") in NON_ANDROID_EDITIONS, box.data
            assert is_non_android_edition(box.data) is True, box.data
            assert is_tizen_edition(box.data) is False, box.data
            assert box.data.get("edition") == "webos", box.data
            assert box.data.get("button_receipts_v1") is True, box.data
            assert box.data.get("companion_v1") is True, box.data
            assert box.data.get("animated_gif_v1") is True, box.data
            assert box.data.get("media_headers_v1") is True, box.data
            assert box.data.get("video_schemes") == ["http", "https", "rtsp", "rtsps"], box.data
            assert box.data.get("stream_push_v1") is True, box.data
            transports = box.data.get("video_transports") or []
            assert "webrtc" in transports and "whep" in transports and "push" in transports, box.data
            assert box.data.get("tv_state_v1") is True, box.data
            assert box.data.get("tv_control_v1") is True, box.data
            assert box.data.get("remote_keys_v1") is False, box.data
            await fake_herald.until(lambda: bool(box.snapshots), timeout=10)
            snap_settings = box.snapshots[-1]["settings"]
            assert snap_settings.get("schema") == 2, snap_settings
            assert isinstance(box.display, dict) and box.display.get("chip_visibility") == "always", box.display

            # Reload config entry cleanly.
            assert await hass.config_entries.async_reload(entry.entry_id) is True
            box = entry.runtime_data
            assert is_non_android_edition(box.data) is True, box.data
            assert is_tizen_edition(box.data) is False, box.data
            assert box.data.get("edition") == "webos", box.data
            assert box.data.get("tv_state_v1") is True, box.data
            assert box.data.get("tv_control_v1") is True, box.data

            # 4. Verify /v1/webrtc token table + claim/retire lifecycle.
            webrtc = await box.client.request("GET", "webrtc")
            assert isinstance(webrtc.get("tokens"), dict) and webrtc["tokens"] == {}, webrtc

            rtc_before_seq = int((await box.client.request("GET", "status"))["event_seq"])
            rtc_tok = "WebOsE2eWebRtcToken00001"
            rtc_card = await box.client.request(
                "POST",
                "cards",
                {
                    "id": "e2e_webrtc_cam",
                    "title": "Porch Cam",
                    "category": "camera",
                    "video": {
                        "webrtc": {"token": rtc_tok},
                        "fallback": {
                            "mjpeg": "http://127.0.0.1:8123/api/camera_proxy_stream/camera.porch?authSig=test"
                        },
                    },
                },
            )
            assert rtc_card.get("state") == "showing", rtc_card
            webrtc_active = await box.client.request("GET", "webrtc")
            assert webrtc_active.get("tokens") == {rtc_tok: None}, webrtc_active
            try:
                await box.client.request("GET", f"webrtc/{rtc_tok}")
            except ApiError as exc:
                assert exc.status == 404, (exc.status, exc)
            else:
                raise AssertionError("Expected 404 before UI registers WebRTC session")
            await box.client.request("DELETE", "cards/e2e_webrtc_cam")
            webrtc_after = await box.client.request("GET", "webrtc")
            assert webrtc_after.get("tokens") == {}, webrtc_after
            rtc_evs = (await box.client.request("GET", "events", after=rtc_before_seq, wait=1)).get("events", [])
            assert any(
                e.get("type") == "video.retired" and rtc_tok in (e.get("tokens") or [])
                for e in rtc_evs
            ), rtc_evs

            streams_empty = await box.client.request("GET", "streams")
            assert isinstance(streams_empty.get("tokens"), dict) and streams_empty["tokens"] == {}, streams_empty
            assert streams_empty.get("stream") == box.data.get("stream"), streams_empty

            # Pair a second admin client to verify strict cross-client isolation over HTTPS.
            peer_pair = _control(control_port, "TV_PAIR")
            assert peer_pair.get("ok") is True and len(peer_pair.get("code", "")) == 6, peer_pair
            peer_client = HeraldClient(hass, host, port, pin=cert_sha256)
            peer_fin = await peer_client.request(
                "POST", "pair/finish", {"client": "Peer Admin", "code": peer_pair["code"]}
            )
            assert peer_fin.get("ok") is True and peer_fin.get("token"), peer_fin
            peer_client.token = peer_fin["token"]

            push_before_seq = int((await box.client.request("GET", "status"))["event_seq"])
            push_tok = await _check_push_playback(box, ready, peer_client)
            owner_push_evs = (await box.client.request("GET", "events", after=push_before_seq, wait=1)).get("events", [])
            peer_push_evs = (await peer_client.request("GET", "events", after=push_before_seq, wait=0)).get("events", [])
            assert any(e.get("type") == "stream.opened" and e.get("token") == push_tok for e in owner_push_evs), owner_push_evs
            assert any(e.get("type") == "stream.closed" and e.get("token") == push_tok for e in owner_push_evs), owner_push_evs
            assert any(e.get("type") == "stream.retired" and push_tok in (e.get("tokens") or []) for e in owner_push_evs), owner_push_evs
            assert not any(e.get("type") in ("stream.opened", "stream.closed", "stream.retired") for e in peer_push_evs), peer_push_evs

            # Verify video.webrtc + video.fallback.push same-ID replacement, retirement and closure
            # with real HA webrtc/push_stream handlers against the live Node receiver (no real camera).
            await _check_webrtc_push_replacement(box, ready)

            await peer_client.request("DELETE", "clients/self")

            # 4b. Verify /v1/companion summary & strict sender/household/admin role isolation.
            admin_comp = await box.client.request("GET", "companion")
            assert admin_comp.get("ok") is True and admin_comp.get("role") == "admin", admin_comp
            assert admin_comp.get("manager_v1") is True and admin_comp.get("camera_discovery_v1") is True, admin_comp
            assert admin_comp.get("ancs_v1") is False, admin_comp

            sender_pair = _control(control_port, "TV_PAIR_ROLE sender")
            assert sender_pair.get("ok") is True and sender_pair.get("role") == "sender", sender_pair
            sender_client = HeraldClient(hass, host, port, pin=cert_sha256)
            sender_fin = await sender_client.request(
                "POST",
                "pair/finish",
                {"client": "Guest Phone", "code": sender_pair["code"], "role": "sender"},
            )
            assert sender_fin.get("ok") is True and sender_fin.get("role") == "sender", sender_fin
            sender_client.token = sender_fin["token"]
            sender_comp = await sender_client.request("GET", "companion")
            assert sender_comp.get("role") == "sender" and sender_comp.get("manager_v1") is False, sender_comp
            assert sender_comp.get("studio_v1") is False and sender_comp.get("cameras") == [], sender_comp
            for forbidden_path in ("settings", "companion/clients", "tv/apps", "streams"):
                try:
                    await sender_client.request("GET", forbidden_path)
                except ApiError as exc:
                    assert exc.status == 403, (forbidden_path, exc)
                else:
                    raise AssertionError(f"sender role must be denied on {forbidden_path}")
            try:
                await sender_client.request("POST", f"streams/{push_tok}/frame", bytes.fromhex("ffd8ffd9"))
            except ApiError as exc:
                assert exc.status == 403, exc
            else:
                raise AssertionError("sender role must be denied on /v1/streams/<token>/frame")
            await sender_client.request("DELETE", "clients/self")

            house_pair = _control(control_port, "TV_PAIR_ROLE household")
            assert house_pair.get("ok") is True and house_pair.get("role") == "household", house_pair
            house_client = HeraldClient(hass, host, port, pin=cert_sha256)
            house_fin = await house_client.request(
                "POST",
                "pair/finish",
                {"client": "Family Phone", "code": house_pair["code"], "role": "household"},
            )
            assert house_fin.get("ok") is True and house_fin.get("role") == "household", house_fin
            house_client.token = house_fin["token"]
            house_comp = await house_client.request("GET", "companion")
            assert house_comp.get("role") == "household" and house_comp.get("studio_v1") is True, house_comp
            assert house_comp.get("manager_v1") is False, house_comp
            for forbidden_house in ("settings", "streams"):
                try:
                    await house_client.request("GET", forbidden_house)
                except ApiError as exc:
                    assert exc.status == 403, (forbidden_house, exc)
                else:
                    raise AssertionError(f"household role must be denied on /v1/{forbidden_house}")
            await house_client.request("DELETE", "clients/self")

            # 4c. Verify /v1/tv/{apps,launch,media}, 501 /v1/remote_keys, and real HA
            #     HeraldMediaPlayer + CurrentAppSensor state population.
            await fake_herald.until(lambda: bool(box.tv_apps), timeout=10)
            apps_doc = await box.client.request("GET", "tv/apps")
            app_ids = [row["package"] for row in apps_doc.get("apps", [])]
            assert "youtube.leanback.v4" in app_ids and "netflix" in app_ids and "com.webos.app.hdmi1" in app_ids, apps_doc

            ent_reg = er.async_get(hass)
            mp_entity_id = ent_reg.async_get_entity_id("media_player", DOMAIN, f"{entry.unique_id}_tv")
            app_entity_id = ent_reg.async_get_entity_id("sensor", DOMAIN, f"{entry.unique_id}_current_app")
            assert mp_entity_id is not None, "Expected HeraldMediaPlayer entity registered"
            assert app_entity_id is not None, "Expected CurrentAppSensor entity registered"

            await fake_herald.until(
                lambda: (hass.states.get(app_entity_id) is not None and hass.states.get(app_entity_id).state == "YouTube"),
                timeout=10,
            )
            mp_state = hass.states.get(mp_entity_id)
            assert mp_state is not None and mp_state.state == "on", mp_state
            assert mp_state.attributes.get("app_id") == "youtube.leanback.v4", mp_state.attributes
            assert mp_state.attributes.get("app_name") == "YouTube", mp_state.attributes
            assert "Netflix" in (mp_state.attributes.get("source_list") or []), mp_state.attributes
            app_state = hass.states.get(app_entity_id)
            assert app_state.attributes.get("package") == "youtube.leanback.v4", app_state.attributes
            assert app_state.attributes.get("usage_stats_allowed") is True, app_state.attributes

            # Free tier enforces 402 on TV launch; enabling Pro unlocks /v1/tv/launch and /v1/tv/media.
            try:
                await box.client.request("POST", "tv/launch", {"package": "netflix"})
            except ApiError as exc:
                assert exc.status == 402, exc
            else:
                raise AssertionError("Expected 402 Pro required for /v1/tv/launch on free tier")

            pro_res = _control(control_port, "PRO on")
            assert pro_res.get("ok") is True and pro_res.get("pro") is True, pro_res
            await box.async_refresh()

            launch_res = await box.client.request("POST", "tv/launch", {"package": "netflix"})
            assert launch_res.get("ok") is True and launch_res.get("package") == "netflix", launch_res
            vol_res = await box.client.request("POST", "tv/media", {"command": "volume_up"})
            assert vol_res.get("ok") is True and vol_res.get("command") == "volume_up", vol_res
            assert vol_res.get("volume_fixed") is False, vol_res
            mute_res = await box.client.request("POST", "tv/media", {"command": "mute"})
            assert mute_res.get("ok") is True and mute_res.get("command") == "mute", mute_res

            try:
                await box.client.request("GET", "remote_keys")
            except ApiError as exc:
                assert exc.status == 501, exc
            else:
                raise AssertionError("Expected 501 on /v1/remote_keys")

            # Live tv.app change + HA media_player.select_source + power state round-trip.
            hdmi_res = _control(control_port, "TV_APP com.webos.app.hdmi1 HDMI 1")
            assert hdmi_res.get("ok") is True, hdmi_res
            await fake_herald.until(
                lambda: (hass.states.get(app_entity_id) is not None and hass.states.get(app_entity_id).state == "HDMI 1"),
                timeout=10,
            )
            assert hass.states.get(mp_entity_id).attributes.get("app_id") == "com.webos.app.hdmi1"

            await hass.services.async_call(
                "media_player",
                "select_source",
                {"entity_id": mp_entity_id, "source": "Netflix"},
                blocking=True,
            )
            await fake_herald.until(
                lambda: (hass.states.get(app_entity_id) is not None and hass.states.get(app_entity_id).state == "Netflix"),
                timeout=10,
            )
            assert hass.states.get(mp_entity_id).attributes.get("source") == "Netflix"

            pow_off = _control(control_port, "TV_POWER Screen Off")
            assert pow_off.get("ok") is True and pow_off.get("screen_on") is False, pow_off
            await box.async_refresh()
            assert hass.states.get(mp_entity_id).state == "off"
            pow_on = _control(control_port, "TV_POWER Active")
            assert pow_on.get("ok") is True and pow_on.get("screen_on") is True, pow_on
            await box.async_refresh()
            assert hass.states.get(mp_entity_id).state == "on"

            # 5-6. Post a card with a kept button, press it via control socket, receive card.shown
            #      then card.button via /v1/events, verify single-use POST /v1/buttons/confirm, then
            #      chips + HUD endpoints.
            await check_card_and_hud(box, control_port, check_card_shown=True)

            # 7. Verify image upload + metadata GET, and clip upload + /v1/announce + /v1/stop.
            img_put = await box.client.request("PUT", "images/e2e_img", PNG_1X1)
            assert img_put.get("size") == len(PNG_1X1), img_put
            img_get = await box.client.request("GET", "images/e2e_img")
            assert img_get.get("size") == len(PNG_1X1), img_get

            clip_res = await box.client.request("PUT", "clips/e2e_chime", b"RIFF\x00\x00\x00\x00WAVE")
            assert clip_res.get("size") == 12, clip_res
            ann_res = await box.client.request(
                "POST", "announce", {"clip": "e2e_chime", "request_id": "e2e_ann_1"}
            )
            assert ann_res.get("ok") is True and ann_res.get("job"), ann_res
            stop_res = await box.client.request("POST", "stop", {})
            assert stop_res.get("ok") is True, stop_res

            # 8. Diagnostics & zero Android/ADB/overlay repairs.
            await box.async_refresh()
            diag = diagnostics.receiver_status(box.data)
            assert diag.get("edition") == "webos", diag
            assert diag.get("diagnostics_v1") is True, diag
            assert box.data.get("diagnostics_v1") is True, box.data

            # 8b. Live GET /v1/diagnostics, POST /v1/diagnostics/probe, Download Diagnostics,
            #     and herald.collect_diagnostics against the real Node.js webOS host.
            raw_diag = await box.request("GET", "diagnostics")
            assert raw_diag.get("ok") is True and raw_diag.get("schema") == "herald_diag_v1", raw_diag
            assert raw_diag.get("platform", {}).get("edition") == "webos", raw_diag

            raw_probe = await box.request("POST", "diagnostics/probe", {})
            assert raw_probe.get("ok") is True and raw_probe.get("schema") == "herald_diag_v1", raw_probe
            probe_body = raw_probe.get("probe") or {}
            assert probe_body.get("ok") is True, raw_probe
            assert probe_body.get("checks", {}).get("ui_connected") is False, raw_probe
            assert probe_body.get("checks", {}).get("webrtc_offer") == "skipped", raw_probe

            await check_diagnostics_download(hass, box, entry, "webos", cert_sha256)

            collected_probe = await fake_herald.action(
                hass, "collect_diagnostics", device_id=[box.device_id], run_probe=True
            )
            c1 = collected_probe[box.device_id]
            assert c1["ok"] is True and c1["probe_status"] == "skipped", c1
            assert c1["probe"]["ok"] is True and c1["probe"]["checks"]["ui_connected"] is False, c1
            assert c1["probe"]["checks"]["webrtc_offer"] == "skipped", c1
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
                "PASS webos_receiver_e2e: pinned HTTPS, TV & network pairing, Box setup & reload, "
                "Phase 2 companion/roles, WebRTC claim/retire, TV apps/launch/media + HA media_player/current_app, "
                "cards/receipts, chips/HUD, images/clips/announce/stop, diagnostics_v1/probe/collect_diagnostics, zero ADB repairs"
            )


def main():
    ready_path = sys.argv[1] if len(sys.argv) > 1 else os.environ.get("HERALD_WEBOS_READY")
    if not ready_path:
        raise SystemExit("Usage: webos_receiver_e2e.py <ready.json>")
    asyncio.run(_run_e2e(ready_path))


if __name__ == "__main__":
    main()
