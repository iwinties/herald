"""A WebRTC-only camera like HA's Ring cameras: no stream source, native offer handling."""

from homeassistant.components.camera import Camera, CameraEntityFeature, WebRTCAnswer, WebRTCCandidate
from webrtc_models import RTCIceCandidateInit

import asyncio

OFFERS = []
CLOSED = []
# Sessions the provider holds: added when the session exists upstream, removed on close.
OPEN = set()
# Test knobs: delay before the provider allocates its session, and whether it then fails.
DELAY = 0
RAISE = False
# Per-call overrides, consumed in order: (delay, raise) for the next offers.
PLAN = []


class FixtureCamera(Camera):
    _attr_name = "Herald fixture camera"
    _attr_unique_id = "herald_fixture_camera"
    _attr_supported_features = CameraEntityFeature.STREAM

    async def stream_source(self):
        return None

    async def async_handle_async_webrtc_offer(self, offer_sdp, session_id, send_message):
        OFFERS.append((offer_sdp, session_id))
        delay, fail = PLAN.pop(0) if PLAN else (DELAY, None)
        if delay:
            await asyncio.sleep(delay)
        OPEN.add(session_id)
        if (RAISE if fail is None else fail):
            raise RuntimeError("fixture provider failed after allocating")
        send_message(WebRTCAnswer(answer="v=0 fixture-answer"))
        send_message(
            WebRTCCandidate(
                candidate=RTCIceCandidateInit(
                    "candidate:1 1 udp 2122260223 192.0.2.1 9 typ host", sdp_mid="0", sdp_m_line_index=0
                )
            )
        )

    async def async_on_webrtc_candidate(self, session_id, candidate):
        return None

    def close_webrtc_session(self, session_id):
        CLOSED.append(session_id)
        OPEN.discard(session_id)


async def async_setup_entry(hass, entry, async_add_entities):
    async_add_entities([FixtureCamera()])
