package games.brennan.discordpresence.config;

import java.util.function.BooleanSupplier;

/**
 * Whether this machine may use the network, in one place, with the two seams a bundling mod needs for
 * multiplayer:
 *
 * <ul>
 *   <li><b>A dedicated server's own answer.</b> There is nobody to show the consent card to, so the
 *       operator's setting stands in for it. The bundler registers where to read it
 *       ({@link #setDedicatedGate}); with none registered a dedicated server is allowed, as it always
 *       was.</li>
 *   <li><b>A client's answer for the server it is on.</b> Joining a server is agreeing to that server's
 *       internet use, without changing what the player chose for their own worlds. The bundler sets
 *       {@link #setSessionGrant} once the player has accepted and clears it on disconnect; the stored
 *       answer is never written here.</li>
 * </ul>
 *
 * <p>Plain Java with no Minecraft types, so it is unit-tested and safe on either side.</p>
 */
public final class NetworkGate {

    private static final BooleanSupplier ALWAYS = () -> true;

    private static volatile BooleanSupplier dedicatedGate = ALWAYS;
    private static volatile boolean sessionGrant;

    private NetworkGate() {}

    /** Where a dedicated server's own answer is read. Null goes back to "allowed". */
    public static void setDedicatedGate(BooleanSupplier gate) {
        dedicatedGate = gate == null ? ALWAYS : gate;
    }

    /** A dedicated server's own answer. A gate that throws counts as no. */
    public static boolean dedicatedAllowed() {
        try {
            return dedicatedGate.getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Granted for the server this client is connected to. Never stored. */
    public static void setSessionGrant(boolean granted) {
        sessionGrant = granted;
    }

    public static boolean sessionGrant() {
        return sessionGrant;
    }

    /**
     * May the machine running a server use the network: a dedicated server by its operator's setting, a
     * singleplayer or LAN host by the answer its player stored (a grant for some other server is not it).
     */
    public static boolean serverAllowed(boolean dedicated, boolean hostStoredGrant) {
        return dedicated ? dedicatedAllowed() : hostStoredGrant;
    }
}
