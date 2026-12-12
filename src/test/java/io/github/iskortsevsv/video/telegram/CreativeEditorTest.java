package io.github.iskortsevsv.video.telegram;

import io.github.iskortsevsv.video.config.TelegramProperties;
import io.github.iskortsevsv.video.dto.VideoEdit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Изоляция персональных черновиков, счётчик Base и восстановление подтверждённого экспорта. */
class CreativeEditorTest {
    @TempDir Path temp;
    private final JsonMapper json = new JsonMapper();
    private final TelegramClient client = mock(TelegramClient.class);

    private TelegramProperties config() {
        return new TelegramProperties(true, "1:fake", temp.resolve("offset"), Set.of(),
                8081, null, Set.of(), false, false, Set.of(), Set.of(42L, 43L));
    }

    @Test
    void requiresPreviewAndConsumesOnlyAcceptedExport() throws Exception {
        var editor = new CreativeEditor(client, config());
        var menu = new AtomicReference<JsonNode>();
        when(client.filePrompt(eq(42L), anyString())).thenReturn(10L);
        when(client.screen(eq(42L), anyString(), any())).thenAnswer(call -> {
            menu.set(json.valueToTree((Object) call.getArgument(2)));
            return 15L;
        });
        var submissions = new ArrayList<BotJournal.Snapshot>();
        CreativeEditor.Submit submit = submissions::add;
        var button = json.readTree("{\"from\":{\"is_bot\":true}}");
        var source = json.readTree("""
                {"message_id":19,"reply_to_message":{"message_id":10,"from":{"is_bot":true},
                "text":"🎞 Creative · запрос"},"video":{"file_id":"input","file_size":1024}}
                """);
        editor.handle(42, button, "/creative", false, "period", false, submit);
        assertThrows(IllegalArgumentException.class,
                () -> editor.handle(43, source, "", false, "period", false, submit));
        editor.handle(42, source, "", false, "period", false, submit);
        var first = menu.get().path("inline_keyboard").get(0).get(1).path("callback_data").asText();
        editor.handle(42, button, first, true, "period", false, submit);
        String action = menu.get().path("inline_keyboard").get(0).get(0).path("callback_data").asText();
        String prefix = action.substring(0, action.lastIndexOf(':') + 1);
        assertThrows(IllegalArgumentException.class,
                () -> editor.handle(42, button, prefix + "export", true, "period", false, submit));
        editor.handle(42, button, prefix + "preview", true, "period", false, submit);
        var preview = submissions.getFirst();
        assertTrue(preview.creative().preview());
        assertEquals("", preview.basePeriod());
        String confirm = "cr:" + preview.creative().revision() + ":export";
        editor.handle(42, button, confirm, true, "period", false, request -> false);
        editor.handle(42, button, confirm, true, "period", false, submit);
        assertThrows(IllegalArgumentException.class,
                () -> editor.handle(42, button, confirm, true, "period", false, submit));
        assertEquals(2, submissions.size());
        var export = submissions.getLast();
        assertFalse(export.creative().preview());
        assertEquals("period", export.basePeriod());
        assertEquals(19, export.creative().source());
        assertEquals("0-5", export.edit().ranges());
        assertEquals(1, export.copies());
    }

    @Test
    void restartRestoresFrozenExportAndPreservesUncertainDelivery() throws Exception {
        var offset = config().offsetFile();
        String key = "a".repeat(32);
        var plan = new CreativePlan(19, "source", "Новый урок", "speech", true, false, key);
        var expected = new BotJournal.Snapshot("creative", 1, 1, 1, false,
                "period", false, VideoEdit.parse("4-7,1-3"), plan);
        String confirm = "cr:" + key + ":export";
        var update = json.readTree("""
                {"update_id":100,"callback_query":{"data":"%s","message":{"from":{"is_bot":true}}}}
                """.formatted(confirm));
        var item = new BotJournal(offset).stage(update);
        item.snapshot(expected);
        item.sending(true);
        var replay = new BotJournal(offset).stage(update);
        BotJournal.set(replay);
        try {
            var editor = new CreativeEditor(client, config());
            var requests = new ArrayList<BotJournal.Snapshot>();
            editor.handle(42, update.path("callback_query").path("message"), confirm, true, "", true, requests::add);
            assertEquals(java.util.List.of(expected), requests);
            assertTrue(BotJournal.uncertain());
            assertFalse(expected.toString().contains("Новый урок"));
            assertFalse(expected.toString().contains("speech"));
        } finally {
            BotJournal.set(null);
        }
    }

    @Test
    void pilotDisabledByDefault() {
        var disabled = new TelegramProperties(true, "1:fake", temp.resolve("offset"), Set.of());
        assertFalse(new CreativeEditor(client, disabled).enabled(42));
    }
}
