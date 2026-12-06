package io.github.iskortsevsv.video.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Параметры серверной интеграции Ozhivi. Ключ скрыт в диагностическом выводе. */
@ConfigurationProperties("school")
public record SchoolProperties(@DefaultValue("") String accessKey,
        @DefaultValue("VUniq_bot") String botUsername) {
    @Override
    public String toString() {
        return "SchoolProperties[botUsername=" + botUsername + "]";
    }
}
