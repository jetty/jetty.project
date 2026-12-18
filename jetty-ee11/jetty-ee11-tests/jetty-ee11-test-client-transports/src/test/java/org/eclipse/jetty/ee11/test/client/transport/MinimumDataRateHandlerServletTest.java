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

package org.eclipse.jetty.ee11.test.client.transport;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.handler.MinimumDataRateHandler;
import org.eclipse.jetty.util.Callback;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class MinimumDataRateHandlerServletTest extends AbstractTest
{
    @ParameterizedTest
    @MethodSource("transports")
    public void testWriteRateTimeoutOnLastWriteAfterServletReturnedDoesNotCompleteServletCallback(TransportType transportType) throws Exception
    {
        // Large enough to exceed network buffers and flow control windows,
        // so that the write is pending when the write rate timeout expires.
        int contentLength = 16 * 1024 * 1024;
        // The write must complete within 1 second.
        long minimumWriteRate = contentLength;

        // Aggregate the whole response, so that it is written
        // by HttpOutput.complete() after the servlet returns.
        httpConfig.setOutputBufferSize(2 * contentLength);
        httpConfig.setOutputAggregationSize(2 * contentLength);
        prepareServer(transportType, new HttpServlet()
        {
            @Override
            protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException
            {
                response.getOutputStream().write(new byte[contentLength]);
            }
        });

        AtomicBoolean callbackCompleted = new AtomicBoolean();
        AtomicInteger callbackCompletions = new AtomicInteger();
        AtomicReference<Throwable> callbackFailureRef = new AtomicReference<>();
        AtomicReference<Boolean> callbackCompletedBeforeRequestRef = new AtomicReference<>();
        CountDownLatch requestCompletedLatch = new CountDownLatch(1);
        // Records the completion of the callback owned by the ServletChannel.
        Handler.Wrapper callbackRecorder = new Handler.Wrapper(servletContextHandler)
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

        AtomicReference<Throwable> handlerFailureRef = new AtomicReference<>();
        // Records the completion of the callback given to MinimumDataRateHandler.
        server.setHandler(new Handler.Wrapper(new MinimumDataRateHandler(callbackRecorder, 0, minimumWriteRate))
        {
            @Override
            public boolean handle(Request request, Response response, Callback callback) throws Exception
            {
                return super.handle(request, response, new Callback.Nested(callback)
                {
                    @Override
                    public void failed(Throwable x)
                    {
                        handlerFailureRef.compareAndSet(null, x);
                        super.failed(x);
                    }
                });
            }
        });
        server.start();
        startClient(transportType);

        // Never read the response content, so the server write stalls.
        client.newRequest(newURI(transportType))
            .onResponseContentSource((response, contentSource) -> {})
            .send(result -> {});

        assertTrue(requestCompletedLatch.await(15, TimeUnit.SECONDS));

        // The ServletChannel completed its callback once, with the data rate
        // failure, before the request was completed, which recycles the ServletChannel.
        assertEquals(Boolean.TRUE, callbackCompletedBeforeRequestRef.get());
        assertEquals(1, callbackCompletions.get());
        assertThat(callbackFailureRef.get().getMessage(), containsString("write rate is too low"));
        // MinimumDataRateHandler did not complete the callback itself.
        assertSame(callbackFailureRef.get(), handlerFailureRef.get());
    }
}
