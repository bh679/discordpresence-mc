package games.brennan.discordpresence.survey;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The split of a long survey note between its embed field and its attached file. */
class SurveyLimitsTest {

    /** Discord refuses an embed field value longer than this. */
    private static final int DISCORD_FIELD_MAX = 1024;

    @Test
    void shortNoteStaysWholeInTheField() {
        String note = "x".repeat(SurveyLimits.FIELD_EXCERPT);
        assertFalse(SurveyLimits.needsAttachment(note));
        assertEquals(note, SurveyLimits.fieldExcerpt(note));
    }

    @Test
    void longNoteShowsItsStartAndTheMarker() {
        String note = "word ".repeat(1000).strip(); // 4999 chars
        assertTrue(SurveyLimits.needsAttachment(note));
        String field = SurveyLimits.fieldExcerpt(note);
        assertTrue(field.endsWith(SurveyLimits.ATTACHED_MARKER), field);
        assertTrue(field.length() <= DISCORD_FIELD_MAX, "fits a Discord field: " + field.length());
        String head = field.substring(0, field.length() - SurveyLimits.ATTACHED_MARKER.length());
        assertTrue(head.endsWith("word"), "cut between words");
        assertTrue(note.startsWith(head));
    }

    @Test
    void longNoteWithoutSpacesIsCutAtTheExcerpt() {
        String field = SurveyLimits.fieldExcerpt("x".repeat(SurveyLimits.MAX_COMMENT));
        assertEquals(SurveyLimits.FIELD_EXCERPT + SurveyLimits.ATTACHED_MARKER.length(), field.length());
        assertTrue(field.length() <= DISCORD_FIELD_MAX);
    }

    @Test
    void fullNoteKeepsLinesAndCaps() {
        assertEquals("a\nb\nc", SurveyLimits.fullNote("  a\r\nb\rc  "));
        assertEquals("", SurveyLimits.fullNote(null));
        assertEquals(SurveyLimits.MAX_COMMENT, SurveyLimits.fullNote("y".repeat(9000)).length());
    }
}
