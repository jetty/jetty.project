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

package org.eclipse.jetty.server.internal;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.jetty.http.HttpCompliance;
import org.eclipse.jetty.http.HttpParser;
import org.eclipse.jetty.io.ArrayByteBufferPool;
import org.eclipse.jetty.io.EndPoint;
import org.eclipse.jetty.io.RetainableByteBuffer;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.BufferUtil;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.thread.QueuedThreadPool;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class HttpConnectionFillRaceTest
{
    private static volatile boolean blockParse;
    private static CountDownLatch parseEntered;
    private static CountDownLatch parseRelease;

    @Test
    public void testParseOfMissingBufferReturnsFalse() throws Exception
    {
        Harness harness = new Harness(false);
        try
        {
            harness.connection.releaseRequestBuffer();
            boolean handle = (Boolean)harness.parse.invoke(harness.connection);
            assertFalse(handle);
        }
        finally
        {
            harness.stop();
        }
    }

    @Test
    public void testReleaseDuringParseDoesNotRecycleBufferOrThrow() throws Exception
    {
        parseEntered = new CountDownLatch(1);
        parseRelease = new CountDownLatch(1);
        blockParse = true;
        Harness harness = new Harness(true);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try
        {
            // A direct new HttpConnection keeps AbstractConnection's 2048 default.
            // The pool below has separate 4096 and 8192 buckets, so an 8192 acquire
            // would not be the buffer this connection can recycle.
            harness.connection.setInputBufferSize(8192);
            Field state = HttpParser.class.getDeclaredField("_state");
            state.setAccessible(true);
            state.set(harness.connection.getParser(), HttpParser.State.CONTENT);

            Thread parsing = new Thread(() ->
            {
                try
                {
                    harness.connection.parseAndFillForContent();
                }
                catch (Throwable x)
                {
                    failure.set(x);
                }
            }, "parse-race");
            parsing.start();
            assertTrue(parseEntered.await(10, TimeUnit.SECONDS));

            RetainableByteBuffer original = harness.buffer();
            assertEquals(2, original.getRetained());
            harness.connection.releaseRequestBuffer();
            assertNull(harness.buffer());
            assertEquals(1, original.getRetained());

            int capacity = original.getByteBuffer().capacity();
            assertEquals(8192, capacity);
            RetainableByteBuffer other = harness.pool.acquire(capacity, true);
            try
            {
                assertEquals(capacity, other.getByteBuffer().capacity());
                assertNotSame(original.getByteBuffer(), other.getByteBuffer());
            }
            finally
            {
                other.release();
            }

            parseRelease.countDown();
            parsing.join(10000);
            assertFalse(parsing.isAlive());
            assertNull(failure.get());
            assertEquals(0, original.getRetained());
        }
        finally
        {
            blockParse = false;
            if (parseRelease != null)
                parseRelease.countDown();
            harness.stop();
        }
    }

    @Test
    public void testExecutorRejectionRunsInlineOnce() throws Exception
    {
        Harness harness = new Harness(false);
        AtomicInteger executions = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        try
        {
            harness.connection.getParser().close();
            Method ensure = HttpConnection.class.getDeclaredMethod("ensureRequestBuffer");
            ensure.setAccessible(true);
            ensure.invoke(harness.connection);
            RetainableByteBuffer original = harness.buffer();
            harness.onClose = () ->
            {
                closes.incrementAndGet();
                try
                {
                    Field resume = HttpConnection.class.getDeclaredField("_fillableResume");
                    resume.setAccessible(true);
                    resume.set(harness.connection, true);
                }
                catch (ReflectiveOperationException x)
                {
                    throw new IllegalStateException(x);
                }
            };

            Executor rejecting = command ->
            {
                executions.incrementAndGet();
                throw new RejectedExecutionException("test rejection");
            };
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread scheduling = new Thread(() ->
            {
                try
                {
                    harness.schedule().invoke(harness.connection, rejecting);
                }
                catch (Throwable x)
                {
                    failure.set(x);
                }
            }, "rejection-schedule");
            scheduling.start();
            scheduling.join(10000);
            assertFalse(scheduling.isAlive());
            assertNull(failure.get());
            assertEquals(1, executions.get());
            assertEquals(1, closes.get());
            assertTrue(harness.terminated());
            assertNull(harness.buffer());
            assertEquals(0, original.getRetained());

            harness.schedule().invoke(harness.connection, rejecting);
            harness.connection.onFillable();
            assertEquals(1, executions.get());
        }
        finally
        {
            harness.stop();
        }
    }

    /**
     * The stale-fill window: fill has entered the endpoint, the owner releases
     * the request buffer, another acquire takes the only pooled slot, then the
     * original fill returns. The in-flight buffer must not be that next buffer,
     * and flipToFlush must not rewrite the new owner's cursor.
     * <p>
     * The pool is {@code new ArrayByteBufferPool(0, 4096, 8192, 1)}. That one
     * slot per bucket is the test fixture. {@code new ArrayByteBufferPool()}
     * keeps {@link Integer#MAX_VALUE} entries per bucket.
     */
    @Test
    public void testFillReleaseDoesNotHandBufferToNextAcquire() throws Exception
    {
        ArrayByteBufferPool pool = new ArrayByteBufferPool(0, 4096, 8192, 1);
        Server server = new Server(new QueuedThreadPool(2), null, pool);
        ServerConnector connector = new ServerConnector(server);
        server.addConnector(connector);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        EndPoint endpoint = (EndPoint)java.lang.reflect.Proxy.newProxyInstance(
            HttpConnectionFillRaceTest.class.getClassLoader(),
            new Class<?>[]{EndPoint.class},
            (proxy, method, methodArgs) ->
            {
                if ("fill".equals(method.getName()))
                {
                    ByteBuffer buffer = (ByteBuffer)methodArgs[0];
                    int saved = BufferUtil.flipToFill(buffer);
                    entered.countDown();
                    if (!release.await(10, TimeUnit.SECONDS))
                        throw new IllegalStateException("release timeout");
                    int wrote = 0;
                    if (buffer.hasRemaining())
                    {
                        buffer.put((byte)'X');
                        wrote = 1;
                    }
                    BufferUtil.flipToFlush(buffer, saved);
                    return wrote;
                }
                if ("getLocalSocketAddress".equals(method.getName()) || "getRemoteSocketAddress".equals(method.getName()))
                    return new InetSocketAddress("127.0.0.1", 1);
                if ("getId".equals(method.getName()))
                    return "ownership-test";
                    if ("toString".equals(method.getName()))
                        return "OwnershipTestEndPoint";
                    return defaultValue(method);
            });
        HttpConnection connection = new HttpConnection(new HttpConfiguration(), connector, endpoint);
        try
        {
            connection.setInputBufferSize(8192);
            Method ensure = HttpConnection.class.getDeclaredMethod("ensureRequestBuffer");
            ensure.setAccessible(true);
            ensure.invoke(connection);
            Field bufferField = HttpConnection.class.getDeclaredField("_requestBuffer");
            bufferField.setAccessible(true);
            RetainableByteBuffer original = (RetainableByteBuffer)bufferField.get(connection);
            assertEquals(1, original.getRetained());

            Method fill = HttpConnection.class.getDeclaredMethod("fillRequestBuffer", boolean.class);
            fill.setAccessible(true);
            Thread filling = new Thread(() ->
            {
                try
                {
                    fill.invoke(connection, true);
                }
                catch (Throwable x)
                {
                    error.set(x);
                }
            }, "ownership-fill");
            filling.start();
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertEquals(2, original.getRetained());

            Method releaseBuffer = HttpConnection.class.getDeclaredMethod("releaseRequestBuffer");
            releaseBuffer.setAccessible(true);
            releaseBuffer.invoke(connection);
            assertEquals(1, original.getRetained());
            assertNull(bufferField.get(connection));
            ensure.invoke(connection);
            RetainableByteBuffer victim = (RetainableByteBuffer)bufferField.get(connection);
            ByteBuffer victimBytes = victim.getByteBuffer();
            assertEquals(8192, original.getByteBuffer().capacity());
            assertEquals(original.getByteBuffer().capacity(), victimBytes.capacity());
            try
            {
                victimBytes.limit(200);
                victimBytes.position(100);
            }
            finally
            {
                release.countDown();
            }
            filling.join(10000);
            assertFalse(filling.isAlive());
            assertNull(error.get());
            assertNotSame(original.getByteBuffer(), victim.getByteBuffer());
            assertEquals(100, victimBytes.position());
            assertEquals(200, victimBytes.limit());
            assertFalse(contains(victimBytes, (byte)'X'));

            releaseBuffer.invoke(connection);
            int detached = (Integer)fill.invoke(connection, true);
            assertEquals(0, detached);
            assertFalse(connection.getParser().isAtEOF());
        }
        finally
        {
            server.stop();
        }
    }

    @Test
    public void testContentFillDoesNotReleaseAReplacementBuffer() throws Exception
    {
        ArrayByteBufferPool pool = new ArrayByteBufferPool(0, 4096, 8192, 1);
        Server server = new Server(new QueuedThreadPool(2), null, pool);
        ServerConnector connector = new ServerConnector(server);
        server.addConnector(connector);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        EndPoint endpoint = (EndPoint)java.lang.reflect.Proxy.newProxyInstance(
            HttpConnectionFillRaceTest.class.getClassLoader(),
            new Class<?>[]{EndPoint.class},
            (proxy, method, methodArgs) ->
            {
                if ("fill".equals(method.getName()))
                {
                    entered.countDown();
                    if (!release.await(10, TimeUnit.SECONDS))
                        throw new IllegalStateException("release timeout");
                    return 0;
                }
                if ("getLocalSocketAddress".equals(method.getName()) || "getRemoteSocketAddress".equals(method.getName()))
                    return new InetSocketAddress("127.0.0.1", 1);
                if ("getId".equals(method.getName()))
                    return "content-fill";
                if ("toString".equals(method.getName()))
                    return "ContentFillEndPoint";
                return defaultValue(method);
            });
        HttpConnection connection = new HttpConnection(new HttpConfiguration(), connector, endpoint);
        try
        {
            connection.setInputBufferSize(8192);
            Method ensure = HttpConnection.class.getDeclaredMethod("ensureRequestBuffer");
            ensure.setAccessible(true);
            ensure.invoke(connection);
            Field state = HttpParser.class.getDeclaredField("_state");
            state.setAccessible(true);
            state.set(connection.getParser(), HttpParser.State.CONTENT);
            Field bufferField = HttpConnection.class.getDeclaredField("_requestBuffer");
            bufferField.setAccessible(true);
            RetainableByteBuffer original = (RetainableByteBuffer)bufferField.get(connection);

            Thread filling = new Thread(() ->
            {
                try
                {
                    connection.parseAndFillForContent();
                }
                catch (Throwable x)
                {
                    error.set(x);
                }
            }, "content-fill");
            filling.start();
            assertTrue(entered.await(10, TimeUnit.SECONDS));

            Method releaseBuffer = HttpConnection.class.getDeclaredMethod("releaseRequestBuffer");
            releaseBuffer.setAccessible(true);
            releaseBuffer.invoke(connection);
            ensure.invoke(connection);
            RetainableByteBuffer replacement = (RetainableByteBuffer)bufferField.get(connection);
            ByteBuffer replacementBytes = replacement.getByteBuffer();
            replacementBytes.limit(200);
            replacementBytes.position(100);
            release.countDown();
            filling.join(10000);
            assertFalse(filling.isAlive());
            assertNull(error.get());
            assertNotSame(original.getByteBuffer(), replacement.getByteBuffer());
            assertEquals(replacement, bufferField.get(connection));
            assertEquals(1, replacement.getRetained());
            assertEquals(100, replacementBytes.position());
            assertEquals(200, replacementBytes.limit());
        }
        finally
        {
            release.countDown();
            server.stop();
        }
    }

    @Test
    public void testRejectedFillDoesNotRead() throws Exception
    {
        AtomicInteger fills = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        Server server = new Server(new QueuedThreadPool(2), null, new ArrayByteBufferPool(0, 4096, 8192, 1));
        ServerConnector connector = new ServerConnector(server);
        server.addConnector(connector);
        EndPoint endpoint = endpoint(fills, closes, null);
        HttpConnection connection = new HttpConnection(new HttpConfiguration(), connector, endpoint);
        try
        {
            connection.setInputBufferSize(8192);
            Method ensure = HttpConnection.class.getDeclaredMethod("ensureRequestBuffer");
            ensure.setAccessible(true);
            ensure.invoke(connection);
            Field bufferField = HttpConnection.class.getDeclaredField("_requestBuffer");
            bufferField.setAccessible(true);
            RetainableByteBuffer original = (RetainableByteBuffer)bufferField.get(connection);
            Executor rejecting = command ->
            {
                throw new RejectedExecutionException("test rejection");
            };
            Method schedule = HttpConnection.class.getDeclaredMethod("scheduleFillable", Executor.class);
            schedule.setAccessible(true);
            schedule.invoke(connection, rejecting);

            assertEquals(0, fills.get());
            assertEquals(1, closes.get());
            assertNull(bufferField.get(connection));
            assertEquals(0, original.getRetained());
            schedule.invoke(connection, rejecting);
            assertEquals(0, fills.get());
        }
        finally
        {
            server.stop();
        }
    }

    @Test
    public void testRejectionReleasesBufferWhenCloseThrows() throws Exception
    {
        AtomicInteger fills = new AtomicInteger();
        Server server = new Server(new QueuedThreadPool(2), null, new ArrayByteBufferPool(0, 4096, 8192, 1));
        ServerConnector connector = new ServerConnector(server);
        server.addConnector(connector);
        EndPoint endpoint = endpoint(fills, null, new IllegalStateException("close failed"));
        HttpConnection connection = new HttpConnection(new HttpConfiguration(), connector, endpoint);
        try
        {
            connection.setInputBufferSize(8192);
            Method ensure = HttpConnection.class.getDeclaredMethod("ensureRequestBuffer");
            ensure.setAccessible(true);
            ensure.invoke(connection);
            Field bufferField = HttpConnection.class.getDeclaredField("_requestBuffer");
            bufferField.setAccessible(true);
            RetainableByteBuffer original = (RetainableByteBuffer)bufferField.get(connection);
            Method schedule = HttpConnection.class.getDeclaredMethod("scheduleFillable", Executor.class);
            schedule.setAccessible(true);
            try
            {
                schedule.invoke(connection, (Executor)command ->
                {
                    throw new RejectedExecutionException("test rejection");
                });
                throw new AssertionError("close failure was swallowed");
            }
            catch (InvocationTargetException x)
            {
                assertTrue(x.getCause() instanceof IllegalStateException);
            }
            assertEquals(0, fills.get());
            assertNull(bufferField.get(connection));
            assertEquals(0, original.getRetained());
        }
        finally
        {
            server.stop();
        }
    }

    @Test
    public void testCoalescedResumeUsesTheGivenExecutor() throws Exception
    {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch leave = new CountDownLatch(1);
        CountDownLatch followed = new CountDownLatch(1);
        AtomicInteger fills = new AtomicInteger();
        AtomicInteger followUps = new AtomicInteger();
        Server server = new Server(new QueuedThreadPool(2), null, new ArrayByteBufferPool(0, 4096, 8192, 1));
        ServerConnector connector = new ServerConnector(server);
        server.addConnector(connector);
        EndPoint endpoint = (EndPoint)java.lang.reflect.Proxy.newProxyInstance(
            HttpConnectionFillRaceTest.class.getClassLoader(),
            new Class<?>[]{EndPoint.class},
            (proxy, method, methodArgs) ->
            {
                if ("fill".equals(method.getName()))
                {
                    if (fills.incrementAndGet() == 1)
                    {
                        entered.countDown();
                        if (!leave.await(10, TimeUnit.SECONDS))
                            throw new IllegalStateException("leave timeout");
                    }
                    return -1;
                }
                if ("getLocalSocketAddress".equals(method.getName()) || "getRemoteSocketAddress".equals(method.getName()))
                    return new InetSocketAddress("127.0.0.1", 1);
                if ("getId".equals(method.getName()))
                    return "executor-test";
                if ("toString".equals(method.getName()))
                    return "ExecutorTestEndPoint";
                return defaultValue(method);
            });
        HttpConnection connection = new HttpConnection(new HttpConfiguration(), connector, endpoint);
        try
        {
            connection.setInputBufferSize(8192);
            Method ensure = HttpConnection.class.getDeclaredMethod("ensureRequestBuffer");
            ensure.setAccessible(true);
            ensure.invoke(connection);
            Method schedule = HttpConnection.class.getDeclaredMethod("scheduleFillable", Executor.class);
            schedule.setAccessible(true);
            Executor first = command ->
            {
                Thread flight = new Thread(command, "flight");
                flight.start();
            };
            Executor follow = command ->
            {
                followUps.incrementAndGet();
                try
                {
                    command.run();
                }
                finally
                {
                    followed.countDown();
                }
            };
            schedule.invoke(connection, first);
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            schedule.invoke(connection, follow);
            assertEquals(0, followUps.get());
            leave.countDown();
            assertTrue(followed.await(10, TimeUnit.SECONDS));
            assertEquals(1, followUps.get());
        }
        finally
        {
            leave.countDown();
            server.stop();
        }
    }

    @Test
    public void testFillOfReleasedBufferDoesNotSetEof() throws Exception
    {
        Server server = new Server(new QueuedThreadPool(2), null, new ArrayByteBufferPool(0, 4096, 8192, 1));
        ServerConnector connector = new ServerConnector(server);
        server.addConnector(connector);
        EndPoint endpoint = endpoint(new AtomicInteger(), new AtomicInteger(), null);
        HttpConnection connection = new HttpConnection(new HttpConfiguration(), connector, endpoint);
        try
        {
            connection.setInputBufferSize(8192);
            Method ensure = HttpConnection.class.getDeclaredMethod("ensureRequestBuffer");
            ensure.setAccessible(true);
            ensure.invoke(connection);
            Field bufferField = HttpConnection.class.getDeclaredField("_requestBuffer");
            bufferField.setAccessible(true);
            RetainableByteBuffer original = (RetainableByteBuffer)bufferField.get(connection);
            original.release();
            Method fill = HttpConnection.class.getDeclaredMethod("fillRequestBuffer", boolean.class);
            fill.setAccessible(true);
            int filled = (Integer)fill.invoke(connection, true);
            assertEquals(0, filled);
            assertNull(bufferField.get(connection));
            assertFalse(connection.getParser().isAtEOF());
        }
        finally
        {
            server.stop();
        }
    }

    @Test
    public void testUpgradeCopiesUnconsumedBytes() throws Exception
    {
        Server server = new Server(new QueuedThreadPool(2), null, new ArrayByteBufferPool(0, 4096, 8192, 1));
        ServerConnector connector = new ServerConnector(server);
        server.addConnector(connector);
        EndPoint endpoint = endpoint(new AtomicInteger(), new AtomicInteger(), null);
        HttpConnection connection = new HttpConnection(new HttpConfiguration(), connector, endpoint);
        try
        {
            connection.setInputBufferSize(8192);
            byte[] bytes = "ABC".getBytes(StandardCharsets.US_ASCII);
            connection.onUpgradeTo(ByteBuffer.wrap(bytes));
            ByteBuffer unconsumed = connection.onUpgradeFrom();
            assertEquals(3, unconsumed.remaining());
            byte[] copied = new byte[3];
            unconsumed.get(copied);
            assertEquals("ABC", new String(copied, StandardCharsets.US_ASCII));
        }
        finally
        {
            server.stop();
        }
    }

    @Test
    public void testSyncKeepAliveTwoBatches() throws Exception
    {
        Server server = new Server(new QueuedThreadPool(4), null, new ArrayByteBufferPool(0, 4096, 8192, 1));
        ServerConnector connector = new ServerConnector(server);
        connector.setPort(0);
        server.addConnector(connector);
        server.setHandler(new Handler.Abstract()
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback)
            {
                String id = request.getHttpURI().getPath();
                response.setStatus(200);
                response.write(true, ByteBuffer.wrap(id.getBytes(StandardCharsets.US_ASCII)), callback);
                return true;
            }
        });
        server.start();
        try (Socket socket = open(connector.getLocalPort()))
        {
            OutputStream output = socket.getOutputStream();
            InputStream input = socket.getInputStream();
            for (int batch = 0; batch < 2; batch++)
            {
                StringBuilder wire = new StringBuilder();
                String[] ids = new String[4];
                for (int index = 0; index < ids.length; index++)
                {
                    ids[index] = "/s/" + batch + "-" + index;
                    wire.append("GET ").append(ids[index]).append(" HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: keep-alive\r\n\r\n");
                }
                output.write(wire.toString().getBytes(StandardCharsets.US_ASCII));
                output.flush();
                for (String id : ids)
                {
                    Reply reply = readReply(input);
                    assertEquals(200, reply.status);
                    assertEquals(id, reply.body);
                }
            }
        }
        finally
        {
            server.stop();
        }
    }

    @Test
    public void testKeepAlivePipelineBeside414() throws Exception
    {
        ConcurrentHashMap<String, AtomicInteger> dispatches = new ConcurrentHashMap<>();
        ExecutorService async = Executors.newFixedThreadPool(2);
        QueuedThreadPool threads = new QueuedThreadPool(4);
        Server server = new Server(threads, null, new ArrayByteBufferPool(0, 4096, 8192, 1));
        ServerConnector connector = new ServerConnector(server);
        connector.setPort(0);
        server.addConnector(connector);
        server.setHandler(new Handler.Abstract()
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback)
            {
                String id = request.getHttpURI().getPath();
                dispatches.computeIfAbsent(id, ignored -> new AtomicInteger()).incrementAndGet();
                Runnable complete = () ->
                {
                    response.setStatus(200);
                    response.getHeaders().put("X-Request-Id", id);
                    response.write(true, ByteBuffer.wrap(id.getBytes(StandardCharsets.US_ASCII)), callback);
                };
                if (id.startsWith("/a/"))
                    async.execute(complete);
                else
                    complete.run();
                return true;
            }
        });
        server.start();
        AtomicInteger failures = new AtomicInteger();
        AtomicInteger normal200 = new AtomicInteger();
        AtomicInteger giant414 = new AtomicInteger();
        try
        {
            int port = connector.getLocalPort();
            long deadline = System.nanoTime() + 3_000_000_000L;
            Thread[] workers = new Thread[6];
            for (int index = 0; index < workers.length; index++)
            {
                int worker = index;
                boolean giant = worker >= 4;
                workers[worker] = new Thread(() ->
                {
                    try
                    {
                        if (giant)
                            giantLoop(port, worker, deadline, failures, giant414);
                        else
                            keepAliveLoop(port, worker, deadline, failures, normal200);
                    }
                    catch (Throwable x)
                    {
                        failures.incrementAndGet();
                    }
                }, giant ? "giant-" + worker : "keep-" + worker);
                workers[worker].start();
            }
            for (Thread worker : workers)
            {
                worker.join(15000);
                assertFalse(worker.isAlive());
            }
            int duplicates = 0;
            for (AtomicInteger count : dispatches.values())
            {
                if (count.get() != 1)
                    duplicates++;
            }
            assertEquals(0, failures.get());
            assertEquals(0, duplicates);
            assertTrue(normal200.get() > 0);
            assertTrue(giant414.get() > 0);
        }
        finally
        {
            async.shutdownNow();
            server.stop();
        }
    }

    private static void keepAliveLoop(int port, int worker, long deadline, AtomicInteger failures, AtomicInteger normal200) throws Exception
    {
        try (Socket socket = open(port))
        {
            OutputStream output = socket.getOutputStream();
            InputStream input = socket.getInputStream();
            int sequence = 0;
            while (System.nanoTime() < deadline && failures.get() == 0)
            {
                int batch = 8;
                StringBuilder wire = new StringBuilder();
                String[] ids = new String[batch];
                for (int index = 0; index < batch; index++)
                {
                    ids[index] = (index % 2 == 0 ? "/s/" : "/a/") + worker + "-" + sequence++;
                    wire.append("GET ").append(ids[index]).append(" HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: keep-alive\r\n\r\n");
                }
                output.write(wire.toString().getBytes(StandardCharsets.US_ASCII));
                output.flush();
                for (String id : ids)
                {
                    Reply reply = readReply(input);
                    assertEquals(200, reply.status);
                    assertEquals(id, reply.body);
                    normal200.incrementAndGet();
                }
            }
        }
    }

    private static void giantLoop(int port, int worker, long deadline, AtomicInteger failures, AtomicInteger giant414) throws Exception
    {
        int sequence = 0;
        while (System.nanoTime() < deadline && failures.get() == 0)
        {
            try (Socket socket = open(port))
            {
                String path = "/g/" + worker + "-" + sequence++ + "-" + "b".repeat(9000);
                socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: keep-alive\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                Reply reply = readReply(socket.getInputStream());
                assertEquals(414, reply.status);
                giant414.incrementAndGet();
            }
        }
    }

    private static Socket open(int port) throws Exception
    {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
        socket.setSoTimeout(8000);
        return socket;
    }

    private static EndPoint endpoint(AtomicInteger fills, AtomicInteger closes, RuntimeException closeFailure)
    {
        return (EndPoint)java.lang.reflect.Proxy.newProxyInstance(
            HttpConnectionFillRaceTest.class.getClassLoader(),
            new Class<?>[]{EndPoint.class},
            (proxy, method, methodArgs) ->
            {
                if ("fill".equals(method.getName()))
                {
                    if (fills != null)
                        fills.incrementAndGet();
                    return 0;
                }
                if ("close".equals(method.getName()))
                {
                    if (closes != null)
                        closes.incrementAndGet();
                    if (closeFailure != null)
                        throw closeFailure;
                    return null;
                }
                if ("getLocalSocketAddress".equals(method.getName()) || "getRemoteSocketAddress".equals(method.getName()))
                    return new InetSocketAddress("127.0.0.1", 1);
                if ("getId".equals(method.getName()))
                    return "direct-test";
                if ("toString".equals(method.getName()))
                    return "DirectTestEndPoint";
                return defaultValue(method);
            });
    }

    private static Object defaultValue(Method method)
    {
        Class<?> type = method.getReturnType();
        if (type == boolean.class)
            return false;
        if (type == byte.class)
            return (byte)0;
        if (type == short.class)
            return (short)0;
        if (type == char.class)
            return (char)0;
        if (type == int.class)
            return 0;
        if (type == long.class)
            return 0L;
        if (type == float.class)
            return 0F;
        if (type == double.class)
            return 0D;
        return null;
    }

    private static boolean contains(ByteBuffer buffer, byte value)
    {
        ByteBuffer view = buffer.duplicate();
        view.position(0);
        view.limit(view.capacity());
        while (view.hasRemaining())
        {
            if (view.get() == value)
                return true;
        }
        return false;
    }

    private static Reply readReply(InputStream input) throws Exception
    {
        ByteArrayOutputStream headerBytes = new ByteArrayOutputStream();
        int matched = 0;
        byte[] marker = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        while (matched < marker.length)
        {
            int value = input.read();
            if (value < 0)
                throw new IllegalStateException("eof in headers");
            headerBytes.write(value);
            matched = value == marker[matched] ? matched + 1 : (value == '\r' ? 1 : 0);
        }
        String header = headerBytes.toString(StandardCharsets.ISO_8859_1);
        String[] lines = header.split("\r\n");
        Reply reply = new Reply();
        reply.status = Integer.parseInt(lines[0].split(" ")[1]);
        int length = 0;
        for (String line : lines)
        {
            if (line.regionMatches(true, 0, "Content-Length:", 0, 15))
                length = Integer.parseInt(line.substring(15).trim());
        }
        reply.body = new String(input.readNBytes(length), StandardCharsets.ISO_8859_1);
        return reply;
    }

    private static final class Reply
    {
        int status;
        String body;
    }

    private static final class Harness
    {
        final ArrayByteBufferPool pool;
        final Server server;
        final HttpConnection connection;
        final Method parse;
        Method schedule;
        volatile Runnable onClose;

        Harness(boolean blockingParser) throws Exception
        {
            pool = new ArrayByteBufferPool(0, 4096, 8192, 1);
            server = new Server(new QueuedThreadPool(2), null, pool);
            ServerConnector connector = new ServerConnector(server);
            server.addConnector(connector);
            EndPoint endpoint = (EndPoint)java.lang.reflect.Proxy.newProxyInstance(
                HttpConnectionFillRaceTest.class.getClassLoader(),
                new Class<?>[]{EndPoint.class},
                (proxy, method, methodArgs) ->
                {
                    if ("close".equals(method.getName()) && onClose != null)
                        onClose.run();
                    if ("getLocalSocketAddress".equals(method.getName()) || "getRemoteSocketAddress".equals(method.getName()))
                        return new InetSocketAddress("127.0.0.1", 1);
                    if ("getId".equals(method.getName()))
                        return "race-test";
                    if ("toString".equals(method.getName()))
                        return "RaceTestEndPoint";
                    return defaultValue(method);
                });
            connection = blockingParser
                ? new BlockingConnection(new HttpConfiguration(), connector, endpoint)
                : new HttpConnection(new HttpConfiguration(), connector, endpoint);
            parse = HttpConnection.class.getDeclaredMethod("parseRequestBuffer");
            parse.setAccessible(true);
        }

        Method schedule() throws Exception
        {
            if (schedule == null)
            {
                schedule = HttpConnection.class.getDeclaredMethod("scheduleFillable", Executor.class);
                schedule.setAccessible(true);
            }
            return schedule;
        }

        RetainableByteBuffer buffer() throws Exception
        {
            Field field = HttpConnection.class.getDeclaredField("_requestBuffer");
            field.setAccessible(true);
            return (RetainableByteBuffer)field.get(connection);
        }

        boolean terminated() throws Exception
        {
            Field field = HttpConnection.class.getDeclaredField("_fillableTerminated");
            field.setAccessible(true);
            return field.getBoolean(connection);
        }

        void stop()
        {
            try
            {
                server.stop();
            }
            catch (Exception ignored)
            {
            }
        }
    }

    private static final class BlockingConnection extends HttpConnection
    {
        BlockingConnection(HttpConfiguration configuration, ServerConnector connector, EndPoint endpoint)
        {
            super(configuration, connector, endpoint);
        }

        @Override
        protected HttpParser newHttpParser(HttpCompliance compliance)
        {
            HttpParser parser = new HttpParser(newRequestHandler(), getHttpConfiguration().getRequestHeaderSize(), compliance)
            {
                @Override
                public boolean parseNext(ByteBuffer buffer)
                {
                    if (!blockParse)
                        return super.parseNext(buffer);
                    parseEntered.countDown();
                    try
                    {
                        if (!parseRelease.await(10, TimeUnit.SECONDS))
                            throw new IllegalStateException("parse release timeout");
                    }
                    catch (InterruptedException x)
                    {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(x);
                    }
                    return false;
                }
            };
            parser.setHeaderCacheSize(getHttpConfiguration().getHeaderCacheSize());
            parser.setHeaderCacheCaseSensitive(getHttpConfiguration().isHeaderCacheCaseSensitive());
            return parser;
        }
    }
}
