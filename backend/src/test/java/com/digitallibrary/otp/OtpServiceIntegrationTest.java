package com.digitallibrary.otp;

import com.digitallibrary.BaseIntegrationTest;
import com.digitallibrary.entity.Otp;
import com.digitallibrary.exception.AuthenticationException;
import com.digitallibrary.repository.OtpRepository;
import com.digitallibrary.service.OtpService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OtpServiceIntegrationTest extends BaseIntegrationTest {

    private static final String TARGET = "otp-user@example.com";

    @Autowired private OtpService otpService;
    @Autowired private OtpRepository otpRepository;

    private Otp latest() {
        List<Otp> all = otpRepository.findAll();
        return all.stream().filter(o -> !o.isUsed()).findFirst().orElseThrow();
    }

    @Test
    void correctCode_verifiesOnce_andCannotBeReused() {
        otpService.generateAndSendOtp(null, TARGET, "LOGIN", "EMAIL");
        String code = latest().getCode();

        assertThat(otpService.verifyOtp(TARGET, "LOGIN", code)).isTrue();
        assertThatThrownBy(() -> otpService.verifyOtp(TARGET, "LOGIN", code))
                .isInstanceOf(AuthenticationException.class);
    }

    @Test
    void wrongGuesses_areCounted_andLockTheCodeAfterThree() {
        otpService.generateAndSendOtp(null, TARGET, "LOGIN", "EMAIL");
        String code = latest().getCode();
        String wrong = code.equals("111111") ? "222222" : "111111";

        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> otpService.verifyOtp(TARGET, "LOGIN", wrong))
                    .isInstanceOf(AuthenticationException.class);
        }
        // The attempt counter survived the 401s (not rolled back)...
        assertThat(otpRepository.findAll().get(0).getAttemptCount()).isEqualTo(3);
        // ...so even the right code is now refused.
        assertThatThrownBy(() -> otpService.verifyOtp(TARGET, "LOGIN", code))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("Maximum OTP attempts");
    }

    @Test
    void requestingANewCode_invalidatesThePreviousOne() {
        otpService.generateAndSendOtp(null, TARGET, "LOGIN", "EMAIL");
        String first = latest().getCode();
        otpService.generateAndSendOtp(null, TARGET, "LOGIN", "EMAIL");

        assertThat(otpRepository.findAll()).filteredOn(o -> !o.isUsed()).hasSize(1);
        if (!first.equals(latest().getCode())) {
            assertThatThrownBy(() -> otpService.verifyOtp(TARGET, "LOGIN", first))
                    .isInstanceOf(AuthenticationException.class);
        }
    }

    @Test
    void morethanFiveCodesPerHour_areRefused() {
        for (int i = 0; i < 5; i++) {
            otpService.generateAndSendOtp(null, TARGET, "LOGIN", "EMAIL");
        }
        assertThatThrownBy(() -> otpService.generateAndSendOtp(null, TARGET, "LOGIN", "EMAIL"))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("Too many OTP requests");
    }
}
