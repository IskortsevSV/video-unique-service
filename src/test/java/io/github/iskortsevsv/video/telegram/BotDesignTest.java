package io.github.iskortsevsv.video.telegram;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyBoolean;
import static org.mockito.Mockito.anyLong;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.contains;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import io.github.iskortsevsv.video.config.TelegramProperties;
import io.github.iskortsevsv.video.config.VideoProperties;
import io.github.iskortsevsv.video.dto.ProcessingOptions;
import io.github.iskortsevsv.video.service.HashService;
import io.github.iskortsevsv.video.service.PhotoProcessor;
import io.github.iskortsevsv.video.service.VideoProcessor;
import io.github.iskortsevsv.video.service.VideoService;

/** Проверяет настройки, экраны и обработку результатов Telegram-бота. */
class BotDesignTest {
    @TempDir Path directory;

    TelegramProperties config() {
        return new TelegramProperties(false, "", directory.resolve("offset"), Set.of());
    }

    @Test
    void persistsSettingsAndResetsMonthlyStatistics() throws Exception {
        var november =
                Clock.fixed(Instant.parse("2026-11-30T12:00:00Z"), ZoneId.of("Europe/Moscow"));
        var users = new BotUserStore(config(), november);
        assertEquals(3, users.get(42).photoCopies());
        users.settings(42, "hard", 3, 10, true);
        users.delivered(42, true);
        users.delivered(42, false);
        var restored = new BotUserStore(config(), november).get(42);
        assertTrue(restored.hard());
        assertTrue(restored.mirrorVideo());
        assertEquals(1, restored.originals());
        assertEquals(2, restored.results());
        var december =
                new BotUserStore(
                                config(),
                                Clock.fixed(
                                        Instant.parse("2026-11-30T21:00:00Z"),
                                        ZoneId.of("Europe/Moscow")))
                        .get(42);
        assertEquals(0, december.originals());
        assertEquals(10, december.photoCopies());
        assertTrue(december.hard());
        assertTrue(december.mirrorVideo());
        assertThrows(IllegalArgumentException.class, () -> users.settings(42, "hard", 3, 11, true));
    }

    @Test
    void callbackSettingsAndPaymentStub() throws Exception {
        var client = mock(TelegramClient.class);
        var jobs = mock(BotJobs.class);
        var batches = mock(MediaBatchService.class);
        var users = new BotUserStore(config());
        var handler = TelegramTestSupport.handler(client, config(), users, jobs, batches);
        var mapper = new JsonMapper();
        for (String action : List.of("mode:hard", "photo:2", "pay:pro")) {
            handler.handle(
                    mapper.readTree(
                            "{\"callback_query\":{\"id\":\"cb\",\"from\":{\"id\":42},\"data\":\""
                                    + action
                                    + "\",\"message\":{\"message_id\":8,\"chat\":{\"id\":42,\"type\":\"private\"}}}}"));
        }
        assertTrue(users.get(42).hard());
        assertEquals(2, users.get(42).photoCopies());
        verify(client, times(3)).answer("cb");
        verify(client).screen(eq(42L), contains("Деньги не списываются"), any());
        verifyNoInteractions(jobs, batches);
        assertTrue(BotScreens.home("<test>").contains("&lt;test&gt;"));
        assertTrue(
                BotScreens.subscription(users.get(42), CopyAccess.BASIC)
                        .contains("Ограничения по исходникам отключены"));
    }

