"""Named Quick Controls. Bindings and actions never leave this HA installation."""

import asyncio
from copy import deepcopy
import json
import logging
import re
import unicodedata

from homeassistant.auth.permissions.const import POLICY_CONTROL, POLICY_READ
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers.storage import Store

from . import allowances
from .client import ApiError
from .const import DOMAIN

_LOGGER = logging.getLogger(__name__)
COLLECTION = "herald_panels"
MODES = "herald_panel_modes"
BINDING = "herald_panel_generation"
LINKABLE = ("normal", "cinema", "gaming", "night")
MAX = 2147483647
KEY = re.compile(r"[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}")
REQUEST = re.compile(r"[a-f0-9]{32}")
CONTROL_KEYS = frozenset({"quick_controls"} | {
    f"quick_controls_{suffix}" for suffix in (
        "position", "layout", "appearance", "dock", "look", "style", "overrides", "title",
        "show_clock", "on_color", "dock_color", "dock_opacity", "transition", "grid_rows", "auto_close",
        "auto_close_domains",
    )
})
PRIVATE_KEYS = CONTROL_KEYS | {COLLECTION, MODES, BINDING}


class PanelError(HomeAssistantError):
    """A bounded diagnostic for the flow or an explicit per-TV action result."""

    def __init__(self, reason="unavailable", status=503):
        self.status = status
        super().__init__(translation_domain=DOMAIN, translation_key=f"panel_{reason}")


def invalid():
    raise PanelError("invalid", 400)


def number(value):
    if type(value) is not int or not 0 <= value <= MAX:
        invalid()
    return value


def key(value):
    if not isinstance(value, str) or not KEY.fullmatch(value):
        invalid()
    return value


def label(value):
    if (not isinstance(value, str) or not value or value != value.strip()
            or len(value.encode("utf-16-le", "surrogatepass")) > 80
            or any(unicodedata.category(c) in ("Cc", "Cs", "Zl", "Zp") for c in value)
            or re.search(r"[<>]|://|\b(www\.|HRLD1\.|bearer\s)", value, re.I)):
        invalid()
    return value


def controls(options):
    """Keep the original speaker, ADB, Studio receipt and non-panel defaults outside copies."""
    # Herald 0.12.0 refuses a saved panel with a key it doesn't know. Leave the default out, so going back works.
    return deepcopy({k: v for k, v in options.items()
                     if k in CONTROL_KEYS and (k, v) != ("quick_controls_grid_rows", "staggered")})


def validate(book):
    from .quick_controls import QUICK_CONTROL_DOMAINS

    if (not isinstance(book, dict) or set(book) != {"v", "revision", "active", "panels"}
            or number(book["v"]) != 1 or not isinstance(book["panels"], list) or not book["panels"]):
        invalid()
    number(book["revision"])
    if len(book["panels"]) > 8:
        raise PanelError("conflict", 409)
    seen = set()
    for item in book["panels"]:
        if not isinstance(item, dict) or set(item) != {"id", "name", "options"}:
            invalid()
        if key(item["id"]) in seen:
            raise PanelError("conflict", 409)
        seen.add(item["id"])
        label(item["name"])
        opts = item["options"]
        if not isinstance(opts, dict) or set(opts) - CONTROL_KEYS:
            invalid()
        entities = opts.get("quick_controls", [])
        if (not isinstance(entities, list) or len(entities) > 10
                or any(not isinstance(e, str) or not re.fullmatch(r"[a-z0-9_]+\.[a-z0-9_]+", e)
                       or e.partition(".")[0] not in QUICK_CONTROL_DOMAINS for e in entities)
                or len(set(entities)) != len(entities)):
            invalid()
        try:
            size = len(json.dumps(item, allow_nan=False, ensure_ascii=False, separators=(",", ":")).encode())
        except (ValueError, TypeError):
            invalid()
        if size > 65536:
            invalid()
    if key(book["active"]) not in seen:
        invalid()
    return book


def collection(options):
    saved = options.get(COLLECTION)
    if saved is None:
        saved = {"v": 1, "revision": 0, "active": "default", "panels": [
            {"id": "default", "name": "Everyday", "options": controls(options)}
        ]}
    return validate(deepcopy(saved))


