package io.github.iskortsevsv.video.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import io.github.iskortsevsv.video.config.VideoProperties;
import io.github.iskortsevsv.video.dto.ProcessingOptions;
import io.github.iskortsevsv.video.dto.VideoEdit;
import io.github.iskortsevsv.video.exception.VideoException;

@EnabledIfEnvironmentVariable(named = "RUN_FFMPEG_TESTS", matches = "true")
/** Проверяет кодирование и анализ медиа с настоящими FFmpeg и ffprobe. */
class FfmpegIntegrationTest {
    @TempDir Path directory;
    final ProcessRunner runner = new ProcessRunner();
    final String ffmpeg = System.getenv().getOrDefault("FFMPEG_PATH", "ffmpeg");
    final String ffprobe = System.getenv().getOrDefault("FFPROBE_PATH", "ffprobe");
    final Duration timeout = Duration.ofSeconds(30);
    final VideoProcessor processor =
            new VideoProcessor(runner, new VideoProperties(ffmpeg, ffprobe, timeout, 1));

    @Test
    void transcodesAudioAndSilentInputs() throws Exception {
        for (boolean audio : List.of(true, false)) {
            Path input = directory.resolve("input" + audio + ".mp4");
            Path output = directory.resolve("output" + audio + ".mp4");
            var command =
                    new ArrayList<>(
                            List.of(
                                    ffmpeg,
                                    "-y",
                                    "-f",
                                    "lavfi",
                                    "-i",
                                    "testsrc2=size=320x240:rate=30:duration=2"));
            if (audio) {
                command.addAll(
                        List.of(
                                "-f",
                                "lavfi",
                                "-i",
                                "sine=frequency=440:duration=2",
                                "-c:a",
                                "aac"));
            }
            command.addAll(List.of("-c:v", "libx264", "-pix_fmt", "yuv420p", input.toString()));
            runner.run(command, timeout);
            processor.process(input, output, new ProcessingOptions(1.25, .98));
            String probe =
                    runner.run(
                            List.of(
                                    ffprobe,
                                    "-v",
                                    "error",
                                    "-show_entries",
                                    "stream=codec_name:format=duration",
                                    "-of",
                                    "default=noprint_wrappers=1",
                                    output.toString()),
                            timeout);
            assertTrue(probe.contains("codec_name=h264"));
            assertEquals(audio, probe.contains("codec_name=aac"));
            double duration =
                    Double.parseDouble(
                            probe.lines()
                                    .filter(s -> s.startsWith("duration="))
                                    .findFirst()
                                    .orElseThrow()
                                    .substring(9));
            assertTrue(duration > 1.4 && duration < 1.9, probe);
            assertNotEquals(new HashService().sha256(input), new HashService().sha256(output));
        }
    }

    @Test
    void hardV3FillsVerticalFrameForAllTenCopiesAndReplaysDeterministically() throws Exception {
        Path input = directory.resolve("white.mp4");
        runner.run(List.of(ffmpeg, "-y", "-f", "lavfi", "-i",
                "color=white:size=180x320:rate=25:duration=1", "-c:v", "libx264", input.toString()), timeout);
        var info = processor.probe(input);
        var hashes = new HashService();
        String first = null;
        for (int i = 0; i <= 10; i++) {
            int index = i % 10;
            Path output = directory.resolve("hard-" + i + ".mp4");
            var options = new ProcessingOptions(1.04 + .006 * index, .94);
            double scale = processor.process(input, output, options, true, p -> {}, info, "job-" + index, true);
            assertTrue(scale >= 1.015 && scale <= 1.072);
            assertEquals("180,320", videoDimensions(output));
            Path pixels = directory.resolve("frame.gray");
            runner.run(List.of(ffmpeg, "-y", "-v", "error", "-i", output.toString(),
                    "-frames:v", "1", "-pix_fmt", "gray", "-f", "rawvideo", pixels.toString()), timeout);
            byte[] frame = Files.readAllBytes(pixels);
            assertEquals(180 * 320, frame.length);
            for (int corner : new int[]{0, 179, frame.length - 180, frame.length - 1}) {
                assertTrue(Byte.toUnsignedInt(frame[corner]) > 200, "Dark edge in copy " + index);
            }
            if (i == 0) {
                first = hashes.sha256(output);
            } else if (i == 10) {
                assertEquals(first, hashes.sha256(output));
            }
        }
    }

