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

package org.eclipse.jetty.ee11.test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpURI;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http.pathmap.ServletPathSpec;
import org.eclipse.jetty.http2.api.Session;
import org.eclipse.jetty.http2.api.Stream;
import org.eclipse.jetty.http2.client.HTTP2Client;
import org.eclipse.jetty.http2.frames.HeadersFrame;
import org.eclipse.jetty.http2.server.HTTP2CServerConnectionFactory;
import org.eclipse.jetty.io.AbstractEndPoint;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.handler.MinimumDataRateHandler;
import org.eclipse.jetty.server.handler.PathMappingsHandler;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.component.LifeCycle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class MinimumDataRateHandlerHTTP2Test
{
    private Server server;
    private ServerConnector connector;
    private HTTP2Client client;

    @AfterEach
    public void dispose()
    {
        LifeCycle.stop(client);
        LifeCycle.stop(server);
    }

    @Test
    public void testWriteRateTimeoutWithTCPCongestionDoesNotRecycleServletChannelBeforeCompletion() throws Exception
    {
        int congestLength = 16 * 1024 * 1024;
        int contentLength = 1000;
        long minimumWriteRate = 1000;
        long maxWriteDurationMillis = contentLength * 1000L / minimumWriteRate;

        server = new Server();
        connector = new ServerConnector(server, 1, 1, new HTTP2CServerConnectionFactory(new HttpConfiguration()));
        server.addConnector(connector);

        ServletContextHandler context = new ServletContextHandler();
        context.addServlet(new HttpServlet()
        {
            @Override
            protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException
            {
                // Aggregate a small response, so that it is written
                // by HttpOutput.complete() after the servlet returns.
                response.getOutputStream().write(new byte[contentLength]);
            }
        }, "/*");

        AtomicBoolean callbackCompleted = new AtomicBoolean();
        AtomicInteger callbackCompletions = new AtomicInteger();
        AtomicReference<Throwable> callbackFailureRef = new AtomicReference<>();
        AtomicReference<Boolean> callbackCompletedBeforeRequestRef = new AtomicReference<>();
        CountDownLatch requestCompletedLatch = new CountDownLatch(1);
        // Records the completion of the callback owned by the ServletChannel.
        Handler.Wrapper callbackRecorder = new Handler.Wrapper(context)
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback) throws Exception
            {
                // The completion listeners recycle the ServletChannel,
                // so they must run after the ServletChannel completed
                // the callback, otherwise the ServletChannel may be used
                // after being recycled, or even reused by another request.
                Request.addCompletionListener(request, x ->
                {
                    callbackCompletedBeforeRequestRef.set(callbackCompleted.get());
                    requestCompletedLatch.countDown();
                });
                return super.handle(request, response, new Callback.Nested(callback)
                {
                    @Override
                    public void succeeded()
                    {
                        callbackCompletions.incrementAndGet();
                        callbackCompleted.set(true);
                        super.succeeded();
                    }

                    @Override
                    public void failed(Throwable x)
                    {
                        callbackCompletions.incrementAndGet();
                        callbackFailureRef.set(x);
                        callbackCompleted.set(true);
                        super.failed(x);
                    }
                });
            }
        };

        AtomicReference<AbstractEndPoint> serverEndPointRef = new AtomicReference<>();
        PathMappingsHandler mappings = new PathMappingsHandler();
        mappings.addMapping(new ServletPathSpec("/congest"), new Handler.Abstract()
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback)
            {
                serverEndPointRef.set((AbstractEndPoint)request.getConnectionMetaData().getConnection().getEndPoint());
                // Large write that TCP congests the connection, outside of MinimumDataRateHandler.
                response.write(true, ByteBuffer.allocate(congestLength), callback);
                return true;
            }
        });
        mappings.addMapping(new ServletPathSpec("/"), new MinimumDataRateHandler(callbackRecorder, 0, minimumWriteRate));
        server.setHandler(mappings);
        server.start();

        client = new HTTP2Client();
        // Set large flow control windows so the server hits TCP congestion.
        int window = 2 * congestLength;
        client.setInitialSessionRecvWindow(window);
        client.setInitialStreamRecvWindow(window);
        client.start();

        Session session = client.connect(new InetSocketAddress("localhost", connector.getLocalPort()), new Session.Listener() {})
            .get(5, TimeUnit.SECONDS);

        CountDownLatch clientBlockLatch = new CountDownLatch(1);
        HttpURI congestURI = HttpURI.build("http://localhost:" + connector.getLocalPort() + "/congest");
        MetaData.Request congestRequest = new MetaData.Request("GET", congestURI, HttpVersion.HTTP_2, HttpFields.EMPTY);
        session.newStream(new HeadersFrame(congestRequest, null, true), new Stream.Listener()
        {
            @Override
            public void onDataAvailable(Stream stream)
            {
                try
                {
                    // Block here to stop reading from the network
                    // to cause the server to TCP congest.
                    clientBlockLatch.await(15, TimeUnit.SECONDS);
                    Stream.Data data = stream.readData();
                    if (data != null)
                        data.release();
                    if (data == null || !data.frame().isEndStream())
                        stream.demand();
                }
                catch (InterruptedException ignored)
                {
                }
            }
        });

        await().atMost(5, TimeUnit.SECONDS).until(() ->
        {
            AbstractEndPoint serverEndPoint = serverEndPointRef.get();
            return serverEndPoint != null && serverEndPoint.getWriteFlusher().isPending();
        });

        // Send a request whose single last write is queued behind the
        // congested writes, so that the write rate timeout expires, and
        // the HTTP/2 reset frame that cancels the write cannot be flushed.
        HttpURI uri = HttpURI.build("http://localhost:" + connector.getLocalPort() + "/");
        MetaData.Request request = new MetaData.Request("GET", uri, HttpVersion.HTTP_2, HttpFields.EMPTY);
        session.newStream(new HeadersFrame(request, null, true), new Stream.Listener() {});

        // Wait for the write rate timeout to expire.
        Thread.sleep(2 * maxWriteDurationMillis);

        // Unblock the client to read from the network, so the reset frame can be flushed.
        clientBlockLatch.countDown();

        assertTrue(requestCompletedLatch.await(15, TimeUnit.SECONDS));
        // The ServletChannel completed its callback before the
        // request was completed, which recycles the ServletChannel.
        assertEquals(Boolean.TRUE, callbackCompletedBeforeRequestRef.get());
        assertEquals(1, callbackCompletions.get());
        assertThat(callbackFailureRef.get().getMessage(), containsString("write rate is too low"));
    }
}
