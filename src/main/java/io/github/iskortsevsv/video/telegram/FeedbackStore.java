package io.github.iskortsevsv.video.telegram;

import io.github.iskortsevsv.video.config.TelegramProperties;
import io.github.iskortsevsv.video.dto.ProcessingOptions;
import io.github.iskortsevsv.video.service.VideoComparison;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;

/** Хранит выдачу копий и их текущие оценки независимо от очереди обработки. */
@Component
@ConditionalOnProperty(name = "telegram.enabled", havingValue = "true")
class FeedbackStore {
    private final Path root;

    FeedbackStore(TelegramProperties config) {
        root = config.offsetFile().toAbsolutePath().resolveSibling("feedback");
    }

    /** Параметры готовой копии. В журнале отзывов нет пути, имени или содержимого файла. */
    record Export(String series, ProcessingOptions options, double effectiveScale, boolean edited,
            VideoComparison.Result comparison) {}

    /** Сохраняет только итоговые измерения, без кадров, аудио или хешей файлов. */
    private static void measurements(Properties row, VideoComparison.Result comparison) {
        if (comparison == null) return;
        row.setProperty("coverage", comparison.coverage().name());
        scores(row, "original", comparison.original());
        scores(row, "previousCopy", comparison.previous());
        var quality = comparison.quality();
        if (quality != null) {
            row.setProperty("frames", Integer.toString(quality.frames()));
            row.setProperty("borders", Boolean.toString(quality.borders()));
            row.setProperty("shadows", Boolean.toString(quality.shadows()));
            row.setProperty("highlights", Boolean.toString(quality.highlights()));
            row.setProperty("firstWarningSecond", Integer.toString(quality.firstWarningSecond()));
        }
    }

    private static void scores(Properties row, String prefix, VideoComparison.Scores scores) {
        if (scores == null) return;
        if (scores.frames() != null) row.setProperty(prefix + "Frames", scores.frames().toString());
        if (scores.volume() != null) row.setProperty(prefix + "Volume", scores.volume().toString());
    }

    String prepare(long chat, long sourceMessage, int copy, boolean photo,
            String mode, String version) throws IOException {
        return prepare(chat, sourceMessage, copy, photo, mode, version, null);
    }

    synchronized String prepare(long chat, long sourceMessage, int copy, boolean photo,
            String mode, String version, Export export) throws IOException {
        String id;
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(
                    (chat + "/" + sourceMessage + "/" + copy).getBytes(StandardCharsets.US_ASCII));
            id = HexFormat.of().formatHex(hash, 0, 16);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
        Path path = file(id);
        if (!Files.exists(path)) {
            var row = new Properties();
            row.setProperty("chat", Long.toString(chat));
            row.setProperty("media", photo ? "Фото" : "Видео");
            row.setProperty("mode", mode);
            row.setProperty("version", version);
            row.setProperty("copy", Integer.toString(copy));
            if (export != null) {
                row.setProperty("series", export.series());
                row.setProperty("speed", Double.toString(export.options().speed()));
                row.setProperty("scale", Double.toString(export.options().scale()));
                row.setProperty("effectiveScale", Double.toString(export.effectiveScale()));
                row.setProperty("mirror", Boolean.toString(export.options().mirrorVideo()));
                row.setProperty("edited", Boolean.toString(export.edited()));
                measurements(row, export.comparison());
            }
            TelegramStateFiles.write(path, row);
        }
        return id;
    }

    synchronized Properties owned(String id, long chat) throws IOException {
        var row = TelegramStateFiles.read(file(id));
        if (!Long.toString(chat).equals(row.getProperty("chat"))) {
            throw new IllegalArgumentException("Эта копия недоступна.");
        }
        return row;
    }

    synchronized void delivered(String id, long chat) throws IOException {
        var row = owned(id, chat);
        if (!row.containsKey("delivered")) {
            row.setProperty("delivered", Instant.now().toString());
            TelegramStateFiles.write(file(id), row);
        }
    }

