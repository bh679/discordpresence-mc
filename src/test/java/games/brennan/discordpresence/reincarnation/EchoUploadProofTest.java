package games.brennan.discordpresence.reincarnation;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import games.brennan.discordpresence.compat.EchoUploadHooks;
import games.brennan.discordpresence.compat.EchoUploadHooks.Proof;
import games.brennan.discordpresence.reincarnation.RelayReincarnationClient.PostPayload;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a record upload carries beyond the record itself: a proof from the host mod, asked for as each
 * request is sent and never kept, and the life's active seconds.
 */
class EchoUploadProofTest {

    private static final UUID ALEX = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final UUID STEVE = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");

    @AfterEach
    void removeHooks() {
        EchoUploadHooks.installProofSource(null);
        EchoUploadHooks.installLifeLengthSink(null);
    }

    private static PostPayload payload(UUID player) {
        return new PostPayload("SNAP", "Alex", player.toString(), 7, "https://skin", List.of("F1"), "hard");
    }

    private static JsonObject json(String body) {
        return JsonParser.parseString(body).getAsJsonObject();
    }

    // --- the body ----------------------------------------------------------

    @Test
    void withNoSourceTheBodyIsExactlyTheOldOne() {
        PostPayload p = payload(ALEX);
        assertEquals(RelayReincarnationClient.buildPostBody(p), RelayReincarnationClient.bodyToSend(p).join());
        assertFalse(json(RelayReincarnationClient.bodyToSend(p).join()).has("proof"));
        assertFalse(json(RelayReincarnationClient.bodyToSend(p).join()).has("runSec"));
    }

    @Test
    void withASourceTheBodyCarriesTheProofAndTheLength() {
        EchoUploadHooks.installProofSource(player -> CompletableFuture.completedFuture(new Proof("Alex", "pass-1")));
        JsonObject o = json(RelayReincarnationClient.bodyToSend(payload(ALEX).withRunSec(321L)).join());
        assertEquals("Alex", o.getAsJsonObject("proof").get("name").getAsString());
        assertEquals("pass-1", o.getAsJsonObject("proof").get("serverId").getAsString());
        assertEquals(321L, o.get("runSec").getAsLong());
        assertEquals("SNAP", o.get("snapshot").getAsString());
    }

    @Test
    void aZeroLengthIsSentAndANegativeOneIsNot() {
        assertEquals(0L, json(RelayReincarnationClient.buildPostBody(payload(ALEX).withRunSec(0L))).get("runSec").getAsLong());
        assertFalse(json(RelayReincarnationClient.buildPostBody(payload(ALEX).withRunSec(-5L))).has("runSec"));
    }

    @Test
    void theSourceIsAskedForTheRecordsOwnPlayer() {
        List<UUID> asked = new ArrayList<>();
        EchoUploadHooks.installProofSource(player -> {
            asked.add(player);
            return CompletableFuture.completedFuture(
                    new Proof(player.equals(ALEX) ? "Alex" : "Steve", player.equals(ALEX) ? "alex-pass" : "steve-pass"));
        });
        JsonObject a = json(RelayReincarnationClient.bodyToSend(payload(ALEX)).join());
        JsonObject s = json(RelayReincarnationClient.bodyToSend(payload(STEVE)).join());
        assertEquals("alex-pass", a.getAsJsonObject("proof").get("serverId").getAsString());
        assertEquals("steve-pass", s.getAsJsonObject("proof").get("serverId").getAsString());
        assertEquals(List.of(ALEX, STEVE), asked);
    }

    @Test
    void aRecordWithNoPlayerIsSentWithoutAsking() {
        AtomicInteger asks = new AtomicInteger();
        EchoUploadHooks.installProofSource(player -> {
            asks.incrementAndGet();
            return CompletableFuture.completedFuture(new Proof("Alex", "pass-1"));
        });
        PostPayload noPlayer = new PostPayload("SNAP", "Alex", null, 7, "", List.of());
        PostPayload badPlayer = new PostPayload("SNAP", "Alex", "not-a-uuid", 7, "", List.of());
        assertFalse(json(RelayReincarnationClient.bodyToSend(noPlayer).join()).has("proof"));
        assertFalse(json(RelayReincarnationClient.bodyToSend(badPlayer).join()).has("proof"));
        assertEquals(0, asks.get());
    }

