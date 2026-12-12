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
import java.util.Locale;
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
                                var options = variant(base, i, profile.hard(), useV3);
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
                                    scale = videos.process(
                                            input,
                                            output,
                                            options,
                                            profile.hard(),
                                            percent ->
                                                    progress.state(
                                                            index,
                                                            "Обработка ⚙️\n["
                                                                    + "■".repeat(percent / 10)
                                                                    + "□".repeat(10 - percent / 10)
                                                                    + "] "
                                                                    + percent
                                                                    + "%"),
                                            info,
                                            variantKey == null ? null : variantKey + "-" + i, useV3);
                                }
                                String after = hashes.sha256(output);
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
                                String caption =
                                        "✨ <b>"
                                                + (photo ? "Фото" : "Видео")
                                                + " · копия "
                                                + (i + 1)
                                                + "/"
                                                + profile.copies()
                                                + "</b>\nРежим: "
                                                + (creative != null ? "🎞 Creative" : profile.hard() ? "🔥 Hard" : "Basic")
                                                + (useV3 ? " · " + version : "")
                                                + (profile.edit().parts().isEmpty() ? ""
                                                        : "\nМонтаж, с · " + profile.edit().ranges())
                                                + "\n\n▫️ SHA-256 до:\n<code>"
                                                + before
                                                + "</code>\n▫️ SHA-256 после:\n<code>"
                                                + after
                                                + "</code>\n\n"
                                                + (photo
                                                        ? ""
                                                        : "Скорость: " + options.speed() + "x\n")
                                                + "Масштаб: " + (useV3
                                                        ? String.format(Locale.ROOT, "%.4f", scale)
                                                        : Double.toString(options.scale()))
                                                + "x\n"
                                                + (useV3 ? report(result, dubbed) : variantKey != null && profile.hard()
                                                        ? "Hard приближает центр кадра и меняет цвет. "
                                                        : "Чёрные поля — результат масштаба. ")
                                                + "\n✅ Обработка завершена.\n"
                                                + "Разные хеши не"
                                                + " гарантируют уникальность для соцсетей.";
                                String feedbackId = feedback.prepare(chat, reply, i + 1, photo,
                                        profile.mode(), version, useV3
                                                ? new FeedbackStore.Export(variantKey, options, scale,
                                                        !profile.edit().parts().isEmpty()) : null);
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

    private void sendWithRetry(
            long chat, long reply, java.nio.file.Path output, String caption, boolean photo, Object keyboard)
            throws java.io.IOException {
        client.checkOutputSize(output);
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

    private static String report(VideoComparison.Result result, boolean dubbed) {
        if (result == null || result.original() == null) {
            return "\nСравнение недоступно.\n";
        }
        String scope = switch (result.coverage()) {
            case START -> "начало, длительность неизвестна";
            case FULL -> "по всей длине, 4 кадра/с исходника";
            case DISTRIBUTED -> "начало, середина и конец";
        };
        return "\nСходство · " + scope + "\n"
                + "С исходником " + scores(result.original(), result.audio(), dubbed)
                + (result.previous() == null ? "" : "С предыдущей копией "
                        + scores(result.previous(), result.audio(), dubbed))
                + "Чем ближе к 1, тем сильнее сходство. Это не прогноз публикации.\n"
                + quality(result.quality());
    }

    private static String quality(VideoComparison.Quality quality) {
        if (quality == null || quality.frames() < 3) {
            return "Для проверки яркости мало кадров.\n";
        }
        var warnings = new java.util.ArrayList<String>();
        if (quality.borders()) {
            warnings.add("тёмные поля");
        }
        if (quality.shadows()) {
            warnings.add("потерю деталей в тенях");
        }
        if (quality.highlights()) {
            warnings.add("пересвет");
        }
        return "Проверено кадров · " + quality.frames() + "\n"
                + (warnings.isEmpty() ? "Явных изменений полей и крайних яркостей не выявлено.\n"
                        : "⚠️ Проверьте " + String.join(", ", warnings)
                                + ". Первый участок около " + quality.firstWarningSecond() + " с.\n");
    }

    private static String scores(VideoComparison.Scores scores, boolean audio, boolean dubbed) {
        return "· кадры " + value(scores.frames())
                + (dubbed ? " · авторская озвучка"
                        : audio ? " · динамика громкости " + value(scores.volume()) : " · без звука") + "\n";
    }

    private static String value(Double value) {
        return value == null ? "нет данных" : String.format(Locale.ROOT, "%.3f", value);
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
