package games.brennan.discordpresence.reincarnation;

import com.mojang.logging.LogUtils;
import games.brennan.discordpresence.compat.EchoUploadHooks;
import games.brennan.discordpresence.config.DiscordPresenceConfig;
import games.brennan.discordpresence.discord.DiscordHttp;
import games.brennan.discordpresence.reincarnation.RelayReincarnationClient.PostPayload;
import games.brennan.discordpresence.reincarnation.RelayReincarnationClient.RelayRecord;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLPaths;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Coordinates the cross-world reincarnation bridge between PlayerMob's {@code ReincarnationSource}
 * seam and the relay's reincarnation pool. Owned by {@code DiscordService}; started on server start
 * and stopped on server stop.
 *
 * <p><b>Outbound</b> (export local deaths): a periodic tick reads PlayerMob's death log on the server
 * thread ({@link PlayerMobSeam#recentDeaths}), then off-thread filters to PlayerMob's own deaths,
 * skips ones already sent ({@link ReincarnationOutbox}), and POSTs each new one to the relay.</p>
 *
 * <p><b>Inbound</b> (import remote echoes): the same tick (re)fetches a small band of remote lives for
 * each nearby player and caches them ({@link ReincarnationCache}) as pre-built seam records, so the
 * {@link #candidates} callback — invoked on the server thread during entity spawn — answers
 * synchronously from cache with no I/O.</p>
 *
 * <p>The bridge only runs in relay-mode with PlayerMob present and the network permitted; otherwise it
 * logs why it stayed inert and does nothing. Everything is best-effort and never throws into gameplay.</p>
 */
public final class ReincarnationManager {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final String PLAYERMOB_MOD_ID = "playermob";
    private static final String PLAYERMOB_SOURCE_ID = "playermob";
    /** Our own source id for lives imported from the relay (keys the seam's "already met" de-dup). */
    private static final String DP_SOURCE_ID = "discordpresence";
    private static final String OUTBOX_FILE = "discordpresence-reincarnation.json";

    private static final long INTERVAL_SECONDS = 60;
    private static final int OUTBOUND_LIMIT = 50;          // recentDeaths scrape window (≪ outbox cap)
    private static final int INBOUND_RADIUS = 30;          // matches the relay/PlayerMob carriage band
    /**
     * Remote lives fetched per band. Matches PlayerMob's {@code MAX_CANDIDATES_PER_BAND} (20) and stays under
     * the relay's {@code MAX_LIMIT} (50). PlayerMob drops lives the player already met this life before it
     * trims to its cap (the relay already filters Free Play provenance), so a band of only 5 ran dry on
     * quiet stretches. 20 snapshots is
     * a few tens of KB, re-shipped only when the band's etag changes.
     */
    static final int INBOUND_LIMIT = 20;
    private static final long REFRESH_COOLDOWN_MILLIS = 30_000;
    private static final int BAND_DRIFT = INBOUND_RADIUS / 2; // re-fetch before the player leaves the band

    private final ReincarnationCache cache = new ReincarnationCache();
    private final ReincarnationOutbox outbox = new ReincarnationOutbox();

    private volatile PlayerMobSeam seam;
    private volatile boolean registered;
    private volatile MinecraftServer server;
    private volatile ScheduledFuture<?> task;

    /**
     * Start the bridge for {@code server} if it's enabled, PlayerMob is loaded, DP is in relay-mode, and
     * the network is permitted ({@code networkAllowed} — the same gate {@code DiscordService} uses).
     * Registers the source once per process and (re)starts the periodic tick. Logs why it stayed inert
     * otherwise. Safe to call on every server start.
     */
    public void start(MinecraftServer startedServer, boolean networkAllowed) {
        this.server = startedServer;
        boolean bridgeEnabled = DiscordPresenceConfig.isReincarnationBridgeEnabled();
        boolean playerMobLoaded = ModList.get().isLoaded(PLAYERMOB_MOD_ID);
        boolean relayMode = DiscordPresenceConfig.isRelayMode();
        if (!shouldBridge(bridgeEnabled, playerMobLoaded, relayMode, networkAllowed)) {
            LOGGER.info("Discord Presence: cross-world reincarnation inert ({}).",
                    inertReason(bridgeEnabled, playerMobLoaded, relayMode, networkAllowed));
            return;
        }
        if (seam == null) {
            seam = new PlayerMobSeam();
        }
        if (!seam.available()) {
            LOGGER.info("Discord Presence: cross-world reincarnation inert (PlayerMob seam unavailable).");
            return;
        }
        if (!registered) {
            if (!seam.registerSource(this::candidates)) {
                LOGGER.warn("Discord Presence: cross-world reincarnation inert (source registration failed).");
                return;
            }
            registered = true;
        }
        outbox.load(FMLPaths.CONFIGDIR.get().resolve(OUTBOX_FILE));
        EchoUploadHooks.installLifeLengthSink(
                (key, player, runSec) -> outbox.noteLength(key, player.toString(), runSec));
        task = DiscordHttp.SCHEDULER.scheduleAtFixedRate(
                this::tick, INTERVAL_SECONDS, INTERVAL_SECONDS, TimeUnit.SECONDS);
        LOGGER.info("Discord Presence: cross-world reincarnation active (relay pool, polling every {}s).",
                INTERVAL_SECONDS);
    }

    /** Stop the periodic tick and drop the inbound cache (the source stays registered; the outbox is on disk). */
    public void stop() {
        ScheduledFuture<?> t = task;
        task = null;
        if (t != null) {
            t.cancel(false);
        }
        cache.clear();
        server = null;
    }

    /** All four gates must hold for the bridge to run. Pure → unit-tested. */
    static boolean shouldBridge(boolean bridgeEnabled, boolean playerMobLoaded, boolean relayMode,
                                boolean networkAllowed) {
        return bridgeEnabled && playerMobLoaded && relayMode && networkAllowed;
    }

    // --- debug / test helpers (the /dpreincarnation command) -----------------

    /** One-line diagnostic of the bridge + cache/outbox state. */
    public String debugStatus() {
        PlayerMobSeam s = seam;
        return "active=" + (task != null)
                + ", relayMode=" + DiscordPresenceConfig.isRelayMode()
                + ", playermob=" + ModList.get().isLoaded(PLAYERMOB_MOD_ID)
                + ", seam=" + (s != null && s.available())
                + ", cachedBands=" + cache.cachedOwnerCount()
                + ", outboxDelivered=" + outbox.deliveredCount()
                + ", outboxQueued=" + outbox.queuedCount();
    }

    /**
     * Force an immediate outbound scrape+POST of PlayerMob's recent deaths, bypassing the 60s tick.
     * Returns {@code false} when the bridge can't reach the relay (not active / not relay-mode).
     */
    public boolean debugForcePost() {
        MinecraftServer srv = server;
        PlayerMobSeam s = seam;
        String base = DiscordPresenceConfig.getRelayBaseUrl();
        if (srv == null || s == null || !s.available() || base.isBlank()) {
            return false;
        }
        outboundTick(srv, base);
        return true;
    }

    /**
     * Force an immediate inbound fetch for {@code owner} at {@code carriage} (or "any" when null),
     * caching the built lives and reporting the count via {@code reply} on completion. Returns
     * {@code false} when the bridge can't reach the relay.
     */
    public boolean debugForceFetch(UUID owner, Integer carriage, Consumer<String> reply) {
        PlayerMobSeam s = seam;
        String base = DiscordPresenceConfig.getRelayBaseUrl();
        if (owner == null || s == null || !s.available() || base.isBlank()) {
            return false;
        }
        int storeCarriage = carriage != null ? carriage : s.noCarriage();
        Integer carriageParam = (carriage != null && carriage == s.noCarriage()) ? null : carriage;
        cache.observe(owner, storeCarriage);
        // A forced fetch always pulls a full band (etag null) so the operator sees the actual records.
        RelayReincarnationClient.fetch(base, carriageParam, INBOUND_RADIUS, owner.toString(), INBOUND_LIMIT, null)
                .whenComplete((result, err) -> {
                    BuiltBand band = (err != null || result == null)
                            ? new BuiltBand(List.of(), List.of()) : buildRecords(s, result.records());
                    String etag = result == null ? null : result.etag();
                    cache.store(owner, storeCarriage, band.records(), etag, System.currentTimeMillis());
                    if (reply != null) {
                        // Report the drops too — a forced fetch that quietly under-counts is what hid this bug.
                        String unusable = band.dropped().isEmpty() ? ""
                                : " (" + band.dropped().size() + " unusable: " + String.join(", ", band.dropped()) + ")";
                        reply.accept("fetched " + band.records().size() + " remote life(ies) for carriage "
                                + (carriage != null ? carriage : "any") + unusable);
                    }
                });
        return true;
    }

    /** The first failing gate, for an inert-reason log line. Pure → unit-tested. */
    static String inertReason(boolean bridgeEnabled, boolean playerMobLoaded, boolean relayMode,
                              boolean networkAllowed) {
        if (!bridgeEnabled) {
            return "disabled by config";
        }
        if (!playerMobLoaded) {
            return "PlayerMob not installed";
        }
        if (!relayMode) {
            return "not in relay-mode — no cross-world pool";
        }
        if (!networkAllowed) {
            return "network not permitted";
        }
        return "active";
    }

    // --- the seam callback (server thread, synchronous, no I/O) ---------------

    /**
     * PlayerMob's {@code ReincarnationSource.candidates} delegate. Runs on the server thread during
     * entity spawn, so it only reads the cache and records where the player is (to drive prefetch).
     * Only the carriage-band path (the Dungeon-Train spawn case) is served — DP doesn't pre-fetch the
     * player/any modes — and only when there's a nearby owner to key the cache by.
     */
    List<Object> candidates(MinecraftServer ignoredServer, ReincarnationQueryData query) {
        UUID owner = query.owner();
        if (!query.isCarriage() || owner == null) {
            return List.of();
        }
        // The difficulty partition rides along: it selects which band to pre-fetch, and a band belonging
        // to a difficulty the player has since left is not offered. The Free Play provenance likewise:
        // the relay filters the band to it, and a band of the other provenance is not offered.
        cache.observe(owner, query.carriage(), query.difficulty(), query.matchFreePlay());
        return cache.candidatesFor(owner, query.difficulty(), query.matchFreePlay());
    }

    // --- the periodic tick (off the server thread) ---------------------------

    private void tick() {
        MinecraftServer srv = server;
        if (srv == null) {
            return;
        }
        String base = DiscordPresenceConfig.getRelayBaseUrl();
        if (base.isBlank()) {
            return; // relay-mode dropped mid-session — nothing to talk to
        }
        outboundTick(srv, base);
        inboundTick(base);
    }

    /**
     * Read PlayerMob's recent deaths on the server thread (the seam is server-thread-only), then hand
     * the snapshot off to the HTTP executor to filter, encode, and POST the new ones.
     */
    private void outboundTick(MinecraftServer srv, String base) {
        PlayerMobSeam s = seam;
        if (s == null) {
            return;
        }
        try {
            srv.execute(() -> {
                List<ReincarnationRecordData> recents = s.recentDeaths(srv, OUTBOUND_LIMIT);
                if (!recents.isEmpty()) {
                    DiscordHttp.EXECUTOR.execute(() -> postNewDeaths(base, s, recents));
                }
            });
        } catch (Exception e) {
            LOGGER.debug("Discord Presence: reincarnation outbound tick skipped: {}", e.toString());
        }
    }

    /**
     * Off-thread: enqueue each not-yet-seen PlayerMob death (full payload) into the durable outbox, then
     * drain the whole queue. The death key is recorded as delivered only once the relay confirms a 2xx,
     * so a failed send is retried on the next tick instead of silently dropped (at-least-once).
     */
    private void postNewDeaths(String base, PlayerMobSeam s, List<ReincarnationRecordData> recents) {
        int noCarriage = s.noCarriage();
        for (ReincarnationRecordData d : recents) {
            if (!PLAYERMOB_SOURCE_ID.equals(d.sourceId())) {
                continue; // only PlayerMob's own deaths — never re-post lives we imported (no loop)
            }
            if (!outbox.shouldPost(d.key())) {
                continue; // already delivered, or already queued from an earlier tick
            }
            String snapshot = SnapshotCodec.encode(d.snapshot());
            if (snapshot == null) {
                continue; // can't reincarnate without a snapshot — don't queue a useless record
            }
            Integer carriage = d.carriage() == noCarriage ? null : d.carriage();
            String playerId = d.playerId() != null ? d.playerId().toString() : null;
            List<String> friends = SnapshotCodec.encodeAll(d.friendSnapshots());
            outbox.enqueue(d.key(),
                    // The difficulty comes from PlayerMob's own record, not from the live level: the death
                    // may have been logged on another difficulty (or long ago, in which case it is blank and
                    // the relay files it in its legacy partition).
                    new PostPayload(snapshot, d.name(), playerId, carriage, d.skinUrl(), friends,
                            d.difficulty())
                            // The life's active seconds, when the host mod told us at death.
                            .withRunSec(outbox.takeLength(d.key(), playerId)));
        }
        drainOutbox(base);
    }

    /**
     * Retry every queued (not-yet-confirmed) death: POST it and, on a confirmed 2xx, record the dedup
     * key and drop the payload; any other outcome keeps it for the next tick. In-flight de-dup stops a
     * slow POST from being re-sent by the following tick. Best-effort; never throws.
     */
    private void drainOutbox(String base) {
        drain(outbox, payload -> RelayReincarnationClient.post(base, payload));
    }

    /** As {@link #drainOutbox} over {@code poster} (payload in, HTTP status or null out). Test seam. */
    static void drain(ReincarnationOutbox outbox, Function<PostPayload, CompletableFuture<Integer>> poster) {
        for (Map.Entry<String, PostPayload> e : outbox.queued().entrySet()) {
            String key = e.getKey();
            if (!outbox.tryBeginSend(key)) {
                continue; // a POST for this death is already in flight from a prior tick
            }
            CompletableFuture<Integer> sent;
            try {
                sent = poster.apply(e.getValue());
            } catch (RuntimeException ex) {
                sent = null;
            }
            if (sent == null) {
                outbox.endSend(key);
                continue;
            }
            sent.whenComplete((status, err) -> {
                try {
                    if (err == null && status != null && status / 100 == 2) {
                        outbox.markDelivered(key); // record the dedup key + remove the queued payload
                    }
                } finally {
                    outbox.endSend(key);
                }
            });
        }
    }

    /** (Re)fetch a band for each nearby player that needs one; cache the built records on completion. */
    private void inboundTick(String base) {
        PlayerMobSeam s = seam;
        if (s == null) {
            return;
        }
        long now = System.currentTimeMillis();
        Map<UUID, ReincarnationCache.FetchTarget> toFetch =
                cache.bandsToFetch(now, REFRESH_COOLDOWN_MILLIS, BAND_DRIFT);
        for (Map.Entry<UUID, ReincarnationCache.FetchTarget> e : toFetch.entrySet()) {
            UUID owner = e.getKey();
            int carriage = e.getValue().carriage();
            String difficulty = e.getValue().difficulty();
            Boolean freePlay = e.getValue().freePlay();
            if (!cache.tryBeginFetch(owner)) {
                continue;
            }
            Integer carriageParam = carriage == s.noCarriage() ? null : carriage;
            // Send the tag of the band we already hold: an unchanged band comes back with no snapshots.
            // Scoped to this partition — the tag of another difficulty's (or provenance's) band must never be sent.
            String etag = cache.etagFor(owner, difficulty, freePlay);
            RelayReincarnationClient.fetch(base, carriageParam, INBOUND_RADIUS, owner.toString(), INBOUND_LIMIT,
                    etag, difficulty, freePlay)
                    .whenComplete((result, err) -> {
                        try {
                            if (err == null && result != null && result.unchanged()) {
                                // Band unchanged (conditional-GET hit) — keep the decoded records, just restart
                                // the cooldown so we don't re-poll every tick. No snapshots were re-shipped.
                                cache.touch(owner, System.currentTimeMillis());
                            } else {
                                BuiltBand band = (err != null || result == null)
                                        ? new BuiltBand(List.of(), List.of())
                                        : buildRecords(s, result.records(), difficulty);
                                String newEtag = result == null ? null : result.etag();
                                // Store even an empty band so the cooldown applies (don't re-poll every tick).
                                cache.store(owner, carriage, difficulty, freePlay, band.records(), newEtag,
                                        System.currentTimeMillis());
                            }
                        } catch (Exception ex) {
                            LOGGER.debug("Discord Presence: reincarnation inbound store failed: {}", ex.toString());
                        } finally {
                            cache.endFetch(owner);
                        }
                    });
        }
    }

    /**
     * One band's worth of decoding: the lives that were built, plus the relay ids of the records that
     * were <b>not</b> — a candidate the player will never meet. A drop is best-effort by design (a bad
     * record must not break the band), but it is not free, so it is counted rather than swallowed.
     */
    record BuiltBand(List<Object> records, List<String> dropped) {}

    /** Decode each relay record and build a real seam record; drop any that fail to decode/build. */
    private BuiltBand buildRecords(PlayerMobSeam s, List<RelayRecord> records) {
        return buildRecords(s, records, null);
    }

    /**
     * As {@link #buildRecords(PlayerMobSeam, List)}, stamping {@code difficulty} on every built life.
     *
     * <p>The relay's game-facing record shape deliberately doesn't return the partition — it filtered
     * server-side, so the band it sent IS that partition. Stamping the value we asked for is therefore
     * accurate, and it is what lets PlayerMob's own partition check pass instead of discarding the band as
     * unknown-difficulty. When we asked for no partition the field stays blank, exactly as before.</p>
     */
    private BuiltBand buildRecords(PlayerMobSeam s, List<RelayRecord> records, String difficulty) {
        List<Object> out = new ArrayList<>(records.size());
        List<String> dropped = new ArrayList<>();
        for (RelayRecord r : records) {
            String id = r.id() != null ? r.id() : "";
            CompoundTag snapshot = SnapshotCodec.decode(r.snapshot(), "record " + (id.isBlank() ? "?" : id));
            if (snapshot == null) {
                dropped.add(id.isBlank() ? "?" : id);
                continue;
            }
            UUID playerId = parseUuid(r.playerId());
            int carriage = r.carriage() != null ? r.carriage() : s.noCarriage();
            List<CompoundTag> friends = SnapshotCodec.decodeAll(r.friends(), "record " + (id.isBlank() ? "?" : id));
            ReincarnationRecordData dto = new ReincarnationRecordData(
                    DP_SOURCE_ID,
                    id,
                    playerId,
                    r.name() != null ? r.name() : "",
                    carriage,
                    r.skinUrl() != null ? r.skinUrl() : "",
                    difficulty != null ? difficulty : "",
                    snapshot,
                    friends);
            Object built = s.buildRecord(dto);
            if (built != null) {
                out.add(built);
            } else {
                dropped.add(id.isBlank() ? "?" : id);
            }
        }
        if (!dropped.isEmpty()) {
            // Name the ids: the per-record warning alone can't tell you WHICH pool entry to go and fix.
            LOGGER.warn("Discord Presence: {} of {} remote life(ies) were unusable and dropped (relay record id(s): {})",
                    dropped.size(), records.size(), String.join(", ", dropped));
        }
        return new BuiltBand(List.copyOf(out), List.copyOf(dropped));
    }

    /** A UUID from the relay's playerId string, or {@code null} when blank/invalid (an unattributed life). */
    private static UUID parseUuid(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
