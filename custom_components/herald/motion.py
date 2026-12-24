"""Motion blueprint actions. Existing monitors are switched without assuming ownership."""

import asyncio
from hashlib import sha256

import voluptuous as vol
from homeassistant.core import SupportsResponse
from homeassistant.exceptions import ServiceValidationError
from homeassistant.helpers import config_validation as cv

from . import push_stream, services, tv_power, webrtc
from .client import ApiError
from .const import DOMAIN

SCHEMA = vol.Schema({
    vol.Optional("device_id", default=[]): vol.All(cv.ensure_list, [cv.string]),
    vol.Optional("id", default=""): vol.Any("", services.KEY),
    vol.Required("phase"): vol.In(("motion", "quiet", "restore", "renew")),
    vol.Optional("quiet_seconds", default=60): vol.All(services.integer, vol.Range(min=10, max=3600)),
    vol.Required("behavior"): vol.In(("existing", "persistent", "motion_only")),
    vol.Required("automation"): cv.entity_id,
    vol.Required("index"): vol.All(services.integer, vol.Range(min=0, max=15)),
    vol.Required("sensors"): vol.All([cv.entity_id], vol.Length(min=1, max=16)),
    vol.Optional("cameras", default=[]): vol.All([cv.entity_id], vol.Length(max=16)),
})


async def _existing(hass, box, data):
    monitor = data["id"] or "monitor"
    args = {"id": monitor, "index": data["index"]}
    try:
        return await services.simple(hass, box, "select_monitor_feed", args, "not_requested")
    except services.Failure as error:
        # Pre-0.7.8 installations could leave the old "follow" ID implicit.
        if data["id"] or error.reply["status"] != 404 or error.reply["error"] != "unknown monitor":
            raise
        return await services.simple(
            hass, box, "select_monitor_feed", {**args, "id": "follow"}, "not_requested"
        )


async def _managed(hass, box, data, user_id):
    if (box.data or {}).get("pro") is False:
        raise services.Failure("prepare", "Herald Pro required for switching monitor feeds")
    await services.require_flag(box, "monitor_motion_v1", "update the TV app for managed motion")
    cameras = data["cameras"]
    # The TV treats the owner as a collision guard, never as authorization.
    owner = sha256("|".join([data["automation"], *cameras]).encode()).hexdigest()[:32]
    monitor_id = data["id"] or "monitor"
    path = f"monitors/{monitor_id}/motion"
    quiet = data["phase"] == "quiet"
    if quiet and data["behavior"] == "motion_only":
        return await services.request(box, "request", "POST", path, {"owner": owner, "close": True})

    args = {"owner": owner}
    if data["behavior"] == "motion_only":
        # Allow a full minute between refreshes and 30 s of scheduling/network jitter.
        args["hold_seconds"] = data["quiet_seconds"] + 90
        if data["phase"] == "renew":
            return await services.request(box, "request", "POST", path, args)
    args["index"] = data["index"]
    try:
        return await services.request(box, "request", "POST", path, args)
    except services.Failure as error:
        # Only a confirmed missing monitor can start cameras. Never reopen on quiet.
        if error.reply["status"] != 404 or error.reply["error"] != "unknown monitor":
            raise
        if quiet:
            return {"ok": True, "state": "absent"}

    try:
        streams = await services.prepare_monitor(
            hass, cameras, user_id, webrtc.schemes_of([box]), webrtc.transports_of([box]),
            box=box, monitor_id=monitor_id,
        )
        body = webrtc.bind_monitor(box, {**args, "streams": streams})
        try:
            body = push_stream.bind_monitor(box, body, owner=monitor_id)
        except Exception:
            webrtc.sent(box, body, "refused")
            raise
    except ServiceValidationError as exc:
        raise services.Failure("prepare", str(exc)) from None
    except (webrtc.Full, push_stream.Full):
        raise services.Failure("prepare", "too many cameras") from None
    except (webrtc.Closed, push_stream.Closed):
        raise services.Failure("prepare", "TV unloaded") from None
    return await services.send_bound(box, path, body)


async def _run(hass, device_id, data, user_id):
    box = hass.data[DOMAIN]["boxes"].get(device_id)
    if box is None:
        return services.Failure("prepare", "TV unloaded").reply
    if box.auth_failed:
        reply = services.Failure("prepare", "unauthorized", 401).reply
    else:
        try:
            # A failed action may precede the next periodic poll. Probe only the read, never replay motion.
            if not box.last_update_success or box.health.interrupted:
                await box.probe_connection()
        except ApiError as exc:
            reply = services.Failure("prepare", exc.error, exc.status).reply
        else:
            if hass.data[DOMAIN]["boxes"].get(device_id) is not box:
                return services.Failure("prepare", "TV unloaded").reply
            if data["behavior"] == "existing":
                reply = await services.guarded(_existing(hass, box, data))
            else:
                reply = await services.guarded(_managed(hass, box, data, user_id))
    # Keep a bounded summary, never the response body or supplied IDs.
    box.last_motion = {
        "phase": data["phase"], "behavior": data["behavior"],
        "ok": reply["ok"], "status": reply["status"],
        "error": reply["error"] or "none",
    }
    if not reply["ok"] and box.last_update_success and isinstance((box.data or {}).get("active_monitors"), list):
        reply["last_polled_monitor_ids"] = [
            row["id"] for row in box.data["active_monitors"]
            if isinstance(row, dict) and isinstance(row.get("id"), str) and len(row["id"]) <= 64
        ]
    return reply


def register(hass):
    async def handle(call):
        data = call.data
        ids = list(dict.fromkeys(data["device_id"]))
        sensors, cameras = data["sensors"], data["cameras"]
        if not data["automation"].startswith("automation.") or any(
            not s.startswith("binary_sensor.") for s in sensors
        ) or len(sensors) != len(set(sensors)):
            raise ServiceValidationError("Choose an automation and distinct motion sensors")
        if data["phase"] == "renew" and data["behavior"] != "motion_only":
            raise ServiceValidationError("Only motion-only monitors can renew their timer")
        if data["behavior"] == "existing":
            if data["phase"] == "restore":
                raise ServiceValidationError("Only managed monitors can be restored")
            if not ids:
                ids = list(hass.data[DOMAIN]["boxes"])
        else:
            if not ids or (data["phase"] == "restore" and len(ids) != 1):
                raise ServiceValidationError("Choose the Herald TVs for the managed monitor")
            if len(cameras) != len(sensors) or len(cameras) != len(set(cameras)) or data["index"] >= len(cameras):
                raise ServiceValidationError("Choose one distinct camera per sensor and a valid home camera")
            for camera in cameras:
                await services.check_camera(hass, camera, call.context.user_id)
        tv_power.touched(hass.data[DOMAIN]["boxes"].get(i) for i in ids)
        results = await asyncio.gather(*(_run(hass, i, data, call.context.user_id) for i in ids))
        return dict(zip(ids, results, strict=True))

    # Expected per-TV misses belong in the automation trace, not repeated script exceptions.
    hass.services.async_register(
        DOMAIN, "follow_motion", handle, schema=SCHEMA, supports_response=SupportsResponse.ONLY
    )
