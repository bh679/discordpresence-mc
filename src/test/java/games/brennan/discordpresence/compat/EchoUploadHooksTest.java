package games.brennan.discordpresence.compat;

import games.brennan.discordpresence.compat.EchoUploadHooks.Proof;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EchoUploadHooksTest {

    private static final UUID PLAYER = UUID.fromString("11111111-2222-3333-4444-555555555555");

    @AfterEach
    void removeHooks() {
        EchoUploadHooks.installProofSource(null);
    }

    @Test
    void noSourceMeansNoProof() {
        assertNull(EchoUploadHooks.proofFor(PLAYER).join());
        assertNull(EchoUploadHooks.proofFor(null).join());
    }

    @Test
    void aSourceThatNeverAnswersStopsWaiting() {
        CompletableFuture<Proof> never = new CompletableFuture<>();
        EchoUploadHooks.installProofSource(player -> never);
        assertNull(EchoUploadHooks.proofFor(PLAYER, 50L).join());
        assertFalse(never.isDone(), "the source's own future is left alone");
    }

    @Test
    void onlyAWellFormedProofIsUsable() {
        assertTrue(EchoUploadHooks.usable(new Proof("Alex_1", "dtv1.abc-DEF_123.sig")));
        assertFalse(EchoUploadHooks.usable(null));
        assertFalse(EchoUploadHooks.usable(new Proof(null, "x")));
        assertFalse(EchoUploadHooks.usable(new Proof("Alex", null)));
        assertFalse(EchoUploadHooks.usable(new Proof("name with space", "x")));
        assertFalse(EchoUploadHooks.usable(new Proof("Alex", "line\nbreak")));
        assertFalse(EchoUploadHooks.usable(new Proof("Alex", "")));
    }

    @Test
    void theLastInstalledSourceWins() {
        EchoUploadHooks.installProofSource(player -> CompletableFuture.completedFuture(new Proof("A", "one")));
        EchoUploadHooks.installProofSource(player -> CompletableFuture.completedFuture(new Proof("A", "two")));
        assertEquals("two", EchoUploadHooks.proofFor(PLAYER).join().serverId());
    }
}
