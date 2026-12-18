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
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.http.HttpTester;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.LocalConnector;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.component.LifeCycle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class MinimumDataRateHandlerTest
{
    private Server server;
    private LocalConnector connector;

    private void start(Handler handler) throws Exception
    {
        server = new Server();
        connector = new LocalConnector(server);
        server.addConnector(connector);

        server.setHandler(handler);
        server.start();
    }

    @AfterEach
    public void dispose() throws Exception
    {
        LifeCycle.stop(server);
    }

    @Test
    public void testMinimumDataReadRate() throws Exception
    {
        long minimumReadRate = 1200;
        start(new MinimumDataRateHandler(new Handler.Abstract.NonBlocking()
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback)
            {
                while (true)
                {
                    Content.Chunk chunk = request.read();
                    if (chunk == null)
                    {
                        request.demand(() -> handle(request, response, callback));
                        return true;
                    }

                    if (Content.Chunk.isFailure(chunk))
                    {
                        callback.failed(chunk.getFailure());
                        return true;
                    }

                    chunk.release();
                    if (chunk.isLast())
                    {
                        response.setStatus(HttpStatus.OK_200);
                        callback.succeeded();
                        return true;
                    }
                }
            }
        }, minimumReadRate, 0));

        String request = """
            POST / HTTP/1.1\r
            Host: localhost\r
            Content-Length: 1000\r
            \r
            """;

        try (LocalConnector.LocalEndPoint endPoint = connector.executeRequest(request))
        {
            // Send 10 byte every 10 ms, should avg to ~1000
            // bytes/s, which is below the minimum read rate.
            for (int i = 0; i < 100; ++i)
            {
                Thread.sleep(10);
                endPoint.addInput(ByteBuffer.allocate(10));
            }

            ByteBuffer byteBuffer = endPoint.waitForResponse(false, 5, TimeUnit.SECONDS);
            assertNotNull(byteBuffer);
            HttpTester.Response response = HttpTester.parseResponse(byteBuffer);
            assertThat(response.getStatus(), is(HttpStatus.INTERNAL_SERVER_ERROR_500));
            assertThat(response.getContent(), containsString("read rate is too low"));
        }
    }

    @Test
    public void testMinimumDataReadRateFirstDemandDelayed() throws Exception
    {
        long delay = 1000;
        long minimumReadRate = 1200;
        CountDownLatch demandLatch = new CountDownLatch(1);
        start(new MinimumDataRateHandler(new Handler.Abstract.NonBlocking()
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback) throws Exception
            {
                // Delay the first demand, it should not trip the data rate.
                // Only enforce the data rate after the application demands for data.
                Thread.sleep(delay);
                read(request, response, callback);
                return true;
            }

            private void read(Request request, Response response, Callback callback)
            {
                while (true)
                {
                    Content.Chunk chunk = request.read();
                    if (chunk == null)
                    {
                        request.demand(() -> read(request, response, callback));
                        demandLatch.countDown();
                        return;
                    }

                    if (Content.Chunk.isFailure(chunk))
                    {
                        callback.failed(chunk.getFailure());
                        return;
                    }

                    chunk.release();
                    if (chunk.isLast())
                    {
                        response.setStatus(HttpStatus.OK_200);
                        callback.succeeded();
                        return;
                    }
                }
            }
        }, minimumReadRate, 0));

        String request = """
            POST / HTTP/1.1\r
            Host: localhost\r
            Content-Length: 1000\r
            \r
            """;

        try (LocalConnector.LocalEndPoint endPoint = connector.executeRequest(request))
        {
            // Wait to send the content until the server demands.
            assertTrue(demandLatch.await(2 * delay, TimeUnit.MILLISECONDS));

            // Send the whole content.
            endPoint.addInput(ByteBuffer.allocate(1000));

            ByteBuffer byteBuffer = endPoint.waitForResponse(false, 5, TimeUnit.SECONDS);
            assertNotNull(byteBuffer);
            HttpTester.Response response = HttpTester.parseResponse(byteBuffer);
            assertThat(response.getStatus(), is(HttpStatus.OK_200));
        }
    }

    @Test
    public void testMinimumDataWriteRate() throws Exception
    {
        long minimumWriteRate = 1200;
        AtomicReference<Throwable> writeFailureRef = new AtomicReference<>();
        CountDownLatch writeCompleteLatch = new CountDownLatch(1);
        start(new MinimumDataRateHandler(new Handler.Abstract.NonBlocking()
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback) throws Exception
            {
                write(response, 0, new Callback.Nested(callback)
                {
                    @Override
                    public void failed(Throwable x)
                    {
                        super.failed(x);
                        writeFailureRef.set(x);
                    }

                    @Override
                    public void completed()
                    {
                        writeCompleteLatch.countDown();
                    }
                });
                return true;
            }

            private void write(Response response, int counter, Callback callback)
            {
                try
                {
                    // Write 10 bytes every 10 ms, should avg ~1000 bytes/s.
                    Thread.sleep(10);

                    if (counter < 100)
                    {
                        response.write(false, ByteBuffer.allocate(10), new Callback()
                        {
                            @Override
                            public void succeeded()
                            {
                                write(response, counter + 1, callback);
                            }

                            @Override
                            public void failed(Throwable x)
                            {
                                callback.failed(x);
                            }
                        });
                    }
                    else
                    {
                        response.write(true, ByteBuffer.allocate(0), callback);
                    }
                }
                catch (InterruptedException x)
                {
                    callback.failed(x);
                }
            }
        }, 0, minimumWriteRate));

        String request = """
            GET / HTTP/1.1\r
            Host: localhost\r
            \r
            """;

        try (LocalConnector.LocalEndPoint endPoint = connector.executeRequest(request))
        {
            assertTrue(writeCompleteLatch.await(5, TimeUnit.SECONDS));
            ByteBuffer byteBuffer = endPoint.waitForResponse(false, 5, TimeUnit.SECONDS);
            assertNotNull(byteBuffer);
            // The response is a 200 OK with chunked content, that has been interrupted.
            String response = StandardCharsets.UTF_8.decode(byteBuffer.slice()).toString();
            assertThat(response, containsString("HTTP/1.1 200 OK"));
            // Cannot parse a full response, since it has been interrupted.
            assertNull(HttpTester.parseResponse(byteBuffer));
            assertThat(writeFailureRef.get().getMessage(), containsString("write rate is too low"));
        }
    }

    @Test
    public void testMinimumDataWriteRateFirstWriteDelayed() throws Exception
    {
        long delay = 1000;
        long minimumWriteRate = 1200;
        start(new MinimumDataRateHandler(new Handler.Abstract()
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback) throws Exception
            {
                // Delay the first write, it should not trip the data rate.
                // Only enforce the data rate after the application writes.
                Thread.sleep(delay);

                // A first small write to initialize the data rate check.
                CompletableFuture<?> future = new CompletableFuture<>();
                response.write(false, ByteBuffer.allocate(10), Callback.from(future));
                future.get(5, TimeUnit.SECONDS);

                // Write the rest.
                response.write(false, ByteBuffer.allocate(990), callback);
                return true;
            }
        }, 0, minimumWriteRate));

        String request = """
            GET / HTTP/1.1\r
            Host: localhost\r
            \r
            """;

        try (LocalConnector.LocalEndPoint endPoint = connector.executeRequest(request))
        {
            ByteBuffer byteBuffer = endPoint.waitForResponse(false, 5, TimeUnit.SECONDS);
            assertNotNull(byteBuffer);
            HttpTester.Response response = HttpTester.parseResponse(byteBuffer);
            assertThat(response.getStatus(), is(HttpStatus.OK_200));
        }
    }

    @Test
    public void testMinimumDataWriteRateWithSingleLastWrite() throws Exception
    {
        long minimumWriteRate = 1200;
        AtomicReference<LocalConnector.LocalEndPoint> endPointRef = new AtomicReference<>();
        AtomicReference<Throwable> writeFailureRef = new AtomicReference<>();
        AtomicReference<Boolean> writePendingRef = new AtomicReference<>();
        AtomicInteger writeFailures = new AtomicInteger();
        CountDownLatch writeFailureLatch = new CountDownLatch(1);
        start(new MinimumDataRateHandler(new Handler.Abstract()
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback)
            {
                // Perform a single last write that takes too long to complete.
                response.write(true, ByteBuffer.allocate(1000), new Callback.Nested(callback)
                {
                    @Override
                    public void failed(Throwable x)
                    {
                        // The write must not be pending anymore when its
                        // callback is failed, so the buffer can be recycled.
                        writeFailures.incrementAndGet();
                        writePendingRef.compareAndSet(null, endPointRef.get().getWriteFlusher().isPending());
                        writeFailureRef.compareAndSet(null, x);
                        writeFailureLatch.countDown();
                        super.failed(x);
                    }
                });
                return true;
            }
        }, 0, minimumWriteRate));

        // Bound the output to simulate TCP congestion.
        try (LocalConnector.LocalEndPoint endPoint = connector.connect(256))
        {
            endPointRef.set(endPoint);
            endPoint.addInput("""
                GET / HTTP/1.1\r
                Host: localhost\r
                \r
                """);

            assertTrue(writeFailureLatch.await(5, TimeUnit.SECONDS));
            assertThat(writeFailureRef.get().getMessage(), containsString("write rate is too low"));
            assertFalse(writePendingRef.get());
            // The response has been aborted.
            endPoint.waitUntilClosed();
            assertFalse(endPoint.isOpen());
            // The write callback has been completed only once.
            assertEquals(1, writeFailures.get());
        }
    }

    @Test
    public void testMinimumDataWriteRateWithPendingWriteAfterCompletedWrite() throws Exception
    {
        long minimumWriteRate = 1200;
        AtomicReference<LocalConnector.LocalEndPoint> endPointRef = new AtomicReference<>();
        AtomicReference<Throwable> writeFailureRef = new AtomicReference<>();
        AtomicReference<Boolean> writePendingRef = new AtomicReference<>();
        AtomicInteger writeFailures = new AtomicInteger();
        CountDownLatch writeFailureLatch = new CountDownLatch(1);
        start(new MinimumDataRateHandler(new Handler.Abstract()
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback)
            {
                // A small write that completes immediately, followed by a
                // last write that is pending, because the client is slow.
                response.write(false, ByteBuffer.allocate(10), Callback.from(() ->
                    response.write(true, ByteBuffer.allocate(1000), new Callback.Nested(callback)
                    {
                        @Override
                        public void failed(Throwable x)
                        {
                            // The write must not be pending anymore when its
                            // callback is failed, so the buffer can be recycled.
                            writeFailures.incrementAndGet();
                            writePendingRef.compareAndSet(null, endPointRef.get().getWriteFlusher().isPending());
                            writeFailureRef.compareAndSet(null, x);
                            writeFailureLatch.countDown();
                            super.failed(x);
                        }
                    }), callback::failed));
                return true;
            }
        }, 0, minimumWriteRate));

        // Bound the output to simulate TCP congestion.
        try (LocalConnector.LocalEndPoint endPoint = connector.connect(256))
        {
            endPointRef.set(endPoint);
            endPoint.addInput("""
                GET / HTTP/1.1\r
                Host: localhost\r
                \r
                """);

            assertTrue(writeFailureLatch.await(5, TimeUnit.SECONDS));
            assertThat(writeFailureRef.get().getMessage(), containsString("write rate is too low"));
            assertFalse(writePendingRef.get());
            // The response has been aborted.
            endPoint.waitUntilClosed();
            assertFalse(endPoint.isOpen());
            // The write callback has been completed only once.
            assertEquals(1, writeFailures.get());
        }
    }

    @Test
    public void testMinimumDataReadRateIsPerRequest() throws Exception
    {
        long minimumReadRate = 1200;
        start(new MinimumDataRateHandler(new ReadAllHandler(), minimumReadRate, 0));

        // A first request uploads a large content quickly.
        int fastLength = 64 * 1024;
        String fastRequest = """
            POST / HTTP/1.1\r
            Host: localhost\r
            Content-Length: %d\r
            \r
            """.formatted(fastLength);
        try (LocalConnector.LocalEndPoint endPoint = connector.executeRequest(fastRequest))
        {
            endPoint.addInput(ByteBuffer.allocate(fastLength));
            ByteBuffer byteBuffer = endPoint.waitForResponse(false, 5, TimeUnit.SECONDS);
            assertNotNull(byteBuffer);
            HttpTester.Response response = HttpTester.parseResponse(byteBuffer);
            assertThat(response.getStatus(), is(HttpStatus.OK_200));
        }

        // A second request uploads slowly; the bytes read by the
        // first request must not count towards its read rate.
        String slowRequest = """
            POST / HTTP/1.1\r
            Host: localhost\r
            Content-Length: 1000\r
            \r
            """;
        try (LocalConnector.LocalEndPoint endPoint = connector.executeRequest(slowRequest))
        {
            // Send 10 byte every 10 ms, should avg to ~1000
            // bytes/s, which is below the minimum read rate.
            for (int i = 0; i < 100; ++i)
            {
                Thread.sleep(10);
                endPoint.addInput(ByteBuffer.allocate(10));
            }

            ByteBuffer byteBuffer = endPoint.waitForResponse(false, 5, TimeUnit.SECONDS);
            assertNotNull(byteBuffer);
            HttpTester.Response response = HttpTester.parseResponse(byteBuffer);
            assertThat(response.getStatus(), is(HttpStatus.INTERNAL_SERVER_ERROR_500));
            assertThat(response.getContent(), containsString("read rate is too low"));
        }
    }

    @Test
    public void testMinimumDataWriteRateIsPerRequest() throws Exception
    {
        long minimumWriteRate = 1200;
        int fastLength = 64 * 1024;
        AtomicReference<Throwable> writeFailureRef = new AtomicReference<>();
        start(new MinimumDataRateHandler(new Handler.Abstract.NonBlocking()
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback)
            {
                if ("/fast".equals(Request.getPathInContext(request)))
                {
                    response.write(true, ByteBuffer.allocate(fastLength), callback);
                    return true;
                }

                write(response, 0, new Callback.Nested(callback)
                {
                    @Override
                    public void failed(Throwable x)
                    {
                        writeFailureRef.set(x);
                        super.failed(x);
                    }
                });
                return true;
            }

            private void write(Response response, int counter, Callback callback)
            {
                try
                {
                    // Write 10 bytes every 10 ms, should avg ~1000 bytes/s.
                    Thread.sleep(10);

                    if (counter < 100)
                        response.write(false, ByteBuffer.allocate(10), Callback.from(() -> write(response, counter + 1, callback), callback::failed));
                    else
                        response.write(true, ByteBuffer.allocate(0), callback);
                }
                catch (InterruptedException x)
                {
                    callback.failed(x);
                }
            }
        }, 0, minimumWriteRate));

        // A first request downloads a large content quickly.
        String fastRequest = """
            GET /fast HTTP/1.1\r
            Host: localhost\r
            \r
            """;
        try (LocalConnector.LocalEndPoint endPoint = connector.executeRequest(fastRequest))
        {
            ByteBuffer byteBuffer = endPoint.waitForResponse(false, 5, TimeUnit.SECONDS);
            assertNotNull(byteBuffer);
            HttpTester.Response response = HttpTester.parseResponse(byteBuffer);
            assertThat(response.getStatus(), is(HttpStatus.OK_200));
            assertThat(response.getContentBytes().length, is(fastLength));
        }

        // A second request downloads slowly; the bytes written by the
        // first request must not count towards its write rate.
        String slowRequest = """
            GET /slow HTTP/1.1\r
            Host: localhost\r
            \r
            """;
        try (LocalConnector.LocalEndPoint endPoint = connector.executeRequest(slowRequest))
        {
            ByteBuffer byteBuffer = endPoint.waitForResponse(false, 5, TimeUnit.SECONDS);
            assertNotNull(byteBuffer);
            String response = StandardCharsets.UTF_8.decode(byteBuffer.slice()).toString();
            assertThat(response, containsString("HTTP/1.1 200 OK"));
            // Cannot parse a full response, since it has been interrupted.
            assertNull(HttpTester.parseResponse(byteBuffer));
            assertNotNull(writeFailureRef.get());
            assertThat(writeFailureRef.get().getMessage(), containsString("write rate is too low"));
        }
    }

    @Test
    public void testMinimumDataWriteRateWithSingleLastWriteIsPerRequest() throws Exception
    {
        long minimumWriteRate = 1200;
        AtomicReference<Throwable> writeFailureRef = new AtomicReference<>();
        CountDownLatch writeFailureLatch = new CountDownLatch(1);
        start(new MinimumDataRateHandler(new Handler.Abstract()
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback)
            {
                if ("/ok".equals(Request.getPathInContext(request)))
                {
                    response.write(true, ByteBuffer.allocate(1000), callback);
                    return true;
                }

                // Perform a single last write that takes too long to complete.
                response.write(true, ByteBuffer.allocate(1000), new Callback.Nested(callback)
                {
                    @Override
                    public void failed(Throwable x)
                    {
                        writeFailureRef.set(x);
                        writeFailureLatch.countDown();
                        super.failed(x);
                    }
                });
                return true;
            }
        }, 0, minimumWriteRate));

        // A first request writes some content successfully.
        String okRequest = """
            GET /ok HTTP/1.1\r
            Host: localhost\r
            \r
            """;
        try (LocalConnector.LocalEndPoint endPoint = connector.executeRequest(okRequest))
        {
            ByteBuffer byteBuffer = endPoint.waitForResponse(false, 5, TimeUnit.SECONDS);
            assertNotNull(byteBuffer);
            HttpTester.Response response = HttpTester.parseResponse(byteBuffer);
            assertThat(response.getStatus(), is(HttpStatus.OK_200));
        }

        // A second request performs a single last write that is congested;
        // the bytes written by the first request must not disable the check.
        try (LocalConnector.LocalEndPoint endPoint = connector.connect(256))
        {
            endPoint.addInput("""
                GET /congested HTTP/1.1\r
                Host: localhost\r
                \r
                """);
            assertTrue(writeFailureLatch.await(5, TimeUnit.SECONDS));
            assertThat(writeFailureRef.get().getMessage(), containsString("write rate is too low"));
        }
    }

    @Test
    public void testMinimumDataWriteRateTimeoutDoesNotCompleteHandlerCallback() throws Exception
    {
        long minimumWriteRate = 1200;
        AtomicReference<LocalConnector.LocalEndPoint> endPointRef = new AtomicReference<>();
        AtomicInteger writeCompletions = new AtomicInteger();
        AtomicReference<Boolean> writePendingRef = new AtomicReference<>();
        AtomicReference<Throwable> writeFailureRef = new AtomicReference<>();
        AtomicInteger handlerCompletions = new AtomicInteger();
        AtomicReference<Throwable> handlerFailureRef = new AtomicReference<>();
        CountDownLatch handlerFailureLatch = new CountDownLatch(1);
        start(new Handler.Wrapper(new MinimumDataRateHandler(new Handler.Abstract()
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback)
            {
                response.write(true, ByteBuffer.allocate(1000), new Callback()
                {
                    @Override
                    public void succeeded()
                    {
                        writeCompletions.incrementAndGet();
                        callback.succeeded();
                    }

                    @Override
                    public void failed(Throwable x)
                    {
                        // The write must not be pending anymore when its
                        // callback is failed, so the buffer can be recycled.
                        writePendingRef.compareAndSet(null, endPointRef.get().getWriteFlusher().isPending());
                        writeCompletions.incrementAndGet();
                        writeFailureRef.set(x);
                        // Only the application completes the handler callback.
                        callback.failed(x);
                    }
                });
                return true;
            }
        }, 0, minimumWriteRate))
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback) throws Exception
            {
                return super.handle(request, response, new Callback.Nested(callback)
                {
                    @Override
                    public void succeeded()
                    {
                        handlerCompletions.incrementAndGet();
                        super.succeeded();
                    }

                    @Override
                    public void failed(Throwable x)
                    {
                        handlerCompletions.incrementAndGet();
                        handlerFailureRef.set(x);
                        handlerFailureLatch.countDown();
                        super.failed(x);
                    }
                });
            }
        });

        // Bound the output to simulate TCP congestion.
        try (LocalConnector.LocalEndPoint endPoint = connector.connect(256))
        {
            endPointRef.set(endPoint);
            endPoint.addInput("""
                GET / HTTP/1.1\r
                Host: localhost\r
                \r
                """);

            assertTrue(handlerFailureLatch.await(5, TimeUnit.SECONDS));

            // The write callback is completed once, with the data rate failure,
            // after the pending write has been canceled.
            assertEquals(1, writeCompletions.get());
            assertFalse(writePendingRef.get());
            assertThat(writeFailureRef.get().getMessage(), containsString("write rate is too low"));

            // The handler callback has been completed once, by the application, with the write failure.
            assertSame(writeFailureRef.get(), handlerFailureRef.get());
            assertEquals(1, handlerCompletions.get());

            // The response has been aborted.
            endPoint.waitUntilClosed();
            assertFalse(endPoint.isOpen());
        }
    }

    @Test
    public void testDataRatePerSecondDoesNotOverflow()
    {
        // 16 GiB in 1 second would overflow if computed as bytes * 1_000_000_000.
        long bytes = 16L * 1024 * 1024 * 1024;
        assertEquals(bytes, MinimumDataRateHandler.dataRatePerSecond(bytes, TimeUnit.SECONDS.toNanos(1)));
        // 16 GiB in 2 seconds.
        assertEquals(bytes / 2, MinimumDataRateHandler.dataRatePerSecond(bytes, TimeUnit.SECONDS.toNanos(2)));
        // No bytes means a zero rate.
        assertEquals(0, MinimumDataRateHandler.dataRatePerSecond(0, TimeUnit.SECONDS.toNanos(1)));
        // Bytes in no time means a saturated, positive, rate.
        assertEquals(Long.MAX_VALUE, MinimumDataRateHandler.dataRatePerSecond(Long.MAX_VALUE, 0));
    }

    private static class ReadAllHandler extends Handler.Abstract.NonBlocking
    {
        @Override
        public boolean handle(Request request, Response response, Callback callback)
        {
            while (true)
            {
                Content.Chunk chunk = request.read();
                if (chunk == null)
                {
                    request.demand(() -> handle(request, response, callback));
                    return true;
                }

                if (Content.Chunk.isFailure(chunk))
                {
                    callback.failed(chunk.getFailure());
                    return true;
                }

                chunk.release();
                if (chunk.isLast())
                {
                    response.setStatus(HttpStatus.OK_200);
                    callback.succeeded();
                    return true;
                }
            }
        }
    }
}
