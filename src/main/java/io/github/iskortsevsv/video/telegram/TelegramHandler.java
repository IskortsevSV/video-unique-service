package io.github.iskortsevsv.video.telegram;

import io.github.iskortsevsv.video.config.TelegramProperties;
import io.github.iskortsevsv.video.dto.ProcessingOptions;
import io.github.iskortsevsv.video.exception.VideoException;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Маршрутизирует сообщения и действия пользователей Telegram-бота. */
@Component
@ConditionalOnProperty(name = "telegram.enabled", havingValue = "true")
public class TelegramHandler {
    private final TelegramClient client;
    private final TelegramProperties config;
    private final BotUserStore users;
    private final BotJobs jobs;
    private final MediaBatchService batches;
    private final TelegramFeedback feedback;
    private final TelegramMaterials materials;
    private final SchoolAccess school;

    public TelegramHandler(
            TelegramClient client,
            TelegramProperties config,
            BotUserStore users,
            BotJobs jobs,
            MediaBatchService batches,
            TelegramFeedback feedback,
            TelegramMaterials materials,
            SchoolAccess school) {
        this.client = client;
        this.config = config;
        this.users = users;
        this.jobs = jobs;
        this.batches = batches;
        this.feedback = feedback;
        this.materials = materials;
        this.school = school;
    }

    /** Обрабатывает разрешённое обновление из личного чата или callback-запрос. */
    public void handle(JsonNode update) {
        boolean callback = update.has("callback_query");
        var query = update.path("callback_query");
        var message = callback ? query.path("message") : update.path("message");
        var chat = message.path("chat");
        long id = chat.path("id").asLong();
        if (!allowedPrivateChat(chat)) {
            return;
        }
        if (callback && query.path("from").path("id").asLong() != id) {
            return;
        }
        try {
            if (callback) {
                client.answer(query.path("id").asText());
            }
            String action =
                    callback
                            ? query.path("data").asText()
                            : message.path("text").asText("").split("\\s+")[0].split("@")[0];
            if (!callback && "/feedback_stats".equals(action)) {
                feedback.showStats(id);
                return;
            }
            if (callback && action.startsWith("fb:")) {
                feedback.handle(id, message, action);
                return;
            }
            if (materials.handle(id, message, action, callback)) {
                return;
            }
            var profile = users.get(id);
            if (!callback && "/school_invite_unavailable".equals(action)) {
                client.message(id, "Приглашение недоступно. Запросите новую ссылку в школе Ozhivi.");
                return;
            }
            var schoolUntil = school.activeUntil(id);
            var access = config.highChatIds().contains(id) || schoolUntil.isPresent()
                    ? CopyAccess.HIGH : CopyAccess.BASIC;
            String schoolInfo = schoolUntil.map(BotScreens::schoolAccess).orElse("");
            if (action.startsWith("mode:")) {
                profile = users.settings(id, action.substring(5), profile.videoCopies(), profile.photoCopies(),
                        profile.mirrorVideo());
                action = "settings";
            } else if (callback && ("mirror:on".equals(action) || "mirror:off".equals(action))) {
                profile = users.settings(id, profile.mode(), profile.videoCopies(), profile.photoCopies(),
                        "mirror:on".equals(action));
                action = "settings";
            } else if (action.startsWith("video:") || action.startsWith("photo:")) {
                boolean photoSetting = action.startsWith("photo:");
                int count = Integer.parseInt(action.substring(6));
                access.validate(photoSetting, count);
                profile = users.settings(id, profile.mode(), photoSetting ? profile.videoCopies() : count,
                        photoSetting ? count : profile.photoCopies(), profile.mirrorVideo());
                action = "settings";
            } else if (action.startsWith("copies:")) {
                // Old keyboards selected one count for both media. Show the new choices.
                action = "settings";
            }
            switch (action) {
                case "/id" -> {
                    client.message(id, "ID чата: " + id);
                    return;
                }
                case "/settings", "settings" -> {
                    show(
                            id,
                            callback,
                            message,
                            BotScreens.settings(profile, access) + schoolInfo,
                            BotScreens.settingsKeys(profile, access));
                    return;
                }
                case "/subscription", "subscription" -> {
                    show(
                            id,
                            callback,
                            message,
                            BotScreens.subscription(profile, access) + schoolInfo,
                            BotScreens.subscriptionKeys());
                    return;
                }
                case "pay:basic", "pay:pro" -> {
                    client.screen(
                            id,
                            "🧪 <b>Оплата пока не подключена</b>\n\n"
                                + "Это демонстрационная кнопка. Деньги не списываются, подписка не"
                                + " оформляется.\n"
                                + "Лимиты копий указаны в /settings. Для обработки отправь"
                                + " файл.",
                            BotScreens.homeKeys());
                    return;
                }
                case "/help", "help", "upload" -> {
                    show(id, callback, message, BotScreens.help(config.maxInputMb()), BotScreens.backKeys());
                    return;
                }
                case "/start", "/menu", "home" -> {
                    show(
                            id,
                            callback,
                            message,
                            BotScreens.home(chat.path("first_name").asText("друг")) + schoolInfo,
                            BotScreens.homeKeys());
                    return;
                }
                default -> {
                    if (callback) {
                        client.message(id, "Кнопка устарела. Откройте /start.");
                        return;
                    }
                }
            }
            boolean photo = message.has("photo");
            var media =
                    photo
                            ? message.path("photo").get(message.path("photo").size() - 1)
                            : message.has("video")
                                    ? message.path("video")
                                    : message.path("document");
            if (media == null || !media.has("file_id")) {
                client.screen(id, BotScreens.help(config.maxInputMb()), BotScreens.homeKeys());
                return;
            }
            config.checkInputSize(media.path("file_size").asLong(0));
            String name =
                    media.path("file_name")
                            .asText(photo ? "photo.jpg" : message.has("video") ? "video.mp4" : "")
                            .toLowerCase(Locale.ROOT);
            photo = photo || name.matches(".*\\.(jpg|jpeg|png)$");
            if (!photo && !name.matches(".*\\.(mp4|mov)$")) {
                throw new IllegalArgumentException("Отправьте MP4/MOV или JPEG/PNG.");
            }
            String caption = message.path("caption").asText("");
            var options =
                    caption.isBlank() && profile.hard()
                            ? new ProcessingOptions(1.04, .94)
                            : options(caption);
            int copies = access.selected(profile, photo);
            var snapshot = BotJournal.snapshot(new BotJournal.Snapshot(
                    profile.mode(), copies, options.speed(), options.scale(), !photo && profile.mirrorVideo()));
            long progress =
                    client.screen(
                            id,
                            "⏳ <b>Файл принят</b>\nКопий: "
                                    + snapshot.copies()
                                    + " · Режим: "
                                    + (snapshot.hard() ? "Hard" : "Basic")
                                    + "\nОжидает обработки…",
                            Map.of("inline_keyboard", List.of()));
            boolean isPhoto = photo;
            String fileId = media.path("file_id").asText();
            if (!jobs.submit(
                    id,
                    () ->
                            batches.run(
                                    id,
                                    message.path("message_id").asLong(),
                                    progress,
                                    fileId,
                                    isPhoto,
                                    snapshot))) {
                client.edit(
                        id,
                        progress,
                        "⏳ У вас уже есть задание или очередь заполнена. Дождитесь результата и"
                            + " отправьте файл снова.",
                        BotScreens.homeKeys());
            }
        } catch (IllegalArgumentException ex) {
            client.message(id, "⚠️ Проверьте параметры. " + ex.getMessage());
        } catch (java.io.IOException ex) {
            throw new java.io.UncheckedIOException("Cannot persist Telegram state", ex);
        }
    }

