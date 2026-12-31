import json
import re

import voluptuous as vol
from homeassistant import config_entries
from homeassistant.components.media_player import MediaPlayerEntityFeature as Feature
from homeassistant.core import callback, valid_entity_id
from homeassistant.exceptions import HomeAssistantError
from homeassistant.data_entry_flow import section
from homeassistant.helpers import config_validation as cv
from homeassistant.helpers import entity_registry as er
from homeassistant.helpers import issue_registry as ir
from homeassistant.helpers import selector, translation
from homeassistant.loader import async_get_integration

from . import adb_remote, adb_updater, allowances, camera_test, const, herald_actions, layout_import, lg_wake, monitor_setup, pages, pro, remote_actions, studio, tile_media, tv_power, usage, webos_playback
from .client import ApiError, HeraldClient, valid_pin
from .const import DOMAIN, PORT, SPEAKERS
from .coordinator import offline_warnings_enabled, shortcut_provider
from .editor_fields import TYPOGRAPHY
from .panel_flow import PanelOptionsMixin, panel_error_key
from .panels import PanelError
from .tour_flow import TourOptionsMixin
from .quick_controls import (
    AUTO_CLOSE_ELIGIBLE_DOMAINS,
    BUILTIN_LOOK_LABELS,
    PICKER_LOOKS,
    DEFAULT_APPEARANCE,
    DEFAULT_DOCK,
    DEFAULT_LAYOUT,
    DEFAULT_POSITION,
    MAX_QUICK_CONTROLS,
    ON_COLOR_PRESETS,
    QUICK_CONTROL_DOMAINS,
    READONLY_DOMAINS,
    STEP_DOMAINS,
    VALID_DOCKS,
    VALID_ICON_ANIMATIONS,
    VALID_LAYOUTS,
    VALID_TILE_SIZES,
    VALID_GRID_ROWS,
    VALID_TRANSITIONS,
    _valid_color,
    find_unknown_override_keys,
    normalize_appearance,
    normalize_look_id,
    normalize_overrides,
    normalize_style,
    resolve_on_color,
)


# Configure → Edit a tile (PLAN-20261224-quick-controls-more): what each kind of tile can change.
_TILE_NO_ON_OFF = frozenset({
    "sensor", "camera", "scene", "script", "button", "input_button", "number", "input_number",
    "select", "input_select", "person",
})
_TILE_ACTIONS = [
    selector.SelectOptionDict(value="default", label="What the tile does"),
    selector.SelectOptionDict(value="entity", label="Run a Home Assistant action"),
    selector.SelectOptionDict(value="herald", label="Herald action"),
]
_TILE_CUSTOM = selector.SelectOptionDict(value="custom", label="Keep the custom action from YAML")
_TILE_CONFIRM = [
    selector.SelectOptionDict(value="default", label="Default for this kind of tile"),
    selector.SelectOptionDict(value="always", label="Always ask for a second OK"),
    selector.SelectOptionDict(value="never", label="Never ask"),
]


_TILE_PICTURE_FITS = [
    selector.SelectOptionDict(value="icon", label="In place of the icon"),
    selector.SelectOptionDict(value="background", label="Tile background"),
]
_TILE_PICTURE_SHAPES = [
    selector.SelectOptionDict(value="auto", label="Automatic"),
    selector.SelectOptionDict(value="circle", label="Circle"),
    selector.SelectOptionDict(value="rounded", label="Rounded"),
    selector.SelectOptionDict(value="square", label="Square"),
]
_TILE_SIZES = [
    selector.SelectOptionDict(value="auto", label="Automatic"),
    selector.SelectOptionDict(value="compact", label="Compact"),
    selector.SelectOptionDict(value="medium", label="Medium"),
    selector.SelectOptionDict(value="tall", label="Tall"),
]
_TILE_ANIMATIONS = [
    selector.SelectOptionDict(value="auto", label="Automatic"),
    selector.SelectOptionDict(value="none", label="None"),
    selector.SelectOptionDict(value="spin", label="Spin"),
    selector.SelectOptionDict(value="pulse", label="Pulse"),
]
_TILE_GRAPHS = {"1h": "1 hour", "6h": "6 hours", "24h": "24 hours", "7d": "7 days"}


def tile_form_fields(domain):
    """The fields Configure → Edit a tile shows for one kind of tile, in form order."""
    fields = ["name", "icon"]
    if domain not in _TILE_NO_ON_OFF:
        fields += ["icon_on", "icon_off"]
    fields += ["color"]
    if domain not in _TILE_NO_ON_OFF:
        fields.append("on_color")
    fields += ["tile_size", "icon_animation", "picture", "picture_fit", "picture_shape"]
    if domain == "sensor":
        fields.append("graph")
    if domain not in READONLY_DOMAINS:
        fields.append("confirm")
    if domain in STEP_DOMAINS:
        fields.append("step")
    fields += ["ok_action", "tap_label"]
    return tuple(fields)


def _tile_action_kind(override):
    """How a tile's OK is set today: default, entity, herald or custom (a YAML action the form keeps)."""
    if herald_actions.value_of(override):
        return "herald"
    service, target = override.get("tap_service"), override.get("tap_target")
    if not service and not target:
        return "default"
    call = remote_actions.ACTION_SERVICES.get(str(target or "").split(".", 1)[0])
    if target and call and service == ".".join(call) and not override.get("tap_data"):
        return "entity"
    return "custom"


def _hex_rgb(value):
    text = str(value or "").lstrip("#")
    if len(text) == 8:
        text = text[2:]
    try:
        return [int(text[i:i + 2], 16) for i in (0, 2, 4)] if len(text) == 6 else None
    except ValueError:
        return None


def form_error(exc):
    return {
        "screen off": "screen_off",
        "overlay not allowed": "overlay_required",
        "try later": "pairing_locked",
        "pairing disabled": "pairing_disabled",
        "too many clients": "too_many_clients",
        "wrong code": "wrong_code",
        "wrong secret": "wrong_secret",
        "bad secret": "wrong_secret",
        "already paired": "already_paired",
        "remote_pairing_unsupported": "remote_pairing_unsupported",
        "pairing expired": "expired",
        "not https": "other_app",
        "no pairing": "expired",
        "credential store failed": "tv_storage",
    }.get(exc.error, "cannot_connect")


SECRET_ERRORS = ("wrong_secret", "already_paired", "remote_pairing_unsupported")


def pairing_secret_section(errors):
    """The one-time secret almost nobody has, closed unless it was just refused."""
    return {
        vol.Optional("one_time_secret"): section(
            vol.Schema(
                {
                    vol.Optional("pairing_secret"): selector.TextSelector(
                        {"type": "password"}
                    )
                }
            ),
            {"collapsed": errors.get("base") not in SECRET_ERRORS},
        )
    }


def six_digits(value):
    """The TV may group its code as 123 456. Return the six digits, or None."""
    digits = re.sub(r"[\s-]", "", value)
    return digits if re.fullmatch(r"[0-9]{6}", digits) else None


class HeraldFlow(config_entries.ConfigFlow, domain=DOMAIN):
    VERSION = 2

    @staticmethod
    @callback
    def async_get_options_flow(config_entry):
        return SpeakerOptions()

    async def async_step_user(self, user_input=None):
        return self.async_show_menu(step_id="user", menu_options=["box", "speakers"])

    async def async_step_speakers(self, user_input=None):
        await self.async_set_unique_id(SPEAKERS)
        self._abort_if_unique_id_configured()
        return self.async_create_entry(title="Herald settings", data={})

    async def async_step_box(self, user_input=None):
        errors = {}
        if user_input is not None:
            self.address = {k: user_input[k] for k in ("host", "port")}
            self.take_secret(user_input)
            try:
                return await self.begin_pair()
            except ApiError as exc:
                errors["base"] = form_error(exc)
            finally:
                self._pairing_secret = None
        return self.async_show_form(
            step_id="box",
            data_schema=self.add_suggested_values_to_schema(
                vol.Schema(
                    {
                        vol.Required("host"): str,
                        vol.Required("port", default=PORT): cv.port,
                        **pairing_secret_section(errors),
                    }
                ),
                self.address if user_input is not None else None,
            ),
            errors=errors,
            last_step=False,
        )

    def take_secret(self, user_input):
        """Read the one-time secret. Six digits there are the TV's code, never a secret."""
        section_input = user_input.get("one_time_secret") or {}
        secret = (section_input.get("pairing_secret") or "").strip() or None
        self._code_in_secret = secret is not None and six_digits(secret) is not None
        self._pairing_secret = None if self._code_in_secret else secret

    async def async_step_zeroconf(self, discovery_info):
        self.address = {"host": discovery_info.host, "port": discovery_info.port}
        identity = discovery_info.properties.get("id")
        if (
            not identity
            or identity == SPEAKERS
            or discovery_info.properties.get("api") != "2"
        ):
            return self.async_abort(reason="invalid_discovery")
        await self.async_set_unique_id(identity)
        if entry := self.hass.config_entries.async_entry_for_domain_unique_id(
            DOMAIN, identity
        ):
            if any(entry.data[k] != v for k, v in self.address.items()):
                ir.async_create_issue(
                    self.hass,
                    DOMAIN,
                    f"address_{entry.entry_id}",
                    is_fixable=True,
                    severity=ir.IssueSeverity.WARNING,
                    translation_key="new_address",
                    translation_placeholders={
                        "name": entry.title,
                        **{k: str(v) for k, v in self.address.items()},
                    },
                    data={"entry_id": entry.entry_id, **self.address},
                )
            else:
                ir.async_delete_issue(self.hass, DOMAIN, f"address_{entry.entry_id}")
            return self.async_abort(reason="already_configured")
        self.pair_title(discovery_info.name.removesuffix("." + discovery_info.type))
        return await self.async_step_confirm()

    def pair_title(self, name):
        self.context["title_placeholders"] = {
            "name": name,
            "host": self.address["host"],
        }

    async def async_step_confirm(self, user_input=None, *, error=None):
        errors = {"base": error} if error else {}
        if user_input is not None:
            self.take_secret(user_input)
            try:
                return await self.begin_pair()
            except ApiError as exc:
                errors["base"] = form_error(exc)
            finally:
                self._pairing_secret = None
        return self.async_show_form(
            step_id="confirm",
            data_schema=vol.Schema(pairing_secret_section(errors)),
            errors=errors,
            description_placeholders=self.context["title_placeholders"],
            last_step=False,
        )

    async def async_step_reauth(self, entry_data):
        entry = self._get_reauth_entry()
        await self.async_set_unique_id(entry.unique_id)
        self.address = {k: entry_data[k] for k in ("host", "port")}
        self.pair_title(entry.title)
        return await self.async_step_confirm()

    async def begin_pair(self):
        self.client = HeraldClient(self.hass, **self.address)
        info = await self.client.request("GET", "info")
        identity = info.get("id")
        if (
            info.get("app") != DOMAIN
            or not identity
            or identity == SPEAKERS
            or self.unique_id
            and self.unique_id != identity
        ):
            return self.async_abort(reason="wrong_device")
        self.pin = info.get("cert_sha256")
        if info.get("api") != 2 or not valid_pin(self.pin):
            return self.async_abort(reason="unsupported_box")
        self.client = HeraldClient(self.hass, **self.address, pin=self.pin)
        # Home Assistant usually discovered this TV too. That open flow must not block adding it by
        # address; Home Assistant closes it when this one finishes.
        await self.async_set_unique_id(identity, raise_on_progress=False)
        if self.source != config_entries.SOURCE_REAUTH:
            self._abort_if_unique_id_configured()
        self.box_name = info["name"]
        secret = getattr(self, "_pairing_secret", None)
        self._pairing_secret = None
        if secret:
            if info.get("remote_pairing_v1") is not True:
                raise ApiError(0, "remote_pairing_unsupported")
            reply = await self.client.request(
                "POST", "pair/redeem", {"client": "Home Assistant", "secret": secret}
            )
            if (
                reply.get("id") != self.unique_id
                or not isinstance(reply.get("token"), str)
                or not reply["token"]
            ):
                return self.async_abort(reason="wrong_device")
            data = {
                **self.address,
                "device_id": self.unique_id,
                "token": reply["token"],
                "cert_sha256": self.pin,
            }
            if self.source == config_entries.SOURCE_REAUTH:
                return self.async_update_reload_and_abort(
                    self._get_reauth_entry(), data_updates=data
                )
            return self.async_create_entry(title=self.box_name, data=data)
        try:
            await self.client.request(
                "POST", "pair/start", {"client": "Home Assistant"}
            )
        except ApiError as exc:
            if (exc.status, exc.error) != (409, "pairing in progress"):
                raise
            return self.code_form("code_shown", self.code_hint())
        return self.code_form("code", self.code_hint())

    def code_hint(self):
        return {"base": "code_here"} if getattr(self, "_code_in_secret", False) else {}

    async def async_step_code(self, user_input=None):
        """Home Assistant asked the TV for a code."""
        return await self.finish_pair("code", user_input)

    async def async_step_code_shown(self, user_input=None):
        """The TV already showed a code, usually because pairing was started there."""
        return await self.finish_pair("code_shown", user_input)

    async def finish_pair(self, step_id, user_input):
        if user_input is None:
            return self.code_form(step_id, {})
        code = six_digits(user_input["code"])
        if code is None:
            return self.code_form(step_id, {"code": "invalid_code_format"})
        try:
            reply = await self.client.request(
                "POST", "pair/finish", {"client": "Home Assistant", "code": code}
            )
        except ApiError as exc:
            error = form_error(exc)
            if error in ("expired", "pairing_locked"):
                # No code can succeed on this form any more. Offer a new one.
                self.pair_title(self.box_name)
                return await self.async_step_confirm(error=error)
            return self.code_form(step_id, {"base": error})
        if reply.get("id") != self.unique_id:
            return self.async_abort(reason="wrong_device")
        data = {
            **self.address,
            "device_id": self.unique_id,
            "token": reply["token"],
            "cert_sha256": self.pin,
        }
        if self.source == config_entries.SOURCE_REAUTH:
            return self.async_update_reload_and_abort(
                self._get_reauth_entry(), data_updates=data
            )
        return self.async_create_entry(title=self.box_name, data=data)

    def code_form(self, step_id, errors):
        return self.async_show_form(
            step_id=step_id,
            description_placeholders={
                "name": self.box_name,
                "fingerprint": " ".join(
                    self.pin[i : i + 4].upper() for i in range(0, 16, 4)
                ),
            },
            # The code is on the TV for anyone to read, so hiding it here only hides typing errors.
            data_schema=vol.Schema(
                {
                    vol.Required("code"): selector.TextSelector(
                        {"type": "tel", "autocomplete": "one-time-code"}
                    )
                }
            ),
            errors=errors,
            last_step=True,
        )


_QC_PANEL_KEYS = (
    "quick_controls_dock",
    "quick_controls_title",
    "quick_controls_show_clock",
    "quick_controls_on_color",
    "quick_controls_dock_color",
    "quick_controls_dock_opacity",
    "quick_controls_transition",
    "quick_controls_grid_rows",
)
_QC_BEHAVIOR_KEYS = (
    "quick_controls_auto_close",
    "quick_controls_auto_close_domains",
    "edit_labels",
)
_QC_ADVANCED_KEYS = (
    "quick_controls_style",
    "quick_controls_overrides",
)


def _flatten_qc_input(user_input: dict) -> dict:
    flat: dict = {}
    for key, val in user_input.items():
        if key in ("panel_styling", "hud_behavior", "advanced_overrides") and isinstance(val, dict):
            flat.update(val)
        else:
            flat[key] = val
    return flat


def remote_key_id(name: str | None, taken) -> str:
    base = re.sub(r"[^a-z0-9_]", "", (name or "").lower().replace(" ", "_"))[:28]
    if not base:
        base = "key"
    candidate = base
    n = 2
    while candidate in taken:
        candidate = f"{base}_{n}"
        n += 1
    return candidate


_REMOTE_KEY_ACTIONS = [
    selector.SelectOptionDict(value="none", label="None"),
    selector.SelectOptionDict(value="hud", label="Open HUD"),
    selector.SelectOptionDict(value="monitor", label="Focus monitor"),
    selector.SelectOptionDict(value="event", label="Home Assistant event"),
    selector.SelectOptionDict(value="tile", label="Quick Controls tile"),
    selector.SelectOptionDict(value="action", label="Home Assistant action"),
    selector.SelectOptionDict(value="herald", label="Herald action"),
]
# ADB remote buttons only report Press and Hold, and run nothing on the TV themselves.
_ADB_BUTTON_ACTIONS = [
    selector.SelectOptionDict(value="none", label="Nothing"),
    selector.SelectOptionDict(value="tile", label="Quick Controls tile"),
    selector.SelectOptionDict(value="action", label="Home Assistant action"),
    selector.SelectOptionDict(value="herald", label="Herald action"),
]


def _remote_keys_put_error(exc: ApiError) -> str:
    if exc.status == 402:
        return "pro_required"
    if exc.status == 409:
        return "revision_changed"
    if exc.status == 400:
        return "invalid_key"
    return "tv_unreachable"


def _keeps_normal_action(box) -> bool:
    """Samsung hands a learned button to Herald alone."""
    return (getattr(box, "data", None) or {}).get("edition") != "tizen"


def _remote_key_form_schema(defaults: dict, *, has_device: bool, can_keep: bool = True) -> vol.Schema:
    action_selector = selector.SelectSelector(
        selector.SelectSelectorConfig(
            options=_REMOTE_KEY_ACTIONS,
            mode=selector.SelectSelectorMode.DROPDOWN,
        )
    )
    fields: dict = {
        vol.Required("name", default=defaults.get("name", "")): selector.TextSelector(
            {"type": "text"}
        ),
        vol.Required(
            "press", default=defaults.get("press", "event")
        ): action_selector,
        vol.Required("hold", default=defaults.get("hold", "none")): action_selector,
        vol.Required(
            "double", default=defaults.get("double", "none")
        ): action_selector,
    }
    if can_keep:
        fields[
            vol.Optional("keep_normal", default=bool(defaults.get("keep_normal", False)))
        ] = selector.BooleanSelector()
    if has_device:
        fields[
            vol.Optional(
                "only_this_remote",
                default=bool(defaults.get("only_this_remote", False)),
            )
        ] = selector.BooleanSelector()
    return vol.Schema(fields)


_CAMERA_VISIBLE_OPTIONS = [
    selector.SelectOptionDict(value="unknown", label="Unknown (not checked)"),
    selector.SelectOptionDict(value="yes", label="Yes, overlay was visible"),
    selector.SelectOptionDict(value="no", label="No, overlay was blank or missing"),
]
_CAMERA_PLAYBACK_OPTIONS = [
    selector.SelectOptionDict(value="unknown", label="Unknown (not checked)"),
    selector.SelectOptionDict(value="yes", label="Yes, existing playback continued"),
    selector.SelectOptionDict(value="no", label="No, existing playback was interrupted"),
]
_CAMERA_NEXT_OPTIONS = [
    selector.SelectOptionDict(value="confirm", label="Update check summary"),
    selector.SelectOptionDict(value="rerun", label="Run camera test again"),
    selector.SelectOptionDict(value="done", label="Back to Herald"),
]


_EDITOR_URL = "https://herald.tbrkr.co/editor.html"


def _trial_select(options):
    return selector.SelectSelector({
        "options": list(options), "mode": "dropdown", "translation_key": "lg_camera_trial",
    })


