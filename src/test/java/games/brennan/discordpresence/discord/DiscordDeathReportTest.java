package games.brennan.discordpresence.discord;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pure-logic tests for the death-report embed, image grid math, and multipart body. */
class DiscordDeathReportTest {

    // --- grid layout -------------------------------------------------------

    @Test
    void gridFitsItemsInOneRowUnderColumnLimit() {
        DeathImageComposer.Dim d = DeathImageComposer.gridDimensions(5, 9, 64, 6);
        assertEquals(5, d.columns());
        assertEquals(1, d.rows());
        assertEquals(6 + 5 * (64 + 6), d.width());
        assertEquals(6 + 1 * (64 + 6), d.height());
    }

    @Test
    void gridWrapsToSecondRowOverColumnLimit() {
        DeathImageComposer.Dim d = DeathImageComposer.gridDimensions(10, 9, 64, 6);
        assertEquals(9, d.columns());
        assertEquals(2, d.rows());
    }

    @Test
    void gridEmptyForZeroItems() {
        DeathImageComposer.Dim d = DeathImageComposer.gridDimensions(0, 9, 64, 6);
        assertEquals(0, d.columns());
        assertEquals(0, d.rows());
        assertEquals(0, d.width());
        assertEquals(0, d.height());
    }

    // --- multipart body ----------------------------------------------------

    @Test
    void multipartBodyCarriesJsonAndPngParts() {
        byte[] png = {(byte) 0x89, 0x50, 0x4E, 0x47}; // PNG-ish magic
        MultipartBody mb = MultipartBody.jsonWithPng(
                "BOUND", "{\"content\":\"x\"}", "files[0]", "death.png", png);

        assertEquals("multipart/form-data; boundary=BOUND", mb.contentType());
        String body = new String(mb.body(), StandardCharsets.ISO_8859_1);
        assertTrue(body.contains("--BOUND\r\n"), "opening boundary");
        assertTrue(body.contains("name=\"payload_json\""), "payload_json part");
        assertTrue(body.contains("{\"content\":\"x\"}"), "json content");
        assertTrue(body.contains("name=\"files[0]\"; filename=\"death.png\""), "file part header");
        assertTrue(body.contains("Content-Type: image/png"), "png content-type");
        assertTrue(body.endsWith("--BOUND--\r\n"), "closing boundary");
    }

    @Test
    void multipartSingleFileTypeFollowsItsName() {
        MultipartBody mb = MultipartBody.jsonWithPng(
                "BOUND", "{}", "files[0]", "note.txt", "héllo".getBytes(StandardCharsets.UTF_8));
        String body = new String(mb.body(), StandardCharsets.ISO_8859_1);
        assertTrue(body.contains("filename=\"note.txt\""), "note file header");
        assertTrue(body.contains("Content-Type: text/plain; charset=utf-8"), "text content-type");
        assertFalse(body.contains("image/png"), "not sent as an image");
        assertEquals("image/png", MultipartBody.mimeFor("photo", "image/png"), "unknown name keeps the fallback");
    }

    @Test
    void surveyNoteBytesAreUtf8OrNothing() {
        assertNull(DiscordService.noteBytes(null));
        assertNull(DiscordService.noteBytes("  "));
        assertEquals("ü", new String(DiscordService.noteBytes("ü"), StandardCharsets.UTF_8));
    }

    @Test
    void multipartBodyCarriesMultipleFilePartsInOrder() {
        MultipartBody mb = MultipartBody.jsonWithFiles("BOUND", "{\"content\":\"logs\"}", List.of(
                new MultipartBody.FilePart("files[0]", "latest.log.gz", "application/gzip", new byte[]{1, 2, 3}),
                new MultipartBody.FilePart("files[1]", "crash.txt", "text/plain",
                        "boom".getBytes(StandardCharsets.UTF_8))));

        String body = new String(mb.body(), StandardCharsets.ISO_8859_1);
        assertTrue(body.contains("name=\"payload_json\""), "payload_json part");
        assertTrue(body.contains("name=\"files[0]\"; filename=\"latest.log.gz\""), "first file header");
        assertTrue(body.contains("Content-Type: application/gzip"), "gzip content-type");
        assertTrue(body.contains("name=\"files[1]\"; filename=\"crash.txt\""), "second file header");
        assertTrue(body.contains("Content-Type: text/plain"), "text content-type");
        assertTrue(body.indexOf("files[0]") < body.indexOf("files[1]"), "files kept in order");
        assertTrue(body.endsWith("--BOUND--\r\n"), "closing boundary");
    }

    @Test
    void contentRootCarriesContentAndSuppressesMentionParsing() {
        JsonObject root = DiscordWebhookClient.buildContentRoot(
                "Steve", UID, "🐛 logs: latest.log.gz", List.of());

        assertEquals("🐛 logs: latest.log.gz", root.get("content").getAsString());
        assertFalse(root.has("embeds"), "attachment message carries no embed");
        JsonObject am = root.getAsJsonObject("allowed_mentions");
        assertTrue(am.getAsJsonArray("parse").isEmpty(), "never parse a player-controlled content line");
        assertFalse(am.has("users"), "no ping allow-list by default");
    }

