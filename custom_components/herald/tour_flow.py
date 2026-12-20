"""Home Assistant options flow steps for saved named camera tours."""

from __future__ import annotations

from collections.abc import Mapping
from copy import deepcopy
import math
import re

import voluptuous as vol
import yaml
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers import device_registry as dr, selector, translation

from . import allowances, pro
from .const import DOMAIN, SPEAKERS
from .tour_catalog import (
    DEFAULT_INTERVAL,
    DEFAULT_WALL_MAX,
    MAX_FEEDS,
    MAX_INTERVAL,
    MAX_TOURS,
    MAX_WALL_MAX,
    MIN_INTERVAL,
    MIN_WALL_MAX,
    MODES,
    PRELOADS,
    STARTS,
    TOUR_ACTIONS,
    TourError,
    looks_sensitive,
    normalize_tour_name,
    suggest_tour_id,
    tour_error_key,
    valid_camera_entity,
    valid_tour_id,
    validate,
    validate_item,
)

STARTER_TOUR_ID = "watch_three"
STARTER_INTERVAL = 15
STARTER_MODE = "rotate"
STARTER_PRELOAD = "next"
STARTER_START = "minimized"


def _escape_markdown(text: str) -> str:
    clean = " ".join(str(text).splitlines())
    return re.sub(r"([\\`*_<>\[\]])", r"\\\1", clean)


def _parse_whole_int(value: object, low: int, high: int) -> int | None:
    if type(value) is int:
        parsed = value
    elif isinstance(value, float) and math.isfinite(value) and value.is_integer():
        parsed = int(value)
    else:
        return None
    if low <= parsed <= high:
        return parsed
    return None


def _find_tour(items: list[dict], tour_id: str | None) -> dict | None:
    if not isinstance(tour_id, str) or not tour_id:
        return None
    for item in items:
        if item["id"] == tour_id:
            return item
    return None


def _tour_option_label(item: Mapping) -> str:
    clean_name = " ".join(str(item["name"]).splitlines())
    return f"{clean_name} ({item['id']})"


def _format_tour_inline(item: Mapping) -> str:
    return f"**{_escape_markdown(item['name'])}** (`{item['id']}`)"


def _format_tour_yaml(
    tour_id: str, action: str, device_id: str | None, text: Mapping[str, str]
) -> str:
    if not device_id:
        return text["yaml_target_missing"].format(tour_id=tour_id)
    doc = {
        "action": "herald.run_camera_tour",
        "target": {"device_id": device_id},
        "data": {"tour_id": tour_id, "action": action},
    }
    body = yaml.safe_dump(doc, sort_keys=False, allow_unicode=True, width=256)
    return f"```yaml\n{body}```"


