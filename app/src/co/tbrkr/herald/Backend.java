package co.tbrkr.herald;

import java.util.Map;

/** Android operations used by the pure API and pairing state machine. */
interface Backend {
    String certSha256();
    String pinSha256();
    int tlsFailures();
    Map<String, Object> statusFields();
    /** Bounded memory-only media and platform diagnostics (herald_diag_v1), or null when unavailable. */
    default Map<String, Object> diagnostics() { return null; }
    /** Runs a bounded offline media diagnostics self-test probe (herald_diag_v1). */
    default Map<String, Object> runDiagnosticsProbe() { throw new Api.Failure(404, "not available"); }
    /** Announcement outputs this TV can play to right now: "speaker", "tv", both or neither. */
    default java.util.List<String> availableOutputs() { return java.util.Collections.emptyList(); }
    EventLog events();
    boolean soundPlaying();
    void ownVideoAudio(long generation, boolean playing);
    default void ownVideoAudio(long generation, boolean playing, String audioFocus) { ownVideoAudio(generation, playing); }
    void playCardSound(String sound, int volume);
    default void playCardSound(String sound, int volume, String audioFocus) { playCardSound(sound, volume); }
    default void playCardSound(String sound, int volume, String audioFocus, boolean urgent) {
        playCardSound(sound, volume, audioFocus);
    }
    /** Holds audio focus (duck or pause) while a focus_while_shown card is on screen; a second hold is a no-op. */
    default void holdCardFocus(String id, String mode) {}
    /** Ends a card's focus hold, if any. */
    default void releaseCardFocus(String id) {}
    void testChime(int volume);
    boolean screenOn();
    /** This TV can turn its own screen on (screen_wake_v1). */
    default boolean canWake() { return false; }
    /** Asks for the screen. screenOn() tells whether it came on. */
    default void wake() {}
    boolean overlayAllowed();
    boolean pairingAllowed();
    default boolean pairingVisible() { return false; }
    /** Herald's own speech and chimes, never the sound of other apps. */
    default boolean audioBusy() { return false; }
    default boolean hasHudChips() { return false; }
    /** Installed build edition: "standard", "remote_shortcut", or "play". */
    default String edition() { return "standard"; }
    /** Learned remote keys and Home/Back: the Remote shortcut edition, or any edition with the Herald Remote Keys add-on. */
    default boolean remoteKeysSupported() { return "remote_shortcut".equals(edition()); }
    /** True on Android 9+ (API 28+) where ImageDecoder + AnimatedImageDrawable animate GIF image cards. */
    default boolean animatedGifSupported() { return true; }
    /** Whether this TV has a WebView to show web pages with. */
    default boolean webViewAvailable() { return true; }
    /** How many web cards have a live page at once now. */
    default int webPages() { return webViewAvailable() ? 1 : 0; }
    /** Preferred video decoder policy from TV display settings: "auto", "hardware", or "software". */
    default String videoDecoder() { return "auto"; }
    /** Google Fonts this TV has downloaded, by file name. */
    default java.util.List<String> downloadedFonts() { return java.util.Collections.emptyList(); }
    /** {revision, keys, learning, pro_required} (PLAN-20261209-remote-key-triggers T02). */
    Map<String, Object> remoteKeys();
    /** Suspend interception without changing the learned list or classic mode. */
    void pauseRemoteKeys(boolean paused);
    /** Replaces the learned key list; body is exactly {revision, keys}. Returns the new document. */
    Map<String, Object> putRemoteKeys(Map<String, Object> body);
    /** {labels: {key id: {press|hold|double: text}}}: what Home Assistant runs, for the Remote keys screen only. */
    Map<String, Object> remoteKeyLabels();
    /** Replaces every label; body is exactly {labels}. Leaves the key list and its revision alone. */
    Map<String, Object> putRemoteKeyLabels(Map<String, Object> body);
    /** Waits up to timeoutSeconds for one remote key: {ok, key_code, key_name, device, device_name}. */
    Map<String, Object> learnRemoteKey(int timeoutSeconds);
    /** True on editions where UsageStats and NotificationListener TV state are declared (remote_shortcut). */
    default boolean tvStateSupported() { return false; }
    /** Installed launchable TV apps discovered via manifest queries. */
    default java.util.List<Map<String, Object>> tvApps() { return java.util.Collections.emptyList(); }
    /** Single-slot compressed JPEG artwork for the active media session, or null. */
    default TvControl.Artwork tvArtwork() { return null; }
    /** Launch an installed app or deep link on the TV (Pro-gated by Api). */
    default Map<String, Object> tvLaunch(TvControl.LaunchRequest req) { throw new Api.Failure(404, "not available"); }
    /** Send a media, volume, or navigation command on the TV (Pro-gated by Api). */
    default Map<String, Object> tvMedia(TvControl.MediaRequest req) { throw new Api.Failure(404, "not available"); }
    boolean showPairingCode(String client, String code, int seconds, Auth.Role role);
    default CameraProfiles cameraProfiles() { throw new Api.Failure(503, "cameras unavailable"); }
    /** Finds and checks cameras on this TV's own network. */
    default CameraDiscovery cameraDiscovery() { throw new Api.Failure(503, "cameras unavailable"); }
    /** Herald's public theme gallery, for a phone that sends a short code. */
    default LookGallery lookGallery() { throw new Api.Failure(503, "not available"); }
    /** iPhone alerts over Bluetooth: radio state, connected names and recent app IDs, never alert text. */
    default Map<String, Object> ancsStatus() { throw new Api.Failure(503, "not available"); }
    void hidePairingCode();
    void showPaired(String client);
    void persistAuth(String json);                                     // in storage when it returns, else throws
    void persistAuthLater(String json);                                // in the background, never fails the caller
    long clipSize(String key);                                         // -1 when not cached
    boolean putClip(String key, byte[] body);                          // false when storing failed
    Map<String,Object> announce(AnnounceSpec spec);
    Object admissionLock();
    Object checkSpeech(AnnounceSpec spec, boolean journalFull);
    void queueSpeech(Object checked, String job, CardSpec owned, long generation);
    default void refreshViewing(ViewingPolicy policy) {}
    default void silenceForViewing() {}
    default void silenceForViewing(boolean cancelAll) { silenceForViewing(); }
    void stop();
}