    @Test
    void aSourceThatFailsStillSendsTheRecordWithoutAProof() {
        PostPayload p = payload(ALEX);
        String plain = RelayReincarnationClient.buildPostBody(p);

        EchoUploadHooks.installProofSource(player -> { throw new IllegalStateException("boom"); });
        assertEquals(plain, RelayReincarnationClient.bodyToSend(p).join());

        EchoUploadHooks.installProofSource(player -> null);
        assertEquals(plain, RelayReincarnationClient.bodyToSend(p).join());

        EchoUploadHooks.installProofSource(player -> CompletableFuture.completedFuture(null));
        assertEquals(plain, RelayReincarnationClient.bodyToSend(p).join());

        EchoUploadHooks.installProofSource(player -> CompletableFuture.failedFuture(new RuntimeException("x")));
        assertEquals(plain, RelayReincarnationClient.bodyToSend(p).join());

        // Badly shaped: a space could not be a proof.
        EchoUploadHooks.installProofSource(player -> CompletableFuture.completedFuture(new Proof("Alex", "has space")));
        assertEquals(plain, RelayReincarnationClient.bodyToSend(p).join());
    }

    @Test
    void theProofNeverShowsInItsOwnText() {
        assertFalse(new Proof("Alex", "pass-1").toString().contains("pass-1"));
    }

    // --- send time, not queue time ------------------------------------------

    /** A relay stand-in: records every body and answers with the next status (null = no answer). */
    private static final class FakeRelay implements Function<String, CompletableFuture<Integer>> {
        final List<String> bodies = new ArrayList<>();
        Integer status = 200;

        @Override
        public CompletableFuture<Integer> apply(String body) {
            bodies.add(body);
            return CompletableFuture.completedFuture(status);
        }
    }

    private static void drain(ReincarnationOutbox outbox, FakeRelay relay) {
        ReincarnationManager.drain(outbox, p -> RelayReincarnationClient.post(p, relay));
    }

    @Test
    void theProofIsAskedWhenSentNotWhenQueuedAndIsNeverWrittenToDisk(@TempDir Path dir) throws Exception {
        AtomicInteger asks = new AtomicInteger();
        EchoUploadHooks.installProofSource(player ->
                CompletableFuture.completedFuture(new Proof("Alex", "pass-" + asks.incrementAndGet())));
        Path file = dir.resolve("outbox.json");
        ReincarnationOutbox outbox = new ReincarnationOutbox();
        outbox.load(file);

        outbox.enqueue("k1", payload(ALEX).withRunSec(90L));
        assertEquals(0, asks.get(), "queueing must not ask for a proof");
        String onDisk = Files.readString(file, StandardCharsets.UTF_8);
        assertFalse(onDisk.contains("proof"));
        assertFalse(onDisk.contains("pass-"));

        FakeRelay relay = new FakeRelay();
        relay.status = null; // the network is off: no answer
        drain(outbox, relay);
        assertEquals(1, asks.get());
        assertEquals(1, outbox.queuedCount(), "an unsent record is kept");
        assertEquals("pass-1", json(relay.bodies.get(0)).getAsJsonObject("proof").get("serverId").getAsString());

        onDisk = Files.readString(file, StandardCharsets.UTF_8);
        assertFalse(onDisk.contains("proof"));
        assertFalse(onDisk.contains("pass-"));
    }

    @Test
    void aRecordKeptWhileOfflineGoesOutAfterARestartWithAFreshProofAndItsLength(@TempDir Path dir) {
        AtomicInteger asks = new AtomicInteger();
        EchoUploadHooks.installProofSource(player ->
                CompletableFuture.completedFuture(new Proof("Alex", "pass-" + asks.incrementAndGet())));
        Path file = dir.resolve("outbox.json");
        ReincarnationOutbox first = new ReincarnationOutbox();
        first.load(file);
        first.enqueue("k1", payload(ALEX).withRunSec(90L));

        FakeRelay relay = new FakeRelay();
        relay.status = null;
        drain(first, relay); // offline
        relay.status = 503;
        drain(first, relay); // relay down
        assertEquals(1, first.queuedCount());

        // The game restarts: a new outbox reads the same file.
        ReincarnationOutbox second = new ReincarnationOutbox();
        second.load(file);
        assertEquals(1, second.queuedCount());
        relay.status = 200;
        drain(second, relay);

        assertEquals(0, second.queuedCount());
        assertFalse(second.shouldPost("k1"), "a delivered record is never sent again");
        assertEquals(3, relay.bodies.size());
        JsonObject last = json(relay.bodies.get(2));
        assertEquals("pass-3", last.getAsJsonObject("proof").get("serverId").getAsString(), "a fresh proof each send");
        assertEquals(90L, last.get("runSec").getAsLong());

        drain(second, relay);
        assertEquals(3, relay.bodies.size());
    }

