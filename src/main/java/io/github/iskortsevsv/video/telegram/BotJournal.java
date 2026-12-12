package io.github.iskortsevsv.video.telegram;

import io.github.iskortsevsv.video.dto.VideoEdit;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Локальный журнал принятых обновлений. Медиафайлы в журнале не сохраняются. */
final class BotJournal {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BotJournal.class);
    private static final ThreadLocal<Item> CURRENT = new ThreadLocal<>();
    private final Path directory;
    private final JsonMapper mapper = new JsonMapper();
    private final Set<Long> active = ConcurrentHashMap.newKeySet();

    BotJournal(Path offset) {
        directory = offset.toAbsolutePath().resolveSibling(offset.getFileName() + ".jobs");
    }

    synchronized Item stage(JsonNode update) throws IOException {
        Files.createDirectories(directory);
        long id = update.path("update_id").asLong();
        Path path = directory.resolve(id + ".properties");
        if (Files.exists(quarantinePath(path))) {
            return blocked(id, path);
        }
        Properties p;
        if (Files.exists(path)) {
            try {
                p = validated(path);
            } catch (RuntimeException ex) {
                quarantine(path);
                return blocked(id, path);
            }
        } else {
            p = new Properties();
        }
        if (p.isEmpty()) {
            p.setProperty(
                    "update",
                    Base64.getEncoder()
                            .encodeToString(
                                    update.toString()
                                            .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            p.setProperty("sent", "0");
            write(path, p);
        }
        return new Item(this, id, path, p);
    }

    synchronized List<JsonNode> pending() throws IOException {
        if (!Files.exists(directory)) {
            return List.of();
        }
        List<JsonNode> updates = new ArrayList<>();
        // A previous JVM may have stopped between writing and replacing the state file.
        // Writers use the same monitor, so these files cannot belong to an active write here.
        try (var temporary = Files.list(directory)) {
            for (Path path :
                    temporary
                            .filter(p -> p.getFileName().toString().endsWith(".properties.tmp"))
                            .toList()) {
                Files.deleteIfExists(path);
            }
        }
        try (var paths = Files.list(directory)) {
            for (Path p :
                    paths.filter(x -> x.getFileName().toString().endsWith(".properties"))
                            .sorted()
                            .toList()) {
                try {
                    Properties data = validated(p);
                    if (!"true".equals(data.getProperty("done"))
                            && Long.parseLong(data.getProperty("retry-at", "0"))
                                    <= System.currentTimeMillis()) {
                        updates.add(decodeUpdate(data));
                    }
                } catch (RuntimeException ex) {
                    quarantine(p);
                }
            }
        }
        return updates;
    }

    synchronized void prune(long offset) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (var paths = Files.list(directory)) {
            for (Path p :
                    paths.filter(x -> x.getFileName().toString().endsWith(".properties"))
                            .toList()) {
                String name = p.getFileName().toString();
                try {
                    long id =
                            Long.parseLong(
                                    name.substring(0, name.length() - ".properties".length()));
                    if (id < offset && "true".equals(validated(p).getProperty("done"))) {
                        Files.deleteIfExists(p);
                    }
                } catch (RuntimeException ex) {
                    quarantine(p);
                }
            }
        }
    }

    private Path quarantinePath(Path file) {
        return directory.resolve("quarantine").resolve(file.getFileName());
    }

    private void quarantine(Path file) throws IOException {
        Path target = quarantinePath(file);
        Files.createDirectories(target.getParent());
        // The original name also serves as a durable block against replaying an unknown delivery.
        if (Files.exists(target)) {
            target = target.resolveSibling(target.getFileName() + "." + java.util.UUID.randomUUID());
        }
        Files.move(file, target);
        LOG.warn("Telegram journal record quarantined; manual review required");
    }

    private Item blocked(long id, Path path) {
        var data = new Properties();
        data.setProperty("done", "true");
        return new Item(this, id, path, data);
    }

    private JsonNode decodeUpdate(Properties data) {
        return mapper.readTree(Base64.getDecoder().decode(data.getProperty("update")));
    }

    private Properties validated(Path path) throws IOException {
        var data = read(path);
        String name = path.getFileName().toString();
        long id = Long.parseLong(name.substring(0, name.length() - ".properties".length()));
        if (id < 0 || (data.containsKey("done") && !data.getProperty("done").equals("true"))) {
            throw new IllegalArgumentException("Invalid journal record");
        }
        if ("true".equals(data.getProperty("done"))) {
            boolean failed =
                    data.size() == 2
                            && data.containsKey("failure-code")
                            && new TelegramApiException(
                                            1, Integer.parseInt(data.getProperty("failure-code")))
                                    .permanent();
            if (data.size() != 1 && !failed) {
                throw new IllegalArgumentException("Invalid completion marker");
            }
            return data;
        }
        var update = decodeUpdate(data);
        if (update == null || !update.isObject() || !update.path("update_id").isIntegralNumber()
                || update.path("update_id").asLong() != id) {
            throw new IllegalArgumentException("Invalid update identity");
        }
        int sent = Integer.parseInt(data.getProperty("sent"));
        if (Long.parseLong(data.getProperty("retry-at", "0")) < 0) {
            throw new IllegalArgumentException("Invalid retry time");
        }
        if (sent < 0 || sent > 10 || !Set.of("true", "false").contains(data.getProperty("sending", "false"))) {
            throw new IllegalArgumentException("Invalid delivery state");
        }
        boolean snapshot = data.containsKey("mode") || data.containsKey("copies")
                || data.containsKey("speed") || data.containsKey("scale") || data.containsKey("variant-key")
                || data.containsKey("mirrorVideo") || data.containsKey("video-version") || data.containsKey("cut")
                || data.containsKey("repeat-controls");
        if (snapshot) {
            int copies = Integer.parseInt(data.getProperty("copies"));
            if (!Set.of("true", "false").contains(data.getProperty("mirrorVideo", "false"))) {
                throw new IllegalArgumentException("Invalid mirrorVideo setting");
            }
            if (!Set.of("basic", "hard", "creative").contains(data.getProperty("mode"))
                    || copies < 1 || copies > 10 || sent > copies) {
                throw new IllegalArgumentException("Invalid job settings");
            }
            var creative = CreativePlan.read(data);
            if (data.containsKey("repeat-controls")) {
                if (creative != null || !"video-v3".equals(data.getProperty("video-version"))) {
                    throw new IllegalArgumentException("Invalid repeat policy");
                }
                VideoHistory.Controls.valueOf(data.getProperty("repeat-controls"));
            }
            if (creative != null && (copies != 1 || !"video-v3".equals(data.getProperty("video-version"))
                    || !"1.0".equals(data.getProperty("speed")) || !"1.0".equals(data.getProperty("scale"))
                    || !"false".equals(data.getProperty("mirrorVideo"))
                    || (creative.preview() && !data.getProperty("paid-base", "").isEmpty()))) {
                throw new IllegalArgumentException("Invalid Creative job");
            }
            new io.github.iskortsevsv.video.dto.ProcessingOptions(
                    Double.parseDouble(data.getProperty("speed")), Double.parseDouble(data.getProperty("scale")));
            if (data.containsKey("variant-key")) {
                UUID.fromString(data.getProperty("variant-key"));
            }
            if (data.containsKey("video-version")
                    && (!"video-v3".equals(data.getProperty("video-version"))
                            || !data.containsKey("variant-key"))) {
                throw new IllegalArgumentException("Invalid video version");
            }
            if (data.containsKey("cut")) {
                if (!"video-v3".equals(data.getProperty("video-version"))) {
                    throw new IllegalArgumentException("Invalid edit version");
                }
                VideoEdit.parse(data.getProperty("cut"));
            }
        } else if (sent != 0 || Boolean.parseBoolean(data.getProperty("sending"))) {
            throw new IllegalArgumentException("Missing job settings");
        }
        return data;
    }

    private static Properties read(Path path) throws IOException {
        return TelegramStateFiles.read(path);
    }

    private static void write(Path path, Properties p) throws IOException {
        TelegramStateFiles.write(path, p);
    }

    static Item current() {
        return CURRENT.get();
    }

    static void set(Item item) {
        if (item == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(item);
        }
    }

    /** Хранит и атомарно обновляет состояние одного задания журнала. */
    static final class Item {
        private final BotJournal owner;
        private final long id;
        private final Path path;
        private final Properties data;
        private volatile boolean scheduled;

        Item(BotJournal owner, long id, Path path, Properties data) {
            this.owner = owner;
            this.id = id;
            this.path = path;
            this.data = data;
        }

        boolean done() {
            return "true".equals(data.getProperty("done"));
        }

        boolean active() {
            return owner.active.contains(id);
        }

        synchronized boolean ready() {
            return Long.parseLong(data.getProperty("retry-at", "0")) <= System.currentTimeMillis();
        }

        /** Сохраняет отказ либо время повтора, не сбрасывая состояние доставки файла. */
        synchronized void failed(TelegramApiException error) throws IOException {
            if (error.permanent()) {
                data.clear();
                data.setProperty("done", "true");
                data.setProperty("failure-code", Integer.toString(error.errorCode()));
            } else {
                data.setProperty(
                        "retry-at",
                        Long.toString(System.currentTimeMillis() + error.retrySeconds() * 1000L));
            }
            persist();
        }

        void scheduled() {
            scheduled = true;
            owner.active.add(id);
        }

        void rejected() {
            scheduled = false;
            owner.active.remove(id);
        }

        void finishDispatch() throws IOException {
            if (!scheduled) {
                complete();
            }
        }

        void finishWorker() {
            owner.active.remove(id);
        }

        synchronized Snapshot snapshot(Snapshot requested) throws IOException {
            return snapshot(requested, true);
        }

        synchronized Snapshot snapshot(Snapshot requested, boolean pilot) throws IOException {
            return snapshot(requested, pilot, null);
        }

        synchronized Snapshot snapshot(Snapshot requested, boolean pilot, VideoHistory.Controls controls)
                throws IOException {
            if (!data.containsKey("mode")) {
                if (!pilot && (requested.creative() != null || !requested.edit().parts().isEmpty())) {
                    throw new IllegalArgumentException("Монтаж доступен только участникам пилота.");
                }
                data.setProperty("mode", requested.mode());
                data.setProperty("paid-base", requested.basePeriod());
                data.setProperty("pro", Boolean.toString(requested.pro()));
                data.setProperty("copies", Integer.toString(requested.copies()));
                data.setProperty("speed", Double.toString(requested.speed()));
                data.setProperty("scale", Double.toString(requested.scale()));
                data.setProperty("mirrorVideo", Boolean.toString(requested.mirrorVideo()));
                data.setProperty("variant-key", UUID.randomUUID().toString());
                if (pilot) {
                    data.setProperty("video-version", "video-v3");
                    if (controls != null && requested.creative() == null) {
                        data.setProperty("repeat-controls", controls.name());
                    }
                }
                if (requested.creative() != null) {
                    requested.creative().save(data);
                }
                if (!requested.edit().parts().isEmpty()) {
                    data.setProperty("cut", requested.edit().ranges());
                }
                persist();
            }
            return savedSnapshot();
        }

        synchronized Snapshot savedSnapshot() {
            if (!data.containsKey("mode")) {
                return null;
            }
            return new Snapshot(
                    data.getProperty("mode"),
                    Integer.parseInt(data.getProperty("copies")),
                    Double.parseDouble(data.getProperty("speed")),
                    Double.parseDouble(data.getProperty("scale")),
                    Boolean.parseBoolean(data.getProperty("mirrorVideo", "false")),
                    data.getProperty("paid-base", ""), Boolean.parseBoolean(data.getProperty("pro", "false")),
                    data.containsKey("cut") ? VideoEdit.parse(data.getProperty("cut")) : VideoEdit.FULL,
                    CreativePlan.read(data));
        }

        synchronized int sent() {
            return Integer.parseInt(data.getProperty("sent", "0"));
        }

        synchronized String variantKey() {
            return data.getProperty("variant-key");
        }

        /** Старые задания и Creative не получают новую стратегию при восстановлении. */
        synchronized VideoHistory history(long chat, String sourceHash) throws IOException {
            String controls = data.getProperty("repeat-controls");
            return controls == null ? null : new VideoHistory(owner.directory.resolveSibling("video-history"),
                    chat, sourceHash, variantKey(), VideoHistory.Controls.valueOf(controls));
        }

        synchronized String videoVersion() {
            return data.getProperty("video-version", variantKey() == null ? "video-v1" : "video-v2");
        }

        synchronized boolean uncertain() {
            return "true".equals(data.getProperty("sending"));
        }

        synchronized void sending(boolean value) throws IOException {
            data.setProperty("sending", Boolean.toString(value));
            persist();
        }

        synchronized void delivered(int count) throws IOException {
            data.setProperty("sent", Integer.toString(count));
            data.setProperty("sending", "false");
            persist();
        }

        synchronized void complete() throws IOException {
            data.clear();
            data.setProperty("done", "true");
            persist();
        }

        private void persist() throws IOException {
            synchronized (owner) {
                write(path, data);
            }
        }
    }

    /** Фиксирует параметры обработки, выбранные при приёме задания. */
    record Snapshot(String mode, int copies, double speed, double scale, boolean mirrorVideo,
            String basePeriod, boolean pro, VideoEdit edit, CreativePlan creative) {
        Snapshot(String mode, int copies, double speed, double scale, boolean mirrorVideo,
                String basePeriod, boolean pro, VideoEdit edit) {
            this(mode, copies, speed, scale, mirrorVideo, basePeriod, pro, edit, null);
        }
        Snapshot(String mode, int copies, double speed, double scale, boolean mirrorVideo) {
            this(mode, copies, speed, scale, mirrorVideo, "", false, VideoEdit.FULL);
        }
        Snapshot(String mode, int copies, double speed, double scale) {
            this(mode, copies, speed, scale, false);
        }

        boolean hard() {
            return mode.equals("hard");
        }
    }

    static Snapshot snapshot(Snapshot requested) throws IOException {
        return snapshot(requested, true, null);
    }

    static Snapshot snapshot(Snapshot requested, boolean pilot, VideoHistory.Controls controls) throws IOException {
        return current() == null ? requested : current().snapshot(requested, pilot, controls);
    }

    static void sending(boolean value) throws IOException {
        if (current() != null) {
            current().sending(value);
        }
    }

    static void delivered(int count) throws IOException {
        if (current() != null) {
            current().delivered(count);
        }
    }

    static int sent() {
        return current() == null ? 0 : current().sent();
    }

    /** Возвращает сохранённый ключ вариантов или null для старого задания. */
    static String variantKey() {
        return current() == null ? UUID.randomUUID().toString() : current().variantKey();
    }

    static String videoVersion() {
        return current() == null ? "video-v3" : current().videoVersion();
    }

    static boolean uncertain() {
        return current() != null && current().uncertain();
    }
}