    @Test
    void boundedQueueAndOneJobPerChat() throws Exception {
        var jobs = new BotJobs();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            assertTrue(
                    jobs.submit(
                            1,
                            () -> {
                                entered.countDown();
                                try {
                                    release.await();
                                } catch (InterruptedException ex) {
                                    Thread.currentThread().interrupt();
                                }
                            }));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertFalse(jobs.submit(1, () -> {}));
            assertTrue(jobs.submit(2, () -> {}));
            assertTrue(jobs.submit(3, () -> {}));
            assertFalse(jobs.submit(4, () -> {}));
        } finally {
            release.countDown();
            jobs.stop();
        }
    }

    @Test
    void photoBatchDownloadsOnceAndCleansFilesAndCountsDeliveredCopies() throws Exception {
        Path source = directory.resolve("source.png");
        var picture = new BufferedImage(100, 80, BufferedImage.TYPE_INT_RGB);
        var graphics = picture.createGraphics();
        graphics.setColor(java.awt.Color.ORANGE);
        graphics.fillRect(0, 0, 100, 80);
        graphics.dispose();
        ImageIO.write(picture, "png", source.toFile());
        var client = mock(TelegramClient.class);
        var users = new BotUserStore(config());
        var hashes = new HashService();
        List<Path> workspaces = new ArrayList<>();
        Set<String> results = new HashSet<>();
        doAnswer(
                        call -> {
                            Path destination = call.getArgument(1);
                            workspaces.add(destination.getParent());
                            Files.copy(source, destination);
                            return null;
                        })
                .when(client)
                .download(anyString(), any());
        doAnswer(
                        call -> {
                            Path output = call.getArgument(2);
                            assertTrue(Files.exists(output));
                            results.add(hashes.sha256(output));
                            assertNotNull(ImageIO.read(output.toFile()));
                            assertTrue(call.getArgument(5).toString().contains("fb:"));
                            return null;
                        })
                .when(client)
                .result(anyLong(), anyLong(), any(), anyString(), eq(true), any());
        var videos = mock(VideoProcessor.class);
        var service =
                new VideoService(
                        videos, hashes, new VideoProperties("f", "p", Duration.ofSeconds(10), 1));
        var batches =
                new MediaBatchService(client, service, videos, new PhotoProcessor(), hashes, users, new FeedbackStore(config()));
        batches.run(42, 1, 2, "photo", true, new BotJournal.Snapshot("basic", 3, 1.01, .98));
        assertEquals(3, results.size());
        assertEquals(1, users.get(42).originals());
        assertEquals(3, users.get(42).results());
        verify(client, times(1)).download(eq("photo"), any());
        assertFalse(Files.exists(workspaces.getFirst()));
        verify(client).edit(eq(42L), eq(2L), contains("Копия 3/3: Завершено"), any());
        verifyNoInteractions(videos);
    }

    @Test
    void hardV3KeepsFramingWhileLegacySeriesStillChangeScale() {
        var defaults = new ProcessingOptions(1.04, .94, true);
        for (int i = 0; i < 10; i++) {
            var actual = MediaBatchService.variant(defaults, i, true, true);
            assertEquals(.94, actual.scale());
            assertTrue(actual.mirrorVideo());
            assertEquals(1.04 + .006 * i, actual.speed(), .00001);
        }
        assertEquals(.886, MediaBatchService.variant(defaults, 9, true, false).scale());
        var basic = new ProcessingOptions(1.01, .98);
        assertEquals(MediaBatchService.variant(basic, 9, false, false),
                MediaBatchService.variant(basic, 9, false, true));
    }

    @Test
    void variantsStayValidAtBoundsAndAreDifferent() {
        for (var base : List.of(new ProcessingOptions(.5, .5), new ProcessingOptions(2, 1))) {
            Set<ProcessingOptions> variants = new HashSet<>();
            for (int i = 0; i < 10; i++) {
                variants.add(MediaBatchService.variant(base, i, true, true));
            }
            assertEquals(10, variants.size());
        }
    }

    @Test
    void retriesAnIdenticalFileAndNeverSendsAnExhaustedDuplicate() throws Exception {
        var client = mock(TelegramClient.class);
        var videos = mock(VideoProcessor.class);
        var hashes = new HashService();
        var users = new BotUserStore(config());
        var service = new VideoService(videos, hashes, new VideoProperties("f", "p", Duration.ofSeconds(10), 1));
        var batches = new MediaBatchService(client, service, videos, new PhotoProcessor(), hashes, users,
                new FeedbackStore(config()));
        doAnswer(call -> {
            Files.writeString(call.getArgument(1, Path.class), "same source");
            return null;
        }).when(client).download(anyString(), any());
        List<String> variants = new ArrayList<>();
        doAnswer(call -> {
            variants.add(call.getArgument(6));
            Files.writeString(call.getArgument(1, Path.class), variants.size() == 3 ? "fresh" : "identical");
            return .98;
        }).when(videos).process(any(), any(), any(), anyBoolean(), any(), any(), any(), eq(true));
        var journal = new BotJournal(directory.resolve("offset"));
        for (int i = 1; i <= 3; i++) {
            var item = journal.stage(new JsonMapper().readTree("{\"update_id\":" + i + "}"));
            var profile = item.snapshot(new BotJournal.Snapshot("basic", 1, 1.01, .98),
                    true, VideoHistory.Controls.AUTO);
            BotJournal.set(item);
            try {
                batches.run(42, i, 9, "video", false, profile);
            } finally {
                BotJournal.set(null);
            }
            assertEquals(i == 3 ? 0 : 1, item.sent());
        }
        assertEquals(6, variants.size());
        assertEquals(6, new HashSet<>(variants).size());
        assertEquals(2, users.get(42).results());
        verify(client, times(2)).result(eq(42L), anyLong(), any(), anyString(), eq(false), any());
        verify(client).message(eq(42L), contains("Такая копия уже была"));
    }

    @Test
    void failedDeliveryDoesNotCountAndRemovesWorkspace() throws Exception {
        var client = mock(TelegramClient.class);
        var users = new BotUserStore(config());
        var hashes = new HashService();
        var videos = mock(VideoProcessor.class);
        List<Path> inputs = new ArrayList<>();
        doAnswer(
                        call -> {
                            Path path = call.getArgument(1);
                            inputs.add(path);
                            Files.writeString(path, "input");
                            return null;
                        })
                .when(client)
                .download(anyString(), any());
        doAnswer(
                        call -> {
                            Files.writeString(call.getArgument(1), "output");
                            return .98;
                        })
                .when(videos)
                .process(any(), any(), any(), anyBoolean(), any(), any(), any(), eq(true));
        doThrow(new TelegramApiException(5))
                .when(client)
                .result(anyLong(), anyLong(), any(), anyString(), anyBoolean(), any());
        var service =
                new VideoService(
                        videos, hashes, new VideoProperties("f", "p", Duration.ofSeconds(10), 1));
        new MediaBatchService(client, service, videos, new PhotoProcessor(), hashes, users, new FeedbackStore(config()))
                .run(42, 1, 2, "video", false, new BotJournal.Snapshot("basic", 3, 1.01, .98));
        assertEquals(0, users.get(42).originals());
        assertEquals(0, users.get(42).results());
        assertFalse(Files.exists(inputs.getFirst().getParent()));
        verify(client).edit(eq(42L), eq(2L), contains("Не завершено"), any());
        verify(client, never()).screen(anyLong(), contains("Все копии отправлены"), any());
    }
}
