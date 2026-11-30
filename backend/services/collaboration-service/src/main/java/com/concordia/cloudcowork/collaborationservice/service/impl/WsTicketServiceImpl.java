package com.concordia.cloudcowork.collaborationservice.service.impl;

import com.concordia.cloudcowork.collaborationservice.exception.*;
import com.concordia.cloudcowork.collaborationservice.model.dto.WsTicketDataDto;
import com.concordia.cloudcowork.collaborationservice.service.WsTicketService;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;

@Service
public class WsTicketServiceImpl implements WsTicketService {
    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    public WsTicketServiceImpl(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    @Override
    public WsTicketDataDto consume(String ticket) {
        if (ticket == null || !ticket.matches("[A-Za-z0-9_-]{43}")) throw new InvalidWsTicketException();
        // 拒绝非标准编码；签发端是 32 字节 Base64URL，无 padding。
        if (!Base64.getUrlEncoder().withoutPadding().encodeToString(Base64.getUrlDecoder().decode(ticket)).equals(ticket))
            throw new InvalidWsTicketException();
        final String payload;
        try {
            payload = redis.opsForValue().getAndDelete(redisKey(ticket));
        } catch (DataAccessException e) {
            // 超时结果不确定时仍拒绝，不重放、不回填票据，也不记录票据/Redis 原始错误。
            throw new WsTicketUnavailableException();
        }
        if (payload == null) throw new InvalidWsTicketException();
        final WsTicketDataDto data;
        try {
            if (payload.length() > 4096) throw new InvalidWsTicketException();
            data = json.readValue(payload, WsTicketDataDto.class);
        } catch (RuntimeException e) {
            throw new InvalidWsTicketException();
        }
        Instant now = Instant.now();
        if (data == null || data.getSchemaVersion() != 1
                || !positive(data.getUserId()) || !positive(data.getWorkspaceId())
                || !positive(data.getDocumentId()) || !positive(data.getPermissionVersion())
                || !"DOCUMENT".equals(data.getNodeType())
                || !Set.of("OWNER", "ADMIN", "EDITOR", "VIEWER").contains(Objects.toString(data.getRole(), ""))
                || !uuid(data.getSessionId()) || !uuid(data.getDeviceId()) || !uuid(data.getClientInstanceId())
                || data.getIssuedAt() == null || data.getExpiresAt() == null
                || !data.getExpiresAt().isAfter(now)
                || !data.getExpiresAt().isAfter(data.getIssuedAt())
                || data.getExpiresAt().isAfter(data.getIssuedAt().plusSeconds(60))
                || data.getIssuedAt().isAfter(now.plusSeconds(5))) {
            throw new InvalidWsTicketException();
        }
        // 只是签发时的权限，不授权正文写入；后续 JOIN 必须复核当前权限。
        return data;
    }

    private static boolean positive(Long value) { return value != null && value > 0; }
    private static boolean uuid(String value) {
        return value != null && value.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }
    public static String redisKey(String ticket) {
        try {
            return "ccw:ws:ticket:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(ticket.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 unavailable"); }
    }
}
