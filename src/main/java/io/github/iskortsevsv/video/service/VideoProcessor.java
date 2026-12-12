package io.github.iskortsevsv.video.service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import io.github.iskortsevsv.video.config.VideoProperties;
import io.github.iskortsevsv.video.dto.ProcessingOptions;
import io.github.iskortsevsv.video.dto.VideoEdit;
import io.github.iskortsevsv.video.exception.VideoException;

/** Проверяет видео через ffprobe и преобразует его с помощью FFmpeg. */
@Service
public class VideoProcessor {
    private final ProcessRunner runner;
    private final VideoProperties config;

    public VideoProcessor(ProcessRunner runner, VideoProperties config) {
        this.runner = runner;
        this.config = config;
    }

    /**
     * Проверяет входной контейнер и записывает обработанный MP4 в режиме Basic.
     *
     * @param input путь исходного видео
     * @param output путь для создаваемого MP4
     * @param options коэффициенты скорости и масштаба
     * @throws VideoException если входной файл не поддерживается или процесс завершился ошибкой
     */
    public void process(Path input, Path output, ProcessingOptions options) {
        process(input, output, options, false, progress -> {});
    }

    /**
     * Преобразует видео и сообщает прогресс кодирования.
     *
     * @param input путь исходного видео
     * @param output путь для создаваемого MP4
     * @param options коэффициенты скорости и масштаба
     * @param hard включить дополнительную коррекцию цвета
     * @param progress приёмник процентов от 0 до 100; длительность может быть неизвестна
     * @throws VideoException если входной файл не поддерживается или процесс завершился ошибкой
     */
    public void process(
            Path input,
            Path output,
            ProcessingOptions options,
            boolean hard,
            java.util.function.IntConsumer progress) {
        process(input, output, options, hard, progress, probe(input));
    }

    /** Метаданные одного исходного видео; длительность указана до изменения скорости. */
    public record VideoInfo(boolean audio, double durationSeconds, VideoEdit edit) {
        public VideoInfo(boolean audio, double durationSeconds) {
            this(audio, durationSeconds, VideoEdit.FULL);
        }

        /** Проверяет границы до запуска первого кодирования и вычисляет длину монтажа. */
        public VideoInfo edited(VideoEdit selection) {
            return new VideoInfo(audio, selection.duration(durationSeconds), selection);
        }
    }

    /** Начинает сравнение внутри временного каталога текущей серии Telegram. */
    public VideoComparison comparison(TemporaryWorkspace workspace, Path input, VideoInfo info) {
        return new VideoComparison(runner, config, workspace, input, info);
    }

    /** Анализирует контейнер один раз для последующего создания нескольких копий. */
    public VideoInfo probe(Path input) {
        String probe =
                runner.run(
                        List.of(
                                config.ffprobe(),
                                "-v",
                                "error",
                                "-protocol_whitelist",
                                "file",
                                "-show_entries",
                                "format=format_name,duration:stream=codec_type,duration",
                                "-of",
                                "compact",
                                input.toString()),
                        config.timeout());
        if (!probe.contains("codec_type=video") || !probe.contains("mp4")) {
            throw new VideoException(
                    HttpStatus.UNPROCESSABLE_CONTENT,
                    "An MP4/MOV container with a video track is required");
        }
        // Аудиодорожка бывает длиннее видео. Для cut нужна длительность именно 0:v:0.
        double duration = probe.lines().filter(line -> line.contains("codec_type=video"))
                .findFirst().map(VideoProcessor::duration).orElse(0.0);
        if (duration <= 0) {
            duration = probe.lines().filter(line -> line.startsWith("format|"))
                    .findFirst().map(VideoProcessor::duration).orElse(0.0);
        }
        return new VideoInfo(probe.contains("codec_type=audio"), duration);
    }

    private static double duration(String line) {
        for (String field : line.split("\\|")) {
            if (field.startsWith("duration=")) {
                try {
                    double value = Double.parseDouble(field.substring(9));
                    return Double.isFinite(value) ? value : 0;
                } catch (NumberFormatException ex) {
                    return 0; // ffprobe возвращает N/A при неизвестной длительности.
                }
            }
        }
        return 0;
    }

    /** Кодирует копию, используя метаданные именно переданного исходного файла. */
    public void process(Path input, Path output, ProcessingOptions options, boolean hard,
            java.util.function.IntConsumer progress, VideoInfo info) {
        process(input, output, options, hard, progress, info, null);
    }

