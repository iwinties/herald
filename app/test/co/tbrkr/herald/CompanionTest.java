package co.tbrkr.herald;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static co.tbrkr.herald.Json.fields;
import static co.tbrkr.herald.PureTest.*;

/** Real HTTP router, credential store, card state machine and admission queue. */
final class CompanionTest {
    private static final String ROOT = "/v1/companion";
    private static final String CARDS = ROOT + "/cards", CAMERA = ROOT + "/cameras/", SAY = ROOT + "/announce";
    private final Fake f = new Fake();

    static void run() throws IOException {
        new CompanionTest().pairing();
        new CompanionTest().messages();
        new CompanionTest().permissions();
        new CompanionTest().replyLimits();
        File dir = new File(System.getProperty("herald.fixtures", "tests/fixtures"));
        Map<String,Object> contract = Json.parse(java.nio.file.Files.readString(new File(dir, "phone_paid_r1.json").toPath()));
        for (Object value : (List<?>)contract.get("recipient_states")) {
            Map<?,?> state = (Map<?,?>)value;
            if (state.containsKey("baseline")) new CompanionTest().phoneContract(state, contract);
        }
        phoneControlsContract(dir);
        new CompanionTest().cameras();
        new CompanionTest().announcements();
        new CompanionTest().announceOptions();
        new CompanionTest().announceViewingPolicy();
        new CompanionTest().managerDevices();
        new CompanionTest().studio();
        new CompanionTest().studioAdmission();
        new CompanionTest().categoriesAndManager();
        new CompanionTest().photos();
        new CompanionTest().photoExpand();
        new CompanionTest().photoIsolation();
        new CompanionTest().photoLifetime();
        new CompanionTest().pairingUri();
        new CompanionTest().managerSettings();
        new CompanionTest().managerSettingsLimits();
        new CompanionTest().managerCategoriesAndLooks();
        new CompanionTest().managerCameras();
        new CompanionTest().lookCodes();
        new CompanionTest().lookGalleryFailures();
        new CompanionTest().companionPro();
    }

    private Reply call(String token, String method, String path, Object... data) throws IOException {
        return f.request(method, path, token == null ? "" : bearer(token),
                data.length == 0 ? "" : Json.stringify(fields(data)));
    }

    private String pair(String role) throws IOException {
        String name = "Herald phone";
        Map<String,Object> start = ok(call(null,"POST","/v1/pair/start","client",name,"role",role));
        check(!start.containsKey("code") && !start.containsKey("token"), "code only on TV");
        eq(role,f.shownRole.key,"visible permission");
        if (role.equals("household")) {
            check(f.shownRole.label.startsWith("Household") && f.shownRole.label.contains("cameras")
                    && f.shownRole.label.contains("Look review"), "household actions visible before pairing");
        } else if (role.equals("manager")) {
            check(f.shownRole.label.startsWith("Manager") && f.shownRole.label.contains("Full TV settings"),
                    "manager full access visible before pairing");
        } else {
            check(f.shownRole.label.startsWith("Sender") && !f.shownRole.label.contains("cameras"),
                    "sender role matches the phone");
        }
        Map<String,Object> reply = ok(call(null,"POST","/v1/pair/finish",
                "client",name,"role",role,"code",f.displayed));
        eq(role,reply.get("role"),"finish bound role");
        eq("device",reply.get("id"),"finish bound TV");
        return (String)reply.get("token");
    }

    private void pairing() throws IOException {
        eq(true,ok(call(null,"GET","/v1/info")).get("companion_v1"),"phone support advertised");
        String admin = f.issue("Home Assistant");
        eq(Auth.Role.ADMIN,f.shownRole,"traditional clients visibly have full access");
        for (Object bad : new Object[]{null,"","admin","Sender",false,5})
            error(call(null,"POST","/v1/pair/start","client","P","role",bad),400,"bad role");
        ok(call(null,"POST","/v1/pair/start","client","P","role","sender"));
        String code = f.displayed;
        error(f.finish("P",code),403,"wrong code");
        error(call(null,"POST","/v1/pair/finish","client","P","role","household","code",code),403,"wrong code");
        error(call(null,"POST","/v1/pair/finish","client","Q","role","sender","code",code),403,"wrong code");
        String sender = (String)ok(call(null,"POST","/v1/pair/finish",
                "client","P","role","sender","code",code)).get("token");
        String house = pair("household");
        Map<String,Object> saved = Json.parse(f.saved);
        eq(1,((List<?>)saved.get("clients")).size(),"downgrade sees admin only");
        eq(2,((List<?>)saved.get("companions")).size(),"separate phone hashes");
        check(!f.saved.contains(sender) && !f.saved.contains(house),"no raw tokens");
        String valid = f.saved;
        for (Object broken : List.of("unknown", List.of(fields("role","admin")), List.of(fields("role","household")))) {
            saved.put("companions",broken);
            f.saved = Json.stringify(saved);
            f.restart();
            eq(401,call(sender,"GET",ROOT).code,"corrupted phone roles fail closed");
            ok(call(admin,"GET","/v1/settings"));
        }
        f.saved = valid;
        f.restart();
        eq("sender",ok(call(sender,"GET",ROOT)).get("role"),"persisted sender");
        eq("household",ok(call(house,"GET",ROOT)).get("role"),"persisted household");
        ok(call(admin,"GET","/v1/settings"));
        eq(401,call(null,"GET",ROOT).code,"no anonymous access");
        for (String token : List.of(house,sender)) {
            for (String path : List.of("clients","clients/self","tv/artwork","settings","status","events?since=0",
                    "cards","clips/foo","images/foo","companionish","tv/apps","unknown"))
                error(call(token,"GET","/v1/"+path),403,"access denied");
            for (String path : List.of("cards","announce","chips","tv/launch","buttons/reply","pair/finish/"))
                error(call(token,"POST","/v1/"+path,"id","abc"),403,"access denied");
            error(call(token,"PUT","/v1/settings","name","Changed"),403,"access denied");
            eq(400,call(token,"GET",ROOT+"?name=abc").code,"no alternate query names");
        }
        ok(call(sender,"DELETE","/v1/clients/self"));
        f.restart();
        eq(401,call(sender,"GET",ROOT).code,"revocation durable");
        ok(call(house,"GET",ROOT));
        for (int i=0; i<14; i++) pair("sender");
        eq(409,f.start("one too many").code,"one common client limit");
        pass("companion pairing binds role and name, separates legacy credentials, denies all other routes");
    }

    private void messages() throws IOException {
        String a = pair("sender"), b = pair("household");
        Map<String,Object> choice = fields("id","yes","label","On my way");
        String path = CARDS + "/dinner";
        eq("dinner",ok(call(a,"POST",CARDS,"id","dinner","message","Ready","duration",20,
                "buttons",List.of(choice))).get("id"),"opaque card id");
        eq(false,ok(call(a,"GET",path)).get("shown"),"admission is not display");
        f.attach();
        eq(true,ok(call(a,"GET",path)).get("shown"),"attached phone card");
        CardSpec card = f.cards.focusOwner();
        check(card != null && card.phoneReply && !card.id.equals("dinner"),"local reply focus");
        eq(404,call(b,"GET",path).code,"no cross-client status");
        eq(false,ok(call(b,"DELETE",path)).get("found"),"no cross-client delete");
        String admin = f.issue("Existing hub");
        eq(404,call(admin,"GET","/v1/cards/"+card.id).code,"active phone card is private");
        long cursor = f.events.latest();
        f.cards.press(card,0);
        Map<String,Object> receipt = ok(call(a,"GET",path));
        eq("ended",receipt.get("state"),"terminal status");
        eq("button",receipt.get("reason"),"terminal reason");
        eq("yes",receipt.get("button"),"private choice");
        eq(true,receipt.get("shown"),"preserve display evidence through answer");
        eq(404,call(admin,"GET","/v1/cards/"+card.id).code,"no hub lookup of a phone reply");
        check(!Json.stringify(f.since(cursor)).contains("card.button"),"no phone button automation");
        ok(call(b,"POST",CARDS,"id","dinner","title","Other"));
        ok(call(b,"POST",CARDS,"id","dinner","title","Update"));
        eq(true,ok(call(b,"DELETE",path)).get("found"),"sender clears own update");
        eq("yes",ok(call(a,"GET",path)).get("button"),"same id independent on another phone");
        for (Object[] invalid : new Object[][] {
                {"id","a","message"," "}, {"id","a","title","x".repeat(81)},
                {"id","a","title","test","look","not-a-look"}, {"id","a","message","🌞".repeat(251)},
                {"id","a","message","test","duration",2}, {"id","a","message","test","duration",120.1},
                {"id","a","message","test","duration","20"}, {"id","a","message","test","duration",3.5},
                {"id","a","title","test","buttons",List.of(choice,choice)},
                {"id","a","title","test","buttons",List.of(fields("id","yes","label","Yes","action","dismiss"))},
                {"id","a","title","test","buttons",List.of(fields("id","yes","label","x".repeat(25)))},
                {"id","a","title","test","buttons",List.of()}, {"id","../../etc","title","test"},
                {"id","a","title","test","buttons",List.of(choice,choice,choice,choice,choice)},
                {"id","a","title","test","video",fields("url","rtsp://nvr.invalid/room")},
                {"id","a","title","test","web","https://example.org"}, {"id","a","title","test","style",fields()},
                {"id","a","title","test","category","critical"}, {"id","a","title","test","phoneReply",false}})
            eq(400,call(a,"POST",CARDS,invalid).code,"reject "+invalid[2]);
        pass("companion reply privacy, same-key isolation, updates, clear and closed field validation");
    }

    private void permissions() throws IOException {
        Entitlements free = Entitlements.memory(false);
        f.settings.setEntitlements(free);
        f.api = new Api(f,f.auth,f.events,f.settings,(r,p) -> {},"device","Fixture","0.9",
                f.cards,f.chips,f.images,f.requestIds,free);
        String sender = pair("sender");
        Map<String,Object> meta = ok(call(sender,"GET",ROOT));
        eq(false,meta.get("pro"),"read actual TV entitlement");
        List<?> looks = (List<?>)meta.get("looks");
        check(!looks.isEmpty(),"free Looks offered");
        for (Object value : looks) {
            Map<?,?> row = (Map<?,?>)value;
            eq(2,row.size(),"no appearance data or artwork");
            check(!Entitlements.isProBuiltinLook((String)row.get("id")),"no paid preset advertised");
        }
        eq(402,call(sender,"POST",CARDS,"id","pro","title","Movie","look","aurora-glass").code,
                "TV protects paid Looks without a phone license check");
        ok(call(sender,"POST",CARDS,"id","free","title","Movie","buttons",List.of(
                fields("id","a","label","A"),fields("id","b","label","B"),
                fields("id","c","label","C"),fields("id","d","label","D"))));
        pass("companion advertises available presets and the TV enforces premium appearance");
    }

    private void phoneContract(Map<?,?> state, Map<String,Object> contract) throws IOException {
        FreePolicy policy = "existing".equals(state.get("baseline")) ? FreePolicy.EXISTING : FreePolicy.CURRENT;
        Entitlements access = Entitlements.memory(Boolean.TRUE.equals(state.get("pro")), policy);
        f.settings.setEntitlements(access);
        f.api = new Api(f,f.auth,f.events,f.settings,(r,p) -> {},"device","Fixture","0.10.3",
                f.cards,f.chips,f.images,f.requestIds,access);
        String sender = pair("sender"), other = pair("household");
        int max = ((Number)state.get("limit")).intValue();
        for (String phone : List.of(sender, other)) {
            Map<String,Object> report = ok(call(phone,"GET",ROOT));
            eq(max, ((Number)report.get("reply_limit")).intValue(), "shared phone fixture");
            check(!report.containsKey("allowances_v1"), "no management limits");
        }
        for (Object item : (List<?>)contract.get("requests")) {
            Map<?,?> row = (Map<?,?>)item;
            eq(((Number)row.get("limit" + max)).intValue(),
                    f.request("POST",CARDS,bearer(sender),Json.stringify(row.get("body"))).code,
                    "reply admission " + state.get("id"));
        }
        f.attach();
        f.cards.press(f.cards.focusOwner(), 1);
        Map<String,Object> answer = ok(call(sender,"GET",CARDS + "/dinner"));
        eq("b", answer.get("button"), "refused update retained sender and choices");
        eq(404, call(other,"GET",CARDS + "/dinner").code, "current reply stays private");
        pass("shared Companion contract " + state.get("id"));
    }

    private void replyLimits() throws IOException {
        Entitlements access = Entitlements.memory(false, FreePolicy.CURRENT);
        f.settings.setEntitlements(access);
        f.api = new Api(f,f.auth,f.events,f.settings,(r,p) -> {},"device","Fixture","0.10.3",
                f.cards,f.chips,f.images,f.requestIds,access);
        String sender = pair("sender");
        Map<String,Object> data = ok(call(sender,"GET",ROOT));
        eq(2,((Number)data.get("reply_limit")).intValue(),"two replies on new Free");
        check(!data.containsKey("allowances_v1"),"no access to other limits");
        Map<?,?> four = (Map<?,?>)((List<?>)paidFixtures().get("scenarios")).get(0);
        Map<String,Object> msg = CardSpec.object(four.get("body"),"card");
        List<?> choices = (List<?>)msg.get("buttons");
        ok(call(sender,"POST",CARDS,"id","visit","message","Dinner?","buttons",choices.subList(0,2)));
        eq(402,f.request("POST",CARDS,bearer(sender),Json.stringify(msg)).code,"reject without replacing");
        ok(call(sender,"GET",CARDS+"/visit"));
        access.setPlayPro(true);
        eq(4,((Number)ok(call(sender,"GET",ROOT)).get("reply_limit")).intValue(),"Pro phone maximum");
        ok(f.request("POST",CARDS,bearer(sender),Json.stringify(msg)));
        pass("phone reply admission follows the receiver, current results survive refused updates");
    }

