package com.concordia.cloudcowork.core.document.service.impl;

import com.concordia.cloudcowork.core.document.exception.DocumentNotFoundException;
import com.concordia.cloudcowork.core.document.exception.InvalidDocumentRequestException;
import com.concordia.cloudcowork.core.document.exception.WsTicketUnavailableException;
import com.concordia.cloudcowork.core.shared.cache.ReferenceDataService;
import com.concordia.cloudcowork.core.document.model.dto.CreateWsTicketDto;
import com.concordia.cloudcowork.core.document.model.dto.WsTicketDataDto;
import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import com.concordia.cloudcowork.core.document.model.vo.WsTicketVo;
import com.concordia.cloudcowork.core.document.service.WsTicketService;
import com.concordia.cloudcowork.core.document.service.RealtimeRouteService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;

@Service
public class WsTicketServiceImpl implements WsTicketService {
    public static final String REDIS_KEY_PREFIX = "ccw:ws:ticket:";
    private final ReferenceDataService references;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final Duration ttl;
    private final String publicUrl;
    private final SecureRandom random = new SecureRandom();
    private RealtimeRouteService routes;
    @org.springframework.beans.factory.annotation.Autowired
    public void setRoutes(RealtimeRouteService routes) { this.routes=routes; }

    public WsTicketServiceImpl(ReferenceDataService references, StringRedisTemplate redis,
            ObjectMapper objectMapper, Clock clock,
            @Value("${app.realtime.ticket-ttl-seconds:30}") long ttlSeconds,
            @Value("${app.realtime.public-url:ws://127.0.0.1:8082/realtime}") String publicUrl) {
        if (ttlSeconds < 1 || ttlSeconds > 60) {
            throw new IllegalArgumentException("ticket-ttl-seconds must be between 1 and 60");
        }
        RealtimeRouteServiceImpl.validatePublicUrl(publicUrl);
        this.references = references;
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.ttl = Duration.ofSeconds(ttlSeconds);
        this.publicUrl = publicUrl;
    }

    @Override
    public WsTicketVo issueTicket(Long userId, Long documentId, CreateWsTicketDto request, String sessionId) {
        if (userId == null || userId <= 0 || documentId == null || documentId <= 0
                || request == null || !validUuid(request.getDeviceId()) || !validUuid(request.getClientInstanceId())) {
            throw new InvalidDocumentRequestException("Positive document ID and canonical UUID client identifiers are required");
        }

        // 用户、空间、成员和节点走共享查询缓存；票据本身仍是单独的一次性凭据。
        WsTicketDataDto ticketData = references.findTicketData(userId, documentId)
                .orElseThrow(DocumentNotFoundException::new);
        if (ticketData.getNodeType() != DocumentNodeType.DOCUMENT) {
            throw new InvalidDocumentRequestException("WebSocket tickets require a DOCUMENT node, not a folder or uploaded file");
        }

        ticketData.setSessionId(sessionId);
        ticketData.setDeviceId(request.getDeviceId().toLowerCase(Locale.ROOT));
        ticketData.setClientInstanceId(request.getClientInstanceId().toLowerCase(Locale.ROOT));
        Instant issuedAt = clock.instant();
        ticketData.setIssuedAt(issuedAt);
        ticketData.setExpiresAt(issuedAt.plus(ttl));
        String payload = objectMapper.writeValueAsString(ticketData);
        // 鉴权完成后才选节点；选择失败不创建无用票据。票据仍可由任一可信 collab 实例消费。
        String endpoint=routes==null?publicUrl:routes.selectEndpoint(documentId,request.getFailedEndpoints());

        // 不分成 SET + EXPIRE：用一条命令完成 NX 写入与 TTL，避免没有过期时间的孤儿票据。
        // 极小概率的 key 碰撞也不覆盖旧票据；换随机值重试，最多三次。
        for (int attempt = 0; attempt < 3; attempt++) {
            byte[] bytes = new byte[32];
            random.nextBytes(bytes);
            String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            final Boolean stored;
            try {
                stored = redis.opsForValue().setIfAbsent(redisKey(ticket), payload, ttl);
            } catch (DataAccessException e) {
                // 超时可能已写入：不返回票据、不降级放行；孤儿 key 由短 TTL 清理。
                throw new WsTicketUnavailableException();
            }
            if (Boolean.TRUE.equals(stored)) {
                return new WsTicketVo(endpoint + "?ticket=" + ticket,
                        ttl.toSeconds(), ticketData.getExpiresAt());
            }
            if (stored == null) {
                throw new WsTicketUnavailableException();
            }
        }
        throw new WsTicketUnavailableException();
    }

    private static boolean validUuid(String value) {
        return value != null && value.matches(CreateWsTicketDto.UUID_PATTERN);
    }

    /** Redis 不直接保存 bearer ticket：消费者以后按相同规则定位 key。 */
    public static String redisKey(String ticket) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(ticket.getBytes(StandardCharsets.US_ASCII));
            return REDIS_KEY_PREFIX + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the Java runtime", e);
        }
    }
}