    /** Кодирует вариант с воспроизводимыми настройками кадрирования и цвета. */
    public void process(Path input, Path output, ProcessingOptions options, boolean hard,
            java.util.function.IntConsumer progress, VideoInfo info, String variantId) {
        process(input, output, options, hard, progress, info, variantId, false);
    }

    /** Кодирует вариант и возвращает итоговый масштаб до округления до чётных пикселей. */
    public double process(Path input, Path output, ProcessingOptions options, boolean hard,
            java.util.function.IntConsumer progress, VideoInfo info, String variantId, boolean useV3) {
        double duration = info.durationSeconds() / options.speed();
        var variant = variantId == null ? null : variant(variantId, hard);
        double scale = options.scale() * (variant == null ? 1 : variant.zoom());
        String extra = "";
        if (variant != null) {
            String crop = hard && !useV3 ? "," + geometry(variant.zoom()) : "";
            extra = crop + variant.color();
        } else if (hard) {
            extra = ",eq=contrast=1.04:saturation=1.06:brightness=0.01";
        }
        var args = command(input, output, options, info, useV3 ? scale : options.scale(),
                extra, useV3 ? null : variantId, null);
        encode(args, duration, progress);
        return scale;
    }

    /** Выпускает авторскую версию в исходном темпе. Предпросмотр ограничен по разрешению. */
    public void creative(Path input, Path output, VideoInfo info, CreativeOverlay overlay,
            java.util.function.IntConsumer progress) {
        if (!(info.durationSeconds() > 0 && info.durationSeconds() <= 180)) {
            throw new IllegalArgumentException("Для Creative выберите сцены общей длиной до трёх минут.");
        }
        var args = command(input, output, new ProcessingOptions(1, 1), info, 1, "", null, overlay);
        encode(args, info.durationSeconds(), progress);
    }

    private void encode(List<String> args, double duration, java.util.function.IntConsumer progress) {
        runner.run(
                args,
                config.timeout(),
                line -> {
                    if (duration > 0
                            && Double.isFinite(duration)
                            && line.startsWith("out_time_us=")) {
                        try {
                            progress.accept(
                                    (int)
                                            Math.clamp(
                                                    Long.parseLong(line.substring(12))
                                                            / 10000.0
                                                            / duration,
                                                    0,
                                                    99));
                        } catch (NumberFormatException ignored) {
                            /* FFmpeg may report N/A. */
                        }
                    }
                });
        progress.accept(100);
    }

    private record Variant(String color, double zoom) {}

    /** Возвращает то же приближение Hard, что и при кодировании, без запуска FFmpeg. */
    public static double hardZoom(String variantId) {
        return variant(variantId, true).zoom();
    }

    // У каждого фрагмента свой seek. Это позволяет переставлять сцены без буферизации
    // всего декодированного исходника. Общие фильтры применяются один раз после склейки.
    private static void applyEdit(List<String> inputs, Path input, VideoInfo info,
            String videoFilter, String audioFilter, CreativeOverlay overlay) {
        var filters = new StringBuilder();
        var labels = new StringBuilder();
        boolean audio = info.audio() && (overlay == null || overlay.voice() == null || overlay.mix());
        int i = 0;
        for (var part : info.edit().parts()) {
            String length = VideoEdit.seconds(part.length());
            inputs.addAll(List.of("-protocol_whitelist", "file", "-threads", "1",
                    "-ss", VideoEdit.seconds(part.start()), "-t", length, "-i", input.toString()));
            filters.append("[").append(i).append(":v:0]setpts=PTS-STARTPTS[v").append(i).append("];");
            labels.append("[v").append(i).append("]");
            if (audio) {
                filters.append("[").append(i).append(":a:0]asetpts=PTS-STARTPTS,apad=whole_dur=")
                        .append(length).append(",atrim=duration=").append(length)
                        .append("[a").append(i).append("];");
                labels.append("[a").append(i).append("]");
            }
            i++;
        }
        if (i == 0) {
            inputs.addAll(List.of("-protocol_whitelist", "file", "-threads", "2", "-i", input.toString()));
            filters.append("[0:v:0]null[video];");
            if (audio) {
                filters.append("[0:a:0]anull[audio];");
            }
            i = 1;
        } else {
            filters.append(labels).append("concat=n=").append(i).append(":v=1:a=")
                    .append(audio ? "1[video][audio];" : "0[video];");
        }
        filters.append("[video]").append(videoFilter).append(overlay == null ? "[outv]" : "[picture]");
        if (audio) {
            filters.append(";[audio]").append(audioFilter).append(overlay == null ? "[outa]" : "[sound]");
        }
        if (overlay != null) {
            filters.append(";");
            overlay.append(inputs, filters, i, audio, VideoEdit.seconds(Math.round(info.durationSeconds() * 1000)));
        }
        inputs.addAll(List.of("-filter_complex_threads", "2", "-filter_complex", filters.toString(),
                "-map", "[outv]"));
    }

