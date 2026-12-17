package co.tbrkr.herald;

import java.util.Map;

/** One camera presentation, guarded by the board. No actions or speech on the TV. */
final class SharedReply {
    private static final long LIMIT = 90000, RESPONSE = 15000, RESULT = 3500;
    private final long until;
    private long timeout = Long.MAX_VALUE, close = Long.MAX_VALUE;
    enum Phase { CHECKING, REPLYING, HANDLED, PEER_REPLYING, PEER_ANSWERED, UNCONFIRMED }

    // Snapshot the phase and unmodified HA area together under the board lock.
    static final class Label {
        final Phase phase;
        final String room;
        Label(Phase phase, String room) { this.phase = phase; this.room = room; }
    }

    private Label label;
    private boolean claimed, peer;

    SharedReply(long accepted) { until = accepted + LIMIT; }

    static String session(Map<String,Object> doc) {
        if (!doc.containsKey("reply_session")) return null;
        Object key = doc.get("reply_session");
        if (!CardSpec.key(doc.get("id")) || !doc.containsKey("video")
                || !(key instanceof String) || !((String) key).matches("r_[0-9a-f]{32}"))
            throw CardSpec.bad("reply_session");
        return (String) key;
    }

    static final class Update {
        final String id, session, phase, receipt, room;
        Update(Map<String,Object> doc) {
            if (!CardSpec.key(doc.get("id")) || !(doc.get("reply_session") instanceof String)
                    || !doc.get("reply_session").toString().matches("r_[0-9a-f]{32}")
                    || !(doc.get("phase") instanceof String) || doc.size() != 4)
                throw CardSpec.bad("reply");
            id = (String) doc.get("id");
            session = (String) doc.get("reply_session");
            phase = (String) doc.get("phase");
            if (doc.get("receipt") instanceof String && !"pending".equals(phase)) {
                receipt = (String) doc.get("receipt");
                room = null;
                if (!receipt.matches("h_[0-9a-f]{32}")) throw CardSpec.bad("receipt");
            } else if (doc.get("room") instanceof String && !"claim".equals(phase)) {
                receipt = null;
                room = (String) doc.get("room");
                if (room.length() > 32 || room.trim().isEmpty() ||
                        room.codePoints().anyMatch(cp -> Character.isISOControl(cp) ||
                                Character.getType(cp) == Character.FORMAT || cp == 0x2028 || cp == 0x2029))
                    throw CardSpec.bad("room");
            } else throw CardSpec.bad("reply");
            if (!phase.matches("claim|pending|confirmed")) throw CardSpec.bad("phase");
        }
    }

    Label label() { return label; }
    boolean busy() { return label != null; }

    void pressed(long now) {
        label = new Label(Phase.CHECKING, null);
        timeout = now + RESPONSE;
    }

    boolean apply(Update update, String current, long now) {
        if (now >= until || now >= timeout || close != Long.MAX_VALUE) return false;
        if (update.receipt != null) {
            if (peer || !update.receipt.equals(current) || label == null) return false;
            if ("claim".equals(update.phase)) {
                if (claimed) return false;
                claimed = true;
                label = new Label(Phase.REPLYING, null);
                return true;
            }
            if (!claimed) return false;
            label = new Label(Phase.HANDLED, null);
        } else {
            if (claimed) return false;
            if ("pending".equals(update.phase)) {
                if (peer) return false;
                peer = true;
                timeout = Math.min(timeout, now + RESPONSE);
                label = new Label(Phase.PEER_REPLYING, update.room);
                return true;
            }
            // Confirmation can arrive first if the optional progress message got lost.
            label = new Label(Phase.PEER_ANSWERED, update.room);
        }
        close = now + RESULT;
        return true;
    }

    boolean expired(long now) { return now >= close || !busy() && now >= until; }

    boolean timedOut(long now) {
        if (close != Long.MAX_VALUE || !busy() || now < Math.min(until, timeout)) return false;
        label = new Label(Phase.UNCONFIRMED, null);
        close = now + RESULT;
        return true;
    }
}
