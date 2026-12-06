package io.github.iskortsevsv.video.controller;

import io.github.iskortsevsv.video.telegram.SchoolAccess;
import java.io.IOException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Закрытый серверный интерфейс Ozhivi для синхронизации версий зачисления. */
@RestController
@ConditionalOnProperty(name = "telegram.enabled", havingValue = "true")
public class SchoolAccessController {
    private final SchoolAccess access;

    public SchoolAccessController(SchoolAccess access) {
        this.access = access;
    }

    /** Возвращает текущую версию и, для ещё не привязанного зачисления, ссылку активации. */
    @PutMapping("/internal/school/enrollments/{id}")
    public ResponseEntity<SchoolAccess.Receipt> sync(@PathVariable long id,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody SchoolAccess.Enrollment enrollment) throws IOException {
        if (!access.authorized(authorization)) {
            return ResponseEntity.status(401).build();
        }
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(access.sync(id, enrollment));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().build();
        } catch (SchoolAccess.VersionConflict ex) {
            return ResponseEntity.status(409).build();
        }
    }
}
