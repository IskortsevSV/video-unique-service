package io.github.iskortsevsv.video.telegram;

import io.github.iskortsevsv.video.config.TelegramProperties;
import io.github.iskortsevsv.video.dto.VideoEdit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static io.github.iskortsevsv.video.telegram.BotScreens.button;

/** Редактор пилота. Только поток приёма обновлений меняет черновики, воркер получает снимок. */
@Component
@ConditionalOnProperty(name = "telegram.enabled", havingValue = "true")
final class CreativeEditor {
    private static final String PREFIX = "🎞 Creative · ";
    private static final long TTL = Duration.ofMinutes(30).toNanos();
    private final TelegramClient client;
    private final TelegramProperties config;
    private final Map<Long, Draft> drafts = new HashMap<>();

    CreativeEditor(TelegramClient client, TelegramProperties config) {
        this.client = client;
        this.config = config;
    }

    boolean enabled(long chat) {
        return chat > 0 && config.creativeChatIds().contains(chat);
    }

    @FunctionalInterface
    interface Submit {
        boolean queue(BotJournal.Snapshot snapshot) throws IOException;
    }

    private static class Draft {
        String key = key();
        String receipt = "";
        String file = "";
        String title = "";
        String voice = "";
        boolean mix = true;
        long source;
        long prompt;
        String waiting = "";
        VideoEdit edit = VideoEdit.FULL;
        long touched = System.nanoTime();

        void changed() {
            key = key();
            receipt = "";
            prompt = 0;
            waiting = "";
        }
    }

    private static String key() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    boolean handle(long chat, JsonNode message, String action, boolean callback, String period,
            boolean pro, Submit submit) throws IOException {
        var reply = message.path("reply_to_message");
        boolean answer = !callback && reply.path("from").path("is_bot").asBoolean(false)
                && reply.path("text").asText("").startsWith(PREFIX);
        boolean open = callback ? action.equals("creative") : action.equals("/creative");
        boolean cancel = !callback && action.equals("/creative_cancel");
        if (!open && !answer && !cancel && !(callback && action.startsWith("cr:"))) {
            return false;
        }
        if (!enabled(chat)) {
            client.message(chat, "Creative пока доступен только участникам пилота.");
            return true;
        }
        if (callback && !message.path("from").path("is_bot").asBoolean(false)) {
            throw new IllegalArgumentException("Кнопка Creative недействительна.");
        }
        drafts.values().removeIf(d -> System.nanoTime() - d.touched >= TTL);
        if (cancel) {
            drafts.remove(chat);
            client.message(chat, "Черновик закрыт. Уже подтверждённый экспорт продолжится.");
            return true;
        }
        var item = BotJournal.current();
        var saved = item == null ? null : item.savedSnapshot();
        if (saved != null && saved.creative() != null) {
            // Экспорт после перезапуска не зависит от памяти редактора или текущих настроек.
            Draft current = drafts.get(chat);
            if (saved.creative().preview()
                    && (current == null || !saved.creative().revision().equals(current.receipt))) {
                client.message(chat, "Предпросмотр устарел. Откройте /creative.");
                return true;
            }
            if (!submit.queue(saved) && !saved.creative().preview()) {
                throw new TelegramApiException(5);
            }
            return true;
        }
        if (open) {
            Draft d = drafts.computeIfAbsent(chat, ignored -> new Draft());
            d.touched = System.nanoTime();
            if (d.file.isEmpty()) {
                ask(chat, d, "video");
            } else {
                screen(chat, d);
            }
            return true;
        }
        Draft d = drafts.get(chat);
        if (d == null) {
            throw stale();
        }
        d.touched = System.nanoTime();
        if (answer) {
            if (d.prompt <= 0 || reply.path("message_id").asLong() != d.prompt) {
                throw stale();
            }
            accept(d, message, pro);
            d.changed();
            screen(chat, d);
            return true;
        }
        String[] parts = action.split(":", -1);
        if (parts.length != 3 || parts[1].isEmpty() || d.file.isEmpty()) {
            throw stale();
        }
        String command = parts[2];
        boolean receipt = parts[1].equals(d.receipt);
        if (!parts[1].equals(d.key) && !receipt) {
            throw stale();
        }
        if (command.equals("export") && !receipt) {
            throw stale();
        }
        switch (command) {
            case "cancel" -> {
                drafts.remove(chat);
                client.message(chat, "Черновик удалён. Начать заново — /creative.");
                return true;
            }
            case "title", "voice", "add", "ranges" -> {
                ask(chat, d, command);
                return true;
            }
            case "first" -> d.edit = VideoEdit.parse("0-5");
            case "full" -> d.edit = VideoEdit.FULL;
            case "reverse" -> d.edit = new VideoEdit(d.edit.parts().reversed());
            case "undo" -> {
                if (d.edit.parts().isEmpty()) {
                    throw stale();
                }
                d.edit = new VideoEdit(d.edit.parts().subList(0, d.edit.parts().size() - 1));
            }
            case "clearTitle" -> d.title = "";
            case "clearVoice" -> d.voice = "";
            case "mix" -> d.mix = !d.mix;
            case "edit" -> { /* Сменить версию кнопок, сохранив параметры. */ }
            case "preview", "export" -> {
                boolean preview = command.equals("preview");
                if (d.title.isEmpty() && d.voice.isEmpty() && d.edit.parts().isEmpty()) {
                    throw new IllegalArgumentException("Сначала выберите сцены, добавьте титр или озвучку.");
                }
                String revision = preview ? key() : d.receipt;
                var plan = new CreativePlan(d.source, d.file, d.title, d.voice, d.mix, preview, revision);
                var snapshot = BotJournal.snapshot(new BotJournal.Snapshot("creative", 1, 1, 1,
                        false, preview ? "" : period, pro, d.edit, plan));
                // Зафиксировать подтверждение до сетевого вызова. При сбое повторит журнал.
                if (preview) {
                    d.receipt = revision;
                } else {
                    drafts.remove(chat);
                }
                if (!submit.queue(snapshot)) {
                    if (preview) {
                        d.receipt = "";
                    } else {
                        drafts.put(chat, d);
                    }
                }
                return true;
            }
            default -> throw stale();
        }
        d.changed();
        screen(chat, d);
        return true;
    }

