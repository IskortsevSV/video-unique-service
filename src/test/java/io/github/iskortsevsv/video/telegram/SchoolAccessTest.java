package io.github.iskortsevsv.video.telegram;

import io.github.iskortsevsv.video.config.TelegramProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** Проверяет сроки, монотонность зачисления и единственного владельца приглашения. */
class SchoolAccessTest {
    @TempDir Path directory;
    private static final String KEY = "a-test-integration-key-of-at-least-32-characters";
    private static final Instant NOW = Instant.parse("2026-12-06T12:00:00Z");
    private static final Instant END = NOW.plus(Duration.ofDays(30));

    private SchoolAccess at(Instant now) throws Exception {
        return new SchoolAccess(directory, KEY, "VUniq_bot", Clock.fixed(now, ZoneOffset.UTC));
    }

    private SchoolAccess.Enrollment active(long version, Instant end) {
        return new SchoolAccess.Enrollment(version, SchoolAccess.Status.ACTIVE, NOW, end);
    }

    private String payload(SchoolAccess.Receipt receipt) {
        return receipt.activationUrl().split("start=")[1];
    }

    @Test
    void versionRetriesExpiryReissueAndBindingSurviveRestart() throws Exception {
        var access = at(NOW);
        var first = access.sync(1, active(1, END));
        assertEquals(first, access.sync(1, active(1, END)));
        var expired = at(NOW.plus(Duration.ofHours(48)));
        assertFalse(expired.activate(payload(first), 42));
        assertNull(expired.sync(1, active(1, END)).activationUrl());
        var next = expired.sync(1, active(2, END));
        assertFalse(expired.activate(payload(first), 42));
        assertTrue(expired.activate(payload(next), 42));
        var restarted = at(NOW.plus(Duration.ofDays(7)));
        assertTrue(restarted.activate(payload(next), 42));
        assertFalse(restarted.activate(payload(next), 43));
        assertEquals(END, restarted.activeUntil(42).orElseThrow());
        assertTrue(at(END).activeUntil(42).isEmpty());
        assertTrue(at(NOW.minusSeconds(1)).activeUntil(42).isEmpty());
        assertNull(restarted.sync(1, active(2, END)).activationUrl());
    }

    @Test
    void firstClaimIsAllowedJustBeforeDeadlineButNeverBeforeCourseStart() throws Exception {
        var access = at(NOW);
        var future = new SchoolAccess.Enrollment(1, SchoolAccess.Status.ACTIVE, NOW.plusSeconds(3600), END);
        var token = payload(access.sync(1, future));
        var other = payload(access.sync(2, future));
        assertFalse(access.activate(token, 42));
        var deadline = NOW.plus(Duration.ofHours(48));
        assertTrue(at(deadline.minusNanos(1)).activate(token, 42));
        assertFalse(at(deadline).activate(other, 43));
        assertTrue(at(deadline).activeUntil(42).isPresent());
        assertNull(access.sync(3, new SchoolAccess.Enrollment(1, SchoolAccess.Status.ACTIVE,
                deadline, END)).activationUrl());
    }

    @Test
    void delayedEventsAndRevocationPreserveIndependentEnrollment() throws Exception {
        var access = at(NOW);
        var first = access.sync(1, active(1, END));
        assertTrue(access.activate(payload(first), 42));
        assertTrue(access.activate(payload(access.sync(2, active(1, END))), 42));
        Instant later = END.plusSeconds(86400);
        access.sync(1, active(2, later));
        assertEquals(later, access.activeUntil(42).orElseThrow());
        var revoked = new SchoolAccess.Enrollment(3, SchoolAccess.Status.REVOKED, NOW, later);
        access.sync(1, revoked);
        assertEquals(3L, access.sync(1, active(2, later)).version());
        assertThrows(IllegalStateException.class, () -> access.sync(1, active(3, END)));
        assertEquals(END, access.activeUntil(42).orElseThrow());
        access.sync(2, revoked);
        assertTrue(access.activeUntil(42).isEmpty());
    }

    @Test
    void restartOnlyReadsCurrentEnrollmentFiles() throws Exception {
        var access = at(NOW);
        assertTrue(access.activate(payload(access.sync(1, active(1, END))), 42));
        Path current = directory.resolve("1.json");
        Files.copy(current, directory.resolve("1.backup.json"));
        access.sync(1, new SchoolAccess.Enrollment(2, SchoolAccess.Status.REVOKED, NOW, END));
        Files.writeString(directory.resolve("notes.json"), "{}");
        var restarted = at(NOW);
        assertTrue(restarted.activeUntil(42).isEmpty());
        assertEquals(2L, restarted.sync(1, active(1, END)).version());
        Files.copy(current, directory.resolve("2.json"));
        assertThrows(IOException.class, () -> at(NOW));
    }

