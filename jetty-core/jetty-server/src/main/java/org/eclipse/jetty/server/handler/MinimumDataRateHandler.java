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
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.BufferUtil;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.ExceptionUtil;
import org.eclipse.jetty.util.NanoTime;
import org.eclipse.jetty.util.thread.Scheduler;

/**
 * <p>Checks that the wrapped handler can read requests and write responses at a minimal rate of N bytes per second.</p>
 * <p>When reading request content does not conform to the specified rate, the current read and subsequent reads
 * report a failure chunk.</p>
 * <p>When writing response content does not conform to the specified rate, the write callback is failed with a
 * TimeoutException.
 * If the first write is also the last and does not complete in time, the handler callback is failed with a
 * {@link Request.Handler.AbortException}, which aborts the response and then fails the write callback.</p>
 */
public class MinimumDataRateHandler extends StatisticsHandler
{
    private final long _minimumReadRate;
    private final long _minimumWriteRate;

    /**
     * Creates a {@code MinimumDataRateHandler} with the specified per-request read rate and per-response write rate.
     * @param minimumReadRate the minimum number of request bytes to be read per second, or 0 for not checking the read rate.
     * @param minimumWriteRate the minimum number of response bytes to be written per second, or 0 for not checking the write rate.
     */
    public MinimumDataRateHandler(long minimumReadRate, long minimumWriteRate)
    {
        this(null, minimumReadRate, minimumWriteRate);
    }

    /**
     * Creates a {@code MinimumDataRateHandler} with the specified per-request read rate and per-response write rate.
     *
     * @param handler the handler to wrap.
     * @param minimumReadRate the minimum number of request bytes to be read per second, or 0 for not checking the read rate.
     * @param minimumWriteRate the minimum number of response bytes to be written per second, or 0 for not checking the write rate.
     */
    public MinimumDataRateHandler(Handler handler, long minimumReadRate, long minimumWriteRate)
    {
        super(handler);
        _minimumReadRate = minimumReadRate;
        _minimumWriteRate = minimumWriteRate;
    }

    @Override
    public boolean handle(Request request, Response response, Callback callback) throws Exception
    {
        HandlerCallback handlerCallback = new HandlerCallback(callback);
        MinimumDataRateRequest wrappedRequest = new MinimumDataRateRequest(request);
        MinimumDataRateResponse wrappedResponse = new MinimumDataRateResponse(wrappedRequest, response, handlerCallback);
        return super.handle(wrappedRequest, wrappedResponse, handlerCallback);
    }

    /**
     * <p>The handler callback, completed only once: either by this handler
     * when the write rate is too low, or by the wrapped handler.</p>
     */
    private static class HandlerCallback extends Callback.Nested
    {
        private final AtomicBoolean _completed = new AtomicBoolean();

        private HandlerCallback(Callback callback)
        {
            super(callback);
        }

        @Override
        public void succeeded()
        {
            if (_completed.compareAndSet(false, true))
                super.succeeded();
        }

        @Override
        public void failed(Throwable x)
        {
            if (_completed.compareAndSet(false, true))
                super.failed(x);
        }
    }

    static long dataRatePerSecond(long bytes, long elapsedNanos)
    {
        if (bytes == 0)
            return 0;
        // Using floating point because when bytes is larger
        // than about 9 GB, multiplying by 1B overflows.
        // Per JLS 5.1.3, the cast to long saturates at Long.MAX_VALUE.
        return (long)(bytes * 1_000_000_000D / (elapsedNanos > 0 ? elapsedNanos : 1));
    }

    protected class MinimumDataRateRequest extends Request.Wrapper
    {
        private long _firstDemandNanoTime;
        private long _bytesRead;
        private volatile Content.Chunk _errorContent;

        private MinimumDataRateRequest(Request request)
        {
            super(request);
        }

        @Override
        public void demand(Runnable demandCallback)
        {
            if (_minimumReadRate > 0)
            {
                if (_firstDemandNanoTime == 0)
                {
                    _firstDemandNanoTime = NanoTime.now();
                    if (_firstDemandNanoTime == 0)
                        _firstDemandNanoTime = 1;
                }

                long read = _bytesRead;
                if (read > 0)
                {
                    long rate = dataRatePerSecond(read, NanoTime.since(_firstDemandNanoTime));
                    if (rate < _minimumReadRate)
                    {
                        _errorContent = Content.Chunk.from(new TimeoutException("read rate is too low"));
                        demandCallback.run();
                        return;
                    }
                }
            }
            super.demand(demandCallback);
        }

        @Override
        public Content.Chunk read()
        {
            Content.Chunk errorContent = _errorContent;
            if (errorContent != null)
                return errorContent;
            Content.Chunk chunk = super.read();
            if (chunk != null)
                _bytesRead += chunk.remaining();
            return chunk;
        }
    }

