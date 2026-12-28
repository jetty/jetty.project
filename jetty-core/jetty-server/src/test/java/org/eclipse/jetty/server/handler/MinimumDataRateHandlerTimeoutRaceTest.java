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

package org.eclipse.jetty.server.handler;

import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.http.HttpTester;
import org.eclipse.jetty.io.Connection;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.io.EndPoint;
import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.HttpChannel;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.LocalConnector;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.internal.HttpChannelState;
import org.eclipse.jetty.server.internal.HttpConnection;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.component.LifeCycle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>Forces the interleaving where the write rate timeout of a request has passed
 * its {@code COMPLETED} check and resolved the {@link HttpChannel}, but has not yet
 * called {@link HttpChannel#onFailure(Throwable)}, while the pending write completes,
 * the response completes, and the next HTTP/1 request on the same connection,
 * which reuses the same {@link HttpChannelState}, starts.</p>
 * <p>The pause between resolving the channel and calling {@code onFailure()}
 * simulates the timer thread being descheduled there.</p>
 */
public class MinimumDataRateHandlerTimeoutRaceTest
{
    private final CountDownLatch timeoutInOnFailure = new CountDownLatch(1);
    private final CountDownLatch releaseOnFailure = new CountDownLatch(1);
    private final CountDownLatch onFailureReturned = new CountDownLatch(1);
    private final AtomicReference<String> onFailureTarget = new AtomicReference<>();
    private final AtomicBoolean onFailureTaskRun = new AtomicBoolean();
    private Server server;
    private LocalConnector connector;

    @AfterEach
    public void dispose()
    {
        LifeCycle.stop(server);
    }

    private void start(Handler handler) throws Exception
    {
        AtomicBoolean pauseOnce = new AtomicBoolean(true);
        server = new Server();
        HttpConnectionFactory http = new HttpConnectionFactory(new HttpConfiguration())
        {
            @Override
            public Connection newConnection(Connector connector, EndPoint endPoint)
            {
                HttpConnection connection = new HttpConnection(getHttpConfiguration(), connector, endPoint)
                {
                    @Override
                    protected HttpChannel newHttpChannel(Server server, HttpConfiguration configuration)
                    {
                        return new HttpChannelState(this)
                        {
                            @Override
                            public Runnable onFailure(Throwable x)
                            {
                                if (!(x instanceof TimeoutException) || !pauseOnce.compareAndSet(true, false))
                                    return super.onFailure(x);

                                // The timer thread resolved this HttpChannel,
                                // and is descheduled before onFailure() runs.
                                timeoutInOnFailure.countDown();
                                try
                                {
                                    assertTrue(releaseOnFailure.await(10, TimeUnit.SECONDS));
                                }
                                catch (InterruptedException e)
                                {
                                    throw new RuntimeException(e);
                                }
                                Request current = getRequest();
                                onFailureTarget.set(current == null ? null : Request.getPathInContext(current));
                                Runnable task = super.onFailure(x);
                                onFailureReturned.countDown();
                                if (task == null)
                                    return null;
                                return () ->
                                {
                                    onFailureTaskRun.set(true);
                                    task.run();
                                };
                            }
                        };
                    }
                };
                return configure(connection, connector, endPoint);
            }
        };
        connector = new LocalConnector(server, http);
        server.addConnector(connector);
        server.setHandler(handler);
        server.start();
    }

    /**
     * Sends /slow, lets its write rate timeout pause before onFailure(),
     * completes /slow, then sends /next on the same connection.
     */
    private void slowThenNext(LocalConnector.LocalEndPoint endPoint, CountDownLatch nextHandling) throws Exception
    {
        endPoint.addInput("""
            GET /slow HTTP/1.1\r
            Host: localhost\r
            \r
            """);

        // The write rate timeout expires while the write is pending,
        // and the timer thread pauses before calling onFailure().
        assertTrue(timeoutInOnFailure.await(5, TimeUnit.SECONDS));

        // Meanwhile the client reads, so the pending write completes,
        // the response completes and the channel is recycled.
        ByteBuffer slowResponse = endPoint.waitForResponse(false, 5, TimeUnit.SECONDS);
        assertNotNull(slowResponse);
        assertThat(HttpTester.parseResponse(slowResponse).getStatus(), is(HttpStatus.OK_200));

        // The next request on the same connection starts.
        endPoint.addInput("""
            POST /next HTTP/1.1\r
            Host: localhost\r
            Content-Length: 10\r
            \r
            """);
        assertTrue(nextHandling.await(5, TimeUnit.SECONDS));
    }

    private void releaseLateTimeout() throws Exception
    {
        // The timer thread resumes, and calls onFailure().
        releaseOnFailure.countDown();
        assertTrue(onFailureReturned.await(5, TimeUnit.SECONDS));
    }

    private static boolean isSlow(Request request)
    {
        return "/slow".equals(Request.getPathInContext(request));
    }

    @Test
    public void testLateWriteRateTimeoutDoesNotFailReadsOfNextRequest() throws Exception
    {
        CountDownLatch nextHandling = new CountDownLatch(1);
        AtomicReference<Request> nextRequestRef = new AtomicReference<>();
        start(new MinimumDataRateHandler(new Handler.Abstract()
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback)
            {
                if (isSlow(request))
                {
                    // A single last write, pending because the client does not read.
                    response.write(true, ByteBuffer.allocate(1000), callback);
                    return true;
                }
                nextRequestRef.set(request);
                nextHandling.countDown();
                return true;
            }
        }, 0, 1200));

        // Bound the output to simulate TCP congestion.
        try (LocalConnector.LocalEndPoint endPoint = connector.connect(256))
        {
            slowThenNext(endPoint, nextHandling);
            releaseLateTimeout();

            // The late /slow timeout must not affect /next: send its content and read it.
            endPoint.addInput("0123456789");
            Request nextRequest = nextRequestRef.get();
            Content.Chunk chunk = await().atMost(5, TimeUnit.SECONDS).until(nextRequest::read, c -> c != null);
            String diag = "onFailure() hit " + onFailureTarget.get() + ", task run=" + onFailureTaskRun.get() + ", /next read " + chunk;
            assertFalse(Content.Chunk.isFailure(chunk), diag);
        }
    }

    @Test
    public void testLateWriteRateTimeoutDoesNotLoseWriteCallbackOfNextRequest() throws Exception
    {
        CountDownLatch nextHandling = new CountDownLatch(1);
        AtomicReference<Response> nextResponseRef = new AtomicReference<>();
        AtomicReference<Callback> nextCallbackRef = new AtomicReference<>();
        // Only /slow goes through MinimumDataRateHandler, so that
        // only the late /slow timeout can affect /next.
        Handler slow = new MinimumDataRateHandler(new Handler.Abstract()
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback)
            {
                response.write(true, ByteBuffer.allocate(1000), callback);
                return true;
            }
        }, 0, 1200);
        Handler next = new Handler.Abstract()
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback)
            {
                nextResponseRef.set(response);
                nextCallbackRef.set(callback);
                nextHandling.countDown();
                return true;
            }
        };
        start(new Handler.Sequence(new Handler.Abstract()
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback) throws Exception
            {
                return isSlow(request) && slow.handle(request, response, callback);
            }
        }, next));
        server.addBean(slow);
        slow.setServer(server);
        slow.start();

        try (LocalConnector.LocalEndPoint endPoint = connector.connect(256))
        {
            slowThenNext(endPoint, nextHandling);

            // /next performs a write, pending because the client does not read.
            CountDownLatch nextWriteCompleted = new CountDownLatch(1);
            AtomicReference<Throwable> nextWriteFailure = new AtomicReference<>();
            nextResponseRef.get().write(true, ByteBuffer.allocate(1000), Callback.from(nextWriteCompleted::countDown, x ->
            {
                nextWriteFailure.set(x);
                nextWriteCompleted.countDown();
            }));
            await().atMost(5, TimeUnit.SECONDS).until(() -> endPoint.getWriteFlusher().isPending());

            releaseLateTimeout();

            // The client reads, so the /next write completes.
            endPoint.waitForResponse(false, 5, TimeUnit.SECONDS);

            // The /next write callback must be completed, either way.
            boolean completed = nextWriteCompleted.await(5, TimeUnit.SECONDS);
            String diag = "onFailure() hit " + onFailureTarget.get() + ", task run=" + onFailureTaskRun.get() + ", /next write failure=" + nextWriteFailure.get() + ", endPoint open=" + endPoint.isOpen();
            assertTrue(completed, diag);
            nextCallbackRef.get().succeeded();
        }
    }
}