    private void cameras() throws IOException {
        String owner = f.issue("Admin"), sender = pair("sender"), house = pair("household");
        String url = "rtsp://nvr.invalid:8554/private-source";
        for (String t : List.of(sender,house)) {
            eq(403,call(t,"PUT",CAMERA+"porch","name","Porch","url",url).code,"cannot write camera");
            eq(403,call(t,"DELETE",CAMERA+"porch").code,"cannot delete camera");
        }
        for (Object[] invalid : new Object[][] {{"name","Porch","url","file:///etc/hosts"},
                {"name","Porch","url",url,"snapshot","https://example.org"},
                {"name","Porch","mjpeg",url},{"name","Porch","whep","javascript:alert(1)"},
                {"name",url,"url",url},{"name","Porch","url","https://nvr.invalid:70000/"},
                {"name","Porch","url",url,"headers",fields()}})
            eq(400,call(owner,"PUT",CAMERA+"invalid",invalid).code,"strict camera");
        ok(call(owner,"PUT",CAMERA+"porch","name","Porch","url",url));
        eq(List.of(),ok(call(sender,"GET",ROOT)).get("cameras"),"no names for sender");
        eq(List.of(fields("id","porch","name","Porch")),ok(call(house,"GET",ROOT)).get("cameras"),"name only");
        check(!call(owner,"GET","/v1/settings").body.contains("private-source"),"no source in settings export");
        eq(403,call(sender,"POST",CARDS,"id","test","camera","porch").code,"sender cannot view");
        eq(404,call(house,"POST",CARDS,"id","test","camera","unknown").code,"unknown camera");
        eq(400,call(house,"POST",CARDS,"id","test","camera","porch","buttons",List.of()).code,"camera buttons fixed");
        Map<String,Object> shown = ok(call(house,"POST",CARDS,"id","test","camera","porch"));
        check(!Json.stringify(shown).contains("private-source"),"no source in phone response");
        CardSpec card = f.cards.showing().get(0).spec;
        eq("Porch",card.title,"owner camera name");
        eq(url,card.video.get("url"),"only TV resolves profile");
        eq(true,card.video.get("muted"),"camera muted");
        ok(call(owner,"DELETE",CAMERA+"porch"));
        eq(404,call(house,"POST",CARDS,"id","test","camera","porch").code,"removed camera no longer available");
        String[] storage = {null};
        CameraProfiles profiles = new CameraProfiles(null, v -> storage[0] = v);
        for (int i=0; i<16; i++) profiles.put("cam"+i,fields("name","Example","url",url));
        profiles.put("cam0",fields("name","New","mjpeg","http://nvr.invalid/images"));
        failure(() -> profiles.put("next",fields("name","Extra","url",url)),409,"too many cameras");
        eq("New",new CameraProfiles(storage[0],v -> {}).get("cam0").name,"camera updates persist");
        eq(0,new CameraProfiles("{bad",v -> {}).summaries().size(),"unreadable store is closed");
        pass("companion camera profiles, owner changes, bounded storage and opaque household picker");
    }

    private static Map<String,Object> look(String name, String color) {
        return fields("v",1,"kind","look","name",name,"style",fields("background",color));
    }

    private static void blocked(Runnable action, int status) {
        try { action.run(); }
        catch (Api.Failure denied) {
            eq(status,denied.status,"unavailable approval");
            return;
        }
        throw new AssertionError("unexpected Look approval");
    }

    private void studio() throws IOException {
        String path = ROOT + "/looks";
        String sender = pair("sender"), house = pair("household"), other = pair("household");
        String admin = f.issue("script");
        Map<String,Object> design = look("Dusk","#445566");
        eq(false,ok(call(sender,"GET",ROOT)).get("studio_v1"),"sender cannot offer Looks");
        eq(true,ok(call(house,"GET",ROOT)).get("studio_v1"),"Household supports Studio");
        for (String token : List.of(sender,admin))
            eq(403,f.settingsRequest("POST",path,token,design).code,"only Household can submit");
        eq(405,call(house,"GET",path).code,"no phone review");
        eq(405,call(house,"PUT",path).code,"no phone approval");
        eq(400,call(house,"POST",path,"v",1,"kind","look","name","Look","style",fields("opacity",95),
                "save",true).code,"no write flag");
        for (Map<String,Object> invalid : List.of(fields(),look(" Dusk","#112233"),look("Bad\nName","#112233"),
                look("Dusk","not-a-color"), fields("v",1,"kind","controls","name","Test","style",fields("opacity",95)),
                fields("v",2,"kind","look","name","Test","style",fields("opacity",95)),
                fields("v",1,"kind","look","name","Test","style",fields("icon","image:personal")),
                fields("v",1,"kind","look","name","Test","style",fields("duration",5)),
                fields("v",1,"kind","look","name","Test","style",fields("sound","chime")),
                fields("v",1,"kind","look","name","Test","style",fields())))
            eq(400,f.settingsRequest("POST",path,house,invalid).code,"closed Look validation");
        eq(413,f.request("POST",path,bearer(house)," ".repeat(24577)).code,"size bound");
        f.settings.setEntitlements(Entitlements.memory(false));
        String before = f.settingsJson;
        PhoneLooks queue = f.api.phoneLooks;
        Map<String,Object> info = ok(f.settingsRequest("POST",path,house,design));
        eq("review",info.get("state"),"submission is not a save");
        eq(120.0,info.get("expires_in"),"two minutes to review");
        eq("free",info.get("access"),"free candidate");
        eq(false,info.get("replaces"),"first time");
        eq(409,f.settingsRequest("POST",path,other,design).code,"another phone cannot displace");
        PhoneLooks.Review first = queue.review(queue.current());
        check(java.util.Objects.equals(before,f.settingsJson) && f.cards.showing().isEmpty(),"no automatic writes or cards");
        eq("requires_pro",ok(call(house,"POST",path,"v",1,"kind","look","name","Aurora",
                "style",fields("layout","edge_glow"))).get("access"),"paid design preview");
        blocked(() -> queue.approve(first),409);
        PhoneLooks.Review paid = queue.review(queue.current());
        eq(PhoneLooks.Rule.PAID_STYLE,paid.rule,"style priced by receiver");
        blocked(() -> queue.approve(paid),409);
        queue.discard(first.offer);
        check(queue.current() == paid.offer,"stale discard is harmless");
        queue.discard(paid.offer);
        check(queue.current() == null && java.util.Objects.equals(before,f.settingsJson),"discard is free");
        ok(f.settingsRequest("POST",path,other,design));
        PhoneLooks.Review revoked = queue.review(queue.current());
        ok(call(other,"DELETE","/v1/clients/self"));
        blocked(() -> queue.approve(revoked),409);
        check(queue.current() == null,"revocation invalidates review");
        ok(f.settingsRequest("POST",path,house,design));
        PhoneLooks.Review accepted = queue.review(queue.current());
        queue.approve(accepted);
        blocked(() -> queue.approve(accepted),409);
        check(f.settings.hasLook(accepted.offer.look.id),"remote saved Look");
        check(f.settingsJson.contains("_phone_import") && !f.settings.document().containsKey("_phone_import"),
                "receipt stays out of the public document");
        eq(400,call(admin,"PUT","/v1/settings","_phone_import",fields()).code,"restore cannot reset allowance");
        ok(call(house,"POST",CARDS,"id","dusk","message","Hello","look",accepted.offer.look.id));
        f.restart();
        f.settings.setEntitlements(Entitlements.memory(false));
        Map<String,Object> again = ok(f.settingsRequest("POST",path,house,design));
        eq(true,again.get("replaces"),"same name keeps the TV-owned key");
        eq("adjust",again.get("access"),"adjustment survives restart");
        eq("requires_pro",ok(f.settingsRequest("POST",path,house,look("Dawn","#abcdef"))).get("access"),"one free save");
        pass("companion Studio: closed transfer, remote approval, private receipt, revocation and restart");
    }

    private void studioAdmission() throws IOException {
        Auth.Client client = f.auth.authorize("Bearer " + pair("household"));
        boolean[] failed = { true };
        Settings settings = new Settings("Fixture", null, json -> {
            if (failed[0]) throw new Api.Failure(500, "write failed");
            f.settingsJson = json;
        }, f.events);
        settings.setEntitlements(Entitlements.memory(false));
        long[] elapsed = {0}, epoch = {f.now};
        PhoneLooks queue = new PhoneLooks(f.auth,settings,() -> elapsed[0],() -> epoch[0]);
        Map<String,Object> first = look("Dusk","#ABCDEF"), second = look("Morning","#113344");
        queue.submit(client,first);
        PhoneLooks.Review shown = queue.review(queue.current());
        elapsed[0] = PhoneLooks.REVIEW_MS;
        blocked(() -> queue.approve(shown),409);
        eq("free",queue.submit(client,first).get("access"),"timeout uses no import");
        PhoneLooks.Review retry = queue.review(queue.current());
        blocked(() -> queue.approve(retry),500);
        check(!settings.hasLook(retry.offer.look.id),"failed write leaves no Look");
        eq(PhoneLooks.Rule.FREE,queue.review(queue.current()).rule,"failed write uses no import");
        failed[0] = false;
        queue.approve(retry);
        eq("adjust",queue.submit(client,look("Dusk","#FABCDE")).get("access"),"adjust same name");
        epoch[0] += PhoneLooks.ADJUST_MS - 1;
        queue.approve(queue.review(queue.current()));
        eq("#FABCDE",settings.look(retry.offer.look.id).style.get("background"),"adjusted style");
        queue.submit(client,first);
        PhoneLooks.Review last = queue.review(queue.current());
        epoch[0]++;
        blocked(() -> queue.approve(last),409);
        eq(PhoneLooks.Rule.SPENT,queue.review(queue.current()).rule,"fixed 24h boundary");
        epoch[0] = f.now - 1;
        eq(PhoneLooks.Rule.SPENT,queue.review(queue.current()).rule,"clock rollback");
        settings.setEntitlements(Entitlements.memory(true));
        eq("pro",queue.submit(client,second).get("access"),"Pro can add more Looks");
        PhoneLooks.Review pro = queue.review(queue.current());
        settings.setEntitlements(Entitlements.memory(false));
        blocked(() -> queue.approve(pro),409);
        settings.setEntitlements(Entitlements.memory(true));
        queue.approve(queue.review(queue.current()));
        check(settings.hasLook(pro.offer.look.id),"Pro saved");
        queue.submit(client,second);
        PhoneLooks.Review edit = queue.review(queue.current());
        settings.putLook(edit.offer.look.id,fields("name","Other","style",fields("opacity",85)));
        blocked(() -> queue.approve(edit),409);
        eq(PhoneLooks.Rule.CONFLICT,queue.review(queue.current()).rule,"renamed Look protected");
        settings.setEntitlements(Entitlements.memory(false));
        eq("requires_pro",queue.submit(client,first).get("access"),"Pro save leaves prior receipt intact");
        pass("companion Studio: real write failure, expiry, fixed adjustments, stale replacements and downgrade");
    }

    private void announcements() throws IOException {
        String a = pair("sender"), b = pair("household");
        Object[] voice = {"request_id","alert","text","Dinner"};
        Object job = ok(call(a,"POST",SAY,voice)).get("job");
        check(job instanceof String,"TTS job returned");
        eq(job,ok(call(a,"POST",SAY,voice)).get("job"),"retry reuses job");
        eq(1,f.admissions,"no duplicate speech");
        ok(call(b,"POST",SAY,voice));
        eq(2,f.admissions,"separate sender job");
        for (Object[] invalid : new Object[][] {{"request_id","hi","text"," "},{"request_id","hi","text","t".repeat(501)},
                {"request_id","hi","audio","??"},{"request_id","hi","audio","dGVzdA==","text","Dinner"},
                {"request_id","hi","url","https://example.org"},{"text","Hi"},{"request_id","hi","text","Hi","volume",101}})
            eq(400,call(a,"POST",SAY,invalid).code,"reject unsafe voice request");
        String data = Base64.getEncoder().encodeToString(new byte[2097153]);
        eq(413,call(a,"POST",SAY,"request_id","hi","audio",data).code,"2 MiB decoded cap");
        eq(400,call(a,"POST",SAY,"request_id","note","audio","dGVzdA==").code,"no text in audio");
        eq(400,call(a,"POST",SAY,"request_id","note","audio","AAAAHGZ0eXBNNEEg").code,"truncated header");
        ok(call(a,"POST",SAY,"request_id","note","audio","AAAAEGZ0eXBNNEEgAAAAAA=="));
        check(f.accepted.audio != null,"voice note delivered to queue");
        pass("companion TTS and temporary audio share admission controls and isolate idempotency keys");
    }

    private void announceOptions() throws IOException {
        int job = 0;
        Map<String,Object> defaults = AnnounceSpec.audioSettings(f.settings);
        for (String role : List.of("sender","household","manager")) {
            f.now += 600_001; // The TV remembers 256 request IDs for ten minutes.
            String token = pair(role);
            for (List<String> now : List.of(List.of("speaker","tv"),List.of("tv"),List.<String>of())) {
                f.outputs = now;
                Map<String,Object> tv = ok(call(token,"GET",ROOT));
                eq(true,tv.get("announce_options_v1"),"options offered to " + role);
                eq(now,tv.get("outputs"),"outputs available now");
            }
            f.outputs = List.of("speaker","tv");
            // Leaving an option out keeps the TV's own setting.
            ok(call(token,"POST",SAY,"request_id","plain","text","Dinner"));
            eq("auto",f.accepted.output,"default output");
            eq("none",f.accepted.audioFocus,"default focus");
            eq(defaults.get("chime"),f.accepted.chime,"TV chime");
            eq(false,f.accepted.urgent,"not urgent");
            eq(defaults.get("volume_tv"),f.accepted.volume("tv",defaults),"TV volume");
            eq(defaults.get("volume_speaker"),f.accepted.volume("speaker",defaults),"speaker volume");
            for (String output : List.of("auto","tv","speaker")) for (String focus : List.of("none","duck","pause"))
                for (boolean chime : new boolean[]{true,false}) for (boolean urgent : new boolean[]{true,false})
                    for (int volume : new int[]{0,37,100}) {
                        drain();
                        ok(call(token,"POST",SAY,"request_id","mix" + job++,"text","Dinner","output",output,"audio_focus",focus,
                                "chime",chime,"urgent",urgent,"volume",volume));
                        AnnounceSpec said = f.accepted;
                        eq(output + focus + chime + urgent + volume + "Dinner",said.output + said.audioFocus + said.chime + said.urgent
                                + said.volume(output.equals("auto") ? "tv" : output,defaults) + said.text,"all options reach the TV");
                        eq(null,said.chimeKey,"no stored clip");
                    }
            drain();
            ok(call(token,"POST",SAY,"request_id","voice","audio","AAAAEGZ0eXBNNEEgAAAAAA==","output","tv","chime",false,"volume",55));
            eq("tv55",f.accepted.output + f.accepted.volume("tv",defaults),"options apply to a recording");
            int before = f.admissions;
            Object[][] bad = { {"output","hdmi"},{"output","TV"},{"output",1},{"output",null},{"output",List.of("tv")},
                    {"chime","true"},{"chime",1},{"chime",null},{"chime","clip:" + "a".repeat(64)},{"chime","clip:bell"},
                    {"audio_focus","mute"},{"audio_focus",true},{"audio_focus",null},{"volume",-1},{"volume",101},{"volume",50.5},
                    {"volume","50"},{"volume",true},{"volume",null},{"volume",1e12},{"urgent","yes"},{"urgent",0},{"urgent",null} };
            for (Object[] option : bad)
                error(call(token,"POST",SAY,"request_id","bad","text","Hi",option[0],option[1]),400,"bad " + option[0]);
            for (String other : List.of("duck","clip","url","card","timing","outputs"))
                error(call(token,"POST",SAY,"request_id","bad","text","Hi",other,true),400,"bad field");
            error(call(token,"POST",SAY,"request_id","bad","volume",50),400,"bad announcement");
            eq(before,f.admissions,"nothing refused is spoken");
        }
        pass("companion announcements take output, chime, focus, volume and urgency from every role and refuse bad values");
    }

