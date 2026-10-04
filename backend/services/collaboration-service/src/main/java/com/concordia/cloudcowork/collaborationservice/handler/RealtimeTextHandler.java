package com.concordia.cloudcowork.collaborationservice.handler;

import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;

public class RealtimeTextHandler
        extends SimpleChannelInboundHandler<TextWebSocketFrame> {

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object event) throws Exception {
        if (event instanceof WebSocketServerProtocolHandler.HandshakeComplete) {
            ctx.pipeline().remove("handshakeDeadline");
            ctx.pipeline().remove("ticketAuth");
        }
        super.userEventTriggered(ctx, event);
    }

    @Override
    protected void channelRead0(
            ChannelHandlerContext ctx,
            TextWebSocketFrame message) {

        if (ctx.channel().attr(WsTicketHandshakeHandler.IDENTITY).get() == null) {
            ctx.close();
            return;
        }
        // 这里只是连接诊断回显，不是文档更新接口，VIEWER 也允许测试。
        String text = message.text();

        TextWebSocketFrame response =
                new TextWebSocketFrame("服务器收到：" + text);

        ctx.writeAndFlush(response)
                .addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
    }

    @Override
    public void exceptionCaught(
            ChannelHandlerContext ctx,
            Throwable cause) {

        ctx.close();
    }
}
