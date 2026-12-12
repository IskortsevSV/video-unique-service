package io.github.iskortsevsv.video.telegram;

import io.github.iskortsevsv.video.dto.ProcessingOptions;
import io.github.iskortsevsv.video.service.VideoProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;

import static io.github.iskortsevsv.video.telegram.VideoHistory.Controls.*;
import static org.junit.jupiter.api.Assertions.*;

/** Проверяет выбор вариантов между заданиями, изоляцию истории и повтор после сбоя. */
class VideoHistoryTest {
    @TempDir Path root;
    private static final ProcessingOptions BASIC = new ProcessingOptions(1.01, .98, true);

    @Test
    void separatesSourceAndChatAndDoesNotSaveRawHashes() throws Exception {
        String source = "a".repeat(64), output = "b".repeat(64);
        var first = new VideoHistory(root, 1, source, "job1", AUTO);
        first.reserve(0, first.choose(0, BASIC, false), .98, output);
        var otherChat = new VideoHistory(root, 2, source, "job2", AUTO);
        var otherSource = new VideoHistory(root, 1, "other", "job3", AUTO);
        for (var other : new VideoHistory[]{otherChat, otherSource}) {
            assertFalse(other.duplicate(0, output));
            assertEquals(BASIC, other.choose(0, BASIC, false).options());
        }
        var repeat = new VideoHistory(root, 1, source, "job4", AUTO);
        assertTrue(repeat.duplicate(0, output));
        assertNotEquals(BASIC.speed(), repeat.choose(0, BASIC, false).options().speed());
        String saved = Files.readString(root.resolve("1.properties"));
        assertFalse(saved.contains(source));
        assertFalse(saved.contains(output));
    }

    @Test
    void keepsExplicitSettingsEvenWhenTheyMatchDefaults() throws Exception {
        var first = new VideoHistory(root, 1, "source", "job1", AUTO);
        first.reserve(0, first.choose(0, BASIC, false), .98, "out");
        for (String caption : new String[]{"", "scale=0.98", "speed=1.01", "speed=1.01 scale=0.98"}) {
            var controls = TelegramHandler.parseCaption(caption, false).controls();
            var history = new VideoHistory(root, 1, "source", "job2", controls);
            var options = history.choose(0, BASIC, false).options();
            assertEquals(caption.contains("speed"), options.speed() == BASIC.speed());
            assertEquals(caption.contains("scale"), options.scale() == BASIC.scale());
            assertTrue(options.mirrorVideo());
        }
    }

    @Test
    void accountsForAllCopiesAndRestoresPreparedChoiceWithoutCountingItTwice() throws Exception {
        var base = new ProcessingOptions(1.04, .94);
        var speeds = new HashSet<Double>();
        var scales = new HashSet<Double>();
        for (String series : new String[]{"first", "second", "third"}) {
            var history = new VideoHistory(root, 1, "source", series, AUTO);
            for (int i = 0; i < 10; i++) {
                var defaults = MediaBatchService.variant(base, i, true, true);
                var choice = history.choose(i, defaults, true);
                if (series.equals("first")) assertEquals(defaults, choice.options());
                assertTrue(speeds.add(choice.options().speed()));
                double scale = choice.options().scale() * VideoProcessor.hardZoom(choice.variantId());
                assertTrue(scale >= .94 * 1.08 && scale <= .94 * 1.14);
                assertTrue(scales.add(scale));
                history.reserve(i, choice, scale, series + i);
                history = new VideoHistory(root, 1, "source", series, AUTO);
                assertEquals(choice, history.choose(i, defaults, true));
                assertFalse(history.duplicate(i, series + i));
                assertTrue(history.duplicate(i + 1, series + i));
                history.reserve(i, choice, scale, series + i);
            }
        }
        assertEquals(30, TelegramStateFiles.read(root.resolve("1.properties")).size());
    }

    @Test
    void recoveryKeepsPolicyFromFirstAcceptanceAndLeavesLegacyJobsAlone() throws Exception {
        var offset = root.resolve("offset");
        var update = new JsonMapper().readTree("{\"update_id\":10}");
        var request = new BotJournal.Snapshot("basic", 3, 1.01, .98);
        var item = new BotJournal(offset).stage(update);
        item.snapshot(request, true, KEEP_SPEED);
        var history = item.history(1, "source");
        var choice = history.choose(0, BASIC, false);
        history.reserve(0, choice, .98, "out");
        item.delivered(1);
        var restored = new BotJournal(offset).stage(update);
        restored.snapshot(request, false, null);
        assertEquals(1, restored.sent());
        assertEquals(choice, restored.history(1, "source").choose(0, BASIC, false));
        var legacy = new BotJournal(offset).stage(new JsonMapper().readTree("{\"update_id\":11}"));
        legacy.snapshot(request, true);
        legacy.snapshot(request, true, AUTO);
        assertNull(legacy.history(1, "source"));
    }

    @Test
    void evictsOldestCopyAndKeepsRecentEntriesAfterRestart() throws Exception {
        var history = new VideoHistory(root, 1, "source", "job1", AUTO);
        var choice = history.choose(0, BASIC, false);
        for (int i = 0; i <= VideoHistory.LIMIT; i++) {
            history.reserve(i, choice, .98, "out" + i);
        }
        var reopened = new VideoHistory(root, 1, "source", "job2", AUTO);
        assertFalse(reopened.duplicate(0, "out0"));
        assertTrue(reopened.duplicate(0, "out1"));
        assertTrue(reopened.duplicate(0, "out" + VideoHistory.LIMIT));
    }

    @Test
    void unreadableHistoryCannotBeSilentlyReplaced() throws Exception {
        var file = root.resolve("1.properties");
        Files.writeString(file, "0=bad");
        assertThrows(IOException.class, () -> new VideoHistory(root, 1, "source", "job", AUTO));
        assertEquals("0=bad", Files.readString(file));
    }
}