    @SuppressWarnings("unchecked")
    private void announceViewingPolicy() throws IOException {
        String admin = f.issue("Home Assistant");
        String sender = pair("sender");
        int seq = 0;

        // DND silences non-urgent companion announce with 409 dnd, permits urgent=true.
        ok(call(admin, "PUT", "/v1/settings", "display", fields("dnd", true)));
        error(call(sender, "POST", SAY, "request_id", "dnd_n", "text", "Hello"), 409, "dnd");
        ok(call(sender, "POST", SAY, "request_id", "dnd_u", "text", "Urgent", "urgent", true));
        drain();
        ok(call(admin, "PUT", "/v1/settings", "display", fields("dnd", false)));

        // Cinema default (allow_audio="urgent"): blocks non-urgent with 409 quiet, permits urgent=true.
        ok(call(admin, "PUT", "/v1/viewing", "revision", 0, "selection", "cinema"));
        error(call(sender, "POST", SAY, "request_id", "cin_n", "text", "Hello"), 409, "quiet");
        ok(call(sender, "POST", SAY, "request_id", "cin_u", "text", "Urgent", "urgent", true));
        drain();

        // Cinema customized to allow_audio="all": permits non-urgent; allow_audio="none": blocks urgent too.
        List<Map<String,Object>> presets = (List<Map<String,Object>>) ok(call(admin, "GET", "/v1/viewing")).get("presets");
        for (Map<String,Object> p : presets) if ("cinema".equals(p.get("id"))) p.put("allow_audio", "all");
        ok(call(admin, "PUT", "/v1/viewing", "revision", 1, "selection", "cinema", "presets", presets));
        ok(call(sender, "POST", SAY, "request_id", "cin_all_" + (seq++), "text", "Hello"));
        drain();
        for (Map<String,Object> p : presets) if ("cinema".equals(p.get("id"))) p.put("allow_audio", "none");
        ok(call(admin, "PUT", "/v1/viewing", "revision", 2, "selection", "cinema", "presets", presets));
        error(call(sender, "POST", SAY, "request_id", "cin_none", "text", "Urgent", "urgent", true), 409, "quiet");

        // Guest blocks all companion announcements with 409 privacy.
        ok(call(admin, "PUT", "/v1/viewing", "revision", 3, "selection", "guest"));
        error(call(sender, "POST", SAY, "request_id", "guest_u", "text", "Urgent", "urgent", true), 409, "privacy");
        ok(call(admin, "PUT", "/v1/viewing", "revision", 4, "selection", "normal"));
        pass("companion announcements enforce unified viewing allow_audio, DND and Guest privacy policies");
    }

    private void drain() {
        f.jobs.stop(job -> {});
        f.jobs.finished();
    }

    private void managerDevices() throws IOException {
        String sender = pair("sender"), house = pair("household"), manager = pair("manager"), admin = f.issue("Home Assistant");
        f.ancs = fields("ok",true,"supported",true,"recent_apps",List.of());
        f.discovery = new CameraDiscovery(new CameraDiscoveryTest.Lan(), java.util.Collections::emptyList);
        String status = ROOT + "/ancs/status";
        for (String token : List.of(sender,house)) {
            Map<String,Object> tv = ok(call(token,"GET",ROOT));
            eq(false,tv.get("camera_discovery_v1"),"camera tools stay with managers");
            eq(false,tv.get("ancs_v1"),"iPhone alerts stay with managers");
            error(call(token,"GET",status),403,"access denied");
            error(call(token,"POST",CAMERA + "discover"),403,"access denied");
            error(call(token,"POST",CAMERA + "probe","mode","test","kind","url","source","rtsp://10.0.0.5/a"),403,"access denied");
        }
        eq(401,call(null,"POST",CAMERA + "probe","mode","test").code,"no anonymous probe");
        for (String token : List.of(manager,admin)) {
            Map<String,Object> tv = ok(call(token,"GET",ROOT));
            eq(true,tv.get("camera_discovery_v1"),"camera tools offered");
            eq(true,tv.get("ancs_v1"),"iPhone alerts offered");
            eq(wire(f.ancs),ok(call(token,"GET",status)),"status passes through");
            error(call(token,"POST",status),405,"method not allowed");
            eq(true,ok(call(token,"POST",CAMERA + "discover","timeout_ms",1000)).get("ok"),"a scan runs");
            error(call(token,"POST",CAMERA + "probe","mode","test","kind","url","source","rtsp://8.8.8.8/a"),400,"private LAN host required");
            for (String word : List.of("discover","probe")) {
                error(call(token,"GET",CAMERA + word),405,"method not allowed");
                // A saved camera may already use either word as its ID.
                ok(call(token,"PUT",CAMERA + word,"name","Porch","url","rtsp://cam.invalid/a"));
                ok(call(token,"DELETE",CAMERA + word));
            }
        }
        f.ancs = null;
        error(call(manager,"GET",status),503,"not available");
        pass("companion camera discovery and iPhone alert status answer managers only");
    }

    private void categoriesAndManager() throws IOException {
        String admin = f.issue("Home Assistant");
        String sender = pair("sender");
        String house = pair("household");
        String manager = pair("manager");

        // Role visibility and persistence
        Map<String,Object> senderMeta = ok(call(sender,"GET",ROOT));
        eq(false,senderMeta.get("manager_v1"),"sender is not manager");
        List<?> cats = (List<?>)senderMeta.get("categories");
        check(cats != null && cats.size() >= 8,"built-in categories advertised to all phone roles");
        Map<String,Object> houseMeta = ok(call(house,"GET",ROOT));
        eq(false,houseMeta.get("manager_v1"),"household is not manager");
        Map<String,Object> mgrMeta = ok(call(manager,"GET",ROOT));
        eq("manager",mgrMeta.get("role"),"manager role reported");
        eq(true,mgrMeta.get("manager_v1"),"manager capability advertised");
        eq(true,mgrMeta.get("viewing_v1"),"manager viewing capability");
        eq(true,mgrMeta.get("tours_v1"),"manager tours capability");
        eq(true,mgrMeta.get("panels_v1"),"manager panel capability");
        for (String flag : List.of("viewing_v1", "panels_v1", "tours_v1"))
            check(!senderMeta.containsKey(flag) && !houseMeta.containsKey(flag), "private " + flag);
        for (String other : List.of(sender, house)) {
            error(call(other, "GET", "/v1/panels"), 403, "access denied");
            error(call(other, "PUT", "/v1/panels/active"), 403, "access denied");
            error(call(other, "GET", "/v1/viewing"), 403, "access denied");
            error(call(other, "PUT", "/v1/viewing", "revision", 0, "selection", "normal"), 403, "access denied");
            error(call(other, "POST", "/v1/viewing/context"), 403, "access denied");
            error(call(other, "GET", "/v1/tours"), 403, "access denied");
            error(call(other, "PUT", "/v1/tours", "revision", 0, "items", List.of()), 403, "access denied");
            error(call(other, "POST", "/v1/tours/run", "id", "t1", "action", "start"), 403, "access denied");
        }
        eq(200,call(manager,"GET","/v1/viewing").code,"paired Manager viewing access");
        eq(200,call(manager,"GET","/v1/tours").code,"paired Manager tours access");

        // Persistence across restart stays in companions, never legacy clients
        Map<String,Object> saved = Json.parse(f.saved);
        eq(1,((List<?>)saved.get("clients")).size(),"legacy clients keep admin only");
        eq(3,((List<?>)saved.get("companions")).size(),"manager stored in companions");
        f.restart();
        eq("manager",ok(call(manager,"GET",ROOT)).get("role"),"persisted manager");

        // Categories on companion cards
        ok(call(sender,"POST",CARDS,"id","door1","title","Front door","category","doorbell"));
        CardSpec doorCard = f.cards.showing().get(0).spec;
        eq("doorbell",doorCard.category,"category applied to companion card");
        eq(30,doorCard.style.fields.get("duration"),"category default duration applied when omitted");
        ok(call(sender,"POST",CARDS,"id","door2","title","Front door","category","doorbell","look","alert","duration",25));
        CardSpec customCard = f.cards.showing().get(0).spec;
        eq("doorbell",customCard.category,"category preserved with look override");
        eq("alert",customCard.requestedLook,"look override preserved");
        eq(25,customCard.style.fields.get("duration"),"explicit duration overrides category default");
        eq(400,call(sender,"POST",CARDS,"id","badcat","title","Test","category","unknown_cat").code,"reject unknown category");

        // Sender & Household remain blocked from manager routes
        for (String token : List.of(sender,house)) {
            eq(403,call(token,"GET",ROOT+"/cameras").code,"non-manager cannot read camera URLs");
            eq(403,call(token,"GET",ROOT+"/secrets").code,"non-manager cannot read secrets");
            eq(403,call(token,"GET",ROOT+"/clients").code,"non-manager cannot list managed clients");
            eq(403,call(token,"DELETE",ROOT+"/clients/0123456789abcdef").code,"non-manager cannot revoke clients");
        }

        // Manager full settings + secrets readback
        ok(call(manager,"PUT","/v1/settings",
                "device",fields("name","Living Room TV"),
                "display",fields("dnd",true,"night_start","23:00","night_end","06:30"),
                "audio",fields("volume_tv",55,"chime",false),
                "mqtt",fields("enabled",true,"host","192.0.2.10","username","herald","password","secret-mqtt-pw"),
                "ntfy",fields("enabled",true,"server","https://ntfy.example.invalid","token","tk_secret_123")));
        Map<String,Object> settingsDoc = ok(call(manager,"GET","/v1/settings"));
        eq("Living Room TV",((Map<?,?>)settingsDoc.get("device")).get("name"),"device name updated");
        eq(true,((Map<?,?>)settingsDoc.get("mqtt")).get("password_set"),"settings response stays redacted");
        check(!Json.stringify(settingsDoc).contains("secret-mqtt-pw"),"settings GET never leaks mqtt password");
        Map<String,Object> secrets = ok(call(manager,"GET",ROOT+"/secrets"));
        eq("secret-mqtt-pw",secrets.get("mqtt_password"),"manager reads mqtt password");
        eq("tk_secret_123",secrets.get("ntfy_token"),"manager reads ntfy token");

        // Manager full camera CRUD with URL readback
        String camUrl = "rtsp://cam.invalid:8554/front";
        ok(call(manager,"PUT",CAMERA+"front","name","Front Door","url",camUrl));
        List<?> camDetails = (List<?>)ok(call(manager,"GET",ROOT+"/cameras")).get("cameras");
        eq(List.of(fields("id","front","name","Front Door","kind","url","source",camUrl)),camDetails,"manager reads camera URLs");
        ok(call(manager,"DELETE",CAMERA+"front"));
        eq(List.of(),ok(call(manager,"GET",ROOT+"/cameras")).get("cameras"),"manager deletes camera");

        // Manager full Categories & Looks CRUD (direct save + Pro enforcement)
        ok(call(manager,"PUT","/v1/looks/porch_custom","name","Porch Custom","style",fields("background","#1F2937","opacity",90)));
        ok(call(manager,"PUT","/v1/categories/delivery","name","Delivery","look","porch_custom","announce",true,
                "style",fields("accent","#F59E0B","duration",22)));
        ok(call(sender,"POST",CARDS,"id","deliv1","title","Package arrived","category","delivery"));
        ok(call(manager,"DELETE","/v1/categories/delivery"));
        ok(call(manager,"DELETE","/v1/looks/porch_custom"));

        // Pro still enforced on direct Look writes when TV is Free
        f.settings.setEntitlements(Entitlements.memory(false));
        eq(402,call(manager,"PUT","/v1/looks/paid_look","name","Paid","style",fields("layout","edge_glow")).code,
                "manager still subject to TV Pro rules");
        f.settings.setEntitlements(Entitlements.memory(true));

        // Manager client listing & revocation
        List<?> managed = (List<?>)ok(call(manager,"GET",ROOT+"/clients")).get("clients");
        eq(4,managed.size(),"lists all paired clients");
        String senderId = null;
        boolean foundSelf = false;
        for (Object item : managed) {
            Map<?,?> row = (Map<?,?>)item;
            check(((String)row.get("id")).matches("[0-9a-f]{16}"),"opaque 16-hex client id");
            if ("manager".equals(row.get("role")) && Boolean.TRUE.equals(row.get("self"))) foundSelf = true;
            if ("sender".equals(row.get("role"))) senderId = (String)row.get("id");
        }
        check(foundSelf && senderId != null,"self badge and sender id present");
        eq(400,call(manager,"DELETE",ROOT+"/clients/not-hex").code,"reject invalid client id");
        eq(404,call(manager,"DELETE",ROOT+"/clients/0000000000000000").code,"missing client returns 404");
        ok(call(manager,"DELETE",ROOT+"/clients/"+senderId));
        eq(401,call(sender,"GET",ROOT).code,"revoked sender loses access immediately");
        ok(call(admin,"GET","/v1/status"));
        ok(call(manager,"GET","/v1/status"));
        ok(call(manager,"GET","/v1/fonts"));
        pass("companion categories, manager full TV settings/secrets/cameras/looks/clients CRUD and role boundaries");
    }

    // ---- photos ----

    private static final String IMAGES = ROOT + "/images";
    /** A 1 x 1 lossy WebP. */
    private static final byte[] WEBP = Base64.getDecoder().decode("UklGRiIAAABXRUJQVlA4IBYAAAAwAQCdASoBAAEADsD+JaQAA3AAAAAA");

    private Reply upload(String token, byte[] data) throws IOException {
        byte[] head = bytes("POST " + IMAGES + " HTTP/1.1\r\n" + (token == null ? "" : bearer(token))
                + "Content-Type: application/octet-stream\r\nContent-Length: " + data.length + "\r\n\r\n");
        byte[] all = Arrays.copyOf(head, head.length + data.length);
        System.arraycopy(data, 0, all, head.length, data.length);
        return PureTest.run(f.api, new ByteArrayInputStream(all));
    }

