"""Short-lived access to an already timestamped camera snapshot."""
import time
from datetime import timedelta

from aiohttp import web
from homeassistant.auth.permissions.const import POLICY_READ
from homeassistant.components import camera
from homeassistant.components.http import HomeAssistantView
from homeassistant.components.http.auth import async_sign_path
from homeassistant.components.http.const import KEY_HASS_USER
from homeassistant.core import valid_entity_id
from homeassistant.exceptions import HomeAssistantError, ServiceValidationError
from homeassistant.helpers.http import KEY_HASS
from homeassistant.helpers.network import NoURLAvailableError, get_url

from .const import MAX_IMAGE


def snapshot_eligibility(hass, entity_id):
    state = hass.states.get(entity_id)
    if state is None or state.state in ("unknown", "unavailable"):
        return None, "camera_unavailable"
    stamp = state.attributes.get("timestamp")
    now = int(time.time())
    if type(stamp) is not int:
        return None, "missing_timestamp"
    if stamp < now - 120:
        return None, "stale_timestamp"
    if stamp > now + 2:
        return None, "future_timestamp"
    return stamp, "offered"


def snapshot_timestamp(hass, entity_id):
    return snapshot_eligibility(hass, entity_id)[0]


async def prepare_preview(hass, card, user_id):
    """Build the TV request without waiting for snapshot bytes."""
    video = card.get("video")
    if not isinstance(video, dict):
        return card, "not_requested"
    if "preview_camera" not in video:
        offered = "preview" in video or "image" in card
        return card, "offered" if offered else "not_requested"
    video = dict(video)
    entity = video.pop("preview_camera")
    if not isinstance(entity, str) or not valid_entity_id(entity) or not entity.startswith("camera."):
        raise ServiceValidationError("Select a snapshot camera for the video preview")
    if "preview" in video or "image" in card:
        raise ServiceValidationError("Select one still image for the video card")
    card = {**card, "video": video}
    if user_id:
        user = await hass.auth.async_get_user(user_id)
        if user is None or not user.permissions.check_entity(entity, POLICY_READ):
            return card, "permission_denied"
    stamp, reason = snapshot_eligibility(hass, entity)
    if stamp is None:
        return card, reason
    try:
        base = get_url(hass, allow_external=False, allow_cloud=False)
    except NoURLAvailableError:
        return card, "no_internal_url"
    path = f"/api/herald/preview/{entity}/{stamp}"
    signed = async_sign_path(hass, path, timedelta(seconds=30), use_content_user=True)
    video["preview"] = {"url": base + signed, "timestamp": stamp}
    return card, "offered"


class PreviewView(HomeAssistantView):
    url = "/api/herald/preview/{entity_id}/{stamp}"
    name = "api:herald:preview"

    async def get(self, request, entity_id, stamp):
        hass = request.app[KEY_HASS]
        if not valid_entity_id(entity_id) or not entity_id.startswith("camera."):
            raise web.HTTPNotFound()
        if not request[KEY_HASS_USER].permissions.check_entity(entity_id, POLICY_READ):
            raise web.HTTPForbidden()
        timestamp = snapshot_timestamp(hass, entity_id)
        if timestamp is None or str(timestamp) != stamp:
            raise web.HTTPNotFound()
        try:
            image = await camera.async_get_image(hass, entity_id, timeout=4)
        except (HomeAssistantError, TimeoutError):
            raise web.HTTPNotFound() from None
        if snapshot_timestamp(hass, entity_id) != timestamp or not 0 < len(image.content) <= MAX_IMAGE:
            raise web.HTTPNotFound()
        return web.Response(body=image.content, content_type="application/octet-stream",
                            headers={"Cache-Control": "no-store"})