    // --- embed building ----------------------------------------------------

    @Test
    void embedHasTitleDescriptionColorAndInlineFields() {
        JsonObject embed = DiscordService.buildReportEmbed(
                "💀 Dev", "Dev was killed",
                List.of(new DeathField("DIST", "28 m"), new DeathField("TIME", "0:29")),
                0xFF5555);

        assertEquals("💀 Dev", embed.get("title").getAsString());
        assertEquals("Dev was killed", embed.get("description").getAsString());
        assertEquals(0xFF5555, embed.get("color").getAsInt());
        assertEquals(2, embed.getAsJsonArray("fields").size());
        assertTrue(embed.getAsJsonArray("fields").get(0).getAsJsonObject().get("inline").getAsBoolean());
    }

    @Test
    void embedSkipsBlankFieldsAndOmitsBlankTitle() {
        JsonObject embed = DiscordService.buildReportEmbed(
                null, null,
                List.of(new DeathField("", "x"), new DeathField("ok", "v")),
                0x000000);

        assertFalse(embed.has("title"));
        assertFalse(embed.has("description"));
        assertEquals(1, embed.getAsJsonArray("fields").size());
        assertEquals("ok", embed.getAsJsonArray("fields").get(0).getAsJsonObject().get("name").getAsString());
    }

    @Test
    void embedOmitsFieldsArrayWhenNoneValid() {
        JsonObject embed = DiscordService.buildReportEmbed("t", "d", List.of(), 1);
        assertFalse(embed.has("fields"));
    }

    // --- disconnect-report gate -------------------------------------------

    @Test
    void disconnectReportOnlyWhenEnabledAndAlive() {
        assertTrue(DiscordService.shouldPostDisconnectReport(true, true));
        assertFalse(DiscordService.shouldPostDisconnectReport(true, false)); // left dead → death report covers it
        assertFalse(DiscordService.shouldPostDisconnectReport(false, true)); // feature off
        assertFalse(DiscordService.shouldPostDisconnectReport(false, false));
    }

    // --- survey-ping report payload ---------------------------------------

    private static final UUID UID = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Test
    void reportRootPingsListedUsersViaContentAndAllowList() {
        JsonObject embed = DiscordService.buildReportEmbed("📋 Feedback — Steve", "Rate it", List.of(), 1);
        JsonObject root = DiscordWebhookClient.buildReportRoot(
                "Steve", UID, embed, "<@342110421114945537>", List.of("342110421114945537"));

        assertEquals("<@342110421114945537>", root.get("content").getAsString());
        JsonObject am = root.getAsJsonObject("allowed_mentions");
        assertTrue(am.getAsJsonArray("parse").isEmpty()); // never parse a player-controlled name/embed
        assertEquals("342110421114945537", am.getAsJsonArray("users").get(0).getAsString());
        assertEquals(1, root.getAsJsonArray("embeds").size()); // embed still carried alongside the ping
    }

    @Test
    void reportRootWithoutPingOmitsContentAndUsers() {
        JsonObject embed = DiscordService.buildReportEmbed("t", "d", List.of(), 1);
        JsonObject root = DiscordWebhookClient.buildReportRoot("Steve", UID, embed, null, List.of());

        assertFalse(root.has("content"));                       // no content when nobody to ping
        JsonObject am = root.getAsJsonObject("allowed_mentions");
        assertTrue(am.getAsJsonArray("parse").isEmpty());
        assertFalse(am.has("users"));                           // no allow-list → identical to the old report
    }

    // --- survey-ping content rendering ------------------------------------

    @Test
    void surveyPingContentRendersMentions() {
        assertEquals("<@1> <@2>", DiscordService.surveyPingContent(List.of("1", "2")));
        assertEquals("<@1>", DiscordService.surveyPingContent(List.of("1")));
    }

    /** The top-level ping overload rides the same root as the survey ping: content + trusted allow-list. */
    @Test
    void topLevelPingRootCarriesMentionAndAllowList() {
        List<String> ids = List.of("342110421114945537");
        JsonObject root = DiscordWebhookClient.buildReportRoot("Steve", UUID.randomUUID(), new JsonObject(),
                DiscordService.surveyPingContent(ids), ids);
        assertEquals("<@342110421114945537>", root.get("content").getAsString());
        JsonObject am = root.getAsJsonObject("allowed_mentions");
        assertTrue(am.getAsJsonArray("parse").isEmpty());
        assertEquals("342110421114945537", am.getAsJsonArray("users").get(0).getAsString());
    }

    @Test
    void surveyPingContentNullWhenNoUsableIds() {
        assertNull(DiscordService.surveyPingContent(List.of()));
        assertNull(DiscordService.surveyPingContent(null));
        assertNull(DiscordService.surveyPingContent(List.of("  ", ""))); // all blank → null
        assertEquals("<@1>", DiscordService.surveyPingContent(List.of("", "1"))); // skips the blank id
    }
}
