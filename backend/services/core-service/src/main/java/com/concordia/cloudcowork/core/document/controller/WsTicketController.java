package com.concordia.cloudcowork.core.document.controller;

import com.concordia.cloudcowork.core.document.model.dto.CreateWsTicketDto;
import com.concordia.cloudcowork.core.document.model.vo.WsTicketVo;
import com.concordia.cloudcowork.core.document.service.WsTicketService;
import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/documents/{documentId}/ws-tickets")
public class WsTicketController {
    private final WsTicketService service;

    public WsTicketController(WsTicketService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<WsTicketVo> issueTicket(
            @PathVariable Long documentId,
            @Valid @RequestBody CreateWsTicketDto request,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        return ApiResponse.ok(service.issueTicket(
                Long.valueOf(jwt.getSubject()), documentId, request, jwt.getClaimAsString("sid")));
    }
}
