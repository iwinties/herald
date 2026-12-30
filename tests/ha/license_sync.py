"""Household license sync: permanent licenses beat subscriptions, and renewals reach TVs that still have Pro."""

import asyncio
import os
import sys
import time
from unittest.mock import patch

from fake_herald import make_test_pro_keypair, pair, run, sign_test_pro_token, until

CUTOFF = 1798761600  # Licenses issued before 2027 cover the phone app. LicenseToken.java has the same date.


def household(priv):
    """Signed licenses by name. "full" covers the phone app, "tv" covers the TV and Home Assistant only."""
    now = int(time.time())
    return {
        name: sign_test_pro_token(priv, name.replace(" ", "_"), **claims)
        for name, claims in {
            "full": {"iat": CUTOFF - 1},
            "full again": {"iat": CUTOFF, "companion": True},
            "tv": {"iat": CUTOFF},
            "tv again": {"iat": CUTOFF + 1},
            "monthly": {"iat": CUTOFF, "companion": True, "exp": now + 1000},
            "monthly twin": {"iat": CUTOFF + 1, "companion": True, "exp": now + 1000},
            "tv monthly": {"iat": CUTOFF, "exp": now + 1000},
            "renewed": {"iat": CUTOFF, "companion": True, "exp": now + 2000},
            "tv subscription": {"iat": CUTOFF, "exp": now + 3000},
        }.items()
    }


def rules(pro, priv, sold):
    # PureTest.licenseReplacement checks the same rows on the TV.
    for installed, offered, kept in (
        ("full", "monthly", "full"), ("full", "tv", "full"), ("full", "full again", "full again"),
        ("tv", "renewed", "tv"), ("tv", "full again", "full again"), ("tv", "tv again", "tv again"),
        ("monthly", "renewed", "renewed"), ("renewed", "monthly", "renewed"),
        ("monthly", "monthly twin", "monthly twin"), ("monthly", "monthly", "monthly"),
        ("monthly", "full", "full"), ("renewed", "tv", "tv"),
        ("tv subscription", "monthly", "monthly"), ("renewed", "tv subscription", "tv subscription"),
    ):
        current, new = (pro.verify_license_token(sold[name]) for name in (installed, offered))
        assert pro._token_should_replace(current, new) is (kept == offered), (installed, offered)
        assert pro._token_should_replace(None, new) is True, offered
    for issued, companion, covers in (
        (CUTOFF - 1, None, True), (CUTOFF - 1, False, True), (CUTOFF, None, False), (CUTOFF, False, False), (CUTOFF, True, True),
    ):
        claims = pro.verify_license_token(sign_test_pro_token(priv, iat=issued, companion=companion))
        assert claims["companion_pro"] is covers, (issued, companion)
    for wrong in ("true", 1, 0, [True]):  # The TV refuses these too.
        assert pro.verify_license_token(sign_test_pro_token(priv, companion=wrong)) is None, wrong
    print("PASS Home Assistant and the TV agree on which license replaces another")


# good-test: caught a real mistake, 2026-12-15
async def exercise(hass, a, b, root):
    from custom_components.herald import pro

    priv, public = make_test_pro_keypair()
    original, pro._PUBLIC_KEY_DER = pro._PUBLIC_KEY_DER, public
    try:
        await sync(hass, a, b, pro, priv)
    finally:
        pro._PUBLIC_KEY_DER = original


