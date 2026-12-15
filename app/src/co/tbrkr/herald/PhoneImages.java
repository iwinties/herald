package co.tbrkr.herald;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Photos that paired phones upload for their own cards. Each is stored under a name derived from the
 * pairing, so a key from another phone finds nothing. Auth allows 16 clients, which caps the store at 64.
 */
final class PhoneImages {
    static final int LIMIT = 1048576;
    static final int PER_PHONE = 4;
    static final long LIFETIME_MS = 600_000L;

    private static final class Photo {
        final Auth.Client owner;
        final long uploaded;
        Photo(Auth.Client owner, long uploaded) { this.owner = owner; this.uploaded = uploaded; }
    }

    private final Auth auth;
    private final ImageStore store;
    private final LongSupplier elapsed;
    /** Stored name to owner, oldest first. */
    private final Map<String, Photo> photos = new LinkedHashMap<>();

    PhoneImages(Auth auth, ImageStore store) {
        this(auth, store, () -> System.nanoTime() / 1_000_000L);
    }

    PhoneImages(Auth auth, ImageStore store, LongSupplier elapsed) {
        this.auth = auth;
        this.store = store;
        this.elapsed = elapsed;
        store.clear(); // Owners and ages live in memory, so photos from an earlier run can't be used.
    }

    /** The bytes decide, not a Content-Type header. ImageStore then decodes the whole picture. */
    static boolean picture(byte[] b) {
        return starts(b, 0, 0xff, 0xd8, 0xff)
                || starts(b, 0, 0x89, 'P', 'N', 'G')
                || starts(b, 0, 'G', 'I', 'F', '8', '7', 'a') || starts(b, 0, 'G', 'I', 'F', '8', '9', 'a')
                || starts(b, 0, 'R', 'I', 'F', 'F') && starts(b, 8, 'W', 'E', 'B', 'P');
    }

    private static boolean starts(byte[] b, int at, int... magic) {
        if (b.length < at + magic.length) return false;
        for (int i = 0; i < magic.length; i++) if ((b[at + i] & 255) != magic[i]) return false;
        return true;
    }

    /** Stores one photo and returns the key this phone can put on a card. */
    synchronized String put(Auth.Client client, byte[] bytes) {
        if (bytes.length > LIMIT) throw new Api.Failure(413, "body too large");
        if (bytes.length == 0) throw new Api.Failure(400, "empty body");
        if (!picture(bytes)) throw CardSpec.bad("image");
        expire();
        String key = UUID.randomUUID().toString().replace("-", "");
        String name = client.scopedId("image", key);
        store.put(name, bytes);
        List<String> own = new ArrayList<>();
        for (Map.Entry<String, Photo> e : photos.entrySet()) if (e.getValue().owner == client) own.add(e.getKey());
        while (own.size() >= PER_PHONE) drop(own.remove(0));
        photos.put(name, new Photo(client, elapsed.getAsLong()));
        return key;
    }

    /** The stored name of this phone's photo. Another phone's key, an old one and a made-up one look the same. */
    synchronized String name(Auth.Client client, String key) {
        expire();
        String name = client.scopedId("image", key);
        if (!photos.containsKey(name)) throw new Api.Failure(404, "unknown image");
        try {
            store.size(name);
        } catch (Api.Failure cleared) { // Android may empty the cache directory.
            photos.remove(name);
            throw new Api.Failure(404, "unknown image");
        }
        return name;
    }

    /** Deletes photos that are too old or whose phone was removed. */
    synchronized void expire() {
        long now = elapsed.getAsLong();
        List<String> old = new ArrayList<>();
        for (Map.Entry<String, Photo> e : photos.entrySet())
            if (now - e.getValue().uploaded >= LIFETIME_MS || !auth.active(e.getValue().owner)) old.add(e.getKey());
        for (String name : old) drop(name);
    }

    private void drop(String name) {
        photos.remove(name);
        store.remove(name);
    }
}
