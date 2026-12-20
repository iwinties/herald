"""Home Assistant options flow steps for saved Quick Controls panels."""

from __future__ import annotations

from collections.abc import Mapping
import re
import unicodedata

import voluptuous as vol
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers import selector, translation

from . import allowances, pro
from .const import DOMAIN, SPEAKERS

MAX_PANELS = 8
PANEL_MODES = ("normal", "cinema", "gaming", "night")
UNLINK_MODE_VALUE = ".none"
PANEL_ERRORS = frozenset(
    {
        "panel_invalid",
        "panel_conflict",
        "panel_missing",
        "panel_locked",
        "panel_unavailable",
        "panel_unlinked",
        "panel_denied",
        "panel_busy",
    }
)
PANEL_ID_RE = re.compile(r"^[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}$")
_SENSITIVE_OR_URL_RE = re.compile(r"(?i)(?:://|\bwww\.|hrld1\.|\bbearer\s)")


def valid_panel_id(value: object) -> bool:
    """Return True when value matches the receiver 64-char resource key syntax."""
    return isinstance(value, str) and bool(PANEL_ID_RE.fullmatch(value))


def looks_sensitive(value: object) -> bool:
    """Return True when text looks like a URL or secret token."""
    return isinstance(value, str) and bool(_SENSITIVE_OR_URL_RE.search(value))


def valid_panel_name(value: object) -> bool:
    """Validate a trimmed panel name matching receiver 1-40 UTF-16 unit rules."""
    if not isinstance(value, str) or value != value.strip():
        return False
    utf16_units = len(value.encode("utf-16-le", "surrogatepass")) // 2
    if utf16_units < 1 or utf16_units > 40:
        return False
    if _SENSITIVE_OR_URL_RE.search(value):
        return False
    for ch in value:
        code = ord(ch)
        if (
            code < 32
            or 0x7F <= code <= 0x9F
            or code in (0x2028, 0x2029)
            or 0xD800 <= code <= 0xDFFF
            or ch in ("<", ">")
            or unicodedata.category(ch) == "Cc"
        ):
            return False
    return True


def suggest_panel_id(name: str, taken: set[str]) -> str:
    """Derive a valid, unused automation panel ID from a display name."""
    base = re.sub(r"[^a-z0-9_-]+", "_", name.lower().strip()).strip("._-")
    if not base or not re.match(r"^[a-z0-9_-]", base):
        base = "panel"
    base = base[:56]
    candidate = base
    suffix_num = 2
    while candidate in taken:
        suffix = f"_{suffix_num}"
        candidate = f"{base[: 64 - len(suffix)]}{suffix}"
        suffix_num += 1
    return candidate


def panel_error_key(exc: HomeAssistantError) -> str:
    """Extract a recognized panel translation key or fall back to panel_unavailable."""
    key = getattr(exc, "translation_key", None)
    if isinstance(key, str) and key in PANEL_ERRORS:
        return key
    return "panel_unavailable"


def _escape_markdown(text: str) -> str:
    clean = " ".join(str(text).splitlines())
    return re.sub(r"([\\`*_<>\[\]])", r"\\\1", clean)


def _decode_mode_choice(value: object) -> str:
    if not isinstance(value, str):
        return ""
    cleaned = value.strip()
    if not cleaned or cleaned == UNLINK_MODE_VALUE:
        return ""
    return cleaned


