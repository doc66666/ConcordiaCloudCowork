package com.concordia.cloudcowork.collaborationservice.client;

import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.dto.DocumentAccessDto;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import feign.FeignException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
public class CoreDocumentAccessClient {
    private final CoreDocumentFeignClient feignClient;
    private final ObjectMapper json;
    private final String token;

    public CoreDocumentAccessClient(
            CoreDocumentFeignClient feignClient,
            ObjectMapper json,
            @Value("${app.realtime.internal-service-token:}") String token) {

        this.feignClient = feignClient;
        this.json = json;
        this.token = token;
    }

    /** 同步远程调用：仍然必须运行在业务线程池，不能放在 Netty EventLoop。 */
    public DocumentAccessDto check(
            Long userId, Long workspaceId, Long documentId, String sessionId) {

        if (token.isBlank()) {
            throw unavailable();
        }

        try {
            // 1. 发出远程请求。注意 Feign 接口的参数顺序。
            var response = feignClient.checkAccess(
                    documentId, userId, workspaceId, sessionId, token);

            String body = response.getBody();

            if (response.getStatusCode().value() != 200
                    || body == null
                    || body.length() > 8192) {
                throw unavailable();
            }

            // 2. HTTP 成功还不够，继续检查业务响应。
            var root = json.readTree(body);

            if (root == null
                    || !"OK".equals(root.path("code").asText())
                    || !root.path("data").isObject()) {
                throw unavailable();
            }

            var access = json.treeToValue(
                    root.get("data"), DocumentAccessDto.class);

            // 3. 保留原来的权限结果检查。
            if (!documentId.equals(access.getDocumentId())
                    || !workspaceId.equals(access.getWorkspaceId())
                    || access.getPermissionVersion() == null
                    || access.getPermissionVersion() <= 0
                    || access.getRole() == null
                    || !switch (access.getRole()) {
                case "OWNER", "ADMIN", "EDITOR", "VIEWER" -> true;
                default -> false;
            }) {
                throw unavailable();
            }

            return access;

        } catch (FeignException e) {
            if (e.status() == 404) {
                throw new RealtimeRequestException(
                        RealtimeErrorCode.DOCUMENT_NOT_ACCESSIBLE,
                        "Document is not accessible");
            }

            throw unavailable();

        } catch (RealtimeRequestException e) {
            throw e;

        } catch (RuntimeException e) {
            // 不把内部响应、服务凭据或异常详情发给浏览器。
            throw unavailable();
        }
    }

    private static RealtimeRequestException unavailable() {
        return new RealtimeRequestException(RealtimeErrorCode.AUTHORIZATION_UNAVAILABLE,
                "Document authorization is temporarily unavailable");
    }

}