class SpeakerOptions(PanelOptionsMixin, TourOptionsMixin, config_entries.OptionsFlow):
    def _merge_options(self, updates=None, *, remove=()):
        """Merge only edited option keys into live entry.options at save time."""
        merged = dict(self.config_entry.options or {})
        for key in remove:
            merged.pop(key, None)
        if updates:
            merged.update(updates)
        return merged

    def _tv_settings(self):
        """Only offer features advertised by this receiver and edition."""
        box = getattr(self.config_entry, "runtime_data", None)
        data = box.data if box is not None and isinstance(box.data, dict) else {}
        menu = []
        if data.get("remote_keys_v1") is True:
            menu.append("remote_keys")
        if adb_remote.eligible(box) or adb_remote.OPTION in self.config_entry.options:
            menu.append("adb_remote")
        if data.get("tv_control_v1") is True:
            menu.append("tv_control")
        if data.get("edition") not in ("play", "tizen", "webos"):
            menu.append("adb_updates")
        elif data.get("edition") == "play" and data.get("remote_keys_v1") is True:
            # Play TVs never take APK updates over ADB; with Herald Remote Keys they can allow repair-only recovery.
            menu.append("adb_recovery")
        if data.get("edition") == "webos":
            menu.append("webos_playback")
            menu.append("lg_wake")
        menu.append("tv_power")
        # Always there: on a TV that can't use pages the step says what is missing.
        menu.append("pages")
        menu.append("offline_warnings")
        return menu

    def _menu_name(self):
        """Keep the entry name literal in Home Assistant's Markdown descriptions."""
        name = " ".join(self.config_entry.title.splitlines())
        return re.sub(r"([\\`*_<>\[\]])", r"\\\1", name)

    async def async_step_init(self, user_input=None):
        self._clear_camera_trial()
        if self.config_entry.unique_id == SPEAKERS:
            menu = ["speakers", "voice", "pro"]
        else:
            menu = ["connection_test", "camera_test", "quick_controls"]
            if self.config_entry.options.get("quick_controls"):
                menu.append("quick_controls_labels")
                menu.append("quick_controls_tiles")
            if self._panel_manager() is not None:
                menu.append("quick_controls_panels")
            if self._tour_manager() is not None:
                menu.append("camera_tours")
            menu.append("studio")
            menu.append("tv_settings")
            menu.append("pro")
            menu.append("usage_stats")
        return self.async_show_menu(
            step_id="init", menu_options=menu,
            description_placeholders={"name": self._menu_name()},
        )

    def _reset_adb_remote_draft(self):
        self._adb_draft_bindings = None
        self._adb_last_detected = None
        self._sources = None
        self._remote_host = None
        self._remote_port = None
        self._remote_mode = None
        self._remote_tls_guid = None
        self._remote_node = None
        self._adb_pair_ctx = None

    async def async_step_usage_stats(self, user_input=None):
        tracker = usage.tracker(self.hass)
        errors: dict[str, str] = {}
        if user_input is not None:
            wanted = bool(user_input.get("usage_stats", False))
            if await tracker.async_set_enabled(wanted):
                return await self.async_step_init()
            errors["base"] = "usage_stats_save_failed"
            enabled = wanted
        else:
            enabled = await tracker.async_is_enabled()
        return self.async_show_form(
            step_id="usage_stats",
            data_schema=vol.Schema({
                vol.Optional("usage_stats", default=enabled): selector.BooleanSelector(),
            }),
            errors=errors,
            description_placeholders={"name": self._menu_name()},
        )

    async def async_step_tv_settings(self, user_input=None):
        self._reset_adb_remote_draft()
        return self.async_show_menu(
            step_id="tv_settings", menu_options=[*self._tv_settings(), "init"],
            description_placeholders={"name": self._menu_name()},
        )

    async def async_step_studio(self, user_input=None):
        # Leaving import review cancels the pending return from license activation.
        self._design = None
        menu = ["starter_yaml", "monitor_guide", "import_design"]
        if pro.box_has_pro(getattr(self.config_entry, "runtime_data", None)):
            menu.extend(["share_design", "remove_theme"])
        return self.async_show_menu(
            step_id="studio", menu_options=[*menu, "init"],
            description_placeholders={
                "editor_url": _EDITOR_URL,
                "gallery_url": f"{pro.PRO_BASE_URL}/themes.html",
                "recipes_url": f"{pro.PRO_BASE_URL}/recipes.html",
            },
        )

    def _starter_target(self):
        """An empty target broadcasts. Never fall back to a guessed or blank ID."""
        entry = self.config_entry
        registry = er.async_get(self.hass)
        entity_id = registry.async_get_entity_id("notify", DOMAIN, f"{entry.unique_id}_notify")
        target = registry.async_get(entity_id) if entity_id else None
        if (
            target is None or target.config_entry_id != entry.entry_id
            or target.disabled or self.hass.states.get(target.entity_id) is None
        ):
            return None
        return target.entity_id

    def _monitor_target(self):
        entry = self.config_entry
        box = getattr(entry, "runtime_data", None)
        target = self._starter_target()
        if not target or not box or not box.device_id or box.auth_failed:
            return None
        if (self.hass.data[DOMAIN]["boxes"].get(box.device_id) is not box or
                er.async_get(self.hass).async_get(target).device_id != box.device_id):
            return None
        return box, target

    async def async_step_monitor_guide(self, user_input=None):
        if not (current := self._monitor_target()):
            return self.async_show_form(step_id="starter_unavailable", data_schema=vol.Schema({}))
        box, target = current
        return self.async_show_menu(
            step_id="monitor_guide", menu_options=["monitor_pairs", "connection_test", "studio"],
            description_placeholders={
                "target": target, "report": box.monitor_report.summary(),
                "motion_url": f"{pro.PRO_BASE_URL}/recipes.html#motion",
            },
        )

    async def async_step_monitor_pairs(self, user_input=None):
        if not (current := self._monitor_target()):
            return self.async_show_form(step_id="starter_unavailable", data_schema=vol.Schema({}))
        box, target = current
        errors = {}
        if user_input is not None:
            errors = monitor_setup.validate(self.hass, box.monitor_report, user_input)
            if not errors:
                return self.async_show_form(
                    step_id="monitor_yaml", data_schema=vol.Schema({}),
                    description_placeholders={
                        "target": target, "examples": monitor_setup.examples(user_input, target, box.device_id),
                        "guide": "https://github.com/iwinties/herald/blob/main/docs/STUDIO_RECIPES.md#motion",
                    },
                )
        return self.async_show_form(
            step_id="monitor_pairs", data_schema=self.add_suggested_values_to_schema(
                monitor_setup.form(), user_input or {}
            ), errors=errors,
            description_placeholders={"target": target, "report": box.monitor_report.summary()},
        )

    async def async_step_monitor_yaml(self, user_input=None):
        return await self.async_step_monitor_guide()

    async def async_step_starter_yaml(self, user_input=None):
        """Generate a local example without fetching a stream or sending an action."""
        if user_input is not None and not user_input.get("camera"):
            return await self.async_step_studio()
        target = self._starter_target()
        if not target:
            return self.async_show_form(step_id="starter_unavailable", data_schema=vol.Schema({}))
        errors = {}
        if user_input is not None:
            camera = user_input["camera"]
            if (valid_entity_id(camera) and camera.startswith("camera.")
                    and self.hass.states.get(camera) is not None):
                return self.async_show_form(
                    step_id="camera_yaml", data_schema=vol.Schema({}),
                    description_placeholders={
                        "target": target,
                        "camera": camera,
                        "yaml_url": f"{_EDITOR_URL}?mode=yaml",
                        "examples_url": "https://github.com/iwinties/herald/blob/main/examples/automations.md",
                    },
                )
            errors["camera"] = "starter_camera"
        return self.async_show_form(
            step_id="starter_yaml",
            description_placeholders={"target": target},
            data_schema=vol.Schema({
                vol.Optional("camera"): selector.EntitySelector({"domain": "camera"}),
            }),
            errors=errors,
        )

    async def async_step_camera_yaml(self, user_input=None):
        return await self.async_step_studio()

    async def async_step_starter_unavailable(self, user_input=None):
        return await self.async_step_studio()

    async def async_step_connection_test(self, user_input=None):
        if user_input is not None:
            return await self.async_step_init()
        box = getattr(self.config_entry, "runtime_data", None)
        message = "This TV is unavailable. Check that the integration is loaded."
        if box is not None:
            try:
                elapsed, attempts = await box.probe_connection()
            except ApiError as exc:
                if exc.status == 401:
                    message = "The TV rejected pairing. Follow the Home Assistant prompt to pair again."
                else:
                    message = {
                        "TV unloaded": "The TV was removed or reloaded. Open its settings again.",
                        "certificate changed": "The TV certificate changed. Check the fingerprint on the TV before pairing again.",
                        "not https": "The secure connection failed. Check the Herald port on the TV.",
                        "connection refused": "Connection refused. Open Herald on the TV and check the port.",
                        "network unreachable": "Network unreachable. Check the TV’s network and address.",
                        "host lookup failed": "Home Assistant can’t find the TV by name. Check the hostname and your network.",
                        "connection timed out": "No reply in time. Check whether the TV is awake and online.",
                        "connection dropped": "The connection dropped before the full reply arrived. Check the network and try again.",
                    }.get(exc.error, "The status check failed. Check the TV and download its diagnostics for details.")
                    if exc.error not in ("TV unloaded", "certificate changed", "not https"):
                        message += camera_test.last_screen_summary(box)
            else:
                retry = " after one retry" if attempts > 1 else ""
                message = f"Connected and authenticated in {elapsed} ms{retry}."
                integration = await async_get_integration(self.hass, DOMAIN)
                message += "\n\n" + camera_test.setup_summary(box, integration.version)
                message += "\n\n" + box.monitor_report.summary()
        return self.async_show_form(
            step_id="connection_test", data_schema=vol.Schema({}),
            description_placeholders={"tv": self.config_entry.title, "result": message},
        )

    def _cancel_camera_check(self):
        task = getattr(self, "_camera_check", None)
        if task is not None and not task.done():
            task.cancel()
        self._camera_check = None
        self._camera_check_run_id = None
        self._camera_check_kind = None
        self._camera_result = None
        self._camera_result_run_id = None
        self._camera_overlay_visible = "unknown"
        self._camera_playback_continued = "unknown"

    def _camera_confirm_schema(self, *, default_action="confirm"):
        return vol.Schema({
            vol.Required(
                "overlay_visible",
                default=getattr(self, "_camera_overlay_visible", "unknown"),
            ): selector.SelectSelector(
                selector.SelectSelectorConfig(
                    options=_CAMERA_VISIBLE_OPTIONS,
                    mode=selector.SelectSelectorMode.DROPDOWN,
                )
            ),
            vol.Required(
                "playback_continued",
                default=getattr(self, "_camera_playback_continued", "unknown"),
            ): selector.SelectSelector(
                selector.SelectSelectorConfig(
                    options=_CAMERA_PLAYBACK_OPTIONS,
                    mode=selector.SelectSelectorMode.DROPDOWN,
                )
            ),
            vol.Required("next_action", default=default_action): selector.SelectSelector(
                selector.SelectSelectorConfig(
                    options=_CAMERA_NEXT_OPTIONS,
                    mode=selector.SelectSelectorMode.DROPDOWN,
                )
            ),
        })

    def _clear_camera_trial(self):
        self._trial_rows = []
        self._trial_modes = []
        self._trial_warned = False
        self._trial_box = self._trial_camera_id = self._trial_stream = None

    async def async_step_camera_test(self, user_input=None):
        self._clear_camera_trial()
        box = getattr(self.config_entry, "runtime_data", None)
        routes = camera_test.available_routes(self.hass, box)
        is_webos = camera_test.is_webos_box(box)
        if user_input is not None:
            self._cancel_camera_check()
            run_id = getattr(self, "_camera_run_seq", 0) + 1
            self._camera_run_seq = run_id
            route = user_input.get("route", "auto")
            still = user_input.get("still")
            self._camera_last_input = {
                "camera": user_input["camera"],
                "route": route,
                "still": still,
            }
            trial = user_input.get("trial", "quick")
            if is_webos and trial != "quick":
                self._trial_modes = list(camera_test.PLAYBACK_MODES) if trial == "compare_modes" else [trial]
                self._trial_seconds = 30
                self._trial_box = box
                self._trial_stream = webos_playback._box_stream(box)
                record = er.async_get(self.hass).async_get(user_input["camera"])
                self._trial_camera_id = record.id if record else None
                return await self.async_step_camera_trial()
            self._camera_check_run_id = run_id
            if route == camera_test.COMPARE_ROUTE and is_webos:
                self._camera_check_kind = "compare"
                coro = camera_test.compare(
                    self.hass, self.config_entry, user_input["camera"],
                    self.context.get("user_id"), still,
                )
            elif is_webos:
                self._camera_check_kind = "webos_single"
                coro = camera_test.run_route(
                    self.hass, self.config_entry, user_input["camera"],
                    self.context.get("user_id"), route, still,
                )
            else:
                self._camera_check_kind = "single"
                coro = camera_test.run(
                    self.hass, self.config_entry, user_input["camera"],
                    self.context.get("user_id"), route, still,
                )
            self._camera_check = self.hass.async_create_task(coro)
            return await self.async_step_camera_wait()
        self._cancel_camera_check()
        fields = {
            vol.Required("camera"): selector.EntitySelector({"domain": "camera"}),
            vol.Optional("route", default="auto"): selector.SelectSelector({
                "options": [{"label": label, "value": value}
                            for value, label in routes.items()],
                "mode": "dropdown",
            }),
            vol.Optional("still"): selector.EntitySelector({"domain": "camera"}),
        }
        if is_webos:
            fields[vol.Optional("trial", default="quick")] = _trial_select(
                ["quick", "compare_modes", *camera_test.PLAYBACK_MODES]
            )
        schema = vol.Schema(fields)
        last = getattr(self, "_camera_last_input", None)
        if isinstance(last, dict) and isinstance(last.get("camera"), str):
            suggested = {
                "camera": last["camera"],
                "route": last["route"] if last.get("route") in routes else "auto",
            }
            if last.get("still"):
                suggested["still"] = last["still"]
            schema = self.add_suggested_values_to_schema(schema, suggested)
        return self.async_show_form(
            step_id="camera_test",
            data_schema=schema,
            description_placeholders={"tv": self.config_entry.title},
        )

    async def async_step_camera_wait(self, user_input=None):
        task = getattr(self, "_camera_check", None)
        run_id = getattr(self, "_camera_check_run_id", None)
        if task is None or run_id != getattr(self, "_camera_run_seq", None):
            self._camera_result = None
            self._camera_result_run_id = None
            return self.async_show_progress_done(next_step_id="camera_result")
        if not task.done():
            action = (
                "comparing_camera"
                if getattr(self, "_camera_check_kind", None) == "compare"
                else "checking_camera"
            )
            return self.async_show_progress(
                step_id="camera_wait", progress_action=action,
                progress_task=task,
            )
        if task.cancelled():
            self._camera_result = None
        else:
            try:
                self._camera_result = task.result()
            except Exception:  # noqa: BLE001 - discard failed check cleanly
                self._camera_result = None
        self._camera_result_run_id = run_id
        if self._camera_result is not None and getattr(self, "_camera_check_kind", None) == "compare":
            return self.async_show_progress_done(next_step_id="camera_compare_result")
        if getattr(self, "_camera_check_kind", None) == "playback":
            return self.async_show_progress_done(next_step_id="camera_trial_result")
        return self.async_show_progress_done(next_step_id="camera_result")

    def _trial_current(self):
        box = camera_test._active_box(self.hass, self.config_entry)
        if not box or box is not self._trial_box or webos_playback._box_stream(box) != self._trial_stream:
            return False
        entity = self._camera_last_input["camera"]
        record = er.async_get(self.hass).async_get(entity)
        return (record.id if record else None) == self._trial_camera_id

    async def async_step_camera_trial(self, user_input=None):
        if not self._trial_current():
            return await self.async_step_camera_unavailable()
        if not self._trial_modes:
            return await self.async_step_camera_trial_summary()
        mode = self._trial_modes[0]
        if user_input is not None:
            action = user_input["next_action"]
            if action == "stop":
                return await self.async_step_init()
            if action == "skip":
                self._trial_modes.pop(0)
                return await self.async_step_camera_trial()
            self._trial_seconds = int(user_input["seconds"])
            self._cancel_camera_check()
            self._camera_run_seq += 1
            self._camera_check_run_id = self._camera_run_seq
            self._camera_check_kind = "playback"
            self._camera_check = self.hass.async_create_task(camera_test.run_playback_trial(
                self.hass, self.config_entry, self._camera_last_input["camera"], self.context.get("user_id"),
                mode, self._trial_seconds, self._camera_last_input["still"],
            ))
            return await self.async_step_camera_wait()
        return self.async_show_form(
            step_id="camera_trial",
            description_placeholders={"tv": self._menu_name(), "mode": camera_test.PLAYBACK_MODES[mode]},
            data_schema=vol.Schema({
                vol.Required("seconds", default=str(self._trial_seconds)): selector.SelectSelector(
                    {"options": ["30", "60"], "mode": "dropdown"}
                ),
                vol.Required("next_action", default="start"): _trial_select(["start", "skip", "stop"]),
            }),
        )

    async def async_step_camera_trial_result(self, user_input=None):
        row = self._current_camera_result()
        if not row or not self._trial_current():
            return await self.async_step_camera_unavailable()
        if user_input is not None:
            action = user_input["next_action"]
            self._cancel_camera_check()
            if action == "stop":
                return await self.async_step_init()
            if action != "retry":
                row.update({k: user_input[k] for k in ("placement", "continued", "smooth")})
                self._trial_rows.append(row)
                self._trial_modes.pop(0)
                if camera_test.trial_recommendation([row]):
                    self._trial_box.last_camera_test = camera_test.trial_summary(row)
            return await self.async_step_camera_trial()
        return self.async_show_form(
            step_id="camera_trial_result",
            description_placeholders={"result": camera_test.trial_summary(row)},
            data_schema=vol.Schema({
                vol.Required("placement", default="unknown"): _trial_select(["unknown", "card", "origin", "empty"]),
                vol.Required("continued", default="unknown"): _trial_select(["unknown", "yes", "no"]),
                vol.Required("smooth", default="unknown"): _trial_select(["unknown", "yes", "no"]),
                vol.Required("next_action", default="continue"): _trial_select(["continue", "retry", "stop"]),
            }),
        )

    async def async_step_camera_trial_summary(self, user_input=None):
        if not self._trial_current() or not self._trial_rows:
            return await self.async_step_camera_test()
        camera = self._camera_last_input["camera"]
        if user_input is not None:
            action = user_input["next_action"]
            if action == "again":
                return await self.async_step_camera_test()
            if action == "done":
                return await self.async_step_init()
            try:
                await camera_test.services.check_camera(self.hass, camera, self.context.get("user_id"))
            except HomeAssistantError:
                return await self.async_step_camera_unavailable()
            if not self._trial_current() or not self.hass.states.get(camera):
                return await self.async_step_camera_unavailable()

        # Read the current camera choices and TV target after the permission check.
        best = camera_test.trial_recommendation(self._trial_rows)
        actions = ["done", "again"]
        message = "No confirmed match. Check picture position, programme playback and motion, then try again."
        choices = webos_playback.camera_choices(self.config_entry)
        key = self._trial_camera_id
        warn = False
        if best:
            mode = best["mode"]
            message = (
                f"**{camera_test.PLAYBACK_MODES[mode]}** kept the picture in the card "
                "and the programme playing with acceptable motion."
            )
            if key and (key in choices or len(choices) < webos_playback.MAX_CAMERA_CHOICES):
                actions.append("save")
                if mode != "protect" and webos_playback.configured_mode(self.config_entry) == "protect":
                    warn = True
                    message += " Saving overrides Protect for this camera and may interrupt the programme."
            elif not key:
                message += " This camera has no permanent registry entry. Use an automation instead."
            else:
                message += " Clear a saved choice in Camera playback before saving another."
            if self._trial_box.device_id:
                actions.append("copy")
        if user_input is not None:
            if action not in actions:
                return await self.async_step_camera_unavailable()
            # If Protect became the default while this screen was open, show
            # the warning and let the user confirm before overriding it.
            if action == "save" and (not warn or self._trial_warned):
                choices[key] = mode
                data = self._merge_options({webos_playback.OPT_CAMERA_CHOICES: choices})
                self._clear_camera_trial()
                return self.async_create_entry(title="", data=data)
            if action == "copy":
                message += (
                    "\n\n```yaml\naction: herald.show_card\ndata:\n"
                    f"  device_id: [{json.dumps(self._trial_box.device_id)}]\n"
                    f"  webos_playback: {mode}\n  video:\n    camera: {camera}\n    muted: true\n```"
                )
        self._trial_warned = warn
        return self.async_show_form(
            step_id="camera_trial_summary",
            description_placeholders={
                "results": "\n\n".join(camera_test.trial_summary(r) for r in self._trial_rows),
                "suggestion": message,
            },
            data_schema=vol.Schema({vol.Required("next_action", default="done"): _trial_select(actions)}),
        )

    def _current_camera_result(self):
        expected = getattr(self, "_camera_run_seq", None)
        return (
            self._camera_result
            if getattr(self, "_camera_result_run_id", None) == expected
            else None
        )

    async def _webos_camera_confirm_step(self, step_id, formatter, result, user_input):
        if result is None:
            if user_input is not None:
                self._cancel_camera_check()
                return await self.async_step_init()
            return self.async_show_form(step_id="camera_unavailable", data_schema=vol.Schema({}))
        if user_input is not None:
            self._camera_overlay_visible = camera_test.normalize_confirm(
                user_input.get("overlay_visible")
            )
            self._camera_playback_continued = camera_test.normalize_confirm(
                user_input.get("playback_continued")
            )
            action = user_input.get("next_action", "done")
            if action == "rerun":
                self._cancel_camera_check()
                return await self.async_step_camera_test()
            if action == "done":
                self._cancel_camera_check()
                return await self.async_step_init()
        placeholders = formatter(
            result,
            overlay_visible=getattr(self, "_camera_overlay_visible", "unknown"),
            playback_continued=getattr(self, "_camera_playback_continued", "unknown"),
        )
        default_action = "done" if user_input is not None else "confirm"
        return self.async_show_form(
            step_id=step_id,
            data_schema=self._camera_confirm_schema(default_action=default_action),
            description_placeholders=placeholders,
        )

    async def async_step_camera_result(self, user_input=None):
        result = self._current_camera_result()
        if getattr(self, "_camera_check_kind", None) != "webos_single":
            if user_input is not None:
                self._cancel_camera_check()
                return await self.async_step_init()
            if result is None:
                return self.async_show_form(step_id="camera_unavailable", data_schema=vol.Schema({}))
            return self.async_show_form(
                step_id="camera_result", data_schema=vol.Schema({}), description_placeholders=result
            )
        return await self._webos_camera_confirm_step(
            "camera_result", camera_test.format_single_webos, result, user_input
        )

    async def async_step_camera_compare_result(self, user_input=None):
        return await self._webos_camera_confirm_step(
            "camera_compare_result", camera_test.format_comparison, self._current_camera_result(), user_input
        )

    async def async_step_camera_unavailable(self, user_input=None):
        self._cancel_camera_check()
        return await self.async_step_init()

    async def async_step_remote_keys(self, user_input=None):
        self._rk_edit_id = None
        self._rk_pending = None
        box = getattr(self.config_entry, "runtime_data", None)
        if box is not None and box.remote_keys is None:
            await box.async_refresh_remote_keys()
        keys = (
            (box.remote_keys or {}).get("keys")
            if box is not None and isinstance(box.remote_keys, dict)
            else []
        )
        menu = ["remote_keys_add"]
        if keys:
            menu.extend(["remote_keys_edit", "remote_keys_remove"])
        return self.async_show_menu(step_id="remote_keys", menu_options=[*menu, "tv_settings"])

    async def async_step_remote_keys_add(self, user_input=None):
        errors: dict[str, str] = {}
        if user_input is not None:
            box = getattr(self.config_entry, "runtime_data", None)
            if box is None:
                errors["base"] = "tv_unreachable"
            else:
                try:
                    self._rk_learned = await box.request(
                        "POST", "remote_keys/learn", {"timeout": 20}
                    )
                except ApiError as exc:
                    if exc.status == 408:
                        errors["base"] = "no_key"
                    elif exc.status == 409 and exc.error == "shortcut off":
                        errors["base"] = "shortcut_off"
                    elif exc.status == 409 and exc.error == "shortcuts paused":
                        errors["base"] = "shortcuts_paused"
                    elif exc.status == 409 and exc.error == "learning":
                        errors["base"] = "learning"
                    else:
                        errors["base"] = "tv_unreachable"
                else:
                    return await self.async_step_remote_keys_name()
        return self.async_show_form(
            step_id="remote_keys_add",
            data_schema=vol.Schema({}),
            errors=errors,
        )

    async def async_step_remote_keys_name(self, user_input=None):
        box = getattr(self.config_entry, "runtime_data", None)
        learned = getattr(self, "_rk_learned", None) or {}
        has_device = bool(learned.get("device"))
        errors: dict[str, str] = {}
        if user_input is not None:
            if box is None:
                errors["base"] = "tv_unreachable"
            else:
                if box.remote_keys is None:
                    await box.async_refresh_remote_keys()
                doc = (
                    box.remote_keys
                    if isinstance(box.remote_keys, dict)
                    else {"revision": 0, "keys": []}
                )
                current_keys = list(doc.get("keys") or [])
                taken = {
                    item["id"]
                    for item in current_keys
                    if isinstance(item, dict) and isinstance(item.get("id"), str)
                }
                name = str(user_input.get("name") or "").strip()
                mapping = {
                    "id": remote_key_id(name, taken),
                    "name": name,
                    "key_code": learned.get("key_code"),
                    "device": (
                        learned.get("device")
                        if has_device and user_input.get("only_this_remote")
                        else None
                    ),
                    "device_name": learned.get("device_name"),
                    "press": user_input.get("press", "event"),
                    "hold": user_input.get("hold", "none"),
                    "double": user_input.get("double", "none"),
                    "keep_normal": bool(user_input.get("keep_normal", False)) and _keeps_normal_action(box),
                }
                kinds = self._rk_kinds(user_input)
                if "tile" in kinds.values() and not remote_actions.tile_choices(self.hass, self.config_entry.options):
                    errors["base"] = "no_tiles"
                elif kinds:
                    return await self._rk_choose_targets(
                        doc.get("revision", 0), [*current_keys, mapping], mapping, kinds, {}
                    )
                else:
                    try:
                        await box.request(
                            "PUT",
                            "remote_keys",
                            {"revision": doc.get("revision", 0), "keys": [*current_keys, mapping]},
                        )
                    except ApiError as exc:
                        errors["base"] = _remote_keys_put_error(exc)
                    else:
                        await box.async_refresh_remote_keys()
                        return self.async_create_entry(
                            data=remote_actions.updated(self.config_entry.options, mapping["id"], None)
                        )
        defaults = (
            dict(user_input)
            if user_input is not None
            else {
                "name": learned.get("key_name") or f"Key {learned.get('key_code', '')}".strip(),
                "press": "event",
                "hold": "none",
                "double": "none",
                "keep_normal": False,
                "only_this_remote": False,
            }
        )
        return self.async_show_form(
            step_id="remote_keys_name",
            data_schema=_remote_key_form_schema(
                defaults, has_device=has_device, can_keep=_keeps_normal_action(box)
            ),
            errors=errors,
        )

    async def _load_remote_keys_doc(self):
        box = getattr(self.config_entry, "runtime_data", None)
        if box is not None and box.remote_keys is None:
            await box.async_refresh_remote_keys()
        doc = (
            box.remote_keys
            if box is not None and isinstance(box.remote_keys, dict)
            else {"revision": 0, "keys": []}
        )
        return box, doc, list(doc.get("keys") or [])

    def _remote_key_picker_form(self, step_id, current_keys, errors):
        options = [
            selector.SelectOptionDict(
                value=item["id"], label=item.get("name") or item["id"]
            )
            for item in current_keys
            if isinstance(item, dict) and isinstance(item.get("id"), str)
        ]
        return self.async_show_form(
            step_id=step_id,
            data_schema=vol.Schema(
                {
                    vol.Required("key"): selector.SelectSelector(
                        selector.SelectSelectorConfig(
                            options=options,
                            mode=selector.SelectSelectorMode.DROPDOWN,
                        )
                    )
                }
            ),
            errors=errors,
        )

    async def async_step_remote_keys_edit(self, user_input=None):
        box, doc, current_keys = await self._load_remote_keys_doc()
        edit_id = getattr(self, "_rk_edit_id", None)
        errors: dict[str, str] = {}
        if edit_id is None:
            if user_input is not None:
                chosen = user_input.get("key")
                if any(
                    isinstance(item, dict) and item.get("id") == chosen
                    for item in current_keys
                ):
                    self._rk_edit_id = chosen
                    edit_id = chosen
                    user_input = None
                else:
                    errors["base"] = "revision_changed"
            if edit_id is None:
                return self._remote_key_picker_form("remote_keys_edit", current_keys, errors)
        existing = next(
            (
                item
                for item in current_keys
                if isinstance(item, dict) and item.get("id") == edit_id
            ),
            None,
        )
        if existing is None:
            self._rk_edit_id = None
            return await self.async_step_remote_keys()
        has_device = bool(existing.get("device"))
        binding = remote_actions.bindings(self.config_entry.options).get(edit_id)
        if not remote_actions.matches(binding, existing):
            binding = None
        if user_input is not None:
            if box is None:
                errors["base"] = "tv_unreachable"
            else:
                updated = {
                    "id": existing["id"],
                    "name": str(user_input.get("name") or "").strip(),
                    "key_code": existing.get("key_code"),
                    "device": (
                        existing.get("device")
                        if has_device and user_input.get("only_this_remote")
                        else None
                    ),
                    "device_name": existing.get("device_name"),
                    "press": user_input.get("press", "none"),
                    "hold": user_input.get("hold", "none"),
                    "double": user_input.get("double", "none"),
                    "keep_normal": bool(user_input.get("keep_normal", False)) and _keeps_normal_action(box),
                }
                new_keys = [
                    updated if isinstance(item, dict) and item.get("id") == edit_id else item
                    for item in current_keys
                ]
                kinds = self._rk_kinds(user_input)
                if "tile" in kinds.values() and not remote_actions.tile_choices(self.hass, self.config_entry.options):
                    errors["base"] = "no_tiles"
                elif kinds:
                    targets = {
                        slot: remote_actions.slot_value(binding[slot])
                        for slot, kind in kinds.items()
                        if binding and slot in binding and binding[slot]["type"] == kind
                    }
                    return await self._rk_choose_targets(doc.get("revision", 0), new_keys, updated, kinds, targets)
                else:
                    try:
                        await box.request(
                            "PUT",
                            "remote_keys",
                            {"revision": doc.get("revision", 0), "keys": new_keys},
                        )
                    except ApiError as exc:
                        errors["base"] = _remote_keys_put_error(exc)
                    else:
                        self._rk_edit_id = None
                        await box.async_refresh_remote_keys()
                        return self.async_create_entry(
                            data=remote_actions.updated(self.config_entry.options, edit_id, None)
                        )
        if user_input is not None:
            defaults = dict(user_input)
        else:
            defaults = {**existing, "only_this_remote": has_device}
            for slot in remote_actions.SLOTS:
                if existing.get(slot) == "event" and binding and slot in binding:
                    defaults[slot] = binding[slot]["type"]
        return self.async_show_form(
            step_id="remote_keys_edit",
            data_schema=_remote_key_form_schema(
                defaults, has_device=has_device, can_keep=_keeps_normal_action(box)
            ),
            errors=errors,
        )

    @staticmethod
    def _rk_kinds(user_input):
        """Gestures set to a Quick Controls tile or a Home Assistant action (PLAN-20261224-remote-key-actions)."""
        return {
            slot: user_input[slot]
            for slot in remote_actions.SLOTS
            if user_input.get(slot) in remote_actions.KINDS
        }

    async def _rk_choose_targets(self, revision, keys, mapping, kinds, targets):
        # The TV sends these gestures to Home Assistant, which runs the chosen tile or action.
        for slot in kinds:
            mapping[slot] = "event"
        self._rk_pending = {
            "revision": revision,
            "keys": keys,
            "mapping": mapping,
            "kinds": kinds,
            "targets": targets,
        }
        return await self.async_step_remote_keys_actions()

    def _slot_offers(self, kinds, saved):
        """Per gesture, the tiles or Herald actions it can run now, with a saved app or tour the TV doesn't list."""
        box = getattr(self.config_entry, "runtime_data", None)
        offers = {}
        for slot, kind in kinds.items():
            if kind == "tile":
                offers[slot] = remote_actions.tile_choices(self.hass, self.config_entry.options)
            elif kind == "herald" and box is not None:
                offers[slot] = herald_actions.choices(box, saved.get(slot))
            else:
                offers[slot] = []
        return offers

    @staticmethod
    def _slot_ok(kind, value, offers):
        if not isinstance(value, str):
            return False
        if kind == "action":
            return value.split(".", 1)[0] in remote_actions.ACTION_SERVICES
        return value in {option for option, _label in offers}

    @staticmethod
    def _slot_selector(kind, offers):
        if kind == "action":
            return selector.EntitySelector(selector.EntitySelectorConfig(domain=remote_actions.ACTION_DOMAINS))
        return selector.SelectSelector(selector.SelectSelectorConfig(
            options=[selector.SelectOptionDict(value=value, label=label) for value, label in offers],
            mode=selector.SelectSelectorMode.DROPDOWN,
        ))

    async def async_step_remote_keys_actions(self, user_input=None):
        pending = getattr(self, "_rk_pending", None)
        if pending is None:
            return await self.async_step_remote_keys()
        kinds = pending["kinds"]
        offers = self._slot_offers(kinds, pending["targets"])
        errors: dict[str, str] = {}
        if user_input is not None:
            valid = all(
                self._slot_ok(kind, user_input.get(slot), offers[slot]) for slot, kind in kinds.items()
            )
            box = getattr(self.config_entry, "runtime_data", None)
            if not valid:
                errors["base"] = "bad_target"
            elif box is None:
                errors["base"] = "tv_unreachable"
            else:
                try:
                    await box.request(
                        "PUT",
                        "remote_keys",
                        {"revision": pending["revision"], "keys": pending["keys"]},
                    )
                except ApiError as exc:
                    errors["base"] = _remote_keys_put_error(exc)
                else:
                    await box.async_refresh_remote_keys()
                    mapping = pending["mapping"]
                    binding = {
                        "key_code": mapping["key_code"],
                        "device": mapping["device"],
                        **{
                            slot: remote_actions.slot_target(kind, user_input[slot])
                            for slot, kind in kinds.items()
                        },
                    }
                    self._rk_pending = None
                    self._rk_edit_id = None
                    return self.async_create_entry(
                        data=remote_actions.updated(self.config_entry.options, mapping["id"], binding)
                    )
        chosen = dict(pending["targets"])
        if user_input is not None:
            chosen.update({slot: value for slot, value in user_input.items() if isinstance(value, str)})
        fields: dict = {}
        for slot in remote_actions.SLOTS:
            kind = kinds.get(slot)
            if kind is None:
                continue
            field_selector = self._slot_selector(kind, offers[slot])
            if slot in chosen and self._slot_ok(kind, chosen[slot], offers[slot]):
                fields[vol.Required(slot, default=chosen[slot])] = field_selector
            else:
                fields[vol.Required(slot)] = field_selector
        return self.async_show_form(
            step_id="remote_keys_actions",
            data_schema=vol.Schema(fields),
            errors=errors,
        )

    async def async_step_remote_keys_remove(self, user_input=None):
        box, doc, current_keys = await self._load_remote_keys_doc()
        errors: dict[str, str] = {}
        if user_input is not None:
            if box is None:
                errors["base"] = "tv_unreachable"
            else:
                chosen = user_input.get("key")
                new_keys = [
                    item
                    for item in current_keys
                    if not (isinstance(item, dict) and item.get("id") == chosen)
                ]
                try:
                    await box.request(
                        "PUT",
                        "remote_keys",
                        {"revision": doc.get("revision", 0), "keys": new_keys},
                    )
                except ApiError as exc:
                    errors["base"] = _remote_keys_put_error(exc)
                else:
                    await box.async_refresh_remote_keys()
                    return self.async_create_entry(
                        data=remote_actions.updated(self.config_entry.options, chosen, None)
                    )
        return self._remote_key_picker_form("remote_keys_remove", current_keys, errors)

    def _sync_settings_entry_pro_option(self, token: str | None) -> None:
        settings_entry = self.hass.config_entries.async_entry_for_domain_unique_id(DOMAIN, SPEAKERS)
        if settings_entry is None or settings_entry.entry_id == self.config_entry.entry_id:
            return
        opts = dict(settings_entry.options)
        if token:
            opts["pro_license_token"] = token
        else:
            opts.pop("pro_license_token", None)
        self.hass.config_entries.async_update_entry(settings_entry, options=opts)

    async def async_step_tv_control(self, user_input=None):
        old = self.config_entry.options or {}
        if user_input is not None:
            return self.async_create_entry(
                title="",
                data=self._merge_options(
                    {
                        "tv_volume_enabled": bool(
                            user_input.get("tv_volume_enabled", False)
                        )
                    }
                ),
            )
        box = getattr(self.config_entry, "runtime_data", None)
        data = box.data if box is not None and isinstance(box.data, dict) else {}
        tv_edition = data.get("edition")
        remote_keys = data.get("remote_keys_v1") is True
        if tv_edition == "play":
            edition_note = (
                "This TV runs the Google Play edition. With Pro, you can control playback, "
                "open apps and use deep links from Home Assistant."
            )
            if remote_keys and shortcut_provider(data) == "builtin":
                edition_note += (
                    " Remote keys are built in. Turn them on on the TV under Remote. "
                    "With Pro, Home and Back work too."
                )
            elif remote_keys:
                edition_note += (
                    " The Herald Remote Keys add-on adds remote keys and, with Pro, Home and Back."
                )
            else:
                edition_note += (
                    " For remote keys and, with Pro, Home and Back, install Herald Remote Keys "
                    "from Google Play on the TV."
                )
        elif tv_edition in ("tizen", "webos"):
            if tv_edition == "tizen":
                edition_note = (
                    "This TV runs Herald for Tizen. Display cards, chimes and local pairing run directly on the TV without Android ADB."
                )
            else:
                edition_note = (
                    "This TV runs Herald for webOS. Display cards, chimes and local pairing run directly on the TV without Android ADB."
                )
        elif tv_edition == "remote_shortcut" or data.get("tv_state_v1") is True:
            edition_note = (
                "The Remote shortcut edition can show the current app, what’s playing and artwork. "
                "You can also set up remote keys. With Pro, you can control playback, open apps "
                "and use deep links, Home and Back."
            )
        elif tv_edition == "standard" and remote_keys:
            edition_note = (
                "The Standard edition supports playback controls, app launch and deep links with Pro. "
                "The Herald Remote Keys add-on adds remote keys and, with Pro, Home and Back. "
                "For the current app, media details and artwork, install the Remote shortcut APK over Herald "
                "or choose it in TV settings → TV app updates (ADB)."
            )
        elif tv_edition == "standard":
            edition_note = (
                "The Standard edition supports playback controls, app launch and deep links with Pro. "
                "For remote keys, current app, media details, artwork and Pro Home and Back commands, "
                "install the Remote shortcut APK over Herald or choose it in TV settings → TV app updates (ADB)."
            )
        else:
            edition_note = ""
        cur_volume = bool(old.get("tv_volume_enabled", False))
        schema = vol.Schema(
            {
                vol.Optional(
                    "tv_volume_enabled", default=cur_volume
                ): selector.BooleanSelector(),
            }
        )
        return self.async_show_form(
            step_id="tv_control",
            data_schema=schema,
            description_placeholders={"edition_note": edition_note},
        )

    async def async_step_offline_warnings(self, user_input=None):
        if user_input is not None:
            return self.async_create_entry(
                title="",
                data=self._merge_options(
                    {
                        "offline_warnings_enabled": bool(
                            user_input.get("offline_warnings_enabled", True)
                        )
                    }
                ),
            )
        cur = offline_warnings_enabled(self.config_entry)
        schema = vol.Schema(
            {
                vol.Optional(
                    "offline_warnings_enabled", default=cur
                ): selector.BooleanSelector(),
            }
        )
        return self.async_show_form(
            step_id="offline_warnings",
            data_schema=schema,
            description_placeholders={"name": self._menu_name()},
        )

    async def async_step_pages(self, user_input=None):
        saved = pages.configured(self.config_entry.options)
        menu = ["pages_add"] if len(saved) < len(pages.SLOTS) else []
        if saved:
            menu.extend(["pages_edit", "pages_remove"])
        return self.async_show_menu(
            step_id="pages", menu_options=[*menu, "tv_settings"],
            description_placeholders={"name": self._menu_name()},
        )

    def _page_form(self, step_id, user_input, slot=None):
        """Name and address of a page. The TV and its license are checked when the form opens and on submit."""
        saved = pages.configured(self.config_entry.options)
        errors = {}
        problem = pages.problem(getattr(self.config_entry, "runtime_data", None))
        if problem:
            errors["base"] = problem
        elif slot is None and len(saved) == len(pages.SLOTS):
            errors["base"] = "pages_full"
        if user_input is not None:
            name, url = user_input["name"].strip(), user_input["url"].strip()
            if not pages.valid_name(name):
                errors["name"] = "page_name"
            elif any(page["name"].casefold() == name.casefold() for n, page in saved.items() if n != slot):
                errors["name"] = "page_name_taken"
            if not pages.valid_url(url):
                errors["url"] = "page_url"
            if not errors:
                return self.async_create_entry(title="", data=self._merge_options(
                    {pages.OPTION: pages.with_page(self.config_entry.options, name, url, slot)}
                ))
        schema = vol.Schema({
            vol.Required("name"): selector.TextSelector(),
            vol.Required("url"): selector.TextSelector({"type": "url"}),
        })
        return self.async_show_form(
            step_id=step_id,
            data_schema=self.add_suggested_values_to_schema(schema, user_input or saved.get(slot)),
            errors=errors,
        )

    def _page_choice(self, step_id):
        options = [
            selector.SelectOptionDict(value=str(slot), label=page["name"])
            for slot, page in pages.configured(self.config_entry.options).items()
        ]
        return self.async_show_form(
            step_id=step_id,
            data_schema=vol.Schema({
                vol.Required("page"): selector.SelectSelector(
                    selector.SelectSelectorConfig(options=options, mode=selector.SelectSelectorMode.DROPDOWN)
                )
            }),
        )

    async def async_step_pages_add(self, user_input=None):
        return self._page_form("pages_add", user_input)

    async def async_step_pages_edit(self, user_input=None):
        if user_input is None:
            return self._page_choice("pages_edit")
        self._page_slot = int(user_input["page"])
        return await self.async_step_pages_change()

    async def async_step_pages_change(self, user_input=None):
        slot = self._page_slot
        if slot not in pages.configured(self.config_entry.options):
            return await self.async_step_pages()
        return self._page_form("pages_change", user_input, slot)

    async def async_step_pages_remove(self, user_input=None):
        if user_input is None:
            return self._page_choice("pages_remove")
        return self.async_create_entry(title="", data=self._merge_options(
            {pages.OPTION: pages.without_page(self.config_entry.options, int(user_input["page"]))}
        ))

    async def async_step_lg_wake(self, user_input=None):
        matched = lg_wake.matched_entity(self.hass, self.config_entry)
        if user_input is not None:
            chosen = user_input.get(lg_wake.ENTITY_OPTION)
            updates = {lg_wake.OPTION: bool(user_input.get(lg_wake.OPTION, True))}
            # Keep only a choice that differs from the TV found at the same address.
            if chosen and chosen != matched:
                updates[lg_wake.ENTITY_OPTION] = chosen
            return self.async_create_entry(
                title="", data=self._merge_options(updates, remove=(lg_wake.ENTITY_OPTION,))
            )
        schema = vol.Schema(
            {
                vol.Optional(
                    lg_wake.OPTION, default=lg_wake.enabled(self.config_entry)
                ): selector.BooleanSelector(),
                vol.Optional(
                    lg_wake.ENTITY_OPTION,
                    description={"suggested_value": lg_wake.lg_entity(self.hass, self.config_entry)},
                ): selector.EntitySelector(
                    selector.EntitySelectorConfig(domain="media_player", integration=lg_wake.LG_DOMAIN)
                ),
            }
        )
        return self.async_show_form(
            step_id="lg_wake",
            data_schema=schema,
            description_placeholders={"name": self._menu_name()},
        )

    async def async_step_tv_power(self, user_input=None):
        errors: dict[str, str] = {}
        linked = tv_power.linked_entity(self.hass, self.config_entry)
        mac = (self.config_entry.options or {}).get(tv_power.MAC_OPTION)
        if user_input is not None:
            linked = user_input.get(tv_power.ENTITY_OPTION)
            mac = (user_input.get(tv_power.MAC_OPTION) or "").strip()
            clean = tv_power.clean_mac(mac)
            if mac and not clean:
                errors[tv_power.MAC_OPTION] = "invalid_mac"
            else:
                updates = {tv_power.MAC_OPTION: clean} if clean else {}
                # Keep only a choice that differs from the TV found at the same address.
                if linked and linked != tv_power.matched_entity(self.hass, self.config_entry):
                    updates[tv_power.ENTITY_OPTION] = linked
                return self.async_create_entry(
                    title="",
                    data=self._merge_options(updates, remove=(tv_power.ENTITY_OPTION, tv_power.MAC_OPTION)),
                )
        own = [e.entity_id for e in er.async_get(self.hass).entities.values() if e.platform == DOMAIN]
        schema = vol.Schema(
            {
                vol.Optional(
                    tv_power.ENTITY_OPTION, description={"suggested_value": linked}
                ): selector.EntitySelector(
                    selector.EntitySelectorConfig(domain=list(tv_power.DOMAINS), exclude_entities=own)
                ),
                vol.Optional(
                    tv_power.MAC_OPTION, description={"suggested_value": mac}
                ): selector.TextSelector(),
            }
        )
        return self.async_show_form(
            step_id="tv_power",
            data_schema=schema,
            errors=errors,
            description_placeholders={"name": self._menu_name()},
        )

    async def async_step_webos_playback(self, user_input=None):
        box = getattr(self.config_entry, "runtime_data", None)
        is_webos = webos_playback.is_webos_box(box)
        errors: dict[str, str] = {}
        cur_mode = webos_playback.configured_mode(self.config_entry)
        cur_adaptive = webos_playback.adaptive_enabled(self.config_entry)
        choices = webos_playback.camera_choices(self.config_entry)
        history = webos_playback.ensure(box) if is_webos else None
        adaptive_count = history.active_count() if history is not None else 0

        if not is_webos:
            errors["base"] = "webos_only"
        elif user_input is not None:
            mode = str(user_input.get(webos_playback.OPT_PLAYBACK, cur_mode))
            if mode not in const.WEBOS_PLAYBACK_MODES:
                errors[webos_playback.OPT_PLAYBACK] = "webos_only"
            adaptive = bool(user_input.get(webos_playback.OPT_ADAPTIVE, cur_adaptive))
            reset_history = bool(user_input.get("reset_webos_history", False))
            if not errors:
                if history is not None and (reset_history or not adaptive):
                    history.reset()
                updates = {webos_playback.OPT_PLAYBACK: mode, webos_playback.OPT_ADAPTIVE: adaptive}
                reset = user_input.get("forget_camera")
                if reset:
                    if reset == "all":
                        choices.clear()
                    else:
                        choices.pop(reset, None)
                    updates[webos_playback.OPT_CAMERA_CHOICES] = choices
                return self.async_create_entry(title="", data=self._merge_options(updates))

        selected_mode = (
            str(user_input.get(webos_playback.OPT_PLAYBACK, cur_mode))
            if isinstance(user_input, dict)
            and user_input.get(webos_playback.OPT_PLAYBACK) in const.WEBOS_PLAYBACK_MODES
            else cur_mode
        )
        selected_adaptive = (
            bool(user_input.get(webos_playback.OPT_ADAPTIVE, cur_adaptive))
            if isinstance(user_input, dict)
            else cur_adaptive
        )
        schema = vol.Schema(
            {
                vol.Required(
                    webos_playback.OPT_PLAYBACK, default=selected_mode
                ): selector.SelectSelector(
                    selector.SelectSelectorConfig(
                        options=[
                            selector.SelectOptionDict(
                                value=const.WEBOS_PLAYBACK_AUTO, label="Automatic"
                            ),
                            selector.SelectOptionDict(
                                value=const.WEBOS_PLAYBACK_PROTECT,
                                label="Protect current playback",
                            ),
                            selector.SelectOptionDict(
                                value=const.WEBOS_PLAYBACK_QUALITY,
                                label="Prefer video quality",
                            ),
                        ],
                        mode=selector.SelectSelectorMode.DROPDOWN,
                    )
                ),
                vol.Optional(
                    webos_playback.OPT_ADAPTIVE, default=selected_adaptive
                ): selector.BooleanSelector(),
                vol.Optional("reset_webos_history", default=False): selector.BooleanSelector(),
            }
        )
        if choices:
            options = [{"value": "all", "label": "All cameras"}]
            for record in er.async_get(self.hass).entities.values():
                if record.id in choices:
                    label = camera_test.PLAYBACK_MODES[choices.pop(record.id)]
                    options.append({"value": record.id, "label": f"{record.entity_id} · {label}"})
            for index, (key, mode) in enumerate(choices.items(), start=1):
                label = camera_test.PLAYBACK_MODES[mode]
                options.append({"value": key, "label": f"Removed camera {index} · {label}"})
            schema = schema.extend({
                vol.Optional("forget_camera"): selector.SelectSelector({"options": options, "mode": "dropdown"})
            })
        return self.async_show_form(
            step_id="webos_playback",
            data_schema=schema,
            errors=errors,
            description_placeholders={
                "name": self._menu_name(),
                "adaptive_count": str(adaptive_count),
            },
        )

    def _format_adb_buttons(self, bindings) -> str:
        if not bindings:
            return "—"
        key_order = list(adb_remote.KEY_LABELS)
        all_keys = sorted(
            frozenset().union(*(b.keys for b in bindings)),
            key=key_order.index,
        )
        return ", ".join(adb_remote.KEY_LABELS[k] for k in all_keys) if all_keys else "—"

    def _adb_remote_status_summary(self, box, cfg) -> str:
        snap = (
            box.adb_remote.status_snapshot()
            if box is not None and getattr(box, "adb_remote", None) is not None
            else {"state": "paused_ineligible"}
        )
        state = snap.get("state", "off")
        last_error = snap.get("last_error")
        error_lines = {
            "adb_auth_required": "Error · ADB authorization required on the TV",
            "adb_connect_failed": "Error · Could not connect over ADB",
            "adb_wireless_not_found": "Error · Wireless debugging not found (check Wireless debugging on the TV or enter its port)",
            "invalid_adb_key": "Error · ADB private key is invalid",
            "source_missing": "Error · Configured remote input is missing (detect buttons again)",
            "source_changed": "Error · Remote input changed (detect buttons again)",
            "stream_error": "Error · ADB event stream interrupted (reconnecting)",
        }
        state_lines = {
            "listening": "Listening",
            "paused_screen_off": "Paused · TV screen is off",
            "paused_ineligible": "Paused · Herald Pro or TV connection unavailable",
            "paused_setup": "Paused · Setup in progress",
            "connecting": "Connecting…",
            "off": "Off",
        }
        if state == "error":
            line1 = error_lines.get(last_error, "Error · ADB monitoring failed")
        else:
            line1 = state_lines.get(state, "Off")

        if cfg is not None:
            registry = er.async_get(self.hass)
            key_order = list(adb_remote.KEY_LABELS)
            binding_for_key = {
                key: b for b in cfg.bindings for key in b.keys
            }
            items = []
            for key_code in sorted(cfg.keys, key=key_order.index):
                label = adb_remote.KEY_LABELS[key_code]
                binding = binding_for_key[key_code]
                slug = adb_remote.key_slug(key_code)
                entity_id = registry.async_get_entity_id(
                    "event", DOMAIN, f"{self.config_entry.entry_id}_adb_remote_{slug}"
                )
                details = []
                if binding.name:
                    details.append(binding.name)
                if entity_id:
                    details.append(f"`{entity_id}`")
                items.append(f"{label} ({' · '.join(details)})" if details else label)
            line2 = f"Buttons · {', '.join(items)}" if items else "Buttons · None"
        else:
            line2 = "Buttons · None"

        last_event = snap.get("last_event")
        if isinstance(last_event, dict):
            slug_to_label = {
                adb_remote.key_slug(k): label for k, label in adb_remote.KEY_LABELS.items()
            }
            ev_label = slug_to_label.get(
                last_event.get("key"), str(last_event.get("key", ""))
            )
            gesture = last_event.get("gesture", "")
            age_s = last_event.get("age_s", 0)
            line3 = f"Last press · {ev_label} ({gesture}, {age_s}s ago)"
        else:
            line3 = "Last press · None recorded since startup"

        return "\n".join((line1, line2, line3))

    @staticmethod
    def _adb_connection_mode_selector():
        return selector.SelectSelector(
            selector.SelectSelectorConfig(
                options=[
                    adb_updater.ADB_MODE_CLASSIC,
                    adb_updater.ADB_MODE_WIRELESS,
                ],
                mode=selector.SelectSelectorMode.DROPDOWN,
                translation_key="adb_connection_mode",
            )
        )

    @staticmethod
    def _parse_optional_wireless_port(raw) -> tuple[int | None, str | None]:
        if raw is None:
            return None, None
        if isinstance(raw, int) and not isinstance(raw, bool):
            if raw == 0:
                return None, None
            return (raw, None) if 1 <= raw <= 65535 else (None, "invalid_port")
        text = str(raw).strip()
        if not text:
            return None, None
        if len(text) <= 5 and text.isascii() and text.isdigit() and 1 <= int(text) <= 65535:
            return int(text), None
        return None, "invalid_port"

    @staticmethod
    def _merge_wireless_options(
        base_options: dict,
        *,
        mode: str,
        tls_port: int | None,
        tls_guid: str | None = None,
    ) -> dict:
        updated = dict(base_options)
        if mode == adb_updater.ADB_MODE_WIRELESS:
            updated["adb_connection_mode"] = adb_updater.ADB_MODE_WIRELESS
            if tls_port is not None:
                updated["adb_tls_port"] = tls_port
            else:
                updated.pop("adb_tls_port", None)
            if tls_guid:
                updated["adb_tls_guid"] = tls_guid
        else:
            updated.pop("adb_connection_mode", None)
            remote_cfg = updated.get(adb_remote.OPTION)
            remote_wireless = (
                isinstance(remote_cfg, dict)
                and remote_cfg.get("mode") == adb_updater.ADB_MODE_WIRELESS
            )
            if not remote_wireless:
                updated.pop("adb_tls_port", None)
                updated.pop("adb_tls_guid", None)
        return updated

    @staticmethod
    def _merge_remote_options(
        base_options: dict,
        *,
        serialized: dict,
        mode: str,
        tls_port: int | None,
        tls_guid: str | None,
    ) -> dict:
        updated = {**base_options, adb_remote.OPTION: serialized}
        if mode == adb_updater.ADB_MODE_WIRELESS:
            if tls_guid:
                updated["adb_tls_guid"] = tls_guid
            if tls_port is not None:
                updated["adb_tls_port"] = tls_port
            else:
                updated.pop("adb_tls_port", None)
        elif updated.get("adb_connection_mode") != adb_updater.ADB_MODE_WIRELESS:
            updated.pop("adb_tls_port", None)
            updated.pop("adb_tls_guid", None)
        return updated

    def _live_entry_for_host(self, expected_host: str):
        live = self.hass.config_entries.async_get_entry(self.config_entry.entry_id)
        if live is None or (live.data or {}).get("host") != expected_host:
            return None
        return live

    def _default_adb_remote_mode(self, cfg=None) -> str:
        if cfg is not None:
            return cfg.mode
        old = self.config_entry.options.get(adb_remote.OPTION)
        if isinstance(old, dict) and old:
            # An existing remote config without a mode key is always a legacy classic setup.
            return adb_updater.normalize_adb_mode(old.get("mode"))
        return adb_updater.normalize_adb_mode(self.config_entry.options.get("adb_connection_mode"))

    def _default_adb_remote_port(self, cfg=None) -> int:
        if cfg is not None and cfg.mode == adb_updater.ADB_MODE_CLASSIC:
            return cfg.port
        old = self.config_entry.options.get(adb_remote.OPTION)
        raw = (
            old.get("port")
            if isinstance(old, dict) and "port" in old and old.get("mode", adb_updater.ADB_MODE_CLASSIC) == adb_updater.ADB_MODE_CLASSIC
            else self.config_entry.options.get("adb_port", 5555)
        )
        return raw if type(raw) is int and 1 <= raw <= 65535 else 5555

    def _default_adb_remote_tls_port(self, cfg=None) -> int | None:
        top = adb_updater.parse_optional_port(self.config_entry.options.get("adb_tls_port"))
        if top is not None:
            return top
        if cfg is not None and cfg.mode == adb_updater.ADB_MODE_WIRELESS:
            return cfg.port or None
        old = self.config_entry.options.get(adb_remote.OPTION)
        if isinstance(old, dict) and old.get("mode") == adb_updater.ADB_MODE_WIRELESS:
            return adb_updater.parse_optional_port(old.get("port"))
        return None

    def _default_adb_remote_tls_guid(self, cfg=None) -> str | None:
        raw = self.config_entry.options.get("adb_tls_guid")
        if isinstance(raw, str) and raw.strip():
            return raw.strip()
        if cfg is not None and cfg.tls_guid:
            return cfg.tls_guid
        old = self.config_entry.options.get(adb_remote.OPTION)
        if isinstance(old, dict) and isinstance(old.get("tls_guid"), str) and old["tls_guid"].strip():
            return old["tls_guid"].strip()
        return None

    async def async_step_adb_remote(self, user_input=None):
        """Route configured TVs to the status menu and unconfigured TVs to initial consent."""
        if user_input is None:
            self._reset_adb_remote_draft()
            if adb_remote.OPTION in self.config_entry.options:
                return await self.async_step_adb_remote_menu()
        return await self.async_step_adb_remote_setup(user_input, step_id="adb_remote")

    async def async_step_adb_remote_menu(self, user_input=None):
        box = getattr(self.config_entry, "runtime_data", None)
        is_eligible = box is not None and adb_remote.eligible(box)
        cfg = adb_remote.configured(box) if box is not None else None
        summary = self._adb_remote_status_summary(box, cfg)
        if is_eligible and cfg is not None:
            menu = [
                "adb_remote_detect",
                "adb_remote_remove",
                "adb_remote_actions",
                "adb_remote_manual",
                "adb_remote_setup",
                "tv_settings",
            ]
        elif is_eligible:
            menu = [
                "adb_remote_detect",
                "adb_remote_manual",
                "adb_remote_setup",
                "tv_settings",
            ]
        else:
            menu = ["adb_remote_setup", "tv_settings"]
        return self.async_show_menu(
            step_id="adb_remote_menu",
            menu_options=menu,
            description_placeholders={"status": summary},
        )

    async def async_step_adb_remote_setup(
        self,
        user_input=None,
        *,
        step_id: str = "adb_remote_setup",
        initial_errors: dict[str, str] | None = None,
    ):
        """Discovery needs separate consent even when ADB updates are already on."""
        entry = self.config_entry
        old = entry.options.get(adb_remote.OPTION)
        if not isinstance(old, dict):
            old = {}
        errors: dict[str, str] = dict(initial_errors or {})
        port = self._default_adb_remote_port()
        mode = self._default_adb_remote_mode()
        custom_key = (
            (entry.options.get("adb_key_path") or "").strip() or None
            if mode == adb_updater.ADB_MODE_WIRELESS
            else None
        )
        fingerprint = "—"
        try:
            fingerprint = await adb_updater.read_existing_key_fingerprint(self.hass, custom_key) or "—"
        except adb_updater.AdbUpdateError:
            pass
        default_tls_port = self._default_adb_remote_tls_port()
        cur_tls_port_text = str(default_tls_port) if default_tls_port is not None else ""
        if user_input is not None:
            pair_now = bool(user_input.get("adb_pair_wireless", False))
            if user_input.get("enabled") is not True:
                if pair_now:
                    errors["base"] = "adb_enable_first"
                else:
                    options = dict(entry.options)
                    options.pop(adb_remote.OPTION, None)
                    if options.get("adb_connection_mode") != adb_updater.ADB_MODE_WIRELESS:
                        options.pop("adb_tls_port", None)
                        options.pop("adb_tls_guid", None)
                    return self.async_create_entry(title="", data=options)
            else:
                mode = adb_updater.normalize_adb_mode(user_input.get("adb_connection_mode", mode))
                port = user_input.get("port", port)
                raw_tls_port = (
                    user_input.get("adb_tls_port")
                    if "adb_tls_port" in user_input
                    else cur_tls_port_text
                )
                cur_tls_port_text = str(raw_tls_port or "").strip()
                tls_port, port_err = self._parse_optional_wireless_port(raw_tls_port)
                box = getattr(entry, "runtime_data", None)
                if box is None or not adb_remote.eligible(box):
                    errors["base"] = "remote_unavailable"
                elif mode == adb_updater.ADB_MODE_WIRELESS and port_err:
                    errors["base"] = port_err
                else:
                    try:
                        if mode == adb_updater.ADB_MODE_WIRELESS:
                            wireless_key = (entry.options.get("adb_key_path") or "").strip() or None
                            key_path, ensured_fp = await adb_updater.ensure_adb_key(
                                self.hass, wireless_key, require_pub=False
                            )
                            if ensured_fp:
                                fingerprint = ensured_fp
                            saved_guid = self._default_adb_remote_tls_guid()
                            if pair_now or not saved_guid:
                                self._adb_pair_ctx = {
                                    "origin": "adb_remote",
                                    "host": entry.data["host"],
                                    "key_path": key_path,
                                    "tls_port": tls_port,
                                    "tls_guid": saved_guid,
                                    "remote_step_id": step_id,
                                }
                                return await self.async_step_adb_pair()
                            self._remote_host = entry.data["host"]
                            self._remote_mode = adb_updater.ADB_MODE_WIRELESS
                            self._remote_port = tls_port or 0
                            self._remote_tls_guid = saved_guid
                            found = await adb_remote.discover(
                                box,
                                self._remote_port,
                                mode=adb_updater.ADB_MODE_WIRELESS,
                                tls_guid=saved_guid,
                            )
                        else:
                            _, ensured_fp = await adb_updater.ensure_adb_key(self.hass)
                            if ensured_fp:
                                fingerprint = ensured_fp
                            self._remote_host = entry.data["host"]
                            self._remote_mode = adb_updater.ADB_MODE_CLASSIC
                            self._remote_port = port
                            self._remote_tls_guid = None
                            found = await adb_remote.discover(box, port)
                    except adb_updater.AdbUpdateError as exc:
                        errors["base"] = exc.code
                    except Exception:
                        errors["base"] = "remote_unavailable"
                    else:
                        if not found:
                            errors["base"] = "remote_unavailable"
                        else:
                            self._sources = found
                            cfg = adb_remote.configured(box)
                            resolved, _ = (
                                adb_remote.resolve_bindings(cfg.bindings, found)
                                if cfg is not None
                                else (None, None)
                            )
                            if resolved is not None:
                                updated = adb_remote.serialize_config(
                                    self._remote_host,
                                    self._remote_port,
                                    resolved,
                                    mode=self._remote_mode,
                                    tls_guid=self._remote_tls_guid,
                                )
                                new_opts = self._merge_remote_options(
                                    dict(entry.options),
                                    serialized=updated,
                                    mode=self._remote_mode,
                                    tls_port=self._remote_port or None if self._remote_mode == adb_updater.ADB_MODE_WIRELESS else None,
                                    tls_guid=self._remote_tls_guid,
                                )
                                return self.async_create_entry(title="", data=new_opts)
                            kept: list[adb_remote.Binding] = []
                            used_nodes: set[str] = set()
                            if cfg is not None:
                                for b in cfg.bindings:
                                    one, _ = adb_remote.resolve_bindings((b,), found)
                                    if one is not None and one[0].node not in used_nodes:
                                        used_nodes.add(one[0].node)
                                        kept.append(one[0])
                            self._adb_draft_bindings = tuple(kept)
                            self._adb_last_detected = None
                            return await self.async_step_adb_remote_detect()
        return self.async_show_form(
            step_id=step_id,
            data_schema=vol.Schema({
                vol.Required("enabled", default=bool(old or errors)): selector.BooleanSelector(),
                vol.Optional("adb_connection_mode", default=mode): self._adb_connection_mode_selector(),
                vol.Required("port", default=port): vol.All(
                    vol.Coerce(int), vol.Range(min=1, max=65535)
                ),
                vol.Optional("adb_tls_port", default=cur_tls_port_text): selector.TextSelector(),
                vol.Optional("adb_pair_wireless", default=False): selector.BooleanSelector(),
            }),
            description_placeholders={"fingerprint": fingerprint},
            errors=errors,
        )

    async def async_step_adb_remote_detect(self, user_input=None):
        entry = self.config_entry
        box = getattr(entry, "runtime_data", None)
        cfg = adb_remote.configured(box) if box is not None else None
        if getattr(self, "_remote_host", None) is None:
            self._remote_host = entry.data.get("host")
        if getattr(self, "_remote_mode", None) is None:
            self._remote_mode = self._default_adb_remote_mode(cfg)
        if getattr(self, "_remote_port", None) is None:
            if self._remote_mode == adb_updater.ADB_MODE_WIRELESS:
                self._remote_port = self._default_adb_remote_tls_port(cfg) or 0
            else:
                self._remote_port = self._default_adb_remote_port(cfg)
        if getattr(self, "_remote_tls_guid", None) is None and self._remote_mode == adb_updater.ADB_MODE_WIRELESS:
            self._remote_tls_guid = self._default_adb_remote_tls_guid(cfg)
        if getattr(self, "_adb_draft_bindings", None) is None:
            self._adb_draft_bindings = cfg.bindings if cfg is not None else ()
        errors: dict[str, str] = {}
        if user_input is not None:
            if box is None:
                errors["base"] = "remote_unavailable"
            else:
                try:
                    if self._remote_mode == adb_updater.ADB_MODE_WIRELESS:
                        custom_key = (entry.options.get("adb_key_path") or "").strip() or None
                        await adb_updater.ensure_adb_key(self.hass, custom_key, require_pub=False)
                    else:
                        await adb_updater.ensure_adb_key(self.hass)
                    detected = await adb_remote.detect_button(
                        box,
                        self._remote_port,
                        timeout_s=20,
                        mode=self._remote_mode,
                        tls_guid=self._remote_tls_guid,
                    )
                except adb_updater.AdbUpdateError as exc:
                    if exc.code == "adb_auth_required":
                        # The setup step shows the MD5 fingerprint this error refers to.
                        return await self.async_step_adb_remote_setup(
                            initial_errors={"base": "adb_auth_required"}
                        )
                    errors["base"] = exc.code
                except adb_remote.AdbRemoteDetectError as exc:
                    errors["base"] = exc.code
                except Exception:
                    errors["base"] = "remote_unavailable"
                else:
                    self._adb_draft_bindings = adb_remote.merge_detected_binding(
                        self._adb_draft_bindings, detected
                    )
                    self._adb_last_detected = detected
                    return await self.async_step_adb_remote_detected()
        return self.async_show_form(
            step_id="adb_remote_detect",
            data_schema=vol.Schema({}),
            description_placeholders={
                "buttons": self._format_adb_buttons(self._adb_draft_bindings)
            },
            errors=errors,
        )

    async def async_step_adb_remote_detected(self, user_input=None):
        det = getattr(self, "_adb_last_detected", None)
        if det is None:
            return await self.async_step_adb_remote_detect()
        return self.async_show_menu(
            step_id="adb_remote_detected",
            menu_options=["adb_remote_save", "adb_remote_detect", "tv_settings"],
            description_placeholders={
                "button": adb_remote.KEY_LABELS[det.key],
                "remote": det.name,
                "buttons": self._format_adb_buttons(getattr(self, "_adb_draft_bindings", None) or ()),
            },
        )

    async def async_step_adb_remote_save(self, user_input=None):
        entry = self.config_entry
        box = getattr(entry, "runtime_data", None)
        bindings = getattr(self, "_adb_draft_bindings", None)
        if (
            not bindings
            or box is None
            or entry.data.get("host") != getattr(self, "_remote_host", None)
            or not adb_remote.eligible(box)
        ):
            return await self.async_step_adb_remote_setup(
                initial_errors={"base": "remote_unavailable"}
            )
        mode = getattr(self, "_remote_mode", None) or adb_updater.ADB_MODE_CLASSIC
        tls_guid = getattr(self, "_remote_tls_guid", None)
        try:
            serialized = adb_remote.serialize_config(
                self._remote_host,
                self._remote_port,
                bindings,
                mode=mode,
                tls_guid=tls_guid,
            )
        except ValueError:
            return await self.async_step_adb_remote_setup(
                initial_errors={"base": "remote_unavailable"}
            )
        new_opts = self._merge_remote_options(
            dict(entry.options),
            serialized=serialized,
            mode=mode,
            tls_port=self._remote_port or None if mode == adb_updater.ADB_MODE_WIRELESS else None,
            tls_guid=tls_guid,
        )
        return self.async_create_entry(title="", data=new_opts)

    async def async_step_adb_remote_remove(self, user_input=None):
        entry = self.config_entry
        box = getattr(entry, "runtime_data", None)
        cfg = adb_remote.configured(box) if box is not None else None
        if cfg is None:
            return await self.async_step_adb_remote_menu()
        errors: dict[str, str] = {}
        if user_input is not None:
            selected = [
                k
                for k in (user_input.get("keys") or [])
                if isinstance(k, str) and k in cfg.keys
            ]
            if not selected:
                errors["base"] = "select_adb_button"
            else:
                remaining = adb_remote.remove_keys_from_bindings(
                    cfg.bindings, set(selected)
                )
                options = dict(entry.options)
                if not remaining:
                    options.pop(adb_remote.OPTION, None)
                    if options.get("adb_connection_mode") != adb_updater.ADB_MODE_WIRELESS:
                        options.pop("adb_tls_port", None)
                        options.pop("adb_tls_guid", None)
                else:
                    options[adb_remote.OPTION] = adb_remote.serialize_config(
                        cfg.host,
                        cfg.port,
                        remaining,
                        mode=cfg.mode,
                        tls_guid=cfg.tls_guid,
                    )
                for key in selected:
                    options = remote_actions.adb_updated(options, adb_remote.key_slug(key), None)
                return self.async_create_entry(title="", data=options)
        key_order = list(adb_remote.KEY_LABELS)
        key_options = [
            selector.SelectOptionDict(value=k, label=adb_remote.KEY_LABELS[k])
            for k in sorted(cfg.keys, key=key_order.index)
        ]
        return self.async_show_form(
            step_id="adb_remote_remove",
            data_schema=vol.Schema({
                vol.Optional("keys", default=[]): selector.SelectSelector(
                    selector.SelectSelectorConfig(options=key_options, multiple=True)
                )
            }),
            errors=errors,
        )

    async def async_step_adb_remote_manual(self, user_input=None):
        entry = self.config_entry
        box = getattr(entry, "runtime_data", None)
        if box is None or not adb_remote.eligible(box):
            return await self.async_step_adb_remote_setup(
                initial_errors={"base": "remote_unavailable"}
            )
        cfg = adb_remote.configured(box)
        mode = getattr(self, "_remote_mode", None) or self._default_adb_remote_mode(cfg)
        port = getattr(self, "_remote_port", None)
        if not adb_remote._valid_port_for_mode(port, mode) or port is None:
            port = (
                (self._default_adb_remote_tls_port(cfg) or 0)
                if mode == adb_updater.ADB_MODE_WIRELESS
                else self._default_adb_remote_port(cfg)
            )
        tls_guid = (
            getattr(self, "_remote_tls_guid", None) or self._default_adb_remote_tls_guid(cfg)
            if mode == adb_updater.ADB_MODE_WIRELESS
            else None
        )
        try:
            self._remote_host = entry.data["host"]
            self._remote_mode = mode
            self._remote_port = port
            self._remote_tls_guid = tls_guid
            if mode == adb_updater.ADB_MODE_WIRELESS:
                custom_key = (entry.options.get("adb_key_path") or "").strip() or None
                await adb_updater.ensure_adb_key(self.hass, custom_key, require_pub=False)
            else:
                await adb_updater.ensure_adb_key(self.hass)
            self._sources = await adb_remote.discover(
                box, port, mode=mode, tls_guid=tls_guid
            )
        except adb_updater.AdbUpdateError as exc:
            return await self.async_step_adb_remote_setup(
                initial_errors={"base": exc.code}
            )
        except Exception:
            return await self.async_step_adb_remote_setup(
                initial_errors={"base": "remote_unavailable"}
            )
        if not self._sources:
            return await self.async_step_adb_remote_setup(
                initial_errors={"base": "remote_unavailable"}
            )
        return await self.async_step_adb_remote_source()

    async def async_step_adb_remote_source(self, user_input=None):
        if not getattr(self, "_sources", None):
            return await self.async_step_adb_remote_manual()
        if user_input is not None:
            node = user_input.get("node")
            if node in self._sources:
                self._remote_node = node
                return await self.async_step_adb_remote_keys()
        ordered = sorted(
            self._sources.items(),
            key=lambda item: (
                item[1].name.casefold().startswith("virtual"),
                not item[1].has_dpad,
                item[1].name.casefold(),
                item[0],
            ),
        )
        return self.async_show_form(
            step_id="adb_remote_source",
            data_schema=vol.Schema({
                vol.Required("node"): selector.SelectSelector(
                    selector.SelectSelectorConfig(options=[
                        {"value": node, "label": f"{src.name} ({node})"}
                        for node, src in ordered
                    ])
                )
            }),
        )

    async def async_step_adb_remote_keys(self, user_input=None):
        entry = self.config_entry
        box = getattr(entry, "runtime_data", None)
        sources = getattr(self, "_sources", None) or {}
        node = getattr(self, "_remote_node", None)
        if node not in sources:
            return await self.async_step_adb_remote_manual()
        source = sources[node]
        cfg = adb_remote.configured(box) if box is not None else None
        errors: dict[str, str] = {}
        key_order = list(adb_remote.KEY_LABELS)
        if user_input is not None:
            keys = sorted(set(user_input.get("keys") or []))
            if not keys:
                errors["base"] = "select_adb_button"
            elif (
                set(keys) <= source.keys
                and entry.data.get("host") == self._remote_host
                and box is not None
                and adb_remote.eligible(box)
            ):
                key_set = frozenset(keys)
                others = []
                if cfg is not None:
                    for b in cfg.bindings:
                        if b.node == node or b.identity == source.identity:
                            continue
                        remaining = b.keys - key_set
                        if remaining:
                            others.append(
                                adb_remote.Binding(b.node, b.identity, remaining, b.name)
                            )
                merged = [
                    *others,
                    adb_remote.Binding(node, source.identity, key_set, source.name),
                ]
                mode = getattr(self, "_remote_mode", None) or adb_updater.ADB_MODE_CLASSIC
                tls_guid = getattr(self, "_remote_tls_guid", None)
                serialized = adb_remote.serialize_config(
                    self._remote_host,
                    self._remote_port,
                    merged,
                    mode=mode,
                    tls_guid=tls_guid,
                )
                new_opts = self._merge_remote_options(
                    dict(entry.options),
                    serialized=serialized,
                    mode=mode,
                    tls_port=self._remote_port or None if mode == adb_updater.ADB_MODE_WIRELESS else None,
                    tls_guid=tls_guid,
                )
                return self.async_create_entry(title="", data=new_opts)
            else:
                errors["base"] = "remote_unavailable"
        saved = []
        if cfg is not None:
            for b in cfg.bindings:
                if b.node == node and b.identity == source.identity:
                    saved = sorted(b.keys, key=key_order.index)
                    break
            else:
                same_id = [
                    b for b in cfg.bindings
                    if b.identity == source.identity and b.keys <= source.keys
                ]
                if len(same_id) == 1:
                    saved = sorted(same_id[0].keys, key=key_order.index)
        key_options = [
            selector.SelectOptionDict(value=k, label=adb_remote.KEY_LABELS[k])
            for k in sorted(source.keys, key=key_order.index)
        ]
        return self.async_show_form(
            step_id="adb_remote_keys",
            data_schema=vol.Schema({
                vol.Optional("keys", default=saved): selector.SelectSelector(
                    selector.SelectSelectorConfig(options=key_options, multiple=True)
                )
            }),
            errors=errors,
        )

    def _adb_buttons(self):
        """Monitored ADB buttons as (slug, label), in the order of the key list."""
        box = getattr(self.config_entry, "runtime_data", None)
        cfg = adb_remote.configured(box) if box is not None else None
        keys = set()
        for binding in (cfg.bindings if cfg is not None else ()):
            keys |= set(binding.keys)
        return [(adb_remote.key_slug(k), adb_remote.KEY_LABELS[k]) for k in adb_remote.KEY_LABELS if k in keys]

    async def async_step_adb_remote_actions(self, user_input=None):
        """Remote buttons (ADB) → Button actions: pick a button (PLAN-20261224-quick-controls-more)."""
        buttons = self._adb_buttons()
        if not buttons:
            return await self.async_step_adb_remote_menu()
        if user_input is not None and user_input.get("button") in dict(buttons):
            self._adb_action_slug = user_input["button"]
            return await self.async_step_adb_remote_actions_kinds()
        saved = remote_actions.adb_bindings(self.config_entry.options)
        options = []
        for slug, label in buttons:
            bound = saved.get(slug)
            suffix = " ✓" if bound else ""
            options.append(selector.SelectOptionDict(value=slug, label=f"{label}{suffix}"))
        return self.async_show_form(
            step_id="adb_remote_actions",
            data_schema=vol.Schema({
                vol.Required("button"): selector.SelectSelector(
                    selector.SelectSelectorConfig(options=options, mode=selector.SelectSelectorMode.DROPDOWN)
                )
            }),
        )

    async def async_step_adb_remote_actions_kinds(self, user_input=None):
        slug = getattr(self, "_adb_action_slug", None)
        buttons = dict(self._adb_buttons())
        if slug not in buttons:
            return await self.async_step_adb_remote_actions()
        saved = remote_actions.adb_bindings(self.config_entry.options).get(slug, {})
        errors: dict[str, str] = {}
        if user_input is not None:
            kinds = {
                slot: user_input[slot] for slot in remote_actions.ADB_SLOTS
                if user_input.get(slot) in remote_actions.KINDS
            }
            if not kinds:
                self._adb_action_slug = None
                return self.async_create_entry(
                    data=remote_actions.adb_updated(self.config_entry.options, slug, None)
                )
            if "tile" in kinds.values() and not remote_actions.tile_choices(self.hass, self.config_entry.options):
                errors["base"] = "no_tiles"
            else:
                self._adb_action_kinds = kinds
                return await self.async_step_adb_remote_actions_targets()
        defaults = {slot: saved[slot]["type"] if slot in saved else "none" for slot in remote_actions.ADB_SLOTS}
        if user_input is not None:
            defaults.update({k: v for k, v in user_input.items() if k in remote_actions.ADB_SLOTS})
        field = selector.SelectSelector(selector.SelectSelectorConfig(
            options=_ADB_BUTTON_ACTIONS, mode=selector.SelectSelectorMode.DROPDOWN,
        ))
        return self.async_show_form(
            step_id="adb_remote_actions_kinds",
            data_schema=vol.Schema({
                vol.Required(slot, default=defaults[slot]): field for slot in remote_actions.ADB_SLOTS
            }),
            errors=errors,
            description_placeholders={"button": buttons[slug]},
        )

    async def async_step_adb_remote_actions_targets(self, user_input=None):
        slug = getattr(self, "_adb_action_slug", None)
        kinds = getattr(self, "_adb_action_kinds", None)
        buttons = dict(self._adb_buttons())
        if slug not in buttons or not kinds:
            return await self.async_step_adb_remote_actions()
        saved = remote_actions.adb_bindings(self.config_entry.options).get(slug, {})
        current = {
            slot: remote_actions.slot_value(saved[slot])
            for slot, kind in kinds.items() if slot in saved and saved[slot]["type"] == kind
        }
        offers = self._slot_offers(kinds, current)
        errors: dict[str, str] = {}
        if user_input is not None:
            if all(self._slot_ok(kind, user_input.get(slot), offers[slot]) for slot, kind in kinds.items()):
                binding = {
                    slot: remote_actions.slot_target(kind, user_input[slot]) for slot, kind in kinds.items()
                }
                self._adb_action_slug = None
                self._adb_action_kinds = None
                return self.async_create_entry(
                    data=remote_actions.adb_updated(self.config_entry.options, slug, binding)
                )
            errors["base"] = "bad_target"
        fields: dict = {}
        for slot in remote_actions.ADB_SLOTS:
            kind = kinds.get(slot)
            if kind is None:
                continue
            chosen = (user_input or {}).get(slot) or current.get(slot)
            marker = (vol.Required(slot, default=chosen) if self._slot_ok(kind, chosen, offers[slot])
                      else vol.Required(slot))
            fields[marker] = self._slot_selector(kind, offers[slot])
        return self.async_show_form(
            step_id="adb_remote_actions_targets",
            data_schema=vol.Schema(fields),
            errors=errors,
            description_placeholders={"button": buttons[slug]},
        )

    async def _return_to_adb_origin(self, ctx: dict, errors: dict[str, str]):
        origin = ctx.get("origin")
        self._adb_pair_ctx = None
        if origin == "adb_updates":
            return await self.async_step_adb_updates(initial_errors=errors)
        if origin == "adb_recovery":
            return await self.async_step_adb_recovery(initial_errors=errors)
        return await self.async_step_adb_remote_setup(
            step_id=ctx.get("remote_step_id", "adb_remote_setup"),
            initial_errors=errors,
        )

    async def _complete_wireless_setup(self, ctx: dict, *, retry_after_pair: bool):
        origin = ctx["origin"]
        host = ctx["host"]
        key_path = ctx["key_path"]
        tls_port = ctx["tls_port"]
        tls_guid = ctx["tls_guid"]
        live_entry = self._live_entry_for_host(host)
        if live_entry is None:
            return await self._return_to_adb_origin(ctx, {"base": "adb_connect_failed"})
        box = getattr(live_entry, "runtime_data", None)
        if origin in ("adb_updates", "adb_recovery"):
            async with adb_remote.paused(box):
                await adb_updater.test_adb_connection(
                    self.hass,
                    host,
                    0,
                    key_path,
                    mode=adb_updater.ADB_MODE_WIRELESS,
                    tls_port=tls_port,
                    tls_guid=tls_guid,
                    retry_after_pair=retry_after_pair,
                )
            live_entry = self._live_entry_for_host(host)
            if live_entry is None:
                return await self._return_to_adb_origin(ctx, {"base": "adb_connect_failed"})
            merged = self._merge_wireless_options(
                {**(live_entry.options or {}), **ctx["options_patch"]},
                mode=adb_updater.ADB_MODE_WIRELESS,
                tls_port=tls_port,
                tls_guid=tls_guid,
            )
            self._adb_pair_ctx = None
            return self.async_create_entry(title="", data=merged)

        if box is None or not adb_remote.eligible(box):
            return await self._return_to_adb_origin(ctx, {"base": "remote_unavailable"})
        self._remote_host = host
        self._remote_mode = adb_updater.ADB_MODE_WIRELESS
        self._remote_port = tls_port or 0
        self._remote_tls_guid = tls_guid
        found = await adb_remote.discover(
            box,
            self._remote_port,
            mode=adb_updater.ADB_MODE_WIRELESS,
            tls_guid=tls_guid,
            retry_after_pair=retry_after_pair,
        )
        live_entry = self._live_entry_for_host(host)
        if live_entry is None or not found:
            return await self._return_to_adb_origin(ctx, {"base": "remote_unavailable"})
        self._sources = found
        self._adb_pair_ctx = None
        cfg = adb_remote.configured(box)
        resolved, _ = (
            adb_remote.resolve_bindings(cfg.bindings, found)
            if cfg is not None
            else (None, None)
        )
        if resolved is not None:
            updated = adb_remote.serialize_config(
                self._remote_host,
                self._remote_port,
                resolved,
                mode=adb_updater.ADB_MODE_WIRELESS,
                tls_guid=tls_guid,
            )
            new_opts = self._merge_remote_options(
                dict(live_entry.options or {}),
                serialized=updated,
                mode=adb_updater.ADB_MODE_WIRELESS,
                tls_port=tls_port,
                tls_guid=tls_guid,
            )
            return self.async_create_entry(title="", data=new_opts)
        kept: list[adb_remote.Binding] = []
        used_nodes: set[str] = set()
        if cfg is not None:
            for b in cfg.bindings:
                one, _ = adb_remote.resolve_bindings((b,), found)
                if one is not None and one[0].node not in used_nodes:
                    used_nodes.add(one[0].node)
                    kept.append(one[0])
        self._adb_draft_bindings = tuple(kept)
        self._adb_last_detected = None
        return await self.async_step_adb_remote_detect()

    async def async_step_adb_pair(
        self,
        user_input=None,
        *,
        initial_errors: dict[str, str] | None = None,
    ):
        """Pair Home Assistant's ADB key with an Android 11+ TV over Wireless debugging."""
        ctx = getattr(self, "_adb_pair_ctx", None)
        if not isinstance(ctx, dict):
            return await self.async_step_tv_settings()
        if self._live_entry_for_host(ctx["host"]) is None:
            return await self._return_to_adb_origin(ctx, {"base": "adb_connect_failed"})
        errors: dict[str, str] = dict(initial_errors or {})
        cur_tls_port_text = str(ctx["tls_port"]) if ctx.get("tls_port") is not None else ""
        if user_input is not None:
            cur_tls_port_text = str(user_input.get("adb_tls_port") or "").strip()
            tls_port, port_err = self._parse_optional_wireless_port(cur_tls_port_text)
            if port_err:
                errors["base"] = port_err
            else:
                pairing_port = int(user_input["pairing_port"])
                pairing_code = str(user_input.get("pairing_code") or "")
                try:
                    guid = await adb_updater.async_pair_wireless_adb(
                        self.hass,
                        ctx["host"],
                        pairing_port,
                        pairing_code,
                        ctx["key_path"],
                    )
                except adb_updater.AdbUpdateError as exc:
                    errors["base"] = exc.code
                else:
                    if self._live_entry_for_host(ctx["host"]) is None:
                        return await self._return_to_adb_origin(ctx, {"base": "adb_connect_failed"})
                    # Pairing succeeded: keep the paired device GUID in flow state and never persist the code/port.
                    ctx["tls_guid"] = guid
                    ctx["tls_port"] = tls_port
                    try:
                        return await self._complete_wireless_setup(ctx, retry_after_pair=True)
                    except adb_updater.AdbUpdateError as exc:
                        if exc.code in ("adb_wireless_not_found", "adb_connect_failed"):
                            return await self.async_step_adb_wireless_port(
                                initial_errors={"base": exc.code}
                            )
                        if exc.code == "adb_auth_required":
                            errors["base"] = "adb_auth_required"
                        else:
                            return await self._return_to_adb_origin(ctx, {"base": exc.code})
                    except Exception:
                        fallback_err = "remote_unavailable" if ctx["origin"] == "adb_remote" else "adb_connect_failed"
                        return await self._return_to_adb_origin(ctx, {"base": fallback_err})
        schema = vol.Schema(
            {
                vol.Required("pairing_port"): vol.All(
                    vol.Coerce(int), vol.Range(min=1, max=65535)
                ),
                vol.Required("pairing_code"): selector.TextSelector(),
                vol.Optional("adb_tls_port", default=cur_tls_port_text): selector.TextSelector(),
            }
        )
        return self.async_show_form(
            step_id="adb_pair",
            data_schema=schema,
            errors=errors,
            description_placeholders={"host": ctx["host"]},
        )

    async def async_step_adb_wireless_port(
        self,
        user_input=None,
        *,
        initial_errors: dict[str, str] | None = None,
    ):
        """Enter or retry the Wireless debugging connection port after pairing already succeeded."""
        ctx = getattr(self, "_adb_pair_ctx", None)
        if not isinstance(ctx, dict) or not ctx.get("tls_guid"):
            return await self.async_step_tv_settings()
        if self._live_entry_for_host(ctx["host"]) is None:
            return await self._return_to_adb_origin(ctx, {"base": "adb_connect_failed"})
        errors: dict[str, str] = dict(initial_errors or {})
        cur_tls_port_text = str(ctx["tls_port"]) if ctx.get("tls_port") is not None else ""
        if user_input is not None:
            cur_tls_port_text = str(user_input.get("adb_tls_port") or "").strip()
            tls_port, port_err = self._parse_optional_wireless_port(cur_tls_port_text)
            if port_err:
                errors["base"] = port_err
            else:
                ctx["tls_port"] = tls_port
                try:
                    return await self._complete_wireless_setup(ctx, retry_after_pair=False)
                except adb_updater.AdbUpdateError as exc:
                    if exc.code in ("adb_wireless_not_found", "adb_connect_failed"):
                        errors["base"] = exc.code
                    elif exc.code == "adb_auth_required":
                        return await self.async_step_adb_pair(
                            initial_errors={"base": "adb_auth_required"}
                        )
                    else:
                        return await self._return_to_adb_origin(ctx, {"base": exc.code})
                except Exception:
                    fallback_err = "remote_unavailable" if ctx["origin"] == "adb_remote" else "adb_connect_failed"
                    return await self._return_to_adb_origin(ctx, {"base": fallback_err})
        schema = vol.Schema(
            {
                vol.Optional("adb_tls_port", default=cur_tls_port_text): selector.TextSelector(),
            }
        )
        return self.async_show_form(
            step_id="adb_wireless_port",
            data_schema=schema,
            errors=errors,
            description_placeholders={"host": ctx["host"]},
        )

    async def _adb_key_fingerprint_label(self, old):
        try:
            existing_fp = await adb_updater.read_existing_key_fingerprint(
                self.hass, (old.get("adb_key_path") or "").strip() or None
            )
            if existing_fp:
                return existing_fp
        except adb_updater.AdbUpdateError:
            return "invalid key path"
        return "generated automatically when enabled"

    async def async_step_adb_updates(
        self,
        user_input=None,
        *,
        initial_errors: dict[str, str] | None = None,
    ):
        old = self.config_entry.options or {}
        box = getattr(self.config_entry, "runtime_data", None)
        tv_edition = (box.data or {}).get("edition") if box is not None and isinstance(box.data, dict) else None
        errors: dict[str, str] = dict(initial_errors or {})
        fingerprint = await self._adb_key_fingerprint_label(old)

        if user_input is None and tv_edition in ("tizen", "webos"):
            try:
                adb_updater.resolve_edition("auto", tv_edition)
            except adb_updater.AdbUpdateError as exc:
                errors["base"] = exc.code

        old_mode = adb_updater.normalize_adb_mode(old.get("adb_connection_mode"))
        old_tls_port = adb_updater.parse_optional_port(old.get("adb_tls_port"))

        if user_input is not None:
            enabled = bool(user_input.get("adb_update_enabled", False))
            automatic = user_input.get("adb_auto_update_enabled", old.get("adb_auto_update_enabled", True)) is True
            restart = bool(user_input.get("adb_restart_enabled", old.get("adb_restart_enabled", True)))
            mode = adb_updater.normalize_adb_mode(user_input.get("adb_connection_mode", old_mode))
            port = int(user_input.get("adb_port", old.get("adb_port", 5555)))
            raw_tls_port = (
                user_input.get("adb_tls_port")
                if "adb_tls_port" in user_input
                else old_tls_port
            )
            tls_port, port_err = self._parse_optional_wireless_port(raw_tls_port)
            pair_now = bool(user_input.get("adb_pair_wireless", False))
            edition_choice = str(user_input.get("adb_edition", old.get("adb_edition", "auto"))).strip() or "auto"
            key_path_input = str(user_input.get("adb_key_path", old.get("adb_key_path") or "")).strip()
            old_key_input = (old.get("adb_key_path") or "").strip()
            disabling_only = (
                old.get("adb_update_enabled") is True and not automatic
                and old.get("adb_auto_update_enabled", True) is True
                and mode == old_mode and tls_port == old_tls_port and not pair_now
                and port == int(old.get("adb_port", 5555)) and edition_choice == old.get("adb_edition", "auto")
                and key_path_input == old_key_input
                and restart == old.get("adb_restart_enabled", True)
            )
            saved_guid = (old.get("adb_tls_guid") or "").strip() or None
            if not enabled and pair_now:
                errors["base"] = "adb_enable_first"
            elif enabled and not disabling_only:
                if mode == adb_updater.ADB_MODE_WIRELESS and port_err:
                    errors["base"] = port_err
                else:
                    try:
                        adb_updater.resolve_edition(edition_choice, tv_edition)
                        key_kwargs = {"require_pub": False} if mode == adb_updater.ADB_MODE_WIRELESS else {}
                        key_path, fingerprint = await adb_updater.ensure_adb_key(
                            self.hass, key_path_input or None, **key_kwargs
                        )
                        host = (self.config_entry.data or {}).get("host", "")
                        if mode == adb_updater.ADB_MODE_WIRELESS:
                            key_changed = key_path_input != old_key_input
                            if pair_now or not saved_guid or key_changed:
                                self._adb_pair_ctx = {
                                    "origin": "adb_updates",
                                    "host": host,
                                    "key_path": key_path,
                                    "tls_port": tls_port,
                                    "tls_guid": None if key_changed else saved_guid,
                                    "options_patch": {
                                        "adb_update_enabled": enabled,
                                        "adb_auto_update_enabled": automatic,
                                        "adb_restart_enabled": restart,
                                        "adb_port": port,
                                        "adb_edition": edition_choice,
                                        "adb_key_path": key_path_input,
                                    },
                                }
                                return await self.async_step_adb_pair()
                            async with adb_remote.paused(box):
                                await adb_updater.test_adb_connection(
                                    self.hass,
                                    host,
                                    port,
                                    key_path,
                                    mode=adb_updater.ADB_MODE_WIRELESS,
                                    tls_port=tls_port,
                                    tls_guid=saved_guid,
                                )
                        else:
                            async with adb_remote.paused(box):
                                await adb_updater.test_adb_connection(self.hass, host, port, key_path)
                    except adb_updater.AdbUpdateError as exc:
                        errors["base"] = exc.code
            if not errors:
                merged = self._merge_wireless_options(
                    self._merge_options(
                        {
                            "adb_update_enabled": enabled,
                            "adb_auto_update_enabled": automatic,
                            "adb_restart_enabled": restart,
                            "adb_port": port,
                            "adb_edition": edition_choice,
                            "adb_key_path": key_path_input,
                        }
                    ),
                    mode=mode,
                    tls_port=tls_port,
                    tls_guid=saved_guid,
                )
                return self.async_create_entry(title="", data=merged)

        cur_enabled = bool((user_input or old).get("adb_update_enabled", False))
        cur_automatic = (user_input or old).get("adb_auto_update_enabled", True) is True
        cur_restart = bool((user_input or old).get("adb_restart_enabled", True))
        cur_mode = adb_updater.normalize_adb_mode((user_input or old).get("adb_connection_mode"))
        cur_port = int((user_input or old).get("adb_port", 5555))
        cur_tls_raw = (
            user_input.get("adb_tls_port")
            if user_input is not None and "adb_tls_port" in user_input
            else (str(old_tls_port) if old_tls_port is not None else "")
        )
        cur_tls_port_text = str(cur_tls_raw or "").strip()
        cur_edition = str((user_input or old).get("adb_edition", "auto"))
        cur_key = str((user_input or old).get("adb_key_path", ""))
        schema = vol.Schema(
            {
                vol.Optional("adb_update_enabled", default=cur_enabled): selector.BooleanSelector(),
                vol.Optional("adb_auto_update_enabled", default=cur_automatic): selector.BooleanSelector(),
                vol.Optional("adb_restart_enabled", default=cur_restart): selector.BooleanSelector(),
                vol.Optional("adb_connection_mode", default=cur_mode): self._adb_connection_mode_selector(),
                vol.Optional("adb_port", default=cur_port): vol.All(
                    vol.Coerce(int), vol.Range(min=1, max=65535)
                ),
                vol.Optional("adb_tls_port", default=cur_tls_port_text): selector.TextSelector(),
                vol.Optional("adb_pair_wireless", default=False): selector.BooleanSelector(),
                vol.Optional("adb_edition", default=cur_edition): selector.SelectSelector(
                    selector.SelectSelectorConfig(
                        options=[
                            selector.SelectOptionDict(value="auto", label="Match the TV"),
                            selector.SelectOptionDict(
                                value="standard",
                                label="Standard (no Accessibility, Usage Access or Notification Access)",
                            ),
                            selector.SelectOptionDict(
                                value="remote_shortcut",
                                label="Remote shortcut (remote keys, Home and Back, current app and now playing)",
                            ),
                        ],
                        mode=selector.SelectSelectorMode.DROPDOWN,
                    )
                ),
                vol.Optional("adb_key_path", default=cur_key): selector.TextSelector(),
            }
        )
        return self.async_show_form(
            step_id="adb_updates",
            data_schema=schema,
            errors=errors,
            description_placeholders={
                "fingerprint": fingerprint,
                "detected_edition": tv_edition or "unknown (pre-0.7.0 TV)",
            },
        )

    async def async_step_adb_recovery(
        self,
        user_input=None,
        *,
        initial_errors: dict[str, str] | None = None,
    ):
        """Repair-only ADB on Play TVs with Herald Remote Keys: turns the remote shortcut back on, never installs an APK."""
        old = self.config_entry.options or {}
        errors: dict[str, str] = dict(initial_errors or {})
        fingerprint = await self._adb_key_fingerprint_label(old)

        old_mode = adb_updater.normalize_adb_mode(old.get("adb_connection_mode"))
        old_tls_port = adb_updater.parse_optional_port(old.get("adb_tls_port"))

        if user_input is not None:
            enabled = bool(user_input.get("adb_recovery_enabled", False))
            mode = adb_updater.normalize_adb_mode(user_input.get("adb_connection_mode", old_mode))
            port = int(user_input.get("adb_port", old.get("adb_port", 5555)))
            raw_tls_port = (
                user_input.get("adb_tls_port")
                if "adb_tls_port" in user_input
                else old_tls_port
            )
            tls_port, port_err = self._parse_optional_wireless_port(raw_tls_port)
            pair_now = bool(user_input.get("adb_pair_wireless", False))
            key_path_input = str(user_input.get("adb_key_path", old.get("adb_key_path") or "")).strip()
            old_key_input = (old.get("adb_key_path") or "").strip()
            saved_guid = (old.get("adb_tls_guid") or "").strip() or None
            if not enabled and pair_now:
                errors["base"] = "adb_enable_first"
            elif enabled:
                if mode == adb_updater.ADB_MODE_WIRELESS and port_err:
                    errors["base"] = port_err
                else:
                    try:
                        key_kwargs = {"require_pub": False} if mode == adb_updater.ADB_MODE_WIRELESS else {}
                        key_path, fingerprint = await adb_updater.ensure_adb_key(
                            self.hass, key_path_input or None, **key_kwargs
                        )
                        host = (self.config_entry.data or {}).get("host", "")
                        if mode == adb_updater.ADB_MODE_WIRELESS:
                            key_changed = key_path_input != old_key_input
                            if pair_now or not saved_guid or key_changed:
                                self._adb_pair_ctx = {
                                    "origin": "adb_recovery",
                                    "host": host,
                                    "key_path": key_path,
                                    "tls_port": tls_port,
                                    "tls_guid": None if key_changed else saved_guid,
                                    "options_patch": {
                                        "adb_recovery_enabled": enabled,
                                        "adb_port": port,
                                        "adb_key_path": key_path_input,
                                    },
                                }
                                return await self.async_step_adb_pair()
                            async with adb_remote.paused(getattr(self.config_entry, "runtime_data", None)):
                                await adb_updater.test_adb_connection(
                                    self.hass,
                                    host,
                                    port,
                                    key_path,
                                    mode=adb_updater.ADB_MODE_WIRELESS,
                                    tls_port=tls_port,
                                    tls_guid=saved_guid,
                                )
                        else:
                            async with adb_remote.paused(getattr(self.config_entry, "runtime_data", None)):
                                await adb_updater.test_adb_connection(self.hass, host, port, key_path)
                    except adb_updater.AdbUpdateError as exc:
                        errors["base"] = exc.code
            if not errors:
                merged = self._merge_wireless_options(
                    self._merge_options(
                        {
                            "adb_recovery_enabled": enabled,
                            "adb_port": port,
                            "adb_key_path": key_path_input,
                        }
                    ),
                    mode=mode,
                    tls_port=tls_port,
                    tls_guid=saved_guid,
                )
                return self.async_create_entry(title="", data=merged)

        cur_enabled = bool((user_input or old).get("adb_recovery_enabled", False))
        cur_mode = adb_updater.normalize_adb_mode((user_input or old).get("adb_connection_mode"))
        cur_port = int((user_input or old).get("adb_port", 5555))
        cur_tls_raw = (
            user_input.get("adb_tls_port")
            if user_input is not None and "adb_tls_port" in user_input
            else (str(old_tls_port) if old_tls_port is not None else "")
        )
        cur_tls_port_text = str(cur_tls_raw or "").strip()
        cur_key = str((user_input or old).get("adb_key_path", ""))
        schema = vol.Schema(
            {
                vol.Optional("adb_recovery_enabled", default=cur_enabled): selector.BooleanSelector(),
                vol.Optional("adb_connection_mode", default=cur_mode): self._adb_connection_mode_selector(),
                vol.Optional("adb_port", default=cur_port): vol.All(
                    vol.Coerce(int), vol.Range(min=1, max=65535)
                ),
                vol.Optional("adb_tls_port", default=cur_tls_port_text): selector.TextSelector(),
                vol.Optional("adb_pair_wireless", default=False): selector.BooleanSelector(),
                vol.Optional("adb_key_path", default=cur_key): selector.TextSelector(),
            }
        )
        return self.async_show_form(
            step_id="adb_recovery",
            data_schema=schema,
            errors=errors,
            description_placeholders={"fingerprint": fingerprint},
        )

    async def _pro_text(self):
        """Resolve the dynamic parts of the options forms with HA's English fallback."""
        language = (self.context.get("language") or self.hass.config.language).split("-")[0]
        catalog = await translation.async_get_translations(
            self.hass, language, "common", [DOMAIN]
        )
        prefix = f"component.{DOMAIN}.common.pro_"
        return {key[len(prefix):]: value for key, value in catalog.items() if key.startswith(prefix)}

    async def async_step_pro(self, user_input=None):
        old = self.config_entry.options
        is_settings_entry = self.config_entry.unique_id == SPEAKERS
        errors: dict[str, str] = {}
        boxes = list((self.hass.data.get(DOMAIN, {}).get("boxes") or {}).values())
        capable_boxes = [b for b in boxes if isinstance(b.data, dict) and "pro" in b.data]
        legacy_count = len(boxes) - len(capable_boxes)
        pro_count = sum(1 for b in capable_boxes if b.data.get("pro") is True)
        has_saved = bool(await pro.async_stored_token(self.hass))
        if user_input is not None:
            if user_input.get("clear_license"):
                try:
                    await pro.async_save_stored_token(
                        self.hass, None, user_cleared=True, raise_on_error=True
                    )
                except Exception:
                    errors["base"] = "storage_failed"
                else:
                    self._sync_settings_entry_pro_option(None)
                    if is_settings_entry:
                        return self.async_create_entry(
                            data=self._merge_options(remove=("pro_license_token",))
                        )
                    return self.async_create_entry(data=self._merge_options())
            else:
                raw_key = str(user_input.get("license_key") or "").strip()
                # A blank standalone form is a no-op. During import, leave the
                # design pending and let the normal key validator offer a retry.
                if not raw_key and not getattr(self, "_design", None):
                    return self.async_create_entry(data=self._merge_options())
                try:
                    token = await pro.async_exchange_key(self.hass, raw_key)
                except ValueError as exc:
                    errors["license_key"] = str(exc)
                else:
                    # Pick the household license before any TV sees one. A license that loses to the
                    # stored one is never sent. A TV deactivated on purpose stays Free, and keeps its
                    # opt-out, until it is activated on that TV.
                    stored = await pro.async_stored_token(self.hass)
                    wins = pro._token_should_replace(
                        pro.verify_license_token(stored), pro.verify_license_token(token)
                    )
                    winner = token if wins else stored
                    winner_claims = pro.verify_license_token(winner)
                    if capable_boxes and winner_claims is not None:
                        rejected = False
                        for b in capable_boxes:
                            if (
                                pro._is_device_opted_out(self.hass, b.device_id)
                                or b.data.get("pro_deactivated") is True
                            ):
                                continue
                            # A TV before 0.9 is asked for its license first: it takes any license.
                            if not await pro._async_box_needs_license(b, winner_claims):
                                continue
                            # It can be deactivated, removed or set up again while it was asked.
                            if (
                                pro._is_device_opted_out(self.hass, b.device_id)
                                or b.data.get("pro_deactivated") is True
                                or self.hass.data[DOMAIN]["boxes"].get(b.device_id) is not b
                            ):
                                continue
                            res = await pro.async_push_license(b, winner)
                            if res == "invalid" and wins:
                                rejected = True
                        if rejected:
                            errors["license_key"] = "invalid_license"
                    if not errors:
                        try:
                            await pro.async_save_stored_token(self.hass, token, raise_on_error=True)
                        except Exception:
                            errors["base"] = "storage_failed"
                        else:
                            # A better license that was already saved stays until it is cleared.
                            token = await pro.async_stored_token(self.hass) or token
                            self._sync_settings_entry_pro_option(token)
                            if is_settings_entry:
                                return self.async_create_entry(
                                    data=self._merge_options({"pro_license_token": token})
                                )
                            if getattr(self, "_design", None):
                                # The key may be valid while this particular TV is still offline.
                                return await self.async_step_check_import()
                            return self.async_create_entry(data=self._merge_options())
        text = await self._pro_text()
        if boxes:
            parts = []
            if capable_boxes:
                state = "some" if pro_count else "free"
                if pro_count == len(capable_boxes):
                    state = "all"
                parts.append(text[state].format(count=pro_count, total=len(capable_boxes)))
            if legacy_count:
                parts.append(text["legacy"].format(count=legacy_count))
            status = " ".join(parts)
        else:
            status = text["saved" if has_saved else "empty"]
        play_only = bool(capable_boxes) and all(
            b.data.get("edition") == "play" for b in capable_boxes
        )
        if play_only:
            pro_guidance = text["play"]
        else:
            purchase = text["purchase"].format(url=f"{pro.PRO_BASE_URL}/activate?mode=ha&ref=ha_flow")
            pro_guidance = text["web"].format(purchase=purchase)
        fields: dict = {
            vol.Optional("license_key"): selector.TextSelector({"type": "password"}),
        }
        if has_saved:
            fields[vol.Optional("clear_license", default=False)] = selector.BooleanSelector()
        return self.async_show_form(
            step_id="pro",
            description_placeholders={"pro_status": status, "pro_guidance": pro_guidance},
            data_schema=vol.Schema(fields),
            errors=errors,
        )

    async def async_step_share_design(self, user_input=None):
        if not pro.box_has_pro(getattr(self.config_entry, "runtime_data", None)):
            return self.async_abort(reason="theme_pro")
        errors = {}
        if user_input is not None:
            try:
                raw = user_input["design"]
                await allowances.checked(self.config_entry.runtime_data)
                self._read_design(raw, sharing=True)
                if len(raw.encode()) > 8192:
                    raise ValueError
                self._share_design = json.loads(raw)
            except PermissionError:
                errors["design"] = "design_pro"
            except allowances.RefreshRequired:
                errors["design"] = "refresh_tv"
            except (ValueError, RecursionError):
                errors["design"] = "invalid_design"
            else:
                return await self.async_step_publish_theme()
        return self.async_show_form(
            step_id="share_design", errors=errors, description_placeholders={"editor_url": _EDITOR_URL},
            data_schema=vol.Schema({vol.Required("design"): selector.TextSelector({"multiline": True})}),
        )

    async def async_step_publish_theme(self, user_input=None):
        errors = {}
        design = self._share_design
        if user_input is not None:
            if not user_input.get("confirm"):
                errors["confirm"] = "theme_confirm"
            else:
                listed = user_input.get("listed", False)
                try:
                    code = await studio.share(self.hass, self.config_entry, design=design, listed=listed)
                except studio.ShareFailed as err:
                    errors["base"] = err.key
                else:
                    self._result = {"code": code, "url": f"{pro.PRO_BASE_URL}/themes.html#{code}",
                                    "visibility": "Public gallery" if listed else "Unlisted"}
                    return await self.async_step_theme_created()
        return self.async_show_form(
            step_id="publish_theme", errors=errors,
            description_placeholders={"summary": " · ".join([design["name"], *design.get("labels", [])])},
            data_schema=vol.Schema({
                vol.Required("listed", default=False): selector.BooleanSelector(),
                vol.Required("confirm", default=False): selector.BooleanSelector(),
            }),
        )

    async def async_step_theme_created(self, user_input=None):
        if user_input is not None:
            return self.async_create_entry(data=dict(self.config_entry.options))
        return self.async_show_form(
            step_id="theme_created", description_placeholders=self._result, data_schema=vol.Schema({}),
        )

    async def async_step_remove_theme(self, user_input=None):
        if not pro.box_has_pro(getattr(self.config_entry, "runtime_data", None)):
            return self.async_abort(reason="theme_pro")
        errors = {}
        if user_input is not None:
            if not user_input.get("confirm"):
                errors["confirm"] = "theme_confirm"
            else:
                try:
                    await studio.share(self.hass, self.config_entry, remove=user_input["code"])
                except studio.ShareFailed as err:
                    errors["base"] = err.key
                else:
                    return self.async_create_entry(data=dict(self.config_entry.options))
        return self.async_show_form(
            step_id="remove_theme", errors=errors,
            data_schema=vol.Schema({
                vol.Required("code"): selector.TextSelector(),
                vol.Required("confirm", default=False): selector.BooleanSelector(),
            }),
        )

    def _read_design(self, raw, *, sharing=False):
        box = getattr(self.config_entry, "runtime_data", None)
        status = getattr(box, "data", None) or {}
        design = layout_import.parse_design(raw, status.get("pro") is True,
                                            allowances.resolve(status).quick_controls)
        if sharing:
            return design
        if design["style"].get("camera_buttons") == "floating" and status.get("floating_icons_v1") is not True:
            raise layout_import.UnsupportedIcons
        if status.get("surface_detail_v1") is not True and layout_import.uses_details(design):
            raise layout_import.UnsupportedDetails
        if status.get("look_motifs_v1") is not True and layout_import.uses_design_motifs(design):
            raise layout_import.UnsupportedMotifs
        if status.get("typography_v1") is not True and TYPOGRAPHY.keys() & design["style"].keys():
            raise layout_import.UnsupportedTypography
        if status.get("gradient_stops_v1") is not True:
            if "gradient_stops" in design["style"] or any(
                t.get("gradient_stops", "inherit") != "inherit" for t in design.get("tiles", [])
            ):
                raise layout_import.UnsupportedStops
        if (status.get("card_width_v1") is not True and "width" in design["style"]
                or status.get("button_border_v1") is not True and layout_import.BUTTON_BORDERS & design["style"].keys()):
            raise layout_import.UnsupportedLookFields
        return design

    def _report_import(self, error=None):
        # Consent covers this attempt only, including an early validation failure.
        if not getattr(self, "_report_outcome", False):
            return
        self._report_outcome = False
        outcome = "saved" if error is None else (
            "restricted" if error in ("design_limit", "design_pro") else "failed"
        )
        self.hass.async_create_background_task(
            studio.report_outcome(self.hass, outcome), "herald_studio_outcome"
        )

    async def async_step_import_design(self, user_input=None):
        self._design = None
        errors = {}
        self._report_outcome = (user_input or {}).get("report_outcome") is True
        if user_input is not None:
            try:
                raw = await studio.resolve(self.hass, user_input["design"])
                await allowances.checked(getattr(self.config_entry, "runtime_data", None))
                self._read_design(raw)
            except allowances.RefreshRequired:
                errors["design"] = "refresh_tv"
            except layout_import.UnsupportedDesign as exc:
                errors["design"] = exc.error
            except studio.LookupFailed:
                errors["design"] = "design_lookup"
            except PermissionError:
                errors["design"] = "design_pro"
            except ValueError:
                errors["design"] = "invalid_design"
            else:
                self._design = raw
                return await self.async_step_review_design()
            self._report_import(errors["design"])
        return self.async_show_form(
            step_id="import_design", errors=errors,
            description_placeholders={"editor_url": _EDITOR_URL},
            data_schema=self.add_suggested_values_to_schema(vol.Schema({
                vol.Required("design"): selector.TextSelector({"multiline": True}),
                vol.Optional("report_outcome", default=False): selector.BooleanSelector(),
            }), user_input or {}),
        )

    async def async_step_import_limit(self, user_input=None, *, status=""):
        """Offer useful next steps without presenting a save that must fail."""
        self._report_import("design_limit")
        box = getattr(self.config_entry, "runtime_data", None)
        is_play = (
            isinstance(getattr(box, "data", None), dict)
            and box.data.get("edition") == "play"
        )
        text = await self._pro_text()
        if is_play:
            pro_hint = text["import_play"]
        else:
            purchase = text["purchase"].format(url=f"{pro.PRO_BASE_URL}/activate?mode=ha&ref=ha_import")
            pro_hint = text["import_web"].format(purchase=purchase)
        return self.async_show_menu(
            step_id="import_limit",
            menu_options=["pro", "check_import", "import_design", "studio"],
            description_placeholders={
                "tv": self._menu_name(),
                "pro_hint": pro_hint,
                "status": text[status] if status else "",
            },
        )

    async def async_step_check_import(self, user_input=None):
        """Check the paired TV after activation without saving or resolving the code again."""
        try:
            active = await studio.live_pro(getattr(self.config_entry, "runtime_data", None))
        except (HomeAssistantError, OSError):
            return await self.async_step_import_limit(status="offline")
        if not active:
            return await self.async_step_import_limit(status="still_free")
        return await self.async_step_review_design(verified_pro=True)

    async def async_step_review_design(self, user_input=None, *, verified_pro=None):
        # Check the current tier again on submit. Never accept a TV address from a preset.
        try:
            design = self._read_design(self._design)
        except (PermissionError, layout_import.UnsupportedDesign, allowances.RefreshRequired):
            return await self.async_step_import_design({
                "design": self._design, "report_outcome": self._report_outcome,
            })
        errors = {}
        entry = self.config_entry
        box = getattr(entry, "runtime_data", None)
        fields = {}
        labels = design.get("labels", [])
        if labels and user_input is None:
            self._studio_panel_revision = layout_import.panel_revision(entry)
        if labels:
            for i in range(len(labels)):
                fields[vol.Required(f"slot_{i+1}")] = selector.EntitySelector(
                    {"domain": list(QUICK_CONTROL_DOMAINS)}
                )
            panel = design["panel"]
            summary = (
                f"{panel['layout']} / {panel['position']} / {panel['appearance']}. "
                "This replaces Quick Controls on this TV and updates the selected labels. "
                "Your actions and other overrides stay the same. "
                + " · ".join(f"{i+1}. {label}" for i, label in enumerate(labels))
            )
        else:
            key = layout_import.look_id(design["name"])
            summary = (
                "This replaces any Look with the same name. Choose it under **Looks** on the TV."
                f"\n\nFor automations, use `{key}`."
            )
        fields[vol.Required("confirm", default=False)] = selector.BooleanSelector()
        counter = studio.allowance(self.hass)
        target = studio.digest([entry.unique_id or entry.entry_id, design["kind"], design["name"]])
        entities = [user_input[f"slot_{i+1}"] for i in range(len(labels))] if user_input else []
        fingerprint = studio.digest([design, entities])

        async def current_pro():
            # Query the TV inside the shared lock, even when the review showed Pro.
            nonlocal verified_pro
            verified_pro, limits = await studio.live_access(box)
            layout_import.parse_design(self._design, verified_pro, limits.quick_controls)
            return verified_pro

        async def save():
            # Recheck the selected box and the design after waiting behind another import.
            if getattr(entry, "runtime_data", None) is not box or not getattr(box, "device_id", None):
                raise HomeAssistantError("Unavailable TV")
            self._read_design(self._design)
            if labels:
                options = layout_import.bind_controls(design, entities, entry.options)
                # Commit before accounting. A lost or rejected switch keeps the receipt unused.
                options = await layout_import.async_apply_controls(
                    entry, options, getattr(self, "_studio_panel_revision", None)
                )
                if entry.options != options:
                    self.hass.config_entries.async_update_entry(entry, options=options)
            else:
                await self.hass.services.async_call(
                    DOMAIN, "save_look",
                    {"device_id": [box.device_id], "id": key, "name": design["name"],
                     "style": design["style"]}, blocking=True,
                )

        if user_input is not None:
            if not user_input.get("confirm"):
                # Preserve the offer for this review while the coordinator catches up.
                # Only the live check above can authorize a Pro save.
                verified_pro = self._reviewed == "pro"
                errors["confirm"] = "confirm_design"
            elif not getattr(box, "device_id", None) or entry.unique_id == SPEAKERS:
                errors["base"] = "design_unavailable"
            else:
                try:
                    error = await counter.apply(target, fingerprint, self._reviewed, current_pro, save)
                except PermissionError:
                    errors["base"] = "design_pro"
                except layout_import.UnsupportedDesign as exc:
                    errors["base"] = exc.error
                except allowances.RefreshRequired:
                    errors["base"] = "refresh_tv"
                except vol.Invalid:
                    errors["base"] = "design_unavailable"
                except ValueError:
                    errors["base"] = "design_entities"
                except PanelError as exc:
                    errors["base"] = panel_error_key(exc)
                except (HomeAssistantError, OSError):
                    errors["base"] = "design_unavailable"
                else:
                    if not error:
                        self._report_import()
                        return self.async_create_entry(data=dict(entry.options))
                    errors["base"] = error
            if errors.get("base") == "design_limit":
                return await self.async_step_import_limit()
            if errors.get("base"):
                self._report_import(errors["base"])
        if verified_pro is None:
            verified_pro = pro.box_has_pro(box)
        if verified_pro:
            self._reviewed, offer = "pro", "Herald Pro · Unlimited Studio imports."
        else:
            try:
                self._reviewed, offer = await counter.review(target, fingerprint, needs_bindings=bool(labels))
                if self._reviewed == "limit" and not errors:
                    return await self.async_step_import_limit()
            except (HomeAssistantError, OSError):
                self._reviewed, offer = "unavailable", "Could not check the free import. Try again later."
                errors["base"] = "design_unavailable"
        summary += "\n\n" + offer
        return self.async_show_form(
            step_id="review_design", errors=errors,
            data_schema=self.add_suggested_values_to_schema(vol.Schema(fields), user_input or {}),
            description_placeholders={"tv": entry.title, "name": design["name"], "summary": summary},
        )

    async def async_step_quick_controls(self, user_input=None):
        if user_input is None:
            self._qc_revision = layout_import.panel_revision(self.config_entry)
        old = self.config_entry.options
        box = getattr(self.config_entry, "runtime_data", None)
        custom_looks = getattr(box, "custom_look_ids", frozenset())
        errors: dict[str, str] = {}
        try:
            cap = (await allowances.checked(box, live=user_input is not None)).quick_controls
        except allowances.RefreshRequired:
            errors["base"] = "refresh_tv"
            cap = MAX_QUICK_CONTROLS  # Keep the whole draft while writes are blocked.
        box_data = getattr(box, "data", None)
        is_pro = isinstance(box_data, dict) and box_data.get("pro") is True
        flat_input = _flatten_qc_input(user_input) if user_input is not None else None
        if flat_input is not None:
            raw_entities = list(dict.fromkeys(flat_input.get("quick_controls") or []))
            if not errors and len(raw_entities) > cap:
                errors["quick_controls"] = ("too_many_entities" if is_pro else
                                            "too_many_entities_current" if cap == 2 else "too_many_entities_free")
            entities = raw_entities
            layout = flat_input.get("quick_controls_layout", DEFAULT_LAYOUT)
            if layout not in VALID_LAYOUTS:
                layout = DEFAULT_LAYOUT
            appearance = normalize_appearance(flat_input.get("quick_controls_appearance")) or DEFAULT_APPEARANCE
            dock = flat_input.get("quick_controls_dock", DEFAULT_DOCK)
            if dock not in VALID_DOCKS:
                dock = DEFAULT_DOCK
            raw_look = str(flat_input.get("quick_controls_look") or "inherit").strip()
            look = "" if raw_look in ("", "inherit") else (normalize_look_id(raw_look, custom_looks) or raw_look)
            raw_title = str(flat_input.get("quick_controls_title") or "").strip()
            if raw_title and (len(raw_title) > 40 or any(ord(ch) < 32 or ord(ch) in (0x7F, 0x2028, 0x2029) for ch in raw_title)):
                errors["quick_controls_title"] = "invalid_title"
            title = raw_title
            show_clock = bool(flat_input.get("quick_controls_show_clock", False))
            raw_on_col = str(flat_input.get("quick_controls_on_color") or "auto").strip()
            if raw_on_col.lower() in ("", "auto"):
                on_col = "auto"
            elif raw_on_col.lower() in ON_COLOR_PRESETS:
                on_col = raw_on_col.lower()
            elif _valid_color(raw_on_col):
                on_col = _valid_color(raw_on_col)
            else:
                on_col = raw_on_col
                errors["quick_controls_on_color"] = "invalid_color"
            raw_dock_col = str(flat_input.get("quick_controls_dock_color") or "").strip()
            if not raw_dock_col:
                dock_col = ""
            elif _valid_color(raw_dock_col):
                dock_col = _valid_color(raw_dock_col)
            else:
                dock_col = raw_dock_col
                errors["quick_controls_dock_color"] = "invalid_color"
            raw_dock_op = flat_input.get("quick_controls_dock_opacity")
            dock_op = None
            if isinstance(raw_dock_op, str):
                cleaned_op = raw_dock_op.strip().lower()
                if cleaned_op not in ("", "auto"):
                    try:
                        dock_op = max(0, min(100, int(round(float(cleaned_op) / 5.0)) * 5))
                    except ValueError:
                        dock_op = None
            elif isinstance(raw_dock_op, (int, float)) and not isinstance(raw_dock_op, bool):
                dock_op = max(0, min(100, int(round(raw_dock_op / 5.0)) * 5))
            transition = flat_input.get("quick_controls_transition", "auto")
            if transition not in VALID_TRANSITIONS:
                transition = "auto"
            grid_rows = flat_input.get("quick_controls_grid_rows")
            if grid_rows not in VALID_GRID_ROWS:
                grid_rows = "staggered"
            raw_ac = flat_input.get("quick_controls_auto_close")
            auto_close = None
            if raw_ac not in (None, "", "unchanged"):
                try:
                    ac_val = int(raw_ac)
                    if 0 <= ac_val <= 600:
                        auto_close = ac_val
                except (TypeError, ValueError):
                    pass
            ac_domains = [
                d for d in dict.fromkeys(flat_input.get("quick_controls_auto_close_domains") or [])
                if d in AUTO_CLOSE_ELIGIBLE_DOMAINS
            ]
            raw_overrides = flat_input.get("quick_controls_overrides")
            if raw_overrides is not None and find_unknown_override_keys(raw_overrides):
                errors["quick_controls_overrides"] = "invalid_overrides"
            if not errors:
                style = normalize_style(flat_input.get("quick_controls_style"))
                overrides = normalize_overrides(raw_overrides, custom_looks)
                qc_patch = {
                    "quick_controls": entities,
                    "quick_controls_position": flat_input.get("quick_controls_position", DEFAULT_POSITION),
                    "quick_controls_layout": layout,
                    "quick_controls_appearance": appearance,
                    "quick_controls_dock": dock,
                    "quick_controls_title": title,
                    "quick_controls_show_clock": show_clock,
                    "quick_controls_on_color": on_col,
                    "quick_controls_dock_color": dock_col,
                    "quick_controls_transition": transition,
                    "quick_controls_grid_rows": grid_rows,
                    "quick_controls_auto_close_domains": ac_domains,
                    "quick_controls_look": look,
                    "quick_controls_style": style,
                    "quick_controls_overrides": overrides,
                }
                qc_remove = set()
                if dock_op is not None:
                    qc_patch["quick_controls_dock_opacity"] = dock_op
                else:
                    qc_remove.add("quick_controls_dock_opacity")
                if auto_close is not None:
                    qc_patch["quick_controls_auto_close"] = auto_close
                else:
                    qc_remove.add("quick_controls_auto_close")
                if flat_input.get("edit_labels") and entities:
                    self._qc_draft = (qc_patch, frozenset(qc_remove))
                    return await self.async_step_quick_controls_labels()
                try:
                    options = await layout_import.async_apply_controls(
                        self.config_entry, self._merge_options(qc_patch, remove=qc_remove),
                        getattr(self, "_qc_revision", None),
                    )
                except PanelError as exc:
                    errors["base"] = panel_error_key(exc)
                else:
                    return self.async_create_entry(data=options)

        old_ac = old.get("quick_controls_auto_close")
        ac_default = str(old_ac) if isinstance(old_ac, int) and not isinstance(old_ac, bool) else "unchanged"
        raw_old_op = old.get("quick_controls_dock_opacity")
        if isinstance(raw_old_op, int) and not isinstance(raw_old_op, bool):
            op_default = str(max(0, min(100, int(round(raw_old_op / 5.0)) * 5)))
        else:
            op_default = "auto"

        default_dock = DEFAULT_DOCK if is_pro else "scrim"
        default_layout = DEFAULT_LAYOUT if is_pro else "row"
        panel_schema = vol.Schema(
            {
                vol.Optional(
                    "quick_controls_dock",
                    default=old.get("quick_controls_dock", default_dock),
                ): selector.SelectSelector(
                    {
                        "options": [
                            {"value": "panel", "label": "Panel (Pro)"},
                            {"value": "scrim", "label": "Subtle dark backdrop"},
                            {"value": "none", "label": "Floating (no background)"},
                        ]
                    }
                ),
                vol.Optional("quick_controls_title"): selector.TextSelector({"type": "text"}),
                vol.Optional(
                    "quick_controls_show_clock",
                    default=bool(old.get("quick_controls_show_clock", False)),
                ): selector.BooleanSelector(),
                vol.Optional(
                    "quick_controls_on_color",
                    default=old.get("quick_controls_on_color") or "auto",
                ): selector.SelectSelector(
                    {
                        "custom_value": True,
                        "options": [
                            {"value": "auto", "label": "Auto (Look and entity colors)"},
                            {"value": "sky", "label": "Ice blue (#87D1EB)"},
                            {"value": "amber", "label": "Amber (#FFB74D)"},
                            {"value": "lavender", "label": "Lavender (#C2C3EB)"},
                            {"value": "coral", "label": "Coral (#FFB4AB)"},
                            {"value": "mint", "label": "Mint (#81C784)"},
                        ],
                    }
                ),
                vol.Optional("quick_controls_dock_color"): selector.TextSelector({"type": "text"}),
                vol.Optional(
                    "quick_controls_dock_opacity",
                    default=op_default,
                ): selector.SelectSelector(
                    {
                        "options": [
                            {"value": "auto", "label": "Auto (95% cards, 89% panel, 65% backdrop)"},
                            *[{"value": str(v), "label": f"{v}%"} for v in range(100, -1, -5)],
                        ]
                    }
                ),
                vol.Optional(
                    "quick_controls_transition",
                    default=old.get("quick_controls_transition", "auto"),
                ): selector.SelectSelector(
                    {
                        "options": [
                            {"value": "auto", "label": "Auto (slide cards or animate each chip)"},
                            {"value": "slide", "label": "Slide from the edge and fade (Pro)"},
                            {"value": "fade", "label": "Fade in and out"},
                            {"value": "none", "label": "Instant"},
                        ]
                    }
                ),
                vol.Optional(
                    "quick_controls_grid_rows",
                    default=old.get("quick_controls_grid_rows", "staggered"),
                ): selector.SelectSelector(
                    {
                        "options": [
                            {"value": "staggered", "label": "Staggered columns"},
                            {"value": "even", "label": "Even rows (same height)"},
                        ]
                    }
                ),
            }
        )
        behavior_schema = vol.Schema(
            {
                vol.Optional(
                    "quick_controls_auto_close",
                    default=ac_default,
                ): selector.SelectSelector(
                    {
                        "options": [
                            {"value": "unchanged", "label": "Keep TV setting"},
                            {"value": "0", "label": "Never auto-close"},
                            {"value": "15", "label": "15 seconds idle"},
                            {"value": "30", "label": "30 seconds idle"},
                            {"value": "60", "label": "60 seconds idle"},
                            {"value": "120", "label": "2 minutes idle"},
                            {"value": "300", "label": "5 minutes idle"},
                        ]
                    }
                ),
                vol.Optional(
                    "quick_controls_auto_close_domains",
                    default=old.get("quick_controls_auto_close_domains", []),
                ): selector.SelectSelector(
                    {
                        "multiple": True,
                        "options": [{"value": d, "label": d.replace("_", " ").title()} for d in AUTO_CLOSE_ELIGIBLE_DOMAINS],
                    }
                ),
                vol.Optional(
                    "edit_labels",
                    default=False,
                ): selector.BooleanSelector(),
            }
        )
        advanced_schema = vol.Schema(
            {
                vol.Optional("quick_controls_style"): selector.ObjectSelector(),
                vol.Optional("quick_controls_overrides"): selector.ObjectSelector(),
            }
        )

        panel_has_err = any(k in errors for k in _QC_PANEL_KEYS)
        behavior_has_err = any(k in errors for k in _QC_BEHAVIOR_KEYS)
        advanced_has_err = any(k in errors for k in _QC_ADVANCED_KEYS)

        schema_fields: dict = {
            vol.Optional(
                "quick_controls",
                default=old.get("quick_controls", []),
            ): selector.EntitySelector(
                {"multiple": True, "domain": list(QUICK_CONTROL_DOMAINS)}
            ),
            vol.Optional(
                "quick_controls_position",
                default=old.get("quick_controls_position", DEFAULT_POSITION),
            ): selector.SelectSelector(
                {
                    "options": [
                        {"value": "bottom_right", "label": "Bottom right"},
                        {"value": "bottom", "label": "Bottom center"},
                        {"value": "bottom_left", "label": "Bottom left"},
                        {"value": "top_right", "label": "Top right"},
                        {"value": "top", "label": "Top center"},
                        {"value": "top_left", "label": "Top left"},
                    ]
                }
            ),
            vol.Optional(
                "quick_controls_appearance",
                default=normalize_appearance(old.get("quick_controls_appearance")) or DEFAULT_APPEARANCE,
            ): selector.SelectSelector(
                {
                    "options": [
                        {"value": "quick_control", "label": "Quick Controls cards (Pro, animated icons and staggered grid)"},
                        {"value": "square", "label": "Square tiles (two per row)"},
                        {"value": "tile", "label": "Control tiles (icon, two lines and status indicator)"},
                        {"value": "icon", "label": "Icons only (rounded or circular)"},
                        {"value": "chip", "label": "Status chips (pill or rounded bar)"},
                        {"value": "compact", "label": "Compact dock (small badges)"},
                    ]
                }
            ),
            vol.Optional(
                "quick_controls_layout",
                default=old.get("quick_controls_layout", default_layout),
            ): selector.SelectSelector(
                {
                    "options": [
                        {"value": "grid", "label": "Two-column grid (Pro)"},
                        {"value": "look", "label": "Look navigation (Pro)"},
                        {"value": "radial", "label": "Radial compass (Pro)"},
                        {"value": "paged", "label": "Paged groups (Pro)"},
                        {"value": "column", "label": "Vertical column"},
                        {"value": "row", "label": "Horizontal row"},
                        {"value": "auto", "label": "Match TV default"},
                    ]
                }
            ),
            vol.Optional(
                "quick_controls_look",
                default=normalize_look_id(old.get("quick_controls_look"), custom_looks) or "inherit",
            ): selector.SelectSelector(
                {
                    "custom_value": True,
                    "options": [
                        {"value": "inherit", "label": "Match TV status chips (default)"},
                        *[
                            {
                                "value": k,
                                "label": (
                                    f"{BUILTIN_LOOK_LABELS.get(k, k)} (Pro)"
                                    if k in pro.PRO_BUILTIN_LOOKS
                                    else BUILTIN_LOOK_LABELS.get(k, k)
                                ),
                            }
                            for k in PICKER_LOOKS
                        ],
                    ],
                }
            ),
            vol.Required("panel_styling"): section(panel_schema, {"collapsed": not panel_has_err}),
            vol.Required("hud_behavior"): section(behavior_schema, {"collapsed": not behavior_has_err}),
            vol.Required("advanced_overrides"): section(advanced_schema, {"collapsed": not advanced_has_err}),
        }

        suggested_qc: dict = {}
        panel_sug: dict = {}
        behavior_sug: dict = {}
        advanced_sug: dict = {}
        if flat_input is not None:
            for key in (
                "quick_controls",
                "quick_controls_position",
                "quick_controls_appearance",
                "quick_controls_layout",
                "quick_controls_look",
            ):
                if key in flat_input:
                    suggested_qc[key] = flat_input[key]
            for key in _QC_PANEL_KEYS:
                if key in flat_input:
                    panel_sug[key] = flat_input[key]
            for key in _QC_BEHAVIOR_KEYS:
                if key in flat_input:
                    behavior_sug[key] = flat_input[key]
            for key in _QC_ADVANCED_KEYS:
                if key in flat_input:
                    advanced_sug[key] = flat_input[key]
        else:
            for key in ("quick_controls_title", "quick_controls_on_color", "quick_controls_dock_color"):
                val = old.get(key)
                if val:
                    panel_sug[key] = val
            for key in _QC_ADVANCED_KEYS:
                val = old.get(key)
                if val:
                    advanced_sug[key] = val
        if panel_sug:
            suggested_qc["panel_styling"] = panel_sug
        if behavior_sug:
            suggested_qc["hud_behavior"] = behavior_sug
        if advanced_sug:
            suggested_qc["advanced_overrides"] = advanced_sug

        if errors.get("base") == "refresh_tv":
            tv_summary = allowances.REFRESH + "."
        elif isinstance(box_data, dict) and (box_data.get("style_v3") is not True or "pro" not in box_data):
            tv_summary = "This TV runs an older Herald app. Update it to use Quick Controls."
        elif is_pro:
            tv_summary = (
                "With Pro, you can show up to 10 controls, live cameras and sensors on this TV. "
                "Choose tiles or cards for the HUD."
            )
        else:
            tv_summary = (
                f"Free includes up to {cap} controls in a row or column with a subtle backdrop. "
                "With Pro, you can use up to 10 controls, a two-column grid, panel styling "
                "and live adjustments."
            )
        return self.async_show_form(
            step_id="quick_controls",
            data_schema=self.add_suggested_values_to_schema(vol.Schema(schema_fields), suggested_qc),
            description_placeholders={"tv_summary": tv_summary, "editor_url": _EDITOR_URL},
            errors=errors,
        )

    async def async_step_quick_controls_labels(self, user_input=None):
        draft = getattr(self, "_qc_draft", None)
        errors = {}
        if draft is None and user_input is None:
            self._qc_revision = layout_import.panel_revision(self.config_entry)
        if draft is not None:
            qc_patch, qc_remove = draft
            base = self._merge_options(qc_patch, remove=qc_remove)
        else:
            qc_patch, qc_remove = {}, ()
            base = self._merge_options()
        entities = list(dict.fromkeys(base.get("quick_controls") or []))[:MAX_QUICK_CONTROLS]
        if not entities:
            return self.async_create_entry(data=base)
        box = getattr(self.config_entry, "runtime_data", None)
        custom_looks = getattr(box, "custom_look_ids", frozenset())
        overrides = {
            k: dict(v)
            for k, v in normalize_overrides(base.get("quick_controls_overrides"), custom_looks).items()
        }
        if user_input is not None:
            for entity in entities:
                raw = user_input.get(entity)
                text = raw.strip() if isinstance(raw, str) else ""
                if text:
                    entry = dict(overrides.get(entity) or {})
                    entry["name"] = text
                    overrides[entity] = entry
                elif entity in overrides:
                    overrides[entity].pop("name", None)
                    if not overrides[entity]:
                        overrides.pop(entity, None)
            try:
                options = await layout_import.async_apply_controls(
                    self.config_entry,
                    self._merge_options({**qc_patch, "quick_controls_overrides": normalize_overrides(overrides, custom_looks)},
                                        remove=qc_remove),
                    getattr(self, "_qc_revision", None),
                )
            except PanelError as exc:
                errors["base"] = panel_error_key(exc)
            else:
                return self.async_create_entry(data=options)
        schema = vol.Schema(
            {
                vol.Optional(entity): selector.TextSelector({"type": "text"})
                for entity in entities
            }
        )
        suggested = {
            entity: overrides[entity]["name"]
            for entity in entities
            if entity in overrides and "name" in overrides[entity]
        }
        names_hint = ", ".join(
            f"{e}: {(self.hass.states.get(e).attributes.get('friendly_name') if self.hass.states.get(e) else None) or e}"
            for e in entities
        )
        return self.async_show_form(
            step_id="quick_controls_labels", errors=errors,
            description_placeholders={"entities": names_hint},
            data_schema=self.add_suggested_values_to_schema(schema, suggested),
        )

    def _tile_overrides(self):
        box = getattr(self.config_entry, "runtime_data", None)
        custom_looks = getattr(box, "custom_look_ids", frozenset())
        raw = self.config_entry.options.get("quick_controls_overrides")
        return {k: dict(v) for k, v in normalize_overrides(raw, custom_looks).items()}, custom_looks

    async def async_step_quick_controls_tiles(self, user_input=None):
        """Configure → Edit a tile: pick one of the current tiles (PLAN-20261224-quick-controls-more)."""
        entities = list(dict.fromkeys(self.config_entry.options.get("quick_controls") or []))[:MAX_QUICK_CONTROLS]
        if not entities:
            return self.async_create_entry(data=dict(self.config_entry.options))
        if user_input is not None and user_input.get("tile") in entities:
            self._tile_entity = user_input["tile"]
            self._tile_draft = None
            return await self.async_step_quick_controls_tile()
        self._qc_revision = layout_import.panel_revision(self.config_entry)
        options = []
        for entity in entities:
            state = self.hass.states.get(entity)
            name = state.attributes.get("friendly_name") if state is not None else None
            options.append(selector.SelectOptionDict(value=entity, label=f"{name or entity} ({entity})"))
        return self.async_show_form(
            step_id="quick_controls_tiles",
            data_schema=vol.Schema({
                vol.Required("tile"): selector.SelectSelector(
                    selector.SelectSelectorConfig(options=options, mode=selector.SelectSelectorMode.DROPDOWN)
                )
            }),
        )

    async def async_step_quick_controls_tile(self, user_input=None):
        entity = getattr(self, "_tile_entity", None)
        if not entity:
            return await self.async_step_quick_controls_tiles()
        domain = entity.split(".", 1)[0]
        shown = tile_form_fields(domain)
        overrides, _custom = self._tile_overrides()
        old = overrides.get(entity, {})
        kind = _tile_action_kind(old)
        errors = {}
        if user_input is not None:
            new = dict(old)
            for key in ("name", "icon", "icon_on", "icon_off", "tap_label"):
                if key in shown:
                    value = user_input.get(key)
                    if isinstance(value, str) and value.strip():
                        new[key] = value.strip()
                    else:
                        new.pop(key, None)
            if "color" in shown:
                rgb = user_input.get("color")
                # The color picker can't be emptied.
                if user_input.get("reset_color") is True:
                    new.pop("color", None)
                elif isinstance(rgb, (list, tuple)) and len(rgb) == 3:
                    if list(rgb) != _hex_rgb(old.get("color")):
                        new["color"] = "#{:02X}{:02X}{:02X}".format(*(max(0, min(255, int(c))) for c in rgb))
                else:
                    new.pop("color", None)
            if "on_color" in shown:
                typed = str(user_input.get("on_color") or "").strip()
                value = resolve_on_color(typed)
                if value:
                    new["on_color"] = value
                elif typed and typed.lower() != "auto":
                    errors["on_color"] = "invalid_color"
                else:
                    new.pop("on_color", None)
            for key, valid in (("tile_size", VALID_TILE_SIZES), ("icon_animation", VALID_ICON_ANIMATIONS)):
                value = user_input.get(key)
                if value in valid and value != "auto":
                    new[key] = value
                else:
                    new.pop(key, None)
            if "confirm" in shown:
                choice = user_input.get("confirm", "default")
                if choice == "always":
                    new["confirm"] = True
                elif choice == "never":
                    new["confirm"] = False
                else:
                    new.pop("confirm", None)
            if "step" in shown:
                step = user_input.get("step")
                if step is None or step == "":
                    if old.get("step") != "source":
                        new.pop("step", None)
                elif float(step) == 0:
                    new["step"] = False
                else:
                    new["step"] = step
            action = user_input.get("ok_action", kind)
            if action == "default":
                for key in ("tap_service", "tap_data", "tap_target"):
                    new.pop(key, None)
            source = user_input.get("picture", "none")
            if source in tile_media.PICTURE_SOURCES:
                picture = {"source": source, "fit": user_input.get("picture_fit", "icon")}
                if user_input.get("picture_shape", "auto") != "auto":
                    picture["shape"] = user_input["picture_shape"]
                new["picture"] = picture
            else:
                new.pop("picture", None)
            if "graph" in shown:
                period = tile_media.normalize_graph(user_input.get("graph"))
                if period:
                    new["graph"] = period
                else:
                    new.pop("graph", None)
            if errors:
                pass  # The form comes back with what was typed.
            elif action not in ("default", "custom", "entity", "herald"):
                errors["base"] = "tile_action_invalid"
            elif source in ("camera", "url"):
                self._tile_draft = (new, action)
                return await (self.async_step_quick_controls_tile_camera() if source == "camera"
                              else self.async_step_quick_controls_tile_url())
            elif (done := await self._finish_tile(entity, new, action, errors)) is not None:
                return done
        fields = {}
        if "name" in shown:
            fields[vol.Optional("name")] = selector.TextSelector()
        for key in ("icon", "icon_on", "icon_off"):
            if key in shown:
                fields[vol.Optional(key)] = selector.IconSelector()
        if "color" in shown:
            fields[vol.Optional("color")] = selector.ColorRGBSelector()
            if _hex_rgb(old.get("color")):
                fields[vol.Optional("reset_color", default=False)] = selector.BooleanSelector()
        if "on_color" in shown:
            fields[vol.Optional("on_color")] = selector.SelectSelector(selector.SelectSelectorConfig(
                options=list(ON_COLOR_PRESETS), custom_value=True, mode=selector.SelectSelectorMode.DROPDOWN,
            ))
        fields[vol.Optional("tile_size")] = selector.SelectSelector(selector.SelectSelectorConfig(
            options=_TILE_SIZES, mode=selector.SelectSelectorMode.DROPDOWN,
        ))
        fields[vol.Optional("icon_animation")] = selector.SelectSelector(selector.SelectSelectorConfig(
            options=_TILE_ANIMATIONS, mode=selector.SelectSelectorMode.DROPDOWN,
        ))
        note = self._tile_pro_note(tile_media.PICTURE_FLAG)
        own = {"media_player": "Media artwork", "camera": "This camera"}.get(domain, "Entity picture")
        for key, choices in (
            ("picture", [
                selector.SelectOptionDict(value="none", label="None"),
                selector.SelectOptionDict(value="entity", label=own + note),
                selector.SelectOptionDict(value="camera", label="Camera snapshot" + note),
                selector.SelectOptionDict(value="url", label="Image from a URL" + note),
            ]),
            ("picture_fit", _TILE_PICTURE_FITS),
            ("picture_shape", _TILE_PICTURE_SHAPES),
        ):
            fields[vol.Optional(key)] = selector.SelectSelector(selector.SelectSelectorConfig(
                options=choices, mode=selector.SelectSelectorMode.DROPDOWN,
            ))
        if "graph" in shown:
            note = self._tile_pro_note(tile_media.GRAPH_FLAG)
            fields[vol.Optional("graph")] = selector.SelectSelector(selector.SelectSelectorConfig(
                options=[selector.SelectOptionDict(value="off", label="Off"),
                         *(selector.SelectOptionDict(value=value, label=label + note)
                           for value, label in _TILE_GRAPHS.items())],
                mode=selector.SelectSelectorMode.DROPDOWN,
            ))
        if "confirm" in shown:
            fields[vol.Optional("confirm")] = selector.SelectSelector(selector.SelectSelectorConfig(
                options=_TILE_CONFIRM, mode=selector.SelectSelectorMode.DROPDOWN,
            ))
        if "step" in shown:
            fields[vol.Optional("step")] = selector.NumberSelector(selector.NumberSelectorConfig(
                min=0, max=50, step=0.1, mode=selector.NumberSelectorMode.BOX,
            ))
        actions = list(_TILE_ACTIONS) + ([_TILE_CUSTOM] if kind == "custom" else [])
        fields[vol.Optional("ok_action")] = selector.SelectSelector(selector.SelectSelectorConfig(
            options=actions, mode=selector.SelectSelectorMode.DROPDOWN,
        ))
        fields[vol.Optional("tap_label")] = selector.TextSelector()
        suggested = {k: old[k] for k in ("name", "icon", "icon_on", "icon_off", "tap_label") if old.get(k)}
        rgb = _hex_rgb(old.get("color"))
        if rgb:
            suggested["color"] = rgb
        if old.get("on_color"):
            presets = {v: k for k, v in ON_COLOR_PRESETS.items() if v}
            suggested["on_color"] = presets.get(old["on_color"], old["on_color"])
        for key in ("tile_size", "icon_animation"):
            suggested[key] = old.get(key) or "auto"
        picture = old.get("picture") or {}
        suggested["picture"] = picture.get("source", "none")
        suggested["picture_fit"] = picture.get("fit", "icon")
        suggested["picture_shape"] = picture.get("shape", "auto")
        suggested["graph"] = old.get("graph", "off")
        suggested["confirm"] = {True: "always", False: "never"}.get(old.get("confirm"), "default")
        if isinstance(old.get("step"), bool) and old["step"] is False:
            suggested["step"] = 0
        elif isinstance(old.get("step"), (int, float)) and not isinstance(old.get("step"), bool):
            suggested["step"] = old["step"]
        suggested["ok_action"] = kind
        if user_input is not None:
            # An error keeps what was typed.
            suggested = user_input
        state = self.hass.states.get(entity)
        name = (state.attributes.get("friendly_name") if state is not None else None) or entity
        return self.async_show_form(
            step_id="quick_controls_tile",
            data_schema=self.add_suggested_values_to_schema(vol.Schema(fields), suggested),
            errors=errors,
            description_placeholders={"tile": str(name)},
        )

    def _tile_pro_note(self, flag):
        """What a Pro choice says after its name, for this TV's license and app."""
        box = getattr(self.config_entry, "runtime_data", None)
        data = getattr(box, "data", None) or {}
        notes = [] if data.get("pro") is True else ["Pro"]
        if data and data.get(flag) is not True:
            notes.append("needs a TV app update")
        return f" ({', '.join(notes)})" if notes else ""

    async def _finish_tile(self, entity, new, action, errors):
        """Ask what OK runs when that was chosen, else save. None with errors["base"] set when saving failed."""
        if action in ("entity", "herald"):
            self._tile_draft = (new, action)
            return await self.async_step_quick_controls_tile_action()
        return await self._save_tile(entity, new, errors)

    async def _tile_picture_step(self, key, field, user_input):
        """Ask for the camera or web address of a tile's picture, then go on with the tile."""
        entity = getattr(self, "_tile_entity", None)
        draft = getattr(self, "_tile_draft", None)
        if not entity or draft is None:
            return await self.async_step_quick_controls_tiles()
        new, action = draft
        errors = {}
        if user_input is not None:
            value = str(user_input.get(key) or "").strip()
            picture = tile_media.normalize_picture({**new["picture"], key: value})
            if picture is None:
                errors["base"] = "starter_camera" if key == "camera" else "picture_url_invalid"
            elif (done := await self._finish_tile(entity, {**new, "picture": picture}, action, errors)) is not None:
                return done
        else:
            overrides, _custom = self._tile_overrides()
            value = (overrides.get(entity, {}).get("picture") or {}).get(key)
        schema = vol.Schema({vol.Required(key): field})
        if value:
            schema = self.add_suggested_values_to_schema(schema, {key: value})
        return self.async_show_form(step_id=f"quick_controls_tile_{key}", data_schema=schema, errors=errors)

    async def async_step_quick_controls_tile_camera(self, user_input=None):
        return await self._tile_picture_step(
            "camera", selector.EntitySelector(selector.EntitySelectorConfig(domain="camera")), user_input
        )

    async def async_step_quick_controls_tile_url(self, user_input=None):
        return await self._tile_picture_step(
            "url", selector.TextSelector(selector.TextSelectorConfig(type=selector.TextSelectorType.URL)), user_input
        )

    async def async_step_quick_controls_tile_action(self, user_input=None):
        entity = getattr(self, "_tile_entity", None)
        draft = getattr(self, "_tile_draft", None)
        if not entity or draft is None:
            return await self.async_step_quick_controls_tiles()
        new, action = draft
        box = getattr(self.config_entry, "runtime_data", None)
        overrides, _custom = self._tile_overrides()
        old = overrides.get(entity, {})
        errors = {}
        offered = herald_actions.choices(box, herald_actions.value_of(old)) if action == "herald" and box is not None else []
        if user_input is not None:
            target = user_input.get("target")
            if action == "entity":
                call = remote_actions.ACTION_SERVICES.get(str(target or "").split(".", 1)[0])
                if isinstance(target, str) and valid_entity_id(target) and call:
                    new = {**new, "tap_service": ".".join(call), "tap_target": target}
                    new.pop("tap_data", None)
                    if (saved := await self._save_tile(entity, new, errors)) is not None:
                        return saved
            elif target in {value for value, _ in offered}:
                label = new.get("tap_label")
                if label == old.get("tap_label") and target != herald_actions.value_of(old):
                    label = None  # It named the previous action.
                new = {k: v for k, v in new.items() if k != "tap_target"}
                new.update(herald_actions.tap_override(box, target, label or None))
                if (saved := await self._save_tile(entity, new, errors)) is not None:
                    return saved
            if not errors:
                errors["base"] = "tile_action_invalid"
        if action == "entity":
            field = selector.EntitySelector(selector.EntitySelectorConfig(domain=remote_actions.ACTION_DOMAINS))
            current = old.get("tap_target") if _tile_action_kind(old) == "entity" else None
        else:
            field = selector.SelectSelector(selector.SelectSelectorConfig(
                options=[selector.SelectOptionDict(value=v, label=label) for v, label in offered],
                mode=selector.SelectSelectorMode.DROPDOWN,
            ))
            current = herald_actions.value_of(old)
        current = (user_input or {}).get("target") or current
        schema = vol.Schema({vol.Required("target"): field})
        if current:
            schema = self.add_suggested_values_to_schema(schema, {"target": current})
        return self.async_show_form(step_id="quick_controls_tile_action", data_schema=schema, errors=errors)

    async def _save_tile(self, entity, new, errors):
        """Merge one tile's overrides and save; None with errors["base"] set when the panel changed meanwhile."""
        overrides, custom_looks = self._tile_overrides()
        if new:
            overrides[entity] = new
        else:
            overrides.pop(entity, None)
        try:
            options = await layout_import.async_apply_controls(
                self.config_entry,
                self._merge_options({"quick_controls_overrides": normalize_overrides(overrides, custom_looks)}),
                getattr(self, "_qc_revision", None),
            )
        except PanelError as exc:
            errors["base"] = panel_error_key(exc)
            return None
        self._tile_entity = None
        self._tile_draft = None
        return self.async_create_entry(data=options)

    async def async_step_voice(self, user_input=None):
        old = self.config_entry.options
        keys = {
            "tts": "default_tts",
            "language": "default_language",
            "options": "default_tts_options",
        }
        if user_input is not None:
            updates = (
                {key: user_input[k] for k, key in keys.items() if k in user_input}
                if user_input.get("tts")
                else {}
            )
            return self.async_create_entry(
                data=self._merge_options(updates, remove=keys.values())
            )
        schema = vol.Schema(
            {
                vol.Optional("tts"): selector.EntitySelector({"domain": "tts"}),
                vol.Optional("language"): str,
                vol.Optional("options"): selector.ObjectSelector(),
            }
        )
        return self.async_show_form(
            step_id="voice",
            data_schema=self.add_suggested_values_to_schema(
                schema, {k: old[key] for k, key in keys.items() if key in old}
            ),
        )

    async def async_step_speakers(self, user_input=None):
        features = Feature.PLAY_MEDIA | Feature.VOLUME_SET
        eligible = [
            s.entity_id
            for s in self.hass.states.async_all("media_player")
            if s.attributes.get("supported_features", 0) & features == features
        ]
        # A chosen speaker that is off reports no features. It stays selected.
        saved = [e for e in self.config_entry.options.get("speakers", []) if e not in eligible]
        eligible += saved
        if user_input is not None and all(
            e in eligible for e in user_input["speakers"]
        ):
            self.selected = list(dict.fromkeys(user_input["speakers"]))
            if not self.selected:
                self.volumes = {}
                return await self.async_step_night()
            return await self.async_step_volumes()
        errors = {"base": "unsupported_speaker"} if user_input is not None else {}
        picker = selector.EntitySelector(
            {"multiple": True, "domain": "media_player", "include_entities": eligible}
        )
        return self.async_show_form(
            step_id="speakers",
            data_schema=vol.Schema(
                {
                    vol.Required(
                        "speakers",
                        default=(user_input or self.config_entry.options).get("speakers", []),
                    ): picker
                }
            ),
            errors=errors,
        )

    async def async_step_volumes(self, user_input=None):
        if user_input is not None:
            self.volumes = {k: int(v) for k, v in user_input.items()}
            return await self.async_step_night()
        old = self.config_entry.options.get("volumes", {})
        return self.async_show_form(
            step_id="volumes",
            data_schema=vol.Schema(
                {
                    vol.Required(
                        entity, default=old.get(entity, 50)
                    ): selector.NumberSelector({"min": 0, "max": 100, "step": 1})
                    for entity in self.selected
                }
            ),
        )

    async def async_step_night(self, user_input=None):
        if user_input is not None:
            return self.async_create_entry(
                data={
                    **self.config_entry.options,
                    "speakers": self.selected,
                    "volumes": self.volumes,
                    **user_input,
                }
            )
        old = self.config_entry.options
        return self.async_show_form(
            step_id="night",
            data_schema=vol.Schema(
                {
                    vol.Required(
                        "night_start", default=old.get("night_start", "22:00")
                    ): selector.TimeSelector(),
                    vol.Required(
                        "night_end", default=old.get("night_end", "07:00")
                    ): selector.TimeSelector(),
                    vol.Required(
                        "speaker_at_night",
                        default=old.get("speaker_at_night", "urgent"),
                    ): vol.In(["urgent", "always", "never"]),
                }
            ),
        )
