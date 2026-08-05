// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.http;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class HttpMessagesTest {

    @Test
    void rewritesPathHostAndInjectsForwardedHeaders() {
        FullHttpRequest request = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.POST, "/theuuid/rest", Unpooled.wrappedBuffer("hi".getBytes()));
        request.headers().set(HttpHeaderNames.HOST, "public.example.com");

        byte[] encoded = HttpMessages.encodeUpstreamRequest(
                request, "/rest?q=1", "upstream.internal", "203.0.113.7", true, "theuuid");
        String wire = new String(encoded, StandardCharsets.UTF_8);
        String lower = wire.toLowerCase();

        assertThat(wire).startsWith("POST /rest?q=1 HTTP/1.1");
        assertThat(lower).contains("host: upstream.internal");          // Host override
        assertThat(lower).contains("x-forwarded-for: 203.0.113.7");
        assertThat(lower).contains("x-forwarded-host: public.example.com");
        assertThat(lower).contains("x-forwarded-proto: https");
        assertThat(lower).contains("x-tunnel-uuid: theuuid");
        assertThat(lower).contains("connection: close");
        assertThat(wire).endsWith("hi");
    }

    @Test
    void keepsOriginalHostWhenNoOverride() {
        FullHttpRequest request = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "/u/x", Unpooled.EMPTY_BUFFER);
        request.headers().set(HttpHeaderNames.HOST, "keep.example.com");

        String wire = new String(
                HttpMessages.encodeUpstreamRequest(request, "/x", null, "1.2.3.4", false, "u"),
                StandardCharsets.UTF_8).toLowerCase();

        assertThat(wire).contains("host: keep.example.com");
        assertThat(wire).contains("x-forwarded-proto: http");
    }
}