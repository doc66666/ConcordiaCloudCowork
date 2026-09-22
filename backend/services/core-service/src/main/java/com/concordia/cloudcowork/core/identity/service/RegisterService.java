package com.concordia.cloudcowork.core.identity.service;

import com.concordia.cloudcowork.core.identity.model.dto.RegisterRequestDto;

public interface RegisterService {
    void register(RegisterRequestDto registerRequestDto);
}
