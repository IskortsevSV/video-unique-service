package io.github.iskortsevsv.video.telegram;

import io.github.iskortsevsv.video.config.TelegramProperties;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Реестр оплаченных периодов одного экземпляра бота. Одна покупка принадлежит одному чату. */
@Component
final class PaidAccess {
    private static final long TERM = Duration.ofDays(30).toSeconds();
    private static final long NOTICE = Duration.ofDays(2).toSeconds();
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
            .withZone(ZoneId.of("Europe/Moscow"));
    private final Path file;
    private final byte[] key;
    private final Clock clock;

    @Autowired
    PaidAccess(TelegramProperties config, @Value("${VUNIQ_COMMERCE_KEY:}") String secret) {
        this(config.pollingOffsetFile().toAbsolutePath().resolveSibling("paid-access.properties"),
                secret, Clock.systemUTC());
    }

    PaidAccess(Path file, String secret, Clock clock) {
        this.file = file;
        this.key = secret.getBytes(StandardCharsets.UTF_8);
        this.clock = clock;
        if (key.length != 0 && key.length < 32) {
            throw new IllegalArgumentException("VUNIQ_COMMERCE_KEY is too short");
        }
    }

    /** Проверяет подпись до записи и атомарно закрепляет покупку за первым получателем. */
    synchronized boolean activate(long chat, String token) throws IOException {
        if (key.length == 0 || chat <= 0 || !token.matches("[A-Za-z0-9_-]{55}")) return false;
        byte[] raw = Base64.getUrlDecoder().decode(token);
        byte[] body = Arrays.copyOf(raw, 25);
        if (!MessageDigest.isEqual(Arrays.copyOfRange(raw, 25, 41), signature(body))) return false;
        var buffer = ByteBuffer.wrap(body);
        var plan = switch (buffer.get()) {
            case 1 -> CopyAccess.BASE;
            case 2 -> CopyAccess.PRO;
            default -> throw new IllegalArgumentException("Неизвестный тариф.");
        };
        String id = new UUID(buffer.getLong(), buffer.getLong()).toString();
        long issued = buffer.getLong();
        long now = clock.instant().getEpochSecond();
        if (issued <= 0 || issued > now + 300) return false;
        Properties state = TelegramStateFiles.read(file);
        if (state.containsKey(id)) return Period.read(id, state).chat() == chat;
        long start = periods(state).stream().filter(p -> p.chat() == chat)
                .mapToLong(Period::end).max().orElse(now);
        start = Math.max(start, now);
        state.setProperty(id, chat + "," + plan.name() + "," + start + "," + (start + TERM));
        TelegramStateFiles.write(file, state);
        return true;
    }

    private byte[] signature(byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update("vuniq-paid-v1\0".getBytes(StandardCharsets.US_ASCII));
            return Arrays.copyOf(mac.doFinal(body), 16);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** Действующий период задаёт лимиты. Раннее продление сохраняет свою отдельную квоту. */
    synchronized Period current(long chat) throws IOException {
        if (key.length == 0) return null;
        long now = clock.instant().getEpochSecond();
        return periods(TelegramStateFiles.read(file)).stream()
                .filter(p -> p.chat == chat && p.start <= now && now < p.end)
                .max(java.util.Comparator.comparing(p -> p.plan == CopyAccess.PRO)).orElse(null);
    }

    synchronized String schedule(Period current) throws IOException {
        var periods = periods(TelegramStateFiles.read(file)).stream()
                .filter(p -> p.chat == current.chat && p.start >= current.end)
                .sorted(java.util.Comparator.comparingLong(Period::start)).toList();
        var text = new StringBuilder("Доступ " + current.plan.label + " активен до " + date(current.end) + ".");
        if (!periods.isEmpty()) {
            var next = periods.getFirst();
            text.append(" Затем ").append(next.plan.label).append(" с ").append(date(next.start))
                    .append(". Доступ оплачен до ").append(date(periods.getLast().end)).append(".");
        }
        return text + " Автопродления нет. Настройки обработки — /settings.";
    }

    /** Списывает один исходник на запуск принятого задания, в том числе после перезапуска. */
    synchronized boolean admit(String period, long message) throws IOException {
        if (period.isEmpty()) return true;
        var state = TelegramStateFiles.read(file);
        var prefix = "use." + period + ".";
        if (state.containsKey(prefix + message)) return true;
        if (!state.containsKey(period) || state.stringPropertyNames().stream()
                .filter(k -> k.startsWith(prefix)).count() >= 50) return false;
        state.setProperty(prefix + message, "1");
        TelegramStateFiles.write(file, state);
        return true;
    }

    /** Возвращает место в квоте, если задание завершилось до отправки первой копии. */
    synchronized void release(String period, long message) throws IOException {
        var state = TelegramStateFiles.read(file);
        if (state.remove("use." + period + "." + message) != null) TelegramStateFiles.write(file, state);
    }

    /** Возвращает уведомления только для последнего оплаченного периода каждого тарифа. */
    synchronized List<Period> due() throws IOException {
        if (key.length == 0) return List.of();
        var state = TelegramStateFiles.read(file);
        var all = periods(state);
        long now = clock.instant().getEpochSecond();
        return all.stream().filter(p -> p.end > now && p.end <= now + NOTICE
                && !state.containsKey("notice." + p.id)
                && all.stream().noneMatch(n -> n.chat == p.chat && n.end > p.end))
                .toList();
    }

    synchronized void notified(Period p) throws IOException {
        var state = TelegramStateFiles.read(file);
        state.setProperty("notice." + p.id, "1");
        TelegramStateFiles.write(file, state);
    }

    private static List<Period> periods(Properties state) {
        var periods = new ArrayList<Period>();
        for (String id : state.stringPropertyNames()) {
            if (!id.contains(".")) periods.add(Period.read(id, state));
        }
        return periods;
    }

    static String date(long seconds) {
        return DATE.format(Instant.ofEpochSecond(seconds)) + " (МСК)";
    }

    /** Интервал одного оплаченного периода, включая отдельную квоту Base. */
    record Period(String id, long chat, CopyAccess plan, long start, long end) {
        static Period read(String id, Properties state) {
            String[] v = state.getProperty(id).split(",");
            return new Period(id, Long.parseLong(v[0]), CopyAccess.valueOf(v[1]),
                    Long.parseLong(v[2]), Long.parseLong(v[3]));
        }
    }
}
