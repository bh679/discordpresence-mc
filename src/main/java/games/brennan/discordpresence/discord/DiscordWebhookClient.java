package games.brennan.discordpresence.discord;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;
import games.brennan.discordpresence.config.DiscordPresenceConfig;
import org.slf4j.Logger;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Posts a message through the configured Discord webhook and parses the created
 * message's {@code id} + {@code channel_id} from the {@code ?wait=true} response,
 * so the bot can later react to it.
 *
 * <p>The same call posts either a top-level channel message (the first-join
 * anchor or a relayed chat line) or a message inside an existing thread (via
 * {@code &thread_id=}), keeping the per-player webhook username/avatar in both
 * cases.</p>
 *
 * <p>Webhooks can only post/edit/delete their own messages — they cannot add
 * reactions or create threads (that's {@link DiscordBotClient} /
 * {@link DiscordThreadClient}). Best-effort: every failure resolves to
 * {@code null}; it never throws into game logic.</p>
 */
final class DiscordWebhookClient {

    /** Stays the same on every retry of a post, so the relay can answer a repeat (dp-relay's hookdedupe.js). */
    static final String POST_ID_HEADER = "X-DP-Post-Id";

    private static final Logger LOGGER = LogUtils.getLogger();

    /** Discord JSON error code for "Unknown Channel" — what a post into a deleted thread comes back as. */
    static final int UNKNOWN_CHANNEL = 10003;

    private DiscordWebhookClient() {}

    /**
     * Relays a line of in-game chat to Discord under the player's name + avatar
     * (the game→Discord half of the two-way bridge), into the player's thread when
     * {@code threadId} is non-null. The returned ref is indexed by
     * {@link DiscordService} so Discord replies/threads on it route back.
     */
    static CompletableFuture<DiscordMessageRef> postChat(String playerName, UUID uuid, String content, String threadId) {
        return post(content, playerName, uuid, threadId);
    }

    /**
     * As {@link #postChat(String, UUID, String, String)}, but {@code allowedUserIds} are the Discord
     * users this relayed line may ping — the ids of configured {@code gameRelayMentions} triggers the
     * line contains (e.g. {@code @dev}), already rewritten to {@code <@id>} in {@code content}. Every
     * other mention stays non-notifying.
     */
    static CompletableFuture<DiscordMessageRef> postChat(String playerName, UUID uuid, String content,
                                                         String threadId, List<String> allowedUserIds) {
        return post(content, playerName, uuid, threadId, allowedUserIds);
    }

    /**
     * Post {@code content} as the given player. When {@code threadId} is non-null the
     * message lands inside that thread; otherwise it posts top-level. Uses
     * {@code ?wait=true} so Discord returns the created message's id + channel_id.
     *
     * @return a future of the posted message ref, completing with {@code null}
     *         when disabled or on any failure (callers tolerate null).
     */
    static CompletableFuture<DiscordMessageRef> post(String content, String playerName, UUID uuid, String threadId) {
        return post(content, playerName, uuid, threadId, List.of());
    }

    /**
     * As {@link #post(String, String, UUID, String)}, but {@code allowedUserIds} are Discord user
     * snowflakes this message is permitted to ping (every other mention stays non-notifying). Only
     * trusted sources populate these — the join-suffix (see {@code DiscordService.joinMessage}) and
     * configured chat-tag triggers ({@code gameRelayMentions}) — so arbitrary player text never pings.
     */
    static CompletableFuture<DiscordMessageRef> post(String content, String playerName, UUID uuid, String threadId,
                                                     List<String> allowedUserIds) {
        String webhookUrl = DiscordPresenceConfig.getWebhookUrl();
        if (webhookUrl.isBlank()) {
            return CompletableFuture.completedFuture(null);
        }

        String body = buildPayload(content, playerName, uuid, allowedUserIds);
        String postId = newPostId();

        return sendAndParse(tid -> request(withQuery(webhookUrl, tid), "application/json", DiscordHttp.TIMEOUT, postId)
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build(),
                threadId, postId != null)
                .exceptionally(t -> onSendFailed("Discord webhook POST failed", t, webhookUrl, threadId, body,
                        postId, null, null));
    }