    @Test
    void comparesShortSamplesWithAndWithoutAudioAndToleratesMissingSample() throws Exception {
        try (var workspace = new TemporaryWorkspace(directory)) {
            Path input = workspace.file("input.mp4");
            runner.run(List.of(ffmpeg, "-y", "-f", "lavfi", "-i",
                    "testsrc2=size=180x320:rate=30:duration=3", "-f", "lavfi", "-i",
                    "sine=frequency=440:duration=3", "-af", "afade=t=in:d=3",
                    "-c:v", "libx264", "-c:a", "aac", input.toString()), timeout);
            var info = processor.probe(input);
            var comparison = processor.comparison(workspace, input, info);
            var identity = comparison.compare(input, 1, false);
            assertEquals(1, identity.original().frames(), 1e-8);
            assertEquals(1, identity.original().volume(), 1e-8);
            assertNull(identity.previous());
            Path output = workspace.file("result.mp4");
            var options = new ProcessingOptions(1.04, .94, true);
            processor.process(input, output, options, true, p -> {}, info, "job-1", true);
            var result = comparison.compare(output, options.speed(), true);
            assertEquals(result.original(), result.previous());
            assertTrue(result.original().frames() > .5);
            assertTrue(result.original().volume() > .95);
            Path muted = workspace.file("muted.mp4");
            runner.run(List.of(ffmpeg, "-y", "-i", input.toString(), "-an", "-c:v", "copy",
                    muted.toString()), timeout);
            var silent = processor.comparison(workspace, muted, processor.probe(muted));
            assertNull(silent.compare(muted, 1, false).original().volume());
            assertNull(comparison.compare(workspace.file("missing.mp4"), 1, false).original());
            assertFalse(Files.exists(workspace.file("comparison.gray")));
            assertFalse(Files.exists(workspace.file("comparison.pcm")));
        }
    }

    @Test
    void joinsReorderedScenesWithMatchingSoundAndComparesCorrespondingSourceWindows() throws Exception {
        try (var workspace = new TemporaryWorkspace(directory)) {
            Path input = workspace.file("input.mp4");
            // Сначала белая полоса слева и тишина, затем справа и тон.
            runner.run(List.of(ffmpeg, "-y", "-f", "lavfi", "-i",
                    "color=gray:s=160x96:r=25:d=8,drawbox=x=0:y=0:w=60:h=96:c=white:t=fill:enable='lt(t,4)',"
                            + "drawbox=x=100:y=0:w=60:h=96:c=white:t=fill:enable='gte(t,4)'",
                    "-f", "lavfi", "-i", "sine=frequency=440:duration=8",
                    "-af", "volume=0:enable='lt(t,4)'", "-c:v", "libx264", "-c:a", "aac",
                    input.toString()), timeout);
            var raw = processor.probe(input);
            assertThrows(IllegalArgumentException.class, () -> raw.edited(VideoEdit.parse("1-9")));
            var info = raw.edited(VideoEdit.parse("4.5-7.5,0-3"));
            var analysis = processor.comparison(workspace, input, info);
            Path output = workspace.file("montage.mp4");
            processor.process(input, output, new ProcessingOptions(1.25, 1, true), false,
                    p -> {}, info, "montage-0", true);
            var actual = processor.probe(output);
            assertEquals(4.8, actual.durationSeconds(), .10);
            assertTrue(actual.audio());
            var result = analysis.compare(output, 1.25, true);
            assertTrue(result.original().frames() > .95);
            assertTrue(result.original().volume() > .95);
            assertFalse(result.quality().borders());
            // Сравнение по исходнику могло бы скрыть перепутанный порядок. Проверяем сами кадры.
            Path pixels = workspace.file("order.gray");
            runner.run(List.of(ffmpeg, "-y", "-i", output.toString(), "-vf",
                    "fps=1,scale=2:1:flags=area,format=gray", "-f", "rawvideo", pixels.toString()), timeout);
            byte[] data = Files.readAllBytes(pixels);
            assertTrue(Byte.toUnsignedInt(data[0]) > Byte.toUnsignedInt(data[1]) + 50);
            assertTrue(Byte.toUnsignedInt(data[6]) < Byte.toUnsignedInt(data[7]) - 50);
            Path silent = workspace.file("silent.mp4");
            runner.run(List.of(ffmpeg, "-y", "-i", input.toString(), "-c:v", "copy", "-an",
                    silent.toString()), timeout);
            var muted = processor.probe(silent).edited(VideoEdit.parse("5-7,1-2"));
            processor.process(silent, output, new ProcessingOptions(1, .94), true,
                    p -> {}, muted, "silent-0", true);
            assertFalse(processor.probe(output).audio());
            assertEquals(3, processor.probe(output).durationSeconds(), .1);
        }
    }

