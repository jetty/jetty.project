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

package org.eclipse.jetty.compression;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.util.Blocker;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.FutureCallback;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class EncoderSinkTest
{
    @Test
    public void testDelegateSinkWriteFailureReleaseCount()
    {
        Content.Sink sink = (last, byteBuffer, callback) -> callback.failed(new ArithmeticException());
        var encoderSink = new EncoderSink(sink)
        {
            final AtomicInteger releaseCounter = new AtomicInteger();

            @Override
            protected WriteRecord encode(boolean last, ByteBuffer content)
            {
                return new WriteRecord(last, content, Callback.NOOP);
            }

            @Override
            protected void release()
            {
                releaseCounter.incrementAndGet();
            }
        };

        try (Blocker.Callback cb = Blocker.callback())
        {
            encoderSink.write(true, ByteBuffer.allocate(128), cb);
            assertThrows(ArithmeticException.class, cb::block);
        }

        assertThat(encoderSink.releaseCounter.get(), is(1));
    }

    @Test
    public void testFailBeforeAnyWrite()
    {
        CountingEncoderSink encoderSink = new CountingEncoderSink((last, byteBuffer, callback) -> callback.succeeded());

        encoderSink.fail(new ArithmeticException());
        assertThat(encoderSink.releaseCounter.get(), is(1));

        assertWriteFails(encoderSink);
        assertThat(encoderSink.encodeCounter.get(), is(0));
        assertThat(encoderSink.releaseCounter.get(), is(1));
    }

    @Test
    public void testFailBetweenWrites() throws Exception
    {
        CountingEncoderSink encoderSink = new CountingEncoderSink((last, byteBuffer, callback) -> callback.succeeded());

        try (Blocker.Callback cb = Blocker.callback())
        {
            encoderSink.write(false, ByteBuffer.allocate(128), cb);
            cb.block();
        }
        assertThat(encoderSink.releaseCounter.get(), is(0));

        encoderSink.fail(new ArithmeticException());
        assertThat(encoderSink.releaseCounter.get(), is(1));

        assertWriteFails(encoderSink);
        assertThat(encoderSink.encodeCounter.get(), is(1));
        assertThat(encoderSink.releaseCounter.get(), is(1));
    }

    @Test
    public void testFailDuringPendingWriteThatSucceeds()
    {
        testFailDuringPendingWrite(true);
    }

    @Test
    public void testFailDuringPendingWriteThatFails()
    {
        testFailDuringPendingWrite(false);
    }

    private void testFailDuringPendingWrite(boolean succeedPendingWrite)
    {
        AtomicReference<Callback> pendingWrite = new AtomicReference<>();
        CountingEncoderSink encoderSink = new CountingEncoderSink((last, byteBuffer, callback) -> pendingWrite.set(callback));

        AtomicReference<Throwable> writeResult = new AtomicReference<>();
        encoderSink.write(false, ByteBuffer.allocate(128), Callback.from(() -> writeResult.set(new Throwable("succeeded")), writeResult::set));
        assertThat(pendingWrite.get(), notNullValue());

        ArithmeticException failure = new ArithmeticException();
        encoderSink.fail(failure);
        // The write is in progress, the release must wait for it to complete.
        assertThat(encoderSink.releaseCounter.get(), is(0));
        assertThat(writeResult.get(), nullValue());
        // Failing again must not release while the write is in progress.
        encoderSink.fail(new UnsupportedOperationException());
        assertThat(encoderSink.releaseCounter.get(), is(0));
        assertThat(writeResult.get(), nullValue());

        if (succeedPendingWrite)
            pendingWrite.get().succeeded();
        else
            pendingWrite.get().failed(new NegativeArraySizeException());

        assertThat(encoderSink.releaseCounter.get(), is(1));
        // The write callback is failed with the failure cause, even if the pending write succeeded.
        assertThat(writeResult.get(), sameInstance(failure));
        if (!succeedPendingWrite)
            assertThat(List.of(failure.getSuppressed()), hasItem(instanceOf(NegativeArraySizeException.class)));

        assertWriteFails(encoderSink);
        assertThat(encoderSink.encodeCounter.get(), is(1));
        assertThat(encoderSink.releaseCounter.get(), is(1));
    }

    @Test
    public void testWriteAfterFailedWriteFailsWithSameCause()
    {
        ArithmeticException writeFailure = new ArithmeticException();
        CountingEncoderSink encoderSink = new CountingEncoderSink((last, byteBuffer, callback) -> callback.failed(writeFailure));

        try (Blocker.Callback cb = Blocker.callback())
        {
            encoderSink.write(false, ByteBuffer.allocate(128), cb);
            assertThat(assertThrows(Throwable.class, cb::block), sameInstance(writeFailure));
        }
        assertThat(encoderSink.releaseCounter.get(), is(1));

        try (Blocker.Callback cb = Blocker.callback())
        {
            encoderSink.write(true, null, cb);
            assertThat(assertThrows(Throwable.class, cb::block), sameInstance(writeFailure));
        }
        assertThat(encoderSink.encodeCounter.get(), is(1));
        assertThat(encoderSink.releaseCounter.get(), is(1));
    }

    @Test
    public void testWriteAfterFailFailsWithSameCause() throws Exception
    {
        CountingEncoderSink encoderSink = new CountingEncoderSink((last, byteBuffer, callback) -> callback.succeeded());

        try (Blocker.Callback cb = Blocker.callback())
        {
            encoderSink.write(false, ByteBuffer.allocate(128), cb);
            cb.block();
        }

        ArithmeticException failure = new ArithmeticException();
        encoderSink.fail(failure);
        assertThat(encoderSink.releaseCounter.get(), is(1));

        try (Blocker.Callback cb = Blocker.callback())
        {
            encoderSink.write(true, null, cb);
            assertThat(assertThrows(Throwable.class, cb::block), sameInstance(failure));
        }
        assertThat(encoderSink.encodeCounter.get(), is(1));
        assertThat(encoderSink.releaseCounter.get(), is(1));
    }

    @Test
    public void testFailAfterLastWrite() throws Exception
    {
        CountingEncoderSink encoderSink = new CountingEncoderSink((last, byteBuffer, callback) -> callback.succeeded());

        try (Blocker.Callback cb = Blocker.callback())
        {
            encoderSink.write(true, ByteBuffer.allocate(128), cb);
            cb.block();
        }
        assertThat(encoderSink.releaseCounter.get(), is(1));

        encoderSink.fail(new ArithmeticException());
        encoderSink.fail(new ArithmeticException());
        assertThat(encoderSink.releaseCounter.get(), is(1));
    }

    @Test
    public void testFailTwice()
    {
        CountingEncoderSink encoderSink = new CountingEncoderSink((last, byteBuffer, callback) -> callback.succeeded());

        encoderSink.fail(new ArithmeticException());
        encoderSink.fail(new ArithmeticException());
        assertThat(encoderSink.releaseCounter.get(), is(1));
    }

    @Test
    public void testFailConcurrentWithWrites() throws Exception
    {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try
        {
            for (int i = 0; i < 20_000; i++)
            {
                CountingEncoderSink encoderSink = new CountingEncoderSink((last, byteBuffer, callback) -> callback.succeeded());
                List<FutureCallback> writeCallbacks = new ArrayList<>();
                CountDownLatch writing = new CountDownLatch(1);
                Future<?> writer = executor.submit(() ->
                {
                    writing.countDown();
                    while (true)
                    {
                        FutureCallback writeCallback = new FutureCallback();
                        writeCallbacks.add(writeCallback);
                        encoderSink.write(false, ByteBuffer.allocate(16), writeCallback);
                        // The write callback may be failed by the failing thread a bit later.
                        if (!writeCallback.isDone() || writeCallback.isFailed())
                            return;
                    }
                });
                assertTrue(writing.await(5, TimeUnit.SECONDS));
                encoderSink.fail(new ArithmeticException());
                writer.get(5, TimeUnit.SECONDS);

                assertThat(encoderSink.releaseCounter.get(), is(1));
                assertThat("iteration " + i, encoderSink.releasedDuringEncode.get(), is(false));
                // Every write callback must be completed, even when fail() raced with the write.
                for (FutureCallback writeCallback : writeCallbacks)
                {
                    try
                    {
                        writeCallback.get(5, TimeUnit.SECONDS);
                    }
                    catch (ExecutionException ignored)
                    {
                    }
                }
            }
        }
        finally
        {
            executor.shutdownNow();
        }
    }

    private static void assertWriteFails(EncoderSink encoderSink)
    {
        try (Blocker.Callback cb = Blocker.callback())
        {
            encoderSink.write(true, ByteBuffer.allocate(128), cb);
            assertThrows(Throwable.class, cb::block);
        }
    }

    private static class CountingEncoderSink extends EncoderSink
    {
        private final AtomicInteger encodeCounter = new AtomicInteger();
        private final AtomicInteger releaseCounter = new AtomicInteger();
        private final AtomicBoolean encoding = new AtomicBoolean();
        private final AtomicBoolean releasedDuringEncode = new AtomicBoolean();

        private CountingEncoderSink(Content.Sink sink)
        {
            super(sink);
        }

        @Override
        protected WriteRecord encode(boolean last, ByteBuffer content)
        {
            if (!content.hasRemaining() && !last)
                return null;
            encoding.set(true);
            try
            {
                encodeCounter.incrementAndGet();
                ByteBuffer output = content.slice();
                content.position(content.limit());
                // Give a concurrent release() a chance to run during encode().
                Thread.onSpinWait();
                return new WriteRecord(last, output, Callback.NOOP);
            }
            finally
            {
                encoding.set(false);
            }
        }

        @Override
        protected void release()
        {
            if (encoding.get())
                releasedDuringEncode.set(true);
            releaseCounter.incrementAndGet();
        }
    }
}
