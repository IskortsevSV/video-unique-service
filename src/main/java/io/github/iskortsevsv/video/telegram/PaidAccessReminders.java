package io.github.iskortsevsv.video.telegram;

import java.io.IOException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Присылает в личный чат напоминание за двое суток до окончания доступа. */
@Component
@EnableScheduling
@ConditionalOnProperty(name = "telegram.enabled", havingValue = "true")
final class PaidAccessReminders {
    private final PaidAccess access;
    private final TelegramClient client;

    PaidAccessReminders(PaidAccess access, TelegramClient client) {
        this.access = access;
        this.client = client;
    }

    @Scheduled(fixedDelay = 900_000, initialDelay = 30_000)
    void sendDue() throws IOException {
        for (var period : access.due()) {
            try {
                client.message(period.chat(), "Ваш доступ VUNIQ " + period.plan().label
                        + " закончится " + PaidAccess.date(period.end()) + ". Автосписания нет. "
                        + "Информация о ручном продлении есть в письме об оплате.");
                access.notified(period);
            } catch (TelegramApiException ex) {
                if (ex.permanent() && !ex.global()) access.notified(period);
                if (ex.global() || ex.errorCode() == 429) return;
            }
        }
    }
}