    @Test
    void checksForNewBordersAndClippingInMiddleAndEnd() throws Exception {
        try (var workspace = new TemporaryWorkspace(directory)) {
            Path input = workspace.file("gray.mp4");
            Path output = workspace.file("changed.mp4");
            runner.run(List.of(ffmpeg, "-y", "-f", "lavfi", "-i", "color=gray:s=128x96:r=25:d=18",
                    "-c:v", "libx264", input.toString()), timeout);
            runner.run(List.of(ffmpeg, "-y", "-i", input.toString(), "-vf",
                    "drawbox=color=black:t=8:enable='between(t,8,10)',"
                            + "drawbox=color=white:t=fill:enable='gte(t,16)'", output.toString()), timeout);
            var comparison = processor.comparison(workspace, input, processor.probe(input));
            var unchanged = comparison.compare(input, 1, false);
            assertFalse(unchanged.quality().borders());
            assertFalse(unchanged.quality().highlights());
            var result = comparison.compare(output, 1, false);
            assertEquals(VideoComparison.Coverage.FULL, result.coverage());
            assertEquals(72, result.quality().frames());
            assertEquals(8, result.quality().firstWarningSecond());
            assertTrue(result.quality().borders());
            assertTrue(result.quality().shadows());
            assertTrue(result.quality().highlights());
            assertNull(result.original().frames());
        }
    }

    @Test
    void creativeRendersTitleVoiceAndPreviewOnSilentAndVoicedClips() throws Exception {
        try (var workspace = new TemporaryWorkspace(directory)) {
            Path input = workspace.file("input.mp4");
            Path voice = workspace.file("speech.ogg");
            Path card = CreativeOverlay.title(workspace, "Тест автора · 100% <свет> & [тени]");
            runner.run(List.of(ffmpeg, "-y", "-f", "lavfi", "-i", "sine=frequency=900:duration=2",
                    "-c:a", "libopus", voice.toString()), timeout);
            for (boolean audio : List.of(false, true)) {
                var args = new ArrayList<>(List.of(ffmpeg, "-y", "-f", "lavfi", "-i",
                        "color=gray:s=360x640:r=25:d=7"));
                if (audio) {
                    args.addAll(List.of("-f", "lavfi", "-i", "sine=frequency=440:duration=7", "-c:a", "aac"));
                }
                args.addAll(List.of("-c:v", "libx264", input.toString()));
                runner.run(args, timeout);
                var info = processor.probe(input);
                if (audio) {
                    info = info.edited(VideoEdit.parse("4-7,0-3"));
                }
                for (boolean preview : List.of(true, false)) {
                    Path output = workspace.file("export.mp4");
                    processor.creative(input, output, info,
                            new CreativeOverlay(card, voice, true, preview), p -> {});
                    assertEquals(preview ? "270,480" : "360,640", videoDimensions(output));
                    assertTrue(processor.probe(output).audio());
                    assertEquals(info.durationSeconds(), processor.probe(output).durationSeconds(), .1);
                    Path pixels = workspace.file("title.gray");
                    runner.run(List.of(ffmpeg, "-y", "-i", output.toString(), "-vf",
                            "fps=1,format=gray", "-f", "rawvideo", pixels.toString()), timeout);
                    byte[] data = Files.readAllBytes(pixels);
                    int bright = 0;
                    int late = 0;
                    int frameSize = preview ? 270 * 480 : 360 * 640;
                    for (int i = 0; i < frameSize; i++) {
                        if (Byte.toUnsignedInt(data[i]) > 175) {
                            bright++;
                        }
                        if (Byte.toUnsignedInt(data[5 * frameSize + i]) > 175) {
                            late++;
                        }
                    }
                    assertTrue(bright > 100, "Missing title");
                    assertEquals(0, late);
                    assertTrue(volume(output, .5) > 250);
                    assertEquals(audio, volume(output, 4) > 50);
                }
                Path voiceOnly = workspace.file("voice-only.mp4");
                processor.creative(input, voiceOnly, info, new CreativeOverlay(null, voice, false, false), p -> {});
                assertTrue(volume(voiceOnly, .5) > 250);
                assertTrue(volume(voiceOnly, 4) < 10);
                Path original = workspace.file("original.mp4");
                processor.creative(input, original, info, new CreativeOverlay(card, null, false, false), p -> {});
                assertEquals(audio, processor.probe(original).audio());
            }
        }
    }