    private boolean allowedPrivateChat(JsonNode chat) {
        return "private".equals(chat.path("type").asText()) && (config.allowedChatIds().isEmpty()
                || config.allowedChatIds().contains(chat.path("id").asLong()));
    }

    static boolean schoolStart(JsonNode update) {
        String text = update.path("message").path("text").asText("");
        return text.startsWith("/start") && text.matches("(?s)/start(?:@[A-Za-z0-9_]+)?\\s+edu_.*");
    }

    /** До записи команды в журнал фиксирует владельца, для повтора сохраняет только нужный ответ. */
    JsonNode prepareSchoolStart(JsonNode update) throws java.io.IOException {
        var original = update.path("message");
        var chat = original.path("chat");
        String[] parts = original.path("text").asText().strip().split("\\s+", 2);
        boolean claimed = allowedPrivateChat(chat) && school.acceptsStartCommand(parts[0])
                && school.activate(parts[1], chat.path("id").asLong());
        var result = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        result.set("update_id", update.path("update_id"));
        ObjectNode message = result.putObject("message");
        message.set("chat", chat);
        message.set("message_id", original.path("message_id"));
        message.put("text", claimed ? "/start" : "/school_invite_unavailable");
        return result;
    }

    private void show(long chat, boolean callback, JsonNode message, String text, Object keyboard) {
        if (!callback) {
            client.screen(chat, text, keyboard);
        } else {
            try {
                client.edit(chat, message.path("message_id").asLong(), text, keyboard);
            } catch (TelegramApiException ex) {
                // Repeated selection or an uneditable old message: nothing needs to be retried.
                if (ex.errorCode() != 400) {
                    throw ex;
                }
            }
        }
    }

    static ProcessingOptions options(String caption) {
        double speed = 1.01, scale = .98;
        Set<String> seen = new HashSet<>();
        if (!caption.isBlank()) {
            for (String item : caption.strip().split("\\s+")) {
                String[] pair = item.split("=", -1);
                if (pair.length != 2
                        || !Set.of("speed", "scale").contains(pair[0])
                        || !seen.add(pair[0])) {
                    throw new IllegalArgumentException(
                            "Подпись должна иметь вид: speed=1.01 scale=0.98");
                }
                double value;
                try {
                    value = Double.parseDouble(pair[1]);
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException(
                            "Параметры должны быть числами, например 1.01.");
                }
                if (pair[0].equals("speed")) {
                    speed = value;
                } else {
                    scale = value;
                }
            }
        }
        try {
            return new ProcessingOptions(speed, scale);
        } catch (VideoException ex) {
            throw new IllegalArgumentException(
                    "Допустимые параметры: speed от 0.5 до 2.0, scale от 0.5 до 1.0.");
        }
    }
}