def normalize_summary(raw: object) -> dict:
    """Validate and copy a panel manager summary dict."""
    if not isinstance(raw, Mapping):
        raise HomeAssistantError(
            translation_domain=DOMAIN, translation_key="panel_unavailable"
        )
    revision = raw.get("revision")
    if type(revision) is not int or revision < 0:
        raise HomeAssistantError(
            translation_domain=DOMAIN, translation_key="panel_unavailable"
        )
    active = raw.get("active") if isinstance(raw.get("active"), str) else ""
    raw_items = raw.get("items")
    items: list[dict[str, str]] = []
    seen_ids: set[str] = set()
    if isinstance(raw_items, (list, tuple)):
        for row in raw_items:
            if not isinstance(row, Mapping):
                continue
            pid = row.get("id")
            if not isinstance(pid, str) or not pid or pid in seen_ids:
                continue
            seen_ids.add(pid)
            raw_name = row.get("name")
            name = raw_name if isinstance(raw_name, str) and raw_name.strip() else pid
            items.append({"id": pid, "name": name})
    raw_modes = raw.get("modes")
    modes: dict[str, str] = {}
    if isinstance(raw_modes, Mapping):
        for mode in PANEL_MODES:
            target = raw_modes.get(mode)
            if isinstance(target, str) and target:
                modes[mode] = target
    return {
        "revision": revision,
        "active": active,
        "items": items,
        "modes": modes,
        "pending": bool(raw.get("pending")),
        "linked": bool(raw.get("linked")),
    }


def _format_panel_inline(
    panel_id: str, items_by_id: Mapping[str, Mapping[str, str]], *, guest: bool
) -> str:
    if not panel_id:
        return "—"
    if guest:
        return f"`{panel_id}`"
    item = items_by_id.get(panel_id)
    if item is None:
        return f"`{panel_id}`"
    return f"**{_escape_markdown(item['name'])}** (`{panel_id}`)"


def _panel_option_label(
    item: Mapping[str, str],
    *,
    guest: bool,
    active_id: str | None = None,
    active_tag: str = "",
) -> str:
    pid = item["id"]
    if guest:
        base = pid
    else:
        clean_name = " ".join(str(item["name"]).splitlines())
        base = f"{clean_name} ({pid})"
    if active_id is not None and pid == active_id and active_tag:
        return f"{base} · {active_tag}"
    return base


