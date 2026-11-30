package com.concordia.cloudcowork.core.identity.service.impl;

import com.concordia.cloudcowork.core.identity.exception.EmailAlreadyExistsException;
import com.concordia.cloudcowork.core.identity.mapper.RegisterMapper;
import com.concordia.cloudcowork.core.identity.model.dto.RegisterRequestDto;
import com.concordia.cloudcowork.core.identity.model.entity.User;
import com.concordia.cloudcowork.core.identity.model.entity.UserCredential;
import com.concordia.cloudcowork.core.identity.model.enums.UserStatus;
import com.concordia.cloudcowork.core.identity.service.RegisterService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.concordia.cloudcowork.core.shared.cache.ReferenceDataService;

import java.time.Instant;
import java.util.Locale;

@Service
public class RegisterServiceImpl implements RegisterService {

    private final RegisterMapper registerMapper;
    private final PasswordEncoder passwordEncoder;
    private final ReferenceDataService references;
    public RegisterServiceImpl(RegisterMapper registerMapper,
                               PasswordEncoder passwordEncoder, ReferenceDataService references) {
        this.registerMapper = registerMapper;
        this.passwordEncoder = passwordEncoder;
        this.references = references;
    }

    @Override
    @Transactional
    public void register(RegisterRequestDto registerRequestDto) {

        String email = registerRequestDto.getEmail().strip();
        String emailNormalized = email
                .toLowerCase(Locale.ROOT);
        Instant now = Instant.now();

        User user = new User();
        user.setEmail(email);
        user.setEmailNormalized(emailNormalized);
        user.setDisplayName(registerRequestDto.getDisplayName().strip());
        user.setStatus(UserStatus.ACTIVE);
        user.setCreatedAt(now);
        user.setUpdatedAt(now);
        user.setRowVersion(0L);

        UserCredential userCredential = new UserCredential();
        userCredential.setPasswordHash(passwordEncoder.encode(registerRequestDto.getPassword()));
        userCredential.setFailedAttempts(0);
        userCredential.setUpdatedAt(now);
        userCredential.setPasswordChangedAt(now);

        int insertedUsers;
        try {
            insertedUsers = registerMapper.registerUser(user);
        } catch (DuplicateKeyException exception) {
            throw new EmailAlreadyExistsException(exception);
        }

        if (insertedUsers != 1) {
            throw new IllegalStateException(
                    "Expected to insert one user, but inserted " + insertedUsers);
        }
        if (user.getId() == null) {
            throw new IllegalStateException("Database did not return the generated user ID");
        }

        userCredential.setUserId(user.getId());

        int insertedCredentials = registerMapper.registerUserCredential(userCredential);
        if (insertedCredentials != 1) {
            throw new IllegalStateException(
                    "Expected to insert one user credential, but inserted " + insertedCredentials);
        }
        references.userChanged(user.getId(), emailNormalized);
    }
}
