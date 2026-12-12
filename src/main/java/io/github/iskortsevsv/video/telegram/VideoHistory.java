package io.github.iskortsevsv.video.telegram;

import io.github.iskortsevsv.video.dto.ProcessingOptions;
import io.github.iskortsevsv.video.service.VideoProcessor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.function.ToDoubleFunction;

/**
 * Последние подготовленные видеокопии одного чата. BotJobs удерживает чат от чтения истории
 * до конца отправки, в том числе при переходе между обычной очередью и PRO.
 * История не содержит медиа, имён файлов и идентификаторов Telegram-файлов.
 */
final class VideoHistory {
    static final int LIMIT = 256;
    private final Path file;
    private final long chat;
    private final String source;
    private final String series;
    private final Controls controls;
    private final List<Entry> rows = new ArrayList<>();

    enum Controls {
        AUTO, KEEP_SPEED, KEEP_SCALE, KEEP_BOTH;

        static Controls of(boolean speed, boolean scale) {
            return speed ? (scale ? KEEP_BOTH : KEEP_SPEED) : (scale ? KEEP_SCALE : AUTO);
        }
    }

    record Choice(ProcessingOptions options, String variantId) {}

    private record Entry(String source, String copy, String output, double speed, double scale,
                         double effectiveScale, String variantId) {
        String encode() {
            return String.join(" ", source, copy, output, Double.toString(speed), Double.toString(scale),
                    Double.toString(effectiveScale), variantId);
        }

        static Entry decode(String value) throws IOException {
            String[] fields = value == null ? new String[0] : value.split(" ");
            if (fields.length != 7 || !fields[0].matches("[a-f0-9]{64}") || !fields[2].matches("[a-f0-9]{64}")) {
                throw new IOException("Invalid video history");
            }
            try {
                var options = new ProcessingOptions(Double.parseDouble(fields[3]), Double.parseDouble(fields[4]));
                double effective = Double.parseDouble(fields[5]);
                if (!(effective >= .5 && effective <= 1.14)) throw new IOException("Invalid effective scale");
                return new Entry(fields[0], fields[1], fields[2], options.speed(), options.scale(), effective, fields[6]);
            } catch (RuntimeException e) {
                throw new IOException("Invalid video history", e);
            }
        }
    }

    VideoHistory(Path directory, long chat, String sourceHash, String series, Controls controls) throws IOException {
        this.chat = chat;
        this.file = directory.resolve(chat + ".properties");
        this.source = scoped(sourceHash);
        this.series = series;
        this.controls = controls;
        Properties saved = TelegramStateFiles.read(file);
        if (saved.size() > LIMIT) throw new IOException("Oversized video history");
        for (int i = 0; i < saved.size(); i++) rows.add(Entry.decode(saved.getProperty(Integer.toString(i))));
    }

    private String scoped(String hash) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest((chat + "/" + hash).getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Первая серия сохраняет параметры режима. Повтор учитывает и ранее готовые копии текущей серии. */
    Choice choose(int index, ProcessingOptions base, boolean hard) {
        String key = series + "-" + index;
        var prior = rows.stream().filter(r -> r.source.equals(source)).toList();
        for (Entry row : prior) {
            if (row.copy.equals(key)) {
                return new Choice(new ProcessingOptions(row.speed, row.scale, base.mirrorVideo()), row.variantId);
            }
        }
        if (prior.stream().allMatch(row -> row.copy.startsWith(series + "-"))) return new Choice(base, key);

        double speed = base.speed();
        if (controls == Controls.AUTO || controls == Controls.KEEP_SCALE) {
            speed = spaced(prior, Entry::speed, hard ? 10050 : 9900, hard ? 10850 : 10350);
        }
        double scale = base.scale();
        if (!hard && (controls == Controls.AUTO || controls == Controls.KEEP_SPEED)) {
            scale = spaced(prior, Entry::effectiveScale, 9700, 10000);
        }
        if (hard) {
            // Выбираем приближение до рендера, сохраняя диапазон режима и заданный базовый масштаб.
            double best = -1;
            for (int n = 0; n < 32; n++) {
                String candidate = series + "-" + index + "-" + n;
                double distance = nearest(prior, Entry::effectiveScale, scale * VideoProcessor.hardZoom(candidate));
                if (distance > best) {
                    best = distance;
                    key = candidate;
                }
            }
        }
        return new Choice(new ProcessingOptions(speed, scale, base.mirrorVideo()), key);
    }

    private static double spaced(List<Entry> prior, ToDoubleFunction<Entry> field, int from, int to) {
        double best = -1;
        double chosen = 0;
        for (int n = from; n <= to; n++) {
            double value = n / 10000.0;
            double distance = nearest(prior, field, value);
            if (distance > best) {
                best = distance;
                chosen = value;
            }
        }
        return chosen;
    }

    private static double nearest(List<Entry> prior, ToDoubleFunction<Entry> field, double value) {
        double distance = Double.POSITIVE_INFINITY;
        for (Entry row : prior) distance = Math.min(distance, Math.abs(field.applyAsDouble(row) - value));
        return distance;
    }

    boolean duplicate(int index, String hash) {
        String output = scoped(hash);
        String key = series + "-" + index;
        return rows.stream().anyMatch(row -> row.source.equals(source) && !row.copy.equals(key)
                && row.output.equals(output));
    }

    /** Резервируем до сетевой отправки. При обрыве связи файл мог уже попасть пользователю. */
    void reserve(int index, Choice choice, double effectiveScale, String hash) throws IOException {
        String key = series + "-" + index;
        var entry = new Entry(source, key, scoped(hash), choice.options.speed(), choice.options.scale(),
                effectiveScale, choice.variantId);
        rows.removeIf(r -> r.copy.equals(key));
        rows.add(entry);
        if (rows.size() > LIMIT) rows.removeFirst();
        var data = new Properties();
        for (int i = 0; i < rows.size(); i++) data.setProperty(Integer.toString(i), rows.get(i).encode());
        TelegramStateFiles.write(file, data);
    }
}