def item(book, ident=None):
    ident = book["active"] if ident is None else key(ident)
    for record in book["panels"]:
        if record["id"] == ident:
            return record
    raise PanelError("missing", 404)


def summaries(book):
    return [{"id": row["id"], "name": row["name"]} for row in book["panels"]]


def check_state(doc):
    if (not isinstance(doc, dict) or doc.get("ok") is not True
            or doc.get("publisher") not in ("none", "self", "other")
            or type(doc.get("pending")) is not bool or not isinstance(doc.get("items"), list)
            or not isinstance(doc.get("active"), str) or len(doc["items"]) > 8):
        invalid()
    number(doc.get("revision"))
    number(doc.get("generation"))
    ids = set()
    for row in doc["items"]:
        if not isinstance(row, dict) or set(row) != {"id", "name"} or key(row["id"]) in ids:
            invalid()
        label(row["name"])
        ids.add(row["id"])
    if (doc["active"] and doc["active"] not in ids or ids and not doc["active"]
            or doc["publisher"] == "none" and ids):
        invalid()
    if doc["pending"] and (doc.get("requested") not in ids or doc["publisher"] == "self" and (
            not isinstance(doc.get("request_id"), str) or not REQUEST.fullmatch(doc["request_id"]))):
        invalid()
    return doc


def journal(hass, entry_id):
    return Store(hass, 1, f"{DOMAIN}.panel_transition.{entry_id}")


def dock(qc):
    """One position overlay. Clear inherited per-position values without editing TV settings."""
    pos = qc._position
    values = {
        "chip_layouts": qc._layout,
        "chip_docks": qc._dock,
        "chip_dock_titles": qc._title,
        "chip_dock_clocks": qc._show_clock,
        "chip_dock_colors": qc._tv_colors({"color": qc._dock_color})["color"] if qc._dock_color else None,
        "chip_dock_opacities": qc._dock_opacity,
        "chip_dock_transitions": None if qc._transition == "auto" else qc._transition,
    }
    # An older TV app refuses a display setting it doesn't know.
    if (qc.box.data or {}).get("chip_grid_rows_v1") is True:
        values["chip_grid_rows"] = "even" if qc._grid_rows == "even" else None
    result = {k: {pos: v} for k, v in values.items()}
    if qc._auto_close is not None:
        result["hud_idle_timeout"] = qc._auto_close
    visible = (getattr(qc.box, "display", None) or {}).get("chip_max_visible", 5)
    if len(qc._entities) > (visible if type(visible) is int else 5):
        result["chip_max_visible"] = len(qc._entities)
    return result if qc._entities else {}