class PanelOptionsMixin:
    """Mixin adding saved Quick Controls panel management steps to SpeakerOptions."""

    def _panel_manager(self):
        """Return the TV panel manager only when panels_v1 is advertised on a configured TV."""
        if self.config_entry.unique_id == SPEAKERS:
            return None
        box = getattr(self.config_entry, "runtime_data", None)
        data = getattr(box, "data", None)
        if not isinstance(data, dict) or data.get("panels_v1") is not True:
            return None
        qc = getattr(box, "quick_controls", None)
        return getattr(qc, "panels", None)

    def _panel_is_guest(self) -> bool:
        box = getattr(self.config_entry, "runtime_data", None)
        data = getattr(box, "data", None)
        return isinstance(data, dict) and data.get("viewing_mode") == "guest"

    def _panel_tv_offline(self) -> bool:
        box = getattr(self.config_entry, "runtime_data", None)
        return box is not None and getattr(box, "last_update_success", True) is False

    def _panel_access(self) -> str:
        """Return 'pro', 'free', or 'refresh' from receiver status and allowances."""
        box = getattr(self.config_entry, "runtime_data", None)
        data = getattr(box, "data", None)
        if not isinstance(data, dict):
            return "refresh"
        if "allowances_v1" in data:
            try:
                limits = allowances.resolve(data)
            except allowances.RefreshRequired:
                return "refresh"
            return "pro" if data.get("pro") is True and limits.panels > 1 else "free"
        return "pro" if pro.box_has_pro(box) else "free"

    async def _ensure_panel_access(self) -> str:
        box = getattr(self.config_entry, "runtime_data", None)
        access = self._panel_access()
        if access != "refresh":
            return access
        try:
            await allowances.checked(box)
        except allowances.RefreshRequired:
            return "refresh"
        return self._panel_access()

    async def _panel_text(self) -> dict[str, str]:
        """Resolve localized panel UI fragments with HA's English fallback."""
        language = (self.context.get("language") or self.hass.config.language).split("-")[0]
        catalog = await translation.async_get_translations(
            self.hass, language, "common", [DOMAIN]
        )
        prefix = f"component.{DOMAIN}.common.panel_"
        return {
            key[len(prefix) :]: value
            for key, value in catalog.items()
            if key.startswith(prefix)
        }

    def _clear_panel_draft(self) -> None:
        self._panel_revision = None
        self._panel_snapshot = None

    def _load_panel_draft(self, manager, user_input) -> tuple[dict, int]:
        if (
            user_input is None
            or getattr(self, "_panel_snapshot", None) is None
            or getattr(self, "_panel_revision", None) is None
        ):
            summary = normalize_summary(manager.describe())
            self._panel_snapshot = summary
            self._panel_revision = summary["revision"]
        return self._panel_snapshot, self._panel_revision

    def _refresh_panel_snapshot(self, manager) -> None:
        try:
            summary = normalize_summary(manager.describe())
        except HomeAssistantError:
            return
        self._panel_snapshot = summary
        self._panel_revision = summary["revision"]

    def _show_panels_unavailable(self, error_key: str):
        self._clear_panel_draft()
        return self.async_show_form(
            step_id="panels_unavailable",
            data_schema=vol.Schema({}),
            description_placeholders={"tv": self._menu_name()},
            errors={"base": error_key},
        )

    async def _panel_guard(self, user_input):
        manager = self._panel_manager()
        if manager is None:
            return None, None, self._show_panels_unavailable("panel_unavailable")
        access = await self._ensure_panel_access()
        if access == "refresh":
            return None, None, self._show_panels_unavailable("refresh_tv")
        if access != "pro":
            if user_input is None:
                try:
                    summary = normalize_summary(manager.describe())
                except HomeAssistantError as exc:
                    return None, None, self._show_panels_unavailable(panel_error_key(exc))
                return None, None, await self._show_panels_free(summary)
            return manager, "panel_locked", None
        return manager, None, None

    def _build_panels_overview(
        self,
        summary: dict,
        text: dict[str, str],
        *,
        guest: bool,
        offline: bool,
        notice: str | None = None,
    ) -> str:
        lines: list[str] = []
        if notice:
            notice_text = text.get(f"notice_{notice}")
            if notice_text:
                lines.append(notice_text)
        if guest:
            lines.append(text["guest_notice"])
        items = summary["items"]
        by_id = {item["id"]: item for item in items}
        active = summary["active"]
        if active:
            lines.append(
                text["active_line"].format(
                    panel=_format_panel_inline(active, by_id, guest=guest)
                )
            )
        status_lines: list[str] = []
        if offline:
            status_lines.append(text["status_offline"])
        if not summary["linked"]:
            status_lines.append(text["status_unlinked"])
        if summary["pending"]:
            status_lines.append(text["status_pending"])
        if not status_lines:
            status_lines.append(text["status_connected"])
        lines.extend(status_lines)

        if items:
            item_lines = [
                text["list_heading"].format(count=len(items), limit=MAX_PANELS)
            ]
            for item in items:
                label = _format_panel_inline(item["id"], by_id, guest=guest)
                if item["id"] == active:
                    label = f"{label} · {text['active_tag']}"
                item_lines.append(f"- {label}")
            item_lines.append(text["automation_hint"])
            if len(items) >= MAX_PANELS:
                item_lines.append(text["limit_reached"].format(limit=MAX_PANELS))
            lines.append("\n".join(item_lines))

        modes = summary["modes"]
        mode_lines = [text["modes_heading"]]
        for mode in PANEL_MODES:
            mode_label = text[f"mode_{mode}"]
            linked_id = modes.get(mode)
            target = (
                _format_panel_inline(linked_id, by_id, guest=guest)
                if linked_id
                else text["mode_none"]
            )
            mode_lines.append(f"- {mode_label} · {target}")
        lines.append("\n".join(mode_lines))
        return "\n\n".join(lines)

    async def _show_panels_free(self, summary: dict):
        self._clear_panel_draft()
        text = await self._panel_text()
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
                url=f"{pro.PRO_BASE_URL}/activate?mode=ha&ref=ha_panels"
            )
            pro_hint = pro_text["import_web"].format(purchase=purchase)
        guest = self._panel_is_guest()
        offline = self._panel_tv_offline()
        items = summary["items"]
        by_id = {item["id"]: item for item in items}
        lines: list[str] = []
        if guest:
            lines.append(text["guest_notice"])
        active = summary["active"]
        if active:
            lines.append(
                text["active_line"].format(
                    panel=_format_panel_inline(active, by_id, guest=guest)
                )
            )
        if offline:
            lines.append(text["status_offline"])
        elif summary["pending"]:
            lines.append(text["status_pending"])
        if len(items) > 1:
            lines.append(text["free_readonly"].format(count=len(items)))
        else:
            lines.append(text["free_unchanged"])
        return self.async_show_menu(
            step_id="panels_free",
            menu_options=["quick_controls", "pro", "init"],
            description_placeholders={
                "tv": self._menu_name(),
                "summary": "\n\n".join(lines),
                "pro_hint": pro_hint,
            },
        )

    async def async_step_panels_free(self, user_input=None):
        return await self.async_step_quick_controls_panels()

    async def async_step_panels_unavailable(self, user_input=None):
        return await self.async_step_init()

    async def async_step_quick_controls_panels(
        self, user_input=None, *, summary=None, notice: str | None = None
    ):
        self._clear_panel_draft()
        manager = self._panel_manager()
        if manager is None:
            return self._show_panels_unavailable("panel_unavailable")
        access = await self._ensure_panel_access()
        if access == "refresh":
            return self._show_panels_unavailable("refresh_tv")
        try:
            current = (
                normalize_summary(summary)
                if summary is not None
                else normalize_summary(manager.describe())
            )
        except HomeAssistantError as exc:
            return self._show_panels_unavailable(panel_error_key(exc))
        if access != "pro":
            return await self._show_panels_free(current)
        text = await self._panel_text()
        items = current["items"]
        active = current["active"]
        menu: list[str] = []
        if not current["linked"]:
            menu.append("panels_connect")
        if len(items) > 1:
            menu.append("panels_choose")
        if len(items) < MAX_PANELS:
            menu.append("panels_save_as")
            if items:
                menu.append("panels_duplicate")
        if items:
            menu.append("panels_rename")
        if len(items) > 1 and any(item["id"] != active for item in items):
            menu.append("panels_delete")
        if items:
            menu.append("panels_link_modes")
        menu.append("init")
        return self.async_show_menu(
            step_id="quick_controls_panels",
            menu_options=menu,
            description_placeholders={
                "summary": self._build_panels_overview(
                    current,
                    text,
                    guest=self._panel_is_guest(),
                    offline=self._panel_tv_offline(),
                    notice=notice,
                )
            },
        )

    async def async_step_panels_save_as(self, user_input=None):
        manager, gate_error, early = await self._panel_guard(user_input)
        if early is not None:
            return early
        try:
            snapshot, revision = self._load_panel_draft(manager, user_input)
        except HomeAssistantError as exc:
            return self._show_panels_unavailable(panel_error_key(exc))
        errors: dict[str, str] = {}
        if user_input is not None:
            if gate_error:
                errors["base"] = gate_error
            else:
                raw_name = str(user_input.get("name") or "").strip()
                raw_id = str(user_input.get("panel_id") or "").strip()
                if not valid_panel_name(raw_name):
                    errors["name"] = "panel_invalid"
                if raw_id:
                    if not valid_panel_id(raw_id):
                        errors["panel_id"] = "panel_invalid"
                    panel_id = raw_id
                else:
                    taken = {item["id"] for item in snapshot["items"]}
                    panel_id = suggest_panel_id(raw_name, taken) if not errors else ""
                if not errors:
                    try:
                        fresh = await manager.edit(
                            "save_as", revision, panel_id=panel_id, name=raw_name
                        )
                    except HomeAssistantError as exc:
                        err = panel_error_key(exc)
                        errors["base"] = err
                        if err == "panel_conflict":
                            self._refresh_panel_snapshot(manager)
                    else:
                        self._clear_panel_draft()
                        return await self.async_step_quick_controls_panels(
                            summary=fresh, notice="saved"
                        )
        current = self._panel_snapshot or snapshot
        by_id = {item["id"]: item for item in current["items"]}
        guest = self._panel_is_guest()
        schema = vol.Schema(
            {
                vol.Required("name"): selector.TextSelector({"type": "text"}),
                vol.Optional("panel_id"): selector.TextSelector({"type": "text"}),
            }
        )
        suggested: dict[str, str] = {}
        if user_input is not None:
            name_val = str(user_input.get("name") or "")
            id_val = str(user_input.get("panel_id") or "")
            if name_val and not looks_sensitive(name_val):
                suggested["name"] = name_val
            if id_val and not looks_sensitive(id_val):
                suggested["panel_id"] = id_val
        return self.async_show_form(
            step_id="panels_save_as",
            data_schema=self.add_suggested_values_to_schema(schema, suggested),
            description_placeholders={
                "active": _format_panel_inline(
                    current["active"], by_id, guest=guest
                )
            },
            errors=errors,
        )

    async def async_step_panels_duplicate(self, user_input=None):
        manager, gate_error, early = await self._panel_guard(user_input)
        if early is not None:
            return early
        try:
            snapshot, revision = self._load_panel_draft(manager, user_input)
        except HomeAssistantError as exc:
            return self._show_panels_unavailable(panel_error_key(exc))
        if not snapshot["items"] and user_input is None:
            return await self.async_step_quick_controls_panels(summary=snapshot)
        errors: dict[str, str] = {}
        if user_input is not None:
            if gate_error:
                errors["base"] = gate_error
            else:
                source = str(user_input.get("source") or "").strip()
                raw_name = str(user_input.get("name") or "").strip()
                raw_id = str(user_input.get("panel_id") or "").strip()
                if not valid_panel_id(source):
                    errors["source"] = "panel_invalid"
                if not valid_panel_name(raw_name):
                    errors["name"] = "panel_invalid"
                if raw_id:
                    if not valid_panel_id(raw_id):
                        errors["panel_id"] = "panel_invalid"
                    panel_id = raw_id
                else:
                    taken = {item["id"] for item in snapshot["items"]}
                    panel_id = suggest_panel_id(raw_name, taken) if not errors else ""
                if not errors:
                    try:
                        fresh = await manager.edit(
                            "duplicate",
                            revision,
                            source=source,
                            panel_id=panel_id,
                            name=raw_name,
                        )
                    except HomeAssistantError as exc:
                        err = panel_error_key(exc)
                        errors["base"] = err
                        if err in ("panel_conflict", "panel_missing"):
                            self._refresh_panel_snapshot(manager)
                    else:
                        self._clear_panel_draft()
                        return await self.async_step_quick_controls_panels(
                            summary=fresh, notice="duplicated"
                        )
        current = self._panel_snapshot or snapshot
        guest = self._panel_is_guest()
        items = current["items"] or snapshot["items"]
        options = [
            selector.SelectOptionDict(
                value=item["id"], label=_panel_option_label(item, guest=guest)
            )
            for item in items
        ]
        valid_ids = {item["id"] for item in items}
        default_source = (
            current["active"]
            if current["active"] in valid_ids
            else (items[0]["id"] if items else "")
        )
        schema = vol.Schema(
            {
                vol.Required("source", default=default_source): selector.SelectSelector(
                    selector.SelectSelectorConfig(
                        options=options,
                        mode=selector.SelectSelectorMode.DROPDOWN,
                    )
                ),
                vol.Required("name"): selector.TextSelector({"type": "text"}),
                vol.Optional("panel_id"): selector.TextSelector({"type": "text"}),
            }
        )
        suggested: dict[str, str] = {}
        if user_input is not None:
            src_val = str(user_input.get("source") or "")
            if src_val in valid_ids:
                suggested["source"] = src_val
            name_val = str(user_input.get("name") or "")
            id_val = str(user_input.get("panel_id") or "")
            if name_val and not looks_sensitive(name_val):
                suggested["name"] = name_val
            if id_val and not looks_sensitive(id_val):
                suggested["panel_id"] = id_val
        return self.async_show_form(
            step_id="panels_duplicate",
            data_schema=self.add_suggested_values_to_schema(schema, suggested),
            errors=errors,
        )

    async def async_step_panels_rename(self, user_input=None):
        manager, gate_error, early = await self._panel_guard(user_input)
        if early is not None:
            return early
        try:
            snapshot, revision = self._load_panel_draft(manager, user_input)
        except HomeAssistantError as exc:
            return self._show_panels_unavailable(panel_error_key(exc))
        if not snapshot["items"] and user_input is None:
            return await self.async_step_quick_controls_panels(summary=snapshot)
        errors: dict[str, str] = {}
        if user_input is not None:
            if gate_error:
                errors["base"] = gate_error
            else:
                panel_id = str(user_input.get("panel_id") or "").strip()
                raw_name = str(user_input.get("name") or "").strip()
                if not valid_panel_id(panel_id):
                    errors["panel_id"] = "panel_invalid"
                if not valid_panel_name(raw_name):
                    errors["name"] = "panel_invalid"
                if not errors:
                    try:
                        fresh = await manager.edit(
                            "rename", revision, panel_id=panel_id, name=raw_name
                        )
                    except HomeAssistantError as exc:
                        err = panel_error_key(exc)
                        errors["base"] = err
                        if err in ("panel_conflict", "panel_missing"):
                            self._refresh_panel_snapshot(manager)
                    else:
                        self._clear_panel_draft()
                        return await self.async_step_quick_controls_panels(
                            summary=fresh, notice="renamed"
                        )
        current = self._panel_snapshot or snapshot
        guest = self._panel_is_guest()
        items = current["items"] or snapshot["items"]
        options = [
            selector.SelectOptionDict(
                value=item["id"], label=_panel_option_label(item, guest=guest)
            )
            for item in items
        ]
        valid_ids = {item["id"] for item in items}
        default_id = (
            current["active"]
            if current["active"] in valid_ids
            else (items[0]["id"] if items else "")
        )
        schema = vol.Schema(
            {
                vol.Required("panel_id", default=default_id): selector.SelectSelector(
                    selector.SelectSelectorConfig(
                        options=options,
                        mode=selector.SelectSelectorMode.DROPDOWN,
                    )
                ),
                vol.Required("name"): selector.TextSelector({"type": "text"}),
            }
        )
        suggested: dict[str, str] = {}
        if user_input is not None:
            pid_val = str(user_input.get("panel_id") or "")
            if pid_val in valid_ids:
                suggested["panel_id"] = pid_val
            name_val = str(user_input.get("name") or "")
            if name_val and not looks_sensitive(name_val):
                suggested["name"] = name_val
        return self.async_show_form(
            step_id="panels_rename",
            data_schema=self.add_suggested_values_to_schema(schema, suggested),
            errors=errors,
        )

    async def async_step_panels_delete(self, user_input=None):
        manager, gate_error, early = await self._panel_guard(user_input)
        if early is not None:
            return early
        try:
            snapshot, revision = self._load_panel_draft(manager, user_input)
        except HomeAssistantError as exc:
            return self._show_panels_unavailable(panel_error_key(exc))
        deletable = [
            item for item in snapshot["items"] if item["id"] != snapshot["active"]
        ]
        if len(snapshot["items"]) <= 1 or not deletable:
            return await self.async_step_quick_controls_panels(summary=snapshot)
        errors: dict[str, str] = {}
        if user_input is not None:
            if gate_error:
                errors["base"] = gate_error
            else:
                panel_id = str(user_input.get("panel_id") or "").strip()
                if not valid_panel_id(panel_id):
                    errors["panel_id"] = "panel_invalid"
                elif panel_id == snapshot["active"] or len(snapshot["items"]) <= 1:
                    errors["base"] = "panel_conflict"
                if not errors:
                    try:
                        fresh = await manager.edit(
                            "delete", revision, panel_id=panel_id
                        )
                    except HomeAssistantError as exc:
                        err = panel_error_key(exc)
                        errors["base"] = err
                        if err in ("panel_conflict", "panel_missing"):
                            self._refresh_panel_snapshot(manager)
                    else:
                        self._clear_panel_draft()
                        return await self.async_step_quick_controls_panels(
                            summary=fresh, notice="deleted"
                        )
        current = self._panel_snapshot or snapshot
        guest = self._panel_is_guest()
        by_id = {item["id"]: item for item in current["items"]}
        current_deletable = [
            item for item in current["items"] if item["id"] != current["active"]
        ]
        if len(current["items"]) > 1 and current_deletable:
            options = [
                selector.SelectOptionDict(
                    value=item["id"], label=_panel_option_label(item, guest=guest)
                )
                for item in current_deletable
            ]
            schema = vol.Schema(
                {
                    vol.Required("panel_id"): selector.SelectSelector(
                        selector.SelectSelectorConfig(
                            options=options,
                            mode=selector.SelectSelectorMode.DROPDOWN,
                        )
                    )
                }
            )
        else:
            schema = vol.Schema({})
        return self.async_show_form(
            step_id="panels_delete",
            data_schema=schema,
            description_placeholders={
                "tv": self._menu_name(),
                "active": _format_panel_inline(
                    current["active"], by_id, guest=guest
                ),
            },
            errors=errors,
        )

    async def async_step_panels_choose(self, user_input=None):
        manager, gate_error, early = await self._panel_guard(user_input)
        if early is not None:
            return early
        try:
            snapshot, revision = self._load_panel_draft(manager, user_input)
        except HomeAssistantError as exc:
            return self._show_panels_unavailable(panel_error_key(exc))
        if not snapshot["items"] and user_input is None:
            return await self.async_step_quick_controls_panels(summary=snapshot)
        errors: dict[str, str] = {}
        if user_input is not None:
            if gate_error:
                errors["base"] = gate_error
            else:
                panel_id = str(user_input.get("panel_id") or "").strip()
                if not valid_panel_id(panel_id):
                    errors["panel_id"] = "panel_invalid"
                if not errors:
                    try:
                        fresh = await manager.edit(
                            "choose", revision, panel_id=panel_id
                        )
                    except HomeAssistantError as exc:
                        err = panel_error_key(exc)
                        errors["base"] = err
                        if err in ("panel_conflict", "panel_missing"):
                            self._refresh_panel_snapshot(manager)
                    else:
                        self._clear_panel_draft()
                        return await self.async_step_quick_controls_panels(
                            summary=fresh, notice="chosen"
                        )
        current = self._panel_snapshot or snapshot
        guest = self._panel_is_guest()
        text = await self._panel_text()
        items = current["items"] or snapshot["items"]
        by_id = {item["id"]: item for item in items}
        options = [
            selector.SelectOptionDict(
                value=item["id"],
                label=_panel_option_label(
                    item,
                    guest=guest,
                    active_id=current["active"],
                    active_tag=text["active_tag"],
                ),
            )
            for item in items
        ]
        valid_ids = {item["id"] for item in items}
        default_id = (
            current["active"]
            if current["active"] in valid_ids
            else (items[0]["id"] if items else "")
        )
        schema = vol.Schema(
            {
                vol.Required("panel_id", default=default_id): selector.SelectSelector(
                    selector.SelectSelectorConfig(
                        options=options,
                        mode=selector.SelectSelectorMode.DROPDOWN,
                    )
                )
            }
        )
        return self.async_show_form(
            step_id="panels_choose",
            data_schema=schema,
            description_placeholders={
                "tv": self._menu_name(),
                "active": _format_panel_inline(
                    current["active"], by_id, guest=guest
                ),
            },
            errors=errors,
        )

    async def async_step_panels_link_modes(self, user_input=None):
        manager, gate_error, early = await self._panel_guard(user_input)
        if early is not None:
            return early
        try:
            snapshot, revision = self._load_panel_draft(manager, user_input)
        except HomeAssistantError as exc:
            return self._show_panels_unavailable(panel_error_key(exc))
        if not snapshot["items"] and user_input is None:
            return await self.async_step_quick_controls_panels(summary=snapshot)
        errors: dict[str, str] = {}
        if user_input is not None:
            if gate_error:
                errors["base"] = gate_error
            else:
                old_modes = snapshot["modes"]
                changes: list[tuple[str, str]] = []
                for mode in PANEL_MODES:
                    if mode not in user_input:
                        continue
                    old_pid = old_modes.get(mode, "")
                    new_pid = _decode_mode_choice(user_input.get(mode))
                    if new_pid and not valid_panel_id(new_pid):
                        errors[mode] = "panel_invalid"
                        continue
                    if new_pid != old_pid:
                        changes.append((mode, new_pid))
                if not errors and not changes:
                    self._clear_panel_draft()
                    return await self.async_step_quick_controls_panels()
                if not errors:
                    fresh = snapshot
                    cur_rev = revision
                    for mode, target_pid in changes:
                        try:
                            fresh = await manager.edit(
                                "link_mode", cur_rev, mode=mode, panel_id=target_pid
                            )
                        except HomeAssistantError as exc:
                            err = panel_error_key(exc)
                            errors["base"] = err
                            if err in ("panel_conflict", "panel_missing"):
                                self._refresh_panel_snapshot(manager)
                            break
                        else:
                            normalized = normalize_summary(fresh)
                            self._panel_snapshot = normalized
                            self._panel_revision = normalized["revision"]
                            cur_rev = normalized["revision"]
                    if not errors:
                        self._clear_panel_draft()
                        return await self.async_step_quick_controls_panels(
                            summary=fresh, notice="modes_updated"
                        )
        current = self._panel_snapshot or snapshot
        guest = self._panel_is_guest()
        text = await self._panel_text()
        items = current["items"] or snapshot["items"]
        valid_ids = {item["id"] for item in items}
        options = [
            selector.SelectOptionDict(
                value=UNLINK_MODE_VALUE, label=text["mode_none"]
            ),
            *[
                selector.SelectOptionDict(
                    value=item["id"], label=_panel_option_label(item, guest=guest)
                )
                for item in items
            ],
        ]
        dropdown = selector.SelectSelector(
            selector.SelectSelectorConfig(
                options=options,
                mode=selector.SelectSelectorMode.DROPDOWN,
            )
        )
        fields = {}
        suggested = {}
        for mode in PANEL_MODES:
            linked_pid = current["modes"].get(mode, "")
            default_val = linked_pid if linked_pid in valid_ids else UNLINK_MODE_VALUE
            fields[vol.Optional(mode, default=default_val)] = dropdown
            if user_input is not None and mode in user_input:
                raw_choice = _decode_mode_choice(user_input.get(mode))
                if not raw_choice:
                    suggested[mode] = UNLINK_MODE_VALUE
                elif raw_choice in valid_ids:
                    suggested[mode] = raw_choice
        return self.async_show_form(
            step_id="panels_link_modes",
            data_schema=self.add_suggested_values_to_schema(
                vol.Schema(fields), suggested
            ),
            description_placeholders={"tv": self._menu_name()},
            errors=errors,
        )

    async def async_step_panels_connect(self, user_input=None):
        manager, gate_error, early = await self._panel_guard(user_input)
        if early is not None:
            return early
        try:
            snapshot, revision = self._load_panel_draft(manager, user_input)
        except HomeAssistantError as exc:
            return self._show_panels_unavailable(panel_error_key(exc))
        errors: dict[str, str] = {}
        if user_input is not None:
            if gate_error:
                errors["base"] = gate_error
            else:
                try:
                    fresh = await manager.edit("connect", revision)
                except HomeAssistantError as exc:
                    err = panel_error_key(exc)
                    errors["base"] = err
                    if err == "panel_conflict":
                        self._refresh_panel_snapshot(manager)
                else:
                    self._clear_panel_draft()
                    return await self.async_step_quick_controls_panels(
                        summary=fresh, notice="reconnected"
                    )
        return self.async_show_form(
            step_id="panels_connect",
            data_schema=vol.Schema({}),
            description_placeholders={"tv": self._menu_name()},
            errors=errors,
        )
