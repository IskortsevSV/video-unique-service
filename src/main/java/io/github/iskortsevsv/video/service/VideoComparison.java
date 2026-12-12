package io.github.iskortsevsv.video.service;

import io.github.iskortsevsv.video.config.VideoProperties;
import io.github.iskortsevsv.video.dto.VideoEdit;
import io.github.iskortsevsv.video.exception.VideoException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Сравнивает соответствующие участки роликов одной серии внутри временного каталога. */
public final class VideoComparison {
    private static final Logger LOG = LoggerFactory.getLogger(VideoComparison.class);
    private static final int SIDE = 96;
    private static final int PIXELS = SIDE * SIDE;
    private static final int FULL_LIMIT_MS = 180_000;
    private static final int FPS = 4;
    private static final int RATE = 8000;
    private final ProcessRunner runner;
    private final VideoProperties config;
    private final TemporaryWorkspace workspace;
    private final boolean audio;
    private final List<Window> windows;
    private final Coverage coverage;
    private final List<Sample> source;
    private List<Sample> previous;

    VideoComparison(ProcessRunner runner, VideoProperties config, TemporaryWorkspace workspace,
            Path input, VideoProcessor.VideoInfo info) {
        this.runner = runner;
        this.config = config;
        this.workspace = workspace;
        this.audio = info.audio();
        coverage = info.durationSeconds() <= 0 ? Coverage.START
                : Math.round(info.durationSeconds() * 1000) <= FULL_LIMIT_MS
                        ? Coverage.FULL : Coverage.DISTRIBUTED;
        windows = windows(info);
        source = samples(input, 1, false, true);
    }

    public enum Coverage { START, FULL, DISTRIBUTED }

    /** Позиции до ускорения, на шкале исходника и на шкале готового монтажа. */
    record Window(long sourceMs, long outputMs, long lengthMs) {}

    static List<Window> windows(VideoProcessor.VideoInfo info) {
        long length = info.durationSeconds() > 0 ? Math.max(1, Math.round(1000 * info.durationSeconds())) : 6000;
        long[] starts = length <= FULL_LIMIT_MS ? new long[]{0} : new long[]{0, length / 2 - 1000, length - 2000};
        List<Window> result = new ArrayList<>();
        for (long start : starts) {
            long end = length <= FULL_LIMIT_MS ? length : start + 2000;
            if (info.edit().parts().isEmpty()) {
                result.add(new Window(start, start, end - start));
                continue;
            }
            // Если окно пересекает склейку, его части лежат в разных местах исходника.
            long offset = 0;
            for (VideoEdit.Part part : info.edit().parts()) {
                long from = Math.max(start, offset);
                long to = Math.min(end, offset + part.length());
                if (to > from) {
                    result.add(new Window(part.start() + from - offset, from, to - from));
                }
                offset += part.length();
            }
        }
        return List.copyOf(result);
    }

    /** Корреляция от −1 до 1. Для пустого или постоянного сигнала значение не определено. */
    public record Scores(Double frames, Double volume) {}

    /** Сравнение с оригиналом и, если доступна, предыдущей копией текущего запуска. */
    public record Result(Scores original, Scores previous, boolean audio, Coverage coverage,
            Quality quality) {}

    /** Признаки возможной потери деталей относительно тех же участков исходника. */
    public record Quality(int frames, boolean borders, boolean shadows, boolean highlights,
            int firstWarningSecond) {}

    /** Компенсирует скорость и отражение только при измерении. Повторно файлы не кодирует. */
    public Result compare(Path output, double speed, boolean mirrored) {
        if (source == null) {
            return new Result(null, null, audio, coverage, null);
        }
        var current = samples(output, speed, mirrored, false);
        var result = new Result(scores(source, current), scores(previous, current), audio,
                coverage, current == null ? null : quality(source, current, speed));
        previous = current;
        return result;
    }

    private record Sample(byte[] frames, double[] volume) {}