async def sync(hass, a, b, pro, priv):
    from homeassistant.core import callback

    handled = {}
    hass.bus.async_listen("herald_event", callback(lambda e: handled.update({e.data["device_id"]: e.data["seq"]})))
    sold = household(priv)
    rules(pro, priv, sold)
    names = {token: name for name, token in sold.items()}
    for tv in (a, b):
        tv.flags.update(pro=False, pro_source="free", companion_pro=False)
    boxes = [(await pair(hass, tv)).runtime_data for tv in (a, b)]

    def pushes(tv):
        return [names[body["token"]] for body in tv.seen("POST", "license")]

    def drained():
        """Home Assistant fires herald_event after it has handled a license.changed, and after any push that caused."""
        return all(
            handled.get(box.device_id, 0) >= max((e["seq"] for e in tv.events if e["type"] == "license.changed"), default=0)
            for tv, box in zip((a, b), boxes)
        )

    async def settle(expected):
        """Every TV and the household store end on one license, with nothing left to handle or send."""
        claims = pro.verify_license_token(sold[expected])
        want = (True, claims["companion_pro"], claims.get("exp"))

        def state():
            return [(names.get(tv.license_token), *map(box.data.get, ("pro", "companion_pro", "pro_expires_at")))
                    for tv, box in zip((a, b), boxes)]

        try:
            await until(lambda: drained() and state() == [(expected, *want)] * 2)
        except TimeoutError:
            raise AssertionError((expected, state(), pushes(a), pushes(b))) from None
        assert names[await pro.async_stored_token(hass)] == expected

    # A subscription bought on one TV unlocks the other, and so does each renewal while both still have Pro.
    a.install_license(sold["monthly"])
    await settle("monthly")
    a.install_license(sold["renewed"])
    await settle("renewed")
    assert pushes(a) == [] and pushes(b) == ["monthly", "renewed"], (pushes(a), pushes(b))
    print("PASS a renewed subscription reaches a TV that still has Pro")

    # An older copy on one TV never rolls the household back. That TV gets the renewal again.
    b.install_license(sold["monthly"])
    await settle("renewed")
    assert pushes(a) == [] and pushes(b) == ["monthly", "renewed", "renewed"], (pushes(a), pushes(b))
    print("PASS an older subscription doesn't replace a renewal")

    # A permanent license replaces the subscription everywhere and stays.
    b.install_license(sold["full"])
    await settle("full")
    assert pushes(a) == ["full"], pushes(a)
    for weaker in ("renewed", "tv"):
        a.install_license(sold[weaker])
        await settle("full")
    assert pushes(a) == ["full"] * 3 and len(pushes(b)) == 3, (pushes(a), pushes(b))
    assert await pro.async_save_stored_token(hass, sold["renewed"]) is False
    assert names[await pro.async_stored_token(hass)] == "full"
    print("PASS a permanent license replaces a subscription, and nothing weaker replaces it")

    # Reconnecting finds a TV that missed the change. A failed push asks for another try.
    for missed in ("monthly", "tv"):
        claims = pro.verify_license_token(sold[missed])
        a.license_token = sold[missed]
        a.flags["companion_pro"] = claims["companion_pro"]
        a.flags.pop("pro_expires_at", None)
        if "exp" in claims:
            a.flags["pro_expires_at"] = claims["exp"]
        await boxes[0].async_refresh()
        a.next["POST", "license"] = (503, {"ok": False, "error": "busy"})
        assert await pro.async_reconcile_box(hass, boxes[0]) is True, missed
        assert await pro.async_reconcile_box(hass, boxes[0]) is False, missed
        await settle("full")
    sent = len(a.seen("POST", "license"))
    assert await pro.async_reconcile_box(hass, boxes[0]) is False and len(a.seen("POST", "license")) == sent
    print("PASS reconnecting upgrades a TV that missed a license change and retries a failed push")

    # A TV before 0.9 reports neither field. It keeps its license while it has Pro.
    del a.flags["companion_pro"]
    await boxes[0].async_refresh()
    assert await pro.async_sync_license_to_all_boxes(hass, sold["full again"]) == 0
    assert await pro.async_reconcile_box(hass, boxes[0]) is False and len(a.seen("POST", "license")) == sent
    a.flags["companion_pro"] = True
    await boxes[0].async_refresh()

    # Clearing the saved license allows any license. A TV that was deactivated on purpose stays Free.
    assert await pro.async_save_stored_token(hass, None, user_cleared=True) is True
    assert await pro.async_save_stored_token(hass, sold["monthly"]) is True
    assert names[await pro.async_stored_token(hass)] == "monthly"
    await boxes[1].request("DELETE", "license")
    await until(lambda: drained() and boxes[1].data.get("pro") is False)
    assert boxes[1].data["companion_pro"] is False and "pro_expires_at" not in boxes[1].data, boxes[1].data
    sent = len(pushes(b))
    a.install_license(sold["renewed"])
    await until(lambda: drained() and hass.data["herald"].get("pro_token") == sold["renewed"])
    assert len(pushes(b)) == sent and b.flags["pro"] is False, pushes(b)
    print("PASS clearing allows any license, and a renewal doesn't reactivate a deactivated TV")

    # "Remove stored household license" sticks. A TV announcing its own license keeps it to itself.
    assert await pro.async_save_stored_token(hass, None, user_cleared=True) is True
    a.install_license(sold["full"])
    b.install_license(sold["monthly"])
    await until(lambda: drained() and boxes[1].data.get("pro") is True and a.license_token == sold["full"])
    assert await pro.async_stored_token(hass) is None
    assert await pro.async_reconcile_box(hass, boxes[0]) is False
    assert await pro.async_stored_token(hass) is None and hass.data["herald"]["pro_household_opt_out"] is True
    assert b.license_token == sold["monthly"], pushes(b)
    print("PASS a TV's license.changed never undoes removing the household license")

    # Activating in Home Assistant again: a TV that already has a better license gives it to the household.
    assert await pro.async_save_stored_token(hass, sold["monthly"]) is True
    assert await pro.async_reconcile_box(hass, boxes[0]) is False
    await settle("full")
    assert pushes(b)[-1] == "full", pushes(b)
    print("PASS a TV's better license replaces Home Assistant's saved subscription and reaches the other TVs")

    # Equal-expiry subscription upgrade adding Companion Pro pushes to paired TVs, while shorter expiries do not.
    assert await pro.async_save_stored_token(hass, None, user_cleared=True) is True
    a.install_license(sold["tv monthly"])
    b.install_license(sold["tv monthly"])
    await until(lambda: drained() and boxes[0].data.get("companion_pro") is False and boxes[1].data.get("companion_pro") is False)
    assert await pro.async_save_stored_token(hass, sold["tv monthly"]) is True
    await settle("tv monthly")
    monthly_claims = pro.verify_license_token(sold["monthly"])
    tv_monthly_claims = pro.verify_license_token(sold["tv monthly"])
    assert pro._box_needs_license(boxes[1], tv_monthly_claims) is False
    assert pro._box_needs_license(boxes[1], monthly_claims) is True
    # Shorter-expiry Companion Pro subscription must NOT replace a longer-expiry TV-only subscription.
    longer_box = type("FakeBox", (), {"data": {"pro": True, "companion_pro": False, "pro_expires_at": monthly_claims["exp"] + 2000}})()
    assert pro._box_needs_license(longer_box, monthly_claims) is False
    # Pushing equal-expiry Companion Pro upgrade from TV A upgrades TV B and settles with no repeat push.
    a.install_license(sold["monthly"])
    await settle("monthly")
    assert pushes(b)[-1] == "monthly" and boxes[1].data["companion_pro"] is True, pushes(b)
    assert pro._box_needs_license(boxes[1], monthly_claims) is False
    # Restore both TVs to permanent "full" before legacy pre-0.9 tests below.
    a.install_license(sold["full"])
    await settle("full")
    print("PASS equal-expiry Companion Pro subscription upgrade pushes to paired TVs and rejects shorter expiries")

    # A TV before 0.9 has no expiry or Companion Pro in its status. Home Assistant asks GET /v1/license.
    a.flags.pop("companion_pro", None)
    a.flags.pop("pro_expires_at", None)
    a.license_token = sold["monthly"]
    await boxes[0].async_refresh()
    assert "companion_pro" not in boxes[0].data and "pro_expires_at" not in boxes[0].data, boxes[0].data
    assert await pro.async_save_stored_token(hass, None, user_cleared=True) is True
    assert await pro.async_save_stored_token(hass, sold["renewed"]) is True
    asked = len(a.seen("GET", "license"))
    assert await pro.async_reconcile_box(hass, boxes[0]) is False
    assert len(a.seen("GET", "license")) > asked
    assert a.license_token == sold["renewed"], pushes(a)
    await until(drained)
    a.license_token = sold["monthly"]
    await boxes[0].async_refresh()
    assert await pro.async_sync_license_to_all_boxes(hass, sold["renewed"]) == 1 and a.license_token == sold["renewed"]
    await until(drained)
    # A permanent license on such a TV is never replaced, not even by one with Companion Pro.
    assert await pro.async_save_stored_token(hass, sold["full"]) is True
    a.license_token = sold["tv"]
    await boxes[0].async_refresh()
    sent = len(pushes(a))
    assert await pro.async_reconcile_box(hass, boxes[0]) is False
    assert await pro.async_sync_license_to_all_boxes(hass, sold["full"]) == 0
    assert len(pushes(a)) == sent and a.license_token == sold["tv"], pushes(a)
    assert names[await pro.async_stored_token(hass)] == "full"
    # When the older TV can't answer, nothing is sent.
    a.license_token = sold["monthly"]
    await boxes[0].async_refresh()
    a.next["GET", "license"] = (503, {"ok": False, "error": "busy"})
    assert await pro.async_sync_license_to_all_boxes(hass, sold["renewed"]) == 0
    assert a.license_token == sold["monthly"]
    print("PASS a TV before 0.9 gets renewals for an expiring license and keeps a permanent one")
    await residuals(hass, a, b, boxes, pro, sold, names, pushes, drained)