    protected class MinimumDataRateResponse extends Response.Wrapper
    {
        private final Callback _handlerCallback;
        private long _firstWriteNanoTime;
        private long _bytesWritten;

        private MinimumDataRateResponse(MinimumDataRateRequest request, Response wrapped, Callback handlerCallback)
        {
            super(request, wrapped);
            _handlerCallback = Objects.requireNonNull(handlerCallback);
        }

        @Override
        public MinimumDataRateRequest getRequest()
        {
            return (MinimumDataRateRequest)super.getRequest();
        }

        @Override
        public void write(boolean last, ByteBuffer byteBuffer, Callback callback)
        {
            if (_minimumWriteRate > 0)
            {
                if (_firstWriteNanoTime == 0)
                {
                    _firstWriteNanoTime = NanoTime.now();
                    if (_firstWriteNanoTime == 0)
                        _firstWriteNanoTime = 1;
                }

                long written = _bytesWritten;
                if (written > 0)
                {
                    long rate = dataRatePerSecond(written, NanoTime.since(_firstWriteNanoTime));
                    if (rate < _minimumWriteRate)
                    {
                        fail(callback);
                        return;
                    }
                }

                int length = BufferUtil.length(byteBuffer);
                if (length > 0)
                {
                    WriteCallback writeCallback = new WriteCallback(getRequest().getComponents().getScheduler(), callback, length);
                    super.write(last, byteBuffer, writeCallback);
                    // If it is the first write and also the last, use a timer to verify the rate.
                    // The timer is scheduled after the write has been initiated, so that when
                    // it expires the write is pending and can be canceled, see WriteCallback.schedule().
                    if (written == 0 && last)
                        writeCallback.schedule();
                    return;
                }
            }
            super.write(last, byteBuffer, callback);
        }

        private void fail(Callback callback)
        {
            TimeoutException cause = new TimeoutException("write rate is too low");
            getRequest()._errorContent = Content.Chunk.from(cause);
            callback.failed(cause);
        }

        /**
         * <p>Counts the bytes successfully written by this response.</p>
         * <p>When the data rate timeout expires while the write is pending, the
         * wrapped callback is not completed, because the write still uses the
         * buffer: instead, the handler callback is failed with an
         * {@link Request.Handler.AbortException}, so that the implementation
         * cancels the pending write and then fails this callback.</p>
         */
        private class WriteCallback implements Callback
        {
            private static final Object COMPLETED = new Object();

            private final AtomicReference<Object> _state = new AtomicReference<>();
            private final Scheduler _scheduler;
            private final Callback _callback;
            private final int _length;
            private volatile Scheduler.Task _task;

            private WriteCallback(Scheduler scheduler, Callback callback, int length)
            {
                _scheduler = scheduler;
                _callback = callback;
                _length = length;
            }

            @Override
            public void succeeded()
            {
                if (_state.getAndSet(COMPLETED) == COMPLETED)
                    return;
                cancel();
                _bytesWritten += _length;
                _callback.succeeded();
            }

            @Override
            public void failed(Throwable x)
            {
                Object state = _state.getAndSet(COMPLETED);
                if (state == COMPLETED)
                    return;
                cancel();
                if (state instanceof TimeoutException timeout)
                {
                    ExceptionUtil.addSuppressedIfNotAssociated(timeout, x);
                    x = timeout;
                }
                _callback.failed(x);
            }

            @Override
            public InvocationType getInvocationType()
            {
                return _callback.getInvocationType();
            }

            private void schedule()
            {
                // The write may have already completed.
                if (_state.get() != null)
                    return;
                // The max write duration may be short; a small write of 16 bytes along
                // with a large minimum rate of 1600 bytes/s yields a duration of 10 ms.
                long maxWriteDuration = _length * 1_000_000_000L / _minimumWriteRate;
                _task = _scheduler.schedule(this::timeout, maxWriteDuration, TimeUnit.NANOSECONDS);
                // The write may have completed concurrently, before the
                // task was assigned, so it could not have canceled it.
                if (_state.get() == COMPLETED)
                    cancel();
            }

            private void timeout()
            {
                TimeoutException timeout = new TimeoutException("write rate is too low");
                if (_state.compareAndSet(null, timeout))
                {
                    getRequest()._errorContent = Content.Chunk.from(timeout);
                    // Do not run the abort on the scheduler thread, as it may block
                    // it by completing the response and invoking application callbacks.
                    getRequest().getContext().execute(() -> _handlerCallback.failed(new Request.Handler.AbortException(timeout)));
                }
            }

            private void cancel()
            {
                Scheduler.Task task = _task;
                if (task != null)
                    task.cancel();
            }
        }
    }
}