    private double volume(Path file, double position) throws Exception {
        Path samples = directory.resolve("level.pcm");
        runner.run(List.of(ffmpeg, "-y", "-ss", Double.toString(position), "-i", file.toString(),
                "-t", "0.5", "-ac", "1", "-ar", "8000", "-f", "s16le", samples.toString()), timeout);
        var buffer = java.nio.ByteBuffer.wrap(Files.readAllBytes(samples)).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        assertTrue(buffer.remaining() >= 7000);
        double sum = 0;
        while (buffer.remaining() >= 2) {
            sum += Math.abs((int) buffer.getShort());
        }
        return sum / (buffer.capacity() / 2);
    }

    @Test
    void rejectsDisguisedGarbage() throws Exception {
        Path input = Files.writeString(directory.resolve("bad.mp4"), "not a video");
        assertEquals(
                422,
                assertThrows(
                                VideoException.class,
                                () ->
                                        processor.process(
                                                input,
                                                directory.resolve("out.mp4"),
                                                new ProcessingOptions(1.01, .98)))
                        .status()
                        .value());
    }

    @Test
    void hardModeReportsRealProgressAndChangesVideo() throws Exception {
        Path input = directory.resolve("input.mp4"),
                basic = directory.resolve("basic.mp4"),
                hard = directory.resolve("hard.mp4");
        runner.run(
                List.of(
                        ffmpeg,
                        "-y",
                        "-f",
                        "lavfi",
                        "-i",
                        "testsrc2=size=320x240:rate=30:duration=2",
                        "-c:v",
                        "libx264",
                        input.toString()),
                timeout);
        var options = new ProcessingOptions(1.04, .94);
        processor.process(input, basic, options);
        var progress = new java.util.concurrent.CopyOnWriteArrayList<Integer>();
        processor.process(input, hard, options, true, progress::add);
        assertFalse(progress.isEmpty());
        assertEquals(100, progress.getLast());
        assertTrue(progress.stream().anyMatch(value -> value < 100));
        assertTrue(progress.stream().allMatch(value -> value >= 0 && value <= 100));
        assertNotEquals(new HashService().sha256(basic), new HashService().sha256(hard));
    }

    @Test
    void newBatchesChangeDecodedVideoAndReplayKeepsTheSameVariant() throws Exception {
        Path input = directory.resolve("source.mp4");
        runner.run(List.of(ffmpeg, "-y", "-f", "lavfi", "-i",
                "testsrc2=size=180x320:rate=30:duration=1", "-c:v", "libx264", input.toString()), timeout);
        var options = new ProcessingOptions(1.04, .94);
        var info = processor.probe(input);
        var hashes = new HashService();
        for (boolean hard : List.of(false, true)) {
            Path first = directory.resolve("first-" + hard + ".mp4");
            Path second = directory.resolve("second-" + hard + ".mp4");
            Path replay = directory.resolve("replay-" + hard + ".mp4");
            processor.process(input, first, options, hard, percent -> {}, info, "job-a-0");
            processor.process(input, second, options, hard, percent -> {}, info, "job-b-0");
            processor.process(input, replay, options, hard, percent -> {}, info, "job-a-0");

            assertNotEquals(decodedVideoHash(first), decodedVideoHash(second));
            assertEquals(hashes.sha256(first), hashes.sha256(replay));
        }
        assertEquals(videoDimensions(directory.resolve("first-false.mp4")),
                videoDimensions(directory.resolve("first-true.mp4")));
    }

    private String decodedVideoHash(Path file) {
        return runner.run(List.of(ffmpeg, "-v", "error", "-i", file.toString(),
                "-map", "0:v:0", "-c:v", "rawvideo", "-f", "hash", "-"), timeout).strip();
    }

    private String videoDimensions(Path file) {
        return runner.run(List.of(ffprobe, "-v", "error", "-select_streams", "v:0",
                "-show_entries", "stream=width,height", "-of", "csv=p=0", file.toString()),
                timeout).strip();
    }
}