    @Test
    void aProofThatTurnsUpLaterIsUsedOnTheNextSend(@TempDir Path dir) {
        ReincarnationOutbox outbox = new ReincarnationOutbox();
        outbox.load(dir.resolve("outbox.json"));
        outbox.enqueue("k1", payload(ALEX));
        FakeRelay relay = new FakeRelay();
        relay.status = null;
        drain(outbox, relay);
        assertFalse(json(relay.bodies.get(0)).has("proof"));

        EchoUploadHooks.installProofSource(player -> CompletableFuture.completedFuture(new Proof("Alex", "late-pass")));
        relay.status = 200;
        drain(outbox, relay);
        assertEquals("late-pass", json(relay.bodies.get(1)).getAsJsonObject("proof").get("serverId").getAsString());
    }

    // --- the life's length ---------------------------------------------------

    @Test
    void aNotedLengthReachesOnlyItsOwnDeathAndPlayer(@TempDir Path dir) {
        ReincarnationOutbox outbox = new ReincarnationOutbox();
        outbox.load(dir.resolve("outbox.json"));
        outbox.noteLength("41", ALEX.toString(), 600L);
        outbox.noteLength("42", STEVE.toString(), 30L);

        assertNull(outbox.takeLength("43", ALEX.toString()));
        assertNull(outbox.takeLength("42", ALEX.toString()), "another player's length is not theirs");
        assertNull(outbox.takeLength("42", STEVE.toString()), "and is used up by the wrong ask");
        assertEquals(600L, outbox.takeLength("41", ALEX.toString()));
        assertNull(outbox.takeLength("41", ALEX.toString()), "taken once");
    }

    @Test
    void aNotedLengthSurvivesARestart(@TempDir Path dir) {
        Path file = dir.resolve("outbox.json");
        ReincarnationOutbox first = new ReincarnationOutbox();
        first.load(file);
        first.noteLength("41", ALEX.toString(), 600L);

        ReincarnationOutbox second = new ReincarnationOutbox();
        second.load(file);
        assertEquals(1, second.notedLengthCount());
        assertEquals(600L, second.takeLength("41", ALEX.toString()));
    }

    @Test
    void aLengthNotedAfterItsDeathWasQueuedIsStillSent(@TempDir Path dir) {
        ReincarnationOutbox outbox = new ReincarnationOutbox();
        outbox.load(dir.resolve("outbox.json"));
        outbox.enqueue("41", payload(ALEX));
        outbox.noteLength("41", STEVE.toString(), 5L); // not this record's player
        assertNull(outbox.queued().get("41").runSec());
        outbox.noteLength("41", ALEX.toString(), 600L);
        assertEquals(600L, outbox.queued().get("41").runSec());
        assertEquals(0, outbox.notedLengthCount());
    }

    @Test
    void notedLengthsAreBounded(@TempDir Path dir) {
        ReincarnationOutbox outbox = new ReincarnationOutbox();
        outbox.load(dir.resolve("outbox.json"));
        for (int i = 0; i < ReincarnationOutbox.MAX_LENGTHS + 25; i++) {
            outbox.noteLength("k" + i, ALEX.toString(), i);
        }
        assertEquals(ReincarnationOutbox.MAX_LENGTHS, outbox.notedLengthCount());
        assertNull(outbox.takeLength("k0", ALEX.toString()), "the oldest went first");
    }

    @Test
    void theHookHandsALengthToTheRunningQueueAndDropsItOtherwise(@TempDir Path dir) {
        EchoUploadHooks.noteLifeLength("41", ALEX, 600L); // nothing running: dropped, no error

        ReincarnationOutbox outbox = new ReincarnationOutbox();
        outbox.load(dir.resolve("outbox.json"));
        EchoUploadHooks.installLifeLengthSink((key, player, runSec) -> outbox.noteLength(key, player.toString(), runSec));
        EchoUploadHooks.noteLifeLength("41", ALEX, 600L);
        EchoUploadHooks.noteLifeLength("", ALEX, 600L);
        EchoUploadHooks.noteLifeLength("42", ALEX, -1L);
        assertEquals(1, outbox.notedLengthCount());
        assertTrue(outbox.takeLength("41", ALEX.toString()) == 600L);
    }
}
