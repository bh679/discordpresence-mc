package games.brennan.discordpresence.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NetworkGateTest {

    @AfterEach
    void reset() {
        NetworkGate.setDedicatedGate(null);
        NetworkGate.setSessionGrant(false);
    }

    @Test
    void dedicatedServerIsAllowedUntilABundlerSaysOtherwise() {
        assertTrue(NetworkGate.serverAllowed(true, false));
        NetworkGate.setDedicatedGate(() -> false);
        assertFalse(NetworkGate.serverAllowed(true, true), "the operator's no wins on a dedicated server");
        NetworkGate.setDedicatedGate(null);
        assertTrue(NetworkGate.serverAllowed(true, false));
    }

    @Test
    void aGateThatThrowsCountsAsNo() {
        NetworkGate.setDedicatedGate(() -> { throw new IllegalStateException("config not loaded"); });
        assertFalse(NetworkGate.dedicatedAllowed());
    }

    @Test
    void aHostAnswersWithItsOwnStoredAnswerOnly() {
        NetworkGate.setDedicatedGate(() -> false);
        assertTrue(NetworkGate.serverAllowed(false, true), "the dedicated gate says nothing about a host");
        assertFalse(NetworkGate.serverAllowed(false, false));
        NetworkGate.setSessionGrant(true);
        assertFalse(NetworkGate.serverAllowed(false, false), "a grant for another server is not the host's answer");
    }

    @Test
    void sessionGrantIsHeldAndCleared() {
        assertFalse(NetworkGate.sessionGrant());
        NetworkGate.setSessionGrant(true);
        assertTrue(NetworkGate.sessionGrant());
        NetworkGate.setSessionGrant(false);
        assertFalse(NetworkGate.sessionGrant());
    }
}
