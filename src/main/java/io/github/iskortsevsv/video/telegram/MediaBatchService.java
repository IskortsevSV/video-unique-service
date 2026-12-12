package io.github.iskortsevsv.video.telegram;

import io.github.iskortsevsv.video.dto.ProcessingOptions;
import io.github.iskortsevsv.video.service.CreativeOverlay;
import io.github.iskortsevsv.video.service.HashService;
import io.github.iskortsevsv.video.service.PhotoProcessor;
import io.github.iskortsevsv.video.service.VideoComparison;
import io.github.iskortsevsv.video.service.VideoProcessor;
import io.github.iskortsevsv.video.service.VideoService;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

/** Организует скачивание, создание и отправку нескольких копий медиа. */
@Service
@ConditionalOnProperty(name = "telegram.enabled", havingValue = "true")
public class MediaBatchService {
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(MediaBatchService.class);
    private final TelegramClient client;
    private final VideoService service;
    private final VideoProcessor videos;
    private final PhotoProcessor photos;
    private final HashService hashes;
    private final BotUserStore users;
    private final FeedbackStore feedback;

    public MediaBatchService(
            TelegramClient client,
            VideoService service,
            VideoProcessor videos,
            PhotoProcessor photos,
            HashService hashes,
            BotUserStore users, FeedbackStore feedback) {
        this.client = client;
        this.service = service;
        this.videos = videos;
        this.photos = photos;
        this.hashes = hashes;
        this.users = users;
        this.feedback = feedback;
    }

