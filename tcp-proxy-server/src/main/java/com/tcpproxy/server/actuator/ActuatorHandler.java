// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.actuator;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcpproxy.server.session.Session;
import com.tcpproxy.server.session.SessionRegistry;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Serves the actuator-style management endpoints ({@code /actuator/health|info|sessions|metrics})
 * used to visualize active sessions and scrape metrics. Read-only; bound to a private interface.
 */
public final class ActuatorHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final SessionRegistry registry;
    private final PrometheusMeterRegistry prometheus;
    private final Map<String, Object> info;

    public ActuatorHandler(SessionRegistry registry, PrometheusMeterRegistry prometheus, Map<String, Object> info) {
        this.registry = registry;
        this.prometheus = prometheus;
        this.info = info;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
        if (!HttpMethod.GET.equals(request.method())) {
            writeText(ctx, HttpResponseStatus.METHOD_NOT_ALLOWED, "Only GET is supported\n");
            return;
        }
        String path = request.uri();
        int q = path.indexOf('?');
        if (q >= 0) {
            path = path.substring(0, q);
        }

        switch (path) {
            case "/actuator/health" -> writeJson(ctx, HttpResponseStatus.OK, health());
            case "/actuator/info" -> writeJson(ctx, HttpResponseStatus.OK, info);
            case "/actuator/sessions" -> writeJson(ctx, HttpResponseStatus.OK, Map.of("sessions", sessions()));
            case "/actuator/metrics" -> writeText(ctx, HttpResponseStatus.OK, prometheus.scrape());
            default -> {
                if (path.startsWith("/actuator/sessions/")) {
                    sessionDetail(ctx, path.substring("/actuator/sessions/".length()));
                } else {
                    writeText(ctx, HttpResponseStatus.NOT_FOUND, "Unknown actuator path\n");
                }
            }
        }
    }

    private Map<String, Object> health() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "UP");
        body.put("clients", registry.clientCount());
        body.put("sessions", registry.sessionCount());
        body.put("portsInUse", registry.portsInUse());
        return body;
    }

    private List<Map<String, Object>> sessions() {
        return registry.activeSessions().stream().map(ActuatorHandler::view).toList();
    }

    private void sessionDetail(ChannelHandlerContext ctx, String uuid) {
        SessionRegistry.Binding binding = registry.byUuid(uuid);
        if (binding == null) {
            writeText(ctx, HttpResponseStatus.NOT_FOUND, "No such session\n");
            return;
        }
        writeJson(ctx, HttpResponseStatus.OK, view(binding.session()));
    }

    private static Map<String, Object> view(Session s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("uuid", s.uuid());
        m.put("clientId", s.clientId());
        m.put("serviceName", s.serviceName());
        m.put("kind", s.kind());
        m.put("hostOverride", s.hostOverride());
        m.put("publicPort", s.publicPort());
        m.put("createdAt", s.createdAt().toString());
        m.put("lastActivity", s.lastActivity().toString());
        m.put("bytesToClient", s.bytesToClient());
        m.put("bytesFromClient", s.bytesFromClient());
        m.put("streamsOpened", s.streamsOpened());
        return m;
    }

    private void writeJson(ChannelHandlerContext ctx, HttpResponseStatus status, Object body) {
        try {
            byte[] bytes = JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(body);
            write(ctx, status, "application/json; charset=utf-8", bytes);
        } catch (Exception e) {
            writeText(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, "serialization error\n");
        }
    }

    private void writeText(ChannelHandlerContext ctx, HttpResponseStatus status, String text) {
        write(ctx, status, "text/plain; charset=utf-8", text.getBytes(StandardCharsets.UTF_8));
    }

    private void write(ChannelHandlerContext ctx, HttpResponseStatus status, String contentType, byte[] body) {
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(body));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
        HttpUtil.setContentLength(response, body.length);
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
    }
}