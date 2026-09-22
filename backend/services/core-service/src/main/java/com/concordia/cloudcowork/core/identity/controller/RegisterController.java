package com.concordia.cloudcowork.core.identity.controller;

import com.concordia.cloudcowork.core.identity.model.dto.RegisterRequestDto;
import com.concordia.cloudcowork.core.identity.service.RegisterService;
import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth/register")
public class RegisterController {

    private final RegisterService registerService;
    public RegisterController(RegisterService registerService) {
        this.registerService = registerService;
    }
    @PostMapping
    public ApiResponse<Void> register(
            @Valid @RequestBody RegisterRequestDto registerRequestDto) {
        registerService.register(registerRequestDto);

        return ApiResponse.ok();
    }

}