class Panels:
    """Run all switches through the existing per-TV apply and listener-reload locks."""

    def __init__(self, qc):
        self.qc = qc
        self.box = qc.box
        self.hass = qc.hass
        self._tx = None
        self._busy = False
        self._stopped = False
        self._blocked = False
        self._linked = False
        self._mode = None
        self._options_written = None
        self._store = None

    @property
    def options(self):
        return self.box.entry.options or {}

    @property
    def managed(self):
        return bool(self.qc._panel_generation or self._tx or self._blocked or self.options.get(BINDING))

    @property
    def switching(self):
        return self._busy or self._stopped or self._blocked or self._tx is not None

    @property
    def capable(self):
        return bool((self.box.data or {}).get("panels_v1") is True)

    @property
    def linked(self):
        return self._linked

    @property
    def pending(self):
        return bool(self._busy or self._tx)

    def describe(self):
        book = collection(self.options)
        private = (self.box.data or {}).get("viewing_mode") == "guest"
        return {"revision": book["revision"], "active": "" if private else book["active"],
                "items": [] if private else summaries(book),
                "modes": {} if private else dict(self.options.get(MODES, {})),
                "linked": self._linked, "pending": bool(self._busy or self._tx)}

    def _save(self, book, modes, generation):
        # Merge into current options at commit time so a parallel edit to speech or ADB survives.
        options = {k: v for k, v in self.options.items() if k not in PRIVATE_KEYS}
        options.update(item(book)["options"])
        options[COLLECTION] = book
        if modes:
            options[MODES] = dict(modes)
        if generation:
            options[BINDING] = generation
        if options != self.options:
            # HA can invoke the update listener eagerly, before async_update_entry returns.
            self._options_written = {k: v for k, v in options.items() if k in PRIVATE_KEYS}
            self.hass.config_entries.async_update_entry(self.box.entry, options=options)

    def internal_update(self):
        written, self._options_written = self._options_written, None
        return written is not None and written == {k: v for k, v in self.options.items() if k in PRIVATE_KEYS}

    def update_default(self):
        if not self.capable or self.managed:
            return
        try:
            book = collection(self.options)
            active = item(book)
            if active["options"] != controls(self.options):
                active["options"] = controls(self.options)
                book["revision"] += 1
            self._save(validate(book), self.options.get(MODES, {}), 0)
        except PanelError:
            # A legacy options file still belongs to the user. Do not destructively migrate it.
            _LOGGER.warning("Quick Controls could not migrate a saved panel. Review the TV configuration.")

    async def start(self):
        if not self.capable and not self.options.get(BINDING):
            return
        self._mode = (self.box.data or {}).get("viewing_mode")
        self._store = journal(self.hass, self.box.entry.entry_id)
        try:
            self._tx = await self._store.async_load()
        except Exception:
            self._blocked = True
            self.qc.suspend_limits()

    def current(self, event):
        if (self.switching or not isinstance(event, dict)
                or (self.box.data or {}).get("viewing_mode") == "guest"):
            return False
        if not self.qc._panel_generation:
            return "generation" not in event and not str(event.get("id", "")).startswith("qp_")
        return (type(event.get("generation")) is int and event["generation"] == self.qc._panel_generation
                and self.qc._accepts(event.get("id")))

    async def _permissions(self, options, actor=None):
        """Require the actor to be able to read every row and control every actionable target."""
        from .quick_controls import READONLY_DOMAINS

        if not actor:
            return
        user = await self.hass.auth.async_get_user(actor)
        if not user or not user.is_active:
            raise PanelError("denied", 403)
        if user.is_admin:
            return
        for entity in options.get("quick_controls", []):
            override = (options.get("quick_controls_overrides") or {}).get(entity, {})
            check = user.permissions.check_entity
            target = override.get("tap_target")
            if (not check(entity, POLICY_READ)
                    or entity.partition(".")[0] not in READONLY_DOMAINS and not check(entity, POLICY_CONTROL)
                    or override.get("tap_service")
                    or target and not check(target, POLICY_CONTROL)):
                raise PanelError("denied", 403)

    async def permitted(self, event):
        """Check ownership after reconnect and before dispatching a queued service call."""
        try:
            state = await self._read()
            if (state["publisher"] != "self" or state["generation"] != self.qc._panel_generation
                    or state["active"] != self.options[COLLECTION]["active"]):
                return False
            await self._permissions(self.options, getattr(self.box.entry, "created_by", None))
            return self.current(event)
        except (PanelError, KeyError, TypeError):
            return False

    async def _wire(self, method, path="panels", body=None):
        try:
            if self._stopped:
                raise PanelError()
            reply = await self.box.request(method, path, body)
            return check_state(reply)
        except ApiError as exc:
            reason = {400: "invalid", 402: "locked", 403: "denied", 404: "missing", 409: "conflict"}
            raise PanelError(reason.get(exc.status, "unavailable"), exc.status or 503) from None
        except (OSError, TimeoutError):
            raise PanelError() from None

    async def _read(self):
        return await self._wire("GET")

    async def _ready(self):
        try:
            limits = await allowances.checked(self.box, live=True)
        except allowances.RefreshRequired:
            raise PanelError() from None
        if (not self.capable or not limits.advertised or not self.qc._store_loaded
                or self._stopped or (self.box.data or {}).get("viewing_mode") == "guest"):
            raise PanelError()
        if limits.panels != 8 or not self.qc._is_pro():
            raise PanelError("locked", 402)

    def _record(self, operation, book, modes, panel_id, name, source, mode):
        active = item(book)
        if operation in ("save_as", "duplicate"):
            original = item(book, source) if operation == "duplicate" else active
            book["panels"].append({"id": key(panel_id), "name": label(name), "options": deepcopy(original["options"])})
            if operation == "save_as":
                book["active"] = panel_id
        elif operation == "rename":
            item(book, panel_id)["name"] = label(name)
        elif operation == "delete":
            target = item(book, panel_id)
            if target is active or len(book["panels"]) == 1:
                raise PanelError("conflict", 409)
            book["panels"].remove(target)
            for linked in list(modes):
                if modes[linked] == panel_id:
                    modes.pop(linked)
        elif operation == "choose":
            book["active"] = item(book, panel_id)["id"]
        elif operation == "link_mode" and mode in LINKABLE:
            if panel_id:
                modes[mode] = item(book, panel_id)["id"]
            else:
                modes.pop(mode, None)
        elif operation != "connect":
            invalid()
        validate(book)

    async def _stage(self, options, generation, actor=None):
        """Build the entire proposed generation without moving a live listener."""
        from .quick_controls import QuickControls

        await self._permissions(options, getattr(self.box.entry, "created_by", None))
        await self._permissions(options, actor)
        staged = QuickControls(self.hass, self.box)
        staged._configure(options, generation)
        staged._open_camera = self.qc._open_camera
        staged._open_camera_state = self.qc._open_camera_state
        return staged

    def _install(self, book, modes, staged, payloads=None):
        qc = self.qc
        options = item(book)["options"]
        # No await between retiring old listeners and publishing the confirmed bindings.
        qc._reload_gen += 1
        qc.async_stop()
        qc._limits_pending = False
        qc._settings_dirty = False
        qc._dirty_entities.clear()
        qc._fallback_level.clear()
        qc._locks.clear()
        qc._last_payload = payloads or {}
        qc._configure(options, staged._panel_generation)
        if qc._open_camera not in qc._entities:
            qc._open_camera = qc._open_camera_state = None
        qc._owned_chips = {qc._chip_id(entity) for entity in options.get("quick_controls", [])}
        qc._retained_chips = qc._owned_chips - set(qc._by_chip)
        qc._listen()
        self._linked = True
        self._save(book, modes, qc._panel_generation)

    async def _prepare_transaction(self, book, modes, generation, state):
        if self._store is None:
            self._store = journal(self.hass, self.box.entry.entry_id)
        tx = {"generation": generation, "book": book, "modes": modes,
              "before": {k: state[k] for k in ("revision", "generation", "publisher", "active", "items")}}
        try:
            await self._store.async_save(tx)
        except Exception:
            raise PanelError() from None
        self._tx = tx

    async def _undo_publication(self, status, before, proposed):
        """Undo only our specific catalog write when no activation reached this TV."""
        if (status["publisher"] == "none" or status["items"] == before["items"]
                and status["publisher"] == before["publisher"]):
            return status
        if (status["publisher"] != "self" or status["generation"] != before["generation"]
                or status["revision"] != before["revision"] + 1 or status["items"] != summaries(proposed)
                or status["pending"]):
            raise PanelError("conflict", 409)
        if before["publisher"] == "none":
            return await self._wire("DELETE", body={"revision": status["revision"]})
        if before["publisher"] == "self" and status["active"] == before["active"]:
            return await self._wire("PUT", body={"revision": status["revision"], "active": before["active"],
                                                 "items": before["items"]})
        raise PanelError("conflict", 409)

    async def _finish_transaction(self):
        if not self._tx:
            return
        try:
            await self._store.async_remove()
        except Exception:
            # A leftover intent is checked against the TV again at boot, never replayed.
            _LOGGER.warning("Quick Controls will verify the last panel selection on restart")
        self._tx = None

    @staticmethod
    def _confirmed(status, book, gen):
        return (status["publisher"] == "self" and status["active"] == book["active"]
                and status["generation"] == gen and status["items"] == summaries(book))

    async def _apply(self, old, book, modes, *, actor=None, request=None, connect=False, expected_mode=None):
        """Under both locks, require an authoritative acknowledgement before swapping."""
        if self._tx is not None or self._blocked:
            raise PanelError("busy", 409)
        old_options = controls(self.options)
        binding = number(self.options.get(BINDING, 0))
        await self._ready()
        state = await self._read()
        if expected_mode and (self.box.data or {}).get("viewing_mode") != expected_mode:
            raise PanelError("conflict", 409)
        if state["publisher"] == "other":
            raise PanelError("conflict", 409)
        if state["publisher"] == "none" and binding and not connect:
            self._linked = False
            raise PanelError("unlinked", 409)
        if state["publisher"] == "self" and (
                state["active"] != old["active"] or binding and state["generation"] != binding
                or not binding and not connect):
            raise PanelError("conflict", 409)
        if request is not None:
            if (not state["pending"] or state["requested"] != book["active"]
                    or state["request_id"] != request.get("request_id")
                    or state["revision"] != number(request.get("revision"))):
                raise PanelError("conflict", 409)
        elif state["pending"]:
            raise PanelError("busy", 409)
        if state["generation"] >= MAX:
            raise PanelError("conflict", 409)

        change = (connect or not binding or state["publisher"] == "none" or book["active"] != old["active"]
                  or item(old)["options"] != item(book)["options"] or request is not None)
        gen = state["generation"] + 1 if change else binding
        options = item(book)["options"]
        prepared = await self._stage(options, gen, actor)
        publishing = False
        before = state
        self._busy = True
        self.qc._cancel_pending_steps()
        self.qc._cancel_pending_mode()
        try:
            payloads = {entity: prepared._payload(entity, idx) for idx, entity in enumerate(prepared._entities)}
            activation = {"id": book["active"], "generation": gen, "revision": state["revision"],
                          "display": dock(prepared), "chips": [
                              {"id": cid, **payloads[entity]} for cid, entity in prepared._by_chip.items()
                          ]}
            if request:
                activation["request_id"] = request["request_id"]
            # aiohttp's JSON payload defaults to escaped Unicode. Bound those actual bytes.
            if len(json.dumps(activation, allow_nan=False).encode()) + 10 > 65536:
                invalid()
            items = summaries(book)
            if change or items != state["items"]:
                await self._prepare_transaction(book, modes, gen, state)
            if items != state["items"]:
                if request:
                    raise PanelError("conflict", 409)
                publishing = True
                state = await self._wire("PUT", body={"revision": state["revision"],
                                                      "active": old["active"], "items": items})
                if state["publisher"] != "self" or state["items"] != items or state["active"] != old["active"]:
                    raise PanelError()
            if (controls(self.options) != old_options or self.options.get(BINDING, 0) != binding
                    or collection(self.options) != old):
                raise PanelError("conflict", 409)
            if not self.qc._is_pro() or not allowances.usable(self.box):
                raise PanelError("locked", 402)
            if change:
                activation["revision"] = state["revision"]
                state = await self._wire("PUT", "panels/active", activation)
            if not self._confirmed(state, book, gen):
                raise PanelError()
        except asyncio.CancelledError:
            if self._tx:
                self.qc.suspend_limits()
            raise
        except (PanelError, TypeError, ValueError) as err:
            # A missing HTTP response is not a rejection. Read before deciding. Never issue a
            # second activation here, even if a dropped response was followed by a reconnect.
            try:
                observed = await self._read()
            except PanelError:
                if self._tx:
                    self.qc.suspend_limits()
                raise PanelError() from None
            if (not self._confirmed(observed, book, gen) or change and not self._tx
                    or not change and not publishing):
                if observed["generation"] == (gen - 1 if change else gen):
                    # Nothing advanced. Preserve the previous generation and its listeners.
                    if publishing:
                        try:
                            await self._undo_publication(observed, before, book)
                        except PanelError:
                            self.qc.suspend_limits()
                            raise
                    await self._finish_transaction()
                else:
                    self.qc.suspend_limits()
                if isinstance(err, PanelError):
                    raise
                raise PanelError("invalid", 400) from None
        finally:
            self._busy = False

        if self._stopped:
            raise PanelError()
        if change:
            self._install(book, modes, prepared, payloads)
            await self.qc._save_owned()
            await self._finish_transaction()
            # The payloads are from before the switch. A state, picture, graph or open camera may have changed
            # since, so build every tile again. Only one that differs is sent.
            for entity in self.qc._entities:
                self.qc._spawn(self.qc._push_one(entity))
        else:
            self._save(book, modes, gen)
            await self._finish_transaction()
        self._mode = (self.box.data or {}).get("viewing_mode", self._mode)

    async def edit(self, operation, revision, *, panel_id="", name="", source="", mode="", actor=None, request=None):
        async with self.qc._apply_lock, self.qc._reload_lock:
            old = collection(self.options)
            if number(revision) != old["revision"]:
                raise PanelError("conflict", 409)
            if operation == "choose" and not self.options.get(BINDING):
                await self._ready()
                raise PanelError("unlinked", 409)
            book = deepcopy(old)
            modes = dict(self.options.get(MODES, {}))
            self._record(operation, book, modes, panel_id, name, source, mode)
            if book != old or modes != self.options.get(MODES, {}):
                book["revision"] = number(book["revision"] + 1)
            await self._apply(old, book, modes, actor=actor, request=request, connect=operation == "connect")
            return self.describe()

    async def update_active(self, options):
        """An existing style-only service or options edit replaces just the active record."""
        old = collection(self.options)
        updated = deepcopy(old)
        item(updated)["options"] = controls(options)
        if updated == old:
            return
        updated["revision"] = number(old["revision"] + 1)
        await self._apply(old, validate(updated), dict(self.options.get(MODES, {})))

    async def apply_options(self, options, revision):
        """Commit a reviewed edit before the options flow closes or records a Studio import."""
        async with self.qc._apply_lock, self.qc._reload_lock:
            book = collection(self.options)
            if (number(revision) != book["revision"] or collection(options) != book
                    or options.get(BINDING) != self.options.get(BINDING)):
                raise PanelError("conflict", 409)
            if self._tx or self._blocked or self._stopped:
                raise PanelError("busy", 409)
            try:
                limits = await allowances.checked(self.box, live=True)
            except allowances.RefreshRequired:
                raise PanelError() from None
            if not self.capable or not limits.advertised or (self.box.data or {}).get("viewing_mode") == "guest":
                raise PanelError()
            if len(options.get("quick_controls", ())) > limits.quick_controls:
                raise PanelError("locked", 402)
            if self.qc._is_pro():
                await self.update_active(options)
            else:
                await self._leave_named(book, options, await self._read())
            return dict(self.options)

    async def _leave_named(self, book, options, status):
        # Only an explicit Free edit leaves named selection. Expiry alone never changes a record.
        if not self._confirmed(status, book, number(self.options.get(BINDING))):
            raise PanelError("unlinked", 409)
        updated = deepcopy(book)
        item(updated)["options"] = controls(options)
        updated["revision"] = number(book["revision"] + 1)
        validate(updated)
        self._busy = True
        self.qc._cancel_pending_steps()
        self.qc._cancel_pending_mode()
        try:
            try:
                result = await self._wire("DELETE", body={"revision": status["revision"]})
            except PanelError:
                result = await self._read()
            if result["publisher"] != "none" or result["generation"] != status["generation"]:
                raise PanelError("conflict", 409)
            self._linked = False
            self.qc._panel_generation = 0
            self.qc._owned_chips.clear()
            self.qc.async_stop()
            self.qc._by_chip.clear()
            self.qc._last_payload.clear()
            self._save(updated, self.options.get(MODES, {}), 0)
        finally:
            self._busy = False
        await self.qc._reload_locked()

    async def reload(self):
        """Rejoin only the generation actually installed on this paired TV."""
        try:
            await self.qc._ensure_store_loaded()
            if (not self.qc._store_loaded or not self.capable or not allowances.usable(self.box)
                    or (self.box.data or {}).get("viewing_mode") == "guest"):
                raise PanelError()
            if self._blocked:
                self._tx = await self._store.async_load()
                self._blocked = False
            status = await self._read()
            book = collection(self.options)
            modes = dict(self.options.get(MODES, {}))
            gen = number(self.options.get(BINDING, 0))
            if self._tx:
                candidate = validate(self._tx["book"])
                expected = number(self._tx["generation"])
                if self._confirmed(status, candidate, expected) and candidate["revision"] >= book["revision"]:
                    book, modes, gen = candidate, dict(self._tx["modes"]), expected
                    self._save(book, modes, gen)
                elif status["publisher"] == "none":
                    self._linked = False
                elif status["generation"] == self._tx["before"]["generation"]:
                    status = await self._undo_publication(status, self._tx["before"], candidate)
                else:
                    raise PanelError("conflict", 409)
                await self._finish_transaction()
            if not gen:
                self._linked = False
                await self.qc._reload_locked()
                return
            if not self._confirmed(status, book, gen):
                self._linked = False
                raise PanelError("unlinked", 409)
            if controls(self.options) != item(book)["options"]:
                if self.qc._is_pro():
                    try:
                        await self.update_active(self.options)
                    except PanelError:
                        if not self._tx:
                            self._save(book, modes, gen)
                        raise
                else:
                    try:
                        await self._leave_named(book, self.options, status)
                    except PanelError:
                        self._save(book, modes, gen)
                        raise
                return
            staged = await self._stage(item(book)["options"], gen)
            self._install(book, modes, staged)
            await self.qc._save_owned()
            await self.qc.async_sync_all(force=True)
        except (PanelError, KeyError, TypeError, ValueError, OSError):
            self.qc.suspend_limits()

    async def requested(self, event):
        if not self.managed or not isinstance(event.get("request_id"), str) or not REQUEST.fullmatch(event["request_id"]):
            return
        try:
            revision = collection(self.options)["revision"]
            await self.edit("choose", revision, panel_id=key(event.get("id")), request=event)
        except PanelError:
            # Do not reject a newer chooser that happened to replace an expired one.
            try:
                state = await self._read()
                if (state["publisher"] == "self" and state.get("request_id") == event["request_id"]
                        and state["revision"] == event.get("revision")):
                    await self._wire("DELETE", "panels/select", {"revision": state["revision"]})
            except PanelError:
                pass

    async def changed_mode(self, mode):
        if mode == self._mode or not self.managed:
            return
        # A delayed Normal event must not release a manual selection held in Cinema.
        try:
            async with self.qc._apply_lock, self.qc._reload_lock:
                await allowances.checked(self.box, live=True)
                if (self.box.data or {}).get("viewing_mode") != mode or self._mode == mode:
                    return
                self._mode = mode
                if mode not in LINKABLE or not self.qc._is_pro():
                    return
                modes = dict(self.options.get(MODES, {}))
                target = modes.get(mode)
                if not target and mode != "normal":
                    # A preset edited on the TV may supply an explicit panel ID. A link
                    # chosen locally in HA takes precedence over this optional fallback.
                    viewing = await self.box.request("GET", "viewing")
                    if not isinstance(viewing, dict) or viewing.get("mode") != mode:
                        return
                    target = next((r.get("panel_id") for r in viewing.get("presets", [])
                                   if isinstance(r, dict) and r.get("id") == mode), None)
                book = collection(self.options)
                if target and target != book["active"]:
                    updated = deepcopy(book)
                    self._record("choose", updated, modes, target, "", "", "")
                    updated["revision"] = number(book["revision"] + 1)
                    await self._apply(book, updated, modes, expected_mode=mode)
        except (ApiError, PanelError, allowances.RefreshRequired, OSError, TypeError):
            _LOGGER.debug("Herald left the current Quick Controls panel active")

    async def cancel_request(self):
        if not self.managed:
            return
        try:
            state = await self._read()
            if state["publisher"] == "self" and state["pending"]:
                await self._wire("DELETE", "panels/select", {"revision": state["revision"]})
        except PanelError:
            pass

    async def stop(self):
        try:
            async with asyncio.timeout(3), self.qc._apply_lock:
                await self.cancel_request()
        except TimeoutError:
            pass
        finally:
            self._stopped = True

    async def reconnect(self):
        if self.managed:
            try:
                await allowances.checked(self.box, live=True)
            except allowances.RefreshRequired:
                self.qc.suspend_limits()
                return
            async with self.qc._apply_lock:
                await self.cancel_request()
            await self.qc.async_reload()
            self._mode = (self.box.data or {}).get("viewing_mode")
