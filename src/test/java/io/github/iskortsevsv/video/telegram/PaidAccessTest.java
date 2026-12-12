package io.github.iskortsevsv.video.telegram;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.nio.file.Path;
import java.time.*;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Проверяет совместимость письма с ботом и восстановление прав и квот после перезапуска. */
class PaidAccessTest {
    @TempDir Path temp;
    private static final String KEY = "t".repeat(32);
    private static final String GOLDEN = "AQAAAAAAAAAAAAAAAAAAACoAAAAAZVPxAAiINQB_qlErfL2hnBufXKw";

    PaidAccess at(int day) {
        return new PaidAccess(temp.resolve("access"), KEY, Clock.fixed(
                Instant.ofEpochSecond(1700000000).plus(Duration.ofDays(day)), ZoneOffset.UTC));
    }

    String voucher(int plan, int order) throws Exception {
        byte[] body = ByteBuffer.allocate(25).put((byte) plan).putLong(0).putLong(order)
                .putLong(1700000000).array();
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(KEY.getBytes(), "HmacSHA256"));
        mac.update("vuniq-paid-v1\0".getBytes());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(ByteBuffer.allocate(41)
                .put(body).put(Arrays.copyOf(mac.doFinal(body), 16)).array());
    }

    @Test void firstAccountOwnsOrderAcrossRestartAndEarlyRenewal() throws Exception {
        var access = at(0);
        assertEquals(GOLDEN, voucher(1, 42));
        assertFalse(access.activate(8, GOLDEN.substring(0, 40) + "a".repeat(15)));
        assertTrue(access.activate(8, GOLDEN));
        assertFalse(at(1).activate(9, GOLDEN));
        assertTrue(at(2).activate(8, GOLDEN));
        assertTrue(at(3).activate(8, voucher(1, 43)));
        var p = access.current(8);
        for (int i = 0; i < 50; i++) assertTrue(access.admit(p.id(), i));
        assertTrue(at(1).admit(p.id(), 49));
        assertFalse(access.admit(p.id(), 51));
        assertTrue(at(28).due().isEmpty());
        assertTrue(at(30).admit(at(30).current(8).id(), 51));
        assertTrue(access.schedule(p).contains(PaidAccess.date(at(31).current(8).end())));
        assertNull(at(60).current(8));
        assertTrue(at(65).activate(8, GOLDEN));
        assertNull(at(65).current(8));
    }

    @Test void privateStartBindsOnlyTheSenderAndRemovesInvitationFromJournal() throws Exception {
        var config = new io.github.iskortsevsv.video.config.TelegramProperties(
                false, "", temp.resolve("offset"), java.util.Set.of());
        var client = mock(TelegramClient.class);
        var users = new BotUserStore(config);
        var handler = new TelegramHandler(client, config, users, mock(BotJobs.class),
                mock(MediaBatchService.class), mock(TelegramFeedback.class), mock(TelegramMaterials.class), at(0),
                new CreativeEditor(client, config));
        var json = new tools.jackson.databind.json.JsonMapper();
        String update = """
                {"update_id":15,"message":{"message_id":1,"from":{"id":8},"chat":{"type":"private","id":8},
                "text":"/start pay_%s"}}
                """.formatted(GOLDEN);
        var foreign = handler.prepareActivation(json.readTree(update.replace("\"from\":{\"id\":8", "\"from\":{\"id\":9")));
        assertEquals("/vuniq_invalid", foreign.path("message").path("text").asText());
        assertNull(at(0).current(8));
        var safe = handler.prepareActivation(json.readTree(update));
        assertFalse(safe.toString().contains(GOLDEN));
        var journal = new BotJournal(config.offsetFile());
        journal.stage(safe);
        handler.handle(journal.pending().getFirst());
        verify(client).screen(eq(8L), contains("Base активен до"), any());
    }

    @Test void reminderIsRetriedAndThenAcknowledgedOnce() throws Exception {
        at(0).activate(8, voucher(1, 42));
        at(1).activate(8, voucher(2, 43));
        assertEquals(CopyAccess.BASE, at(2).current(8).plan());
        assertEquals(CopyAccess.PRO, at(30).current(8).plan());
        assertTrue(at(27).due().isEmpty());
        var client = mock(TelegramClient.class);
        doThrow(new TelegramApiException(1, 503)).doNothing().when(client).message(eq(8L), anyString());
        assertTrue(at(28).due().isEmpty());
        var sender = new PaidAccessReminders(at(58), client);
        sender.sendDue();
        sender.sendDue();
        new PaidAccessReminders(at(59), client).sendDue();
        verify(client, times(2)).message(eq(8L), contains("PRO"));
    }
}
