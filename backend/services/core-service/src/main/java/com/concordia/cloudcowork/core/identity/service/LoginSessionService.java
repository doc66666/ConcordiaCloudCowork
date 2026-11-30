package com.concordia.cloudcowork.core.identity.service;

import com.concordia.cloudcowork.core.identity.exception.SessionStateUnavailableException;
import com.concordia.cloudcowork.core.identity.mapper.LoginSessionMapper;
import com.concordia.cloudcowork.core.identity.model.entity.LoginSession;
import com.concordia.cloudcowork.core.identity.model.value.LoginSessionKeys;
import com.concordia.cloudcowork.core.shared.mapper.PermissionOutboxMapper;
import com.concordia.cloudcowork.core.shared.model.entity.PermissionOutboxEvent;
import com.concordia.cloudcowork.core.shared.model.enums.PermissionEventType;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

@Service
public class LoginSessionService {
    private final LoginSessionMapper mapper;
    private final PermissionOutboxMapper outbox;
    private final StringRedisTemplate redis;
    private final Clock clock;
    public LoginSessionService(LoginSessionMapper mapper, PermissionOutboxMapper outbox, StringRedisTemplate redis, Clock clock) {
        this.mapper = mapper; this.outbox = outbox; this.redis = redis; this.clock = clock;
    }
    public String create(long userId, Instant expiresAt) {
        String id = UUID.randomUUID().toString();
        if (mapper.insert(id, userId, expiresAt) != 1) throw new IllegalStateException("Login session insert failed");
        return id;
    }
    public LoginSession lock(String sid) { return mapper.lock(sid); }
    public void extend(String sid, Instant expiresAt) {
        if (mapper.extend(sid, expiresAt) != 1) throw new IllegalStateException("Revoked login session cannot be extended");
    }
    /** Called in the same transaction, while holding the stable family row lock. */
    public void revoke(LoginSession session) {
        if (mapper.revoke(session.getId(), clock.instant()) == 1) {
            var event = new PermissionOutboxEvent();
            event.setEventId(UUID.randomUUID()); event.setEventType(PermissionEventType.LOGIN_SESSION_REVOKED);
            event.setSessionId(session.getId()); event.setUserId(session.getUserId()); event.setCreatedAt(clock.instant());
            if (outbox.insert(event) != 1) throw new IllegalStateException("Session revocation outbox insert failed");
        }
        // DB commit must precede cache publication. Failure remains durable in the outbox,
        // but this HTTP request must not falsely report a fully completed logout.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { publishRevoked(session.getId()); }
        });
    }
    public void publishRevoked(String sid) {
        try { redis.opsForValue().set(LoginSessionKeys.state(sid), "REVOKED", Duration.ofDays(31)); }
        catch (RuntimeException e) { throw new SessionStateUnavailableException(e); }
    }
    public boolean isActive(String sid, long userId) {
        if (sid == null) return false;
        final String key;
        try { key = LoginSessionKeys.state(sid); } catch (IllegalArgumentException e) { return false; }
        try {
            String state = redis.opsForValue().get(key);
            if (state == null) {
                LoginSession session = mapper.find(sid);
                state = session != null && session.getRevokedAt() == null && clock.instant().isBefore(session.getExpiresAt())
                        ? "ACTIVE:" + session.getUserId() : "REVOKED";
                // Never overwrite a revocation published while this DB read was in flight.
                redis.opsForValue().setIfAbsent(key, state, Duration.ofSeconds(30));
                state = redis.opsForValue().get(key);
            }
            return ("ACTIVE:" + userId).equals(state);
        } catch (RuntimeException e) { throw new SessionStateUnavailableException(e); }
    }
}
