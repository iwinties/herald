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

from . import adb_remote, adb_updater, camera_test, layout_import, monitor_setup, pro, studio
from .client import ApiError, HeraldClient, valid_pin
from .const import DOMAIN, PORT, SPEAKERS
from .editor_fields import TYPOGRAPHY
from .quick_controls import (
    AUTO_CLOSE_ELIGIBLE_DOMAINS,
    BUILTIN_LOOK_LABELS,
    BUILTIN_LOOKS,
    DEFAULT_APPEARANCE,
    DEFAULT_DOCK,
    DEFAULT_LAYOUT,
    DEFAULT_POSITION,
    MAX_QUICK_CONTROLS,
    ON_COLOR_PRESETS,
    QUICK_CONTROL_DOMAINS,
    VALID_APPEARANCES,
    VALID_DOCKS,
    VALID_LAYOUTS,
    VALID_TRANSITIONS,
    _valid_color,
    find_unknown_override_keys,
    normalize_appearance,
    normalize_look_id,
    normalize_overrides,
    normalize_style,
    resolve_on_color,
)


def form_error(exc):
    return {
        "screen off": "screen_off",
        "overlay not allowed": "overlay_required",
        "try later": "pairing_locked",
        "pairing disabled": "pairing_disabled",
        "too many clients": "too_many_clients",
        "wrong code": "wrong_code",
        "pairing expired": "expired",
        "not https": "other_app",
        "no pairing": "expired",
    }.get(exc.error, "cannot_connect")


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
            self.address = dict(user_input)
            try:
                return await self.begin_pair()
            except ApiError as exc:
                errors["base"] = form_error(exc)
        return self.async_show_form(
            step_id="box",
            data_schema=vol.Schema(
                {vol.Required("host"): str, vol.Required("port", default=PORT): cv.port}
            ),
            errors=errors,
        )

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
            return self.async_abort(reason="already_configured")
        self.pair_title(discovery_info.name.removesuffix("." + discovery_info.type))
        return await self.async_step_confirm()

    def pair_title(self, name):
        self.context["title_placeholders"] = {
            "name": name,
            "host": self.address["host"],
        }

    async def async_step_confirm(self, user_input=None):
        errors = {}
        if user_input is not None:
            try:
                return await self.begin_pair()
            except ApiError as exc:
                errors["base"] = form_error(exc)
        return self.async_show_form(
            step_id="confirm",
            data_schema=vol.Schema({}),
            errors=errors,
            description_placeholders=self.context["title_placeholders"],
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
        await self.async_set_unique_id(identity)
        if self.source != config_entries.SOURCE_REAUTH:
            self._abort_if_unique_id_configured()
        self.box_name = info["name"]
        try:
            await self.client.request(
                "POST", "pair/start", {"client": "Home Assistant"}
            )
        except ApiError as exc:
            if (exc.status, exc.error) != (409, "pairing in progress"):
                raise
            return await self.async_step_code(existing=True)
        return await self.async_step_code()

    async def async_step_code(self, user_input=None, *, existing=False):
        errors = {"base": "existing_code"} if existing else {}
        if user_input is not None:
            try:
                reply = await self.client.request(
                    "POST", "pair/finish", {"client": "Home Assistant", **user_input}
                )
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
            except ApiError as exc:
                errors["base"] = form_error(exc)
        return self.async_show_form(
            step_id="code",
            description_placeholders={
                "fingerprint": " ".join(
                    self.pin[i : i + 4].upper() for i in range(0, 16, 4)
                )
            },
            data_schema=vol.Schema(
                {vol.Required("code"): selector.TextSelector({"type": "password"})}
            ),
            errors=errors,
        )


_QC_PANEL_KEYS = (
    "quick_controls_dock",
    "quick_controls_title",
    "quick_controls_show_clock",
    "quick_controls_on_color",
    "quick_controls_dock_color",
    "quick_controls_dock_opacity",
    "quick_controls_transition",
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
    selector.SelectOptionDict(value="event", label="Home Assistant"),
]


def _remote_keys_put_error(exc: ApiError) -> str:
    if exc.status == 402:
        return "pro_required"
    if exc.status == 409:
        return "revision_changed"
    if exc.status == 400:
        return "invalid_key"
    return "tv_unreachable"


def _remote_key_form_schema(defaults: dict, *, has_device: bool) -> vol.Schema:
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
        vol.Optional(
            "keep_normal", default=bool(defaults.get("keep_normal", False))
        ): selector.BooleanSelector(),
    }
    if has_device:
        fields[
            vol.Optional(
                "only_this_remote",
                default=bool(defaults.get("only_this_remote", False)),
            )
        ] = selector.BooleanSelector()
    return vol.Schema(fields)