    /**
     * Post a single {@code embed} as the given player (optionally into a thread),
     * with an optional composed PNG attached and referenced as the embed's image.
     * When {@code png} is non-null the request is {@code multipart/form-data}
     * (payload_json + the file); otherwise it is plain JSON. Uses {@code ?wait=true}
     * so the created message's ref comes back.
     *
     * @return a future of the posted message ref, {@code null} when disabled or on failure.
     */
    static CompletableFuture<DiscordMessageRef> postReport(String playerName, UUID uuid, String threadId,
                                                           JsonObject embed, byte[] png, String filename) {
        return postReport(playerName, uuid, threadId, embed, png, filename, null);
    }

    /**
     * As {@link #postReport(String, UUID, String, JsonObject, byte[], String)} but posts to an explicit
     * {@code webhookOverride} (e.g. a separate public-channel cap's {@code <base>/hook}). Precedence: a
     * dev-env override ({@code DISCORDPRESENCE_DEV_WEBHOOK_URL}) still wins for local testing; then the
     * override; then the configured/relay webhook. Blank/null override → the default.
     */
    static CompletableFuture<DiscordMessageRef> postReport(String playerName, UUID uuid, String threadId,
                                                           JsonObject embed, byte[] png, String filename,
                                                           String webhookOverride) {
        return postReport(playerName, uuid, threadId, embed, png, filename, webhookOverride, null, List.of());
    }

    /**
     * As {@link #postReport(String, UUID, String, JsonObject, byte[], String, String)} but also carries a
     * {@code content} body and a trusted {@code allowedUserIds} ping allow-list — used by the survey
     * response so a bundling mod's maintainer is @-mentioned on each submitted answer. A blank/null
     * {@code content} with an empty {@code allowedUserIds} reproduces the default no-ping report exactly.
     */
    static CompletableFuture<DiscordMessageRef> postReport(String playerName, UUID uuid, String threadId,
                                                           JsonObject embed, byte[] png, String filename,
                                                           String webhookOverride, String content,
                                                           List<String> allowedUserIds) {
        return postReport(playerName, uuid, threadId, embed, png, filename, webhookOverride, content,
                allowedUserIds, true);
    }

    /**
     * As {@link #postReport(String, UUID, String, JsonObject, byte[], String, String, String, List)}, with
     * {@code asEmbedImage} saying whether the attached file is the embed's picture. {@code false} attaches
     * it as a plain file Discord lists under the message (a survey's {@code note.txt}); its type then
     * follows its filename ({@link MultipartBody#mimeFor}).
     */
    static CompletableFuture<DiscordMessageRef> postReport(String playerName, UUID uuid, String threadId,
                                                           JsonObject embed, byte[] png, String filename,
                                                           String webhookOverride, String content,
                                                           List<String> allowedUserIds, boolean asEmbedImage) {
        String webhookUrl = (webhookOverride != null && !webhookOverride.isBlank()
                && !DiscordPresenceConfig.isDevWebhookOverrideActive())
                ? webhookOverride
                : DiscordPresenceConfig.getWebhookUrl();
        if (webhookUrl.isBlank()) {
            return CompletableFuture.completedFuture(null);
        }
        if (asEmbedImage && png != null && filename != null) {
            JsonObject image = new JsonObject();
            image.addProperty("url", "attachment://" + filename);
            embed.add("image", image);
        }

        JsonObject root = buildReportRoot(playerName, uuid, embed, content, allowedUserIds);
        String postId = newPostId();

        // Built once and reused for the dead-thread retry below (only the URL's thread_id differs).
        MultipartBody mb = png == null ? null : MultipartBody.jsonWithPng(
                "DPBoundary" + UUID.randomUUID().toString().replace("-", ""),
                root.toString(), "files[0]", filename, png);
        Function<String, HttpRequest> build = tid -> {
            String url = withQuery(webhookUrl, tid);
            if (mb != null) {
                // image upload — needs more than the 10s JSON timeout
                return request(url, mb.contentType(), DiscordHttp.REPORT_TIMEOUT, postId)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(mb.body()))
                        .build();
            }
            return request(url, "application/json", DiscordHttp.TIMEOUT, postId)
                    .POST(HttpRequest.BodyPublishers.ofString(root.toString(), StandardCharsets.UTF_8))
                    .build();
        };

