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

package org.eclipse.jetty.http.content;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.jetty.http.MimeTypes;
import org.eclipse.jetty.io.ArrayByteBufferPool;
import org.eclipse.jetty.io.ByteBufferPool;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.io.IOResources;
import org.eclipse.jetty.io.RetainableByteBuffer;
import org.eclipse.jetty.toolchain.test.jupiter.WorkDir;
import org.eclipse.jetty.toolchain.test.jupiter.WorkDirExtension;
import org.eclipse.jetty.util.Blocker;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.resource.MemoryResource;
import org.eclipse.jetty.util.resource.ResourceFactory;
import org.eclipse.jetty.util.resource.URLResourceFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

@ExtendWith(WorkDirExtension.class)
public class CachingHttpContentFactoryTest
{
    public WorkDir workDir;
    private ArrayByteBufferPool.Tracking trackingPool;
    private ByteBufferPool.Sized sizedPool;

    @BeforeEach
    public void setUp()
    {
        trackingPool = new ArrayByteBufferPool.Tracking();
        sizedPool = new ByteBufferPool.Sized(trackingPool);
    }

    @AfterEach
    public void tearDown()
    {
        assertThat("Leaks: " + trackingPool.dumpLeaks(), trackingPool.getLeaks().size(), is(0));
    }

    @Test
    public void testUnknownLengthIsNotCached() throws Exception
    {
        HttpContent.Factory authority = path -> new HttpContent.Wrapper(new ResourceHttpContent(new MemoryResource(URI.create("file://test"), new byte[] {'a', 'b', 'c'}), "text/html", sizedPool))
        {
            @Override
            public long getContentLengthValue()
            {
                return -1;
            }
        };

        CachingHttpContentFactory cachingHttpContentFactory = new CachingHttpContentFactory(authority, sizedPool);

        HttpContent httpContent = cachingHttpContentFactory.getContent("path");
        assertThat(cachingHttpContentFactory.getCachedFiles(), is(0));
        assertThat(httpContent.getResource().getURI(), is(URI.create("file://test")));
        RetainableByteBuffer rbb = IOResources.toRetainableByteBuffer(httpContent.getResource(), sizedPool);
        try
        {
            ByteBuffer byteBuffer = rbb.getByteBuffer();
            assertThat(byteBuffer.remaining(), is(3));
            assertThat(byteBuffer.get(), is((byte)'a'));
            assertThat(byteBuffer.get(), is((byte)'b'));
            assertThat(byteBuffer.get(), is((byte)'c'));
        }
        finally
        {
            rbb.release();
        }
    }

    @Test
    public void testWriteEvictedContent() throws Exception
    {
        Path file = Files.writeString(workDir.getEmptyPathDir().resolve("file.txt"), "0123456789abcdefghijABCDEFGHIJ");
        ResourceHttpContentFactory resourceHttpContentFactory = new ResourceHttpContentFactory(ResourceFactory.root().newResource(file.getParent()), MimeTypes.DEFAULTS, sizedPool);
        CachingHttpContentFactory cachingHttpContentFactory = new CachingHttpContentFactory(resourceHttpContentFactory, sizedPool);

        HttpContent content = cachingHttpContentFactory.getContent("file.txt");
        assertThat(cachingHttpContentFactory.getCachedFiles(), is(1));

        // Empty the cache so 'content' gets released.
        cachingHttpContentFactory.flushCache();
        assertThat(cachingHttpContentFactory.getCachedFiles(), is(0));

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (Blocker.Callback cb = Blocker.callback())
        {
            content.writeTo(Content.Sink.from(baos), 0L, -1L, cb);
            cb.block();
        }
        assertThat(baos.toString(StandardCharsets.UTF_8), is("0123456789abcdefghijABCDEFGHIJ"));
    }

    @Test
    public void testEvictBetweenWriteToAndSinkWrite() throws Exception
    {
        Path file = Files.writeString(workDir.getEmptyPathDir().resolve("file.txt"), "0123456789abcdefghijABCDEFGHIJ");
        ResourceHttpContentFactory resourceHttpContentFactory = new ResourceHttpContentFactory(ResourceFactory.root().newResource(file.getParent()), MimeTypes.DEFAULTS, sizedPool);
        CachingHttpContentFactory cachingHttpContentFactory = new CachingHttpContentFactory(resourceHttpContentFactory, sizedPool);

        HttpContent content = cachingHttpContentFactory.getContent("file.txt");

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (Blocker.Callback cb = Blocker.callback())
        {
            content.writeTo((last, byteBuffer, callback) ->
            {
                // Empty the cache so 'content' gets released.
                cachingHttpContentFactory.flushCache();

                Content.Sink.from(baos).write(last, byteBuffer, callback);
            }, 0L, -1L, cb);
            cb.block();
        }
        assertThat(baos.toString(StandardCharsets.UTF_8), is("0123456789abcdefghijABCDEFGHIJ"));
    }

