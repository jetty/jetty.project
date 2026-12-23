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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.io.CyclicTimeout;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.HttpChannel;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.BufferUtil;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.ConstantThrowable;
import org.eclipse.jetty.util.ExceptionUtil;
import org.eclipse.jetty.util.NanoTime;
import org.eclipse.jetty.util.thread.Scheduler;
import org.eclipse.jetty.util.thread.ThreadPool;

/**
 * <p>Checks that the wrapped handler can read requests and write responses at a minimal rate of N bytes per second.</p>
 * <p>When reading request content does not conform to the specified rate, the current read and subsequent reads
 * report a failure chunk.</p>
 * <p>When writing response content does not conform to the specified rate, the write callback is failed with a
 * TimeoutException.
 * The write rate is verified when a write is initiated, and while a write is pending: if a write does not
 * complete in time to conform to the specified rate, the pending write is canceled and then its callback
 * is failed with a TimeoutException, as it happens for idle timeouts.</p>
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
        boolean checkRead = _minimumReadRate > 0;
        boolean checkWrite = _minimumWriteRate > 0;
        if (!checkRead && !checkWrite)
            return super.handle(request, response, callback);
        // The request is wrapped also when only the write rate is checked,
        // because a write rate failure also fails subsequent reads.
        MinimumDataRateRequest wrappedRequest = new MinimumDataRateRequest(request);
        Response wrappedResponse = checkWrite ? new MinimumDataRateResponse(wrappedRequest, response) : response;
        return super.handle(wrappedRequest, wrappedResponse, callback);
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
        private final WriteTimeout _writeTimeout;
        private long _firstWriteNanoTime;
        private long _bytesWritten;
        private volatile WriteCallback _pendingWrite;

        private MinimumDataRateResponse(MinimumDataRateRequest request, Response wrapped)
        {
            super(request, wrapped);
            _writeTimeout = new WriteTimeout(request.getComponents().getScheduler());
            // Release the scheduler resources when the response is completed.
            Request.addCompletionListener(request, x -> _writeTimeout.destroy());
        }

        @Override
        public MinimumDataRateRequest getRequest()
        {
            return (MinimumDataRateRequest)super.getRequest();
        }

        @Override
        public void write(boolean last, ByteBuffer byteBuffer, Callback callback)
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
            if (length == 0)
            {
                super.write(last, byteBuffer, callback);
                return;
            }

            // The time by which this write must complete for
            // the response to conform to the minimum write rate.
            long expireNanoTime = _firstWriteNanoTime + maxWriteNanos(written + length);
            WriteCallback writeCallback = new WriteCallback(callback, length, expireNanoTime);
            _pendingWrite = writeCallback;
            super.write(last, byteBuffer, writeCallback);
            // Most writes complete before write() returns, and need no timeout.
            // The timeout is scheduled after the write has been initiated, so
            // that when it expires the write is pending and can be canceled.
            if (writeCallback.isPending())
            {
                // If this write is completed before scheduling, _pendingWrite will be null
                // and the scheduled task will be a no-op.
                // If another write overtakes, it either completes so no scheduling happens;
                // or it re-schedules in the future so this schedule is ignored.
                scheduleWriteTimeout(writeCallback);
            }
        }

        private long maxWriteNanos(long bytes)
        {
            // Using floating point to avoid overflow, see dataRatePerSecond().
            return (long)(bytes * 1_000_000_000D / _minimumWriteRate);
        }

        private void scheduleWriteTimeout(WriteCallback writeCallback)
        {
            _writeTimeout.schedule(Math.max(0, NanoTime.until(writeCallback._expireNanoTime)), TimeUnit.NANOSECONDS);
        }

        private void fail(Callback callback)
        {
            TimeoutException cause = new TimeoutException("write rate is too low");
            getRequest()._errorContent = Content.Chunk.from(cause);
            callback.failed(cause);
        }

        /**
         * <p>The timeout for the pending writes of a response.</p>
         * <p>A {@link CyclicTimeout} is used because rescheduling it for each
         * pending write with a later deadline does not submit a new task to
         * the scheduler, so it remains cheap even if there are many writes.</p>
         * <p>The timeout is not canceled when a write completes: when it
         * expires, it verifies whether there is a pending write and whether
         * its deadline has actually expired, as the timeout may have been
         * scheduled for a previous write.</p>
         */
        private class WriteTimeout extends CyclicTimeout
        {
            private WriteTimeout(Scheduler scheduler)
            {
                super(scheduler);
            }

            @Override
            public void onTimeoutExpired()
            {
                WriteCallback writeCallback = _pendingWrite;
                if (writeCallback == null)
                    return;
                long remaining = NanoTime.until(writeCallback._expireNanoTime);
                if (remaining > 0)
                    schedule(remaining, TimeUnit.NANOSECONDS);
                else
                    writeCallback.timeout();
            }
        }

        /**
         * <p>Counts the bytes successfully written by this response.</p>
         * <p>When the data rate timeout expires while the write is pending, the
         * wrapped callback is not completed directly, because the write still
         * uses the buffer.
         * Instead, the failure is notified via {@link HttpChannel#onFailure(Throwable)},
         * like it happens for idle timeouts, so that the implementation cancels the
         * pending write and then fails this callback.
         * The handler callback is not completed by this handler, as it is owned
         * by the wrapped handler, that may still be using the request and the
         * response, and that completes it when the write callback is failed.</p>
         */
        private class WriteCallback implements Callback
        {
            private static final ConstantThrowable COMPLETED = new ConstantThrowable("COMPLETED");

            private final AtomicReference<Throwable> _state = new AtomicReference<>();
            private final Callback _callback;
            private final int _length;
            private final long _expireNanoTime;

            private WriteCallback(Callback callback, int length, long expireNanoTime)
            {
                _callback = callback;
                _length = length;
                _expireNanoTime = expireNanoTime;
            }

            @Override
            public void succeeded()
            {
                if (_state.getAndSet(COMPLETED) == COMPLETED)
                    return;
                // Clear the pending write before completing the callback,
                // since the completion of the callback may initiate a new write.
                _pendingWrite = null;
                _bytesWritten += _length;
                _callback.succeeded();
            }

            @Override
            public void failed(Throwable x)
            {
                Throwable state = _state.getAndSet(COMPLETED);
                if (state == COMPLETED)
                    return;
                _pendingWrite = null;
                _callback.failed(ExceptionUtil.combine(state, x));
            }

            @Override
            public InvocationType getInvocationType()
            {
                return _callback.getInvocationType();
            }

            private boolean isPending()
            {
                return _state.get() == null;
            }

            private void timeout()
            {
                TimeoutException timeout = new TimeoutException("write rate is too low");
                if (!_state.compareAndSet(null, timeout))
                    return;
                // The write may have completed concurrently: in that case, there is nothing to fail.
                if (_state.get() == COMPLETED)
                    return;
                MinimumDataRateRequest request = getRequest();
                request._errorContent = Content.Chunk.from(timeout);
                Runnable task = HttpChannel.from(request).onFailure(timeout);
                // Run the task immediately, as it may unblock a blocked write,
                // but not on the scheduler thread if the task may block.
                if (task != null)
                    ThreadPool.executeImmediately(request.getComponents().getExecutor(), task);
            }
        }
    }
}
