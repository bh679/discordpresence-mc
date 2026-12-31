package games.brennan.discordpresence.compat;

import com.mojang.logging.LogUtils;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Seam for a bundler mod (e.g. Dungeon Train) to add two things to a relay record upload that
 * DiscordPresence cannot know by itself: a proof that the record is about the named player, and how
 * long that life ran.
 *
 * <p>Nothing installed, or a source that gives nothing, sends the record exactly as before.</p>
 *
 * <p><b>The proof is asked for as each request is sent</b>, never when a record is queued, and is never
 * stored or logged: a record that waits on disk for the network to come back gets a fresh one.</p>
 *
 * <p><b>Threading:</b> {@link ProofSource#proofFor} runs on a network thread and must not block.
 * {@link #noteLifeLength} may be called from any thread.</p>
 */
public final class EchoUploadHooks {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** How long an upload waits for its proof before going without. */
    static final long WAIT_MS = 6_000L;

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final Pattern SERVER_ID = Pattern.compile("[A-Za-z0-9._-]{1,512}");

    /** What the relay is shown: the player's name and the proof value. Never logged. */
    public record Proof(String name, String serverId) {
        @Override
        public String toString() {
            return "Proof[hidden]";
        }
    }

    /** Gives the proof for one player, or a null (or a future of null) when there is none. */
    @FunctionalInterface
    public interface ProofSource {
        @Nullable CompletableFuture<Proof> proofFor(UUID player);
    }

    /** Takes a life's length; installed by DiscordPresence itself while its upload queue is running. */
    @FunctionalInterface
    public interface LifeLengthSink {
        void accept(String recordKey, UUID player, long runSec);
    }

    private static volatile ProofSource proofSource;
    private static volatile LifeLengthSink lifeLengthSink;

    private EchoUploadHooks() {}

    /** Install the proof source; null removes it. The last one installed wins. */
    public static void installProofSource(@Nullable ProofSource source) {
        proofSource = source;
    }

    /**
     * Tell DiscordPresence how many active seconds the life behind {@code recordKey} ran. The key is the
     * one the record source gave that death (PlayerMob's death-log id). Dropped when the upload queue is
     * not running, the key is blank or the length is negative.
     */
    public static void noteLifeLength(String recordKey, UUID player, long runSec) {
        LifeLengthSink sink = lifeLengthSink;
        if (sink == null || recordKey == null || recordKey.isBlank() || player == null || runSec < 0L) {
            return;
        }
        try {
            sink.accept(recordKey, player, runSec);
        } catch (RuntimeException e) {
            LOGGER.debug("Discord Presence: life length not kept: {}", e.getClass().getSimpleName());
        }
    }

    /** DiscordPresence-internal: where noted lengths go; null while the upload queue is stopped. */
    public static void installLifeLengthSink(@Nullable LifeLengthSink sink) {
        lifeLengthSink = sink;
    }

    /**
     * The proof to send for {@code player} right now, or null. Never throws, never completes
     * exceptionally, and completes within {@link #WAIT_MS}.
     */
    public static CompletableFuture<Proof> proofFor(@Nullable UUID player) {
        return proofFor(player, WAIT_MS);
    }

    static CompletableFuture<Proof> proofFor(@Nullable UUID player, long waitMs) {
        ProofSource source = proofSource;
        if (source == null || player == null) {
            return CompletableFuture.completedFuture(null);
        }
        try {
            CompletableFuture<Proof> asked = source.proofFor(player);
            if (asked == null) {
                return CompletableFuture.completedFuture(null);
            }
            // The limit is on our own copy: the source's future is its own to finish.
            return asked.handle((p, t) -> t == null && usable(p) ? p : null)
                    .completeOnTimeout(null, waitMs, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            LOGGER.debug("Discord Presence: upload proof skipped: {}", t.getClass().getSimpleName());
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Only a well-formed proof is sent. */
    static boolean usable(@Nullable Proof p) {
        return p != null && p.name() != null && p.serverId() != null
                && NAME.matcher(p.name()).matches() && SERVER_ID.matcher(p.serverId()).matches();
    }
}
