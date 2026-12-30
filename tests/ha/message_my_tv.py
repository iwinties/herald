"""Load the dashboard and use its helpers to exercise the actual automation on two fake TVs."""
from pathlib import Path
import asyncio
import shutil
import yaml

from homeassistant.core import Context
from homeassistant.setup import async_setup_component

from fake_herald import pair, run, until


async def exercise(hass, a, b, root):
    box = (await pair(hass, a)).runtime_data
    await pair(hass, b)
    repo = Path(__file__).parents[2]
    dashboard = yaml.safe_load((repo / "examples/message-my-tv.yaml").read_text())
    draft = dashboard["cards"][0]["entities"][0]["entity"]
    action = dashboard["cards"][1]["tap_action"]
    button = action["target"]["entity_id"]
    assert action["perform_action"] == "input_button.press"
    path = Path(hass.config.config_dir)
    blueprint = Path("blueprints/automation/herald/message_my_tv.yaml")
    (path / blueprint.parent).mkdir(parents=True, exist_ok=True)
    shutil.copy2(repo / blueprint, path / blueprint)
    user = "a" * 32
    notices = []

    async def capture(call):
        notices.append(call.data["message"])

    hass.services.async_register("notify", "mobile_app_fixture", capture)
    hass.states.async_set(draft, "Can you help?")
    hass.states.async_set(button, "unknown")
    config = path / "configuration.yaml"
    data = (yaml.safe_load(config.read_text()) or {}) if config.exists() else {}
    data["automation"] = [{
        "id": "send_message", "alias": "Send message",
        "use_blueprint": {"path": "herald/message_my_tv.yaml", "input": {
            "draft": draft, "send": button, "tv": box.device_id, "sender": user,
            "phone": "notify.mobile_app_fixture", "include_call": True,
        }},
    }]
    config.write_text(yaml.safe_dump(data))
    if "automation" in hass.config.components:
        await hass.services.async_call("automation", "reload", blocking=True)
    else:
        assert await async_setup_component(hass, "automation", {"automation": data["automation"]})
    await hass.async_block_till_done()
    assert hass.states.get("automation.send_message").state == "on"

    async def press(number, owner=user):
        hass.states.async_set(button, str(number), context=Context(user_id=owner))
        await asyncio.sleep(0.1)

    await press(1, "b" * 32)
    await press(2, None)
    hass.states.async_set(draft, "    ")
    await press(3)
    assert not a.seen("POST", "cards")
    hass.states.async_set(draft, "Can you help?")
    await press(4)
    await until(lambda: a.seen("POST", "cards"))
    card = a.seen("POST", "cards")[0]
    assert card["message"] == "Can you help?" and not b.seen("POST", "cards")
    key = card["id"]
    await press(5)
    assert len(a.seen("POST", "cards")) == 1
    b.emit("card.button", id=key, button="yes_reply")
    a.emit("card.button", id="different", button="yes_reply")
    a.emit("card.button", id=key, button="wrong")
    a.emit("card.button", id=key, button="call")
    await until(lambda: notices)
    assert notices == ["Call me"]
    # The automation ignores a press while it runs, and it is still running when the notice arrives.
    await until(lambda: hass.states.get("automation.send_message").attributes["current"] == 0)
    await press(6)
    await until(lambda: len(a.seen("POST", "cards")) == 2)
    next_key = a.seen("POST", "cards")[1]["id"]
    assert next_key != key
    a.emit("card.button", id=key, button="no_reply")
    a.emit("card.button", id=next_key, button="yes_reply")
    await until(lambda: len(notices) == 2)
    assert notices == ["Call me", "Yes"]
    print("PASS Message my TV dashboard, owner, exact target, reply and stale event isolation")
    # Without a choice the card must fit the two buttons of a new Free TV.
    del data["automation"][0]["use_blueprint"]["input"]["include_call"]
    config.write_text(yaml.safe_dump(data))
    await hass.services.async_call("automation", "reload", blocking=True)
    a.flags.update(a.policy())
    await box.async_refresh()
    await press(7)
    await until(lambda: len(a.seen("POST", "cards")) == 3)
    final = a.seen("POST", "cards")[2]
    assert [b["id"] for b in final["buttons"]] == ["yes_reply", "no_reply"]
    a.emit("card.button", id=final["id"], button="call")
    a.emit("card.button", id=final["id"], button="no_reply")
    await until(lambda: len(notices) == 3)
    assert notices[-1] == "No"
    print("PASS Message my TV sends two explicit replies on new Free and ignores unoffered actions")


run(exercise)