async def residuals(hass, a, b, boxes, pro, sold, names, pushes, drained):
    """The RC2 review cases: each failed before the fix it names."""
    await until(drained)
    manager = hass.config_entries.options

    async def enter(key):
        """Configure → Herald Pro on the first TV's entry, as a user would enter a key."""
        menu = await manager.async_init(boxes[0].entry.entry_id)
        page = await manager.async_configure(menu["flow_id"], {"next_step_id": "pro"})
        done = await manager.async_configure(page["flow_id"], {"license_key": key})
        assert done["type"] == "create_entry", done

    def stale_free():
        """The first TV's cached status still says Free, as before an update that hasn't arrived."""
        boxes[0].data = {**boxes[0].data, "pro": False, "pro_source": "free"}

    # P0: a TV before 0.9 takes any license it is offered. Its cached status can say Free while it has a permanent
    # license, so reconnecting, household sync and the options form all ask it first and never send a subscription.
    assert "companion_pro" not in a.flags
    a.license_token = sold["tv"]
    a.flags.update(pro=True, pro_source="license")
    await boxes[0].async_refresh()
    assert "companion_pro" not in boxes[0].data and boxes[0].data["pro"] is True, boxes[0].data
    assert await pro.async_save_stored_token(hass, None, user_cleared=True) is True
    assert await pro.async_save_stored_token(hass, sold["monthly"]) is True
    sent, asked = len(pushes(a)), len(a.seen("GET", "license"))
    stale_free()
    assert await pro.async_reconcile_box(hass, boxes[0]) is False
    stale_free()
    assert await pro.async_sync_license_to_all_boxes(hass, sold["monthly"]) == 0
    stale_free()
    await enter(sold["renewed"])
    assert names[await pro.async_stored_token(hass)] == "renewed"
    assert len(pushes(a)) == sent and a.license_token == sold["tv"], pushes(a)
    assert len(a.seen("GET", "license")) >= asked + 3, "each path asks the TV first"
    # A TV before 0.9 that can't answer gets nothing, and reconnecting tries again later.
    stale_free()
    a.next["GET", "license"] = (503, {"ok": False, "error": "busy"})
    assert await pro.async_reconcile_box(hass, boxes[0]) is True
    assert len(pushes(a)) == sent and a.license_token == sold["tv"], pushes(a)
    # One that really is Free still gets the household license.
    a.license_token = None
    a.flags.update(pro=False, pro_source="free")
    stale_free()  # Now true. A refresh would start its own reconcile for the change.
    assert await pro.async_reconcile_box(hass, boxes[0]) is False
    assert pushes(a)[sent:] == ["renewed"] and a.license_token == sold["renewed"], pushes(a)
    await until(drained)
    print("PASS a TV before 0.9 that looks Free is asked first, so its permanent license is never replaced")

    # P0: entering a winning or equal key never reaches a TV deactivated on purpose and keeps every opt-out.
    await boxes[1].request("DELETE", "license")
    await until(lambda: drained() and boxes[1].data.get("pro") is False)
    await pro.async_set_device_opt_out(hass, "tv-that-said-no", True)
    opted = set(hass.data["herald"]["pro_opted_out"])
    assert {boxes[1].device_id, "tv-that-said-no"} <= opted, opted
    sent_b = len(pushes(b))
    for key in ("full", "full"):  # A permanent key wins over the renewal, then the same key is entered again.
        await enter(sold[key])
        await until(drained)
        assert names[await pro.async_stored_token(hass)] == "full"
        assert len(pushes(b)) == sent_b and b.license_token is None and b.flags["pro"] is False, pushes(b)
        assert set(hass.data["herald"]["pro_opted_out"]) == opted
    assert await pro.async_reconcile_box(hass, boxes[1]) is False
    assert await pro.async_sync_license_to_all_boxes(hass, sold["full"]) == 0
    assert len(pushes(b)) == sent_b and b.license_token is None, pushes(b)
    # Activating on that TV is what ends its opt-out.
    b.install_license(sold["full"])
    await until(lambda: drained() and boxes[1].device_id not in hass.data["herald"]["pro_opted_out"])
    await pro.async_set_device_opt_out(hass, "tv-that-said-no", False)
    print("PASS a winning or equal key keeps TVs deactivated on purpose Free and keeps their opt-outs")

    # P1: a TV before 0.9 reports issued_at, not companion. Its license from 2027 on can still be signed with
    # Companion Pro, so its token decides, and the household gets it when Home Assistant has the TV-only one.
    assert await pro.async_save_stored_token(hass, None, user_cleared=True) is True
    assert await pro.async_save_stored_token(hass, sold["tv"]) is True
    a.license_token = sold["full again"]
    a.flags.update(pro=True, pro_source="license")
    await boxes[0].async_refresh()
    b.install_license(sold["tv"])
    await until(lambda: drained() and boxes[1].data.get("companion_pro") is False)
    assert a.license_token == sold["full again"] and names[await pro.async_stored_token(hass)] == "tv"
    exports = len(a.seen("GET", "license/export"))
    assert await pro.async_reconcile_box(hass, boxes[0]) is False
    assert len(a.seen("GET", "license/export")) == exports + 1
    assert names[await pro.async_stored_token(hass)] == "full again"
    await until(lambda: drained() and b.license_token == sold["full again"])
    assert a.license_token == sold["full again"] and boxes[1].data["companion_pro"] is True, pushes(b)
    # A TV-only token from 2027 on gives nothing, and nothing changes.
    assert await pro.async_save_stored_token(hass, None, user_cleared=True) is True
    assert await pro.async_save_stored_token(hass, sold["tv"]) is True
    a.license_token = sold["tv again"]
    sent = len(pushes(a))
    assert await pro.async_reconcile_box(hass, boxes[0]) is False
    assert names[await pro.async_stored_token(hass)] == "tv" and len(pushes(a)) == sent
    print("PASS a Companion Pro claim on a 2027 license is read from the token of a TV before 0.9")

    # P1: "Remove stored household license" while a TV's export is in flight. Nothing is saved, and no other TV
    # gets a license: first from reconnecting, then from the TV's license.changed.
    await until(drained)
    await boxes[1].request("DELETE", "license")
    await until(lambda: drained() and boxes[1].data.get("pro") is False)
    assert await pro.async_save_stored_token(hass, None, user_cleared=True) is True  # This also clears opt-outs.
    assert await pro.async_save_stored_token(hass, sold["tv"]) is True
    a.license_token = sold["full again"]
    sent_b = len(pushes(b))
    a.delays["GET", "license/export"] = 0.5
    try:
        exports = len(a.seen("GET", "license/export"))
        task = hass.async_create_task(pro.async_reconcile_box(hass, boxes[0]))
        await until(lambda: len(a.seen("GET", "license/export")) > exports)
        assert await pro.async_save_stored_token(hass, None, user_cleared=True) is True
        assert await task is False
        assert await pro.async_stored_token(hass) is None and hass.data["herald"]["pro_household_opt_out"] is True
        assert len(pushes(b)) == sent_b and b.license_token is None, pushes(b)

        assert await pro.async_save_stored_token(hass, sold["tv"]) is True
        exports = len(a.seen("GET", "license/export"))
        a.install_license(sold["full again"])
        await until(lambda: len(a.seen("GET", "license/export")) > exports)
        assert await pro.async_save_stored_token(hass, None, user_cleared=True) is True
        await until(drained)
        assert await pro.async_stored_token(hass) is None and hass.data["herald"]["pro_household_opt_out"] is True
        assert len(pushes(b)) == sent_b and b.license_token is None, pushes(b)
    finally:
        a.delays.pop(("GET", "license/export"), None)
    print("PASS removing the household license during a TV's export stops that export from reaching other TVs")

    # P1: "Remove stored household license" after source export while a legacy destination TV's GET /v1/license
    # is still in flight stops the push in both reconnect and license.changed fan-out.
    await until(drained)
    a.license_token = None
    a.flags.update(pro=False, pro_source="free")
    await boxes[0].async_refresh()
    assert boxes[0].data.get("pro") is False and "companion_pro" not in boxes[0].data
    a.delays["GET", "license"] = 0.4
    try:
        # Case 1: reconnect on source TV b exports a license into an empty store, then destination a's
        # GET /v1/license waits while household removal runs.
        hass.data["herald"]["pro_household_opt_out"] = False
        b.license_token = sold["full again"]
        b.flags.update(pro=True, pro_source="license", companion_pro=True)
        await boxes[1].async_refresh()
        sent_a = len(pushes(a))
        gets_a = len(a.seen("GET", "license"))
        task = hass.async_create_task(pro.async_reconcile_box(hass, boxes[1]))
        await until(lambda: len(a.seen("GET", "license")) > gets_a)
        assert await pro.async_save_stored_token(hass, None, user_cleared=True) is True
        assert await task is False
        assert await pro.async_stored_token(hass) is None and hass.data["herald"]["pro_household_opt_out"] is True
        assert len(pushes(a)) == sent_a and a.license_token is None, pushes(a)

        # Case 2: license.changed on source TV b exports a license into an empty store, then destination a's
        # GET /v1/license waits while household removal runs.
        hass.data["herald"]["pro_household_opt_out"] = False
        gets_a = len(a.seen("GET", "license"))
        b.install_license(sold["full again"])
        await until(lambda: len(a.seen("GET", "license")) > gets_a)
        assert await pro.async_save_stored_token(hass, None, user_cleared=True) is True
        await until(drained)
        assert await pro.async_stored_token(hass) is None and hass.data["herald"]["pro_household_opt_out"] is True
        assert len(pushes(a)) == sent_a and a.license_token is None, pushes(a)
    finally:
        a.delays.pop(("GET", "license"), None)
    print("PASS removing the household license during a destination TV's license check stops the push")


