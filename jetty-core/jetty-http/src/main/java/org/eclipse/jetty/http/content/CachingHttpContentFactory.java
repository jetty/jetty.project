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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.jetty.http.CompressedContentFormat;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.MimeTypes;
import org.eclipse.jetty.http.PreEncodedHttpField;
import org.eclipse.jetty.io.ByteBufferPool;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.io.IOResources;
import org.eclipse.jetty.io.RetainableByteBuffer;
import org.eclipse.jetty.util.BufferUtil;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.NanoTime;
import org.eclipse.jetty.util.StringUtil;
import org.eclipse.jetty.util.TypeUtil;
import org.eclipse.jetty.util.annotation.ManagedAttribute;
import org.eclipse.jetty.util.annotation.ManagedObject;
import org.eclipse.jetty.util.component.ContainerLifeCycle;
import org.eclipse.jetty.util.resource.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * <p>
 * {@link HttpContent.Factory} implementation that wraps any other {@link HttpContent.Factory} instance
 * using it as a caching authority. Only HttpContent instances whose path is not a directory are cached.
 * </p>
 * <p>
 * No eviction is done by this {@link HttpContent.Factory}, once an entry is in the cache it is always
 * assumed to be valid. This class can be extended to implement the validation behaviors on
 * {@link CachingHttpContent} which allow entries to be evicted once they become invalid.
 * </p>
 * <br>
 * The default values for the cache are:
 * <ul>
 *     <li>maxCachedFileSize: {@value #DEFAULT_MAX_CACHE_SIZE}</li>
 *     <li>maxCachedFiles: {@value #DEFAULT_MAX_CACHED_FILES}</li>
 *     <li>maxCacheSize: {@value #DEFAULT_MAX_CACHE_SIZE}</li>
 * </ul>
 * @see ValidatingCachingHttpContentFactory
 */
@ManagedObject
public class CachingHttpContentFactory extends ContainerLifeCycle implements HttpContent.Factory
{
    private static final Logger LOG = LoggerFactory.getLogger(CachingHttpContentFactory.class);
    private static final int DEFAULT_MAX_CACHED_FILE_SIZE = 128 * 1024 * 1024;
    private static final int DEFAULT_MAX_CACHED_FILES = 2048;
    private static final long DEFAULT_MAX_CACHE_SIZE = 256 * 1024 * 1024;

    private final HttpContent.Factory _authority;
    private final ConcurrentHashMap<String, CachingHttpContent> _cache = new ConcurrentHashMap<>();
    private final AtomicLong _cachedSize = new AtomicLong();
    private final ByteBufferPool.Sized _bufferPool;
    private final AtomicBoolean _shrinking = new AtomicBoolean();
    private int _maxCachedFileSize = DEFAULT_MAX_CACHED_FILE_SIZE;
    private int _maxCachedFiles = DEFAULT_MAX_CACHED_FILES;
    private long _maxCacheSize = DEFAULT_MAX_CACHE_SIZE;

    public CachingHttpContentFactory(HttpContent.Factory authority, ByteBufferPool.Sized bufferPool)
    {
        _authority = authority;
        installBean(_authority, true);
        _bufferPool = bufferPool != null ? bufferPool : ByteBufferPool.SIZED_NON_POOLING;
    }

    protected ConcurrentMap<String, CachingHttpContent> getCache()
    {
        return _cache;
    }

    @ManagedAttribute(value = "Current total size in bytes of cached content", readonly = true)
    public long getCachedSize()
    {
        return _cachedSize.get();
    }

    @ManagedAttribute(value = "Current number of cached files", readonly = true)
    public int getCachedFiles()
    {
        return _cache.size();
    }

    @ManagedAttribute("Maximum size in bytes for a file to be eligible for caching")
    public int getMaxCachedFileSize()
    {
        return _maxCachedFileSize;
    }

    public void setMaxCachedFileSize(int maxCachedFileSize)
    {
        _maxCachedFileSize = maxCachedFileSize;
        shrinkCache();
    }

    @ManagedAttribute("Maximum total size in bytes allowed for the cache")
    public long getMaxCacheSize()
    {
        return _maxCacheSize;
    }

    public void setMaxCacheSize(long maxCacheSize)
    {
        _maxCacheSize = maxCacheSize;
        shrinkCache();
    }

    /**
     * Get the max number of cached files.
     * @return the max number of cached files.
     */
    @ManagedAttribute("Maximum number of entries allowed in the cache")
    public int getMaxCachedFiles()
    {
        return _maxCachedFiles;
    }

    /**
     * Set the max number of cached files.
     * @param maxCachedFiles the max number of cached files.
     */
    public void setMaxCachedFiles(int maxCachedFiles)
    {
        _maxCachedFiles = maxCachedFiles;
        shrinkCache();
    }

    private void shrinkCache()
    {
        // Only 1 thread shrinking at once
        if (_shrinking.compareAndSet(false, true))
        {
            try
            {
                // While we need to shrink
                int numCacheEntries = _cache.size();
                while (numCacheEntries > 0 && (numCacheEntries > _maxCachedFiles || _cachedSize.get() > _maxCacheSize))
                {
                    // Scan the entire cache and generate an ordered list by last accessed time.
                    SortedSet<CachingHttpContent> sorted = new TreeSet<>((c1, c2) ->
                    {
                        long delta = NanoTime.elapsed(c2.getLastAccessedNanos(), c1.getLastAccessedNanos());
                        if (delta != 0)
                            return delta < 0 ? -1 : 1;

                        delta = c1.getContentLengthValue() - c2.getContentLengthValue();
                        if (delta != 0)
                            return delta < 0 ? -1 : 1;

                        return c1.getKey().compareTo(c2.getKey());
                    });
                    sorted.addAll(_cache.values());

                    // Invalidate least recently used first
                    for (CachingHttpContent content : sorted)
                    {
                        if (_cache.size() <= _maxCachedFiles && _cachedSize.get() <= _maxCacheSize)
                            break;
                        removeFromCache(content);
                    }

                    numCacheEntries = _cache.size();
                }
            }
            finally
            {
                _shrinking.set(false);
            }
        }
    }

    protected void removeFromCache(CachingHttpContent content)
    {
        CachingHttpContent removed = _cache.remove(content.getKey());
        if (removed != null)
        {
            // After the removed entry is released, the caching buffer has been re-pooled which
            // makes the length invalid, so getContentLengthValue() must be called before release().
            long contentLengthValue = removed.getContentLengthValue();
            removed.release();
            _cachedSize.addAndGet(-contentLengthValue);
        }
    }

    public void flushCache()
    {
        for (CachingHttpContent content : _cache.values())
        {
            removeFromCache(content);
        }
    }

    /**
     * Tests whether the given HttpContent is cacheable, and if there is enough room to fit it in the cache.
     *
     * @param httpContent the HttpContent to test.
     * @return whether the HttpContent is cacheable.
     */
    protected boolean isCacheable(HttpContent httpContent)
    {
        if (httpContent == null)
            return true;

        if (httpContent.getResource().isDirectory())
            return false;

        // Content with unknown length is not cacheable.
        if (httpContent.getContentLengthValue() < 0L)
            return false;

        if (_maxCachedFiles <= 0)
            return false;

        // Will it fit in the cache?
        long len = httpContent.getContentLengthValue();
        return (len <= _maxCachedFileSize && len <= _maxCacheSize);
    }

    @Override
    public HttpContent getContent(String path) throws IOException
    {
        CachingHttpContent cachingHttpContent = _cache.get(path);
        if (cachingHttpContent != null)
        {
            cachingHttpContent.setLastAccessedNanos(NanoTime.now());
            if (cachingHttpContent.isValid())
                return (cachingHttpContent instanceof NotFoundHttpContent) ? null : cachingHttpContent;
            else
                removeFromCache(cachingHttpContent);
        }

        HttpContent httpContent = _authority.getContent(path);
        if (!isCacheable(httpContent))
            return httpContent;

        AtomicBoolean added = new AtomicBoolean();
        cachingHttpContent = _cache.computeIfAbsent(path, key ->
        {
            try
            {
                CachingHttpContent cachingContent = (httpContent == null) ? newNotFoundContent(key) : newCachedContent(key, httpContent);
                added.set(true);
                _cachedSize.addAndGet(cachingContent.getContentLengthValue());
                return cachingContent;
            }
            catch (Throwable x)
            {
                if (LOG.isDebugEnabled())
                    LOG.debug("Content at path '{}' is not cacheable: {}", path, httpContent, x);
                return null;
            }
        });

        if (added.get())
        {
            // We want to shrink cache only if we have just added an entry.
            shrinkCache();
        }

        if (cachingHttpContent instanceof NotFoundHttpContent)
            return null;
        return cachingHttpContent != null ? cachingHttpContent : httpContent;
    }

    protected CachingHttpContent newCachedContent(String p, HttpContent httpContent)
    {
        return new CachedHttpContent(p, httpContent);
    }

    protected CachingHttpContent newNotFoundContent(String p)
    {
        return new NotFoundHttpContent(p);
    }

    protected interface CachingHttpContent extends HttpContent
    {
        long getLastAccessedNanos();

        void setLastAccessedNanos(long nanosTime);

        String getKey();

        boolean isValid();

        void release();
    }

    protected class CachedHttpContent extends HttpContent.Wrapper implements CachingHttpContent
    {
        private final AtomicReference<RetainableByteBuffer> _buffer = new AtomicReference<>();
        private final ByteBuffer _byteBuffer;
        private final String _cacheKey;
        private final HttpField _etagField;
        private volatile long _lastAccessed;
        private final Set<CompressedContentFormat> _compressedFormats;
        private final String _characterEncoding;
        private final MimeTypes.Type _mimeType;
        private final HttpField _contentLength;
        private final Instant _lastModifiedInstant;
        private final HttpField _lastModified;

        public CachedHttpContent(String key, HttpContent httpContent)
        {
            super(httpContent);
            _cacheKey = key;

            // TODO: do all the following lazily and asynchronously.
            HttpField etagField = httpContent.getETag();
            String eTagValue = httpContent.getETagValue();
            if (StringUtil.isNotBlank(eTagValue))
            {
                etagField = new PreEncodedHttpField(HttpHeader.ETAG, eTagValue);
            }
            _etagField = etagField;
            _contentLength = httpContent.getContentLength();
            long contentLengthValue = httpContent.getContentLengthValue();

            if (contentLengthValue < 0)
                throw new IllegalArgumentException("Resource length is unknown");
            if (contentLengthValue > _maxCachedFileSize)
                throw new IllegalArgumentException("Resource is too large: length " + contentLengthValue + " > " + _maxCachedFileSize);

            _characterEncoding = httpContent.getCharacterEncoding();
            _compressedFormats = httpContent.getPreCompressedContentFormats();
            _mimeType = httpContent.getMimeType();
            _lastModifiedInstant = httpContent.getLastModifiedInstant();
            _lastModified = httpContent.getLastModified();
            _lastAccessed = NanoTime.now();

            // Read the content into memory
            RetainableByteBuffer buffer = IOResources.toRetainableByteBuffer(httpContent.getResource(), _bufferPool);
            try
            {
                // The ByteBuffer must be obtained here, before this content is published, as writeTo()
                // may be called concurrently and some RetainableByteBuffer implementations, like
                // DynamicCapacity, are not thread-safe when they coalesce on getByteBuffer().
                _byteBuffer = buffer.getByteBuffer();
                _buffer.set(buffer);
            }
            catch (Throwable x)
            {
                buffer.release();
                throw x;
            }
        }

        @Override
        public long getLastAccessedNanos()
        {
            return _lastAccessed;
        }

        @Override
        public void setLastAccessedNanos(long nanosTime)
        {
            _lastAccessed = nanosTime;
        }

        @Override
        public String getKey()
        {
            return _cacheKey;
        }

        @Override
        public void writeTo(Content.Sink sink, long offset, long length, Callback callback)
        {
            RetainableByteBuffer buffer = _buffer.get();
            if (buffer == null)
            {
                super.writeTo(sink, offset, length, callback);
                return;
            }

            boolean retained = false;
            try
            {
                retained = tryRetain();
                if (retained)
                {
                    // Only read the buffer once retained, as it may otherwise have been re-pooled.
                    length = TypeUtil.checkOffsetLengthSize(offset, length, _byteBuffer.remaining());
                    sink.write(true, BufferUtil.slice(_byteBuffer, Math.toIntExact(offset), Math.toIntExact(length)), Callback.from(this::release, callback));
                }
                else
                {
                    getWrapped().writeTo(sink, offset, length, callback);
                }
            }
            catch (Throwable x)
            {
                // BufferUtil.slice() may fail if offset and/or length are out of bounds,
                // Math.toIntExact may fail too if offset or length are > Integer.MAX_VALUE.
                if (retained)
                    release();
                callback.failed(x);
            }
        }

        /**
         * Atomically checks that this content still is in cache (so it hasn't been released yet and is still usable) and retain
         * its internal buffer if it is.
         * @return true if this content can be used and has been retained, false otherwise.
         */
        private boolean tryRetain()
        {
            boolean[] retained = new boolean[1];
            _cache.computeIfPresent(_cacheKey, (s, cachingHttpContent) ->
            {
                // Another content may have replaced this one in the cache, in which
                // case this content may have released its buffer and must not use it.
                if (cachingHttpContent == this)
                {
                    RetainableByteBuffer buffer = _buffer.get();
                    if (buffer != null)
                    {
                        buffer.retain();
                        retained[0] = true;
                    }
                }
                return cachingHttpContent;
            });
            return retained[0];
        }

        @Override
        public void release()
        {
            _buffer.getAndUpdate(buffer -> (buffer != null && buffer.release()) ? null : buffer);
        }

        @Override
        public Set<CompressedContentFormat> getPreCompressedContentFormats()
        {
            return _compressedFormats;
        }

        @Override
        public HttpField getETag()
        {
            return _etagField;
        }

        @Override
        public String getCharacterEncoding()
        {
            return _characterEncoding;
        }

        @Override
        public MimeTypes.Type getMimeType()
        {
            return _mimeType;
        }

        @Override
        public HttpField getContentLength()
        {
            return _contentLength;
        }

        @Override
        public long getContentLengthValue()
        {
            return _contentLength.getLongValue();
        }

        @Override
        public Instant getLastModifiedInstant()
        {
            return _lastModifiedInstant;
        }

        @Override
        public HttpField getLastModified()
        {
            return _lastModified;
        }

        @Override
        public boolean isValid()
        {
            return true;
        }
    }

    protected static class NotFoundHttpContent implements CachingHttpContent
    {
        private volatile long _lastAccessed;

        private final String _key;

        public NotFoundHttpContent(String key)
        {
            _key = key;
            _lastAccessed = NanoTime.now();
        }

        @Override
        public String getKey()
        {
            return _key;
        }

        @Override
        public long getLastAccessedNanos()
        {
            return _lastAccessed;
        }

        @Override
        public void setLastAccessedNanos(long nanosTime)
        {
            _lastAccessed = nanosTime;
        }

        @Override
        public HttpField getContentType()
        {
            return null;
        }

        @Override
        public String getCharacterEncoding()
        {
            return null;
        }

        @Override
        public MimeTypes.Type getMimeType()
        {
            return null;
        }

        @Override
        public HttpField getContentEncoding()
        {
            return null;
        }

        @Override
        public HttpField getContentLength()
        {
            return null;
        }

        @Override
        public long getContentLengthValue()
        {
            return 0;
        }

        @Override
        public Instant getLastModifiedInstant()
        {
            return null;
        }

        @Override
        public HttpField getLastModified()
        {
            return null;
        }

        @Override
        public HttpField getETag()
        {
            return null;
        }

        @Override
        public Resource getResource()
        {
            return null;
        }

        @Override
        public void writeTo(Content.Sink sink, long offset, long length, Callback callback)
        {
            sink.write(true, BufferUtil.EMPTY_BUFFER, callback);
        }

        @Override
        public Set<CompressedContentFormat> getPreCompressedContentFormats()
        {
            return null;
        }

        @Override
        public void release()
        {
        }

        @Override
        public boolean isValid()
        {
            return true;
        }
    }
}
