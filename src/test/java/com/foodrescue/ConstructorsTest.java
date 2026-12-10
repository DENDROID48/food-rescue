package com.foodrescue;

import com.foodrescue.config.AccountProperties;
import com.foodrescue.config.GamificationProperties;
import com.foodrescue.config.NoShowProperties;
import com.foodrescue.domain.Achievement;
import com.foodrescue.domain.User;
import com.foodrescue.repository.UserRepository;
import com.foodrescue.security.AccountTokenValidator;
import com.foodrescue.storage.PhotoFolder;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** One test per constructor that does more than store its arguments. */
class ConstructorsTest {

    @Test
    void noShowSettingsFallBackToSensibleValues() {
        NoShowProperties defaults = new NoShowProperties(0, 0, 0, -1);
        assertThat(defaults.windowDays()).isEqualTo(30);
        assertThat(defaults.limitAt()).isEqualTo(3);
        assertThat(defaults.pauseAt()).isEqualTo(5);
        assertThat(defaults.lateCancelMinutes()).isEqualTo(30);
        // Pausing must come after limiting.
        assertThat(new NoShowProperties(30, 6, 2, 0).pauseAt()).isEqualTo(7);
        assertThat(new NoShowProperties(14, 2, 4, 0).lateCancelMinutes()).isZero(); // 0 switches it off
    }

    @Test
    void gamificationSettingsNeedAPositiveChallenge() {
        assertThat(new GamificationProperties(0).monthlyChallengeUnits()).isEqualTo(400);
        assertThat(new GamificationProperties(250).monthlyChallengeUnits()).isEqualTo(250);
    }

    @Test
    void accountSettingsTidyThePublicAddress() {
        assertThat(new AccountProperties(null, null, false, true).publicUrl()).isEqualTo("http://localhost:8080");
        assertThat(new AccountProperties(" https://foodrescue.ro// ", " Food Rescue <a@b.ro> ", false, true))
                .satisfies(p -> {
                    assertThat(p.publicUrl()).isEqualTo("https://foodrescue.ro");
                    assertThat(p.mailFrom()).isEqualTo("Food Rescue <a@b.ro>");
                });
    }

    @Test
    void achievementsHaveATitleAndAPositiveTarget() {
        for (Achievement a : Achievement.values()) {
            assertThat(a.title()).isNotBlank();
            assertThat(a.description()).isNotBlank();
            assertThat(a.target()).isPositive();
        }
        assertThat(Achievement.FIVE_KG.metric()).isEqualTo(Achievement.Metric.GRAMS);
        assertThat(Achievement.FIVE_KG.target()).isEqualTo(5000);
    }

    @Test
    void photoFoldersHaveTheirOwnSubFolder() {
        assertThat(PhotoFolder.FOOD_ITEMS.folderName()).isEqualTo("food-items");
        assertThat(PhotoFolder.TEMPLATES.folderName()).isEqualTo("templates");
    }

    @Test
    void theTokenValidatorRefusesDeletedBlockedAndOldLogins() {
        UserRepository users = mock(UserRepository.class);
        AccountTokenValidator validator = new AccountTokenValidator(users);
        Instant issued = Instant.parse("2026-12-01T10:00:00Z");
        Jwt token = Jwt.withTokenValue("t").header("alg", "HS256").subject("7").issuedAt(issued)
                .claim("iat_ms", issued.toEpochMilli()).build();

        User user = new User();
        when(users.findById(7L)).thenReturn(Optional.of(user));
        assertThat(validator.validate(token).hasErrors()).isFalse();

        user.setTokensValidAfter(issued.plusSeconds(1)); // password changed after this login
        assertThat(validator.validate(token).hasErrors()).isTrue();

        user.setTokensValidAfter(null);
        user.setBlockedAt(issued);
        assertThat(validator.validate(token).hasErrors()).isTrue();

        user.setBlockedAt(null);
        user.setDeletedAt(issued);
        assertThat(validator.validate(token).hasErrors()).isTrue();

        when(users.findById(7L)).thenReturn(Optional.empty());
        assertThat(validator.validate(token).hasErrors()).isTrue();
    }
}
