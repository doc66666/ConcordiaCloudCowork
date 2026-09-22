package com.concordia.cloudcowork.core.shared.model.vo;

import com.concordia.cloudcowork.core.identity.model.dto.LoginDto;
import com.concordia.cloudcowork.core.identity.model.enums.UserStatus;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class ApiResponseTest {

    @Test
    void wrapsSuccessfulDataOnlyOnce() {
        ApiResponse<String> response = ApiResponse.ok("result");

        assertThat(response.getCode()).isEqualTo("OK");
        assertThat(response.getMessage()).isEqualTo("success");
        assertThat(response.getData()).isEqualTo("result");
    }

    @Test
    void createsFailureWithoutAnotherResponseShape() {
        ApiResponse<Void> response = ApiResponse.fail(
                "INVALID_CREDENTIALS",
                "Email or password is incorrect");

        assertThat(response.getCode()).isEqualTo("INVALID_CREDENTIALS");
        assertThat(response.getMessage()).isEqualTo("Email or password is incorrect");
        assertThat(response.getData()).isNull();
    }

    @Test
    void neverSerializesLoginInternalFields() throws Exception {
        LoginDto loginDto = new LoginDto();
        loginDto.setId(1001);
        loginDto.setEmail("alice@concordia.local");
        loginDto.setPasswordHash("must-not-leak");
        loginDto.setStatus(UserStatus.ACTIVE);
        loginDto.setLockedUntil(Instant.parse("2026-09-22T01:00:00Z"));
        loginDto.setRefreshToken("refresh-token-must-not-leak");

        String json = new ObjectMapper().writeValueAsString(ApiResponse.ok(loginDto));

        assertThat(json).contains("\"id\":1001");
        assertThat(json).contains("\"email\":\"alice@concordia.local\"");
        assertThat(json).doesNotContain(
                "passwordHash",
                "must-not-leak",
                "status",
                "lockedUntil",
                "refreshToken");
    }
}