_EDITOR_URL = "https://herald.tbrkr.co/editor.html"


class SpeakerOptions(config_entries.OptionsFlow):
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
        if data.get("edition") not in ("play", "tizen"):
            menu.append("adb_updates")
        elif data.get("edition") == "play" and data.get("remote_keys_v1") is True:
            # Play TVs never take APK updates over ADB; with Herald Remote Keys they can allow repair-only recovery.
            menu.append("adb_recovery")
        return menu

    def _menu_name(self):
        """Keep the entry name literal in Home Assistant's Markdown descriptions."""
        name = " ".join(self.config_entry.title.splitlines())
        return re.sub(r"([\\`*_<>\[\]])", r"\\\1", name)

    async def async_step_init(self, user_input=None):
        if self.config_entry.unique_id == SPEAKERS:
            menu = ["speakers", "voice", "pro"]
        else:
            menu = ["connection_test", "camera_test", "quick_controls"]
            if self.config_entry.options.get("quick_controls"):
                menu.append("quick_controls_labels")
            menu.append("studio")
            if self._tv_settings():
                menu.append("tv_settings")
            menu.append("pro")
        return self.async_show_menu(
            step_id="init", menu_options=menu,
            description_placeholders={"name": self._menu_name()},
        )

    async def async_step_tv_settings(self, user_input=None):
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

    async def async_step_camera_test(self, user_input=None):
        if user_input is not None:
            self._camera_check = self.hass.async_create_task(
                camera_test.run(
                    self.hass, self.config_entry, user_input["camera"], self.context.get("user_id"),
                    user_input.get("route", "auto"), user_input.get("still"),
                )
            )
            return await self.async_step_camera_wait()
        return self.async_show_form(
            step_id="camera_test",
            data_schema=vol.Schema({
                vol.Required("camera"): selector.EntitySelector({"domain": "camera"}),
                vol.Optional("route", default="auto"): selector.SelectSelector({
                    "options": [{"label": label, "value": value}
                                for value, label in camera_test.ROUTES.items()],
                    "mode": "dropdown",
                }),
                vol.Optional("still"): selector.EntitySelector({"domain": "camera"}),
            }),
            description_placeholders={"tv": self.config_entry.title},
        )

    async def async_step_camera_wait(self, user_input=None):
        if not self._camera_check.done():
            return self.async_show_progress(
                step_id="camera_wait", progress_action="checking_camera",
                progress_task=self._camera_check,
            )
        return self.async_show_progress_done(next_step_id="camera_result")

    async def async_step_camera_result(self, user_input=None):
        if user_input is not None:
            return await self.async_step_init()
        result = self._camera_check.result()
        if result is None:
            return self.async_show_form(step_id="camera_unavailable", data_schema=vol.Schema({}))
        return self.async_show_form(
            step_id="camera_result", data_schema=vol.Schema({}), description_placeholders=result
        )

    async def async_step_camera_unavailable(self, user_input=None):
        return await self.async_step_init()

    async def async_step_remote_keys(self, user_input=None):
        self._rk_edit_id = None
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
                    "keep_normal": bool(user_input.get("keep_normal", False)),
                }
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
                    return self.async_create_entry(data=dict(self.config_entry.options))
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
            data_schema=_remote_key_form_schema(defaults, has_device=has_device),
            errors=errors,
        )

    async def async_step_remote_keys_edit(self, user_input=None):
        box = getattr(self.config_entry, "runtime_data", None)
        if box is not None and box.remote_keys is None:
            await box.async_refresh_remote_keys()
        doc = (
            box.remote_keys
            if box is not None and isinstance(box.remote_keys, dict)
            else {"revision": 0, "keys": []}
        )
        current_keys = list(doc.get("keys") or [])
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
                options = [
                    selector.SelectOptionDict(
                        value=item["id"], label=item.get("name") or item["id"]
                    )
                    for item in current_keys
                    if isinstance(item, dict) and isinstance(item.get("id"), str)
                ]
                return self.async_show_form(
                    step_id="remote_keys_edit",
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
                    "keep_normal": bool(user_input.get("keep_normal", False)),
                }
                new_keys = [
                    updated if isinstance(item, dict) and item.get("id") == edit_id else item
                    for item in current_keys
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
                    self._rk_edit_id = None
                    await box.async_refresh_remote_keys()
                    return self.async_create_entry(data=dict(self.config_entry.options))
        defaults = (
            dict(user_input)
            if user_input is not None
            else {**existing, "only_this_remote": has_device}
        )
        return self.async_show_form(
            step_id="remote_keys_edit",
            data_schema=_remote_key_form_schema(defaults, has_device=has_device),
            errors=errors,
        )

    async def async_step_remote_keys_remove(self, user_input=None):
        box = getattr(self.config_entry, "runtime_data", None)
        if box is not None and box.remote_keys is None:
            await box.async_refresh_remote_keys()
        doc = (
            box.remote_keys
            if box is not None and isinstance(box.remote_keys, dict)
            else {"revision": 0, "keys": []}
        )
        current_keys = list(doc.get("keys") or [])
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
                    return self.async_create_entry(data=dict(self.config_entry.options))
        options = [
            selector.SelectOptionDict(
                value=item["id"], label=item.get("name") or item["id"]
            )
            for item in current_keys
            if isinstance(item, dict) and isinstance(item.get("id"), str)
        ]
        return self.async_show_form(
            step_id="remote_keys_remove",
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
                data={
                    **old,
                    "tv_volume_enabled": bool(
                        user_input.get("tv_volume_enabled", False)
                    ),
                },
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
            if remote_keys:
                edition_note += (
                    " The Herald Remote Keys add-on adds remote keys and, with Pro, Home and Back."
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
        elif tv_edition == "tizen":
            edition_note = (
                "This TV runs Herald for Tizen. Display cards, chimes and local pairing run directly on the TV without Android ADB."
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

    async def async_step_adb_remote(self, user_input=None):
        """Discovery needs separate consent even when ADB updates are already on."""
        entry = self.config_entry
        old = entry.options.get(adb_remote.OPTION)
        if not isinstance(old, dict):
            old = {}
        errors = {}
        fingerprint = "—"
        if user_input is None:
            try:
                fingerprint = await adb_updater.read_existing_key_fingerprint(self.hass) or "—"
            except adb_updater.AdbUpdateError:
                pass
        port = old.get("port", entry.options.get("adb_port", 5555))
        if user_input is not None:
            if user_input.get("enabled") is not True:
                options = dict(entry.options)
                options.pop(adb_remote.OPTION, None)
                return self.async_create_entry(title="", data=options)
            port = user_input.get("port", port)
            box = entry.runtime_data
            if not adb_remote.eligible(box):
                errors["base"] = "remote_unavailable"
            else:
                try:
                    self._remote_host = entry.data["host"]
                    self._remote_port = port
                    _, fingerprint = await adb_updater.ensure_adb_key(self.hass)
                    self._sources = await adb_remote.discover(box, port)
                    if self._sources:
                        return await self.async_step_adb_remote_source()
                    errors["base"] = "remote_unavailable"
                except adb_updater.AdbUpdateError as exc:
                    errors["base"] = exc.code
                except Exception:
                    errors["base"] = "remote_unavailable"
        return self.async_show_form(
            step_id="adb_remote",
            data_schema=vol.Schema({
                vol.Required("enabled", default=bool(old or errors)): selector.BooleanSelector(),
                vol.Required("port", default=port): vol.All(vol.Coerce(int), vol.Range(min=1, max=65535)),
            }),
            description_placeholders={"fingerprint": fingerprint},
            errors=errors,
        )

    async def async_step_adb_remote_source(self, user_input=None):
        if user_input is not None:
            self._remote_node = user_input["node"]
            return await self.async_step_adb_remote_keys()
        return self.async_show_form(
            step_id="adb_remote_source",
            data_schema=vol.Schema({
                vol.Required("node"): selector.SelectSelector(
                    selector.SelectSelectorConfig(options=[
                        {"value": node, "label": f"{src.name} ({node})"}
                        for node, src in self._sources.items()
                    ])
                )
            }),
        )

    async def async_step_adb_remote_keys(self, user_input=None):
        entry = self.config_entry
        old = entry.options.get(adb_remote.OPTION) or {}
        source = self._sources[self._remote_node]
        errors = {}
        if user_input is not None:
            keys = sorted(set(user_input.get("keys", [])))
            if (
                keys and set(keys) <= source.keys
                and entry.data["host"] == self._remote_host
                and adb_remote.eligible(entry.runtime_data)
            ):
                cfg = dict(host=self._remote_host, port=self._remote_port, node=self._remote_node,
                           identity=source.identity, keys=keys)
                return self.async_create_entry(
                    title="", data={**entry.options, adb_remote.OPTION: cfg}
                )
            errors["base"] = "remote_unavailable"
        saved = old.get("keys", []) if old.get("identity") == source.identity else []
        return self.async_show_form(
            step_id="adb_remote_keys",
            data_schema=vol.Schema({
                vol.Required("keys", default=saved): selector.SelectSelector(
                    selector.SelectSelectorConfig(options=sorted(source.keys), multiple=True)
                )
            }),
            errors=errors,
        )

    async def async_step_adb_updates(self, user_input=None):
        old = self.config_entry.options or {}
        box = getattr(self.config_entry, "runtime_data", None)
        tv_edition = (box.data or {}).get("edition") if box is not None and isinstance(box.data, dict) else None
        errors: dict[str, str] = {}
        fingerprint = "generated automatically when enabled"
        try:
            existing_fp = await adb_updater.read_existing_key_fingerprint(
                self.hass, (old.get("adb_key_path") or "").strip() or None
            )
            if existing_fp:
                fingerprint = existing_fp
        except adb_updater.AdbUpdateError:
            fingerprint = "invalid key path"

        if user_input is None and tv_edition == "tizen":
            try:
                adb_updater.resolve_edition("auto", tv_edition)
            except adb_updater.AdbUpdateError as exc:
                errors["base"] = exc.code

        if user_input is not None:
            enabled = bool(user_input.get("adb_update_enabled", False))
            restart = bool(user_input.get("adb_restart_enabled", old.get("adb_restart_enabled", True)))
            port = int(user_input.get("adb_port", old.get("adb_port", 5555)))
            edition_choice = str(user_input.get("adb_edition", old.get("adb_edition", "auto"))).strip() or "auto"
            key_path_input = str(user_input.get("adb_key_path", "")).strip()
            if enabled:
                try:
                    adb_updater.resolve_edition(edition_choice, tv_edition)
                    key_path, fingerprint = await adb_updater.ensure_adb_key(
                        self.hass, key_path_input or None
                    )
                    host = (self.config_entry.data or {}).get("host", "")
                    await adb_updater.test_adb_connection(self.hass, host, port, key_path)
                except adb_updater.AdbUpdateError as exc:
                    errors["base"] = exc.code
            if not errors:
                merged = {
                    **old,
                    "adb_update_enabled": enabled,
                    "adb_restart_enabled": restart,
                    "adb_port": port,
                    "adb_edition": edition_choice,
                    "adb_key_path": key_path_input,
                }
                return self.async_create_entry(title="", data=merged)

        cur_enabled = bool((user_input or old).get("adb_update_enabled", False))
        cur_restart = bool((user_input or old).get("adb_restart_enabled", True))
        cur_port = int((user_input or old).get("adb_port", 5555))
        cur_edition = str((user_input or old).get("adb_edition", "auto"))
        cur_key = str((user_input or old).get("adb_key_path", ""))
        schema = vol.Schema(
            {
                vol.Optional("adb_update_enabled", default=cur_enabled): selector.BooleanSelector(),
                vol.Optional("adb_restart_enabled", default=cur_restart): selector.BooleanSelector(),
                vol.Optional("adb_port", default=cur_port): vol.All(
                    vol.Coerce(int), vol.Range(min=1, max=65535)
                ),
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

    async def async_step_adb_recovery(self, user_input=None):
        """Repair-only ADB on Play TVs with Herald Remote Keys: turns the remote shortcut back on, never installs an APK."""
        old = self.config_entry.options or {}
        errors: dict[str, str] = {}
        fingerprint = "generated automatically when enabled"
        try:
            existing_fp = await adb_updater.read_existing_key_fingerprint(
                self.hass, (old.get("adb_key_path") or "").strip() or None
            )
            if existing_fp:
                fingerprint = existing_fp
        except adb_updater.AdbUpdateError:
            fingerprint = "invalid key path"

        if user_input is not None:
            enabled = bool(user_input.get("adb_recovery_enabled", False))
            port = int(user_input.get("adb_port", old.get("adb_port", 5555)))
            key_path_input = str(user_input.get("adb_key_path", "")).strip()
            if enabled:
                try:
                    key_path, fingerprint = await adb_updater.ensure_adb_key(
                        self.hass, key_path_input or None
                    )
                    host = (self.config_entry.data or {}).get("host", "")
                    await adb_updater.test_adb_connection(self.hass, host, port, key_path)
                except adb_updater.AdbUpdateError as exc:
                    errors["base"] = exc.code
            if not errors:
                return self.async_create_entry(
                    title="",
                    data={
                        **old,
                        "adb_recovery_enabled": enabled,
                        "adb_port": port,
                        "adb_key_path": key_path_input,
                    },
                )

        cur_enabled = bool((user_input or old).get("adb_recovery_enabled", False))
        cur_port = int((user_input or old).get("adb_port", 5555))
        cur_key = str((user_input or old).get("adb_key_path", ""))
        schema = vol.Schema(
            {
                vol.Optional("adb_recovery_enabled", default=cur_enabled): selector.BooleanSelector(),
                vol.Optional("adb_port", default=cur_port): vol.All(
                    vol.Coerce(int), vol.Range(min=1, max=65535)
                ),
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
                        updated = {k: v for k, v in old.items() if k != "pro_license_token"}
                        return self.async_create_entry(data=updated)
                    return self.async_create_entry(data=dict(old))
            else:
                raw_key = str(user_input.get("license_key") or "").strip()
                # A blank standalone form is a no-op. During import, leave the
                # design pending and let the normal key validator offer a retry.
                if not raw_key and not getattr(self, "_design", None):
                    return self.async_create_entry(data=dict(old))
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
                                return self.async_create_entry(data={**old, "pro_license_token": token})
                            if getattr(self, "_design", None):
                                # The key may be valid while this particular TV is still offline.
                                return await self.async_step_check_import()
                            return self.async_create_entry(data=dict(old))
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
                self._read_design(raw, sharing=True)
                if len(raw.encode()) > 8192:
                    raise ValueError
                self._share_design = json.loads(raw)
            except PermissionError:
                errors["design"] = "design_pro"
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
        design = layout_import.parse_design(raw, status.get("pro") is True)
        if sharing:
            return design
        if design["style"].get("camera_buttons") == "floating" and status.get("floating_icons_v1") is not True:
            raise layout_import.UnsupportedIcons
        if status.get("surface_detail_v1") is not True and layout_import.uses_details(design):
            raise layout_import.UnsupportedDetails
        if status.get("typography_v1") is not True and TYPOGRAPHY.keys() & design["style"].keys():
            raise layout_import.UnsupportedTypography
        if status.get("gradient_stops_v1") is not True:
            if "gradient_stops" in design["style"] or any(
                t.get("gradient_stops", "inherit") != "inherit" for t in design.get("tiles", [])
            ):
                raise layout_import.UnsupportedStops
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
                self._read_design(raw)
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
            data_schema=vol.Schema({
                vol.Required("design"): selector.TextSelector({"multiline": True}),
                vol.Optional("report_outcome", default=False): selector.BooleanSelector(),
            }),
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
        except (PermissionError, layout_import.UnsupportedDesign):
            return await self.async_step_import_design({
                "design": self._design, "report_outcome": self._report_outcome,
            })
        errors = {}
        entry = self.config_entry
        box = getattr(entry, "runtime_data", None)
        fields = {}
        labels = design.get("labels", [])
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
            verified_pro = await studio.live_pro(box)
            layout_import.parse_design(self._design, verified_pro)
            return verified_pro

        async def save():
            # Recheck the selected box and the design after waiting behind another import.
            if getattr(entry, "runtime_data", None) is not box or not getattr(box, "device_id", None):
                raise HomeAssistantError("Unavailable TV")
            self._read_design(self._design)
            if labels:
                options = layout_import.bind_controls(design, entities, entry.options)
                # Commit before accounting. The options flow will see identical data.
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
                except vol.Invalid:
                    errors["base"] = "design_unavailable"
                except ValueError:
                    errors["base"] = "design_entities"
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
            step_id="review_design", errors=errors, data_schema=vol.Schema(fields),
            description_placeholders={"tv": entry.title, "name": design["name"], "summary": summary},
        )

    async def async_step_quick_controls(self, user_input=None):
        old = self.config_entry.options
        box = getattr(self.config_entry, "runtime_data", None)
        custom_looks = getattr(box, "custom_look_ids", frozenset())
        box_data = getattr(box, "data", None) if box is not None else None
        is_pro = isinstance(box_data, dict) and box_data.get("pro") is True
        cap = MAX_QUICK_CONTROLS if is_pro else pro.FREE_QUICK_CONTROLS
        errors: dict[str, str] = {}
        flat_input = _flatten_qc_input(user_input) if user_input is not None else None
        if flat_input is not None:
            raw_entities = list(dict.fromkeys(flat_input.get("quick_controls") or []))
            if len(raw_entities) > cap:
                errors["quick_controls"] = "too_many_entities" if is_pro else "too_many_entities_free"
            entities = raw_entities[:cap]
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
                draft = {
                    **old,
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
                    "quick_controls_auto_close_domains": ac_domains,
                    "quick_controls_look": look,
                    "quick_controls_style": style,
                    "quick_controls_overrides": overrides,
                }
                if dock_op is not None:
                    draft["quick_controls_dock_opacity"] = dock_op
                else:
                    draft.pop("quick_controls_dock_opacity", None)
                if auto_close is not None:
                    draft["quick_controls_auto_close"] = auto_close
                else:
                    draft.pop("quick_controls_auto_close", None)
                if flat_input.get("edit_labels") and entities:
                    self._qc_draft = draft
                    return await self.async_step_quick_controls_labels()
                return self.async_create_entry(data=draft)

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
                        {"value": "quick-controls", "label": f"{BUILTIN_LOOK_LABELS['quick-controls']} (Pro)"},
                        *[
                            {
                                "value": k,
                                "label": (
                                    f"{BUILTIN_LOOK_LABELS.get(k, k)} (Pro)"
                                    if k in pro.PRO_BUILTIN_LOOKS
                                    else BUILTIN_LOOK_LABELS.get(k, k)
                                ),
                            }
                            for k in BUILTIN_LOOKS
                            if k != "quick-controls"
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

        if isinstance(box_data, dict) and (box_data.get("style_v3") is not True or "pro" not in box_data):
            tv_summary = "This TV runs an older Herald app. Update it to use Quick Controls."
        elif is_pro:
            tv_summary = (
                "With Pro, you can show up to 10 controls, live cameras and sensors on this TV. "
                "Choose tiles or cards for the HUD."
            )
        else:
            tv_summary = (
                "Free includes up to 3 controls in a row or column with a subtle backdrop. "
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
        base = getattr(self, "_qc_draft", None) or dict(self.config_entry.options)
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
            return self.async_create_entry(
                data={**base, "quick_controls_overrides": normalize_overrides(overrides)}
            )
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
            step_id="quick_controls_labels",
            description_placeholders={"entities": names_hint},
            data_schema=self.add_suggested_values_to_schema(schema, suggested),
        )

    async def async_step_voice(self, user_input=None):
        old = self.config_entry.options
        keys = {
            "tts": "default_tts",
            "language": "default_language",
            "options": "default_tts_options",
        }
        if user_input is not None:
            updated = {k: v for k, v in old.items() if k not in keys.values()}
            if user_input.get("tts"):
                updated.update(
                    {key: user_input[k] for k, key in keys.items() if k in user_input}
                )
            return self.async_create_entry(data=updated)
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
        if user_input is not None and all(
            e in eligible for e in user_input["speakers"]
        ):
            self.selected = list(dict.fromkeys(user_input["speakers"]))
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
                        default=self.config_entry.options.get("speakers", []),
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
