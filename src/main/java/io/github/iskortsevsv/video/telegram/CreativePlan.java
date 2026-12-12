package io.github.iskortsevsv.video.telegram;

import java.util.List;
import java.util.Map;
import java.util.Properties;

/** Неизменяемые входные данные одного предпросмотра или подтверждённого экспорта. */
record CreativePlan(long source, String file, String title, String voice, boolean mix,
        boolean preview, String revision) {
    CreativePlan {
        if (source <= 0 || file.isBlank() || !revision.matches("[a-f0-9]{32}")
                || title.length() > 80 || title.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Проверьте исходник и титр Creative.");
        }
    }

    void save(Properties p) {
        p.setProperty("creative.source", Long.toString(source));
        p.setProperty("creative.file", file);
        p.setProperty("creative.title", title);
        p.setProperty("creative.voice", voice);
        p.setProperty("creative.mix", Boolean.toString(mix));
        p.setProperty("creative.preview", Boolean.toString(preview));
        p.setProperty("creative.revision", revision);
    }

    static CreativePlan read(Properties p) {
        if (!"creative".equals(p.getProperty("mode"))) {
            return null;
        }
        for (String key : List.of("creative.mix", "creative.preview")) {
            if (!List.of("true", "false").contains(p.getProperty(key, ""))) {
                throw new IllegalArgumentException("Missing Creative settings");
            }
        }
        return new CreativePlan(Long.parseLong(p.getProperty("creative.source")),
                p.getProperty("creative.file"), p.getProperty("creative.title"),
                p.getProperty("creative.voice"), Boolean.parseBoolean(p.getProperty("creative.mix")),
                Boolean.parseBoolean(p.getProperty("creative.preview")), p.getProperty("creative.revision"));
    }

    Object previewKeys() {
        return Map.of("inline_keyboard", List.of(
                List.of(BotScreens.button("✅ Получить MP4", "cr:" + revision + ":export")),
                List.of(BotScreens.button("✏️ Изменить", "cr:" + revision + ":edit"),
                        BotScreens.button("Отменить", "cr:" + revision + ":cancel"))));
    }

    @Override
    public String toString() {
        return "CreativePlan[preview=" + preview + "]";
    }
}
