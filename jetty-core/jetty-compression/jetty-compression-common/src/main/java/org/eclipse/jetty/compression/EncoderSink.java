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
import java.nio.channels.WritePendingException;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.util.BufferUtil;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.ExceptionUtil;
import org.eclipse.jetty.util.IteratingCallback;
import org.eclipse.jetty.util.thread.AutoLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public abstract class EncoderSink implements Content.Sink
{
    private final AutoLock lock = new AutoLock();
    private final Content.Sink sink;
    // A write is in progress, from its acceptance by write() until its callback is about to be completed.
    private boolean writing;
    private boolean released;
    private Throwable failure;

    protected EncoderSink(Content.Sink sink)
    {
        this.sink = sink;
    }

    @Override
    public void write(boolean last, ByteBuffer content, Callback callback)
    {
        if (content == null && !last)
        {
            callback.succeeded();
            return;
        }

        Throwable writeFailure;
        try (AutoLock ignored = lock.lock())
        {
            if (failure != null)
                writeFailure = failure;
            else if (released)
                writeFailure = new IllegalStateException("Already released");
            else if (writing)
                writeFailure = new WritePendingException();
            else
                writeFailure = null;
            writing = writeFailure == null;
        }

        if (writeFailure == null)
            new EncodeBufferCallback(last, content, callback).iterate();
        else
            callback.failed(writeFailure);
    }

    /**
     * <p>Fails this sink, typically because the response it writes to has failed.</p>
     * <p>If a write is in progress, its callback is failed once it completes; otherwise,
     * this sink is {@link #release() released} immediately.
     * Any further {@link #write(boolean, ByteBuffer, Callback) write attempt} fails.</p>
     * <p>This method has no effect if this sink has already been released.</p>
     *
     * @param failure the cause of the failure
     */
    public void fail(Throwable failure)
    {
        boolean release;
        try (AutoLock ignored = lock.lock())
        {
            if (this.failure == null)
                this.failure = failure;
            // A write in progress releases when it completes.
            release = !writing && !released;
            if (release)
                released = true;
        }
        if (release)
            release();
    }

    private Throwable getFailure()
    {
        try (AutoLock ignored = lock.lock())
        {
            return failure;
        }
    }

    /**
     * <p>Ends the write in progress, and releases this sink if this write was the last one,
     * if it failed, or if this sink was {@link #fail(Throwable) failed} during the write.</p>
     *
     * @param last whether the write was the last one
     * @param cause the write failure, or {@code null} if the write succeeded
     * @return the failure to notify the write callback with, or {@code null} if the write succeeded
     */
    private Throwable writeCompleted(boolean last, Throwable cause)
    {
        boolean release;
        try (AutoLock ignored = lock.lock())
        {
            writing = false;
            if (cause != null)
            {
                // Report the first failure, so that all writes fail with the same cause.
                if (failure == null)
                    failure = cause;
                else
                    ExceptionUtil.addSuppressedIfNotAssociated(failure, cause);
                cause = failure;
            }
            release = !released && (last || failure != null);
            if (release)
                released = true;
        }
        if (release)
            release();
        return cause;
    }

    /**
     * Creates a {@link WriteRecord} with the given {@code last} flag and {@code content} buffer.
     * @param last the {@code last} flag to eventually pass to {@link org.eclipse.jetty.io.Content.Sink#write(boolean, ByteBuffer, Callback)}.
     * @param content the buffer to eventually pass to {@link org.eclipse.jetty.io.Content.Sink#write(boolean, ByteBuffer, Callback)}.
     * @return the {@link WriteRecord}.
     */
    protected abstract WriteRecord encode(boolean last, ByteBuffer content);

    /**
     * <p>Release all resources held by this instance.</p>
     * <p>This method is called once, either after the last write succeeded, after any write failed,
     * or when this sink is {@link #fail(Throwable) failed}, but never while a write is in progress.
     * Any further {@link #write(boolean, ByteBuffer, Callback) write attempt} fails without calling
     * {@link #encode(boolean, ByteBuffer)} once this method has been called.</p>
     * <p>Implementation must be idempotent.</p>
     */
    protected void release()
    {
    }

    public record WriteRecord(boolean last, ByteBuffer output, Callback callback) {}

    private class EncodeBufferCallback extends IteratingCallback
    {
        private enum State
        {
            // Initial state, nothing has been attempted yet
            INITIAL,
            // We have started compressing
            COMPRESSING,
            // The last content is being encoded and is being flushed
            FINISHING,
            // The final content has been sent (final state)
            FINISHED
        }

        private static final Logger LOG = LoggerFactory.getLogger(EncodeBufferCallback.class);
        private final AtomicReference<State> state = new AtomicReference<>(State.INITIAL);
        private final ByteBuffer content;
        private final boolean last;
        private final Callback callback;

        private EncodeBufferCallback(boolean last, ByteBuffer content, Callback callback)
        {
            this.content = content == null ? BufferUtil.EMPTY_BUFFER : content;
            this.last = last;
            this.callback = callback;
        }

        @Override
        public InvocationType getInvocationType()
        {
            return callback.getInvocationType();
        }

        @Override
        protected Action process() throws Throwable
        {
            // Stop encoding if this sink was failed during the write.
            Throwable failure = getFailure();
            if (failure != null)
                throw failure;

            if (state.get() == State.FINISHED)
                return Action.SUCCEEDED;

            // Attempt to encode the next write event
            WriteRecord writeRecord = encode(last, content);
            if (writeRecord != null)
            {
                if (LOG.isDebugEnabled())
                    LOG.debug("process() - write() {}", writeRecord);
                state.compareAndSet(State.INITIAL, State.COMPRESSING);
                write(writeRecord);
                return Action.SCHEDULED;
            }

            boolean hasRemaining = content.hasRemaining();
            if (LOG.isDebugEnabled())
                LOG.debug("process() - hasRemaining={}", hasRemaining);
            return hasRemaining ? Action.SCHEDULED : Action.SUCCEEDED;
        }

        private void write(WriteRecord writeRecord)
        {
            Callback callback = this;
            if (writeRecord.last)
            {
                state.set(State.FINISHING);
                callback = Callback.from(this::finished, callback);
            }
            if (writeRecord.callback != null)
                callback = Callback.combine(callback, writeRecord.callback);
            sink.write(writeRecord.last, writeRecord.output, callback);
        }

        protected void finished()
        {
            state.set(State.FINISHED);
        }

        @Override
        protected void onCompleteSuccess()
        {
            // The write succeeded, even if this sink was failed concurrently after the last process().
            writeCompleted(last, null);
            callback.succeeded();
        }

        @Override
        protected void onCompleteFailure(Throwable cause)
        {
            callback.failed(writeCompleted(last, cause));
        }

        @Override
        public String toString()
        {
            return String.format("%s[content=%s,last=%b]",
                super.toString(),
                BufferUtil.toDetailString(content),
                last
            );
        }
    }
}
