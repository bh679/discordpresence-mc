package games.brennan.discordpresence.config;

import net.neoforged.neoforge.common.ModConfigSpec;

import java.util.List;

/**
 * Client-scoped config for Discord Presence, stored at
 * {@code <config>/discordpresence-client.toml}.
 *
 * <p>Holds the one-time network-access consent the mod asks for on the title
 * screen. It is {@code CLIENT} scope (loaded only on the physical client), so on
 * a dedicated server {@link #isLoaded()} is {@code false} and the consent never
 * applies — dedicated servers opt in through the COMMON secrets config instead.</p>
 *
 * <p>Deliberately references only {@link ModConfigSpec} (no client-only classes),
 * so the spec is safe to register on both dists; only the title-screen handler
 * that <i>shows</i> the prompt is Dist-gated.</p>
 */
public final class DiscordPresenceClientConfig {

    /** Tri-state answer to the one-time network confirmation. */
    public enum Consent { UNSET, GRANTED, DENIED }

    public static final List<String> DEFAULT_CHAT_TAG_SUGGESTIONS = List.of("@dev", "@brennanhatton");

    public static final ModConfigSpec SPEC;
    public static final ModConfigSpec.EnumValue<Consent> NETWORK_CONSENT;
    /**
     * The consent-card version this client last answered — see
     * {@link DiscordCredentialsProvider#networkConsentVersion()}. Below the bundler's current version
     * means the card is due again, the way a terms-of-service bump re-asks.
     */
    public static final ModConfigSpec.IntValue CONSENT_VERSION;
    public static final ModConfigSpec.ConfigValue<List<? extends String>> CHAT_TAG_SUGGESTIONS;

    static {
        ModConfigSpec.Builder b = new ModConfigSpec.Builder();
        b.push("network");
        NETWORK_CONSENT = b
                .comment("Whether this client has allowed the mod to use the network for its features.",
                         "UNSET shows a one-time confirmation on the title screen; GRANTED enables the",
                         "network features in singleplayer/LAN; DENIED keeps them off. Change it anytime",
                         "here, or in-game with /chatconnect on|off (works even when cheats are off).")
                .defineEnum("networkConsent", Consent.UNSET);
        CONSENT_VERSION = b
                .comment("Which version of the consent card this client last answered. The bundling mod",
                         "raises its own version when what it asks for materially changes; until this",
                         "catches up, the card is shown again on the title screen. Answering it — either",
                         "way — brings this to the current version, so a decline is remembered rather",
                         "than re-asked every launch.")
                .defineInRange("consentVersion", 0, 0, Integer.MAX_VALUE);
        b.pop();
        b.push("chat");
        CHAT_TAG_SUGGESTIONS = b
                .comment("Chat-box autocomplete suggestions: plain tokens (e.g. \"@dev\") offered as you type,",
                         "completed with Tab like a command argument. Should match the server's gameRelayMentions",
                         "tokens so a completed tag actually pings. Empty = no chat-tag autocomplete.")
                .defineListAllowEmpty("tagSuggestions", () -> DEFAULT_CHAT_TAG_SUGGESTIONS, () -> "",
                        o -> o instanceof String);
        b.pop();
        SPEC = b.build();
    }

    private DiscordPresenceClientConfig() {}

    /** CLIENT config is only loaded on the physical client (never on a dedicated server). */
    public static boolean isLoaded() {
        return SPEC.isLoaded();
    }

    public static Consent getConsent() {
        return isLoaded() ? NETWORK_CONSENT.get() : Consent.UNSET;
    }

    /**
     * True when this client may use the network right now: the player granted it on this client, or
     * accepted it for the server they are connected to ({@link NetworkGate#setSessionGrant}).
     */
    public static boolean isGranted() {
        return isGrantedStored() || NetworkGate.sessionGrant();
    }

    /** True only when the player's own stored answer is a grant, whatever server they are on. */
    public static boolean isGrantedStored() {
        return getConsent() == Consent.GRANTED;
    }

    /** True while the one-time prompt has not yet been answered. */
    public static boolean isUnset() {
        return getConsent() == Consent.UNSET;
    }

    /** Persist the player's choice from the title-screen confirmation. No-op if not loaded. */
    /** The consent-card version this client last answered; 0 when it never has. */
    public static int getConsentVersion() {
        return isLoaded() ? CONSENT_VERSION.get() : 0;
    }

    /**
     * Whether the card is due: never answered, or answered against an older version than the bundler
     * now asks for. {@code requiredVersion} ≤ 0 means the bundler doesn't do re-consent, in which case
     * only the never-answered case shows it — exactly the original behaviour.
     */
    public static boolean isConsentDue(int requiredVersion) {
        if (isUnset()) return true;
        return requiredVersion > 0 && getConsentVersion() < requiredVersion;
    }

    /**
     * Record that this client answered the card for {@code version}. Called from the card alongside
     * {@link #setConsent}, on EVERY exit path, so a player who declines is not re-asked every launch —
     * they have answered this version, and the next bump asks again.
     */
    public static void setConsentVersion(int version) {
        if (!isLoaded() || version <= 0) return;
        if (CONSENT_VERSION.get() >= version) return;
        CONSENT_VERSION.set(version);
        CONSENT_VERSION.save();
    }

    public static void setConsent(Consent consent) {
        if (isLoaded()) {
            NETWORK_CONSENT.set(consent);
            NETWORK_CONSENT.save();
        }
    }

    /** Chat-box autocomplete tokens (e.g. {@code "@dev"}); falls back to the defaults when unloaded. */
    public static List<? extends String> getChatTagSuggestions() {
        return isLoaded() ? CHAT_TAG_SUGGESTIONS.get() : DEFAULT_CHAT_TAG_SUGGESTIONS;
    }
}
