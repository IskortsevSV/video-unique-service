package io.github.iskortsevsv.video.telegram;

import io.github.iskortsevsv.video.config.TelegramProperties;
import io.github.iskortsevsv.video.dto.ProcessingOptions;
import io.github.iskortsevsv.video.dto.VideoEdit;
import io.github.iskortsevsv.video.exception.VideoException;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;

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
    private final PaidAccess paid;
    private final CreativeEditor creative;

    public TelegramHandler(
            TelegramClient client,
            TelegramProperties config,
            BotUserStore users,
            BotJobs jobs,
            MediaBatchService batches,
            TelegramFeedback feedback,
            TelegramMaterials materials, PaidAccess paid, CreativeEditor creative) {
        this.creative = creative;
        this.paid = paid;
        this.client = client;
        this.config = config;
        this.users = users;
        this.jobs = jobs;
        this.batches = batches;
        this.feedback = feedback;
        this.materials = materials;
    }

    /** Погашает ссылку до журналирования, сохраняя для повтора только безопасную команду. */
    JsonNode prepareActivation(JsonNode update) throws java.io.IOException {
        var message = update.path("message");
        String text = message.path("text").asText("").strip();
        var chat = message.path("chat");
        long id = chat.path("id").asLong();
        boolean own = id > 0 && "private".equals(chat.path("type").asText())
                && message.path("from").path("id").asLong() == id
                && (config.allowedChatIds().isEmpty() || config.allowedChatIds().contains(id));
        String[] parts = text.split("\\s+", 2);
        boolean valid = own && parts.length == 2 && parts[0].matches("(?i)/start(?:@VUniq_bot)?")
                && parts[1].startsWith("pay_") && paid.activate(id, parts[1].substring(4));
        var safe = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        safe.put("update_id", update.path("update_id").asLong());
        var safeMessage = safe.putObject("message");
        safeMessage.set("chat", chat);
        safeMessage.put("message_id", message.path("message_id").asLong());
        safeMessage.put("text", valid ? "/vuniq_activated" : "/vuniq_invalid");
        return safe;
    }

    /** Обрабатывает разрешённое обновление из личного чата или callback-запрос. */
    public void handle(JsonNode update) {
        boolean callback = update.has("callback_query");
        var query = update.path("callback_query");
        var message = callback ? query.path("message") : update.path("message");
        var chat = message.path("chat");
        if (!chat.path("type").asText().equals("private")) {
            return;
        }
        long id = chat.path("id").asLong();
        if (!config.allowedChatIds().isEmpty() && !config.allowedChatIds().contains(id)) {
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
            var period = paid.current(id);
            boolean high = config.highChatIds().contains(id);
            var access = period == null ? (high ? CopyAccess.HIGH : CopyAccess.BASIC)
                    : period.plan() == CopyAccess.BASE && high ? CopyAccess.BASE_HIGH : period.plan();
            String basePeriod = period != null && period.plan() == CopyAccess.BASE && !high ? period.id() : "";
            if (creative.handle(id, message, action, callback, basePeriod, access == CopyAccess.PRO,
                    snapshot -> queue(id, snapshot.creative().source(), snapshot.creative().file(), false, snapshot))) {
                return;
            }
            boolean basicOnly = access == CopyAccess.BASE;
            boolean pilot = creative.enabled(id);
            if (basicOnly && profile.hard()) {
                profile = new BotUserStore.Profile("basic", profile.videoCopies(), profile.photoCopies(),
                        profile.mirrorVideo(), profile.originals(), profile.results(), profile.month());
            }
            if (action.startsWith("mode:")) {
                if (basicOnly && "mode:hard".equals(action)) {
                    client.message(id, "Тариф Base включает режим Basic.");
                    return;
                }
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
                            BotScreens.settings(profile, access),
                            BotScreens.settingsKeys(profile, access));
                    return;
                }
                case "/subscription", "subscription", "/vuniq_activated" -> {
                    show(
                            id,
                            callback,
                            message,
                            period == null ? BotScreens.subscription(profile, access)
                                    : paid.schedule(period),
                            BotScreens.backKeys());
                    return;
                }
                case "/vuniq_invalid" -> {
                    client.message(id, "Ссылка недействительна или покупка уже привязана к другому аккаунту.");
                    return;
                }
                case "pay:basic", "pay:pro" -> {
                    client.screen(
                            id,
                            "Эта кнопка устарела. Деньги не списываются. Ваш доступ — в /subscription.",
                            BotScreens.homeKeys());
                    return;
                }
                case "/help", "help", "upload" -> {
                    int limit = access == CopyAccess.PRO && config.localApiFiles() != null ? 500 : config.maxInputMb();
                    show(id, callback, message, BotScreens.help(limit, pilot), BotScreens.backKeys());
                    return;
                }
                case "/start", "/menu", "home" -> {
                    show(
                            id,
                            callback,
                            message,
                            BotScreens.home(chat.path("first_name").asText("друг")),
                            BotScreens.homeKeys(creative.enabled(id)));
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
                client.screen(id, BotScreens.help(config.maxInputMb(), pilot), BotScreens.homeKeys(pilot));
                return;
            }
            config.checkInputSize(media.path("file_size").asLong(0), access == CopyAccess.PRO);
            String name =
                    media.path("file_name")
                            .asText(photo ? "photo.jpg" : message.has("video") ? "video.mp4" : "")
                            .toLowerCase(Locale.ROOT);
            photo = photo || name.matches(".*\\.(jpg|jpeg|png)$");
            if (!photo && !name.matches(".*\\.(mp4|mov)$")) {
                throw new IllegalArgumentException("Отправьте MP4/MOV или JPEG/PNG.");
            }
            String caption = message.path("caption").asText("");
            // При восстановлении сохраняем версию, которую задание получило при первом приёме.
            var item = BotJournal.current();
            boolean useV3 = item != null && item.savedSnapshot() != null
                    ? item.videoVersion().equals("video-v3") : pilot;
            var parsed = parseCaption(caption, profile.hard() && ((!photo && useV3) || caption.isBlank()), useV3);
            if (photo && !parsed.edit().parts().isEmpty()) {
                throw new IllegalArgumentException("Параметр cut доступен только для видео.");
            }
            var options = parsed.options();
            int copies = access.selected(profile, photo);
            var snapshot = BotJournal.snapshot(new BotJournal.Snapshot(
                    profile.mode(), copies, options.speed(), options.scale(), !photo && profile.mirrorVideo(),
                    basePeriod,
                    access == CopyAccess.PRO, parsed.edit()), useV3,
                    useV3 && !photo ? parsed.controls() : null);
            queue(id, message.path("message_id").asLong(), media.path("file_id").asText(), photo, snapshot);
        } catch (IllegalArgumentException ex) {
            client.message(id, "⚠️ Проверьте параметры. " + ex.getMessage());
        } catch (java.io.IOException ex) {
            throw new java.io.UncheckedIOException("Cannot persist Telegram state", ex);
        }
    }

    private boolean queue(long id, long source, String fileId, boolean isPhoto, BotJournal.Snapshot snapshot) {
        long progress =
                client.screen(
                        id,
                        "⏳ <b>Файл принят</b>\nКопий: "
                                + snapshot.copies()
                                + " · Режим: "
                                + (snapshot.creative() != null ? "Creative" : snapshot.hard() ? "Hard" : "Basic")
                                + "\nОжидает обработки…",
                        Map.of("inline_keyboard", List.of()));
        Runnable process = () -> {
            try {
                if (!snapshot.basePeriod().isEmpty()
                        && !paid.admit(snapshot.basePeriod(), source)) {
                    client.edit(id, progress, "Все 50 исходников этого периода Base использованы.",
                            BotScreens.backKeys());
                    return;
                }
            } catch (java.io.IOException ex) {
                throw new java.io.UncheckedIOException(ex);
            }
            try {
                batches.run(id, source, progress, fileId, isPhoto, snapshot);
            } finally {
                if (!snapshot.basePeriod().isEmpty() && BotJournal.current() != null
                        && BotJournal.sent() == 0 && !BotJournal.uncertain()) {
                    try {
                        paid.release(snapshot.basePeriod(), source);
                    } catch (java.io.IOException ex) {
                        throw new java.io.UncheckedIOException(ex);
                    }
                }
            }
        };
        if (!(snapshot.pro() ? jobs.submitPro(id, process) : jobs.submit(id, process))) {
            client.edit(
                    id,
                    progress,
                    "⏳ У вас уже есть задание или очередь заполнена. Дождитесь результата и"
                        + " отправьте файл снова.",
                    BotScreens.homeKeys());
            return false;
        }
        return true;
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
        return options(caption, false);
    }

    static ProcessingOptions options(String caption, boolean hard) {
        return parseCaption(caption, hard).options();
    }

    record Caption(ProcessingOptions options, VideoEdit edit, VideoHistory.Controls controls) {}

    static Caption parseCaption(String caption, boolean hard) {
        return parseCaption(caption, hard, true);
    }

    private static Caption parseCaption(String caption, boolean hard, boolean pilot) {
        VideoEdit edit = VideoEdit.FULL;
        double speed = hard ? 1.04 : 1.01;
        double scale = hard ? .94 : .98;
        Set<String> seen = new HashSet<>();
        if (!caption.isBlank()) {
            for (String item : caption.strip().split("\\s+")) {
                String[] pair = item.split("=", -1);
                if (pair.length != 2
                        || !Set.of("speed", "scale", "cut").contains(pair[0])
                        || !seen.add(pair[0])) {
                    throw new IllegalArgumentException(
                            pilot ? "Пример подписи — speed=1.01 scale=0.98 cut=4-8,0-2."
                                    : "Пример подписи — speed=1.01 scale=0.98.");
                }
                if (pair[0].equals("cut")) {
                    if (!pilot) {
                        throw new IllegalArgumentException("Монтаж доступен только участникам пилота.");
                    }
                    edit = VideoEdit.parse(pair[1]);
                    continue;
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
            return new Caption(new ProcessingOptions(speed, scale), edit,
                    VideoHistory.Controls.of(seen.contains("speed"), seen.contains("scale")));
        } catch (VideoException ex) {
            throw new IllegalArgumentException(
                    "Допустимые параметры: speed от 0.5 до 2.0, scale от 0.5 до 1.0.");
        }
    }
}
