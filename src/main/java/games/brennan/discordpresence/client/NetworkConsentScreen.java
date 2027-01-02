package games.brennan.discordpresence.client;

import com.mojang.logging.LogUtils;
import games.brennan.discordpresence.config.ConsentBullet;
import games.brennan.discordpresence.config.ConsentChoice;
import games.brennan.discordpresence.config.DiscordCredentials;
import games.brennan.discordpresence.config.DiscordPresenceClientConfig;
import games.brennan.discordpresence.config.DiscordPresenceClientConfig.Consent;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * The one-time network-access confirmation, shown on the title screen the first time consent is
 * still {@code UNSET} (see {@code ClientPresenceEvents}). Replaces the old generic vanilla
 * {@code ConfirmScreen} with a small, flat, custom card that lists <i>what</i> the connection is
 * for — the bullet lines come from the bundling mod via
 * {@link DiscordCredentials#providerNetworkConsentFeatures()} (standalone DP shows a generic
 * fallback line, so DP stays generic and hard-codes no host-specific reasons).
 *
 * <p>Either button records the answer in {@link DiscordPresenceClientConfig} and returns to the
 * screen we came from. Esc does nothing ({@link #shouldCloseOnEsc()}): the card is answered only by
 * its buttons, so a bundler that reopens it (from an options screen, say) can never have a stray Esc
 * quietly withdraw a consent the player gave earlier. Client-only — never class-loaded on a dedicated
 * server.</p>
 *
 * <p>A bundling mod may customise the card through
 * {@link DiscordCredentials#providerNetworkConsentChoice()} (see {@link ConsentChoice}): it adds one
 * extra question, and may additionally replace the bullet list with a per-option one
 * ({@link ConsentChoice#optionBullets()}) and collapse the two buttons into a single confirming one
 * ({@link ConsentChoice#confirmLabel()}). Supply nothing and the card lays out exactly as it always
 * did, so standalone DP and other bundlers are unaffected.</p>
 *
 * <p><b>Note on {@code confirmLabel}.</b> With Esc disabled, a single confirming button leaves the card
 * no way to decline at all — the bundler must offer the refusal elsewhere (an options toggle). That is
 * a deliberate choice for the bundler to make and own — DP neither prevents it nor does it by default.</p>
 */
public final class NetworkConsentScreen extends Screen {

    private static final Logger LOGGER = LogUtils.getLogger();

    // Localisable text keys (English defaults live in assets/discordpresence/lang/en_us.json). The
    // feature bullets come from the bundling mod as raw Strings; only the standalone-DP fallback
    // bullet is a lang key here.
    private static final String KEY_TITLE = "discordpresence.consent.title";
    private static final String KEY_BODY = "discordpresence.consent.body";
    private static final String KEY_FEATURE_FALLBACK = "discordpresence.consent.feature_fallback";
    private static final String KEY_FOOTNOTE = "discordpresence.consent.footnote";
    private static final String KEY_ENABLE = "discordpresence.consent.enable";
    private static final String KEY_NOT_NOW = "discordpresence.consent.not_now";
    private static final String KEY_TOGGLE_ON = "discordpresence.consent.toggle_on";
    private static final String KEY_TOGGLE_OFF = "discordpresence.consent.toggle_off";

    // Flat card geometry.
    private static final int CARD_W = 300;
    private static final int PAD = 14;          // inner padding
    private static final int LINE_STEP = 12;    // font lineHeight (9) + 3 breathing room
    private static final int BULLET_GAP = 2;    // extra space between bullet blocks
    private static final int BUTTON_H = 20;
    private static final int BUTTON_GAP = 8;
    private static final int DOT_INSET = 3;     // dot x offset from inner-left
    private static final int BULLET_TEXT_INSET = 12; // bullet text x offset from inner-left
    // Switchable provider lines (ConsentBullet#isToggle) draw a small ON/OFF pill in place of the
    // marker, so their text starts further right. Pill height = font lineHeight + 2, drawn 1px above
    // the text baseline row so the two centre on each other.
    private static final int TOGGLE_W = 24;
    private static final int TOGGLE_TEXT_INSET = TOGGLE_W + 6;

    // Section gaps.
    private static final int GAP_TITLE = 9;
    private static final int GAP_BODY = 7;
    private static final int GAP_BULLETS = 10;
    private static final int GAP_FOOTNOTE = 12;
    private static final int GAP_NEG = 4;       // gap between positive bullets and the red "won't do" block
    private static final int GAP_CHOICE = 10;   // gap above the optional provider question's control
    // With a provider question present, the footnote loses the GAP_BULLETS it normally sits under (the
    // question block consumes it) and ends up flush against the option buttons. These restore the
    // breathing room above it and tighten it below, so it reads as a note on the question rather than
    // a caption on the confirm button. Both apply ONLY when a question rendered — without one the
    // footnote keeps its original spacing exactly.
    private static final int GAP_FOOTNOTE_ABOVE_CHOICE = 9;
    private static final int GAP_FOOTNOTE_BELOW_CHOICE = 7;

    // Two-column layout, used when the provider supplies per-option bullets (see initColumns): wider card,
    // the question under the title, the bullets in two columns, and the hovered line's tip in a fixed
    // strip under them instead of a floating tooltip.
    private static final int CARD_W_COLUMNS = 340;
    private static final int COLUMN_GAP = 10;
    private static final int GAP_QUESTION = 10;  // question buttons → columns
    private static final int GAP_TIP = 6;        // columns → tip strip
    private static final int TIP_LINES = 2;      // room kept for a tip that wraps in a longer language

    // Flat colours (no gradients).
    private static final int BACKDROP_DIM = 0x99000000;
    private static final int CARD_BG = 0xF01A1A1E;
    private static final int CARD_BORDER = 0xFF3A3A42;
    private static final int COLOR_TITLE = 0xFFFFFFFF;
    private static final int COLOR_BODY = 0xFFE0E0E0;
    private static final int COLOR_BULLET = 0xFFC8C8C8;
    private static final int COLOR_DOT = 0xFF6FB1FF;
    private static final int COLOR_FOOTNOTE = 0xFF808080;
    private static final int COLOR_NEG = 0xFFFF5555;    // red ✗ marker for "won't do" lines (text stays grey)
    // Selected-option fill + border. Vanilla Button has no "selected" state, and greying the chosen one
    // reads as UNAVAILABLE rather than chosen — it inverts the meaning, making the other button look
    // picked. So the selection is drawn instead, in the card's own accent blue.
    private static final int COLOR_SELECTED_BG = 0xFF3A4A63;
    private static final int COLOR_SELECTED_BORDER = COLOR_DOT;
    // ON pill reuses the selected-option look; OFF is the same shape in the card's greys.
    private static final int COLOR_TOGGLE_OFF_BG = 0xFF2A2A30;
    private static final int COLOR_TOGGLE_OFF_BORDER = 0xFF55555E;
    private static final int COLOR_TOGGLE_OFF_TEXT = 0xFFA0A0A0;

    private final Screen previousScreen;
    /** Set when the card may be backed out of without an answer; see the two-argument constructor. */
    private final Runnable onCancel;

    // Layout, computed in init() and consumed by render().
    private int panelX;
    private int panelY;
    private int panelW;
    private int panelH;
    private int centerX;
    private List<FormattedCharSequence> bodyLines = List.of();
    private List<List<FormattedCharSequence>> bulletBlocks = List.of();
    private List<List<FormattedCharSequence>> nonBulletBlocks = List.of();
    private List<FormattedCharSequence> footnoteLines = List.of();
    private int titleY;
    private int bodyY;
    private int bulletsY;
    private int nonBulletsY;
    private int footnoteY;

    /** The bundling mod's optional customisation, or {@code null} when there is none. */
    private ConsentChoice choice;
    /** Which option of {@link #choice} is currently selected; meaningless when {@code choice} is null. */
    private int choiceIndex;
    /** Set once {@link #choice}'s answer has been reported, so no exit path can report it twice. */
    private boolean choiceReported;
    private int choiceLabelY;
    /** Two-column layout in use (provider per-option bullets); see {@link #initColumns}. */
    private boolean columns;
    private int tipY;
    private int tipW;

    /**
     * One laid-out provider bullet: its wrapped lines, its marker, its hover text, and the screen rect
     * the hover is tested against. Rebuilt whenever the selected option changes, because a different
     * option can wrap to a different number of lines and therefore shift everything below it.
     */
    private record LaidOutBullet(List<FormattedCharSequence> lines, boolean on, String tooltip,
                                 int x, int y, int w, int h, int index, Consumer<Boolean> onToggle) {
        boolean hasTooltipText() {
            return tooltip != null && !tooltip.isBlank();
        }

        boolean isToggle() {
            return onToggle != null;
        }
    }

    /** Per-option bullets for the CURRENT selection; empty when the provider supplied none. */
    private List<LaidOutBullet> optionBullets = List.of();
    /** The option {@link #optionBullets} was laid out for, so render can notice a toggle and re-init. */
    private int optionBulletsFor = -1;
    /**
     * Current ON/OFF state of each switchable provider line, by bullet index, for the option it was
     * laid out for. Starts from each bullet's {@code on} and survives a resize re-init, but resets when
     * the player picks a different option: that option's bullets carry their own defaults.
     */
    private final Map<Integer, Boolean> toggleStates = new HashMap<>();
    private int toggleStatesFor = -1;

    public NetworkConsentScreen(Screen previousScreen) {
        this(previousScreen, null);
    }

    /**
     * The card for a player who opened it themselves, so they can back out: "Not now" always stands beside
     * the confirming button, and it and Esc close the card with nothing saved.
     *
     * @param onCancel told when the player backs out, before the previous screen returns; {@code null} gives
     *                 the card that must be answered
     */
    public NetworkConsentScreen(Screen previousScreen, Runnable onCancel) {
        super(Component.translatable(KEY_TITLE)); // narration title
        this.previousScreen = previousScreen;
        this.onCancel = onCancel;
    }

    @Override
    protected void init() {
        int innerWidth = CARD_W - 2 * PAD;
        int bulletTextWidth = innerWidth - BULLET_TEXT_INSET;

        // Wrap each text section to the card's inner width.
        bodyLines = font.split(Component.translatable(KEY_BODY), innerWidth);

        // Optional customisation from the bundling mod (Dungeon Train's Adult / Kid content mode).
        // Absent ⇒ every measurement below adds zero and the card is laid out byte-identically to
        // before, which is what keeps standalone DP and other bundlers untouched. Preserve a selection
        // already made this showing, so a toggle-driven re-init doesn't snap back to the default.
        ConsentChoice previous = choice;
        choice = DiscordCredentials.providerNetworkConsentChoice();
        if (choice == null) {
            choiceIndex = 0;
        } else if (previous == null) {
            choiceIndex = choice.safeDefaultIndex();
            choiceReported = false;
        } else {
            choiceIndex = Math.max(0, Math.min(choiceIndex, choice.options().size() - 1));
        }

        // The provider's own bullets for the selected option, when it supplies them, replace BOTH of
        // the card's blocks below — that is how one line's marker and wording can differ per option.
        List<ConsentBullet> supplied = choice == null ? null : choice.bulletsFor(choiceIndex);
        columns = supplied != null;
        if (columns) {
            initColumns(supplied);
            return;
        }
        if (supplied != null) {
            bulletBlocks = List.of();
            nonBulletBlocks = List.of();
        } else {
            // Provider-fed feature bullets are host content (raw Strings → literal); the standalone-DP
            // fallback is the one translatable bullet.
            List<String> providerFeatures = DiscordCredentials.providerNetworkConsentFeatures();
            List<Component> features;
            if (providerFeatures == null || providerFeatures.isEmpty()) {
                features = List.of(Component.translatable(KEY_FEATURE_FALLBACK));
            } else {
                features = new ArrayList<>(providerFeatures.size());
                for (String feature : providerFeatures) {
                    features.add(Component.literal(feature));
                }
            }
            List<List<FormattedCharSequence>> blocks = new ArrayList<>(features.size());
            for (Component feature : features) {
                blocks.add(font.split(feature, bulletTextWidth));
            }
            bulletBlocks = blocks;

            // Optional "won't do" lines, rendered with a red ✗ below the positive bullets. Empty = no
            // section, so the layout below stays identical to before when the bundler supplies none.
            List<String> nonFeatures = DiscordCredentials.providerNetworkConsentNonFeatures();
            List<List<FormattedCharSequence>> negBlocks = new ArrayList<>(nonFeatures == null ? 0 : nonFeatures.size());
            if (nonFeatures != null) {
                for (String nonFeature : nonFeatures) {
                    negBlocks.add(font.split(Component.literal(nonFeature), bulletTextWidth));
                }
            }
            nonBulletBlocks = negBlocks;
        }

        // DP's own footnote names DP's /chatconnect command, which is wrong for a bundler whose players
        // change the setting somewhere else — so a provider may replace the line wholesale.
        String providerFootnote = DiscordCredentials.providerNetworkConsentFootnote();
        footnoteLines = font.split(
                providerFootnote != null ? Component.literal(providerFootnote) : Component.translatable(KEY_FOOTNOTE),
                innerWidth);

        // Sum content heights + gaps to size the panel, then centre it.
        int bulletsH = 0;
        for (List<FormattedCharSequence> block : bulletBlocks) {
            bulletsH += block.size() * LINE_STEP + BULLET_GAP;
        }
        if (!bulletBlocks.isEmpty()) {
            bulletsH -= BULLET_GAP; // no trailing gap after the last bullet
        }
        int nonBulletsH = 0;
        for (List<FormattedCharSequence> block : nonBulletBlocks) {
            nonBulletsH += block.size() * LINE_STEP + BULLET_GAP;
        }
        if (!nonBulletBlocks.isEmpty()) {
            nonBulletsH -= BULLET_GAP; // no trailing gap after the last "won't do" line
        }
        // Provider bullets are measured from the SAME wrap the render uses, so a long line that wraps
        // to three rows grows the card instead of overflowing it.
        List<List<FormattedCharSequence>> suppliedWrapped = new ArrayList<>();
        int suppliedH = 0;
        if (supplied != null) {
            for (ConsentBullet bullet : supplied) {
                int wrapWidth = bullet.isToggle() ? innerWidth - TOGGLE_TEXT_INSET : bulletTextWidth;
                List<FormattedCharSequence> lines = font.split(Component.literal(bullet.text()), wrapWidth);
                suppliedWrapped.add(lines);
                suppliedH += lines.size() * LINE_STEP + BULLET_GAP;
            }
            if (!suppliedWrapped.isEmpty()) suppliedH -= BULLET_GAP;
        }
        // Switch states belong to the option they were shown for; a new option starts from its own
        // bullets' defaults, a resize keeps whatever the player already flipped.
        if (toggleStatesFor != choiceIndex) {
            toggleStates.clear();
            toggleStatesFor = choiceIndex;
        }

        // Label line + the cycle button under it, when a question was supplied.
        int choiceH = choice == null ? 0 : GAP_CHOICE + font.lineHeight + 2 + BUTTON_H;
        int footnoteAbove = choice == null ? 0 : GAP_FOOTNOTE_ABOVE_CHOICE;
        int footnoteBelow = choice == null ? GAP_FOOTNOTE : GAP_FOOTNOTE_BELOW_CHOICE;
        int contentH = font.lineHeight + GAP_TITLE
                + bodyLines.size() * LINE_STEP + GAP_BODY
                + bulletsH
                + (nonBulletBlocks.isEmpty() ? 0 : GAP_NEG + nonBulletsH)
                + suppliedH
                + GAP_BULLETS
                + choiceH
                + footnoteAbove
                + footnoteLines.size() * LINE_STEP + footnoteBelow
                + BUTTON_H;

        panelW = CARD_W;
        panelH = PAD + contentH + PAD;
        panelX = (width - panelW) / 2;
        panelY = Math.max(16, (height - panelH) / 2);
        centerX = panelX + panelW / 2;

        // Absolute Y of each section, walking a cursor down from the top padding.
        int cursor = panelY + PAD;
        titleY = cursor;
        cursor += font.lineHeight + GAP_TITLE;
        bodyY = cursor;
        cursor += bodyLines.size() * LINE_STEP + GAP_BODY;
        bulletsY = cursor;
        cursor += bulletsH;
        if (!nonBulletBlocks.isEmpty()) {
            cursor += GAP_NEG;
            nonBulletsY = cursor;
            cursor += nonBulletsH;
        }

        // Provider bullets occupy the same slot the card's own blocks would have; only one or the
        // other is ever non-empty. Rects are captured here so render() can hit-test hovers.
        int innerLeft = panelX + PAD;
        List<LaidOutBullet> laid = new ArrayList<>();
        if (supplied != null) {
            for (int i = 0; i < supplied.size(); i++) {
                ConsentBullet bullet = supplied.get(i);
                List<FormattedCharSequence> lines = suppliedWrapped.get(i);
                int h = lines.size() * LINE_STEP;
                boolean on = bullet.isToggle() ? toggleStates.getOrDefault(i, bullet.on()) : bullet.on();
                // A pill click rebuilds the layout, so a switch's hover text follows its new state.
                laid.add(new LaidOutBullet(lines, on, bullet.tooltipFor(on),
                        innerLeft, cursor, innerWidth, h, i, bullet.onToggle()));
                cursor += h + BULLET_GAP;
            }
            if (!laid.isEmpty()) cursor -= BULLET_GAP;
        }
        optionBullets = List.copyOf(laid);
        optionBulletsFor = choiceIndex;

        cursor += GAP_BULLETS;

        // The provider's question sits between the bullets and the footnote: after what the connection
        // does, and above the answer button that also commits it.
        if (choice != null) {
            cursor += GAP_CHOICE;
            choiceLabelY = cursor;
            cursor += font.lineHeight + 2;
            // One button PER OPTION, side by side, rather than a cycle button. A cycle button shows
            // only the current value, so the player cannot see what else is on offer without clicking
            // it — on a card answered exactly once, that hides half the decision. The SELECTED option's
            // button is deactivated: greyed and unclickable is how vanilla already reads "this is the
            // current one", and it makes the remaining button the only thing to press.
            int count = choice.options().size();
            int totalGaps = BUTTON_GAP * (count - 1);
            int optionW = (innerWidth - totalGaps) / count;
            for (int i = 0; i < count; i++) {
                // Last button absorbs the rounding remainder so the row ends flush with the card.
                int w = (i == count - 1) ? innerWidth - (optionW + BUTTON_GAP) * i : optionW;
                addRenderableWidget(new OptionButton(
                        innerLeft + (optionW + BUTTON_GAP) * i, cursor, w, BUTTON_H,
                        Component.literal(choice.options().get(i)), i));
            }
            cursor += BUTTON_H;
        }

        cursor += footnoteAbove;
        footnoteY = cursor;
        cursor += footnoteLines.size() * LINE_STEP + footnoteBelow;

        addAnswerButtons(innerLeft, cursor, innerWidth);
    }

    /**
     * The card when the provider supplies per-option bullets: title, the question and its option row, the
     * bullets in two columns (the first half of the list on the left, the rest on the right, each column
     * wrapping on its own), a strip for the hovered line's tip, then the button(s). No body line and no
     * footnote, so a seven-line list fits a small window.
     */
    private void initColumns(List<ConsentBullet> supplied) {
        panelW = Math.min(CARD_W_COLUMNS, Math.max(CARD_W, width - 16));
        int innerWidth = panelW - 2 * PAD;
        int colW = (innerWidth - COLUMN_GAP) / 2;
        bodyLines = List.of();
        bulletBlocks = List.of();
        nonBulletBlocks = List.of();
        footnoteLines = List.of();
        if (toggleStatesFor != choiceIndex) {
            toggleStates.clear();
            toggleStatesFor = choiceIndex;
        }

        int split = (supplied.size() + 1) / 2;
        List<List<FormattedCharSequence>> wrapped = new ArrayList<>(supplied.size());
        int leftH = 0;
        int rightH = 0;
        for (int i = 0; i < supplied.size(); i++) {
            ConsentBullet bullet = supplied.get(i);
            int inset = bullet.isToggle() ? TOGGLE_TEXT_INSET : BULLET_TEXT_INSET;
            List<FormattedCharSequence> lines = font.split(Component.literal(bullet.text()), colW - inset);
            wrapped.add(lines);
            int h = lines.size() * LINE_STEP + BULLET_GAP;
            if (i < split) leftH += h; else rightH += h;
        }
        int columnsH = Math.max(0, Math.max(leftH, rightH) - BULLET_GAP);
        int questionH = font.lineHeight + 2 + BUTTON_H;
        int tipH = TIP_LINES * LINE_STEP;
        int contentH = font.lineHeight + GAP_TITLE + questionH + GAP_QUESTION + columnsH
                + GAP_TIP + tipH + GAP_BULLETS + BUTTON_H;
        panelH = PAD + contentH + PAD;
        panelX = (width - panelW) / 2;
        panelY = Math.max(4, (height - panelH) / 2);
        centerX = panelX + panelW / 2;
        int innerLeft = panelX + PAD;

        int cursor = panelY + PAD;
        titleY = cursor;
        cursor += font.lineHeight + GAP_TITLE;
        choiceLabelY = cursor;
        cursor += font.lineHeight + 2;
        int count = choice.options().size();
        int optionW = (innerWidth - BUTTON_GAP * (count - 1)) / count;
        for (int i = 0; i < count; i++) {
            int w = (i == count - 1) ? innerWidth - (optionW + BUTTON_GAP) * i : optionW;
            addRenderableWidget(new OptionButton(innerLeft + (optionW + BUTTON_GAP) * i, cursor, w, BUTTON_H,
                    Component.literal(choice.options().get(i)), i));
        }
        cursor += BUTTON_H + GAP_QUESTION;

        List<LaidOutBullet> laid = new ArrayList<>();
        int leftY = cursor;
        int rightY = cursor;
        int rightX = innerLeft + colW + COLUMN_GAP;
        for (int i = 0; i < supplied.size(); i++) {
            ConsentBullet bullet = supplied.get(i);
            List<FormattedCharSequence> lines = wrapped.get(i);
            int h = lines.size() * LINE_STEP;
            boolean on = bullet.isToggle() ? toggleStates.getOrDefault(i, bullet.on()) : bullet.on();
            boolean left = i < split;
            laid.add(new LaidOutBullet(lines, on, bullet.tooltipFor(on),
                    left ? innerLeft : rightX, left ? leftY : rightY, colW, h, i, bullet.onToggle()));
            if (left) leftY += h + BULLET_GAP; else rightY += h + BULLET_GAP;
        }
        optionBullets = List.copyOf(laid);
        optionBulletsFor = choiceIndex;
        cursor += columnsH + GAP_TIP;
        tipY = cursor;
        tipW = innerWidth;
        cursor += tipH + GAP_BULLETS;

        addAnswerButtons(innerLeft, cursor, innerWidth);
    }

    /**
     * The card's bottom row: one confirming button when the bundler named one and the card must be answered,
     * otherwise a confirming button with "Not now" beside it.
     */
    private void addAnswerButtons(int x, int y, int rowW) {
        boolean named = choice != null && choice.hasConfirmLabel();
        Component confirm = named ? Component.literal(choice.confirmLabel()) : Component.translatable(KEY_ENABLE);
        boolean single = named && onCancel == null;
        int confirmW = single ? rowW : (rowW - BUTTON_GAP) / 2;
        addRenderableWidget(Button.builder(confirm, b -> answer(Consent.GRANTED))
                .bounds(x, y, confirmW, BUTTON_H)
                .build());
        if (single) return;
        addRenderableWidget(Button.builder(Component.translatable(KEY_NOT_NOW), b -> onClose())
                .bounds(x + confirmW + BUTTON_GAP, y, rowW - confirmW - BUTTON_GAP, BUTTON_H)
                .build());
    }

    /**
     * The player picked a different option. When the provider supplies per-option bullets the whole
     * card can change height — different lines, different wrapping — so the layout is rebuilt rather
     * than patched. {@link #init} preserves {@link #choiceIndex} across the rebuild.
     */
    private void onOptionPicked(int index) {
        if (index == choiceIndex) return;
        choiceIndex = index;
        // Always rebuild: even with no per-option bullets, the option buttons themselves have to swap
        // which one is deactivated, and that is decided during init().
        rebuildWidgets();
    }

    /** Persist the choice and return to whatever screen we opened over (the title screen). */
    private void answer(Consent consent) {
        reportFinalToggles();
        reportChoice();
        // Stamp the version on EVERY exit path, including Esc. A player who declines has answered this
        // version; re-asking them next launch would be nagging, not consent.
        DiscordPresenceClientConfig.setConsentVersion(DiscordCredentials.providerNetworkConsentVersion());
        DiscordPresenceClientConfig.setConsent(consent);
        this.minecraft.setScreen(previousScreen);
    }

    /**
     * Tell the bundler what every switch of the chosen option shows as the card closes, ahead of the
     * choice itself. Clicks are reported as they happen too, but a bundler that rebuilds its bullet list
     * on each re-init can lose that state, and a switch the player never touched is never reported at
     * all — this way the value the player saw is the value the bundler is handed, for every switch.
     */
    private void reportFinalToggles() {
        if (optionBullets == null || optionBulletsFor != choiceIndex) return;
        for (LaidOutBullet bullet : optionBullets) {
            if (bullet.onToggle() == null) continue;
            try {
                bullet.onToggle().accept(bullet.on());
            } catch (Throwable t) {
                LOGGER.warn("Consent toggle listener threw at close; that switch's state was dropped.", t);
            }
        }
    }

    /**
     * Hand the bundling mod its answer, exactly once. Called from {@link #answer} so it covers every
     * exit path — every button and Esc alike: the extra question is not itself a consent gate, so
     * declining the connection (or dismissing the card) must still answer it rather than leaving the
     * provider with nothing. DP stores nothing; the provider owns persistence.
     */
    private void reportChoice() {
        if (choice == null || choiceReported) return;
        choiceReported = true;
        IntConsumer sink = choice.onChosen();
        if (sink == null) return;
        try {
            sink.accept(choiceIndex);
        } catch (Throwable t) {
            // A misbehaving bundler must not trap the player on the consent card.
            LOGGER.warn("Consent-choice listener threw; the answer was dropped.", t);
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        // Dim the backdrop, then an extra flat dim so the card reads the same over any background.
        this.renderBackground(graphics, mouseX, mouseY, partialTick);
        graphics.fill(0, 0, this.width, this.height, BACKDROP_DIM);

        // Flat card: solid fill + a 1px border (drawn as four edge rects).
        graphics.fill(panelX, panelY, panelX + panelW, panelY + panelH, CARD_BG);
        graphics.fill(panelX, panelY, panelX + panelW, panelY + 1, CARD_BORDER);
        graphics.fill(panelX, panelY + panelH - 1, panelX + panelW, panelY + panelH, CARD_BORDER);
        graphics.fill(panelX, panelY, panelX + 1, panelY + panelH, CARD_BORDER);
        graphics.fill(panelX + panelW - 1, panelY, panelX + panelW, panelY + panelH, CARD_BORDER);

        // Buttons (and any widgets) on top of the card background.
        super.render(graphics, mouseX, mouseY, partialTick);

        // Text on top of the card.
        graphics.drawCenteredString(font, Component.translatable(KEY_TITLE), centerX, titleY, COLOR_TITLE);

        int y = bodyY;
        for (FormattedCharSequence line : bodyLines) {
            graphics.drawCenteredString(font, line, centerX, y, COLOR_BODY);
            y += LINE_STEP;
        }

        int innerLeft = panelX + PAD;
        int by = bulletsY;
        for (List<FormattedCharSequence> block : bulletBlocks) {
            // Small flat dot marker, vertically centred on the bullet's first line.
            int dotY = by + (font.lineHeight - 3) / 2;
            graphics.fill(innerLeft + DOT_INSET, dotY, innerLeft + DOT_INSET + 3, dotY + 3, COLOR_DOT);
            for (FormattedCharSequence line : block) {
                graphics.drawString(font, line, innerLeft + BULLET_TEXT_INSET, by, COLOR_BULLET, false);
                by += LINE_STEP;
            }
            by += BULLET_GAP;
        }

        // "Won't do" lines: a red ✗ marker (where the blue dot would be) + normal bullet-grey text.
        int ny = nonBulletsY;
        for (List<FormattedCharSequence> block : nonBulletBlocks) {
            graphics.drawString(font, Component.literal("✗"), innerLeft + DOT_INSET - 1, ny, COLOR_NEG, false);
            for (FormattedCharSequence line : block) {
                graphics.drawString(font, line, innerLeft + BULLET_TEXT_INSET, ny, COLOR_BULLET, false);
                ny += LINE_STEP;
            }
            ny += BULLET_GAP;
        }

        // Provider per-option bullets. Same two markers as above, but chosen per LINE rather than per
        // block, so one line can be on under one option and off under another.
        String hovered = null;
        for (LaidOutBullet bullet : optionBullets) {
            int ly = bullet.y();
            int bx = bullet.x(); // the column's left edge (the card's inner left in the one-column layout)
            int textInset = BULLET_TEXT_INSET;
            if (bullet.isToggle()) {
                drawTogglePill(graphics, bx, ly, bullet.on());
                textInset = TOGGLE_TEXT_INSET;
            } else if (bullet.on()) {
                int dotY = ly + (font.lineHeight - 3) / 2;
                graphics.fill(bx + DOT_INSET, dotY, bx + DOT_INSET + 3, dotY + 3, COLOR_DOT);
            } else {
                graphics.drawString(font, Component.literal("✗"), bx + DOT_INSET - 1, ly, COLOR_NEG, false);
            }
            for (FormattedCharSequence line : bullet.lines()) {
                graphics.drawString(font, line, bx + textInset, ly, COLOR_BULLET, false);
                ly += LINE_STEP;
            }
            // These are drawn strings, not widgets, so the hover is a manual hit-test against the rect
            // captured at layout time. Resolved here and rendered last, so the tooltip sits above
            // everything else on the card.
            if (bullet.hasTooltipText() && contains(bullet, mouseX, mouseY)) {
                hovered = bullet.tooltip();
            }
        }

        int fy = footnoteY;
        for (FormattedCharSequence line : footnoteLines) {
            graphics.drawCenteredString(font, line, centerX, fy, COLOR_FOOTNOTE);
            fy += LINE_STEP;
        }

        // The provider question's label. Its CycleButton is a widget, so super.render() already drew it.
        if (choice != null) {
            graphics.drawString(font, Component.literal(choice.label()), innerLeft, choiceLabelY, COLOR_BODY, false);
        }

        if (hovered != null && columns) {
            // The two-column card shows the hovered line's tip in its own strip, centred, at most TIP_LINES.
            int ty = tipY;
            List<FormattedCharSequence> tip = font.split(Component.literal(hovered), tipW);
            for (int i = 0; i < Math.min(TIP_LINES, tip.size()); i++) {
                graphics.drawCenteredString(font, tip.get(i), centerX, ty, COLOR_BODY);
                ty += LINE_STEP;
            }
        } else if (hovered != null) {
            graphics.renderTooltip(font, font.split(Component.literal(hovered), 200), mouseX, mouseY);
        }
    }

    /** Whether {@code (mx, my)} falls inside a laid-out bullet's row. */
    private static boolean contains(LaidOutBullet bullet, int mx, int my) {
        return mx >= bullet.x() && mx < bullet.x() + bullet.w()
                && my >= bullet.y() && my < bullet.y() + bullet.h();
    }

    /** The ON/OFF pill of a switchable line: flat fill, 1px border, centred label, one text row tall. */
    private void drawTogglePill(GuiGraphics graphics, int innerLeft, int rowY, boolean on) {
        int x0 = innerLeft;
        int y0 = rowY - 1;
        int x1 = x0 + TOGGLE_W;
        int y1 = y0 + font.lineHeight + 2;
        int bg = on ? COLOR_SELECTED_BG : COLOR_TOGGLE_OFF_BG;
        int border = on ? COLOR_SELECTED_BORDER : COLOR_TOGGLE_OFF_BORDER;
        graphics.fill(x0, y0, x1, y1, bg);
        graphics.fill(x0, y0, x1, y0 + 1, border);
        graphics.fill(x0, y1 - 1, x1, y1, border);
        graphics.fill(x0, y0, x0 + 1, y1, border);
        graphics.fill(x1 - 1, y0, x1, y1, border);
        Component label = Component.translatable(on ? KEY_TOGGLE_ON : KEY_TOGGLE_OFF);
        graphics.drawCenteredString(font, label, x0 + TOGGLE_W / 2, rowY, on ? COLOR_TITLE : COLOR_TOGGLE_OFF_TEXT);
    }

    /** Whether {@code (mx, my)} is on a switchable line's pill (its first text row only). */
    private boolean onPill(LaidOutBullet bullet, double mx, double my) {
        return bullet.isToggle()
                && mx >= bullet.x() && mx < bullet.x() + TOGGLE_W
                && my >= bullet.y() - 1 && my < bullet.y() + font.lineHeight + 1;
    }

    /**
     * A click on a switchable line's pill flips it, remembers the new state for this option, and tells
     * the bundler. The screen's own widgets (option row, confirm button) get the click first.
     */
    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (super.mouseClicked(mouseX, mouseY, button)) return true;
        if (button != 0) return false;
        for (LaidOutBullet bullet : optionBullets) {
            if (!onPill(bullet, mouseX, mouseY)) continue;
            boolean next = !bullet.on();
            toggleStates.put(bullet.index(), next);
            try {
                bullet.onToggle().accept(next);
            } catch (Throwable t) {
                // A misbehaving bundler must not trap the player on the consent card.
                LOGGER.warn("Consent toggle listener threw; the switch still flipped on screen.", t);
            }
            rebuildWidgets();
            return true;
        }
        return false;
    }

    /** Esc does nothing on a card that must be answered (see the class javadoc); otherwise it backs out. */
    @Override
    public boolean shouldCloseOnEsc() {
        return onCancel != null;
    }

    /**
     * "Not now" and any other close. Backs out with nothing saved where the card allows it; otherwise
     * records DENIED so the prompt is answered, not re-shown.
     */
    @Override
    public void onClose() {
        if (onCancel == null) {
            answer(Consent.DENIED);
            return;
        }
        try {
            onCancel.run();
        } catch (Throwable t) {
            // A misbehaving bundler must not trap the player on the consent card.
            LOGGER.warn("Consent cancel listener threw; the card still closed.", t);
        }
        this.minecraft.setScreen(previousScreen);
    }

    /**
     * One button in the provider question's option row, which paints itself when it is the selected
     * one instead of relying on a vanilla state.
     *
     * <p>Vanilla {@link Button} has no "selected" appearance. The obvious substitute — deactivating the
     * chosen one — is actively misleading here: a greyed button reads as UNAVAILABLE, so the OTHER
     * button ends up looking like the selection. Instead both stay live and the selected one is drawn
     * flat in the card's accent blue, which matches how the rest of this card is drawn anyway.</p>
     */
    private final class OptionButton extends Button {

        private final int index;

        private OptionButton(int x, int y, int width, int height, Component label, int index) {
            super(x, y, width, height, label, b -> onOptionPicked(index), DEFAULT_NARRATION);
            this.index = index;
        }

        @Override
        protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
            if (index != choiceIndex) {
                super.renderWidget(graphics, mouseX, mouseY, partialTick);
                return;
            }
            int x0 = getX();
            int y0 = getY();
            int x1 = x0 + getWidth();
            int y1 = y0 + getHeight();
            graphics.fill(x0, y0, x1, y1, COLOR_SELECTED_BG);
            graphics.fill(x0, y0, x1, y0 + 1, COLOR_SELECTED_BORDER);
            graphics.fill(x0, y1 - 1, x1, y1, COLOR_SELECTED_BORDER);
            graphics.fill(x0, y0, x0 + 1, y1, COLOR_SELECTED_BORDER);
            graphics.fill(x1 - 1, y0, x1, y1, COLOR_SELECTED_BORDER);
            graphics.drawCenteredString(font, getMessage(), x0 + getWidth() / 2,
                    y0 + (getHeight() - font.lineHeight) / 2, COLOR_TITLE);
        }
    }
}