    private static Variant variant(String variantId, boolean hard) {
        var random = new Random(variantId.hashCode());
        double contrast = hard ? random.nextDouble(1.07, 1.15) : random.nextDouble(.99, 1.025);
        double saturation = hard ? random.nextDouble(1.08, 1.20) : random.nextDouble(.96, 1.04);
        double brightness = hard ? random.nextDouble(-.025, .025) : random.nextDouble(-.01, .01);
        String color = String.format(Locale.ROOT,
                ",eq=contrast=%.5f:saturation=%.5f:brightness=%.5f", contrast, saturation, brightness);
        return new Variant(color, hard ? random.nextDouble(1.08, 1.14) : 1);
    }

    private static String geometry(double scale) {
        // Округление в обратную сторону на втором шаге восстанавливает чётные размеры.
        String geometry = scale > 1
                ? "scale=ceil(iw*%.8f/2)*2:ceil(ih*%.8f/2)*2,"
                        + "crop=trunc((iw/%.8f+0.000001)/2)*2:trunc((ih/%.8f+0.000001)/2)*2"
                : "scale=trunc(iw*%.8f/2)*2:trunc(ih*%.8f/2)*2,"
                        + "pad=ceil(iw/%.8f/2)*2:ceil(ih/%.8f/2)*2:(ow-iw)/2:(oh-ih)/2:black";
        return String.format(Locale.ROOT, geometry + ",setsar=1", scale, scale, scale, scale);
    }

    private List<String> command(Path input, Path output, ProcessingOptions options, VideoInfo info,
            double scale, String extra, String legacyId, CreativeOverlay overlay) {
        String video = (options.mirrorVideo() ? "hflip," : "") + geometry(scale)
                + String.format(Locale.ROOT, ",setpts=(PTS-STARTPTS)/%.8f", options.speed()) + extra;
        boolean preview = overlay != null && overlay.preview();
        if (preview) {
            video += ",scale=w='min(480,iw)':h='min(480,ih)':force_original_aspect_ratio=decrease:force_divisible_by=2";
        }
        String audio = overlay == null ? "asetpts=PTS-STARTPTS,atempo=" + options.speed() : "asetpts=PTS-STARTPTS";
        var args = new ArrayList<>(List.of(config.ffmpeg(), "-progress", "pipe:1", "-nostats",
                "-hide_banner", "-loglevel", "error", "-nostdin", "-y"));
        boolean edited = !info.edit().parts().isEmpty() || overlay != null;
        if (edited) {
            applyEdit(args, input, info, video, audio, overlay);
        } else {
            args.addAll(List.of("-protocol_whitelist", "file", "-i", input.toString(),
                    "-map", "0:v:0", "-vf", video));
        }
        args.addAll(List.of("-c:v", "libx264", "-preset", "veryfast", "-crf", preview ? "31" : "23",
                "-pix_fmt", "yuv420p", "-threads", "2"));
        if (info.audio() || (overlay != null && overlay.voice() != null)) {
            args.addAll(edited ? List.of("-map", "[outa]") : List.of("-map", "0:a:0", "-af", audio));
            args.addAll(List.of("-c:a", "aac", "-b:a", preview ? "64k" : "128k"));
        } else {
            args.add("-an");
        }
        if (overlay != null) {
            args.addAll(List.of("-t", VideoEdit.seconds(Math.round(info.durationSeconds() * 1000))));
        }
        args.addAll(List.of("-map_metadata", "-1", "-map_chapters", "-1", "-movflags", "+faststart"));
        if (legacyId != null) {
            args.addAll(List.of("-metadata", "comment=VUniq variant " + legacyId));
        }
        args.add(output.toString());
        return List.copyOf(args);
    }
}