    @Test
    public void testWriteFallsBackToWrappedContentWhenEvictedWhileRetained() throws Exception
    {
        Path file = Files.writeString(workDir.getEmptyPathDir().resolve("file.txt"), "0123456789abcdefghijABCDEFGHIJ");
        ResourceHttpContentFactory resourceHttpContentFactory = new ResourceHttpContentFactory(ResourceFactory.root().newResource(file.getParent()), MimeTypes.DEFAULTS, sizedPool);
        AtomicInteger wrappedWrites = new AtomicInteger();
        HttpContent.Factory authority = path -> new HttpContent.Wrapper(resourceHttpContentFactory.getContent(path))
        {
            @Override
            public void writeTo(Content.Sink sink, long offset, long length, Callback callback)
            {
                wrappedWrites.incrementAndGet();
                super.writeTo(sink, offset, length, callback);
            }
        };
        CachingHttpContentFactory cachingHttpContentFactory = new CachingHttpContentFactory(authority, sizedPool);
        HttpContent content = cachingHttpContentFactory.getContent("file.txt");
        assertThat(cachingHttpContentFactory.getCachedFiles(), is(1));

        // Start a write that retains the cached buffer, but do not complete it yet.
        ByteArrayOutputStream pendingOutput = new ByteArrayOutputStream();
        AtomicReference<Runnable> pendingWrite = new AtomicReference<>();
        Blocker.Callback pendingCallback = Blocker.callback();
        content.writeTo((last, byteBuffer, callback) -> pendingWrite.set(() -> Content.Sink.from(pendingOutput).write(last, byteBuffer, callback)), 0L, -1L, pendingCallback);
        assertThat(wrappedWrites.get(), is(0));

        // Evict the content: its buffer is still retained by the pending write, but it can no longer be retained.
        cachingHttpContentFactory.flushCache();
        assertThat(cachingHttpContentFactory.getCachedFiles(), is(0));
        assertThat(cachingHttpContentFactory.getCachedSize(), is(0L));

        // Write the whole content, which must be done by the wrapped content.
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (Blocker.Callback cb = Blocker.callback())
        {
            content.writeTo(Content.Sink.from(output), 0L, -1L, cb);
            cb.block();
        }
        assertThat(wrappedWrites.get(), is(1));
        assertThat(output.toString(StandardCharsets.UTF_8), is("0123456789abcdefghijABCDEFGHIJ"));

        // Write a range, which must be done by the wrapped content.
        output.reset();
        try (Blocker.Callback cb = Blocker.callback())
        {
            content.writeTo(Content.Sink.from(output), 5L, 10L, cb);
            cb.block();
        }
        assertThat(wrappedWrites.get(), is(2));
        assertThat(output.toString(StandardCharsets.UTF_8), is("56789abcde"));

        // Complete the pending write, which releases the cached buffer.
        pendingWrite.get().run();
        pendingCallback.block();
        pendingCallback.close();
        assertThat(pendingOutput.toString(StandardCharsets.UTF_8), is("0123456789abcdefghijABCDEFGHIJ"));
    }