    /** Скачивает исходник, последовательно создаёт и отправляет копии, сообщая прогресс. */
    public void run(
            long chat,
            long reply,
            long progressMessage,
            String fileId,
            boolean photo,
            BotJournal.Snapshot profile) {
        var base = new ProcessingOptions(profile.speed(), profile.scale(), profile.mirrorVideo());
        var creative = profile.creative();
        boolean preview = creative != null && creative.preview();
        boolean dubbed = creative != null && !creative.voice().isEmpty();
        if (creative != null && BotJournal.sent() > 0) {
            return;
        }
        if (BotJournal.uncertain()) {
            client.message(
                    chat,
                    "⚠️ После сбоя неизвестно, была ли отправлена последняя копия. Проверьте чат:"
                        + " если её нет, отправьте исходный файл повторно. Автоматический повтор"
                        + " отключён, чтобы не создать дубликат.");
            return;
        }
        try (var progress = new BatchProgress(client, chat, progressMessage, profile.copies())) {
            try {
                service.withInput(
                        path -> {
                            if (profile.pro()) client.download(fileId, path, true);
                            else client.download(fileId, path);
                        },
                        (input, workspace) -> {
                            String before = hashes.sha256(input);
                            Set<String> seen = new HashSet<>();
                            var info = !photo && BotJournal.sent() < profile.copies()
                                    ? videos.probe(input) : null;
                            if (info != null && !profile.edit().parts().isEmpty()) {
                                info = info.edited(profile.edit());
                            }
                            String variantKey = photo ? null : BotJournal.variantKey();
                            String version = photo ? "photo-v1" : BotJournal.videoVersion();
                            boolean useV3 = version.equals("video-v3");
                            var item = BotJournal.current();
                            var history = useV3 && creative == null && item != null && BotJournal.sent() < profile.copies()
                                    ? item.history(chat, before) : null;
                            var comparison = useV3 && !preview && info != null
                                    ? videos.comparison(workspace, input, dubbed
                                            ? new VideoProcessor.VideoInfo(false, info.durationSeconds(), info.edit())
                                            : info) : null;
                            for (int i = 0; i < profile.copies(); i++) {
                                if (i < BotJournal.sent()) {
                                    progress.state(i, "Завершено ✅");
                                    continue;
                                }
                                if (Thread.currentThread().isInterrupted()) {
                                    throw new java.io.IOException("Interrupted");
                                }
                                int index = i;
                                var defaults = variant(base, i, profile.hard(), useV3);
                                var choice = history == null
                                        ? new VideoHistory.Choice(defaults, variantKey == null ? null : variantKey + "-" + i)
                                        : history.choose(i, defaults, profile.hard());
                                var options = choice.options();
                                String after = null;
                                double scale = options.scale();
                                var output =
                                        workspace.file(
                                                "VUniq-" + (i + 1) + (photo ? ".jpg" : ".mp4"));
                                progress.state(i, "Обработка ⚙️");
                                if (photo) {
                                    photos.process(
                                            input, output, options.scale(), profile.hard(), i + 1);
                                } else if (creative != null) {
                                    Path voice = null;
                                    if (dubbed) {
                                        voice = workspace.file("creative-audio");
                                        client.download(creative.voice(), voice);
                                        if (Files.size(voice) > 20_000_000) {
                                            throw new IllegalArgumentException("Для озвучки доступно до 20 МБ.");
                                        }
                                    }
                                    var overlay = new CreativeOverlay(CreativeOverlay.title(workspace, creative.title()),
                                            voice, creative.mix(), preview);
                                    videos.creative(input, output, info, overlay, percent ->
                                            progress.state(index, "Creative · " + percent + "%"));
                                    if (preview) {
                                        client.checkOutputSize(output);
                                        sendWithRetry(chat, reply, output,
                                                "🎞 Предпросмотр Creative · до 480 пикселей\n"
                                                        + "Проверьте сцены, титр и звук. Экспорт создаст один MP4 "
                                                        + "в исходном разрешении с округлением до чётных размеров.",
                                                false, creative.previewKeys());
                                        BotJournal.delivered(1);
                                        progress.state(i, "Предпросмотр готов");
                                        return;
                                    }
                                } else {
                                    var rendered = render(input, output, info, choice, profile.hard(), useV3,
                                            index, progress, history, before);
                                    scale = rendered.scale();
                                    choice = rendered.choice();
                                    after = rendered.hash();
                                }
                                if (after == null) after = hashes.sha256(output);
                                if (after.equals(before) || !seen.add(after)) {
                                    throw new IllegalArgumentException(
                                            "Не удалось получить разные копии этого файла."
                                                    + " Попробуйте другие настройки.");
                                }
                                VideoComparison.Result result = null;
                                if (comparison != null) {
                                    progress.state(i, "Сравнение с исходником");
                                    result = comparison.compare(output, options.speed(), options.mirrorVideo());
                                }
                                progress.state(i, "Отправка 📤");
                                String caption = photo
                                        ? photoCaption(i + 1, profile, before, after, options.scale())
                                        : videoCaption(i + 1, profile);
                                client.checkOutputSize(output);
                                if (history != null) history.reserve(i, choice, scale, after);
                                String feedbackId = feedback.prepare(chat, reply, i + 1, photo,
                                        profile.mode(), version, useV3
                                                ? new FeedbackStore.Export(variantKey, options, scale,
                                                        !profile.edit().parts().isEmpty(), result) : null);
                                sendWithRetry(chat, reply, output, caption, photo,
                                        TelegramFeedback.resultButton(feedbackId));
                                BotJournal.delivered(i + 1);
                                try {
                                    feedback.delivered(feedbackId, chat);
                                } catch (java.io.IOException ex) {
                                    LOG.warn("Could not confirm feedback delivery; a callback can recover it");
                                }
                                progress.state(i, "Завершено ✅");
                                users.delivered(chat, i == 0);
                                Files.deleteIfExists(output);
                            }
                        });
                if (preview) {
                    return;
                }
                var current = users.get(chat);
                client.screen(
                        chat,
                        "✅ <b>Готово! Все копии отправлены.</b>\n\n"
                                + "В этом месяце: "
                                + current.originals()
                                + " исходников и "
                                + current.results()
                                + " копий.\n"
                                + (profile.pro() || !profile.basePeriod().isEmpty() ? "Срок доступа — в /subscription."
                                        : current.originals() < 3
                                        ? "🎁 В демонстрационном счётчике осталось "
                                                + (3 - current.originals())
                                                + " из 3 исходников."
                                        : "🎁 Демонстрационные 3 исходника использованы. Тестовый"
                                                + " доступ остаётся бесплатным.")
                                + "\n\nОтправь следующий файл или измени настройки 👇",
                        BotScreens.homeKeys(creative != null));
            } catch (Exception ex) {
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                progress.failRemaining();
                if (ex instanceof TelegramApiException api && api.permanent()) {
                    throw api;
                }
                String detail =
                        BotJournal.uncertain()
                                ? "Не удалось подтвердить доставку последней копии. Проверьте чат"
                                        + " перед повторной отправкой исходника."
                                : ex instanceof IllegalArgumentException
                                        ? ex.getMessage()
                                        : "Не удалось завершить все копии. Уже отправленные"
                                                + " доступны в чате. Попробуйте позже или отправьте"
                                                + " меньший файл.";
                // If notification fails, keep the journal entry so it can be retried.
                client.message(chat, "⚠️ " + detail);
            }
        }
    }

