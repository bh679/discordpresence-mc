package games.brennan.discordpresence.survey;

/**
 * How long a survey note may be, and how it is split for Discord. Shared by the client's text box and
 * the server's post, so the two never disagree.
 *
 * <p><b>Public API.</b> A bundling mod's own note boxes (Dungeon Train's death screen) use
 * {@link #MAX_COMMENT} as their limit.</p>
 *
 * <p>A Discord embed field holds at most 1024 characters, so a note longer than {@link #FIELD_EXCERPT}
 * shows its start in the field ({@link #fieldExcerpt}) and travels whole as an attached
 * {@link #NOTE_FILENAME}.</p>
 */
public final class SurveyLimits {

    /** The most characters a player can write in one note. */
    public static final int MAX_COMMENT = 5000;
    /** The most characters of a note shown in the embed field; the marker keeps the field under 1024. */
    public static final int FIELD_EXCERPT = 900;
    /** The name of the file that carries a long note. */
    public static final String NOTE_FILENAME = "note.txt";
    /** Ends the field of a note that was too long for it. */
    static final String ATTACHED_MARKER = "… (full note attached: " + NOTE_FILENAME + ")";

    private SurveyLimits() {}

    /** Whether a cleaned note is too long for the field and goes as a file too. */
    public static boolean needsAttachment(String cleaned) {
        return cleaned != null && cleaned.length() > FIELD_EXCERPT;
    }

    /**
     * The field text for a cleaned note: the note itself when it fits, else its start cut at the last
     * space (when one falls in the second half of the excerpt) and the attached-file marker. Pure.
     */
    public static String fieldExcerpt(String cleaned) {
        if (cleaned == null) {
            return "";
        }
        if (!needsAttachment(cleaned)) {
            return cleaned;
        }
        int cut = FIELD_EXCERPT;
        int space = cleaned.lastIndexOf(' ', FIELD_EXCERPT);
        if (space > FIELD_EXCERPT / 2) {
            cut = space;
        }
        return cleaned.substring(0, cut).stripTrailing() + ATTACHED_MARKER;
    }

    /**
     * The note as the player wrote it, for the attached file: line breaks kept (as {@code \n}), trimmed,
     * capped at {@link #MAX_COMMENT}. Pure.
     */
    public static String fullNote(String comment) {
        if (comment == null) {
            return "";
        }
        String s = comment.replace("\r\n", "\n").replace('\r', '\n').strip();
        return s.length() > MAX_COMMENT ? s.substring(0, MAX_COMMENT) : s;
    }
}
