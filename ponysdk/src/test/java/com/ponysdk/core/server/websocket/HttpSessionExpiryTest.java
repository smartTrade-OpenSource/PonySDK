/*
 * Copyright (c) 2026 PonySDK — Licensed under the Apache License, Version 2.0
 */

package com.ponysdk.core.server.websocket;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.servlet.ServletHolder;
import org.eclipse.jetty.ee11.websocket.server.config.JettyWebSocketServletContainerInitializer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import com.ponysdk.core.server.application.ApplicationConfiguration;
import com.ponysdk.core.server.application.ApplicationManager;
import com.ponysdk.core.server.application.UIContext;

/**
 * A page talks on its WebSocket only: it makes no HTTP request, so a container with an inactivity timeout sees its HTTP
 * session idle. The session of a context must not expire under it, or its reconnection, which arrives with the same
 * cookie, would find no Application and no context.
 */
public class HttpSessionExpiryTest {

    private static final int SESSION_TIMEOUT_SECONDS = 1;

    private Server server;
    private ServerConnector connector;
    private ApplicationManager applicationManager;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    // One client, so the reconnection carries the session cookie of the first handshake, as a browser does
    private final HttpClient http = HttpClient.newBuilder().executor(executor).cookieHandler(new CookieManager()).build();
    private final java.util.Map<WebSocket, CompletableFuture<Void>> closedByServer = new java.util.concurrent.ConcurrentHashMap<>();
    private WebSocket client;

    @BeforeEach
    public void setUp() throws Exception {
        applicationManager = Mockito.mock(ApplicationManager.class);
        final ApplicationConfiguration configuration = new ApplicationConfiguration();
        configuration.setHeartBeatPeriod(0, TimeUnit.SECONDS);
        configuration.setReconnectionTimeoutMs(10_000);
        Mockito.when(applicationManager.getConfiguration()).thenReturn(configuration);

        final ServletContextHandler context = new ServletContextHandler(ServletContextHandler.SESSIONS);
        context.getSessionHandler().setMaxInactiveInterval(SESSION_TIMEOUT_SECONDS);
        context.addServlet(new ServletHolder(new WebSocketServlet(applicationManager)), "/*");
        JettyWebSocketServletContainerInitializer.configure(context, null);
        server = new Server();
        connector = new ServerConnector(server);
        connector.setHost("127.0.0.1");
        server.addConnector(connector);
        server.setHandler(context);
        server.start();
    }

    @AfterEach
    public void tearDown() throws Exception {
        try {
            if (client != null && !client.isOutputClosed()) {
                client.sendClose(WebSocket.NORMAL_CLOSURE, "test done").get(5, TimeUnit.SECONDS);
                closedByServer.computeIfAbsent(client, socket -> new CompletableFuture<>()).get(5, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
            server.stop();
        }
    }

    @Test
    public void testAReconnectionWithinTheInactivityTimeoutResumesItsContext() throws Exception {
        reconnectAfter(0);
    }

    @Test
    public void testAReconnectionAfterTheInactivityTimeoutResumesItsContext() throws Exception {
        reconnectAfter(SESSION_TIMEOUT_SECONDS * 3000L);
    }

    private void reconnectAfter(final long idleMillis) throws Exception {
        final WebSocket first = open("/");
        final UIContext uiContext = started(1);
        Thread.sleep(idleMillis);

        first.sendClose(4000, "network drop").get(5, TimeUnit.SECONDS);
        final long suspended = System.currentTimeMillis() + 5000;
        while (!uiContext.isSuspended() && System.currentTimeMillis() < suspended) Thread.sleep(20);
        assertTrue(uiContext.isSuspended(), "suspended, waiting for its terminal");

        client = open("/?Y=" + uiContext.getID());
        final long resumed = System.currentTimeMillis() + 5000;
        while (uiContext.isSuspended() && System.currentTimeMillis() < resumed) Thread.sleep(20);

        assertFalse(uiContext.isSuspended(), "resumed on the new socket");
        assertTrue(uiContext.isAlive());
        Mockito.verify(applicationManager, Mockito.times(1)).startApplication(Mockito.any());
    }

    private WebSocket open(final String path) throws Exception {
        return http.newWebSocketBuilder().buildAsync(URI.create("ws://127.0.0.1:" + connector.getLocalPort() + path),
            new WebSocket.Listener() {

                @Override
                public CompletionStage<?> onClose(final WebSocket webSocket, final int statusCode, final String reason) {
                    closedByServer.computeIfAbsent(webSocket, socket -> new CompletableFuture<>()).complete(null);
                    return null;
                }
            }).get(10, TimeUnit.SECONDS);
    }

    /** The context of the n-th application started. */
    private UIContext started(final int count) throws Exception {
        final ArgumentCaptor<UIContext> captor = ArgumentCaptor.forClass(UIContext.class);
        Mockito.verify(applicationManager, Mockito.timeout(10_000).times(count)).startApplication(captor.capture());
        return captor.getAllValues().get(count - 1);
    }
}
