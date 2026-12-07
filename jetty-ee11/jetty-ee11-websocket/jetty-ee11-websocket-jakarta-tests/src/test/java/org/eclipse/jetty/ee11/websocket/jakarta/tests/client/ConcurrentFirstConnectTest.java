//
// ========================================================================
// Copyright (c) 1995 Mort Bay Consulting Pty Ltd and others.
//
// This program and the accompanying materials are made available under the
// terms of the Eclipse Public License v. 2.0 which is available at
// https://www.eclipse.org/legal/epl-2.0, or the Apache License, Version 2.0
// which is available at https://www.apache.org/licenses/LICENSE-2.0.
//
// SPDX-License-Identifier: EPL-2.0 OR Apache-2.0
// ========================================================================
//

package org.eclipse.jetty.ee11.websocket.jakarta.tests.client;

import java.net.URI;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.websocket.Session;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.websocket.jakarta.client.JakartaWebSocketClientContainer;
import org.eclipse.jetty.ee11.websocket.jakarta.server.config.JakartaWebSocketServletContainerInitializer;
import org.eclipse.jetty.ee11.websocket.jakarta.tests.EventSocket;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.websocket.core.WebSocketComponents;
import org.eclipse.jetty.websocket.core.client.WebSocketCoreClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ConcurrentFirstConnectTest
{
    private Server server;
    private ServerConnector connector;
    private JakartaWebSocketClientContainer client;

    @BeforeEach
    public void beforeEach() throws Exception
    {
        server = new Server();
        connector = new ServerConnector(server);
        server.addConnector(connector);

        ServletContextHandler context = new ServletContextHandler();
        context.setContextPath("/");
        server.setHandler(context);

        JakartaWebSocketServletContainerInitializer.configure(context, (servletContext, wsContainer) ->
            wsContainer.addEndpoint(EventSocket.class));
        server.start();
    }

    @AfterEach
    public void afterEach() throws Exception
    {
        if (client != null)
            client.stop();
        server.stop();
    }

    @Test
    public void testConcurrentFirstConnectWaitsForCoreClientStart() throws Exception
    {
        AtomicInteger coreClients = new AtomicInteger();
        CountDownLatch coreClientStarting = new CountDownLatch(1);
        CountDownLatch resumeCoreClientStart = new CountDownLatch(1);
        client = new JakartaWebSocketClientContainer(new WebSocketComponents(), components ->
        {
            coreClients.incrementAndGet();
            return new WebSocketCoreClient(null, components)
            {
                @Override
                protected void doStart() throws Exception
                {
                    coreClientStarting.countDown();
                    assertTrue(resumeCoreClientStart.await(5, TimeUnit.SECONDS));
                    super.doStart();
                }
            };
        });
        client.start();

        URI uri = URI.create("ws://localhost:" + connector.getLocalPort() + "/");

        // The first connect lazily creates the core client, which then blocks while starting.
        FutureTask<Session> first = new FutureTask<>(() -> client.connectToServer(new EventSocket(), uri));
        new Thread(first).start();
        assertTrue(coreClientStarting.await(5, TimeUnit.SECONDS));

        // The second connect must wait for the core client to be started,
        // rather than use a core client that is not started yet.
        FutureTask<Session> second = new FutureTask<>(() -> client.connectToServer(new EventSocket(), uri));
        Thread secondThread = new Thread(second);
        secondThread.start();
        await().atMost(5, TimeUnit.SECONDS).until(() -> second.isDone() ||
            secondThread.getState() == Thread.State.WAITING ||
            secondThread.getState() == Thread.State.BLOCKED);

        resumeCoreClientStart.countDown();

        Session firstSession = first.get(5, TimeUnit.SECONDS);
        Session secondSession = second.get(5, TimeUnit.SECONDS);
        assertThat(firstSession.isOpen(), is(true));
        assertThat(secondSession.isOpen(), is(true));
        assertThat(coreClients.get(), is(1));

        firstSession.close();
        secondSession.close();
    }
}