async def deactivated_while_asked(hass, a, b, root):
    """A TV before 0.9 is asked for its license first. If it is deactivated or replaced meanwhile, it gets none."""
    from custom_components.herald import pro

    priv, public = make_test_pro_keypair()
    token = household(priv)["monthly"]
    boxes, manager = hass.data["herald"]["boxes"], hass.config_entries.options
    box = next(box for box in boxes.values() if box.entry.data["port"] == a.port)

    async def deactivated():
        await pro.async_on_license_changed(hass, box, {"pro": False, "source": "free", "deactivated": True})

    async def opted_out():
        await pro.async_set_device_opt_out(hass, box.device_id, True)

    async def flagged():
        box.data = {**box.data, "pro_deactivated": True}

    async def removed():
        del boxes[box.device_id]

    async def nothing():
        pass

    original, pro._PUBLIC_KEY_DER = pro._PUBLIC_KEY_DER, public
    try:
        for meanwhile in (deactivated, opted_out, flagged, removed, nothing):
            await pro.async_save_stored_token(hass, None, user_cleared=True)  # This also clears opt-outs.
            a.license_token = None
            a.flags.update(pro=False, pro_source="free")
            for field in ("companion_pro", "pro_expires_at"):
                a.flags.pop(field, None)
            await box.async_refresh()
            await hass.async_block_till_done()
            box.data = {**box.data, "pro_deactivated": False}
            assert box.data["pro"] is False and "companion_pro" not in box.data
            menu = await manager.async_init(box.entry.entry_id)
            form = await manager.async_configure(menu["flow_id"], {"next_step_id": "pro"})
            real, asked, answer = box.request, asyncio.Event(), asyncio.Event()

            async def request(method, path, *args, **kwargs):
                reply = await real(method, path, *args, **kwargs)
                if (method, path) == ("GET", "license"):
                    asked.set()
                    await answer.wait()
                return reply

            sent = len(a.seen("POST", "license"))
            with patch.object(box, "request", request):
                task = hass.async_create_task(manager.async_configure(form["flow_id"], {"license_key": token}))
                await until(asked.is_set)
                await meanwhile()
                answer.set()
                res = await task
            boxes[box.device_id] = box
            assert res["type"] == "create_entry", res
            assert len(a.seen("POST", "license")) - sent == (meanwhile is nothing), meanwhile.__name__
        print("PASS a TV that is deactivated or replaced while it is asked for its license gets none")
    finally:
        pro._PUBLIC_KEY_DER = original


async def main(hass, a, b, root):
    await exercise(hass, a, b, root)
    await deactivated_while_asked(hass, a, b, root)


if __name__ == "__main__":
    run(main)
    sys.stdout.flush()
    sys.stderr.flush()
    # CPython 3.14 segfaults in GC at interpreter shutdown after the HA fixtures stop.
    os._exit(0)
