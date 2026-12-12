package io.github.iskortsevsv.video.telegram;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Формирует тексты экранов и клавиатуры Telegram-бота. */
public final class BotScreens {
    private BotScreens() {}

    static Map<String, String> button(String text, String data) {
        return Map.of("text", text, "callback_data", data);
    }

    /** Создаёт кнопки главного меню. */
    public static Object homeKeys() {
        return homeKeys(false);
    }

    static Object homeKeys(boolean creative) {
        var rows = new ArrayList<List<Map<String, String>>>();
        rows.add(List.of(button("🎬 Обработать файл", "upload")));
        if (creative) {
            rows.add(List.of(button("🎞 Creative · монтаж", "creative")));
        }
        rows.add(List.of(button("⚙️ Настройки", "settings"), button("💎 Подписка", "subscription")));
        rows.add(List.of(button("📖 Как это работает", "help")));
        return Map.of("inline_keyboard", rows);
    }

    static Object backKeys() {
        return Map.of("inline_keyboard", List.of(List.of(button("← Главное меню", "home"))));
    }

    static Object settingsKeys(BotUserStore.Profile p, CopyAccess access) {
        var rows = new ArrayList<List<Map<String, String>>>();
        var modes = new ArrayList<Map<String, String>>();
        modes.add(button((p.hard() ? "" : "✓ ") + "✨ Basic", "mode:basic"));
        if (access != CopyAccess.BASE) {
            modes.add(button((p.hard() ? "✓ " : "") + "🔥 Hard", "mode:hard"));
        }
        rows.add(modes);
        addCopyButtons(rows, "Видео", "video:", access.selected(p, false), access.videos);
        rows.add(List.of(button("Отразить по горизонтали · " + (p.mirrorVideo() ? "вкл ✓" : "выкл"),
                p.mirrorVideo() ? "mirror:off" : "mirror:on")));
        addCopyButtons(rows, "Фото", "photo:", access.selected(p, true), access.photos);
        rows.add(List.of(button("← Главное меню", "home")));
        return Map.of("inline_keyboard", rows);
    }

    private static void addCopyButtons(List<List<Map<String, String>>> rows, String media,
            String prefix, int selected, int maximum) {
        for (int first = 1; first <= maximum; first += 5) {
            var row = new ArrayList<Map<String, String>>();
            for (int i = first; i < first + 5 && i <= maximum; i++) {
                row.add(button((selected == i ? "✓ " : "") + media + " " + i, prefix + i));
            }
            rows.add(row);
        }
    }

    static String home(String name) {
        return "Привет, "
                + escape(name)
                + " 👋\n\n<b>VUniq · студия копий</b> 🎬\n"
                + "Создавай варианты фото и видео в несколько нажатий.\n\n"
                + "✨ <b>Basic</b> — мягкое изменение скорости и масштаба.\n"
                + "🔥 <b>Hard</b> — более заметные изменения и коррекция цвета.\n\n"
                + "Свой тариф можно посмотреть в /subscription, а число копий выбрать в /settings.\n\n"
                + "Отправь фото или видео сюда 👇\n"
                + "SHA-256 показывает различие байтов, а не гарантирует уникальность для соцсетей.";
    }

    static String settings(BotUserStore.Profile p, CopyAccess access) {
        return "⚙️ <b>Настройки обработки</b>\n\nРежим: <b>"
                + (p.hard() ? "🔥 Hard" : "✨ Basic")
                + "</b>\nДоступ: <b>" + access.label + "</b>\n"
                + "Видео: " + access.selected(p, false) + " из " + access.videos
                + " · Фото: " + access.selected(p, true) + " из " + access.photos + "\n\n"
                + "Отражение меняет местами левую и правую стороны во всех копиях видео.\n"
                + (access == CopyAccess.BASE ? "В тариф входит обработка Basic." : "Hard приближает центр кадра и заметнее меняет цвет.");
    }

    static String subscription(BotUserStore.Profile p, CopyAccess access) {
        return "💎 <b>Подписка и статистика</b>\n\n🧪 Тестовый доступ — <b>без оплаты</b>.\n"
                + "Платная подписка не оформлена. Ограничения по исходникам отключены.\n\n"
                + "📊 В этом месяце: <b>"
                + p.originals()
                + "</b> исходников, <b>"
                + p.results()
                + "</b> копий.\n"
                + "🎁 Демонстрационный счётчик: осталось "
                + Math.max(0, 3 - p.originals())
                + " из 3 исходников.\n"
                + "Даже при нуле можно продолжать бесплатно.\n"
                + "🗓 Сброс статистики: "
                + p.month().plusMonths(1).atDay(1).format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))
                + " (Москва).\n\nДоступ: " + access.label + "\n"
                + "Лимит для видео: " + access.videos + ".\n"
                + "Лимит для фото: " + access.photos + ".\n\n"
                + "Доступ по покупке активируется по ссылке из письма.";
    }

    static String help(int maxInputMb, boolean pilot) {
        return "📖 <b>Как это работает</b>\n\n1. Выбери режим и число копий для фото и видео в /settings.\n"
                + "2. Отправь MP4/MOV или фото JPEG/PNG до " + maxInputMb + " МБ.\n"
                + "3. Следи за прогрессом и получай результаты.\n\n"
                + "Фото — до 20 мегапикселей; результат JPEG-файлом. Видео — MP4 с плеером. "
                + "Для точного исходного хеша отправляй медиа как файл.\n\n"
                + "Подпись необязательна: <code>speed=1.01 scale=0.98</code>. "
                + (pilot ? "Для видео можно задать только скорость или масштаб. Остальные параметры берутся из режима. "
                + "Для фото speed не применяется.\n\n"
                + "Для монтажа укажи фрагменты в секундах, например <code>cut=12-20,0-4</code>. "
                + "Бот соединит их в этом порядке. До шести фрагментов без пересечений, каждый от секунды.\n\n"
                + "Бот сравнивает фрагменты видео с оригиналом и предыдущей копией. "
                + "Оценка кадров и громкости не предсказывает решение площадки. Авторский монтаж — /creative.\n\n"
                : "Она задаёт параметры первой копии. Для фото speed не применяется.\n\n")
                + "Чёрные поля — результат уменьшения изображения. SHA-256 не гарантирует уникальность для платформ.\n"
                + "Оплата отключена. /id — ID чата.";
    }

    /** Экранирует специальные символы текста для Telegram HTML. */
    public static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