        return sendAndParse(build, threadId, postId != null)
                .exceptionally(t -> onSendFailed("Discord webhook report POST failed", t,
                        webhookUrl, threadId, root.toString(), postId, png, filename));
    }

    /**
     * Post a plain message under the player's name/avatar with one or more file attachments
     * (no embed). Discord shows each attachment inline/downloadable; the {@code content} line
     * can name them. Routes through the configured webhook (the feedback feed / relay {@code /hook}).
     * Used for bug-report logs. Multipart, so it uses the longer {@link DiscordHttp#REPORT_TIMEOUT}.
     *
     * @return a future of the posted message ref, {@code null} when disabled, no files, or on failure.
     */
    static CompletableFuture<DiscordMessageRef> postFiles(String playerName, UUID uuid, String threadId,
                                                          String content, List<MultipartBody.FilePart> files,
                                                          List<String> allowedUserIds) {
        String webhookUrl = DiscordPresenceConfig.getWebhookUrl();
        if (webhookUrl.isBlank() || files == null || files.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        JsonObject root = buildContentRoot(playerName, uuid, content, allowedUserIds);
        String boundary = "DPBoundary" + UUID.randomUUID().toString().replace("-", "");
        MultipartBody mb = MultipartBody.jsonWithFiles(boundary, root.toString(), files);
        return sendAndParse(tid -> HttpRequest.newBuilder(URI.create(withQuery(webhookUrl, tid)))
                        .header("Content-Type", mb.contentType())
                        .header("User-Agent", "DiscordPresence-Mod")
                        .timeout(DiscordHttp.REPORT_TIMEOUT)  // file upload — needs more than the 10s JSON timeout
                        .POST(HttpRequest.BodyPublishers.ofByteArray(mb.body()))
                        .build(),
                threadId, false)
                // Multipart file uploads stay best-effort: the binary parts aren't persisted, so there is
                // nothing meaningful to durably resend (the content line alone — "logs attached" — is useless
                // without the files). Dropped on failure as before.
                .exceptionally(t -> {
                    LOGGER.warn("Discord webhook files POST failed: {}", t.toString());
                    return null;
                });
    }

    /**
     * Resend a queued post, reusing the same {@code ?wait=true} request the live path builds, with its
     * original post id so the relay can spot a repeat. {@code png} is the post's saved photo; when the
     * entry had one and it is gone, the post goes text-only rather than with a broken attachment.
     *
     * <p>The future resolves {@code true} when the queue is finished with the entry, per
     * {@link #resendFinished}, and {@code false} to keep it for the next flush. Unlike
     * {@link #post}/{@link #postReport}, a failure never re-enqueues: the entry is already on disk.</p>
     */
    static CompletableFuture<Boolean> resend(DiscordResendQueue.QueuedPost post, byte[] png) {
        Function<String, HttpRequest> build;
        if (png != null && post.filename() != null) {
            MultipartBody mb = MultipartBody.jsonWithPng(
                    "DPBoundary" + UUID.randomUUID().toString().replace("-", ""),
                    post.rootJson(), "files[0]", post.filename(), png);
            build = tid -> request(withQuery(post.url(), tid), mb.contentType(), DiscordHttp.REPORT_TIMEOUT, post.postId())
                    .POST(HttpRequest.BodyPublishers.ofByteArray(mb.body()))
                    .build();
        } else {
            String json = post.photoFile() == null
                    ? post.rootJson()
                    : durableBody(JsonParser.parseString(post.rootJson()).getAsJsonObject(), true);
            build = tid -> request(withQuery(post.url(), tid), "application/json", DiscordHttp.TIMEOUT, post.postId())
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
        }
        return sendFollowingDeadThread(build, post.threadId())
                .thenApply(resp -> {
                    int code = resp.statusCode();
                    if (!resendFinished(code)) {
                        LOGGER.warn("Discord webhook resend returned HTTP {} (kept for next flush).", code);
                        return false;
                    }
                    if (code >= 400) {
                        LOGGER.warn("Discord webhook resend refused with HTTP {} (dropped): {}", code, truncate(resp.body()));
                    }
                    return true;
                })
                .exceptionally(t -> {
                    LOGGER.warn("Discord webhook resend failed (kept for next flush): {}", t.toString());
                    return false;
                });
    }

    /**
     * Whether a resend's status ends its queue entry: any 2xx, including the relay's {@code 202} for a
     * duplicate or withheld post, which carries no message id; or a 4xx that will never succeed. A 408,
     * 429 or 5xx may yet succeed. Pure, for tests.
     */
    static boolean resendFinished(int status) {
        boolean success = status >= 200 && status < 300;
        boolean refused = status >= 400 && status < 500 && status != 408 && status != 429;
        return success || refused;
    }

    /** A request with this client's common headers, plus the relay post id when there is one. */
    private static HttpRequest.Builder request(String url, String contentType, Duration timeout, String postId) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", contentType)
                .header("User-Agent", "DiscordPresence-Mod")
                .timeout(timeout);
        if (postId != null) {
            builder.header(POST_ID_HEADER, postId);
        }
        return builder;
    }

    /** A fresh post id in relay mode; {@code null} when posting straight to Discord, which has nothing to dedupe it. */
    private static String newPostId() {
        return DiscordPresenceConfig.isRelayMode() ? UUID.randomUUID().toString() : null;
    }

    /**
     * Shared failure tail for the webhook sends. Logs, and spools the post to the durable resend queue
     * when {@link DiscordHttp#isQueueableFailure} says a re-send is safe, so it isn't lost across a relay
     * stall, an outage or a restart. Otherwise it is dropped as before, so a resend can't duplicate the
     * message. Always returns {@code null} (the ref callers already tolerate).
     */
    private static DiscordMessageRef onSendFailed(String what, Throwable t, String webhookUrl, String threadId,
                                                  String rootJson, String postId, byte[] png, String filename) {
        LOGGER.warn("{}: {}", what, t.toString());
        if (DiscordHttp.isQueueableFailure(t, postId != null)) {
            DiscordResendQueue.get().enqueue(webhookUrl, threadId, rootJson, postId, png, filename);
        }
        return null;
    }

    /**
     * The plain-JSON body to resend when a queued post no longer has its image
     * ({@code hadAttachmentImage}): strips each embed's {@code attachment://} image ref, so the embed
     * renders without the picture rather than with a broken attachment.
     * Otherwise {@code root} is already a plain-JSON body. Deep-copies so the live object the caller may
     * still hold is untouched.
     */
    static String durableBody(JsonObject root, boolean hadAttachmentImage) {
        if (!hadAttachmentImage) {
            return root.toString();
        }
        JsonObject copy = root.deepCopy();
        JsonElement embeds = copy.get("embeds");
        if (embeds != null && embeds.isJsonArray()) {
            for (JsonElement e : embeds.getAsJsonArray()) {
                if (!e.isJsonObject()) {
                    continue;
                }
                JsonObject embed = e.getAsJsonObject();
                JsonElement image = embed.get("image");
                if (image != null && image.isJsonObject()) {
                    JsonElement url = image.getAsJsonObject().get("url");
                    if (url != null && url.isJsonPrimitive()
                            && url.getAsString().startsWith("attachment://")) {
                        embed.remove("image");
                    }
                }
            }
        }
        return copy.toString();
    }

    /**
     * Build a webhook JSON root for a content-only message (no embed): the player username/avatar,
     * an optional {@code content} body, and the {@code allowed_mentions} block (parsing suppressed;
     * only the trusted {@code allowedUserIds} may ping). Pure (no I/O) so it is unit-testable.
     */
    static JsonObject buildContentRoot(String playerName, UUID uuid, String content, List<String> allowedUserIds) {
        JsonObject root = new JsonObject();
        String username = safeUsername(playerName);
        if (username != null) {
            root.addProperty("username", username);
        }
        root.addProperty("avatar_url", "https://mc-heads.net/avatar/" + uuid + "/64");
        if (content != null && !content.isBlank()) {
            root.addProperty("content", content);
        }
        JsonObject allowedMentions = new JsonObject();
        allowedMentions.add("parse", new JsonArray());
        if (allowedUserIds != null && !allowedUserIds.isEmpty()) {
            JsonArray users = new JsonArray();
            for (String id : allowedUserIds) {
                users.add(id);
            }
            allowedMentions.add("users", users);
        }
        root.add("allowed_mentions", allowedMentions);
        return root;
    }

    /**
     * Build the report webhook JSON root: the player username/avatar, the single embed, an optional
     * {@code content} body, and the {@code allowed_mentions} block. Mention <i>parsing</i> is always
     * suppressed (a player-controlled name/embed can never ping); only the trusted caller-supplied
     * {@code allowedUserIds} are added to the {@code users} allow-list (e.g. the survey ping). A
     * blank/null {@code content} omits the content field; an empty/null id list yields {@code parse:[]}
     * only — i.e. the historical no-ping report. Pure (no I/O) so it is unit-testable.
     */
    static JsonObject buildReportRoot(String playerName, UUID uuid, JsonObject embed,
                                      String content, List<String> allowedUserIds) {
        JsonObject root = new JsonObject();
        String username = safeUsername(playerName);
        if (username != null) {
            root.addProperty("username", username);
        }
        root.addProperty("avatar_url", "https://mc-heads.net/avatar/" + uuid + "/64");
        JsonArray embeds = new JsonArray();
        embeds.add(embed);
        root.add("embeds", embeds);
        if (content != null && !content.isBlank()) {
            root.addProperty("content", content);
        }
        JsonObject allowedMentions = new JsonObject();
        allowedMentions.add("parse", new JsonArray());
        if (allowedUserIds != null && !allowedUserIds.isEmpty()) {
            JsonArray users = new JsonArray();
            for (String id : allowedUserIds) {
                users.add(id);
            }
            allowedMentions.add("users", users);
        }
        root.add("allowed_mentions", allowedMentions);
        return root;
    }

    /**
     * {@code wait=true} makes Discord return the created message (with id +
     * channel_id); {@code thread_id} (a numeric snowflake, safe unencoded) routes
     * the post into an existing thread.
     */
    static String withQuery(String webhookUrl, String threadId) {
        StringBuilder sb = new StringBuilder(webhookUrl);
        sb.append(webhookUrl.contains("?") ? "&" : "?").append("wait=true");
        if (threadId != null && !threadId.isBlank()) {
            sb.append("&thread_id=").append(threadId);
        }
        return sb.toString();
    }

    /**
     * Send the request and parse the created message, healing a deleted thread on the way: when the
     * post was aimed at a thread and Discord answers "Unknown Channel", the thread is gone (the relay's
     * reaper deletes least-recently-active threads once a channel hits Discord's active cap, and humans
     * delete threads too). Two things then happen: the dead id is evicted from the durable store so the
     * player's next join creates a fresh thread, and the SAME post is re-sent once to the parent channel
     * so the message isn't silently lost — which matters most direct-to-Discord, where no relay is there
     * to re-aim it. A 10003 means Discord rejected the request outright, so the retry cannot duplicate.
     *
     * <p>Only 10003 counts: a bare 404 can equally mean the webhook itself is gone (10015), and evicting
     * the player's thread for that would be wrong. Every other status parses exactly as before.</p>
     *
     * <p>Every send here CREATES a message, so both go out with {@code retryServerErrors=false}: a 5xx
     * cannot be resent in-process without risking a duplicate, because behind the relay it may be the
     * relay abandoning a forward that had already reached Discord (see {@link DiscordHttp#shouldRetryStatus}).
     * 429s and pre-send connection failures are still retried — those provably created nothing.</p>
     *
     * @param buildForThread builds the request for a given thread id ({@code null} → top-level)
     * @param failOnRetryableStatus report a final 429 or 5xx as a {@link DiscordHttp.RetryableStatusException}
     *        so the caller can queue it; only for a post the relay can dedupe
     */
    static CompletableFuture<DiscordMessageRef> sendAndParse(
            Function<String, HttpRequest> buildForThread, String threadId, boolean failOnRetryableStatus) {
        return sendFollowingDeadThread(buildForThread, threadId).thenApply(resp -> {
            if (failOnRetryableStatus && DiscordHttp.isRetryableStatus(resp.statusCode())) {
                throw new DiscordHttp.RetryableStatusException(resp.statusCode());
            }
            return parseMessageRef(resp);
        });
    }

    private static CompletableFuture<HttpResponse<String>> sendFollowingDeadThread(
            Function<String, HttpRequest> buildForThread, String threadId) {
        return DiscordHttp.sendWithRetry(buildForThread.apply(threadId), false)
                .thenCompose(resp -> {
                    if (threadId == null || !isDeadThread(resp)) {
                        return CompletableFuture.completedFuture(resp);
                    }
                    DiscordService.reportDeadThread(threadId);
                    LOGGER.warn("Discord thread {} no longer exists — reposting to the parent channel.", threadId);
                    return DiscordHttp.sendWithRetry(buildForThread.apply(null), false);
                });
    }

    private static boolean isDeadThread(HttpResponse<String> resp) {
        return resp.statusCode() == 404 && discordErrorCode(resp.body()) == UNKNOWN_CHANNEL;
    }

    /**
     * The {@code code} of a Discord JSON error body ({@code {"message":"Unknown Channel","code":10003}}),
     * or {@code 0} when the body is absent, not JSON, or carries no numeric code. Pure, so the
     * dead-thread decision is unit-testable without HTTP.
     */
    static int discordErrorCode(String body) {
        if (body == null || body.isBlank()) {
            return 0;
        }
        try {
            JsonElement parsed = JsonParser.parseString(body);
            if (!parsed.isJsonObject()) {
                return 0;
            }
            JsonElement code = parsed.getAsJsonObject().get("code");
            return code != null && code.isJsonPrimitive() && code.getAsJsonPrimitive().isNumber()
                    ? code.getAsInt() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    private static DiscordMessageRef parseMessageRef(HttpResponse<String> resp) {
        int code = resp.statusCode();
        if (code != 200) {
            LOGGER.warn("Discord webhook POST returned HTTP {} (expected 200 with wait=true): {}",
                    code, truncate(resp.body()));
            return null;
        }
        try {
            JsonObject json = JsonParser.parseString(resp.body()).getAsJsonObject();
            String id = json.has("id") ? json.get("id").getAsString() : null;
            String channelId = json.has("channel_id") ? json.get("channel_id").getAsString() : null;
            if (id == null || channelId == null) {
                LOGGER.warn("Discord webhook response missing id/channel_id; reactions disabled for this message.");
                return null;
            }
            return new DiscordMessageRef(channelId, id);
        } catch (Exception e) {
            LOGGER.warn("Failed to parse Discord webhook response", e);
            return null;
        }
    }

    private static String buildPayload(String content, String playerName, UUID uuid) {
        return buildPayload(content, playerName, uuid, List.of());
    }

    private static String buildPayload(String content, String playerName, UUID uuid, List<String> allowedUserIds) {
        JsonObject root = new JsonObject();
        // Discord rejects (HTTP 400) any webhook username override containing
        // "discord"/"clyde", so only set it when the player name is allowed —
        // otherwise the message posts under the webhook's default name (the
        // player is still named in the content).
        String username = safeUsername(playerName);
        if (username != null) {
            root.addProperty("username", username);
        }
        // Best-effort player head as the webhook avatar (cosmetic; Discord fetches the URL).
        root.addProperty("avatar_url", "https://mc-heads.net/avatar/" + uuid + "/64");
        root.addProperty("content", content);

        // Suppress all mention PARSING so a player-controlled name/template/chat line can never
        // ping; then explicitly allow only the trusted user-ids the caller passed (e.g. a bundling
        // mod's dev ping, scanned from the join suffix — see DiscordService.joinMessage).
        JsonObject allowedMentions = new JsonObject();
        allowedMentions.add("parse", new JsonArray());
        if (!allowedUserIds.isEmpty()) {
            JsonArray users = new JsonArray();
            for (String id : allowedUserIds) {
                users.add(id);
            }
            allowedMentions.add("users", users);
        }
        root.add("allowed_mentions", allowedMentions);
        return root.toString();
    }

    /**
     * The player name if it is a valid Discord webhook username override, else
     * {@code null} to fall back to the webhook's default name. Discord forbids
     * the substrings "discord"/"clyde" (case-insensitive) and caps length at 80.
     */
    static String safeUsername(String playerName) {
        if (playerName == null || playerName.isBlank() || playerName.length() > 80) {
            return null;
        }
        String lower = playerName.toLowerCase(Locale.ROOT);
        if (lower.contains("discord") || lower.contains("clyde")) {
            return null;
        }
        return playerName;
    }

    private static String truncate(String s) {
        if (s == null) return "";
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }
}
