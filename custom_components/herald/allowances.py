"""Effective, authenticated limits of a single TV. Never infer a new baseline from its version."""

from collections.abc import Mapping
from dataclasses import asdict, dataclass
import re
import time

from homeassistant.exceptions import HomeAssistantError

from .client import ApiError

REFRESH = "Refresh this TV before editing its settings or sending this alert"
LEGACY_CONTROLS = 3


class RefreshRequired(ValueError):
    def __init__(self):
        super().__init__(REFRESH)


class Locked(ValueError):
    """The request is valid but exceeds a known receiver limit."""


@dataclass(frozen=True, slots=True)
class Cut:
    """What a TV's limits left out of one request: `kept` of the `sent` items stayed, the first ones."""
    kind: str
    sent: int
    kept: int


@dataclass(frozen=True, slots=True)
class Limits:
    baseline: str
    status_chips: int
    quick_controls: int
    custom_looks: int
    card_buttons: int
    phone_replies: int
    wall_cells: int
    rotation: bool
    timed_pages: bool
    preload_all: bool
    panels: int

    @property
    def advertised(self):
        return self.baseline != "legacy"

    def summary(self):
        return asdict(self)


def resolve(status: Mapping | None) -> Limits:
    status = status if isinstance(status, Mapping) else {}
    paid = status.get("pro") is True
    if "allowances_v1" not in status:
        # On a pre-policy TV the protocol ceiling can be three, four or six.
        # Four is the ordinary Free scalar on receivers which advertise it.
        maximum = status.get("max_card_buttons")
        if type(maximum) is not int or maximum not in range(3, 7):
            maximum = 3
        free = status.get("free_card_buttons")
        if type(free) is not int or free not in (3, 4):
            free = maximum
        return Limits("legacy", 12, 10 if paid else LEGACY_CONTROLS, 32,
                      min(free, maximum) if status.get("pro") is False else maximum,
                      4, 9, True, True, True, 1)

    value = status["allowances_v1"]
    if not isinstance(value, Mapping) or value.get("baseline") not in ("current", "existing"):
        raise RefreshRequired
    existing = value["baseline"] == "existing"
    wide = existing or paid
    limits = Limits(value["baseline"], 12 if wide else 3, 10 if paid else 3 if existing else 2,
                    32 if wide else 3, 6 if paid else 4 if existing else 2,
                    4 if wide else 2, 9 if wide else 4, wide, wide, wide, 8 if paid else 1)
    expected = limits.summary()
    if (type(status.get("pro")) is not bool or value.keys() != expected.keys()
            or any(type(value[k]) is not type(v) or value[k] != v for k, v in expected.items())
            or type(status.get("free_card_buttons", 4)) is not int
            or type(status.get("max_card_buttons", 6)) is not int
            or status.get("free_card_buttons", 4 if existing else 2) != (4 if existing else 2)
            or status.get("max_card_buttons", 6) != 6):
        raise RefreshRequired
    return limits


def usable(box) -> bool:
    """A lost status must never be treated as a downgrade."""
    if (getattr(box, "last_update_success", True) is False
            or box is not None and not isinstance(getattr(box, "data", None), Mapping)):
        return False
    try:
        resolve(getattr(box, "data", None))
    except RefreshRequired:
        return False
    return True


async def checked(box, *, live=False) -> Limits:
    """Refresh an unknown snapshot once. Keep coordinator ordering on concurrent responses."""
    data = getattr(box, "data", None)
    if usable(box) and (not live or not isinstance(data, dict) or "allowances_v1" not in data):
        return resolve(data)
    advertised = isinstance(data, dict) and "allowances_v1" in data
    refresh = getattr(box, "async_refresh_allowances", None)
    try:
        if not refresh or not await refresh():
            raise RefreshRequired
    except (ApiError, TimeoutError, OSError, HomeAssistantError) as exc:
        raise RefreshRequired from exc
    data = getattr(box, "data", None)
    if not usable(box) or not isinstance(data, dict) or (advertised and "allowances_v1" not in data):
        raise RefreshRequired
    return resolve(data)


def changed_access(data, paid):
    """A license event updates Pro immediately, but only a full status grants new limits."""
    if "allowances_v1" in data and data.get("pro") is not paid:
        data["allowances_v1"] = None
    data["pro"] = paid