    private String photo(String token, byte[] data) throws IOException {
        Map<String,Object> reply = ok(upload(token, data));
        eq(2, reply.size(), "only the key comes back");
        String key = (String)reply.get("image_key");
        check(key.matches("[0-9a-f]{32}"), "opaque key");
        return key;
    }

    /** What the TV would draw for the newest card, read through the card's own image source. */
    private byte[] drawn(CardSpec spec) throws IOException {
        return f.images.load(spec, url -> { throw new IOException("no network"); }, data -> data).bytes;
    }

    private int photoFiles() {
        File[] files = new File(f.directory, "images/.phones").listFiles();
        return files == null ? 0 : files.length;
    }

    private void photos() throws IOException {
        String sender = pair("sender"), house = pair("household"), manager = pair("manager");
        String admin = f.issue("Home Assistant");
        for (String token : List.of(sender,house,manager,admin))
            eq(true,ok(call(token,"GET",ROOT)).get("images_v1"),"photos advertised to every role");
        byte[] gif87 = bitmap("gif");
        System.arraycopy(bytes("GIF87a"),0,gif87,0,6);
        byte[][] pictures = { bitmap("jpg"), bitmap("png"), WEBP, bitmap("gif"), gif87 };
        int n = 0;
        for (byte[] picture : pictures) for (String token : List.of(sender,house,manager,admin)) {
            String key = photo(token,picture), id = "photo" + n++;
            f.imageAttempts.clear();
            Map<String,Object> shown = ok(call(token,"POST",CARDS,"id",id,"title","Look at this","image_key",key));
            eq("showing",shown.get("state"),"photo card shows");
            check(!Json.stringify(shown).contains(key),"no key in the card answer");
            eq(1,f.imageAttempts.size(),"the TV loads the photo like any card picture");
            CardSpec card = f.imageAttempts.get(0);
            check(card.phoneReply && card.video == null,"phone card");
            check(Arrays.equals(picture,drawn(card)),"the uploaded bytes reach the card");
            check(!Json.stringify(f.since(0)).contains("card.media"),"decoded without a failure event");
            eq(true,ok(call(token,"DELETE",CARDS+"/"+id)).get("found"),"clear photo card");
        }

        // A photo can stand alone, take replies and be reused for an update of the same card.
        String key = photo(sender,bitmap());
        ok(call(sender,"POST",CARDS,"id","alone","image_key",key));
        ok(call(sender,"POST",CARDS,"id","alone","message","Keep it?","image_key",key,"category","doorbell","look","glass",
                "duration",20,"buttons",List.of(fields("id","yes","label","Yes"))));
        f.attach();
        f.cards.press(f.cards.focusOwner(),0);
        eq("yes",ok(call(sender,"GET",CARDS+"/alone")).get("button"),"reply to a photo");

        // Size and content.
        byte[] full = Arrays.copyOf(bitmap(),PhoneImages.LIMIT);
        eq(1048576,full.length,"exactly 1 MiB");
        photo(sender,full);
        Counting wire = new Counting(bytes("POST "+IMAGES+" HTTP/1.1\r\n"+bearer(sender)+"Content-Length: 1048577\r\n\r\nunread"));
        error(PureTest.run(f.api,wire),413,"body too large");
        eq((long)wire.data.length-6,wire.bytes,"refused before reading the body");
        error(upload(sender,Arrays.copyOf(bitmap(),PhoneImages.LIMIT+1)),413,"body too large");
        error(upload(sender,new byte[0]),400,"empty body");
        byte[] wave = WEBP.clone();
        System.arraycopy(bytes("WAVE"),0,wave,8,4);
        byte[] bmp = bitmap("bmp");
        check(decoded(bmp) != null,"a BMP decodes, but phones can't send one");
        for (byte[] bad : new byte[][] { bytes("hello"), bytes("<svg xmlns=\"http://www.w3.org/2000/svg\"/>"),
                bytes("<!DOCTYPE html>"), bytes("%PDF-1.7"), bmp, bytes("GIF88a"), bytes("RIFF"), wave,
                {(byte)0xff,(byte)0xd8}, {0,(byte)0xff,(byte)0xd8,(byte)0xff}, bytes("\r\n" + new String(bitmap(),StandardCharsets.ISO_8859_1)),
                Json.stringify(fields("image",Base64.getEncoder().encodeToString(bitmap()))).getBytes(StandardCharsets.UTF_8) }) {
            check(!PhoneImages.picture(bad),"not a picture header");
            error(upload(sender,bad),400,"bad image");
        }
        // The right first bytes are not enough. The whole picture has to decode.
        for (byte[] broken : new byte[][] { {(byte)0xff,(byte)0xd8,(byte)0xff,1,2,3}, {(byte)0x89,'P','N','G',1,2,3}, bytes("GIF89a???") }) {
            check(PhoneImages.picture(broken),"picture header");
            error(upload(sender,broken),400,"bad image");
        }
        error(call(sender,"GET",IMAGES),405,"method not allowed");
        error(call(sender,"DELETE",IMAGES),405,"method not allowed");
        eq(401,upload(null,bitmap()).code,"no anonymous upload");
        error(f.request("POST",IMAGES+"?name=x",bearer(sender),"x"),400,"bad query");
        error(call(sender,"GET",IMAGES+"/"+key),404,"unknown route");
        for (Object bad : new Object[]{null,"","../x",5,key.toUpperCase(),List.of(key)})
            eq(400,call(sender,"POST",CARDS,"id","bad","title","x","image_key",bad).code,"malformed key " + bad);
        eq(400,call(sender,"POST",CARDS,"id","bad","title","x","image",fields("photo","x")).code,"no direct image source");
        ok(call(admin,"PUT",CAMERA+"porch","name","Porch","url","rtsp://nvr.invalid/porch"));
        error(call(house,"POST",CARDS,"id","both","camera","porch","image_key",photo(house,bitmap())),400,"bad image_key");
        pass("companion photos: JPEG, PNG, WebP and GIF for every role, 1 MiB cap, header and decode checks, replies and updates");
    }

    private void photoExpand() throws IOException {
        String admin = f.issue("Home Assistant");
        String sender = pair("sender"), house = pair("household");

        // Reject expandable without image_key, with camera, or with non-boolean values.
        error(call(sender,"POST",CARDS,"id","noimg1","title","Hello","expandable",true),400,"bad expandable");
        error(call(sender,"POST",CARDS,"id","noimg2","title","Hello","expandable",false),400,"bad expandable");
        ok(call(admin,"PUT",CAMERA+"porch","name","Porch","url","rtsp://nvr.invalid/porch"));
        error(call(house,"POST",CARDS,"id","camexp","camera","porch","expandable",true),400,"bad expandable");
        String key = photo(sender,bitmap());
        for (Object bad : new Object[]{null,"true","false",1,0,List.of(true),fields("v",true)})
            error(call(sender,"POST",CARDS,"id","badexp","image_key",key,"expandable",bad),400,"bad expandable");

        // Default expandable=true with 0 user buttons attaches [Expand (mdi:fullscreen), Dismiss].
        ok(call(sender,"POST",CARDS,"id","p0","image_key",key));
        CardSpec p0 = f.cards.showing().get(0).spec;
        eq(2,p0.buttons.size(),"default photo adds Expand and Dismiss");
        eq(fields("id","expand","action","expand","label","Expand","icon","mdi:fullscreen"),p0.buttons.get(0),"expand button");
        eq(fields("id","dismiss","action","dismiss","label","Dismiss"),p0.buttons.get(1),"dismiss button");
        check(p0.localPhotoControlsOnly() && p0.holdable(),"passive photo is holdable");
        ok(call(sender,"DELETE",CARDS+"/p0"));

        // Explicit expandable=false attaches no buttons (or keeps only user buttons).
        ok(call(sender,"POST",CARDS,"id","pno","image_key",key,"expandable",false));
        CardSpec pno = f.cards.showing().get(0).spec;
        eq(0,pno.buttons.size(),"expandable=false adds no buttons");
        check(!pno.localPhotoControlsOnly() && pno.holdable(),"buttonless photo still holdable");
        ok(call(sender,"DELETE",CARDS+"/pno"));
        ok(call(sender,"POST",CARDS,"id","pno_btn","image_key",key,"expandable",false,
                "buttons",List.of(fields("id","ok","label","OK"))));
        CardSpec pnoBtn = f.cards.showing().get(0).spec;
        eq(1,pnoBtn.buttons.size(),"expandable=false preserves only user replies");
        eq("ok",pnoBtn.buttons.get(0).get("id"),"user reply preserved");
        ok(call(sender,"DELETE",CARDS+"/pno_btn"));

        // 1..4 user buttons: append Expand at END with 6-candidate collision-free IDs.
        ok(call(sender,"POST",CARDS,"id","col1","image_key",key,"buttons",List.of(
                fields("id","expand","label","Zoom"))));
        CardSpec col1 = f.cards.showing().get(0).spec;
        eq(2,col1.buttons.size(),"user reply + appended expand");
        eq("expand",col1.buttons.get(0).get("id"),"user button keeps index 0 and id");
        eq("event",col1.buttons.get(0).get("action"),"user button keeps event action");
        eq("_herald_expand",col1.buttons.get(1).get("id"),"first collision fallback id");
        eq("expand",col1.buttons.get(1).get("action"),"fallback action is expand");
        eq("mdi:fullscreen",col1.buttons.get(1).get("icon"),"fallback icon is mdi:fullscreen");
        ok(call(sender,"DELETE",CARDS+"/col1"));

        // Collision with BOTH 'expand' and '_herald_expand' + 4 replies total -> '_herald_expand_1' at index 4.
        ok(call(sender,"POST",CARDS,"id","col4","image_key",key,"buttons",List.of(
                fields("id","expand","label","One"),
                fields("id","_herald_expand","label","Two"),
                fields("id","reply_3","label","Three"),
                fields("id","reply_4","label","Four"))));
        CardSpec col4 = f.cards.showing().get(0).spec;
        eq(5,col4.buttons.size(),"4 user replies + 1 Expand");
        eq("expand",col4.buttons.get(0).get("id"),"reply 0 unchanged");
        eq("_herald_expand",col4.buttons.get(1).get("id"),"reply 1 unchanged");
        eq("reply_3",col4.buttons.get(2).get("id"),"reply 2 unchanged");
        eq("reply_4",col4.buttons.get(3).get("id"),"reply 3 unchanged");
        eq("_herald_expand_1",col4.buttons.get(4).get("id"),"second collision fallback id");
        eq("expand",col4.buttons.get(4).get("action"),"appended button action");
        eq("mdi:fullscreen",col4.buttons.get(4).get("icon"),"appended button icon");
        // Pressing index 0 sends user's 'expand' event reply instead of expanding.
        f.attach();
        f.cards.press(f.cards.focusOwner(),0);
        eq("expand",ok(call(sender,"GET",CARDS+"/col4")).get("button"),"user button named 'expand' fires reply");

        // All first 4 candidates taken -> picks '_herald_expand_3'.
        ok(call(sender,"POST",CARDS,"id","col4b","image_key",key,"buttons",List.of(
                fields("id","expand","label","A"),
                fields("id","_herald_expand","label","B"),
                fields("id","_herald_expand_1","label","C"),
                fields("id","_herald_expand_2","label","D"))));
        eq("_herald_expand_3",f.cards.showing().get(0).spec.buttons.get(4).get("id"),"fourth collision fallback id");
        ok(call(sender,"DELETE",CARDS+"/col4b"));

        // Scoped Back-to-minimize for expanded Companion still photo (first Back minimizes, <300ms debounced, second Back dismisses).
        ok(call(sender,"POST",CARDS,"id","pback","title","Sunset","image_key",key,"duration",10));
        f.attach();
        CardBoard.Entry pe = f.cards.showing().get(0);
        CardSpec ps = pe.spec;
        f.now += 1000;
        f.cards.press(ps,0); // Expand
        check(pe.expanded && pe.userExpanded,"photo expanded by user");
        long expandedDeadline = pe.deadline;
        check(expandedDeadline >= f.now + 60000,"expanded photo gets 60s timer");
        f.cards.back(ps,1000);
        check(!pe.expanded && !pe.userExpanded,"first Back minimizes expanded photo");
        eq("showing",ok(call(sender,"GET",CARDS+"/pback")).get("state"),"minimized photo stays showing");
        eq(expandedDeadline,pe.deadline,"Back-to-minimize preserves expanded deadline");
        eq(ps,f.cards.focusOwner(),"minimized photo keeps focus");
        // Rapid Back within 300ms is debounced.
        f.cards.back(ps,1299);
        eq("showing",ok(call(sender,"GET",CARDS+"/pback")).get("state"),"Back within 300ms debounced");
        // Second deliberate Back dismisses.
        f.cards.back(ps,1300);
        eq("ended",ok(call(sender,"GET",CARDS+"/pback")).get("state"),"second Back dismisses");
        eq("dismissed",ok(call(sender,"GET",CARDS+"/pback")).get("reason"),"second Back reason");

        // Companion camera card: first Back still dismisses directly (not scoped photo Back-to-minimize).
        ok(call(house,"POST",CARDS,"id","camback","camera","porch"));
        f.attach();
        CardBoard.Entry ce = f.cards.showing().get(0);
        f.cards.press(ce.spec,0); // Expand camera
        check(ce.expanded && ce.userExpanded,"camera expanded");
        f.cards.back(ce.spec,2000);
        eq("ended",ok(call(house,"GET",CARDS+"/camback")).get("state"),"Back dismisses expanded camera");
        eq("dismissed",ok(call(house,"GET",CARDS+"/camback")).get("reason"),"camera Back reason");

        // Companion photo with originally fullscreen Look: first Back dismisses directly.
        ok(call(admin,"PUT","/v1/looks/photo_full","name","Photo Full","style",fields("placement","fullscreen")));
        ok(call(sender,"POST",CARDS,"id","pfull","image_key",key,"look","photo_full"));
        f.attach();
        CardBoard.Entry fe = f.cards.showing().get(0);
        check(fe.expanded && !fe.userExpanded,"fullscreen Look starts expanded without userExpanded");
        f.cards.press(fe.spec,0); // Minimize
        check(!fe.expanded && !fe.userExpanded,"minimized fullscreen Look photo");
        f.cards.press(fe.spec,0); // Re-expand (now userExpanded=true, but original placement is fullscreen)
        check(fe.expanded && fe.userExpanded,"re-expanded fullscreen Look photo");
        f.cards.back(fe.spec,3000);
        eq("ended",ok(call(sender,"GET",CARDS+"/pfull")).get("state"),"Back dismisses originally fullscreen photo");
        ok(call(admin,"DELETE","/v1/looks/photo_full"));

        // Passive Companion photo holds cleanly during Cinema playback; interactive photo shows immediately.
        ok(call(admin,"PUT","/v1/viewing","revision",0,"selection","cinema"));
        f.cards.viewing().nativeState(null,"playing");
        ok(call(sender,"POST",CARDS,"id","cin_passive","title","Beach","image_key",key));
        eq("queued",ok(call(sender,"GET",CARDS+"/cin_passive")).get("state"),"passive photo holds during Cinema playback");
        ok(call(sender,"POST",CARDS,"id","cin_reply","title","Dinner?","image_key",key,
                "buttons",List.of(fields("id","yes","label","Yes"))));
        eq("showing",ok(call(sender,"GET",CARDS+"/cin_reply")).get("state"),"reply photo shows during Cinema playback");
        ok(call(sender,"DELETE",CARDS+"/cin_reply"));
        f.cards.viewing().nativeState(null,"paused");
        f.cards.tick();
        eq("showing",ok(call(sender,"GET",CARDS+"/cin_passive")).get("state"),"passive photo promotes when Cinema pauses");
        ok(call(sender,"DELETE",CARDS+"/cin_passive"));
        f.cards.viewing().nativeState(null,null);
        ok(call(admin,"PUT","/v1/viewing","revision",1,"selection","normal"));

        // Free TV (reply_limit=2) allows 2 replies + image_key + auto-expand, rejects 3 replies with 402.
        Entitlements freeCurrent = Entitlements.memory(false, FreePolicy.CURRENT);
        f.settings.setEntitlements(freeCurrent);
        f.api = new Api(f,f.auth,f.events,f.settings,(r,p) -> {},"device","Fixture","0.10.4",
                f.cards,f.chips,f.images,f.requestIds,freeCurrent);
        String freeKey = photo(sender,bitmap());
        ok(call(sender,"POST",CARDS,"id","free0","image_key",freeKey));
        ok(call(sender,"DELETE",CARDS+"/free0"));
        ok(call(sender,"POST",CARDS,"id","free2","image_key",freeKey,"buttons",List.of(
                fields("id","a","label","Yes"),fields("id","b","label","No"))));
        eq(3,f.cards.showing().get(0).spec.buttons.size(),"2 replies + auto-expand admitted on new Free");
        ok(call(sender,"DELETE",CARDS+"/free2"));
        eq(402,call(sender,"POST",CARDS,"id","free3","image_key",freeKey,"buttons",List.of(
                fields("id","a","label","A"),fields("id","b","label","B"),fields("id","c","label","C"))).code,
                "3 replies + photo rejected with 402 on new Free");
        // Original Free (reply_limit=4) allows 4 replies + image_key + auto-expand (5 total buttons).
        Entitlements freeExisting = Entitlements.memory(false, FreePolicy.EXISTING);
        f.settings.setEntitlements(freeExisting);
        f.api = new Api(f,f.auth,f.events,f.settings,(r,p) -> {},"device","Fixture","0.10.4",
                f.cards,f.chips,f.images,f.requestIds,freeExisting);
        String existKey = photo(sender,bitmap());
        ok(call(sender,"POST",CARDS,"id","exist4","image_key",existKey,"buttons",List.of(
                fields("id","a","label","A"),fields("id","b","label","B"),
                fields("id","c","label","C"),fields("id","d","label","D"))));
        eq(5,f.cards.showing().get(0).spec.buttons.size(),"4 replies + auto-expand admitted on existing Free");
        ok(call(sender,"DELETE",CARDS+"/exist4"));
        pass("companion photo expand: defaults, expandable flag, 6-candidate IDs, Free limits, Cinema holdability, scoped Back-to-minimize");
    }