    @Test
    public void testEvictedContentDoesNotRetainBufferWhenReplacedInCache() throws Exception
    {
        Path file = Files.writeString(workDir.getEmptyPathDir().resolve("file.txt"), "0123456789abcdefghijABCDEFGHIJ");

        // Buffers that run a hook just before being retained.
        AtomicReference<Runnable> beforeRetain = new AtomicReference<>();
        List<RetainableByteBuffer> acquired = new ArrayList<>();
        ByteBufferPool pool = new ByteBufferPool.Wrapper(trackingPool)
        {
            @Override
            public RetainableByteBuffer.Mutable acquire(int size, boolean direct)
            {
                RetainableByteBuffer.Mutable buffer = new RetainableByteBuffer.Wrapper(super.acquire(size, direct))
                {
                    @Override
                    public void retain()
                    {
                        Runnable hook = beforeRetain.getAndSet(null);
                        if (hook != null && acquired.get(0) == this)
                            hook.run();
                        super.retain();
                    }
                };
                acquired.add(buffer);
                return buffer;
            }
        };
        ByteBufferPool.Sized bufferPool = new ByteBufferPool.Sized(pool, false, sizedPool.getSize());

        ResourceHttpContentFactory resourceHttpContentFactory = new ResourceHttpContentFactory(ResourceFactory.root().newResource(file.getParent()), MimeTypes.DEFAULTS, bufferPool);
        CachingHttpContentFactory cachingHttpContentFactory = new CachingHttpContentFactory(resourceHttpContentFactory, bufferPool);
        HttpContent evicted = cachingHttpContentFactory.getContent("file.txt");

        // Start a write that retains the cached buffer, but do not complete it yet.
        ByteArrayOutputStream pendingOutput = new ByteArrayOutputStream();
        AtomicReference<Runnable> pendingWrite = new AtomicReference<>();
        Blocker.Callback pendingCallback = Blocker.callback();
        evicted.writeTo((last, byteBuffer, callback) -> pendingWrite.set(() -> Content.Sink.from(pendingOutput).write(last, byteBuffer, callback)), 0L, -1L, pendingCallback);

        // Evict the content, its buffer is now only retained by the pending write.
        cachingHttpContentFactory.flushCache();

        // Cache a new content for the same key.
        HttpContent replacement = cachingHttpContentFactory.getContent("file.txt");
        assertThat(replacement == evicted, is(false));
        assertThat(cachingHttpContentFactory.getCachedFiles(), is(1));

        // Complete the pending write, releasing the last reference to the evicted
        // content buffer, right before the evicted content buffer gets retained.
        beforeRetain.set(() -> pendingWrite.getAndSet(null).run());

        // Write the evicted content, it must not retain its released buffer.
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (Blocker.Callback cb = Blocker.callback())
        {
            evicted.writeTo(Content.Sink.from(output), 0L, -1L, cb);
            cb.block();
        }
        assertThat(output.toString(StandardCharsets.UTF_8), is("0123456789abcdefghijABCDEFGHIJ"));

        // Complete the pending write, if not done yet.
        Runnable pending = pendingWrite.getAndSet(null);
        if (pending != null)
            pending.run();
        pendingCallback.block();
        pendingCallback.close();
        assertThat(pendingOutput.toString(StandardCharsets.UTF_8), is("0123456789abcdefghijABCDEFGHIJ"));

        // The replacement content must still be cached and usable.
        assertThat(cachingHttpContentFactory.getCachedFiles(), is(1));
        output.reset();
        try (Blocker.Callback cb = Blocker.callback())
        {
            replacement.writeTo(Content.Sink.from(output), 0L, -1L, cb);
            cb.block();
        }
        assertThat(output.toString(StandardCharsets.UTF_8), is("0123456789abcdefghijABCDEFGHIJ"));

        cachingHttpContentFactory.flushCache();
        assertThat(cachingHttpContentFactory.getCachedFiles(), is(0));
        assertThat(cachingHttpContentFactory.getCachedSize(), is(0L));
    }

    @Test
    public void testConcurrentWritesOfMultiChunkContent() throws Exception
    {
        // A URL resource is neither a Path nor a Content.Source.Factory, so it is read with
        // an InputStream into a DynamicCapacity buffer made of several chunks.
        byte[] bytes = new byte[10 * sizedPool.getSize() + 7];
        for (int i = 0; i < bytes.length; i++)
        {
            bytes[i] = (byte)('a' + i % 26);
        }
        Path file = Files.write(workDir.getEmptyPathDir().resolve("file.txt"), bytes);

        // Make the threads that acquire a buffer as big as the whole file wait for each other,
        // so that concurrent coalescings of the chunks, if any, overlap.
        AtomicReference<CyclicBarrier> barrier = new AtomicReference<>();
        ByteBufferPool pool = new ByteBufferPool.Wrapper(trackingPool)
        {
            @Override
            public RetainableByteBuffer.Mutable acquire(int size, boolean direct)
            {
                CyclicBarrier b = barrier.get();
                if (b != null && size == bytes.length)
                {
                    try
                    {
                        b.await(5, TimeUnit.SECONDS);
                    }
                    catch (Exception x)
                    {
                        throw new RuntimeException(x);
                    }
                }
                return super.acquire(size, direct);
            }
        };
        ByteBufferPool.Sized bufferPool = new ByteBufferPool.Sized(pool, false, sizedPool.getSize());

        ResourceHttpContentFactory resourceHttpContentFactory = new ResourceHttpContentFactory(new URLResourceFactory().newResource(file.getParent().toUri().toURL()), MimeTypes.DEFAULTS, bufferPool);
        CachingHttpContentFactory cachingHttpContentFactory = new CachingHttpContentFactory(resourceHttpContentFactory, bufferPool);
        HttpContent content = cachingHttpContentFactory.getContent("file.txt");
        assertThat(cachingHttpContentFactory.getCachedFiles(), is(1));

        int threads = 2;
        barrier.set(new CyclicBarrier(threads));
        List<CompletableFuture<byte[]>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++)
        {
            results.add(CompletableFuture.supplyAsync(() ->
            {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                try (Blocker.Callback cb = Blocker.callback())
                {
                    content.writeTo(Content.Sink.from(baos), 0L, -1L, cb);
                    cb.block();
                }
                catch (Exception x)
                {
                    throw new RuntimeException(x);
                }
                return baos.toByteArray();
            }));
        }
        for (CompletableFuture<byte[]> result : results)
        {
            assertThat(result.get(10, TimeUnit.SECONDS), is(bytes));
        }

        cachingHttpContentFactory.flushCache();
        assertThat(cachingHttpContentFactory.getCachedFiles(), is(0));
        assertThat(cachingHttpContentFactory.getCachedSize(), is(0L));
    }
}