def check_monitor(request, limits):
    if not limits.advertised:
        return
    mode = request.get("mode", "single")
    preload = request.get("preload", "next" if mode == "rotate" else "on_demand")
    if (mode == "single" and "interval" in request or mode != "wall" and "max" in request
            or mode == "wall" and preload != "on_demand"):
        raise ValueError("Check the monitor mode, interval, page size and preload settings")
    if mode == "rotate" and not limits.rotation:
        raise Locked("automatic camera rotation")
    if mode == "wall":
        if "interval" in request and not limits.timed_pages:
            raise Locked("automatic wall paging")
        if min(request.get("max", 4), len(request.get("streams", []))) > limits.wall_cells:
            raise Locked("more than four simultaneous wall feeds")
    if preload == "all" and not limits.preload_all:
        raise Locked("preloading all cameras")


def fit_monitor(request, limits):
    """The monitor these limits allow, and what that left out. A request inside the limits comes back as it is.

    Without rotation the first camera stays, as a single monitor. A wall without timed pages is turned by
    hand, and one with too many cameras at once shows as many as fit on a page. Preloading every camera has
    no fallback and stays an error in check_monitor.
    """
    request, cuts = dict(request), []
    if not limits.advertised:
        return request, cuts
    mode, count = request.get("mode", "single"), len(request.get("streams", []))
    if mode == "rotate" and not limits.rotation:
        request["mode"] = "single"
        request.pop("interval", None)
        cuts.append(Cut("rotation", count, 1))
    if mode == "wall":
        if "interval" in request and not limits.timed_pages:
            del request["interval"]
            cuts.append(Cut("timed_pages", count, count))
        asked = min(request.get("max", 4), count)
        if asked > limits.wall_cells:
            request["max"] = limits.wall_cells
            cuts.append(Cut("wall_cameras", asked, limits.wall_cells))
    return request, cuts


def shared_chip_budget(status):
    """Before 0.7.4 Android counted all chips against the same twelve slots."""
    if "allowances_v1" in status or status.get("edition") in ("tizen", "webos"):
        return False
    version = re.match(r"^(\d+)\.(\d+)\.(\d+)", str(status.get("version", "")))
    return bool(version and tuple(map(int, version.groups())) < (0, 7, 4))


def check_look(rows, ident, limits):
    custom = {row["id"] for row in rows if not row.get("builtin")}
    if ident not in custom and len(custom) >= limits.custom_looks:
        if limits.custom_looks == 3:
            raise Locked("more than three saved custom Looks")
        raise ValueError("This TV has no remaining custom Look slots")


def _chip_limit(rows, proposed, limits, shared):
    """The limit this chip would pass: which count, its cap, and the count it would reach. None when it fits.

    A cap that is the TV's own maximum is no Free limit: that chip has no slot, whatever the license.
    """
    def counts(items):
        quick = sum(r.get("source") == "quick_controls" for r in items)
        return len(items) if shared else len(items) - quick, quick, sum(r.get("kind") == "control" for r in items)

    now = time.time()
    stored = [row for row in rows if not row.get("expires_at") or row["expires_at"] > now]
    candidate = [row for row in stored if row.get("id") != proposed["id"]] + [proposed]
    before, after = counts(stored), counts(candidate)
    caps = (limits.status_chips, limits.quick_controls)
    if limits.quick_controls < 10:
        caps += (limits.quick_controls,)
    for n, cap in enumerate(caps):
        if after[n] <= cap or after[n] <= before[n]:
            continue
        if (n == 0 and (shared or cap == 12)) or (n > 0 and cap == 10):
            raise ValueError("This TV has no remaining chip slots")
        return n, cap, after[n]
    return None


def check_chip(rows, proposed, limits, *, shared=False):
    over = _chip_limit(rows, proposed, limits, shared)
    if over:
        raise Locked(f"more than {over[1]} " + ("Quick Controls" if over[0] else "status chips"))


def fit_chip(rows, proposed, limits, *, shared=False):
    """What a limit leaves out when this chip is one too many: the chips the TV has stay, this one is not added.

    None when the chip fits.
    """
    over = _chip_limit(rows, proposed, limits, shared)
    return Cut("quick_controls" if over[0] else "chips", over[2], over[1]) if over else None
