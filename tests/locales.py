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


def strings(path):
    def unique(pairs):
        result = dict(pairs)
        assert len(result) == len(pairs), path
        return result

    return dict(flatten(json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique)))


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
    ha = strings(HA / "strings.json")
    tv = resources()
    assert ha == strings(HA / "translations/en.json")
    assert (HA / "strings.json").read_bytes() == (HA / "translations/en.json").read_bytes()
    camera_result_key = "options.step.camera_result.description"
    expected_camera_placeholders = sorted(re.findall(r"\{[^{}]+\}", ha[camera_result_key]))
    assert expected_camera_placeholders == sorted(
        ["{outcome}", "{preparation}", "{still}", "{timing}", "{transport}", "{backup}", "{previous}"]
    ), expected_camera_placeholders
    for lang in ("en", "de", "es", "fr", "it", "ru"):
        loc = strings(HA / f"translations/{lang}.json")
        check(ha, loc, lang)
        actual_placeholders = sorted(re.findall(r"\{[^{}]+\}", loc[camera_result_key]))
        assert actual_placeholders == expected_camera_placeholders, (lang, actual_placeholders)
        retry = loc["options.step.import_limit.menu_options.check_import"]
        assert "**" + retry + "**" in loc["common.pro_import_play"], lang
        assert "Google Play" in loc["common.pro_play"], lang
        assert "Herald Complete" in loc["common.pro_purchase"], lang
        assert "HRLD1" in loc["common.pro_web"], lang
        assert "Supporter" in loc["common.pro_purchase"] and "TV Pro" in loc["common.pro_purchase"], lang
        assert re.findall(r"\d+\.\d+", loc["common.pro_purchase"].replace(",", ".")) == ["19.99", "5.99"], lang
        if lang != "en":
            assert loc["config.step.user.title"] != ha["config.step.user.title"], lang
    print(f"PASS 6-locale HA parity ({len(ha)} strings each): en, de, es, fr, it, ru")
    # These copy checks moved here with the corresponding text from Setup.java.
    for word in ("before pairing", "fingerprints", "Play edition", "revoke access", "Uninstall Herald",
                 "https://github.com/iwinties/herald/blob/main/docs/PRIVACY.md",
                 "https://github.com/iwinties/herald/issues"):
        assert word in tv["privacy_text"], word
    assert tv["ready"] == "Ready" and tv["need_overlay"] == "Allow overlay access first"
    for language, sample in (("en", "Setup"), ("de", "Einrichtung"), ("fr", "Configuration"),
                             ("ru", "Настройка"), ("it", "Configurazione")):
        catalog = strings(HA / f"translations/{language}.json")
        android = resources("" if language == "en" else "-" + language)
        suffix = "" if language == "en" else "-" + language
        scenes = ElementTree.parse(APP / f"res/values{suffix}/showcase.xml").getroot()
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
        for word in ("Google Fonts", "Polar", "herald.tbrkr.co/v1/latest", "MQTT", "ntfy"):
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
        assert "Herald Complete" in catalog["common.pro_purchase"]
        assert "HRLD1" in catalog["common.pro_web"]
        assert "herald.tbrkr.co/activate" in android["pro_manual"]
        assert "%1$d%%" in android["demo_light"].replace("\u00a0", "")
        for key in ("play_once", "play_check", "play_unavailable", "play_later"):
            assert "Google Play" in android[key] and "$" not in android[key]
        for offer in (android["pro_qr_help"], android["pro_choose"], catalog["common.pro_purchase"]):
            assert "Supporter" in offer and "TV Pro" in offer
            assert re.findall(r"\d+\.\d+", offer.replace(",", ".")) == ["19.99", "5.99"]
        if language != "en":
            for key in ("preview_pro", "demo_short", "next_look", "buy_pro", "pro_keys", "pro_qr_help",
                        "pro_home", "pro_price", "demo_help", "pro_free"):
                assert android[key] != tv[key], (language, key)
            assert catalog["config.step.user.title"] != ha["config.step.user.title"]
            assert android["room_answered"] != tv["room_answered"]
            assert android["access_optional"] != tv["access_optional"]
        print(f"PASS {language}: {len(catalog)} Home Assistant and {len(android)} TV strings")


if __name__ == "__main__":
    main()
