"""Check translated UI contracts using only the standard library, also in the public tree."""

import json
from pathlib import Path
import re
import unicodedata
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]
HA = ROOT / "custom_components/herald"
APP = ROOT / "app"


def flatten(tree, path=()):
    if isinstance(tree, dict):
        for key, value in tree.items():
            yield from flatten(value, (*path, key))
    else:
        yield ".".join(path), tree


def load_json(path):
    def unique(pairs):
        result = dict(pairs)
        assert len(result) == len(pairs), path
        return result

    return json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique)


def strings(path):
    return dict(flatten(load_json(path)))


def check_services(tree, lang):
    """Guard the hassfest service translation schema for services present in strings.json."""
    services = tree.get("services")
    assert isinstance(services, dict) and services, (lang, "services")
    for service, entry in services.items():
        assert re.fullmatch(r"[a-z0-9_]+", service), (lang, service)
        assert isinstance(entry, dict), (lang, service)
        assert set(entry) <= {"name", "description", "fields", "sections"}, (lang, service, set(entry))
        for required in ("name", "description"):
            value = entry.get(required)
            assert isinstance(value, str) and value and value == value.strip(), (lang, service, required)
        if "fields" in entry:
            fields = entry["fields"]
            assert isinstance(fields, dict) and fields, (lang, service, "fields")
            for field, fentry in fields.items():
                assert re.fullmatch(r"[a-z0-9_]+", field), (lang, service, field)
                assert isinstance(fentry, dict), (lang, service, field)
                assert set(fentry) <= {"name", "description", "example"}, (lang, service, field, set(fentry))
                name = fentry.get("name")
                assert isinstance(name, str) and name and name == name.strip(), (lang, service, field, "name")
                for optional in ("description", "example"):
                    if optional in fentry:
                        value = fentry[optional]
                        assert isinstance(value, str) and value and value == value.strip(), (
                            lang, service, field, optional
                        )
        if "sections" in entry:
            sections = entry["sections"]
            assert isinstance(sections, dict) and sections, (lang, service, "sections")
            for section, sentry in sections.items():
                assert re.fullmatch(r"[a-z0-9_]+", section), (lang, service, section)
                assert isinstance(sentry, dict), (lang, service, section)
                assert set(sentry) <= {"name", "description"}, (lang, service, section, set(sentry))
                name = sentry.get("name")
                assert isinstance(name, str) and name and name == name.strip(), (lang, service, section, "name")
                if "description" in sentry:
                    value = sentry["description"]
                    assert isinstance(value, str) and value and value == value.strip(), (
                        lang, service, section, "description"
                    )
    for service, described_fields in (
        ("set_viewing_mode", ("exit_guest",)),
        ("set_viewing_context", ("entities", "link")),
        ("show_card", ("delivery", "wait_s")),
        ("run_camera_tour", ("tour_id",)),
        ("select_quick_controls_panel", ("panel_id",)),
    ):
        for field in described_fields:
            desc = services[service]["fields"][field].get("description")
            assert isinstance(desc, str) and desc and desc == desc.strip(), (lang, service, field, "description")
    for key, value in flatten(services, ("services",)):
        assert "—" not in value and ";" not in value, (lang, key)


def resources(suffix=""):
    root = ElementTree.parse(APP / f"res/values{suffix}/strings.xml").getroot()
    values = {item.attrib["name"]: item.text for item in root}
    assert len(values) == len(root)
    return values


def check(expected, actual, lang):
    assert expected.keys() == actual.keys(), (lang, expected.keys() ^ actual.keys())
    for key, source in expected.items():
        value = actual[key]
        assert value and value.strip() and "\ufffd" not in value, (lang, key)
        assert unicodedata.normalize("NFC", value) == value, (lang, key)
        # good-test: a shortened quote replaced two whole descriptions.
        assert not value.startswith(("…", "...")) or source.startswith(("…", "...")), (lang, key)
        assert len(source) < 40 or len(value) >= 0.4 * len(source), (lang, key, value)
        for pattern in (
            r"\{[^{}]+\}", r"%\d+\$[sd]", r"https?://[^\s)\\]+", r"\]\([^)]+\)",
            r"\x60{3}yaml.*?\x60{3}", r"front_fixed: ffmpeg:front#video=copy",
            r"adb shell .*?(?:\ballow\b|TvStateNotificationListener)",
        ):
            assert sorted(re.findall(pattern, source, re.S)) == sorted(
                re.findall(pattern, value, re.S)
            ), (lang, key, pattern)
        if lang != "en":
            assert "from a computer" not in value, (lang, key)
        assert not re.search(r"%[A-Z]+%", value), (lang, key)