    @Test
    void startAddressedToAnotherBotLeavesInvitationAvailable() throws Exception {
        var access = at(NOW);
        var token = payload(access.sync(1, active(1, END)));
        var config = new TelegramProperties(false, "", directory.resolve("offset"), Set.of());
        var handler = new TelegramHandler(null, config, null, null, null, null, null, access);
        var json = new JsonMapper();
        String update = """
                {"update_id":1,"message":{"message_id":7,"chat":{"type":"private","id":%d},"text":"/start@%s %s"}}
                """;
        var wrong = json.readTree(update.formatted(41, "Other_bot", token));
        assertTrue(TelegramHandler.schoolStart(wrong));
        assertEquals("/school_invite_unavailable",
                handler.prepareSchoolStart(wrong).path("message").path("text").asText());
        assertTrue(access.activeUntil(41).isEmpty());
        var correct = json.readTree(update.formatted(42, "vuniq_BOT", token));
        assertEquals("/start", handler.prepareSchoolStart(correct).path("message").path("text").asText());
        assertEquals(END, access.activeUntil(42).orElseThrow());
    }

    @Test
    void concurrentClaimsHaveOneOwner() throws Exception {
        var access = at(NOW);
        var token = payload(access.sync(1, active(1, END)));
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { start.await(); return access.activate(token, 11); });
            var b = pool.submit(() -> { start.await(); return access.activate(token, 12); });
            start.countDown();
            assertNotEquals(a.get(), b.get());
        }
    }

    @Test
    void journalReplaysOnlyReplyAfterBindingEvenWhenTelegramResubmitsOriginal() throws Exception {
        var access = at(NOW);
        var token = payload(access.sync(1, active(1, END)));
        Path offset = directory.resolve("offset");
        var config = new TelegramProperties(false, "", offset, Set.of(42L));
        var handler = new TelegramHandler(null, config, null, null, null, null, null, access);
        String message = """
                {"update_id":%d,"message":{"message_id":7,"chat":{"type":"%s","id":%d},"text":"/start %s"}}
                """;
        var json = new JsonMapper();
        var journal = new BotJournal(offset);
        for (String forbidden : new String[]{message.formatted(1, "private", 43, token),
                message.formatted(2, "group", 42, token)}) {
            journal.stage(json.readTree(forbidden), handler::prepareSchoolStart);
        }
        assertTrue(access.activeUntil(42).isEmpty());
        var original = json.readTree(message.formatted(3, "private", 42, token));
        var first = journal.stage(original, handler::prepareSchoolStart);
        assertEquals("/start", first.update().path("message").path("text").asText());
        var restored = new BotJournal(offset);
        assertTrue(at(NOW).activeUntil(42).isPresent());
        var reply = json.readTree("""
                {"update_id":4,"message":{"text":"Спасибо","reply_to_message":{
                  "text":"/start %1$s","document":{"file_name":"%1$s.mp4","file_id":"telegram-file"},
                  "reply_markup":{"inline_keyboard":[[{"text":"Ссылка","callback_data":"%1$s"}]]}}}}
                """.formatted(token));
        restored.stage(reply);
        var stored = restored.stage(reply).update().path("message");
        assertEquals("Спасибо", stored.path("text").asText());
        assertEquals("telegram-file", stored.path("reply_to_message").path("document").path("file_id").asText());
        assertEquals(4, restored.pending().size());
        assertFalse(restored.pending().toString().contains(token));
        var repeated = restored.stage(original, ignored -> fail("Already prepared"));
        assertEquals(first.update(), repeated.update());
    }

    @Test
    void failedSaveDoesNotClaimInvitationInMemory() throws Exception {
        var access = at(NOW);
        String token = payload(access.sync(1, active(1, END)));
        var blockedTemp = Files.createDirectory(directory.resolve("1.tmp"));
        assertThrows(IOException.class, () -> access.activate(token, 42));
        assertTrue(access.activeUntil(42).isEmpty());
        Files.delete(blockedTemp);
        assertTrue(access.activate(token, 43));
        assertFalse(access.activate(token, 42));
    }

    @Test
    void disabledIntegrationAndMalformedLinksAreRejected() throws Exception {
        var access = at(NOW);
        var disabled = new SchoolAccess(directory, "", "VUniq_bot", Clock.systemUTC());
        assertFalse(disabled.authorized("Bearer "));
        assertFalse(access.authorized(null));
        assertFalse(access.authorized("Bearer other"));
        assertTrue(access.authorized("Bearer " + KEY));
        assertFalse(access.activate("edu_invalid", 42));
        assertThrows(IllegalArgumentException.class, () -> access.sync(1, active(1, NOW)));
    }
}