    private void photoIsolation() throws IOException {
        String a = pair("sender"), b = pair("sender"), house = pair("household"), manager = pair("manager");
        String admin = f.issue("Home Assistant");
        f.token = admin;
        String key = photo(a,bitmap());
        for (String other : List.of(b,house,manager,admin))
            error(call(other,"POST",CARDS,"id","theft","title","Mine","image_key",key),404,"unknown image");
        error(call(b,"POST",CARDS,"id","theft","title","Mine","image_key","0".repeat(32)),404,"unknown image");
        check(f.cards.showing().isEmpty(),"no card from another phone's photo");
        ok(call(a,"POST",CARDS,"id","mine","title","Mine","image_key",key));
        CardSpec card = f.cards.showing().get(0).spec;

        // The stored name is out of reach of the full-access image and card routes.
        String stored = (String)card.image.get("photo");
        check(stored.startsWith("phone_") && !stored.contains(key),"stored under this pairing");
        eq(null,card.image.get("key"),"not a name in the full-access cache");
        for (String name : List.of(key,stored)) {
            error(call(admin,"GET","/v1/images/"+name),404,"not cached");
            f.imageAttempts.clear();
            ok(call(admin,"POST","/v1/cards","id","peek","title","x","image",fields("key",name)));
            boolean[] missing = {false};
            try { drawn(f.imageAttempts.get(0)); } catch (Api.Failure none) { missing[0] = none.status == 404; }
            check(missing[0],"another card can't load a phone photo");
        }
        error(call(admin,"POST","/v1/cards","id","peek","title","x","image",fields("photo",stored)),400,"bad image");
        eq(0.0,ok(call(admin,"GET","/v1/status")).get("images"),"phone photos stay out of the general cache count");
        for (String token : List.of(a,house)) eq(403,call(token,"PUT","/v1/images/x").code,"general image cache stays closed");

        // Each phone keeps its own last four. Neither other phones nor the general cache lose theirs.
        for (int i=0; i<64; i++) f.images.put("ha"+i,bitmap());
        String bKey = photo(b,bitmap());
        List<String> keys = new ArrayList<>();
        for (int i=0; i<PhoneImages.PER_PHONE+1; i++) keys.add(photo(a,bitmap()));
        eq(PhoneImages.PER_PHONE+1,photoFiles(),"four for one phone and one for the other");
        error(call(a,"POST",CARDS,"id","old","title","x","image_key",key),404,"unknown image");
        error(call(a,"POST",CARDS,"id","old","title","x","image_key",keys.get(0)),404,"unknown image");
        ok(call(a,"POST",CARDS,"id","new","title","x","image_key",keys.get(1)));
        ok(call(b,"POST",CARDS,"id","new","title","x","image_key",bKey));
        eq(64,f.images.count(),"general cache untouched");
        eq(400,upload(a,bytes("no")).code,"a refused upload");
        ok(call(a,"POST",CARDS,"id","new","title","x","image_key",keys.get(1)));

        // Revocation and restart both remove the files.
        ok(call(a,"DELETE","/v1/clients/self"));
        f.api.phoneImages.expire();
        eq(1,photoFiles(),"a removed phone leaves no photos");
        ok(call(b,"POST",CARDS,"id","still","title","x","image_key",bKey));
        f.restart();
        eq(0,photoFiles(),"no photos after a restart");
        error(call(b,"POST",CARDS,"id","gone","title","x","image_key",bKey),404,"unknown image");
        eq(64,f.images.count(),"general cache survives a restart");
        pass("companion photos: a key works only for the phone that sent it, per-phone quota, revocation and restart cleanup");
    }

    private void photoLifetime() throws IOException {
        Auth.Client a = f.auth.authorize("Bearer " + pair("sender")), b = f.auth.authorize("Bearer " + pair("household"));
        long[] now = {5000};
        PhoneImages photos = new PhoneImages(f.auth,f.images.phones,() -> now[0]);
        String first = photos.put(a,bitmap());
        now[0] += PhoneImages.LIFETIME_MS - 1;
        String second = photos.put(b,bitmap());
        check(CardSpec.key(photos.name(a,first)),"usable to the last moment");
        failure(() -> photos.name(b,first),404,"unknown image");
        now[0]++;
        photos.expire();
        eq(1,photoFiles(),"an old photo is deleted");
        failure(() -> photos.name(a,first),404,"unknown image");
        String stored = photos.name(b,second);
        check(new File(f.directory,"images/.phones/"+stored).delete(),"Android may clear the cache");
        failure(() -> photos.name(b,second),404,"unknown image");
        failure(() -> photos.put(a,new byte[PhoneImages.LIMIT+1]),413,"body too large");
        pass("companion photos: ten-minute lifetime and a cleared cache directory");
    }

    // ---- Theme gallery codes ----

    private static final String RESOLVE = ROOT + "/looks/resolve", DUSK = "HT-N7KA-4QPW";

