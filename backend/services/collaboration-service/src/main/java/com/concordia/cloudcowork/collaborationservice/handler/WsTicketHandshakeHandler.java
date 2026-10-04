package com.concordia.cloudcowork.collaborationservice.handler;

import com.concordia.cloudcowork.collaborationservice.exception.*;
import com.concordia.cloudcowork.collaborationservice.model.dto.WsTicketDataDto;
import com.concordia.cloudcowork.collaborationservice.service.WsTicketService;
import io.netty.channel.*;
import io.netty.handler.codec.http.*;
import io.netty.util.AttributeKey;
import java.util.*;

public class WsTicketHandshakeHandler extends SimpleChannelInboundHandler<FullHttpRequest> {
    public static final AttributeKey<WsTicketDataDto> IDENTITY = AttributeKey.valueOf("ccw.ticket.identity");
    private final WsTicketService tickets;
    private final Set<String> allowedOrigins;
    private boolean attempted;

    public WsTicketHandshakeHandler(WsTicketService tickets, Set<String> allowedOrigins) {
        this.tickets = tickets;
        this.allowedOrigins = Set.copyOf(allowedOrigins);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
        if (attempted) { reject(ctx, HttpResponseStatus.BAD_REQUEST); return; }
        attempted = true;
        try {
            if (!request.decoderResult().isSuccess() || request.uri().length() > 2048
                    || request.method() != HttpMethod.GET || request.content().isReadable()
                    || !request.headers().containsValue(HttpHeaderNames.CONNECTION, "upgrade", true)
                    || !request.headers().contains(HttpHeaderNames.UPGRADE, "websocket", true)
                    || !"13".equals(request.headers().get(HttpHeaderNames.SEC_WEBSOCKET_VERSION))
                    || !validKey(request.headers().get(HttpHeaderNames.SEC_WEBSOCKET_KEY))) {
                reject(ctx, HttpResponseStatus.BAD_REQUEST); return;
            }
            QueryStringDecoder query = new QueryStringDecoder(request.uri());
            if (!"/realtime".equals(query.path())) { reject(ctx, HttpResponseStatus.NOT_FOUND); return; }
            var origins = request.headers().getAll(HttpHeaderNames.ORIGIN);
            if (origins.size() != 1 || !allowedOrigins.contains(origins.getFirst())) {
                reject(ctx, HttpResponseStatus.FORBIDDEN); return;
            }
            var values = query.parameters().get("ticket");
            if (query.parameters().size() != 1 || values == null || values.size() != 1) {
                reject(ctx, HttpResponseStatus.UNAUTHORIZED); return;
            }
            WsTicketDataDto identity = tickets.consume(values.getFirst());
            if (!ctx.channel().isActive()) return;
            ctx.channel().attr(IDENTITY).set(identity);
            // 清除敏感 query，同时让后面的 Netty 精确匹配 /realtime。
            request.setUri("/realtime");
            // SimpleChannelInboundHandler 会释放本次引用；向下传递须保留一次。
            ctx.fireChannelRead(request.retain());
        } catch (InvalidWsTicketException | IllegalArgumentException e) {
            reject(ctx, HttpResponseStatus.UNAUTHORIZED);
        } catch (WsTicketUnavailableException e) {
            reject(ctx, HttpResponseStatus.SERVICE_UNAVAILABLE);
        } catch (Exception e) {
            reject(ctx, HttpResponseStatus.SERVICE_UNAVAILABLE);
        }
    }

    private static boolean validKey(String key) {
        try { return key != null && Base64.getDecoder().decode(key).length == 16; }
        catch (IllegalArgumentException e) { return false; }
    }

    private static void reject(ChannelHandlerContext ctx, HttpResponseStatus status) {
        if (!ctx.channel().isActive()) return;
        var response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status);
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, 0);
        response.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
        response.headers().set(HttpHeaderNames.CONNECTION, "close");
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
    }

    @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) { ctx.close(); }
}