    private List<Sample> samples(Path input, double speed, boolean mirrored, boolean original) {
        long deadline = System.nanoTime() + Math.min(config.timeout().toMillis(), 10_000) * 1_000_000;
        var result = new ArrayList<Sample>();
        for (Window window : windows) {
            long remaining = deadline - System.nanoTime();
            if (remaining < 1_000_000) {
                return null;
            }
            double start = (original ? window.sourceMs : window.outputMs) / 1000.0 / speed;
            Sample sample = sample(input, speed, mirrored, start, window.lengthMs, Duration.ofNanos(remaining));
            if (sample == null) {
                return null;
            }
            result.add(sample);
        }
        return result;
    }

    private Sample sample(Path input, double speed, boolean mirrored, double start,
            long lengthMs, Duration timeout) {
        Path gray = workspace.file("comparison.gray");
        Path pcm = workspace.file("comparison.pcm");
        String duration = String.format(Locale.ROOT, "%.6f", lengthMs / 1000.0 / speed);
        int maxFrames = (int) Math.ceil(lengthMs * FPS / 1000.0);
        int maxPcm = (int) Math.ceil(lengthMs * RATE / 1000.0 / speed) * 2;
        var args = new ArrayList<>(List.of(config.ffmpeg(), "-nostdin", "-v", "error", "-y",
                "-protocol_whitelist", "file", "-threads", "2", "-filter_threads", "1",
                "-ss", String.format(Locale.ROOT, "%.6f", start), "-t", duration,
                "-i", input.toString(), "-map", "0:v:0",
                "-vf", (mirrored ? "hflip," : "") + "setpts=(PTS-STARTPTS)*" + speed
                        + ",fps=" + FPS + ",scale=" + SIDE + ":" + SIDE + ":flags=area,format=gray",
                "-frames:v", Integer.toString(maxFrames), "-threads", "1", "-f", "rawvideo", gray.toString()));
        if (audio) {
            args.addAll(List.of("-map", "0:a:0", "-ac", "1", "-ar", Integer.toString(RATE),
                    "-t", duration, "-f", "s16le", pcm.toString()));
        }
        try {
            runner.run(args, timeout);
            byte[] frames = read(gray, PIXELS * maxFrames);
            if (coverage != Coverage.START && frames.length / PIXELS < maxFrames - 2) {
                LOG.warn("Video comparison sample ended prematurely");
                return null;
            }
            double[] levels = audio ? volume(read(pcm, maxPcm), speed) : new double[0];
            return new Sample(frames, levels);
        } catch (VideoException | IOException ex) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("Comparison interrupted", ex);
            }
            LOG.warn("Video comparison unavailable ({})", ex.getClass().getSimpleName());
            return null;
        } finally {
            try {
                Files.deleteIfExists(gray);
                Files.deleteIfExists(pcm);
            } catch (IOException ex) {
                LOG.warn("Comparison cleanup deferred to workspace close");
            }
        }
    }

    private static byte[] read(Path file, int limit) throws IOException {
        try (var stream = Files.newInputStream(file)) {
            return stream.readNBytes(limit);
        }
    }

    // Среднеквадратичная амплитуда в окнах по 100 мс исходной шкалы времени.
    private static double[] volume(byte[] pcm, double speed) {
        var samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        int windows = (int) (samples.remaining() * speed * 10 / RATE);
        double[] levels = new double[windows];
        for (int i = 0; i < windows; i++) {
            int start = samples.position();
            int end = (int) ((i + 1) * (RATE / 10) / speed);
            double sum = 0;
            while (samples.position() < end) {
                double value = samples.get();
                sum += value * value;
            }
            levels[i] = Math.sqrt(sum / (end - start));
        }
        return levels;
    }

    private static Scores scores(List<Sample> a, List<Sample> b) {
        if (a == null || b == null) {
            return null;
        }
        double[] values = new double[a.stream().mapToInt(s -> s.frames.length / PIXELS).sum()];
        double[] soundA = new double[a.stream().mapToInt(s -> s.volume.length).sum()];
        double[] soundB = new double[soundA.length];
        double[] left = new double[PIXELS];
        double[] right = new double[PIXELS];
        int valid = 0;
        int sound = 0;
        for (int w = 0; w < a.size(); w++) {
            Sample x = a.get(w);
            Sample y = b.get(w);
            // Округление на границах не должно сдвигать начало следующей пары.
            int levels = Math.min(x.volume.length, y.volume.length);
            System.arraycopy(x.volume, 0, soundA, sound, levels);
            System.arraycopy(y.volume, 0, soundB, sound, levels);
            sound += levels;
            int count = Math.min(x.frames.length, y.frames.length) / PIXELS;
            for (int i = 0; i < count; i++) {
                for (int p = 0; p < PIXELS; p++) {
                    left[p] = Byte.toUnsignedInt(x.frames[i * PIXELS + p]);
                    right[p] = Byte.toUnsignedInt(y.frames[i * PIXELS + p]);
                }
                Double correlation = correlation(left, right);
                if (correlation != null) {
                    values[valid++] = correlation;
                }
            }
        }
        Arrays.sort(values, 0, valid);
        Double median = valid < 3 ? null : (values[(valid - 1) / 2] + values[valid / 2]) / 2;
        return new Scores(median, correlation(Arrays.copyOf(soundA, sound), Arrays.copyOf(soundB, sound)));
    }

    private record Frame(boolean borders, int dark, int bright) {}

    private static Frame inspect(byte[] data, int offset) {
        int dark = 0;
        int bright = 0;
        int horizontal = 0;
        int vertical = 0;
        for (int i = 0; i < SIDE; i++) {
            if (Byte.toUnsignedInt(data[offset + i]) < 20
                    && Byte.toUnsignedInt(data[offset + PIXELS - SIDE + i]) < 20) {
                horizontal++;
            }
            int row = offset + i * SIDE;
            if (Byte.toUnsignedInt(data[row]) < 20 && Byte.toUnsignedInt(data[row + SIDE - 1]) < 20) {
                vertical++;
            }
            for (int j = 0; j < SIDE; j++) {
                int value = Byte.toUnsignedInt(data[row + j]);
                if (value <= 4) {
                    dark++;
                } else if (value >= 251) {
                    bright++;
                }
            }
        }
        return new Frame(Math.max(horizontal, vertical) >= SIDE * .95 && dark < PIXELS * .90, dark, bright);
    }

    // Сигнал для ручной проверки, если изменение сохраняется хотя бы три замера подряд.
    private Quality quality(List<Sample> source, List<Sample> current, double speed) {
        int frames = 0;
        int firstWarning = -1;
        boolean borders = false;
        boolean shadows = false;
        boolean highlights = false;
        for (int w = 0; w < source.size(); w++) {
            byte[] a = source.get(w).frames;
            byte[] b = current.get(w).frames;
            int edges = 0;
            int dark = 0;
            int bright = 0;
            for (int offset = 0; offset + PIXELS <= Math.min(a.length, b.length); offset += PIXELS) {
                Frame before = inspect(a, offset);
                Frame after = inspect(b, offset);
                frames++;
                edges = after.borders && !before.borders ? edges + 1 : 0;
                dark = after.dark - before.dark >= .10 * PIXELS ? dark + 1 : 0;
                bright = after.bright - before.bright >= .10 * PIXELS ? bright + 1 : 0;
                borders |= edges >= 3;
                shadows |= dark >= 3;
                highlights |= bright >= 3;
                if (firstWarning < 0 && (borders || shadows || highlights)) {
                    double time = windows.get(w).outputMs / 1000.0 + (offset / PIXELS - 2) / (double) FPS;
                    firstWarning = (int) (time / speed);
                }
            }
        }
        return new Quality(frames, borders, shadows, highlights, firstWarning);
    }

    static Double correlation(double[] left, double[] right) {
        int n = Math.min(left.length, right.length);
        if (n < 5) {
            return null;
        }
        double x = Arrays.stream(left, 0, n).average().orElseThrow();
        double y = Arrays.stream(right, 0, n).average().orElseThrow();
        double xy = 0;
        double xx = 0;
        double yy = 0;
        for (int i = 0; i < n; i++) {
            double a = left[i] - x;
            double b = right[i] - y;
            xy += a * b;
            xx += a * a;
            yy += b * b;
        }
        return xx == 0 || yy == 0 ? null : Math.clamp(xy / Math.sqrt(xx * yy), -1, 1);
    }
}
