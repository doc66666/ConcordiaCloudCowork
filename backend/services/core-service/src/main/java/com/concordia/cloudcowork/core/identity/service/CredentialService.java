package com.concordia.cloudcowork.core.identity.service;

import com.concordia.cloudcowork.core.identity.model.dto.LoginRequestDto;
import com.concordia.cloudcowork.core.identity.model.dto.LoginDto;

public interface CredentialService {

    LoginDto login(LoginRequestDto loginRequestDto);
}