    private record Rendered(VideoHistory.Choice choice, double scale, String hash) {}

    /** Дополнительное кодирование требуется только при точном совпадении готового файла. */
    private Rendered render(Path input, Path output, VideoProcessor.VideoInfo info, VideoHistory.Choice choice,
            boolean hard, boolean useV3, int index, BatchProgress progress, VideoHistory history, String before)
            throws java.io.IOException {
        for (int attempt = 0; attempt < 3; attempt++) {
            var candidate = attempt == 0 ? choice
                    : new VideoHistory.Choice(choice.options(), choice.variantId() + "-retry-" + attempt);
            double scale = videos.process(input, output, candidate.options(), hard,
                    percent -> progress.state(index, "Обработка ⚙️\n[" + "■".repeat(percent / 10)
                            + "□".repeat(10 - percent / 10) + "] " + percent + "%"),
                    info, candidate.variantId(), useV3);
            String hash = hashes.sha256(output);
            if (history == null || (!hash.equals(before) && !history.duplicate(index, hash))) {
                return new Rendered(candidate, scale, hash);
            }
        }
        throw new IllegalArgumentException("Такая копия уже была. Попробуйте изменить настройки или монтаж.");
    }

    private void sendWithRetry(
            long chat, long reply, java.nio.file.Path output, String caption, boolean photo, Object keyboard)
            throws java.io.IOException {
        for (int attempt = 0; ; attempt++) {
            BotJournal.sending(true);
            try {
                client.result(chat, reply, output, caption, photo, keyboard);
                return;
            } catch (TelegramApiException ex) {
                if (ex.permanent()) {
                    BotJournal.sending(false);
                    throw ex;
                }
                if (!ex.rateLimited()) {
                    throw ex;
                }
                // A 429 response confirms that this attempt was rejected.
                BotJournal.sending(false);
                if (attempt >= 2) {
                    throw ex;
                }
                try {
                    Thread.sleep(ex.retrySeconds() * 1000L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new java.io.IOException("Delivery retry interrupted");
                }
            }
        }
    }

    private static String videoCaption(int copy, BotJournal.Snapshot profile) {
        String mode = profile.creative() != null ? "🎞 Creative" : profile.hard() ? "🔥 Hard" : "Basic";
        return "✨ <b>Видео · копия " + copy + "/" + profile.copies() + "</b>\nРежим: " + mode;
    }

    private static String photoCaption(int copy, BotJournal.Snapshot profile,
            String before, String after, double scale) {
        return "✨ <b>Фото · копия " + copy + "/" + profile.copies() + "</b>\nРежим: "
                + (profile.hard() ? "🔥 Hard" : "Basic")
                + "\n\n▫️ SHA-256 до:\n<code>" + before + "</code>\n▫️ SHA-256 после:\n<code>"
                + after + "</code>\n\nМасштаб: " + scale + "x\nЧёрные поля — результат масштаба. "
                + "\n✅ Обработка завершена.\nРазные хеши не гарантируют уникальность для соцсетей.";
    }

    static ProcessingOptions variant(ProcessingOptions base, int index, boolean hard, boolean useV3) {
        double step = (hard ? .006 : .003) * index;
        double speed = base.speed() + step <= 2 ? base.speed() + step : base.speed() - step;
        double scale = base.scale() - step >= .5 ? base.scale() - step : base.scale() + step;
        if (hard && useV3) {
            // Приближение уже меняется с ключом копии. Дополнительное уменьшение возвращало поля.
            scale = base.scale();
        }
        return new ProcessingOptions(
                Math.round(speed * 10000) / 10000.0, Math.round(scale * 10000) / 10000.0, base.mirrorVideo());
    }
}
