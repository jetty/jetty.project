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

package org.eclipse.jetty.websocket.core.client;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.HttpUpgrader;
import org.eclipse.jetty.client.Request;
import org.eclipse.jetty.client.Response;
import org.eclipse.jetty.client.Result;
import org.eclipse.jetty.http.HttpCookie;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpScheme;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.io.ByteBufferPool;
import org.eclipse.jetty.io.EndPoint;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.ExceptionUtil;
import org.eclipse.jetty.util.QuotedStringTokenizer;
import org.eclipse.jetty.util.StringUtil;
import org.eclipse.jetty.websocket.core.Behavior;
import org.eclipse.jetty.websocket.core.Configuration;
import org.eclipse.jetty.websocket.core.CoreSession;
import org.eclipse.jetty.websocket.core.ExtensionConfig;
import org.eclipse.jetty.websocket.core.ExtensionStack;
import org.eclipse.jetty.websocket.core.FrameHandler;
import org.eclipse.jetty.websocket.core.Negotiated;
import org.eclipse.jetty.websocket.core.WebSocketConnection;
import org.eclipse.jetty.websocket.core.WebSocketConstants;
import org.eclipse.jetty.websocket.core.WebSocketCoreSession;
import org.eclipse.jetty.websocket.core.client.internal.HttpUpgraderOverHTTP;
import org.eclipse.jetty.websocket.core.client.internal.HttpUpgraderOverHTTP2;
import org.eclipse.jetty.websocket.core.exception.UpgradeException;
import org.eclipse.jetty.websocket.core.exception.WebSocketException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public abstract class CoreClientUpgradeRequest implements Response.CompleteListener, HttpUpgrader.Factory
{

    public static CoreClientUpgradeRequest from(WebSocketCoreClient webSocketClient, URI requestURI, FrameHandler frameHandler)
    {
        return new CoreClientUpgradeRequest(webSocketClient, requestURI)
        {
            @Override
            public FrameHandler getFrameHandler()
            {
                return frameHandler;
            }
        };
    }

    private static final Logger LOG = LoggerFactory.getLogger(CoreClientUpgradeRequest.class);

    private final Request request;
    private final CompletableFuture<CoreSession> futureCoreSession;
    private final WebSocketCoreClient wsClient;
    private FrameHandler frameHandler;
    private final Configuration.ConfigurationCustomizer customizer = new Configuration.ConfigurationCustomizer();
    private final List<UpgradeListener> upgradeListeners = new ArrayList<>();
    private final AtomicBoolean notifyResponseListeners = new AtomicBoolean(false);
    private List<ExtensionConfig> requestedExtensions = new ArrayList<>();
    private boolean upgraded;

    public CoreClientUpgradeRequest(WebSocketCoreClient webSocketClient, URI requestURI)
    {
        // Validate websocket URI
        if (!requestURI.isAbsolute())
            throw new IllegalArgumentException("WebSocket URI must be absolute");

        if (StringUtil.isBlank(requestURI.getScheme()))
            throw new IllegalArgumentException("WebSocket URI must include a scheme");

        String scheme = requestURI.getScheme();
        if (!HttpScheme.WS.is(scheme) && !HttpScheme.WSS.is(scheme))
            throw new IllegalArgumentException("WebSocket URI scheme only supports [ws] and [wss], not [" + scheme + "]");

        if (requestURI.getHost() == null)
            throw new IllegalArgumentException("Invalid WebSocket URI: host not present");

        request = webSocketClient.getHttpClient().newRequest(requestURI);
        request.attribute(HttpUpgrader.Factory.class.getName(), this);
        wsClient = webSocketClient;
        futureCoreSession = new CompletableFuture<>();
        futureCoreSession.whenComplete((session, throwable) ->
        {
            if (throwable != null)
                request.abort(throwable);
        });
    }

    public String getMethod()
    {
        return request.getMethod();
    }

    public URI getURI()
    {
        return request.getURI();
    }

    public HttpVersion getVersion()
    {
        return request.getVersion();
    }

    public void setVersion(HttpVersion httpVersion)
    {
        request.version(httpVersion);
    }

    /**
     * @return the metadata this request has been tagged with
     * @see Request#getTag()
     */
    public Object getTag()
    {
        return request.getTag();
    }

    /**
     * <p>Tags this request with the given metadata tag.</p>

     * @param tag the metadata to tag the request with
     * @see Request#tag(Object)
     */
    public void tag(Object tag)
    {
        request.tag(tag);
    }

    public void listener(Request.Listener listener)
    {
        request.onRequestListener(listener);
    }

    public void headers(Consumer<HttpFields.Mutable> consumer)
    {
        request.headers(consumer);
    }

    public HttpFields getHeaders()
    {
        return request.getHeaders();
    }

    public List<HttpCookie> getCookies()
    {
        return request.getCookies();
    }

    public void timeout(long value, TimeUnit unit)
    {
        request.timeout(value, unit);
    }

    public void setConfiguration(Configuration.ConfigurationCustomizer config)
    {
        config.customize(customizer);
    }

    public void addListener(UpgradeListener listener)
    {
        upgradeListeners.add(listener);
    }

    public void addExtensions(ExtensionConfig... configs)
    {
        requestedExtensions.addAll(Arrays.asList(configs));
    }

    public void addExtensions(String... configs)
    {
        for (String config : configs)
        {
            requestedExtensions.add(ExtensionConfig.parse(config));
        }
    }

    public List<ExtensionConfig> getExtensions()
    {
        return requestedExtensions;
    }

    public void setExtensions(List<ExtensionConfig> configs)
    {
        requestedExtensions = configs;
    }

    public List<String> getSubProtocols()
    {
        return request.getHeaders().getCSV(HttpHeader.SEC_WEBSOCKET_SUBPROTOCOL, true);
    }

    public void setSubProtocols(String... protocols)
    {
        request.headers(headers ->
        {
            headers.remove(HttpHeader.SEC_WEBSOCKET_SUBPROTOCOL);
            for (String protocol : protocols)
            {
                headers.add(HttpHeader.SEC_WEBSOCKET_SUBPROTOCOL, protocol);
            }
        });
    }

    public void setSubProtocols(List<String> protocols)
    {
        request.headers(headers ->
        {
            headers.remove(HttpHeader.SEC_WEBSOCKET_SUBPROTOCOL);
            for (String protocol : protocols)
            {
                headers.add(HttpHeader.SEC_WEBSOCKET_SUBPROTOCOL, protocol);
            }
        });
    }

    public void send(Response.CompleteListener listener)
    {
        try
        {
            frameHandler = getFrameHandler();
            if (frameHandler == null)
                throw new IllegalArgumentException("FrameHandler could not be created");
        }
        catch (Throwable t)
        {
            throw new IllegalArgumentException("FrameHandler could not be created", t);
        }

        request.send(listener);
    }

    public CompletableFuture<CoreSession> sendAsync()
    {
        send(this);
        return futureCoreSession;
    }

    @Override
    public void onComplete(Result result)
    {
        if (LOG.isDebugEnabled())
            LOG.debug("onComplete() - {}", result);

        URI requestURI = result.getRequest().getURI();
        Request request = result.getRequest();
        Response response = result.getResponse();
        int status = response.getStatus();
        String responseLine = status + " " + response.getReason();
        boolean receivedResponse = status > 0;
        Throwable cause = result.getFailure();

        if (receivedResponse)
        {
            if (upgraded)
                return;

            // We have failed to upgrade but have received a response, notify the listeners.
            if (notifyResponseListeners.compareAndSet(false, true))
            {
                // Notify the listeners that we have received a response.
                Throwable listenerError = notifyUpgradeListeners((listener) -> listener.onHandshakeResponse(request, response));
                if (listenerError != null)
                {
                    if (LOG.isDebugEnabled())
                        LOG.debug("Failure while notifying handshake response listeners", listenerError);
                }
            }

            Throwable failure;
            if (cause != null)
                failure = cause instanceof IOException || cause instanceof UpgradeException ? cause : new UpgradeException(requestURI, status, cause.getMessage(), cause);
            else
                failure = new UpgradeException(requestURI, status, "Failed to upgrade to websocket: Unexpected HTTP Response Status Code: " + responseLine);
            handleException(failure);
        }
        else
        {
            if (LOG.isDebugEnabled())
            {
                if (result.getRequestFailure() != null)
                    LOG.debug("Failed to upgrade to websocket: request failure", result.getRequestFailure());
                if (result.getResponseFailure() != null)
                    LOG.debug("Failed to upgrade to websocket: response failure", result.getResponseFailure());
            }
            Throwable failure = cause instanceof IOException || cause instanceof UpgradeException ? cause : new UpgradeException(requestURI, cause);
            handleException(failure);
        }
    }

    protected void handleException(Throwable failure)
    {
        futureCoreSession.completeExceptionally(failure);
        if (frameHandler != null)
        {
            try
            {
                frameHandler.onError(failure, Callback.NOOP);
            }
            catch (Throwable t)
            {
                LOG.info("FrameHandler onError threw", t);
            }
        }
    }

    @Override
    public HttpUpgrader newHttpUpgrader(HttpVersion version)
    {
        if (version == HttpVersion.HTTP_1_1)
            return new HttpUpgraderOverHTTP(this);
        else if (version == HttpVersion.HTTP_2)
            return new HttpUpgraderOverHTTP2(this);
        else
            throw new UnsupportedOperationException("Unsupported HTTP version for upgrade: " + version);
    }

    /**
     * Allow for overridden customization of endpoint (such as special transport level properties: e.g. TCP keepAlive)
     */
    protected void customize(EndPoint endPoint)
    {
    }

    public abstract FrameHandler getFrameHandler();

    public void requestComplete()
    {
        // Add extensions header filtering out internal extensions and internal parameters.
        String extensionString = requestedExtensions.stream()
            .filter(ec -> !ec.getName().startsWith("@"))
            .map(ExtensionConfig::getParameterizedNameWithoutInternalParams)
            .collect(Collectors.joining(","));

        if (!StringUtil.isEmpty(extensionString))
            request.headers(headers -> headers.add(HttpHeader.SEC_WEBSOCKET_EXTENSIONS, extensionString));

        // Notify the listener which may change the headers directly.
        Throwable listenerError = notifyUpgradeListeners((listener) -> listener.onHandshakeRequest(request));
        if (listenerError != null)
        {
            request.abort(listenerError);
            return;
        }

        // Check if extensions were set in the headers from the upgrade listener.
        String extsAfterListener = String.join(",", request.getHeaders().getCSV(HttpHeader.SEC_WEBSOCKET_EXTENSIONS, true));
        if (!extensionString.equals(extsAfterListener))
        {
            // If extensions were set in both the ClientUpgradeRequest and UpgradeListener throw ISE.
            if (!requestedExtensions.isEmpty())
                request.abort(new IllegalStateException("Extensions set in both the ClientUpgradeRequest and UpgradeListener"));

            // Otherwise reparse the new set of requested extensions.
            requestedExtensions = ExtensionConfig.parseList(extsAfterListener);
        }
    }

    private Throwable notifyUpgradeListeners(Consumer<UpgradeListener> action)
    {
        Throwable multiException = null;
        for (UpgradeListener listener : upgradeListeners)
        {
            try
            {
                action.accept(listener);
            }
            catch (Throwable t)
            {
                LOG.info("Exception while invoking listener {}", listener, t);
                multiException = ExceptionUtil.combine(multiException, t);
            }
        }

        return multiException;
    }

    public void upgrade(Response response, EndPoint endPoint)
    {
        // Parse the Negotiated Extensions
        List<ExtensionConfig> negotiatedExtensions = new ArrayList<>();
        HttpField extField = response.getHeaders().getField(HttpHeader.SEC_WEBSOCKET_EXTENSIONS);
        if (extField != null)
        {
            String[] extValues = extField.getValues();
            if (extValues != null)
            {
                for (String extVal : extValues)
                {
                    for (Iterator<String> i = QuotedStringTokenizer.CSV.tokenize(extVal); i.hasNext();)
                    {
                        negotiatedExtensions.add(ExtensionConfig.parse(i.next()));
                    }
                }
            }
        }

        // Get list of negotiated extensions with internal extensions in the correct order.
        List<ExtensionConfig> negotiatedWithInternal = new ArrayList<>(requestedExtensions);
        for (Iterator<ExtensionConfig> iterator = negotiatedWithInternal.iterator(); iterator.hasNext();)
        {
            ExtensionConfig extConfig = iterator.next();

            // Always keep internal extensions.
            if (extConfig.isInternalExtension())
                continue;

            // If it was not negotiated by the server remove.
            long negExtsCount = negotiatedExtensions.stream().filter(ec -> extConfig.getName().equals(ec.getName())).count();
            if (negExtsCount < 1)
            {
                iterator.remove();
                continue;
            }

            // Remove if we have duplicates.
            long duplicateCount = negotiatedWithInternal.stream().filter(ec -> extConfig.getName().equals(ec.getName())).count();
            if (duplicateCount > 1)
                iterator.remove();
        }

        // Verify the Negotiated Extensions
        for (ExtensionConfig config : negotiatedExtensions)
        {
            if (config.getName().startsWith("@"))
                continue;

            boolean wasRequested = false;
            for (ExtensionConfig requestedConfig : requestedExtensions)
            {
                if (config.getName().equalsIgnoreCase(requestedConfig.getName()))
                {
                    wasRequested = true;
                    break;
                }
            }
            if (!wasRequested)
                throw new WebSocketException("Upgrade failed: Sec-WebSocket-Extensions contained extension not requested");

            long numExtsWithSameName = negotiatedExtensions.stream().filter(c -> config.getName().equalsIgnoreCase(c.getName())).count();
            if (numExtsWithSameName > 1)
                throw new WebSocketException("Upgrade failed: Sec-WebSocket-Extensions contained more than one extension of the same name");
        }

        // Use the parameters negotiated by the server, and the internal parameters from the request.
        negotiatedWithInternal.replaceAll(requestedConfig ->
        {
            for (ExtensionConfig config : negotiatedExtensions)
            {
                if (config.getName().equals(requestedConfig.getName()))
                {
                    // Copy the config because the parsed one may be a shared instance.
                    ExtensionConfig negotiatedConfig = new ExtensionConfig(config);
                    negotiatedConfig.removeInternalParameters();
                    for (Map.Entry<String, String> entry : requestedConfig.getInternalParameters())
                    {
                        negotiatedConfig.setParameter(entry.getKey(), entry.getValue());
                    }
                    return negotiatedConfig;
                }
            }
            return requestedConfig;
        });

        // Negotiate the extension stack
        ExtensionStack extensionStack = new ExtensionStack(wsClient.getWebSocketComponents(), Behavior.CLIENT);
        extensionStack.negotiate(requestedExtensions, negotiatedWithInternal);

        // Get the negotiated subprotocol
        String negotiatedSubProtocol = null;
        HttpField subProtocolField = response.getHeaders().getField(HttpHeader.SEC_WEBSOCKET_SUBPROTOCOL);
        if (subProtocolField != null)
        {
            String[] values = subProtocolField.getValues();
            if (values != null)
            {
                if (values.length > 1)
                    throw new WebSocketException("Upgrade failed: Too many WebSocket subprotocol's in response: " + Arrays.toString(values));
                else if (values.length == 1)
                    negotiatedSubProtocol = values[0];
            }
        }

        // Verify the negotiated subprotocol
        List<String> offeredSubProtocols = getSubProtocols();
        if (negotiatedSubProtocol != null && !offeredSubProtocols.contains(negotiatedSubProtocol))
            throw new WebSocketException("Upgrade failed: subprotocol [" + negotiatedSubProtocol + "] not found in offered subprotocols " + offeredSubProtocols);

        // We can upgrade
        customize(endPoint);

        String scheme = request.getScheme();
        Negotiated negotiated = new Negotiated(
            request.getURI(),
            negotiatedSubProtocol,
            HttpScheme.isSecure(scheme),
            extensionStack,
            WebSocketConstants.SPEC_VERSION_STRING);

        WebSocketCoreSession coreSession = new WebSocketCoreSession(frameHandler, Behavior.CLIENT, negotiated, wsClient.getWebSocketComponents());
        coreSession.setClassLoader(wsClient.getClassLoader());
        customizer.customize(coreSession);

        HttpClient httpClient = wsClient.getHttpClient();
        ByteBufferPool bufferPool = wsClient.getWebSocketComponents().getByteBufferPool();
        WebSocketConnection wsConnection = new WebSocketConnection(endPoint, httpClient.getExecutor(), httpClient.getScheduler(), bufferPool, coreSession);
        coreSession.setWebSocketConnection(wsConnection);
        wsClient.getEventListeners().forEach(wsConnection::addEventListener);

        if (!notifyResponseListeners.compareAndSet(false, true))
            throw new IllegalStateException("Already notified handshake response listeners");
        Throwable listenerError = notifyUpgradeListeners((listener) -> listener.onHandshakeResponse(request, response));
        if (listenerError != null)
            throw new WebSocketException("onHandshakeResponse error", listenerError);

        upgraded = true;

        // Now swap out the connection
        try
        {
            endPoint.upgrade(wsConnection);

            // Try to complete the future but if we could not, abort the CoreSession.
            if (!futureCoreSession.complete(coreSession))
            {
                futureCoreSession.exceptionally(t ->
                {
                    coreSession.processConnectionError(t, Callback.NOOP);
                    return null;
                });
            }
        }
        catch (Throwable t)
        {
            futureCoreSession.completeExceptionally(t);
        }
    }
}