class TourOptionsMixin:
    """Mixin adding Home Assistant-owned camera tour management to SpeakerOptions."""

    def _tour_manager(self):
        """Return the TV tour manager only on supported paired TVs with tours_v1."""
        if self.config_entry.unique_id == SPEAKERS:
            return None
        box = getattr(self.config_entry, "runtime_data", None)
        data = getattr(box, "data", None)
        if not isinstance(data, dict) or data.get("tours_v1") is not True:
            return None
        manager = getattr(box, "tours", None)
        if manager is None or getattr(manager, "supported", False) is not True:
            return None
        return manager

    def _tour_is_guest(self, manager=None) -> bool:
        box = getattr(self.config_entry, "runtime_data", None)
        data = getattr(box, "data", None)
        return bool(getattr(manager, "guest", False)) or (
            isinstance(data, dict) and data.get("viewing_mode") == "guest"
        )

    def _tour_tv_offline(self) -> bool:
        box = getattr(self.config_entry, "runtime_data", None)
        return box is not None and getattr(box, "last_update_success", True) is False

    def _tour_device_id(self) -> str | None:
        """Resolve this TV's explicit Home Assistant device ID without guessing."""
        box = getattr(self.config_entry, "runtime_data", None)
        boxes = self.hass.data.get(DOMAIN, {}).get("boxes")
        device_id = getattr(box, "device_id", None)
        if (
            isinstance(device_id, str)
            and device_id
            and isinstance(boxes, dict)
            and boxes.get(device_id) is box
        ):
            return device_id
        registry = dr.async_get(self.hass)
        device = registry.async_get_device(
            identifiers={(DOMAIN, self.config_entry.unique_id)}
        )
        if device is not None and self.config_entry.entry_id in device.config_entries:
            return device.id
        return None

    async def _tour_actor_allowed(self) -> bool:
        user_id = self.context.get("user_id")
        if not user_id:
            return True
        user = await self.hass.auth.async_get_user(user_id)
        return bool(user and user.is_active and user.is_admin)

    async def _ensure_tour_allowances(self) -> bool:
        """Return False only when advertised allowances_v1 remains damaged after refresh."""
        box = getattr(self.config_entry, "runtime_data", None)
        data = getattr(box, "data", None)
        if not isinstance(data, dict) or "allowances_v1" not in data:
            return True
        try:
            allowances.resolve(data)
            return True
        except allowances.RefreshRequired:
            pass
        try:
            await allowances.checked(box)
        except allowances.RefreshRequired:
            return False
        return True

    def _tour_free_baseline(self) -> str | None:
        box = getattr(self.config_entry, "runtime_data", None)
        data = getattr(box, "data", None)
        if not isinstance(data, dict) or "allowances_v1" not in data:
            return None
        try:
            return allowances.resolve(data).baseline
        except allowances.RefreshRequired:
            return None

    async def _tour_text(self) -> dict[str, str]:
        """Resolve localized camera tour UI fragments with HA's English fallback."""
        language = (self.context.get("language") or self.hass.config.language).split(
            "-"
        )[0]
        catalog = await translation.async_get_translations(
            self.hass, language, "common", [DOMAIN]
        )
        prefix = f"component.{DOMAIN}.common.tour_"
        return {
            key[len(prefix) :]: value
            for key, value in catalog.items()
            if key.startswith(prefix)
        }

    def _clear_tour_draft(self) -> None:
        self._tour_snapshot = None
        self._tour_revision = None
        self._tour_edit_id = None
        self._tour_reorder_id = None
        self._tour_delete_id = None
        self._tour_yaml_selection = None

    def _load_tour_draft(self, manager, user_input) -> tuple[dict, int]:
        if (
            user_input is None
            or getattr(self, "_tour_snapshot", None) is None
            or getattr(self, "_tour_revision", None) is None
        ):
            book = validate(manager.snapshot())
            self._tour_snapshot = book
            self._tour_revision = book["revision"]
        return self._tour_snapshot, self._tour_revision

    def _show_tours_guest(self, error_key: str | None = None):
        """Scrub all tour state and render a privacy-safe Guest notice."""
        self._clear_tour_draft()
        errors = {"base": error_key} if error_key else {}
        return self.async_show_form(
            step_id="tours_guest",
            data_schema=vol.Schema({}),
            description_placeholders={"tv": self._menu_name()},
            errors=errors,
        )

    def _show_tours_unavailable(self, error_key: str):
        self._clear_tour_draft()
        return self.async_show_form(
            step_id="tours_unavailable",
            data_schema=vol.Schema({}),
            description_placeholders={"tv": self._menu_name()},
            errors={"base": error_key},
        )

    async def _tour_guard(self, user_input, *, require_paid: bool = True):
        manager = self._tour_manager()
        if manager is None:
            return None, None, self._show_tours_unavailable("tour_unavailable")
        if not await self._tour_actor_allowed():
            return None, None, self._show_tours_unavailable("tour_denied")
        if not await self._ensure_tour_allowances():
            return None, None, self._show_tours_unavailable("refresh_tv")
        if self._tour_is_guest(manager):
            return (
                None,
                None,
                self._show_tours_guest(
                    "tour_denied" if user_input is not None else None
                ),
            )
        if require_paid and not bool(getattr(manager, "paid", False)):
            if user_input is None:
                try:
                    book = validate(manager.snapshot())
                except HomeAssistantError as exc:
                    return (
                        None,
                        None,
                        self._show_tours_unavailable(tour_error_key(exc)),
                    )
                return None, None, await self._show_tours_free(book)
            return manager, "tour_locked", None
        return manager, None, None

    def _missing_cameras(self, feeds: list[str]) -> list[str]:
        return [feed for feed in feeds if self.hass.states.get(feed) is None]

    def _format_tour_line(self, item: Mapping, text: Mapping[str, str]) -> str:
        count = len(item["feeds"])
        count_text = (
            text["camera_one"]
            if count == 1
            else text["camera_many"].format(count=count)
        )
        if item["mode"] == "wall":
            mode_text = text["wall_size"].format(
                max=item.get("max", DEFAULT_WALL_MAX)
            )
        else:
            mode_text = text["mode_rotate"]
        interval_text = text["interval_short"].format(seconds=item["interval"])
        preload_text = text[f"preload_label_{item['preload']}"]
        start_text = text[f"start_label_{item['start']}"]
        line = (
            f"- {_format_tour_inline(item)} · {mode_text} · {count_text} · "
            f"{interval_text} · {preload_text} · {start_text}"
        )
        missing = self._missing_cameras(item["feeds"])
        if missing:
            missing_list = ", ".join(f"`{entity}`" for entity in missing)
            line += "\n  " + text["missing_cameras"].format(cameras=missing_list)
        return line

    def _build_tours_overview(
        self,
        book: dict,
        text: Mapping[str, str],
        *,
        offline: bool,
        notice: str | None = None,
    ) -> str:
        lines: list[str] = []
        if notice:
            notice_text = text.get(f"notice_{notice}")
            if notice_text:
                lines.append(notice_text)
        if offline:
            lines.append(text["status_offline"])
        items = book["items"]
        if items:
            item_lines = [
                text["list_heading"].format(count=len(items), limit=MAX_TOURS)
            ]
            for item in items:
                item_lines.append(self._format_tour_line(item, text))
            item_lines.append(text["automation_hint"])
            if len(items) >= MAX_TOURS:
                item_lines.append(text["limit_reached"].format(limit=MAX_TOURS))
            lines.append("\n".join(item_lines))
        else:
            lines.append(text["empty"])
        return "\n\n".join(lines)

    async def _show_tours_free(self, book: dict, *, notice: str | None = None):
        self._clear_tour_draft()
        text = await self._tour_text()
        pro_text = await self._pro_text()
        box = getattr(self.config_entry, "runtime_data", None)
        is_play = (
            isinstance(getattr(box, "data", None), dict)
            and box.data.get("edition") == "play"
        )
        if is_play:
            pro_hint = pro_text["play"]
        else:
            purchase = pro_text["purchase"].format(
                url=f"{pro.PRO_BASE_URL}/activate?mode=ha&ref=ha_tours"
            )
            pro_hint = pro_text["import_web"].format(purchase=purchase)

        items = book["items"]
        lines: list[str] = []
        if notice:
            notice_text = text.get(f"notice_{notice}")
            if notice_text:
                lines.append(notice_text)
        if self._tour_tv_offline():
            lines.append(text["status_offline"])
        if items:
            lines.append(text["free_expired"].format(count=len(items)))
            item_lines = [
                text["list_heading"].format(count=len(items), limit=MAX_TOURS)
            ]
            for item in items:
                item_lines.append(self._format_tour_line(item, text))
            lines.append("\n".join(item_lines))
            menu = ["tours_delete", "tours_yaml", "pro", "init"]
        else:
            baseline = self._tour_free_baseline()
            if baseline == "existing":
                lines.append(text["free_existing"])
            else:
                lines.append(text["free_current"])
            lines.append(text["free_preview"])
            menu = ["pro", "init"]

        return self.async_show_menu(
            step_id="tours_free",
            menu_options=menu,
            description_placeholders={
                "tv": self._menu_name(),
                "summary": "\n\n".join(lines),
                "pro_hint": pro_hint,
            },
        )

    def _tour_form_schema(
        self,
        text: Mapping[str, str],
        *,
        include_id: bool,
        defaults: Mapping,
    ) -> vol.Schema:
        mode_options = [
            selector.SelectOptionDict(
                value="rotate", label=text["mode_option_rotate"]
            ),
            selector.SelectOptionDict(value="wall", label=text["mode_option_wall"]),
        ]
        preload_options = [
            selector.SelectOptionDict(value="next", label=text["preload_next"]),
            selector.SelectOptionDict(value="all", label=text["preload_all"]),
            selector.SelectOptionDict(
                value="on_demand", label=text["preload_on_demand"]
            ),
        ]
        start_options = [
            selector.SelectOptionDict(
                value="minimized", label=text["start_minimized"]
            ),
            selector.SelectOptionDict(
                value="expanded", label=text["start_expanded"]
            ),
        ]
        fields: dict = {
            vol.Required("name"): selector.TextSelector({"type": "text"}),
        }
        if include_id:
            fields[vol.Optional("tour_id")] = selector.TextSelector({"type": "text"})
        fields[vol.Required("feeds")] = selector.EntitySelector(
            selector.EntitySelectorConfig(domain="camera", multiple=True)
        )
        fields[
            vol.Required("mode", default=defaults.get("mode", "rotate"))
        ] = selector.SelectSelector(
            selector.SelectSelectorConfig(
                options=mode_options,
                mode=selector.SelectSelectorMode.DROPDOWN,
            )
        )
        fields[
            vol.Required(
                "interval", default=defaults.get("interval", DEFAULT_INTERVAL)
            )
        ] = selector.NumberSelector(
            selector.NumberSelectorConfig(
                min=MIN_INTERVAL,
                max=MAX_INTERVAL,
                step=1,
                unit_of_measurement="s",
                mode=selector.NumberSelectorMode.BOX,
            )
        )
        fields[
            vol.Optional("max", default=defaults.get("max", DEFAULT_WALL_MAX))
        ] = selector.NumberSelector(
            selector.NumberSelectorConfig(
                min=MIN_WALL_MAX,
                max=MAX_WALL_MAX,
                step=1,
                mode=selector.NumberSelectorMode.BOX,
            )
        )
        fields[
            vol.Required("preload", default=defaults.get("preload", "next"))
        ] = selector.SelectSelector(
            selector.SelectSelectorConfig(
                options=preload_options,
                mode=selector.SelectSelectorMode.DROPDOWN,
            )
        )
        fields[
            vol.Required("start", default=defaults.get("start", "minimized"))
        ] = selector.SelectSelector(
            selector.SelectSelectorConfig(
                options=start_options,
                mode=selector.SelectSelectorMode.DROPDOWN,
            )
        )
        return vol.Schema(fields)

    def _parse_tour_form(
        self,
        user_input: Mapping,
        *,
        existing_tour: Mapping | None,
        taken_ids: set[str],
        include_id: bool,
    ) -> tuple[dict | None, dict[str, str]]:
        errors: dict[str, str] = {}
        name = ""
        try:
            name = normalize_tour_name(user_input.get("name"))
        except TourError:
            errors["name"] = "tour_invalid"

        tour_id = ""
        if include_id:
            raw_id = user_input.get("tour_id")
            id_str = raw_id.strip() if isinstance(raw_id, str) else ""
            if id_str:
                if not valid_tour_id(id_str):
                    errors["tour_id"] = "tour_invalid"
                elif id_str in taken_ids:
                    errors["tour_id"] = "tour_conflict"
                else:
                    tour_id = id_str
            elif not errors.get("name"):
                tour_id = suggest_tour_id(name, taken_ids)
        elif existing_tour is not None:
            tour_id = existing_tour["id"]

        raw_feeds = user_input.get("feeds")
        feeds: list[str] = []
        if (
            not isinstance(raw_feeds, list)
            or len(raw_feeds) < 1
            or len(raw_feeds) > MAX_FEEDS
        ):
            errors["feeds"] = "tour_invalid"
        elif any(not valid_camera_entity(feed) for feed in raw_feeds):
            errors["feeds"] = "tour_invalid"
        elif len(set(raw_feeds)) != len(raw_feeds):
            errors["feeds"] = "tour_duplicate_camera"
        else:
            feeds = list(raw_feeds)
            feeds_changed = (
                existing_tour is None or feeds != existing_tour["feeds"]
            )
            if feeds_changed and any(
                self.hass.states.get(feed) is None for feed in feeds
            ):
                errors["feeds"] = "tour_camera_missing"

        mode = user_input.get("mode")
        if not isinstance(mode, str) or mode not in MODES:
            errors["mode"] = "tour_invalid"

        interval = _parse_whole_int(
            user_input.get("interval"), MIN_INTERVAL, MAX_INTERVAL
        )
        if interval is None:
            errors["interval"] = "tour_invalid"

        preload = user_input.get("preload")
        if not isinstance(preload, str) or preload not in PRELOADS:
            errors["preload"] = "tour_invalid"
        elif mode == "wall" and preload != "on_demand":
            errors["preload"] = "tour_wall_preload"

        wall_max: int | None = None
        if mode == "wall":
            raw_max = user_input.get("max")
            if raw_max is None or raw_max == "":
                wall_max = DEFAULT_WALL_MAX
            else:
                wall_max = _parse_whole_int(raw_max, MIN_WALL_MAX, MAX_WALL_MAX)
                if wall_max is None:
                    errors["max"] = "tour_invalid"

        start = user_input.get("start")
        if not isinstance(start, str) or start not in STARTS:
            errors["start"] = "tour_invalid"

        if errors:
            return None, errors

        candidate: dict = {
            "id": tour_id,
            "name": name,
            "mode": mode,
            "feeds": feeds,
            "interval": interval,
            "preload": preload,
            "start": start,
        }
        if wall_max is not None:
            candidate["max"] = wall_max
        try:
            return validate_item(candidate), {}
        except TourError as exc:
            return None, {"base": tour_error_key(exc)}

    def _safe_suggested_tour_form(
        self, user_input: Mapping, *, include_id: bool
    ) -> dict:
        suggested: dict = {}
        name_val = user_input.get("name")
        if isinstance(name_val, str) and name_val and not looks_sensitive(name_val):
            suggested["name"] = name_val
        if include_id:
            id_val = user_input.get("tour_id")
            if isinstance(id_val, str) and id_val and not looks_sensitive(id_val):
                suggested["tour_id"] = id_val
        raw_feeds = user_input.get("feeds")
        if isinstance(raw_feeds, list):
            safe_feeds = [feed for feed in raw_feeds if valid_camera_entity(feed)]
            if safe_feeds:
                suggested["feeds"] = safe_feeds
        mode_val = user_input.get("mode")
        if isinstance(mode_val, str) and mode_val in MODES:
            suggested["mode"] = mode_val
        interval_val = _parse_whole_int(
            user_input.get("interval"), MIN_INTERVAL, MAX_INTERVAL
        )
        if interval_val is not None:
            suggested["interval"] = interval_val
        max_val = _parse_whole_int(
            user_input.get("max"), MIN_WALL_MAX, MAX_WALL_MAX
        )
        if max_val is not None:
            suggested["max"] = max_val
        preload_val = user_input.get("preload")
        if isinstance(preload_val, str) and preload_val in PRELOADS:
            suggested["preload"] = preload_val
        start_val = user_input.get("start")
        if isinstance(start_val, str) and start_val in STARTS:
            suggested["start"] = start_val
        return suggested

    async def async_step_tours_free(self, user_input=None):
        return await self.async_step_camera_tours()

    async def async_step_tours_guest(self, user_input=None):
        self._clear_tour_draft()
        return await self.async_step_init()

    async def async_step_tours_unavailable(self, user_input=None):
        self._clear_tour_draft()
        return await self.async_step_init()

    async def async_step_camera_tours(
        self, user_input=None, *, book=None, notice: str | None = None
    ):
        self._clear_tour_draft()
        manager = self._tour_manager()
        if manager is None:
            return self._show_tours_unavailable("tour_unavailable")
        if not await self._tour_actor_allowed():
            return self._show_tours_unavailable("tour_denied")
        if not await self._ensure_tour_allowances():
            return self._show_tours_unavailable("refresh_tv")
        if self._tour_is_guest(manager):
            return self._show_tours_guest()
        try:
            current = (
                validate(book) if book is not None else validate(manager.snapshot())
            )
        except HomeAssistantError as exc:
            return self._show_tours_unavailable(tour_error_key(exc))
        if not bool(getattr(manager, "paid", False)):
            return await self._show_tours_free(current, notice=notice)

        text = await self._tour_text()
        items = current["items"]
        menu: list[str] = []
        if len(items) < MAX_TOURS:
            menu.append("tours_create")
            menu.append("tours_starter")
        if items:
            menu.append("tours_edit")
            if any(len(item["feeds"]) >= 2 for item in items):
                menu.append("tours_reorder")
        if items and len(items) < MAX_TOURS:
            menu.append("tours_duplicate")
        if items:
            menu.append("tours_yaml")
            menu.append("tours_delete")
        menu.append("init")

        return self.async_show_menu(
            step_id="camera_tours",
            menu_options=menu,
            description_placeholders={
                "summary": self._build_tours_overview(
                    current,
                    text,
                    offline=self._tour_tv_offline(),
                    notice=notice,
                )
            },
        )

    async def _create_tour_step(self, step_id: str, user_input=None, *, starter: bool):
        manager, gate_error, early = await self._tour_guard(
            user_input, require_paid=True
        )
        if early is not None:
            return early
        try:
            snapshot, revision = self._load_tour_draft(manager, user_input)
        except HomeAssistantError as exc:
            return self._show_tours_unavailable(tour_error_key(exc))

        errors: dict[str, str] = {}
        if user_input is not None:
            if gate_error:
                errors["base"] = gate_error
            elif len(snapshot["items"]) >= MAX_TOURS:
                errors["base"] = "tour_conflict"
            else:
                taken = {item["id"] for item in snapshot["items"]}
                item, form_errors = self._parse_tour_form(
                    user_input,
                    existing_tour=None,
                    taken_ids=taken,
                    include_id=True,
                )
                errors.update(form_errors)
                if not errors and item is not None:
                    next_items = [*deepcopy(snapshot["items"]), item]
                    try:
                        validated = validate(
                            {
                                "v": 1,
                                "revision": revision,
                                "items": next_items,
                            }
                        )
                        fresh = await manager.save(revision, validated["items"])
                        fresh_book = validate(fresh)
                    except HomeAssistantError as exc:
                        if self._tour_is_guest(manager):
                            return self._show_tours_guest("tour_denied")
                        # Preserve displayed revision and user draft without silent rebase.
                        errors["base"] = tour_error_key(exc)
                    else:
                        self._clear_tour_draft()
                        return await self.async_step_camera_tours(
                            book=fresh_book, notice="created"
                        )

        text = await self._tour_text()
        taken = {item["id"] for item in snapshot["items"]}
        defaults = {
            "mode": STARTER_MODE if starter else "rotate",
            "interval": STARTER_INTERVAL if starter else DEFAULT_INTERVAL,
            "max": DEFAULT_WALL_MAX,
            "preload": STARTER_PRELOAD if starter else "next",
            "start": STARTER_START if starter else "minimized",
        }
        schema = self._tour_form_schema(text, include_id=True, defaults=defaults)
        if user_input is not None:
            suggested = self._safe_suggested_tour_form(user_input, include_id=True)
        elif starter:
            suggested_id = (
                STARTER_TOUR_ID
                if STARTER_TOUR_ID not in taken
                else suggest_tour_id(STARTER_TOUR_ID, taken)
            )
            suggested = {
                "name": text["starter_name"],
                "tour_id": suggested_id,
                "mode": STARTER_MODE,
                "interval": STARTER_INTERVAL,
                "preload": STARTER_PRELOAD,
                "start": STARTER_START,
            }
        else:
            suggested = {}

        return self.async_show_form(
            step_id=step_id,
            data_schema=self.add_suggested_values_to_schema(schema, suggested),
            description_placeholders={"tv": self._menu_name()},
            errors=errors,
        )

    async def async_step_tours_create(self, user_input=None):
        return await self._create_tour_step("tours_create", user_input, starter=False)

    async def async_step_tours_starter(self, user_input=None):
        return await self._create_tour_step("tours_starter", user_input, starter=True)

    async def async_step_tours_edit(self, user_input=None):
        manager, gate_error, early = await self._tour_guard(
            user_input, require_paid=True
        )
        if early is not None:
            return early
        try:
            snapshot, _revision = self._load_tour_draft(manager, user_input)
        except HomeAssistantError as exc:
            return self._show_tours_unavailable(tour_error_key(exc))
        items = snapshot["items"]
        if not items:
            return await self.async_step_camera_tours(book=snapshot)

        errors: dict[str, str] = {}
        if user_input is not None:
            if gate_error:
                errors["base"] = gate_error
            else:
                chosen_id = str(user_input.get("tour_id") or "").strip()
                if _find_tour(items, chosen_id) is None:
                    errors["tour_id"] = "tour_missing"
                else:
                    self._tour_edit_id = chosen_id
                    return await self.async_step_tours_edit_form()

        options = [
            selector.SelectOptionDict(
                value=item["id"], label=_tour_option_label(item)
            )
            for item in items
        ]
        schema = vol.Schema(
            {
                vol.Required("tour_id", default=items[0]["id"]): selector.SelectSelector(
                    selector.SelectSelectorConfig(
                        options=options,
                        mode=selector.SelectSelectorMode.DROPDOWN,
                    )
                )
            }
        )
        return self.async_show_form(
            step_id="tours_edit",
            data_schema=schema,
            description_placeholders={"tv": self._menu_name()},
            errors=errors,
        )

    async def async_step_tours_edit_form(self, user_input=None):
        manager, gate_error, early = await self._tour_guard(
            user_input, require_paid=True
        )
        if early is not None:
            return early
        snapshot = getattr(self, "_tour_snapshot", None)
        revision = getattr(self, "_tour_revision", None)
        edit_id = getattr(self, "_tour_edit_id", None)
        if snapshot is None or revision is None or not edit_id:
            return await self.async_step_tours_edit()
        existing = _find_tour(snapshot["items"], edit_id)
        if existing is None:
            self._clear_tour_draft()
            return await self.async_step_camera_tours()

        errors: dict[str, str] = {}
        if user_input is not None:
            if gate_error:
                errors["base"] = gate_error
            else:
                taken = {
                    item["id"] for item in snapshot["items"] if item["id"] != edit_id
                }
                updated, form_errors = self._parse_tour_form(
                    user_input,
                    existing_tour=existing,
                    taken_ids=taken,
                    include_id=False,
                )
                errors.update(form_errors)
                if not errors and updated is not None:
                    next_items = [
                        updated if item["id"] == edit_id else deepcopy(item)
                        for item in snapshot["items"]
                    ]
                    try:
                        validated = validate(
                            {
                                "v": 1,
                                "revision": revision,
                                "items": next_items,
                            }
                        )
                        fresh = await manager.save(revision, validated["items"])
                        fresh_book = validate(fresh)
                    except HomeAssistantError as exc:
                        if self._tour_is_guest(manager):
                            return self._show_tours_guest("tour_denied")
                        # Keep original displayed revision and draft intact on conflict/error.
                        errors["base"] = tour_error_key(exc)
                    else:
                        self._clear_tour_draft()
                        return await self.async_step_camera_tours(
                            book=fresh_book, notice="updated"
                        )

        text = await self._tour_text()
        defaults = {
            "mode": existing["mode"],
            "interval": existing["interval"],
            "max": existing.get("max", DEFAULT_WALL_MAX),
            "preload": existing["preload"],
            "start": existing["start"],
        }
        schema = self._tour_form_schema(text, include_id=False, defaults=defaults)
        if user_input is not None:
            suggested = self._safe_suggested_tour_form(user_input, include_id=False)
        else:
            suggested = {
                "name": existing["name"],
                "feeds": list(existing["feeds"]),
                "mode": existing["mode"],
                "interval": existing["interval"],
                "max": existing.get("max", DEFAULT_WALL_MAX),
                "preload": existing["preload"],
                "start": existing["start"],
            }

        missing = self._missing_cameras(existing["feeds"])
        details_lines: list[str] = []
        if missing:
            missing_list = ", ".join(f"`{entity}`" for entity in missing)
            details_lines.append(
                text["missing_cameras"].format(cameras=missing_list)
            )
        details_lines.append(text["edit_hint"])
        return self.async_show_form(
            step_id="tours_edit_form",
            data_schema=self.add_suggested_values_to_schema(schema, suggested),
            description_placeholders={
                "tv": self._menu_name(),
                "tour_id": existing["id"],
                "details": "\n\n".join(details_lines),
            },
            errors=errors,
        )

    async def async_step_tours_reorder(self, user_input=None):
        manager, gate_error, early = await self._tour_guard(
            user_input, require_paid=True
        )
        if early is not None:
            return early
        try:
            snapshot, _revision = self._load_tour_draft(manager, user_input)
        except HomeAssistantError as exc:
            return self._show_tours_unavailable(tour_error_key(exc))
        reorderable = [item for item in snapshot["items"] if len(item["feeds"]) >= 2]
        if not reorderable:
            return await self.async_step_camera_tours(book=snapshot)

        errors: dict[str, str] = {}
        if user_input is not None:
            if gate_error:
                errors["base"] = gate_error
            else:
                chosen_id = str(user_input.get("tour_id") or "").strip()
                if _find_tour(reorderable, chosen_id) is None:
                    errors["tour_id"] = "tour_missing"
                else:
                    self._tour_reorder_id = chosen_id
                    return await self.async_step_tours_reorder_form()

        options = [
            selector.SelectOptionDict(
                value=item["id"], label=_tour_option_label(item)
            )
            for item in reorderable
        ]
        schema = vol.Schema(
            {
                vol.Required(
                    "tour_id", default=reorderable[0]["id"]
                ): selector.SelectSelector(
                    selector.SelectSelectorConfig(
                        options=options,
                        mode=selector.SelectSelectorMode.DROPDOWN,
                    )
                )
            }
        )
        return self.async_show_form(
            step_id="tours_reorder",
            data_schema=schema,
            description_placeholders={"tv": self._menu_name()},
            errors=errors,
        )

    async def async_step_tours_reorder_form(self, user_input=None):
        manager, gate_error, early = await self._tour_guard(
            user_input, require_paid=True
        )
        if early is not None:
            return early
        snapshot = getattr(self, "_tour_snapshot", None)
        revision = getattr(self, "_tour_revision", None)
        reorder_id = getattr(self, "_tour_reorder_id", None)
        if snapshot is None or revision is None or not reorder_id:
            return await self.async_step_tours_reorder()
        existing = _find_tour(snapshot["items"], reorder_id)
        if existing is None or len(existing["feeds"]) < 2:
            self._clear_tour_draft()
            return await self.async_step_camera_tours()

        original_feeds = list(existing["feeds"])
        allowed_feeds = set(original_feeds)
        slot_names = [f"camera_{idx}" for idx in range(1, len(original_feeds) + 1)]
        errors: dict[str, str] = {}

        if user_input is not None:
            if gate_error:
                errors["base"] = gate_error
            else:
                new_feeds: list[str] = []
                seen_slots: set[str] = set()
                for slot in slot_names:
                    choice = user_input.get(slot)
                    if not isinstance(choice, str) or choice not in allowed_feeds:
                        errors[slot] = "tour_invalid"
                    elif choice in seen_slots:
                        errors[slot] = "tour_duplicate_camera"
                    else:
                        seen_slots.add(choice)
                        new_feeds.append(choice)
                if not errors and len(new_feeds) == len(original_feeds):
                    if new_feeds == original_feeds:
                        self._clear_tour_draft()
                        return await self.async_step_camera_tours(book=snapshot)
                    updated = {**deepcopy(existing), "feeds": new_feeds}
                    next_items = [
                        updated if item["id"] == reorder_id else deepcopy(item)
                        for item in snapshot["items"]
                    ]
                    try:
                        validated = validate(
                            {
                                "v": 1,
                                "revision": revision,
                                "items": next_items,
                            }
                        )
                        fresh = await manager.save(revision, validated["items"])
                        fresh_book = validate(fresh)
                    except HomeAssistantError as exc:
                        if self._tour_is_guest(manager):
                            return self._show_tours_guest("tour_denied")
                        errors["base"] = tour_error_key(exc)
                    else:
                        self._clear_tour_draft()
                        return await self.async_step_camera_tours(
                            book=fresh_book, notice="reordered"
                        )

        text = await self._tour_text()
        unavailable_tag = text["unavailable_tag"]
        options = []
        for feed in original_feeds:
            state = self.hass.states.get(feed)
            if state is not None and state.name:
                label = f"{state.name} ({feed})"
            elif state is None:
                label = f"{feed} · {unavailable_tag}"
            else:
                label = feed
            options.append(selector.SelectOptionDict(value=feed, label=label))

        dropdown = selector.SelectSelector(
            selector.SelectSelectorConfig(
                options=options,
                mode=selector.SelectSelectorMode.DROPDOWN,
            )
        )
        fields = {
            vol.Required(slot, default=feed): dropdown
            for slot, feed in zip(slot_names, original_feeds, strict=True)
        }
        suggested: dict[str, str] = {}
        if user_input is not None:
            for slot in slot_names:
                val = user_input.get(slot)
                if isinstance(val, str) and val in allowed_feeds:
                    suggested[slot] = val

        return self.async_show_form(
            step_id="tours_reorder_form",
            data_schema=self.add_suggested_values_to_schema(
                vol.Schema(fields), suggested
            ),
            description_placeholders={"tour": _format_tour_inline(existing)},
            errors=errors,
        )

    async def async_step_tours_duplicate(self, user_input=None):
        manager, gate_error, early = await self._tour_guard(
            user_input, require_paid=True
        )
        if early is not None:
            return early
        try:
            snapshot, revision = self._load_tour_draft(manager, user_input)
        except HomeAssistantError as exc:
            return self._show_tours_unavailable(tour_error_key(exc))
        items = snapshot["items"]
        if not items and user_input is None:
            return await self.async_step_camera_tours(book=snapshot)

        errors: dict[str, str] = {}
        if user_input is not None:
            if gate_error:
                errors["base"] = gate_error
            elif len(items) >= MAX_TOURS:
                errors["base"] = "tour_conflict"
            else:
                source_id = str(user_input.get("source") or "").strip()
                source = _find_tour(items, source_id)
                if source is None:
                    errors["source"] = "tour_missing"
                elif any(self.hass.states.get(f) is None for f in source["feeds"]):
                    errors["source"] = "tour_camera_missing"

                name = ""
                try:
                    name = normalize_tour_name(user_input.get("name"))
                except TourError:
                    errors["name"] = "tour_invalid"

                taken = {item["id"] for item in items}
                raw_id = user_input.get("tour_id")
                id_str = raw_id.strip() if isinstance(raw_id, str) else ""
                tour_id = ""
                if id_str:
                    if not valid_tour_id(id_str):
                        errors["tour_id"] = "tour_invalid"
                    elif id_str in taken:
                        errors["tour_id"] = "tour_conflict"
                    else:
                        tour_id = id_str
                elif not errors.get("name"):
                    tour_id = suggest_tour_id(name, taken)

                if not errors and source is not None:
                    copied = {**deepcopy(source), "id": tour_id, "name": name}
                    next_items = [*deepcopy(items), copied]
                    try:
                        validated = validate(
                            {
                                "v": 1,
                                "revision": revision,
                                "items": next_items,
                            }
                        )
                        fresh = await manager.save(revision, validated["items"])
                        fresh_book = validate(fresh)
                    except HomeAssistantError as exc:
                        if self._tour_is_guest(manager):
                            return self._show_tours_guest("tour_denied")
                        errors["base"] = tour_error_key(exc)
                    else:
                        self._clear_tour_draft()
                        return await self.async_step_camera_tours(
                            book=fresh_book, notice="duplicated"
                        )

        options = [
            selector.SelectOptionDict(
                value=item["id"], label=_tour_option_label(item)
            )
            for item in items
        ]
        valid_ids = {item["id"] for item in items}
        default_source = items[0]["id"] if items else ""
        schema = vol.Schema(
            {
                vol.Required("source", default=default_source): selector.SelectSelector(
                    selector.SelectSelectorConfig(
                        options=options,
                        mode=selector.SelectSelectorMode.DROPDOWN,
                    )
                ),
                vol.Required("name"): selector.TextSelector({"type": "text"}),
                vol.Optional("tour_id"): selector.TextSelector({"type": "text"}),
            }
        )
        suggested: dict[str, str] = {}
        if user_input is not None:
            src_val = str(user_input.get("source") or "")
            if src_val in valid_ids:
                suggested["source"] = src_val
            name_val = str(user_input.get("name") or "")
            id_val = str(user_input.get("tour_id") or "")
            if name_val and not looks_sensitive(name_val):
                suggested["name"] = name_val
            if id_val and not looks_sensitive(id_val):
                suggested["tour_id"] = id_val

        return self.async_show_form(
            step_id="tours_duplicate",
            data_schema=self.add_suggested_values_to_schema(schema, suggested),
            description_placeholders={"tv": self._menu_name()},
            errors=errors,
        )

    async def async_step_tours_delete(self, user_input=None):
        # Pure deletion is allowed both on Pro and after Pro expiry.
        manager, _gate_error, early = await self._tour_guard(
            user_input, require_paid=False
        )
        if early is not None:
            return early
        try:
            snapshot, _revision = self._load_tour_draft(manager, user_input)
        except HomeAssistantError as exc:
            return self._show_tours_unavailable(tour_error_key(exc))
        items = snapshot["items"]
        if not items:
            return await self.async_step_camera_tours(book=snapshot)

        errors: dict[str, str] = {}
        if user_input is not None:
            chosen_id = str(user_input.get("tour_id") or "").strip()
            if _find_tour(items, chosen_id) is None:
                errors["tour_id"] = "tour_missing"
            else:
                self._tour_delete_id = chosen_id
                return await self.async_step_tours_delete_confirm()

        options = [
            selector.SelectOptionDict(
                value=item["id"], label=_tour_option_label(item)
            )
            for item in items
        ]
        schema = vol.Schema(
            {
                vol.Required("tour_id", default=items[0]["id"]): selector.SelectSelector(
                    selector.SelectSelectorConfig(
                        options=options,
                        mode=selector.SelectSelectorMode.DROPDOWN,
                    )
                )
            }
        )
        return self.async_show_form(
            step_id="tours_delete",
            data_schema=schema,
            description_placeholders={"tv": self._menu_name()},
            errors=errors,
        )

    async def async_step_tours_delete_confirm(self, user_input=None):
        # Pure deletion stays available after Pro expiry.
        manager, _gate_error, early = await self._tour_guard(
            user_input, require_paid=False
        )
        if early is not None:
            return early
        snapshot = getattr(self, "_tour_snapshot", None)
        revision = getattr(self, "_tour_revision", None)
        delete_id = getattr(self, "_tour_delete_id", None)
        if snapshot is None or revision is None or not delete_id:
            return await self.async_step_tours_delete()
        target = _find_tour(snapshot["items"], delete_id)
        if target is None:
            self._clear_tour_draft()
            return await self.async_step_camera_tours()

        errors: dict[str, str] = {}
        if user_input is not None:
            if not user_input.get("confirm"):
                errors["confirm"] = "tour_confirm"
            else:
                remaining = [
                    deepcopy(item)
                    for item in snapshot["items"]
                    if item["id"] != delete_id
                ]
                try:
                    validated = validate(
                        {
                            "v": 1,
                            "revision": revision,
                            "items": remaining,
                        }
                    )
                    fresh = await manager.save(revision, validated["items"])
                    fresh_book = validate(fresh)
                except HomeAssistantError as exc:
                    if self._tour_is_guest(manager):
                        return self._show_tours_guest("tour_denied")
                    errors["base"] = tour_error_key(exc)
                else:
                    self._clear_tour_draft()
                    return await self.async_step_camera_tours(
                        book=fresh_book, notice="deleted"
                    )

        schema = vol.Schema(
            {vol.Required("confirm", default=False): selector.BooleanSelector()}
        )
        return self.async_show_form(
            step_id="tours_delete_confirm",
            data_schema=schema,
            description_placeholders={
                "tv": self._menu_name(),
                "tour": _format_tour_inline(target),
                "tour_id": target["id"],
            },
            errors=errors,
        )

    async def async_step_tours_yaml(self, user_input=None):
        manager, _gate_error, early = await self._tour_guard(
            user_input, require_paid=False
        )
        if early is not None:
            return early
        try:
            snapshot, _revision = self._load_tour_draft(manager, user_input)
        except HomeAssistantError as exc:
            return self._show_tours_unavailable(tour_error_key(exc))
        items = snapshot["items"]
        if not items:
            return await self.async_step_camera_tours(book=snapshot)

        errors: dict[str, str] = {}
        if user_input is not None:
            chosen_id = str(user_input.get("tour_id") or "").strip()
            chosen_action = str(user_input.get("action") or "start").strip()
            if _find_tour(items, chosen_id) is None:
                errors["tour_id"] = "tour_missing"
            if chosen_action not in TOUR_ACTIONS:
                errors["action"] = "tour_invalid"
            if not errors:
                self._tour_yaml_selection = (chosen_id, chosen_action)
                return await self.async_step_tours_yaml_show()

        text = await self._tour_text()
        tour_options = [
            selector.SelectOptionDict(
                value=item["id"], label=_tour_option_label(item)
            )
            for item in items
        ]
        action_options = [
            selector.SelectOptionDict(
                value=act, label=text[f"action_{act}"]
            )
            for act in TOUR_ACTIONS
        ]
        schema = vol.Schema(
            {
                vol.Required("tour_id", default=items[0]["id"]): selector.SelectSelector(
                    selector.SelectSelectorConfig(
                        options=tour_options,
                        mode=selector.SelectSelectorMode.DROPDOWN,
                    )
                ),
                vol.Required("action", default="start"): selector.SelectSelector(
                    selector.SelectSelectorConfig(
                        options=action_options,
                        mode=selector.SelectSelectorMode.DROPDOWN,
                    )
                ),
            }
        )
        return self.async_show_form(
            step_id="tours_yaml",
            data_schema=schema,
            description_placeholders={"tv": self._menu_name()},
            errors=errors,
        )

    async def async_step_tours_yaml_show(self, user_input=None):
        if user_input is not None:
            self._clear_tour_draft()
            return await self.async_step_camera_tours()
        manager, _gate_error, early = await self._tour_guard(
            None, require_paid=False
        )
        if early is not None:
            return early
        snapshot = getattr(self, "_tour_snapshot", None)
        selection = getattr(self, "_tour_yaml_selection", None)
        if snapshot is None or selection is None:
            return await self.async_step_tours_yaml()
        tour_id, action = selection
        target = _find_tour(snapshot["items"], tour_id)
        if target is None or action not in TOUR_ACTIONS:
            self._clear_tour_draft()
            return await self.async_step_camera_tours()

        text = await self._tour_text()
        device_id = self._tour_device_id()
        yaml_block = _format_tour_yaml(tour_id, action, device_id, text)
        return self.async_show_form(
            step_id="tours_yaml_show",
            data_schema=vol.Schema({}),
            description_placeholders={
                "tour": _format_tour_inline(target),
                "yaml": yaml_block,
            },
        )
