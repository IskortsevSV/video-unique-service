package io.github.iskortsevsv.video.dto;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/** Упорядоченные отрезки одного исходника в миллисекундах. Пустой список оставляет видео целиком. */
public record VideoEdit(List<Part> parts) {
    public static final VideoEdit FULL = new VideoEdit(List.of());
    private static final String EXAMPLE = "Пример монтажа в секундах — cut=12-20,0-4.";

    /** Правая граница отрезка не входит в результат. */
    public record Part(long start, long end) {
        public Part {
            if (start < 0 || end <= start || end - start < 1000) {
                throw new IllegalArgumentException("Каждый фрагмент должен длиться хотя бы секунду.");
            }
        }

        public long length() {
            return end - start;
        }
    }

    public VideoEdit {
        parts = List.copyOf(parts);
        if (parts.size() > 6) {
            throw new IllegalArgumentException("Укажите до шести фрагментов.");
        }
        for (int i = 0; i < parts.size(); i++) {
            Part a = parts.get(i);
            for (Part b : parts.subList(0, i)) {
                if (a.start < b.end && b.start < a.end) {
                    throw new IllegalArgumentException("Фрагменты не должны пересекаться.");
                }
            }
        }
    }

    /** Разбирает только числовые границы. Пользовательский текст не поступает в фильтры FFmpeg. */
    public static VideoEdit parse(String value) {
        var result = new ArrayList<Part>();
        for (String item : value.split(",", -1)) {
            String[] pair = item.split("-", -1);
            if (pair.length != 2) {
                throw new IllegalArgumentException(EXAMPLE);
            }
            result.add(new Part(millis(pair[0]), millis(pair[1])));
        }
        return new VideoEdit(result);
    }

    private static long millis(String value) {
        if (!value.matches("[0-9]{1,6}(\\.[0-9]{1,3})?")) {
            throw new IllegalArgumentException(EXAMPLE);
        }
        return new java.math.BigDecimal(value).movePointRight(3).longValueExact();
    }

    /** Длительность выбранных сцен до применения скорости. */
    public double duration(double sourceSeconds) {
        if (parts.isEmpty()) {
            return sourceSeconds;
        }
        if (!Double.isFinite(sourceSeconds) || sourceSeconds <= 0) {
            throw new IllegalArgumentException("Не удалось определить длительность для монтажа.");
        }
        long total = 0;
        for (Part part : parts) {
            if (part.end > Math.round(sourceSeconds * 1000)) {
                throw new IllegalArgumentException("Фрагмент выходит за конец видео. Длительность — "
                        + seconds(Math.round(sourceSeconds * 1000)) + " с.");
            }
            total += part.length();
        }
        return total / 1000.0;
    }

    public static String seconds(long millis) {
        return java.math.BigDecimal.valueOf(millis, 3).stripTrailingZeros().toPlainString();
    }

    /** Каноническая запись для журнала и подписи к ролику. */
    public String ranges() {
        return parts.stream().map(p -> seconds(p.start) + "-" + seconds(p.end))
                .collect(Collectors.joining(","));
    }
}
