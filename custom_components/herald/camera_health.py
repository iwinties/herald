"""Per-camera play failures from TV card.media events (PLAN-20261210-ha-repairs T03)."""

import logging

from homeassistant.helpers import issue_registry as ir

from . import const, webos_playback
from .const import DOMAIN

_LOGGER = logging.getLogger(__name__)

CARDS_MAX = 64
LEARN_MORE_URL = (
    "https://github.com/iwinties/herald/blob/main/docs/HOME_ASSISTANT.md"
    "#if-a-camera-does-not-play"
)
GROUPS = {
    "host": "camera_unreachable",
    "connect": "camera_unreachable",
    "timeout": "camera_unreachable",
    "not_found": "camera_unreachable",
    "status": "camera_unreachable",
    "login": "camera_login",
    "format": "camera_format",
    "decode": "camera_format",
    "audio": "camera_format",
    "no_picture": "camera_format",
    "webrtc": "camera_relay",
    "relay": "camera_relay",
    "certificate": "camera_certificate",
    "tls": "camera_certificate",
}


def translation_key_for(failure: str) -> str:
    return GROUPS.get(failure, "camera_failed")


def issue_id(entity_id: str) -> str:
    return f"camera_stream_{entity_id}"


def remember_card(box, card_id: str, entity_id: str) -> None:
    if (
        not isinstance(card_id, str)
        or not card_id
        or len(card_id) > 64
        or not isinstance(entity_id, str)
        or not entity_id
    ):
        return
    cards = box.camera_cards
    cards[card_id] = entity_id
    cards.move_to_end(card_id)
    while len(cards) > CARDS_MAX:
        cards.popitem(last=False)


def on_card_media(hass, box, event: dict) -> None:
    try:
        if not isinstance(event, dict) or event.get("kind") != "video":
            return
        webos_playback.on_card_media(box, event)
        card_id = event.get("id")
        if not isinstance(card_id, str) or card_id not in box.camera_cards:
            return
        entity = box.camera_cards[card_id]
        streaks = hass.data[DOMAIN].setdefault("camera_health", {})
        state = event.get("state")
        if state == "playing":
            if "fallback" in event:
                return
            streaks.pop(entity, None)
            ir.async_delete_issue(hass, DOMAIN, issue_id(entity))
            return
        if state != "failed":
            return
        count = streaks.get(entity, 0) + 1
        streaks[entity] = count
        if count < const.CAMERA_FAILS_BEFORE_REPAIR:
            return
        raw_failure = event.get("failure")
        failure = raw_failure if isinstance(raw_failure, str) and raw_failure in GROUPS else "other"
        state_obj = hass.states.get(entity)
        name = state_obj.name if state_obj is not None else entity
        ir.async_create_issue(
            hass,
            DOMAIN,
            issue_id(entity),
            is_fixable=False,
            is_persistent=False,
            severity=ir.IssueSeverity.WARNING,
            translation_key=translation_key_for(failure),
            translation_placeholders={
                "camera": name,
                "failure": failure,
                "count": str(count),
            },
            learn_more_url=LEARN_MORE_URL,
            data={"entity_id": entity},
        )
    except Exception:
        _LOGGER.debug("camera health skipped", exc_info=True)