    synchronized void vote(String id, long chat, String result, String format, String previous)
            throws IOException {
        var row = owned(id, chat);
        row.setProperty("result", result);
        row.setProperty("format", format);
        row.setProperty("previous", previous);
        TelegramStateFiles.write(file(id), row);
    }

    java.util.List<String> stats(Instant now) throws IOException {
        Map<String, Counts> groups = new TreeMap<>();
        Map<String, Counts> formats = new TreeMap<>();
        if (Files.isDirectory(root)) {
            try (var files = Files.newDirectoryStream(root, "*.properties")) {
                for (Path path : files) {
                    var row = TelegramStateFiles.read(path);
                    String delivered = row.getProperty("delivered");
                    if (delivered == null || Instant.parse(delivered).isBefore(now.minus(30, ChronoUnit.DAYS))) {
                        continue;
                    }
                    String group = row.getProperty("media") + " · " + row.getProperty("mode")
                            + " · " + row.getProperty("version")
                            + (Boolean.parseBoolean(row.getProperty("edited")) ? " · монтаж" : "");
                    groups.computeIfAbsent(group, ignored -> new Counts()).add(row);
                    String format = row.getProperty("format", "");
                    if (!format.isEmpty()) {
                        formats.computeIfAbsent(group + " · " + format, ignored -> new Counts()).add(row);
                    }
                }
            }
        }
        var lines = new java.util.ArrayList<String>();
        groups.forEach((key, value) -> lines.add(key + "\n" + value.summary(true)));
        if (!formats.isEmpty()) {
            lines.add("По форматам проверенных публикаций");
            formats.forEach((key, value) -> lines.add(key + "\n" + value.summary(false)));
        }
        return lines;
    }

    private Path file(String id) {
        if (!id.matches("[a-f0-9]{32}")) {
            throw new IllegalArgumentException("Эта копия недоступна.");
        }
        return root.resolve(id + ".properties");
    }

    private static final class Counts {
        private int issued, untouched, passed, duplicate, other;
        private int upload, limited, low, previous, previousDuplicates;
        private final Set<String> series = new HashSet<>();
        private final Set<String> duplicateSeries = new HashSet<>();
        private final Set<String> duplicateChats = new HashSet<>();

        void add(Properties row) {
            issued++;
            String result = row.getProperty("result", "");
            if (row.containsKey("series")) {
                series.add(row.getProperty("series"));
                if (result.equals("dup")) {
                    duplicateSeries.add(row.getProperty("series"));
                }
            }
            if ("yes".equals(row.getProperty("previous")) && (result.equals("ok") || result.equals("dup"))) {
                previous++;
                if (result.equals("dup")) {
                    previousDuplicates++;
                }
            }
            switch (result) {
                case "wait" -> untouched++;
                case "ok" -> passed++;
                case "dup" -> {
                    duplicate++;
                    duplicateChats.add(row.getProperty("chat"));
                }
                case "upload" -> upload++;
                case "limited" -> limited++;
                case "low" -> low++;
                case "err" -> other++;
                default -> { }
            }
        }

        String summary(boolean total) {
            int tested = passed + duplicate + other + upload + limited + low;
            int answered = tested + untouched;
            String coverage = total
                    ? "Выдано " + issued + ", ответили " + answered + "/" + issued
                        + " (" + Math.round(100.0 * answered / issued) + "%), не проверяли "
                        + untouched + ", без ответа " + (issued - answered) + ". "
                    : "";
            return coverage + "Проверено " + tested + ", без предупреждения " + passed
                    + ", повторов " + duplicate + "/" + (passed + duplicate)
                    + ", других ошибок " + other + "."
                    + (upload + limited + low == 0 ? "" : " Сбоев загрузки " + upload
                            + ", ограничений показов " + limited + ", мало просмотров " + low + ".")
                    + (previous == 0 ? "" : " Ранее публиковали · повторов "
                            + previousDuplicates + "/" + previous + ".")
                    + (series.isEmpty() ? "" : " Серий " + series.size()
                            + ", с повтором " + duplicateSeries.size() + ".")
                    + (duplicate == 0 ? "" : " Чатов с повтором " + duplicateChats.size() + ".");
        }
    }
}