def main():
    ha_tree = load_json(HA / "strings.json")
    check_services(ha_tree, "strings.json")
    ha = dict(flatten(ha_tree))
    tv = resources()
    assert ha == strings(HA / "translations/en.json")
    assert (HA / "strings.json").read_bytes() == (HA / "translations/en.json").read_bytes()
    camera_result_key = "options.step.camera_result.description"
    expected_camera_placeholders = sorted(re.findall(r"\{[^{}]+\}", ha[camera_result_key]))
    assert expected_camera_placeholders == sorted(
        ["{outcome}", "{preparation}", "{still}", "{timing}", "{transport}", "{backup}", "{previous}"]
    ), expected_camera_placeholders
    for lang in ("en", "de", "es", "fr", "it", "nl", "ru", "sl"):
        loc_tree = load_json(HA / f"translations/{lang}.json")
        check_services(loc_tree, lang)
        loc = dict(flatten(loc_tree))
        check(ha, loc, lang)
        actual_placeholders = sorted(re.findall(r"\{[^{}]+\}", loc[camera_result_key]))
        assert actual_placeholders == expected_camera_placeholders, (lang, actual_placeholders)
        retry = loc["options.step.import_limit.menu_options.check_import"]
        assert "**" + retry + "**" in loc["common.pro_import_play"], lang
        assert "Google Play" in loc["common.pro_play"], lang
        # Both are TV licenses. Herald Complete is sold in the phone app.
        assert "Complete" not in loc["common.pro_purchase"], lang
        assert "HRLD1" in loc["common.pro_web"], lang
        assert "Supporter" in loc["common.pro_purchase"] and "TV Pro" in loc["common.pro_purchase"], lang
        # The page behind the link names the price. An installed text would keep an old one.
        assert not re.search(r"\d", loc["common.pro_purchase"]), lang
        if lang != "en":
            assert loc["config.step.user.title"] != ha["config.step.user.title"], lang
            for service in ha_tree["services"]:
                assert loc_tree["services"][service]["description"] != ha_tree["services"][service]["description"], (
                    lang, service, "description"
                )
    print(f"PASS 8-locale HA parity ({len(ha)} strings each): en, de, es, fr, it, nl, ru, sl")
    # These copy checks moved here with the corresponding text from Setup.java.
    for word in ("before pairing", "fingerprints", "Play edition", "revoke access", "Uninstall Herald",
                 "usage-day", "reminder", "never leaves the TV", "turn off Pro reminders",
                 "Herald Pro", "original Free limits", "Update in place",
                 "https://github.com/iwinties/herald/blob/main/docs/PRIVACY.md",
                 "https://github.com/iwinties/herald/issues"):
        assert word in tv["privacy_text"], word
    for key in ("pro_free", "pro_free_existing"):
        assert sorted(re.findall(r"%\d+\$[sd]", tv[key])) == ["%1$d", "%2$d", "%3$d", "%4$d"], key
        for word in ("buttons", "Quick Controls", "status chips", "saved custom Looks", "import"):
            assert word in tv[key], (key, word)
        assert "free import" not in tv[key].lower(), key
    assert "manual walls" in tv["pro_free"] and "automatic rotation" not in tv["pro_free"]
    assert "original Free limits" in tv["pro_free_existing"] and "automatic rotation" in tv["pro_free_existing"]
    assert "Viewing modes" in tv["pro_dash"] and "pause" in tv["pro_dash_info"] and "Metrics" in tv["pro_dash_info"]
    assert "tours" in tv["pro_camera"]
    for word in ("named camera tours", "six buttons", "follow motion"):
        assert word in tv["pro_camera_info"], word
    for stale in ("switch feeds", "automatic rotation", "timed", "9-feed"):
        assert stale not in tv["pro_camera_info"].lower(), stale
    assert "panels" in tv["pro_controls"]
    for word in ("8 saved panels", "10 tiles"):
        assert word in tv["pro_controls_info"], word
    settings_activity = (APP / "src/co/tbrkr/herald/SettingsActivity.java").read_text(encoding="utf-8")
    assert "getString(R.string.pro_free)" not in settings_activity
    for token in ("settingsPolicy", "R.string.pro_free_existing", "R.string.pro_free",
                  ".buttons()", ".controls()", ".chips()", ".looks()",
                  "getString(R.string.pro_dash_info)", "getString(R.string.pro_controls_info)",
                  "getString(R.string.pro_camera_info)"):
        assert token in settings_activity, token
    assert settings_activity.count("addProFreeFooter(") >= 4  # helper declaration + Play/unavailable/sideload Free routes
    assert tv["ready"] == "Ready" and tv["need_overlay"] == "Allow overlay access first"
    for language, sample in (("en", "Setup"), ("de", "Einrichtung"), ("fr", "Configuration"),
                             ("nl", "Instellen"), ("ru", "Настройка"), ("it", "Configurazione"),
                             ("sl", "Priprava")):
        catalog = strings(HA / f"translations/{language}.json")
        android = resources("" if language == "en" else "-" + language)
        suffix = "" if language == "en" else "-" + language
        scenes = ElementTree.parse(APP / f"res/values{suffix}/showcase.xml").getroot()
        samples = scenes.find("string-array[@name='showcase_scenes']")
        assert samples is not None and len(samples) == 3 * 5
        for line in samples:
            assert line.text and line.text.strip() and "\ufffd" not in line.text and len(line.text) <= 82
        scenes.remove(samples)
        expected = {"lamps": 2}
        assert [scene.attrib["name"] for scene in scenes] == ["showcase_" + key for key in expected]
        for scene, buttons in zip(scenes, expected.values(), strict=True):
            assert len(scene) == (0 if language == "en" else 3 + buttons)
            for index, line in enumerate(scene):
                assert line.text and line.text.strip() and "\ufffd" not in line.text
                assert index < 3 or len(line.text) <= 24, (language, line.text)
        check(ha, catalog, language)
        check(tv, android, language)
        assert android["nav_setup"] == sample
        assert sample in catalog["config.step.box.description"]
        for word in ("Google Fonts", "Polar", "herald.tbrkr.co/v1/latest", "MQTT", "ntfy", "Herald Pro"):
            assert word in android["privacy_text"], (language, word)
        assert "AccessibilityService" in android["monitor_shortcut_description"]
        assert "MQTT" in android["access_data"] and "Home Assistant" in android["access_data"]
        assert android["pair_app"] in android["fire_adb"]
        assert android["nav_pair"] in android["fire_adb"]
        assert "—" not in android["fire_adb"] + android["battery_adb"]
        for role in ("Sender", "Household", "Manager"):
            assert android["role_" + role.lower()].startswith(role + " · ")
        assert "Herald Companion" in android["scan_qr"]
        assert "PiPup" in android["port_conflict"]
        assert "%1$s" in android["port_conflict"]
        assert android["app_name"] == "Herald"
        # Keep phone, Play and household terms aligned with actual navigation labels.
        assert android["activate_phone"] in catalog["common.pro_web"]
        retry = catalog["options.step.import_limit.menu_options.check_import"]
        assert "**" + retry + "**" in catalog["common.pro_import_play"]
        assert "Google Play" in catalog["common.pro_play"]
        assert "HRLD1" in catalog["common.pro_web"]
        assert "herald.tbrkr.co/activate" in android["pro_manual"]
        assert "%1$d%%" in android["demo_light"].replace("\u00a0", "")
        for key in ("play_once", "play_check", "play_unavailable", "play_later"):
            assert "Google Play" in android[key] and "$" not in android[key]
        for offer in (android["pro_qr_help"], android["pro_choose"], catalog["common.pro_purchase"]):
            assert "Supporter" in offer and "TV Pro" in offer
            assert not re.search(r"\d+[.,]\d", offer), (language, offer)
        assert android["pro_free"] != android["pro_free_existing"], language
        for key in ("pro_free", "pro_free_existing"):
            stripped = re.sub(r"%\d+\$d", "", android[key])
            assert re.findall(r"\d+", stripped) == ["10", "1"], (language, key, stripped)
        for mode in ("view_cinema", "view_gaming", "view_guest", "view_night"):
            assert android[mode] in android["pro_dash_info"], (language, mode)
        assert re.findall(r"\d+", android["pro_camera_info"]) == ["8"], (language, android["pro_camera_info"])
        assert re.findall(r"\d+", android["pro_controls_info"]) == ["8", "10"], (language, android["pro_controls_info"])
        for key in ("pro_free", "pro_free_existing", "pro_dash", "pro_dash_info", "pro_camera",
                    "pro_camera_info", "pro_controls", "pro_controls_info", "pro_remote",
                    "pro_remote_info", "pro_looks", "pro_looks_info", "pro_whole", "pro_whole_info"):
            text = re.sub(r"%\d+\$[sd]", "", android[key])
            for forbidden in ("$", "http", "herald.tbrkr.co", "Polar", "Supporter", "Replay", "Spotlight", "ONVIF"):
                assert forbidden not in text, (language, key, forbidden)
        if language != "en":
            for key in ("preview_pro", "demo_short", "next_look", "buy_pro", "pro_keys", "pro_qr_help",
                        "pro_home", "pro_price", "demo_help", "pro_free", "pro_free_existing",
                        "pro_dash", "pro_dash_info", "pro_camera", "pro_camera_info",
                        "pro_controls", "pro_controls_info", "privacy_text"):
                assert android[key] != tv[key], (language, key)
            assert catalog["config.step.user.title"] != ha["config.step.user.title"]
            assert android["room_answered"] != tv["room_answered"]
            assert android["access_optional"] != tv["access_optional"]
        print(f"PASS {language}: {len(catalog)} Home Assistant and {len(android)} TV strings")


if __name__ == "__main__":
    main()