    /** Herald's gallery on loopback, through the same client code as the TV. */
    private static final class Gallery implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0,16,InetAddress.getLoopbackAddress());
        final List<String> requests = java.util.Collections.synchronizedList(new ArrayList<>());
        volatile String status = "200 OK", headers = "", body = "";

        Gallery() throws IOException {
            Thread t = new Thread(() -> {
                while (true) {
                    try (Socket s = server.accept()) {
                        java.io.ByteArrayOutputStream head = new java.io.ByteArrayOutputStream();
                        if (RtspSetup.readHeaders(s.getInputStream(),head,16384) < 0) continue;
                        requests.add(head.toString("ISO-8859-1"));
                        if (status == null) continue;
                        s.getOutputStream().write(PureTest.bytes("HTTP/1.1 " + status + "\r\n" + headers + "Content-Length: "
                                + PureTest.bytes(body).length + "\r\nConnection: close\r\n\r\n" + body));
                        s.getOutputStream().flush();
                    } catch (IOException e) {
                        if (server.isClosed()) return;
                    }
                }
            });
            t.setDaemon(true);
            t.start();
        }

        LookGallery client() {
            return new LookGallery(path -> (java.net.HttpURLConnection)
                    new java.net.URL("http://127.0.0.1:" + server.getLocalPort() + path).openConnection());
        }

        void theme(String code, Object design) {
            body = Json.stringify(fields("theme",fields("code",code,"design",design,"created",0,"listed",true,"views",3)));
        }

        @Override public void close() throws IOException { server.close(); }
    }

    private void lookCodes() throws IOException {
        for (String typed : List.of(DUSK,"ht-n7ka-4qpw"," HTN7KA4QPW ","ht n7ka 4qpw","H-T-N7KA--4QPW","\u00a0HT-N7KA-4QPW\n"))
            eq(DUSK,LookGallery.code(typed),"same as themeCode() on the website");
        for (Object typed : new Object[]{null,5,true,List.of(DUSK),"","HT-","N7KA-4QPW","HT-N7KA-4QP","HT-N7KA-4QPWX","HT-N7KA-4QP0",
                "HT-N7KA-4QPO","HT-N7KA-4QPI","HT-N7KA-4QP1","HT_N7KA_4QPW","HT-N7KA\t4QPW","HT-N7KA-4QPW/../x","HX-N7KA-4QPW",
                DUSK + " ".repeat(60)})
            failure(() -> LookGallery.code(typed),400,"bad code");

        String sender = pair("sender"), house = pair("household"), manager = pair("manager"), admin = f.issue("script");
        eq(false,ok(call(sender,"GET",ROOT)).get("look_resolve_v1"),"not offered to a sender");
        for (String token : List.of(house,manager,admin))
            eq(true,ok(call(token,"GET",ROOT)).get("look_resolve_v1"),"offered");
        error(call(house,"POST",RESOLVE,"code",DUSK),503,"not available");
        try (Gallery web = new Gallery()) {
            f.gallery = web.client();
            Map<String,Object> style = fields("background","#20273D","title_color","#FFD29A","opacity",95,"font","google:Space Grotesk",
                    "edge_glow","frame","gradient_stops","#1B2A49@0,#0F1B32@53,#070D21@100");
            web.theme(DUSK,fields("v",1,"kind","look","name","Dusk radio","style",style));
            error(call(sender,"POST",RESOLVE,"code",DUSK),403,"access denied");
            eq(401,call(null,"POST",RESOLVE,"code",DUSK).code,"no anonymous lookup");
            error(call(house,"GET",RESOLVE),405,"method not allowed");
            error(call(house,"PUT",RESOLVE,"code",DUSK),405,"method not allowed");
            error(call(house,"POST",RESOLVE),400,"bad json");
            for (Object[] bad : new Object[][]{{"code","HT-0000-0000"},{"code",null},{"code",7},{"name",DUSK}})
                eq(400,call(house,"POST",RESOLVE,bad).code,"refused");
            error(call(house,"POST",RESOLVE,"code","nope"),400,"bad code");
            error(call(house,"POST",RESOLVE,"code",DUSK,"url","https://example.org"),400,"bad field");
            error(call(house,"POST",RESOLVE,"code","x".repeat(1024)),413,"body too large");
            error(f.request("POST",RESOLVE+"?code=" + DUSK,bearer(house),"{}"),400,"bad query");
            eq(0,web.requests.size(),"nothing leaves the TV for a refused request");

            String settings = f.settingsJson;
            for (String token : List.of(house,manager,admin)) {
                Reply reply = call(token,"POST",RESOLVE,"code"," ht n7ka 4qpw ");
                Map<String,Object> answer = Json.parse(reply.body);
                eq("[ok, code, look]",answer.keySet().toString(),"closed answer");
                eq(DUSK,answer.get("code"),"canonical code");
                Map<String,Object> found = Settings.object(answer.get("look"),"look");
                eq(Json.stringify(Json.parse(Json.stringify(fields("v",1,"kind","look","name","Dusk radio")))),
                        Json.stringify(fields("v",found.get("v"),"kind",found.get("kind"),"name",found.get("name"))),"Studio form");
                eq(4,found.size(),"nothing else from the gallery");
                eq(Json.parse(Json.stringify(style)),found.get("style"),"the published style");
                check(reply.body.contains("\"opacity\":95,"),"whole numbers stay whole");
            }
            check(java.util.Objects.equals(settings,f.settingsJson) && f.api.phoneLooks.current() == null,"a lookup saves nothing");
            Map<String,Object> look = Settings.object(ok(call(house,"POST",RESOLVE,"code",DUSK)).get("look"),"look");
            eq(style.keySet(),Settings.object(look.get("style"),"style").keySet(),"every visual field");
            eq("review",ok(f.settingsRequest("POST",ROOT+"/looks",house,look)).get("state"),"the answer can be sent for review as is");

            // The request names the theme and nothing else.
            String request = web.requests.get(0);
            check(request.startsWith("GET /v1/themes/" + DUSK + " HTTP/1.1\r\n"),"theme address");
            String lower = request.toLowerCase(java.util.Locale.ROOT);
            check(lower.contains("\r\nuser-agent: herald\r\n"),"plain client name");
            for (String secret : List.of("authorization","cookie","referer","device","model","living room",house.toLowerCase(java.util.Locale.ROOT)))
                check(!lower.contains(secret),"no " + secret);

            for (Object other : new Object[]{null,"look",List.of(),fields(),
                    fields("v",1,"kind","controls","name","Kitchen","labels",List.of("Sink"),"panel",fields("layout","row"),"style",fields("opacity",95)),
                    fields("v",1,"kind","controls","name","Kitchen","style",fields("opacity",95)),
                    fields("v",2,"kind","look","name","Dusk","style",fields("opacity",95)),
                    fields("v",1,"kind","look","name","Dusk","style",fields()),
                    fields("v",1,"kind","look","name","","style",fields("opacity",95)),
                    fields("v",1,"kind","look","name","<b>Dusk</b>","style",fields("opacity",95)),
                    fields("v",1,"kind","look","name","x".repeat(41),"style",fields("opacity",95)),
                    fields("v",1,"kind","look","name","Dusk","style",fields("opacity",95),"url","x"),
                    fields("v",1,"kind","look","name","Dusk","style",fields("sound","chime")),
                    fields("v",1,"kind","look","name","Dusk","style",fields("background","red")),
                    fields("v",1,"kind","look","name","Dusk","style",fields("icon","image:private"))}) {
                web.theme(DUSK,other);
                error(call(house,"POST",RESOLVE,"code",DUSK),400,"not a notification look");
            }
        }
        pass("companion gallery codes: roles, the website's typing rules, a private request and a Look ready for review");
    }

    private void lookGalleryFailures() throws IOException {
        String house = pair("household");
        Map<String,Object> good = fields("v",1,"kind","look","name","Dusk","style",fields("opacity",95));
        Gallery web = new Gallery();
        f.gallery = web.client();
        web.theme(DUSK,good);
        ok(call(house,"POST",RESOLVE,"code",DUSK));
        String theme = web.body;
        web.status = "404 Not Found";
        web.body = "{\"error\":\"Theme not found. Check the code or ask for a new one.\"}";
        error(call(house,"POST",RESOLVE,"code",DUSK),404,"theme not found");
        web.body = theme;
        for (String status : List.of("500 Error","503 Unavailable","429 Too Many","403 Forbidden","204 No Content","301 Moved","302 Found")) {
            web.status = status;
            web.headers = status.startsWith("30") ? "Location: http://127.0.0.1:" + web.server.getLocalPort() + "/elsewhere\r\n" : "";
            error(call(house,"POST",RESOLVE,"code",DUSK),502,"gallery unavailable");
        }
        for (String request : web.requests) check(!request.contains("/elsewhere"),"no redirect followed");
        web.headers = "";
        web.status = "200 OK";
        for (String body : List.of("","<html>","[]","{}","{\"theme\":null}",theme.substring(0,theme.length()-1),
                theme.replace(DUSK,"HT-K8JT-Y4XF"),Json.stringify(good),
                theme + " ".repeat(LookGallery.MAX_BYTES + 1 - theme.length()))) {
            web.body = body;
            error(call(house,"POST",RESOLVE,"code",DUSK),502,"gallery unavailable");
        }
        web.body = theme + " ".repeat(LookGallery.MAX_BYTES - theme.length());
        ok(call(house,"POST",RESOLVE,"code",DUSK));
        web.status = null;
        error(call(house,"POST",RESOLVE,"code",DUSK),502,"gallery unavailable");
        web.close();
        error(call(house,"POST",RESOLVE,"code",DUSK),502,"gallery unavailable");
        check(Entitlements.PRO_BASE_URL.startsWith("https://"),"the TV's own gallery address");
        pass("companion gallery codes: missing themes, outages, redirects, wrong or oversized answers");
    }

    /** GET /v1/companion tells a phone about the TV's Pro and its own separately. */
    private void companionPro() throws IOException {
        byte[] key;
        java.security.PrivateKey signer;
        try {
            java.security.KeyPairGenerator pairs = java.security.KeyPairGenerator.getInstance("EC");
            pairs.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
            java.security.KeyPair pair = pairs.generateKeyPair();
            key = pair.getPublic().getEncoded();
            signer = pair.getPrivate();
        } catch (java.security.GeneralSecurityException e) { throw new AssertionError(e); }
        long cutoff = LicenseToken.COMPANION_GRANDFATHER_CUTOFF;
        Entitlements license = new Entitlements(null,key);
        f.settings.setEntitlements(license);
        f.api = new Api(f,f.auth,f.events,f.settings,(r,p) -> {},"device","Fixture","0.9",
                f.cards,f.chips,f.images,f.requestIds,license);
        String admin = f.issue("Home Assistant");
        List<String> phones = List.of(pair("sender"),pair("household"),pair("manager"));
        Map<String,Object> token = fields("v",1,"tier","pro","id","ord_phone");
        for (Object[] row : new Object[][]{{null,null,false,false}, {cutoff-1,null,true,true}, {cutoff,null,true,false},
                {cutoff,false,true,false}, {cutoff,true,true,true}}) {
            if (row[0] != null) {
                ok(call(admin,"DELETE","/v1/license")); // The TV never trades Companion Pro for less on its own.
                token.put("iat",row[0]);
                if (row[1] == null) token.remove("companion"); else token.put("companion",row[1]);
                try { ok(call(admin,"POST","/v1/license","token",PureTest.signTestLicense(signer,token))); }
                catch (IOException e) { throw e; }
                catch (Exception e) { throw new AssertionError(e); }
            }
            for (String phone : phones) {
                Map<String,Object> tv = ok(call(phone,"GET",ROOT));
                eq(row[2] + " " + row[3],tv.get("pro") + " " + tv.get("companion_pro"),"TV Pro and phone Pro");
            }
        }
        ok(call(admin,"DELETE","/v1/license"));
        Map<String,Object> tv = ok(call(phones.get(0),"GET",ROOT));
        eq("false false",tv.get("pro") + " " + tv.get("companion_pro"),"license removed");
        pass("companion Pro: older licenses and the signed claim reach the phone, a TV-only license does not");
    }

    @SuppressWarnings("unchecked")
    private static void phoneControlsContract(File dir) throws IOException {
        Map<String,Object> fixture = Json.parse(java.nio.file.Files.readString(new File(dir, "phone_controls_r1.json").toPath()));
        eq(java.util.Set.of("v", "cases", "responses", "http"), fixture.keySet(), "closed phone controls fixture");
        eq(1.0, fixture.get("v"), "fixture version");
        byte[] pubKey;
        String tvProToken, completeToken;
        try {
            java.security.KeyPairGenerator pairs = java.security.KeyPairGenerator.getInstance("EC");
            pairs.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
            java.security.KeyPair pair = pairs.generateKeyPair();
            pubKey = pair.getPublic().getEncoded();
            long cutoff = LicenseToken.COMPANION_GRANDFATHER_CUTOFF;
            tvProToken = PureTest.signTestLicense(pair.getPrivate(),
                    fields("v", 1, "tier", "pro", "id", "ord_tv_pro", "iat", cutoff, "companion", false));
            completeToken = PureTest.signTestLicense(pair.getPrivate(),
                    fields("v", 1, "tier", "pro", "id", "ord_complete", "iat", cutoff, "companion", true));
        } catch (Exception e) { throw new AssertionError(e); }

        List<Map<String,Object>> cases = (List<Map<String,Object>>)fixture.get("cases");
        int liveCases = 0, legacyCases = 0;
        for (Map<String,Object> row : cases) {
            eq(java.util.Set.of("label", "role", "pro", "companion_pro", "reply_limit", "flags", "can_control"),
                    row.keySet(), "closed case " + row.get("label"));
            String label = (String)row.get("label");
            Map<String,Object> flags = (Map<String,Object>)row.get("flags");
            check(java.util.Set.of("viewing_v1", "panels_v1", "tours_v1").containsAll(flags.keySet()), "known flags " + label);
            if (label.startsWith("legacy_")) {
                check(flags.isEmpty() && Boolean.FALSE.equals(row.get("can_control")), "legacy omits flags " + label);
                legacyCases++;
            } else {
                check(label.startsWith("current_") || label.startsWith("existing_"), "baseline label " + label);
                new CompanionTest().phoneControlCase(row, pubKey, tvProToken, completeToken);
                liveCases++;
            }
        }
        check(liveCases >= 12 && legacyCases >= 2, "covered live and legacy cases");
        new CompanionTest().phoneControlHttp(fixture, pubKey, tvProToken);
        pass("shared R1 phone controls contract: " + liveCases + " live cases, " + legacyCases + " legacy cases, HTTP trace and response snapshots");
    }

    @SuppressWarnings("unchecked")
    private void phoneControlCase(Map<String,Object> row, byte[] pubKey, String tvProToken, String completeToken) throws IOException {
        String label = (String)row.get("label");
        String role = (String)row.get("role");
        boolean pro = Boolean.TRUE.equals(row.get("pro"));
        boolean companionPro = Boolean.TRUE.equals(row.get("companion_pro"));
        boolean canControl = Boolean.TRUE.equals(row.get("can_control"));
        int replyLimit = ((Number)row.get("reply_limit")).intValue();
        Map<String,Object> flags = (Map<String,Object>)row.get("flags");

        FreePolicy policy = label.startsWith("existing_") ? FreePolicy.EXISTING : FreePolicy.CURRENT;
        Entitlements access = new Entitlements(null, pubKey, policy);
        f.settings.setEntitlements(access);
        f.chips.setEntitlements(access);
        f.api = new Api(f, f.auth, f.events, f.settings, (r, p) -> {}, "device", "Fixture", "0.10.4",
                f.cards, f.chips, f.images, f.requestIds, access);
        String admin = f.issue("Home Assistant");
        if (pro) ok(call(admin, "POST", "/v1/license", "token", companionPro ? completeToken : tvProToken));

        String phone = pair(role);
        Map<String,Object> meta = ok(call(phone, "GET", ROOT));
        eq(role, meta.get("role"), label + " role");
        eq(pro, meta.get("pro"), label + " pro");
        eq(companionPro, meta.get("companion_pro"), label + " companion_pro");
        eq(replyLimit, ((Number)meta.get("reply_limit")).intValue(), label + " reply_limit");
        eq("manager".equals(role), meta.get("manager_v1"), label + " manager_v1");
        check(!meta.containsKey("allowances_v1"), label + " omits allowances_v1");
        for (String flag : List.of("viewing_v1", "panels_v1", "tours_v1")) {
            if (flags.containsKey(flag)) eq(flags.get(flag), meta.get(flag), label + " " + flag);
            else check(!meta.containsKey(flag), label + " omits " + flag);
        }

        Reply modeSwitch = call(phone, "PUT", "/v1/viewing", "selection", "cinema", "revision", 0);
        if (!"manager".equals(role)) {
            error(modeSwitch, 403, "access denied");
            error(call(phone, "GET", "/v1/viewing"), 403, "access denied");
            error(call(phone, "GET", "/v1/panels"), 403, "access denied");
            error(call(phone, "POST", "/v1/panels/select", "id", "movie", "revision", 0), 403, "access denied");
            error(call(phone, "GET", "/v1/tours"), 403, "access denied");
            error(call(phone, "POST", "/v1/tours/run", "id", "patrol", "action", "start"), 403, "access denied");
        } else if (!canControl) {
            eq(402, modeSwitch.code, label + " free manager cannot switch mode");
            ok(call(phone, "GET", "/v1/viewing"));
            ok(call(phone, "GET", "/v1/panels"));
            ok(call(phone, "GET", "/v1/tours"));
        } else {
            Map<String,Object> switched = ok(modeSwitch);
            eq("cinema", switched.get("mode"), label + " switched mode");
            eq(1.0, switched.get("revision"), label + " switched revision");
        }
    }

    @SuppressWarnings("unchecked")
    private void phoneControlHttp(Map<String,Object> fixture, byte[] pubKey, String tvProToken) throws IOException {
        Entitlements access = new Entitlements(null, pubKey, FreePolicy.CURRENT);
        f.settings.setEntitlements(access);
        f.chips.setEntitlements(access);
        f.api = new Api(f, f.auth, f.events, f.settings, (r, p) -> {}, "device", "Fixture", "0.10.4",
                f.cards, f.chips, f.images, f.requestIds, access);
        String admin = f.issue("Home Assistant");
        ok(call(admin, "POST", "/v1/license", "token", tvProToken));
        String manager = pair("manager"), household = pair("household"), sender = pair("sender");
        for (int i = 1; i <= 3; i++) {
            f.cameraProfiles.put("cam" + i, fields("name", "Camera " + i, "url", "rtsp://camera.invalid/cam" + i));
        }

        Map<String,String> actors = new LinkedHashMap<>();
        actors.put("admin", admin);
        actors.put("manager", manager);
        actors.put("household", household);
        actors.put("sender", sender);
        actors.put("anonymous", null);

        Map<String,Map<String,Object>> responses = (Map<String,Map<String,Object>>)fixture.get("responses");
        java.util.Set<String> seenSnapshots = new java.util.HashSet<>();
        String requestId = "";
        int index = 0;

        for (Map<String,Object> step : (List<Map<String,Object>>)fixture.get("http")) {
            String label = "phone controls step " + (index++) + " " + step;
            if (step.containsKey("ms")) {
                f.now += ((Number)step.get("ms")).longValue();
                f.cards.tick();
                continue;
            }
            if (step.containsKey("pro")) {
                if (Boolean.TRUE.equals(step.get("pro"))) ok(call(admin, "POST", "/v1/license", "token", tvProToken));
                else ok(call(admin, "DELETE", "/v1/license"));
                f.cards.tick();
                continue;
            }
            if (step.containsKey("private_event")) {
                String event = (String)step.get("private_event");
                check(requestId.matches("[0-9a-f]{32}"), label + " opaque request_id");
                String adminFeed = Json.stringify(f.events.await(0, 0, f.auth.authorize("Bearer " + admin)));
                String managerFeed = Json.stringify(f.events.await(0, 0, f.auth.authorize("Bearer " + manager)));
                String publicFeed = Json.stringify(f.since(0));
                check(adminFeed.contains(event) && adminFeed.contains(requestId), label + " delivered to publisher");
                check(!managerFeed.contains(event) && !managerFeed.contains(requestId), label + " withheld from requester");
                check(!publicFeed.contains(event) && !publicFeed.contains(requestId), label + " withheld from public");
                continue;
            }
            String method = (String)step.get("method");
            String path = "/v1/" + step.get("path");
            String actor = (String)step.get("actor");
            check(actors.containsKey(actor), label + " known actor");
            String token = actors.get(actor);
            String body = step.containsKey("body") ? Json.stringify(step.get("body")).replace("$request", requestId) : "";
            Reply res = f.request(method, path, token == null ? "" : bearer(token), body);
            int wantStatus = ((Number)step.get("status")).intValue();
            eq(wantStatus, res.code, label + " body=" + res.body);
            check(!res.body.contains("rtsp://") && !res.body.contains("camera.invalid"), label + " no source leak");
            Map<String,Object> received = Json.parse(res.body);
            if (received.get("request_id") instanceof String) requestId = (String)received.get("request_id");
            if (step.containsKey("expect")) {
                Map<String,Object> expect = (Map<String,Object>)step.get("expect");
                for (Map.Entry<String,Object> e : expect.entrySet())
                    eq(e.getValue(), received.get(e.getKey()), label + " " + e.getKey());
            }
            if (step.containsKey("absent")) {
                for (Object absentKey : (List<?>)step.get("absent"))
                    check(!received.containsKey(absentKey), label + " omits " + absentKey);
            }
            if (step.containsKey("snapshot")) {
                String snapKey = (String)step.get("snapshot");
                Map<String,Object> snap = responses.get(snapKey);
                check(snap != null, label + " known snapshot " + snapKey);
                eq(snap.keySet(), received.keySet(), label + " snapshot keys " + snapKey);
                for (Map.Entry<String,Object> e : snap.entrySet()) {
                    String k = e.getKey();
                    if ("context_epoch".equals(k) || "request_id".equals(k)) {
                        check(e.getValue() instanceof String && ((String)e.getValue()).matches("[0-9a-f]{32}"),
                                label + " fixture hex " + k);
                        check(received.get(k) instanceof String && ((String)received.get(k)).matches("[0-9a-f]{32}"),
                                label + " live hex " + k);
                    } else if ("presets".equals(k) && snapKey.startsWith("viewing")) {
                        List<Map<String,Object>> expectedPresets = new ArrayList<>();
                        for (Object item : (List<?>) e.getValue()) {
                            Map<String,Object> copy = new LinkedHashMap<>((Map<String,Object>) item);
                            if (!copy.containsKey("allow_audio")) {
                                copy.put("allow_audio", ViewingPolicy.defaultAllowAudio((String) copy.get("id")));
                            }
                            expectedPresets.add(copy);
                        }
                        eq(expectedPresets, received.get(k), label + " snapshot " + snapKey + "." + k);
                    } else {
                        eq(e.getValue(), received.get(k), label + " snapshot " + snapKey + "." + k);
                    }
                }
                seenSnapshots.add(snapKey);
            }
        }
        eq(responses.keySet(), seenSnapshots, "every fixture response snapshot matched live output");
    }

    // ---- QR pairing ----

    private void pairingUri() throws IOException {
        String digest = "0123456789ABCDEFfedcba98765432100123456789abcdeffedcba9876543210";
        eq("herald://pair?h=192.0.2.10&p=7979&f=0123456789abcdef&r=sender&c=012345",
                PairingUri.format("192.0.2.10",7979,digest,Auth.Role.SENDER,"012345"),"documented form");
        for (Auth.Role role : List.of(Auth.Role.SENDER,Auth.Role.HOUSEHOLD,Auth.Role.MANAGER)) {
            String uri = PairingUri.format("198.51.100.200",65535,digest,role,"000007");
            PairingUri read = PairingUri.parse(uri);
            eq("198.51.100.200",read.host,"host");
            eq(65535,read.port,"port");
            eq("0123456789abcdef",read.fingerprint,"lowercase fingerprint prefix");
            eq(role,read.role,"role");
            eq("000007",read.code,"leading zeros kept");
            eq(uri,read.toString(),"round trip");
            QrCode qr = QrCode.encodeText(uri);
            eq(5,qr.version,"fits the size the pairing window plans for");
            eq(37,qr.size,"modules");
        }
        eq(Auth.Role.MANAGER,PairingUri.parse("herald://pair?c=123456&r=manager&f=0123456789abcdef&p=1024&h=10.0.0.2").role,"any order");

        // The QR code never offers full access, and a missing part leaves only the six digits.
        illegal(() -> PairingUri.format("192.0.2.10",7979,digest,Auth.Role.ADMIN,"123456"),"full access");
        eq(null,PairingUri.offer("192.0.2.10",7979,digest,Auth.Role.ADMIN,"123456"),"no full-access QR");
        eq(null,PairingUri.offer(null,7979,digest,Auth.Role.SENDER,"123456"),"no LAN address");
        eq(null,PairingUri.offer("192.0.2.10",7979,"",Auth.Role.SENDER,"123456"),"no certificate yet");
        eq(null,PairingUri.offer("192.0.2.10",7979,digest,Auth.Role.SENDER,null),"no code");
        eq(null,PairingUri.offer("192.0.2.10",80,digest,Auth.Role.SENDER,"123456"),"a port this TV can't use");
        check(PairingUri.offer("192.0.2.10",7979,digest,Auth.Role.MANAGER,"123456").endsWith("&r=manager&c=123456"),"manager offered");

        String good = "herald://pair?h=192.0.2.10&p=7979&f=0123456789abcdef&r=sender&c=012345";
        PairingUri.parse(good);
        for (String[] change : new String[][] { {"herald:","https:"},{"herald:","HERALD:"},{"pair?","pair/?"},{"pair?","other?"},
                {"192.0.2.10","tv.example"},{"192.0.2.10","192.0.2"},{"192.0.2.10","192.0.2.256"},{"192.0.2.10","192.0.02.10"},
                {"192.0.2.10","0.0.0.0"},{"192.0.2.10","127.0.0.1"},{"192.0.2.10","169.254.1.1"},{"192.0.2.10","224.0.0.251"},
                {"192.0.2.10","255.255.255.255"},{"192.0.2.10","[fe80::1]"},{"192.0.2.10","192.0.2.10@evil"},{"192.0.2.10",""},
                {"7979","0"},{"7979","443"},{"7979","65536"},{"7979","07979"},{"7979","+7979"},{"7979",""},
                {"0123456789abcdef","0123456789ABCDEF"},{"0123456789abcdef","0123456789abcde"},{"0123456789abcdef","0123456789abcdef0"},
                {"sender","admin"},{"sender","Sender"},{"sender","owner"},{"sender",""},
                {"012345","12345"},{"012345","0123456"},{"012345","01234x"},{"012345","012345 "},{"012345","012345#x"},
                {"&c=012345",""},{"&c=012345","&c=012345&c=012345"},{"&c=012345","&c=012345&x=1"},{"&c=012345","&c=012345&"},
                {"&c=","&code="},{"h=","H="} }) {
            String bad = good.replace(change[0],change[1]);
            check(!bad.equals(good),"changed " + change[1]);
            illegal(() -> PairingUri.parse(bad),bad);
        }
        illegal(() -> PairingUri.parse(null),"nothing scanned");
        illegal(() -> PairingUri.parse(""),"empty");

        eq("192.0.2.7",PairingUri.lanHost(List.of(InetAddress.getByName("fe80::1"),InetAddress.getByName("2001:db8::5"),
                InetAddress.getByName("169.254.3.4"),InetAddress.getByName("127.0.0.1"),InetAddress.getByName("192.0.2.7"),
                InetAddress.getByName("192.0.2.8"))),"first reachable IPv4 address");
        eq(null,PairingUri.lanHost(List.of(InetAddress.getByName("2001:db8::5"))),"IPv6 only");
        eq(null,PairingUri.lanHost(List.of()),"offline");

        // Scanning gives the phone everything pair/finish needs, for the certificate it already sees.
        ok(call(null,"POST","/v1/pair/start","client","Scanner","role","manager"));
        PairingUri scanned = PairingUri.parse(PairingUri.offer("192.0.2.10",7979,f.certSha256(),f.shownRole,f.displayed));
        check(((String)ok(call(null,"GET","/v1/info")).get("cert_sha256")).startsWith(scanned.fingerprint),"same TV");
        error(call(null,"POST","/v1/pair/finish","client","Scanner","role","sender","code",scanned.code),403,"wrong code");
        String token = (String)ok(call(null,"POST","/v1/pair/finish",
                "client","Scanner","role",scanned.role.key,"code",scanned.code)).get("token");
        eq("manager",ok(call(token,"GET",ROOT)).get("role"),"paired from the scan");
        error(call(null,"POST","/v1/pair/finish","client","Scanner","role","manager","code",scanned.code),404,"no pairing");
        pass("companion QR pairing: exact URI, strict parsing, LAN address choice, no full access and one use");
    }

    // ---- Manager settings ----

    private static Object wire(Object value) { return Json.parse(Json.stringify(fields("v",value))).get("v"); }

    /** PUT one group, then expect exactly those values back from a fresh GET and after a restart. */
    private void roundTrip(String token, String group, Map<String,Object> patch, String... writeOnly) throws IOException {
        Map<String,Object> reply = ok(f.settingsRequest("PUT","/v1/settings",token,fields(group,patch)));
        Map<String,Object> read = ok(call(token,"GET","/v1/settings"));
        eq(read,reply,group + " reply is the new document");
        f.restart();
        eq(read,ok(call(token,"GET","/v1/settings")),group + " persisted");
        Map<?,?> saved = (Map<?,?>)read.get(group);
        for (Map.Entry<String,Object> e : patch.entrySet()) {
            if (Arrays.asList(writeOnly).contains(e.getKey())) check(!saved.containsKey(e.getKey()),"never read back " + e.getKey());
            else eq(wire(e.getValue()),saved.get(e.getKey()),group + "." + e.getKey());
        }
        // A setting added later must be added here too.
        for (Object key : saved.keySet())
            check(patch.containsKey(key) || key.equals("password_set") || key.equals("token_set"),"covered " + group + "." + key);
    }

    private void managerSettings() throws IOException {
        String manager = pair("manager"), house = pair("household"), sender = pair("sender");
        Map<String,Object> before = ok(call(manager,"GET","/v1/settings"));
        eq(java.util.Set.of("ok","schema","revision","device","pairing","display","audio","mqtt","compat","ntfy","ancs","categories","looks"),
                before.keySet(),"every group is covered below");
        roundTrip(manager,"device",fields("name","Den TV","port",8123));
        eq(8123,f.reboundPort,"port change reaches the listener");
        eq("Den TV",ok(call(sender,"GET",ROOT)).get("name"),"new name on every phone");
        roundTrip(manager,"device",fields("name","Den TV","port",7979));
        for (boolean allowed : new boolean[]{false,true}) {
            roundTrip(manager,"pairing",fields("allowed",allowed));
            eq(allowed ? 200 : 403,call(null,"POST","/v1/pair/start","client","New","role","sender").code,"pairing switch");
        }
        roundTrip(manager,"display",fields("max_visible",6,"night_start","21:15","night_end","06:45",
                "clock_visibility","with_cards","chip_visibility","on_demand","hud_close_visibility","briefly","hud_on_card","keep",
                "clock_enabled",true,"clock_format","24h","clock_placement","bottom_left","clock_font","serif","clock_weight","bold",
                "clock_size","large","clock_stroke","thin","clock_shadow","strong","clock_pill",true,"clock_date","short",
                "clock_seconds",true,"status_edge_inset",24,"clock_color","#FFEEDD","tint_color","#112233","tint_opacity",20,
                "chip_look","classic","chip_placement","bottom_right","chip_max_visible",10,"chip_layout","column",
                "chip_layouts",fields("top","grid"),"chip_docks",fields("top","panel"),"chip_dock_titles",fields("top","Home"),
                "chip_dock_clocks",fields("top",true),"chip_dock_colors",fields("top","#334455"),"chip_dock_opacities",fields("top",80),
                "chip_dock_transitions",fields("top","fade"),"chip_grid_rows",fields("top","even"),"hud_idle_timeout",30,"dnd",true,"pixel_shift",false,"sticky_cap",600,
                "focus_while_playing",false,"video_decoder","software"));
        for (boolean chime : new boolean[]{false,true})
            roundTrip(manager,"audio",fields("volume_tv",0,"volume_speaker",100,"speaker_at_night","never","chime",chime));
        roundTrip(manager,"mqtt",fields("enabled",true,"host","broker.invalid","port",8883,"tls",true,"username","tv",
                "password","fixture-password","base_topic","home/tv","discovery",false,"discovery_prefix","ha","commands",false),"password");
        Map<String,Object> secrets = ok(call(manager,"GET",ROOT+"/secrets"));
        eq(fields("ok",true,"mqtt_password","fixture-password","ntfy_token",""),secrets,"MQTT password on request");
        ok(call(manager,"PUT","/v1/settings","mqtt",fields("password","","port",1883)));
        eq("fixture-password",ok(call(manager,"GET",ROOT+"/secrets")).get("mqtt_password"),"a blank password keeps the saved one");

        Object topic = fields("topic","door_1","label","Door","category","doorbell","look","alert","speak",true);
        roundTrip(manager,"ntfy",fields("enabled",true,"server","https://ntfy.invalid","token","tk_fixture","catch_up",600,
                "topics",List.of(topic)),"token");
        eq("tk_fixture",ok(call(manager,"GET",ROOT+"/secrets")).get("ntfy_token"),"ntfy token on request");
        check(!f.request("GET","/v1/settings",bearer(manager),"").body.contains("fixture"),"no secret in the settings document");

        Map<String,Object> listener = fields("enabled",true,"port",5055,"allowed",List.of("192.0.2.0/24","198.51.100.7"),"category","system");
        roundTrip(manager,"compat",fields("tvoverlay",listener));
        ok(call(manager,"PUT","/v1/settings","compat",fields("tvoverlay",fields("category","media"))));
        listener.put("category","media");
        eq(wire(listener),((Map<?,?>)ok(call(manager,"GET","/v1/settings")).get("compat")).get("tvoverlay"),"a nested change keeps the rest");
        roundTrip(manager,"ancs",fields("enabled",true,"mode","all_except_blocked","allow_apps",List.of("com.example.chat"),
                "blocked_apps",List.of("com.example.Game-2"),"app_categories",fields("com.example.bell","doorbell"),
                "default_category","media","skip_otp",false,"quiet_hours",false,"auto_pause_calls",true));
        roundTrip(manager,"away",fields("server","https://anywhere.invalid"));
        ok(call(manager,"PUT","/v1/settings","away",fields("server",AwayLink.DEFAULT_SERVER)));
        check(!ok(call(manager,"GET","/v1/settings")).containsKey("away"),"default away.server omits away group");

        for (String token : List.of(sender,house)) {
            error(call(token,"GET","/v1/settings"),403,"access denied");
            error(call(token,"PUT","/v1/settings","audio",fields("chime",false)),403,"access denied");
        }
        pass("companion Manager: every settings group and field round-trips through PUT, GET and a restart");
    }

    private void refused(String token, String field, String group, Map<String,Object> patch) throws IOException {
        String before = f.settingsJson;
        Reply reply = f.settingsRequest("PUT","/v1/settings",token,fields(group,patch));
        eq(400,reply.code,"refused " + group + " " + patch);
        eq(field,Json.parse(reply.body).get("field"),"names the field for " + patch);
        eq(before,f.settingsJson,"nothing saved");
    }

    private Map<String,Object> group(String token, String name) throws IOException {
        return Settings.object(ok(call(token,"GET","/v1/settings")).get(name),name);
    }

    private static List<Object> topics(int count) {
        List<Object> rows = new ArrayList<>();
        for (int i=0; i<count; i++) rows.add(fields("topic","topic"+i,"label","","category","general","look",null,"speak",false));
        return rows;
    }

    private void managerSettingsLimits() throws IOException {
        String manager = pair("manager");
        for (int n=1; n<=10; n++) {
            ok(call(manager,"PUT","/v1/settings","display",fields("chip_max_visible",n)));
            eq((double)n,group(manager,"display").get("chip_max_visible"),"chips on screen");
        }
        for (Object bad : new Object[]{0,11,-1,5.5,"5",true})
            refused(manager,"display.chip_max_visible","display",fields("chip_max_visible",bad));
        for (Object bad : new Object[]{"on",1,"true"}) refused(manager,"audio.chime","audio",fields("chime",bad));
        refused(manager,"audio.volume_tv","audio",fields("volume_tv",101));
        refused(manager,"audio.speaker_at_night","audio",fields("speaker_at_night","sometimes"));
        for (int seconds : new int[]{0,1,600}) {
            ok(call(manager,"PUT","/v1/settings","ntfy",fields("catch_up",seconds)));
            eq((double)seconds,group(manager,"ntfy").get("catch_up"),"catch-up window");
        }
        for (Object bad : new Object[]{601,-1,"60",1.5}) refused(manager,"ntfy.catch_up","ntfy",fields("catch_up",bad));
        for (int n=1; n<=4; n++) {
            ok(call(manager,"PUT","/v1/settings","ntfy",fields("topics",topics(n))));
            eq(wire(topics(n)),group(manager,"ntfy").get("topics"),n + " topics");
        }
        refused(manager,"ntfy.topics","ntfy",fields("topics",topics(5)));
        eq(4,((List<?>)group(manager,"ntfy").get("topics")).size(),"four topics kept");
        refused(manager,"ntfy.topics.1.topic","ntfy",fields("topics",List.of(topics(1).get(0),topics(1).get(0))));
        refused(manager,"ntfy.topics.0.topic","ntfy",fields("topics",List.of(fields("topic","a b"))));
        refused(manager,"ntfy.topics.0.category","ntfy",fields("topics",List.of(fields("topic","a","category","nope"))));
        ok(call(manager,"PUT","/v1/settings","ntfy",fields("topics",List.of())));
        refused(manager,"mqtt.port","mqtt",fields("port",0));
        refused(manager,"mqtt.base_topic","mqtt",fields("base_topic","two words"));
        refused(manager,"device.port","device",fields("port",1023));
        refused(manager,"device.name","device",fields("name",""));
        refused(manager,"pairing.allowed","pairing",fields("allowed","yes"));
        refused(manager,"compat.tvoverlay.port","compat",fields("tvoverlay",fields("port",7979)));
        refused(manager,"compat.tvoverlay.allowed","compat",fields("tvoverlay",fields("enabled",true,"allowed",List.of())));
        refused(manager,"compat.tvoverlay.category","compat",fields("tvoverlay",fields("category","nope")));
        refused(manager,"compat.port","compat",fields("port",5055)); // The group is nested.
        refused(manager,"audio.chimes","audio",fields("chimes",true));
        List<Object> full = new ArrayList<>(), over = new ArrayList<>();
        Map<String,Object> mapped = fields(), tooMany = fields();
        for (int i=0; i<65; i++) {
            if (i < 64) { full.add("com.example.app" + i); mapped.put("com.example.app" + i,"general"); }
            over.add("com.example.app" + i);
            tooMany.put("com.example.app" + i,"general");
        }
        String longest = "a".repeat(128);
        for (String list : List.of("allow_apps","blocked_apps")) {
            ok(call(manager,"PUT","/v1/settings","ancs",fields(list,full)));
            eq(full,group(manager,"ancs").get(list),"64 apps");
            for (Object bad : new Object[]{over,"com.example.app",List.of(""),List.of("a b"),List.of(longest + "a"),List.of(1),List.of("é"),fields()})
                refused(manager,"ancs." + list,"ancs",fields(list,bad));
            ok(call(manager,"PUT","/v1/settings","ancs",fields(list,List.of(longest))));
        }
        for (String flag : List.of("enabled","skip_otp","quiet_hours","auto_pause_calls"))
            for (Object bad : new Object[]{"true",1}) refused(manager,"ancs." + flag,"ancs",fields(flag,bad));
        for (Object bad : new Object[]{"blocklist","",true}) refused(manager,"ancs.mode","ancs",fields("mode",bad));
        for (Object bad : new Object[]{"nope","General","",7}) refused(manager,"ancs.default_category","ancs",fields("default_category",bad));
        ok(call(manager,"PUT","/v1/settings","ancs",fields("app_categories",mapped)));
        refused(manager,"ancs.app_categories","ancs",fields("app_categories",tooMany));
        refused(manager,"ancs.app_categories","ancs",fields("app_categories",fields("a b","general")));
        refused(manager,"ancs.app_categories","ancs",fields("app_categories",List.of()));
        for (Object bad : new Object[]{"nope",null,1})
            refused(manager,"ancs.app_categories.com.example.a","ancs",fields("app_categories",fields("com.example.a",bad)));
        refused(manager,"ancs.last_message","ancs",fields("last_message","hi"));
        ok(call(manager,"PUT","/v1/settings","ancs",fields("app_categories",fields("com.example.a","media"))));
        eq(fields("com.example.a","media"),group(manager,"ancs").get("app_categories"),"a new map replaces the old one");
        pass("companion Manager: settings limits name the field and save nothing");
    }

    private static Map<?,?> row(Map<String,Object> reply, String list, String id) {
        for (Object item : (List<?>)reply.get(list)) if (id.equals(((Map<?,?>)item).get("id"))) return (Map<?,?>)item;
        return null;
    }

    private void managerCategoriesAndLooks() throws IOException {
        String manager = pair("manager"), sender = pair("sender"), house = pair("household");
        String lookPath = "/v1/looks/", categoryPath = "/v1/categories/";
        String longest = "a".repeat(32);
        for (String id : List.of("porch_2","0",longest)) {
            Map<String,Object> saved = ok(call(manager,"PUT",lookPath+id,"name","Porch","style",fields("background","#1F2937","opacity",90)));
            eq(wire(fields("id",id,"name","Porch","style",fields("background","#1F2937","opacity",90),"builtin",false)),saved.get("look"),"saved Look");
            eq(saved.get("look"),row(ok(call(manager,"GET","/v1/looks")),"looks",id),"listed Look");
            check(row(ok(call(sender,"GET",ROOT)),"looks",id) != null,"offered to phones");
            ok(call(manager,"PUT",categoryPath+id,"name","Parcels","look",id,"announce",true,"style",fields("accent","#F59E0B","duration",22)));
            Map<?,?> category = row(ok(call(manager,"GET","/v1/categories")),"categories",id);
            eq("Parcels",category.get("name"),"category name");
            eq(id,category.get("look"),"category Look");
            eq(true,category.get("announce"),"category speech");
            eq(false,category.get("builtin"),"custom category");
            eq(wire(fields("accent","#F59E0B","duration",22)),category.get("style"),"category style");
            eq(fields("id",id,"name","Parcels","look",id,"builtin",false),row(ok(call(sender,"GET",ROOT)),"categories",id),"category on phones");
            ok(call(sender,"POST",CARDS,"id","parcel","title","A parcel","category",id));
            CardSpec card = f.cards.showing().get(0).spec;
            eq("#1F2937",card.style.fields.get("background"),"category Look on the card");
            eq(22,card.style.fields.get("duration"),"category duration on the card");
            // A change keeps what it leaves out.
            ok(call(manager,"PUT",categoryPath+id,"name","Post"));
            eq(id,row(ok(call(manager,"GET","/v1/categories")),"categories",id).get("look"),"kept Look");
            ok(call(manager,"DELETE",lookPath+id));
            eq("glass",row(ok(call(manager,"GET","/v1/categories")),"categories",id).get("look"),"a deleted Look falls back");
            error(call(manager,"DELETE",lookPath+id),404,"unknown look");
            ok(call(manager,"DELETE",categoryPath+id));
            error(call(manager,"DELETE",categoryPath+id),404,"unknown category");
            check(row(ok(call(manager,"GET","/v1/categories")),"categories",id) == null,"category gone");
            error(call(sender,"POST",CARDS,"id","parcel","title","A parcel","category",id),400,"bad category");
        }
        String before = f.settingsJson;
        for (String bad : List.of("porch-custom","-","Porch","porch.2","porch%202",longest+"a","é")) {
            for (String path : List.of(lookPath,categoryPath)) {
                Reply put = call(manager,"PUT",path+bad,"name","Bad");
                eq(400,put.code,"refused id " + bad);
                if (!bad.equals("é")) eq("id",Json.parse(put.body).get("field"),"names the id for " + bad);
                eq(400,call(manager,"DELETE",path+bad).code,"refused delete " + bad);
            }
        }
        for (String builtin : Look.BUILTIN_IDS) {
            error(call(manager,"PUT",lookPath+builtin,"name","Mine","style",fields("opacity",90)),409,"built-in look");
            error(call(manager,"DELETE",lookPath+builtin),409,"built-in look");
        }
        error(call(manager,"DELETE",categoryPath+"doorbell"),409,"built-in category");
        eq("category.look",Json.parse(call(manager,"PUT",categoryPath+"parcels","look","missing").body).get("field"),"unknown Look");
        eq(before,f.settingsJson,"refusals save nothing");
        ok(call(manager,"PUT",categoryPath+"doorbell","look","alert"));
        eq("alert",row(ok(call(manager,"GET","/v1/categories")),"categories","doorbell").get("look"),"built-in categories can be changed");
        for (String token : List.of(sender,house)) for (String path : List.of(lookPath+"mine",categoryPath+"mine")) {
            error(call(token,"PUT",path,"name","Mine"),403,"access denied");
            error(call(token,"DELETE",path),403,"access denied");
        }
        pass("companion Manager: Look and category create, read, change and delete, with strict ids and protected built-ins");
    }

    private void managerCameras() throws IOException {
        String manager = pair("manager"), house = pair("household");
        Map<String,String> sources = new LinkedHashMap<>();
        sources.put("url","rtsps://user:fixture@cam.invalid:8322/front");
        sources.put("whep","https://cam.invalid/whep/front");
        sources.put("mjpeg","http://cam.invalid/front.mjpg");
        sources.put("snapshot","http://cam.invalid/front.jpg");
        List<Object> expected = new ArrayList<>(), names = new ArrayList<>();
        for (Map.Entry<String,String> e : sources.entrySet()) {
            String kind = e.getKey(), id = "cam-" + kind;
            Map<String,Object> saved = ok(call(manager,"PUT",CAMERA+id,"name","Front " + kind,kind,e.getValue()));
            eq(fields("id",id,"name","Front " + kind),saved.get("camera"),"the reply repeats no source");
            expected.add(fields("id",id,"name","Front " + kind,"kind",kind,"source",e.getValue()));
            names.add(fields("id",id,"name","Front " + kind));
            eq(expected,ok(call(manager,"GET",ROOT+"/cameras")).get("cameras"),"Manager reads kind and source");
            ok(call(house,"POST",CARDS,"id","view","camera",id));
            eq(e.getValue(),f.cards.showing().get(0).spec.video.get(kind),"opens as " + kind);
        }
        eq(names,ok(call(house,"GET",ROOT)).get("cameras"),"Household reads names only");
        // Replacing a camera can change its kind.
        ok(call(manager,"PUT",CAMERA+"cam-url","name","Front","snapshot","https://cam.invalid/still"));
        eq(fields("id","cam-url","name","Front","kind","snapshot","source","https://cam.invalid/still"),
                row(ok(call(manager,"GET",ROOT+"/cameras")),"cameras","cam-url"),"replaced");
        for (Object[] bad : new Object[][] { {"name","Front"}, {"url","rtsp://cam.invalid/front"}, {},
                {"name","Front","kind","url","source","rtsp://cam.invalid/front"},
                {"name","Front","url","rtsp://cam.invalid/front","mjpeg","http://cam.invalid/front"},
                {"name","Front","whep","rtsp://cam.invalid/front"}, {"name","Front","snapshot","rtsp://cam.invalid/front"},
                {"name","Front","mjpeg",""}, {"name"," ","url","rtsp://cam.invalid/front"}, {"name","x".repeat(49),"url","rtsp://cam.invalid/front"},
                {"name","Front","url","rtsp://cam.invalid/" + "x".repeat(2048)} })
            eq(400,f.settingsRequest("PUT",CAMERA+"cam-bad",manager,fields(bad)).code,"exactly a name and one source");
        eq(400,call(manager,"PUT",CAMERA+"Front","name","Front","url","rtsp://cam.invalid/front").code,"camera id");
        eq(4,((List<?>)ok(call(manager,"GET",ROOT+"/cameras")).get("cameras")).size(),"refusals add nothing");
        for (String kind : sources.keySet()) ok(call(manager,"DELETE",CAMERA+"cam-"+kind));
        error(call(manager,"DELETE",CAMERA+"cam-url"),404,"unknown camera");
        eq(List.of(),ok(call(manager,"GET",ROOT+"/cameras")).get("cameras"),"all removed");
        eq(List.of(),ok(call(house,"GET",ROOT)).get("cameras"),"gone from phones");
        error(call(house,"POST",CARDS,"id","view","camera","cam-whep"),404,"unknown camera");
        pass("companion Manager: two-field camera PUT for url, whep, mjpeg and snapshot, readback, replace and delete");
    }
}
