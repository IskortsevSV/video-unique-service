package io.github.iskortsevsv.video.service;

import io.github.iskortsevsv.video.config.VideoProperties;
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

/** Сравнивает начало роликов одной серии. Сэмплы не покидают рабочий каталог задания. */
public final class VideoComparison {
    private static final Logger LOG = LoggerFactory.getLogger(VideoComparison.class);
    private static final int PIXELS = 32 * 18;
    private static final int FRAMES = 24;
    private static final int RATE = 8000;
    private final ProcessRunner runner;
    private final VideoProperties config;
    private final TemporaryWorkspace workspace;
    private final boolean audio;
    private final Sample source;
    private Sample previous;

    VideoComparison(ProcessRunner runner, VideoProperties config, TemporaryWorkspace workspace,
            Path input, boolean audio) {
        this.runner = runner;
        this.config = config;
        this.workspace = workspace;
        this.audio = audio;
        source = sample(input, 1, false);
    }

    /** Корреляция от −1 до 1. Для пустого или постоянного сигнала значение не определено. */
    public record Scores(Double frames, Double volume) {}

    /** Сравнение с оригиналом и, если доступна, предыдущей копией текущего запуска. */
    public record Result(Scores original, Scores previous, boolean audio) {}

    /** Компенсирует скорость и отражение только при измерении. Повторно файлы не кодирует. */
    public Result compare(Path output, double speed, boolean mirrored) {
        if (source == null) {
            return new Result(null, null, audio);
        }
        Sample current = sample(output, speed, mirrored);
        var result = new Result(scores(source, current), scores(previous, current), audio);
        previous = current;
        return result;
    }

    private record Sample(byte[] frames, double[] volume) {}

    private Sample sample(Path input, double speed, boolean mirrored) {
        Path gray = workspace.file("comparison.gray");
        Path pcm = workspace.file("comparison.pcm");
        // Первые 6 с исходного времени. На минимальной скорости читаем не более 12 с.
        var args = new ArrayList<>(List.of(config.ffmpeg(), "-nostdin", "-v", "error", "-y",
                "-protocol_whitelist", "file", "-threads", "2", "-filter_threads", "1",
                "-t", Double.toString(6 / speed), "-i", input.toString(), "-map", "0:v:0",
                "-vf", (mirrored ? "hflip," : "") + "setpts=(PTS-STARTPTS)*" + speed
                        + ",fps=4,scale=32:18:flags=area,format=gray",
                "-frames:v", Integer.toString(FRAMES), "-threads", "1", "-f", "rawvideo", gray.toString()));
        if (audio) {
            args.addAll(List.of("-map", "0:a:0", "-ac", "1", "-ar", Integer.toString(RATE),
                    "-t", Double.toString(6 / speed), "-f", "s16le", pcm.toString()));
        }
        try {
            Duration timeout = config.timeout().compareTo(Duration.ofSeconds(10)) > 0
                    ? Duration.ofSeconds(10) : config.timeout();
            runner.run(args, timeout);
            byte[] frames = read(gray, PIXELS * FRAMES);
            double[] levels = audio ? volume(read(pcm, 12 * RATE * 2), speed) : new double[0];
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
        int windows = Math.min(60, (int) (samples.remaining() * speed * 10 / RATE));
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

    private static Scores scores(Sample a, Sample b) {
        if (a == null || b == null) {
            return null;
        }
        int count = Math.min(a.frames.length, b.frames.length) / PIXELS;
        double[] values = new double[count];
        double[] left = new double[PIXELS];
        double[] right = new double[PIXELS];
        int valid = 0;
        for (int i = 0; i < count; i++) {
            for (int p = 0; p < PIXELS; p++) {
                left[p] = Byte.toUnsignedInt(a.frames[i * PIXELS + p]);
                right[p] = Byte.toUnsignedInt(b.frames[i * PIXELS + p]);
            }
            Double correlation = correlation(left, right);
            if (correlation != null) {
                values[valid++] = correlation;
            }
        }
        Arrays.sort(values, 0, valid);
        Double median = valid < 3 ? null : (values[(valid - 1) / 2] + values[valid / 2]) / 2;
        return new Scores(median, correlation(a.volume, b.volume));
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
