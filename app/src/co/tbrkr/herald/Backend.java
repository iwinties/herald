package co.tbrkr.herald;

import java.util.Map;

/** Android operations used by the pure API and pairing state machine. */
interface Backend {
    String certSha256();
    String pinSha256();
    int tlsFailures();
    Map<String, Object> statusFields();
    EventLog events();
    boolean soundPlaying();
    void ownVideoAudio(long generation, boolean playing);
    default void ownVideoAudio(long generation, boolean playing, String audioFocus) { ownVideoAudio(generation, playing); }
    void playCardSound(String sound, int volume);
    default void playCardSound(String sound, int volume, String audioFocus) { playCardSound(sound, volume); }
    void testChime(int volume);
    boolean screenOn();
    boolean overlayAllowed();
    boolean pairingAllowed();
    default boolean pairingVisible() { return false; }
    default boolean hasHudChips() { return false; }
    /** Installed build edition: "standard", "remote_shortcut", or "play". */
    default String edition() { return "standard"; }
    /** Preferred video decoder policy from TV display settings: "auto", "hardware", or "software". */
    default String videoDecoder() { return "auto"; }
    /** Google Fonts this TV has downloaded, by file name. */
    default java.util.List<String> downloadedFonts() { return java.util.Collections.emptyList(); }
    boolean showPairingCode(String client, String code, int seconds);
    void hidePairingCode();
    void showPaired(String client);
    void persistAuth(String json);
    long clipSize(String key);                                         // -1 when not cached
    boolean putClip(String key, byte[] body);                          // false when storing failed
    Map<String,Object> announce(AnnounceSpec spec);
    Object admissionLock();
    Object checkSpeech(AnnounceSpec spec, boolean journalFull);
    void queueSpeech(Object checked, String job, CardSpec owned, long generation);
    void stop();
}
