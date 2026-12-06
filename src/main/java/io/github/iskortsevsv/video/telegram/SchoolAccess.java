package io.github.iskortsevsv.video.telegram;

import io.github.iskortsevsv.video.config.TelegramProperties;
import io.github.iskortsevsv.video.config.SchoolProperties;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Хранит версии зачислений Ozhivi и однократно привязывает приглашение к личному чату. */
@Component
@ConditionalOnProperty(name = "telegram.enabled", havingValue = "true")
public class SchoolAccess {
    /** Полное состояние зачисления, полученное от школы. Конец периода исключительный. */
    public record Enrollment(long version, Status status, Instant startsAt, Instant endsAt) {}

    /** Состояние учебного доступа по данным школы. */
    public enum Status { ACTIVE, REVOKED }

    /** Ответ на синхронизацию; ссылка возвращается только для доступного к привязке приглашения. */
    public record Receipt(long version, String activationUrl) {}

    /** Персистентная запись, атомарно заменяемая вместе с привязкой чата. */
    private record Entry(long id, Enrollment enrollment, Instant inviteUntil, Long chatId) {
        boolean active(Instant now) {
            return enrollment.status() == Status.ACTIVE && !now.isBefore(enrollment.startsAt())
                    && now.isBefore(enrollment.endsAt());
        }
    }

    private final Path directory;
    private final String secret;
    private final String username;
    private final Clock clock;
    private final JsonMapper json = new JsonMapper();
    private final Map<Long, Entry> entries = new HashMap<>();

    @Autowired
    public SchoolAccess(TelegramProperties config, SchoolProperties school) throws IOException {
        this(config.offsetFile().toAbsolutePath().resolveSibling("school-enrollments"),
                school.accessKey(), school.botUsername(), Clock.systemUTC());
    }

    SchoolAccess(Path directory, String secret, String username, Clock clock) throws IOException {
        this.directory = directory;
        this.secret = secret;
        this.username = username;
        this.clock = clock;
        if (secret.isEmpty()) {
            return;
        }
        if (secret.isBlank() || secret.length() < 32 || !username.matches("[A-Za-z0-9_]{5,32}")) {
            throw new IllegalArgumentException("Invalid school integration configuration");
        }
        if (Files.notExists(directory)) {
            return;
        }
        try (var files = Files.newDirectoryStream(directory,
                file -> file.getFileName().toString().matches("[1-9][0-9]*\\.json"))) {
            for (Path file : files) {
                var entry = json.readValue(file.toFile(), Entry.class);
                if (!file.getFileName().toString().equals(entry.id() + ".json")) {
                    throw new IOException("Enrollment ID does not match file " + file.getFileName());
                }
                entries.put(entry.id(), entry);
            }
        }
    }

    /** Принимает команду в личном чате с явным именем этого бота или без адресата. */
    boolean acceptsStartCommand(String command) {
        return command.equals("/start") || command.equalsIgnoreCase("/start@" + username);
    }

    /** Без настроенного ключа API закрыт. */
    public boolean authorized(String authorization) {
        return !secret.isEmpty() && authorization != null && same("Bearer " + secret, authorization);
    }

    /** При повторе той же версии возвращает ту же ссылку; старые события не меняют права. */
    public synchronized Receipt sync(long id, Enrollment enrollment) throws IOException {
        if (secret.isEmpty()) {
            throw new IllegalStateException("School integration disabled");
        }
        if (id <= 0 || enrollment == null || enrollment.version() < 1 || enrollment.status() == null
                || enrollment.startsAt() == null || enrollment.endsAt() == null
                || !enrollment.endsAt().isAfter(enrollment.startsAt())) {
            throw new IllegalArgumentException("Invalid enrollment");
        }
        Instant now = clock.instant();
        Entry previous = entries.get(id);
        if (previous != null && previous.enrollment().version() >= enrollment.version()) {
            if (previous.enrollment().version() > enrollment.version()) {
                return new Receipt(previous.enrollment().version(), null);
            }
            if (!previous.enrollment().equals(enrollment)) {
                throw new VersionConflict();
            }
            return receipt(previous, now);
        }
        Instant inviteUntil = now.plus(Duration.ofHours(48));
        if (inviteUntil.isAfter(enrollment.endsAt())) {
            inviteUntil = enrollment.endsAt();
        }
        var entry = new Entry(id, enrollment, inviteUntil, previous == null ? null : previous.chatId());
        save(entry);
        return receipt(entry, now);
    }

    private Receipt receipt(Entry entry, Instant now) {
        String link = null;
        if (entry.chatId() == null && entry.enrollment().status() == Status.ACTIVE
                && entry.enrollment().startsAt().isBefore(entry.inviteUntil()) && now.isBefore(entry.inviteUntil())) {
            link = "https://t.me/" + username + "?start=" + token(entry);
        }
        return new Receipt(entry.enrollment().version(), link);
    }

    /** Активирует действующее приглашение и допускает безопасный повтор владельцем. */
    public synchronized boolean activate(String payload, long chatId) throws IOException {
        if (secret.isEmpty() || chatId <= 0 || !payload.matches("edu_[0-9a-z]{1,13}_[A-Za-z0-9_-]{43}")) {
            return false;
        }
        long id;
        try {
            id = Long.parseLong(payload.substring(4, payload.indexOf('_', 4)), 36);
        } catch (NumberFormatException ex) {
            return false;
        }
        var entry = entries.get(id);
        Instant now = clock.instant();
        if (entry == null || !entry.active(now) || !same(token(entry), payload)) {
            return false;
        }
        if (entry.chatId() != null) {
            return entry.chatId() == chatId;
        }
        if (!now.isBefore(entry.inviteUntil())) {
            return false;
        }
        save(new Entry(id, entry.enrollment(), entry.inviteUntil(), chatId));
        return true;
    }

    /** Учитывает все действующие зачисления пользователя, включая продления и отзывы. */
    public synchronized Optional<Instant> activeUntil(long chatId) {
        Instant now = clock.instant();
        return entries.values().stream()
                .filter(entry -> entry.chatId() != null && entry.chatId() == chatId && entry.active(now))
                .map(entry -> entry.enrollment().endsAt()).max(Instant::compareTo);
    }

    private void save(Entry entry) throws IOException {
        Files.createDirectories(directory);
        var target = directory.resolve(entry.id() + ".json");
        var tmp = directory.resolve(entry.id() + ".tmp");
        try (var channel = FileChannel.open(tmp, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            var bytes = ByteBuffer.wrap(json.writeValueAsBytes(entry));
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            channel.force(true);
        }
        TelegramStateFiles.replace(tmp, target);
        entries.put(entry.id(), entry);
    }

    private String token(Entry entry) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String message = "vuniq-school-invite/" + entry.id() + "/" + entry.enrollment().version();
            byte[] signature = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            return "edu_" + Long.toString(entry.id(), 36) + "_"
                    + Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("School invitation signing unavailable", ex);
        }
    }

    private static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    /** Одна версия зачисления получена с двумя различными наборами данных. */
    public static final class VersionConflict extends IllegalStateException {
        private VersionConflict() {
            super("Conflicting enrollment version");
        }
    }
}
