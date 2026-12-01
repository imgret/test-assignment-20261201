package com.example.homework.notification;

import java.util.Locale;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class NotificationHashTests {

    @Test
    void hashIsDeterministicLowercaseSha256OfFramedUtf8Fields() {
        assertThat(NotificationHash.calculate(NotificationType.EMAIL, "buyer", "hello"))
                .isEqualTo("39149a206656e5af28e4de2c3b815ba6cf01668c5c412e8927bd6d1e47e506f0");
        assertThat(NotificationHash.calculate(NotificationType.PUSH, "\u00e4", "\u20ac"))
                .isEqualTo("f830a199a6635b7462fe303ddbc09fb360978a2e970374badcbd350ff803b6a4");
    }

    @Test
    void framingPreventsAmbiguousConcatenationAndEveryFieldAffectsIdentity() {
        String hash = NotificationHash.calculate(NotificationType.EMAIL, "ab", "c");
        assertThat(hash).isNotEqualTo(NotificationHash.calculate(NotificationType.EMAIL, "a", "bc"));
        assertThat(hash).isNotEqualTo(NotificationHash.calculate(NotificationType.SMS, "ab", "c"));
        assertThat(NotificationHash.calculate(NotificationType.EMAIL, "a|b", "c"))
                .isNotEqualTo(NotificationHash.calculate(NotificationType.EMAIL, "a", "b|c"));
    }

    @Test
    void typeNormalizationDoesNotDependOnServerLocale() {
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            assertThat(NotificationType.fromJson(" email ")).isEqualTo(NotificationType.EMAIL);
        } finally {
            Locale.setDefault(previous);
        }
    }
}