    private static IllegalArgumentException stale() {
        return new IllegalArgumentException("Черновик изменён или закрыт. Откройте /creative.");
    }

    private void ask(long chat, Draft d, String field) {
        String request = switch (field) {
            case "video" -> "Отправьте свой MP4 или MOV ответом на это сообщение. "
                    + "Черновик действует 30 минут бездействия, до перезапуска бота. Отмена — /creative_cancel.";
            case "title" -> "Ответьте текстом заголовка до 80 символов. Он появится на первые 5 секунд.";
            case "voice" -> "Пришлите голосовое сообщение или аудио до 20 МБ в ответ. "
                    + "Озвучка начнётся с начала монтажа, лишнее обрежется.";
            case "ranges" -> "Укажите сцены в нужном порядке, например 12-20,0-4. "
                    + "До шести непересекающихся отрезков в секундах, каждый от секунды.";
            case "add" -> "Укажите новый отрезок в секундах, например 15-21.5.";
            default -> throw stale();
        };
        d.prompt = client.filePrompt(chat, PREFIX + request);
        d.waiting = field;
    }

    private void accept(Draft d, JsonNode message, boolean pro) {
        String text = message.path("text").asText("").strip();
        switch (d.waiting) {
            case "video" -> {
                var file = message.has("video") ? message.path("video") : message.path("document");
                String name = file.path("file_name").asText(message.has("video") ? "clip.mp4" : "");
                if (!name.toLowerCase(Locale.ROOT).matches(".*\\.(mp4|mov)")
                        || file.path("file_id").asText("").isBlank()) {
                    throw new IllegalArgumentException("Ответьте видео MP4 или MOV.");
                }
                config.checkInputSize(file.path("file_size").asLong(), pro);
                d.file = file.path("file_id").asText();
                d.source = message.path("message_id").asLong();
            }
            case "title" -> {
                String title = text.replaceAll("\\s+", " ");
                if (title.isBlank() || title.length() > 80 || title.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException("Нужен короткий текст до 80 символов.");
                }
                d.title = title;
            }
            case "voice" -> {
                var file = message.has("voice") ? message.path("voice") : message.path("audio");
                if (file.path("file_id").asText("").isBlank() || file.path("file_size").asLong() > 20_000_000) {
                    throw new IllegalArgumentException("Нужно голосовое сообщение или аудио до 20 МБ.");
                }
                d.voice = file.path("file_id").asText();
            }
            case "ranges" -> d.edit = VideoEdit.parse(text);
            case "add" -> {
                var list = new ArrayList<>(d.edit.parts());
                list.addAll(VideoEdit.parse(text).parts());
                d.edit = new VideoEdit(list);
            }
            default -> throw stale();
        }
    }

    private void screen(long chat, Draft d) {
        String prefix = "cr:" + d.key + ":";
        var rows = new ArrayList<List<Map<String, String>>>();
        rows.add(List.of(button("✂️ Выбрать сцены", prefix + "ranges"), button("Первые 5 с", prefix + "first")));
        if (!d.edit.parts().isEmpty()) {
            rows.add(List.of(button("+ Сцена", prefix + "add"), button("Убрать последнюю", prefix + "undo")));
            rows.add(List.of(button("Обратить порядок", prefix + "reverse"), button("Весь ролик", prefix + "full")));
        }
        rows.add(List.of(button("Титр", prefix + "title"), button("Озвучка", prefix + "voice")));
        if (!d.title.isEmpty()) {
            rows.add(List.of(button("Убрать титр", prefix + "clearTitle")));
        }
        if (!d.voice.isEmpty()) {
            rows.add(List.of(button(d.mix ? "Только голос" : "Вернуть фон", prefix + "mix"),
                    button("Убрать голос", prefix + "clearVoice")));
        }
        rows.add(List.of(button("▶ Предпросмотр", prefix + "preview"), button("Отменить", prefix + "cancel")));
        String description = "<b>🎞 Creative · монтаж</b>\n\nСцены · "
                + (d.edit.parts().isEmpty() ? "весь ролик" : d.edit.ranges() + " с")
                + "\nТитр · " + (d.title.isEmpty() ? "нет" : BotScreens.escape(d.title))
                + "\nЗвук · " + (d.voice.isEmpty() ? "исходный" : d.mix ? "голос и тихий фон" : "только голос")
                + "\n\nОдна версия до 3 минут в исходном темпе. Предпросмотр не расходует квоту."
                + "\nВернуться — /creative. Отменить — /creative_cancel.";
        client.screen(chat, description, Map.of("inline_keyboard", rows));
    }
}
