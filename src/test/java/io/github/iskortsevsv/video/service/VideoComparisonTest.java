package io.github.iskortsevsv.video.service;

import io.github.iskortsevsv.video.dto.VideoEdit;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Проверяет выборку на границе лимита и перенос временных координат через склейку. */
class VideoComparisonTest {
    @Test
    void selectsEntireShortVideoAndBoundsUnknownOrLongInput() {
        assertEquals(List.of(new VideoComparison.Window(0, 0, 180000)),
                VideoComparison.windows(new VideoProcessor.VideoInfo(true, 180)));
        assertEquals(List.of(new VideoComparison.Window(0, 0, 6000)),
                VideoComparison.windows(new VideoProcessor.VideoInfo(false, 0)));
        assertEquals(List.of(new VideoComparison.Window(0, 0, 2000),
                        new VideoComparison.Window(99000, 99000, 2000),
                        new VideoComparison.Window(198000, 198000, 2000)),
                VideoComparison.windows(new VideoProcessor.VideoInfo(true, 200)));
    }

    @Test
    void splitsMiddleWindowAcrossReorderedClips() {
        var info = new VideoProcessor.VideoInfo(true, 240).edited(VideoEdit.parse("140-240,0-100"));
        assertEquals(List.of(new VideoComparison.Window(140000, 0, 2000),
                        new VideoComparison.Window(239000, 99000, 1000),
                        new VideoComparison.Window(0, 100000, 1000),
                        new VideoComparison.Window(98000, 198000, 2000)),
                VideoComparison.windows(info));
    }
}
