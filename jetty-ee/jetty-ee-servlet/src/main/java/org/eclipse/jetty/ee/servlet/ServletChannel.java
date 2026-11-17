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

package org.eclipse.jetty.ee.servlet;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpUpgradeHandler;
import org.eclipse.jetty.ee.servlet.ServletChannelState.Action;
import org.eclipse.jetty.ee.servlet.internal.JettyWebConnection;
import org.eclipse.jetty.ee.servlet.internal.UpgradedServletInputStream;
import org.eclipse.jetty.ee.servlet.internal.UpgradedServletOutputStream;
import org.eclipse.jetty.http.HttpException;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.http.HttpURI;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.io.Connection;
import org.eclipse.jetty.io.EndPoint;
import org.eclipse.jetty.io.QuietException;
import org.eclipse.jetty.security.AuthenticationState;
import org.eclipse.jetty.security.Authenticator;
import org.eclipse.jetty.security.Constraint;
import org.eclipse.jetty.security.IdentityService;
import org.eclipse.jetty.security.SecurityHandler;
import org.eclipse.jetty.security.ServerAuthException;
import org.eclipse.jetty.security.ServletAuthenticator;
import org.eclipse.jetty.server.ConnectionMetaData;
import org.eclipse.jetty.server.CustomRequestLog;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.handler.ContextHandler;
import org.eclipse.jetty.server.handler.ContextRequest;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.ExceptionUtil;
import org.eclipse.jetty.util.HostPort;
import org.eclipse.jetty.util.StringUtil;
import org.eclipse.jetty.util.TypeUtil;
import org.eclipse.jetty.util.URIUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.eclipse.jetty.util.thread.Invocable.InvocationType.NON_BLOCKING;

/**
 * The ServletChannel contains the state and behaviors associated with the Servlet API
 * lifecycle for a single request/response cycle. Specifically it uses
 * {@link ServletChannelState} to coordinate the states of dispatch state, input and
 * output according to the servlet specification.  The combined state so obtained
 * is reflected in the behaviour of the contained {@link HttpInput} implementation of
 * {@link jakarta.servlet.ServletInputStream}.
 * <p>
 * This class is reusable over multiple requests for the same {@link ServletContextHandler}
 * and is {@link #recycle(Throwable) recycled} after each use before being
 * {@link #associate(ServletContextRequest) associated} with a new {@link ServletContextRequest}
 * and then {@link #associate(Request, Response, Callback) associated} with possibly wrapped
 * request, response and callback.
 * </p>
 * @see ServletChannelState
 * @see HttpInput
 */
public class ServletChannel
{
    private static final Logger LOG = LoggerFactory.getLogger(ServletChannel.class);

    private final ServletChannelState _state;
    private final ServletContextHandler.ServletScopedContext _context;
    private final ServletContextHandler.ServletContextApi _servletContextApi;
    private final ConnectionMetaData _connectionMetaData;
    private final AtomicLong _requests = new AtomicLong();
    final HttpInput _httpInput;
    private final HttpOutput _httpOutput;
    private ServletContextRequest _servletContextRequest;
    private Request _request;
    private Response _response;
    private Callback _callback;
    private boolean _completeAttempted;
    private HttpUpgradeHandler _upgradeHandler;
    private ServletAuthenticator _secureResponseAuthenticator;
    private Constraint _constraint;
    private boolean _mustValidate;

    public ServletChannel(ServletContextHandler servletContextHandler, Request request)
    {
        this(servletContextHandler, request.getConnectionMetaData());
    }

    public ServletChannel(ServletContextHandler servletContextHandler, ConnectionMetaData connectionMetaData)
    {
        _context = servletContextHandler.getContext();
        _servletContextApi = _context.getServletContext();
        _connectionMetaData = connectionMetaData;
        _state = new ServletChannelState(this);
        _httpInput = new HttpInput(this);
        _httpOutput = new HttpOutput(this);
    }

    public ConnectionMetaData getConnectionMetaData()
    {
        return _connectionMetaData;
    }

    public Callback getCallback()
    {
        return _callback;
    }

    /**
     * Associate this channel with a specific request.
     * This method is called by the {@link ServletContextHandler} when a core {@link Request} is accepted and associated with
     * a servlet mapping. The association remains functional until {@link #recycle(Throwable)} is called,
     * and it remains readable until a call to {@link #recycle(Throwable)} or a subsequent call to {@code associate}.
     * @param servletContextRequest The servlet context request to associate
     * @see #recycle(Throwable)
     */
    public void associate(ServletContextRequest servletContextRequest)
    {
        _httpInput.reopen();
        _request = _servletContextRequest = servletContextRequest;
        _response = _servletContextRequest.getServletContextResponse();

        if (LOG.isDebugEnabled())
            LOG.debug("associate {} -> {} : {}",
                this,
                _servletContextRequest,
                _state);
    }

    /**
     * Associate this channel with possibly wrapped values for
     * {@link #getRequest()}, {@link #getResponse()} and {@link #getCallback()}.
     * This is called by the {@link ServletHandler} immediately before calling {@link #handle()} on the
     * initial dispatch.  This allows for handlers between the {@link ServletContextHandler} and the
     * {@link ServletHandler} to wrap the instances.
     * @param request The request, which may have been wrapped
     *                after #{@link ServletContextHandler#wrapRequest(Request, Response)}
     * @param response The response, which may have been wrapped
     *                 after #{@link ServletContextHandler#wrapResponse(ContextRequest, Response)}
     * @param callback The context, which may have been wrapped
     *                 after {@link ServletContextHandler#handle(Request, Response, Callback)}
     */
    public void associate(Request request, Response response, Callback callback)
    {
        if (_callback != null)
            throw new IllegalStateException();

        if (request != _request && Request.asInContext(request, ServletContextRequest.class) != _servletContextRequest)
            throw new IllegalStateException();
        _request = request;
        _response = response;
        _callback = callback;
        _state.openOutput();

        if (LOG.isDebugEnabled())
            LOG.debug("associate {} -> {},{},{}",
                this,
                _request,
                _response,
                _callback);
    }

    public ServletContextHandler.ServletScopedContext getContext()
    {
        return _context;
    }

    public ServletContextHandler getServletContextHandler()
    {
        return _context.getContextHandler();
    }

    public ServletContextHandler.ServletContextApi getServletContextApi()
    {
        return _servletContextApi;
    }

    public HttpOutput getHttpOutput()
    {
        return _httpOutput;
    }

    public HttpInput getHttpInput()
    {
        return _httpInput;
    }

    public boolean isAborted()
    {
        return _state.isAborted();
    }

    public boolean isSendError()
    {
        return _state.isSendError();
    }

    /**
     * Format the address or host returned from Request methods
     *
     * @param addr The address or host
     * @return Default implementation returns {@link HostPort#normalizeHost(String)}
     */
    protected String formatAddrOrHost(String addr)
    {
        return HostPort.normalizeHost(addr);
    }

    public ServletChannelState getServletRequestState()
    {
        return _state;
    }

    private long getBytesWritten()
    {
        // This returns the bytes written to the network,
        // which may be different from those written by the
        // application as they might have been compressed.
        return Response.getContentBytesWritten(getServletContextResponse());
    }

    /**
     * Get the idle timeout.
     * <p>This is implemented as a call to {@link EndPoint#getIdleTimeout()}, but may be
     * overridden by channels that have timeouts different from their connections.
     *
     * @return the idle timeout (in milliseconds)
     */
    public long getIdleTimeout()
    {
        return _connectionMetaData.getConnection().getEndPoint().getIdleTimeout();
    }

    /**
     * Set the idle timeout.
     * <p>This is implemented as a call to {@link EndPoint#setIdleTimeout(long)}, but may be
     * overridden by channels that have timeouts different from their connections.
     *
     * @param timeoutMs the idle timeout in milliseconds
     */
    public void setIdleTimeout(long timeoutMs)
    {
        _connectionMetaData.getConnection().getEndPoint().setIdleTimeout(timeoutMs);
    }

    public HttpConfiguration getHttpConfiguration()
    {
        return _connectionMetaData.getHttpConfiguration();
    }

    public Server getServer()
    {
        return _context.getContextHandler().getServer();
    }

    /**
     * @return The {@link ServletContextRequest} as wrapped by the {@link ServletContextHandler}.
     * @see #getRequest()
     */
    public ServletContextRequest getServletContextRequest()
    {
        return _servletContextRequest;
    }

    /**
     * @return The core {@link Request} associated with the request. This may differ from {@link #getServletContextRequest()}
     *         if the request was wrapped by another handler after the {@link ServletContextHandler} and passed
     *         to {@link ServletChannel#associate(Request, Response, Callback)}.
     * @see #getServletContextRequest()
     * @see #associate(Request, Response, Callback)
     */
    public Request getRequest()
    {
        return _request;
    }

    /**
     * @return The ServetContextResponse as wrapped by the {@link ServletContextHandler}.
     * @see #getResponse()
     */
    public ServletContextResponse getServletContextResponse()
    {
        ServletContextRequest request = _servletContextRequest;
        if (_servletContextRequest == null)
            throw new IllegalStateException("Request/Response does not exist (likely recycled)");
        return request.getServletContextResponse();
    }

    /**
     * @return The core {@link Response} associated with the API response.
     *         This may differ from {@link #getServletContextResponse()} if the response was wrapped by another handler
     *         after the {@link ServletContextHandler} and passed to {@link ServletChannel#associate(Request, Response, Callback)}.
     * @see #getServletContextResponse()
     * @see #associate(Request, Response, Callback)
     */
    public Response getResponse()
    {
        if (_response == null)
            throw new IllegalStateException("Response does not exist (likely recycled)");
        return _response;
    }

    public Connection getConnection()
    {
        return _connectionMetaData.getConnection();
    }

    public EndPoint getEndPoint()
    {
        return getConnection().getEndPoint();
    }

    /**
     * <p>Return the local name of the connected channel.</p>
     *
     * <p>
     * This is the host name after the connector is bound and the connection is accepted.
     * </p>
     * <p>
     * Value can be overridden by {@link HttpConfiguration#setLocalAddress(SocketAddress)}.
     * </p>
     * <p>
     * Note: some connectors are not based on IP networking, and default behavior here will
     * result in a null return.  Use {@link HttpConfiguration#setLocalAddress(SocketAddress)}
     * to set the value to an acceptable host name.
     * </p>
     *
     * @return the local name, or null
     */
    public String getLocalName()
    {
        InetSocketAddress local = getLocalAddress();
        if (local != null)
            return Request.getHostName(local);
        return null;
    }

    /**
     * <p>Return the Local Port of the connected channel.</p>
     *
     * <p>
     * This is the port the connector is bound to and is accepting connections on.
     * </p>
     * <p>
     * Value can be overridden by {@link HttpConfiguration#setLocalAddress(SocketAddress)}.
     * </p>
     * <p>
     * Note: some connectors are not based on IP networking, and default behavior here will
     * result in a value of 0 returned.  Use {@link HttpConfiguration#setLocalAddress(SocketAddress)}
     * to set the value to an acceptable port.
     * </p>
     *
     * @return the local port, or 0 if unspecified
     */
    public int getLocalPort()
    {
        InetSocketAddress local = getLocalAddress();
        return local == null ? 0 : local.getPort();
    }

    public InetSocketAddress getLocalAddress()
    {
        return getRequest().getConnectionMetaData().getLocalSocketAddress() instanceof InetSocketAddress inetSocketAddress
            ? inetSocketAddress : null;
    }

    public InetSocketAddress getRemoteAddress()
    {
        return getRequest().getConnectionMetaData().getRemoteSocketAddress() instanceof InetSocketAddress inetSocketAddress
            ? inetSocketAddress : null;
    }

    /**
     * Get return the HttpConfiguration server authority override.
     * @return return the HttpConfiguration server authority override
     */
    public HostPort getServerAuthority()
    {
        HttpConfiguration httpConfiguration = getHttpConfiguration();
        if (httpConfiguration != null)
            return httpConfiguration.getServerAuthority();

        return null;
    }

    /**
     * Prepare to be reused.
     * @param x Any completion exception, or null for successful completion.
     * @see #associate(ServletContextRequest)
     */
    void recycle(Throwable x)
    {
        // _httpInput must be recycled before _state.
        _httpInput.recycle();
        _httpOutput.recycle();
        _state.recycle();
        _servletContextRequest = null;
        _request = null;
        _response = null;
        _callback = null;
        _completeAttempted = false;
        _secureResponseAuthenticator = null;
        _constraint = null;
        _mustValidate = false;
    }

    /**
     * Handle the servlet request. This is called on the initial dispatch and then again on any asynchronous events.
     */
    public void handle()
    {
        if (LOG.isDebugEnabled())
            LOG.debug("handle {} {} ", _servletContextRequest.getHttpURI(), this);

        Action action = _state.handling();

        // Loop here to handle async request redispatches.
        // The loop is controlled by the call to async.unhandle in the
        // finally block below.  Unhandle will return false only if an async dispatch has
        // already happened when unhandle is called.
        loop:
        while (!getServer().isStopped())
        {
            try
            {
                if (LOG.isDebugEnabled())
                    LOG.debug("action {} {}", action, this);

                switch (action)
                {
                    case TERMINATED:
                        onCompleted();
                        break loop;

                    case WAIT:
                        // break loop without calling unhandle
                        break loop;

                    case SECURITY_CHECK:
                    {
                        securityCheckAndDispatch();
                        break;
                    }

                    case DISPATCH:
                    {
                        reopen();
                        dispatch();
                        break;
                    }

                    case ASYNC_DISPATCH:
                    {
                        reopen();
                        dispatchAsync();
                        break;
                    }

                    case ASYNC_TIMEOUT:
                        _state.onTimeout();
                        break;

                    case SEND_ERROR:
                    {
                        Object errorException = _servletContextRequest.getAttribute((RequestDispatcher.ERROR_EXCEPTION));
                        Throwable cause = errorException instanceof Throwable throwable ? throwable : null;
                        try
                        {
                            // Get ready to send an error response
                            getServletContextResponse().resetContent();

                            // the following is needed as you cannot trust the response code and reason
                            // as those could have been modified after calling sendError
                            Integer code = (Integer)_servletContextRequest.getAttribute(org.eclipse.jetty.server.handler.ErrorHandler.ERROR_STATUS);
                            if (code == null)
                                code = HttpStatus.INTERNAL_SERVER_ERROR_500;
                            getServletContextResponse().setStatus(code);

                            // The handling of the original dispatch failed, and we are now going to either generate
                            // and error response ourselves or dispatch for an error page.  If there is content left over
                            // from the failed dispatch, then we try to consume it here. If we fail, the connection may be
                            // made non-persistent. This can't be deferred to COMPLETE as the response will be committed
                            // by then.
                            _httpInput.consumeAvailable();

                            ContextHandler.ScopedContext context = (ContextHandler.ScopedContext)_servletContextRequest.getAttribute(org.eclipse.jetty.server.handler.ErrorHandler.ERROR_CONTEXT);
                            Request.Handler errorHandler = ErrorHandler.getErrorHandler(getServer(), context == null ? null : context.getContextHandler());

                            // If we can't have a body or have no ErrorHandler, then create a minimal error response.
                            if (HttpStatus.hasNoBody(getServletContextResponse().getStatus()) || errorHandler == null)
                            {
                                sendErrorResponseAndComplete();
                            }
                            else
                            {
                                // The servlet ErrorHandler secures the response it generates itself, and one written by an error page
                                // is secured at COMPLETE. The channel cannot see into any other handler, so it secures before calling one.
                                if (!(errorHandler instanceof ErrorHandler) && !secureResponseOrAbort())
                                    break;

                                // We do not notify ServletRequestListener on this dispatch because it might not
                                // be dispatched to an error page, so we delegate this responsibility to the ErrorHandler.
                                reopen();
                                _state.errorHandling();

                                // TODO We currently directly call the errorHandler here, but this is not correct in the case of async errors,
                                //      because since a failure has already occurred, the errorHandler is unable to write a response.
                                //      Instead, we should fail the callback, so that it calls Response.writeError(...) with an ErrorResponse
                                //      that ignores existing failures.   However, the error handler needs to be able to call servlet pages,
                                //      so it will need to do a new call to associate(req,res,callback) or similar, to make the servlet request and
                                //      response wrap the error request and response.  Have to think about what callback is passed.
                                errorHandler.handle(getServletContextRequest(), getServletContextResponse(), Callback.from(() -> _state.errorHandlingComplete(null), _state::errorHandlingComplete));
                            }
                        }
                        catch (Throwable x)
                        {
                            if (cause == null)
                                cause = x;
                            else
                                ExceptionUtil.addSuppressedIfNotAssociated(cause, x);
                            if (LOG.isDebugEnabled())
                                LOG.debug("Could not perform error handling, aborting", cause);

                            try
                            {
                                if (_state.isResponseCommitted())
                                {
                                    // Perform the same behavior as when the callback is failed.
                                    _state.errorHandlingComplete(cause);
                                }
                                else
                                {
                                    getServletContextResponse().resetContent();
                                    sendErrorResponseAndComplete();
                                }
                            }
                            catch (Throwable t)
                            {
                                ExceptionUtil.addSuppressedIfNotAssociated(t, cause);
                                abort(t);
                            }
                        }
                        finally
                        {
                            // clean up the context that was set in Response.sendError
                            _servletContextRequest.removeAttribute(ErrorHandler.ERROR_CONTEXT);
                        }
                        break;
                    }

                    case ASYNC_ERROR:
                    {
                        throw _state.getAsyncContextEvent().getThrowable();
                    }

                    case READ_CALLBACK:
                    {
                        _context.run(_servletContextRequest.getHttpInput()::readCallback);
                        break;
                    }

                    case WRITE_CALLBACK:
                    {
                        _context.run(_servletContextRequest.getHttpOutput()::writeCallback);
                        break;
                    }

                    case UPGRADE:
                    {
                        doUpgrade(_upgradeHandler);
                        break;
                    }

                    case COMPLETE:
                    {
                        if (_upgradeHandler != null)
                        {
                            AsyncContextEvent asyncContextEvent = _state.getAsyncContextEvent();
                            asyncContextEvent.getAsyncContext().complete();
                            _upgradeHandler.destroy();
                        }

                        ServletContextResponse response = getServletContextResponse();
                        if (!response.isCommitted())
                        {
                            // Indicate Connection:close if we can't consume all.
                            if (response.getStatus() >= 200)
                                _servletContextRequest.consumeAvailable();
                        }

                        // RFC 7230, section 3.3.  We do this here so that a servlet error page can be sent.
                        if (!_servletContextRequest.isHead() && response.getStatus() != HttpStatus.NOT_MODIFIED_304)
                        {
                            // Compare the bytes written by the application, even if
                            // they might be compressed (or changed) by child Handlers.
                            if (getHttpOutput().isContentIncomplete())
                            {
                                String message = "Insufficient content written %d < %d".formatted(getHttpOutput().getWritten(), getHttpOutput().getApplicationContentLength());
                                if (isCommitted() || _completeAttempted)
                                    abort(new IOException(message));
                                else
                                    getServletContextResponse().getServletApiResponse().sendError(HttpStatus.INTERNAL_SERVER_ERROR_500, message);
                                break;
                            }
                        }

                        if (!secureResponseOrAbort())
                            break;

                        _completeAttempted = true;

                        // Set a close callback on the HttpOutput to make it an async callback
                        response.completeOutput(Callback.from(NON_BLOCKING, () -> _state.completed(null), _state::completed));
                        break;
                    }

                    default:
                        throw new IllegalStateException(this.toString());
                }
            }
            catch (Throwable failure)
            {
                if ("org.eclipse.jetty.continuation.ContinuationThrowable".equals(failure.getClass().getName()))
                {
                    if (LOG.isTraceEnabled())
                        LOG.trace("IGNORED", failure);
                }
                else
                    handleException(failure);
            }

            action = _state.unhandle();
        }

        if (LOG.isDebugEnabled())
            LOG.debug("!handle {} {}", action, this);
    }

    public void upgrade(HttpUpgradeHandler upgradeHandler)
    {
        _upgradeHandler = upgradeHandler;
        _state.upgrade();
    }

    private void doUpgrade(HttpUpgradeHandler upgradeHandler) throws IOException
    {
        Response response = _servletContextRequest.getServletContextResponse();
        if (response.getStatus() != HttpStatus.SWITCHING_PROTOCOLS_101)
            throw new IllegalStateException("Response status should be 101");
        if (response.getHeaders().get("Upgrade") == null)
            throw new IllegalStateException("Missing Upgrade header");
        if (!"Upgrade".equalsIgnoreCase(response.getHeaders().get("Connection")))
            throw new IllegalStateException("Invalid Connection header");
        if (response.isCommitted())
            throw new IllegalStateException("Cannot upgrade committed response");
        if (getConnectionMetaData().getHttpVersion() != HttpVersion.HTTP_1_1)
            throw new IllegalStateException("Only requests over HTTP/1.1 can be upgraded");

        UpgradedServletOutputStream out = new UpgradedServletOutputStream(_httpOutput);
        UpgradedServletInputStream in = new UpgradedServletInputStream(_httpInput);

        AsyncContext asyncContext = _servletContextRequest.getServletApiRequest().forceStartAsync();
        CompletableFuture.allOf(in.getCompletableFuture(), out.getCompletableFuture())
            .whenComplete((result, failure) -> asyncContext.complete());

        Connection connection = _servletContextRequest.getConnectionMetaData().getConnection();
        if (connection instanceof Connection.Tunnel upgradeableConnection)
        {
            out.flush(); // commit the 101 response
            upgradeableConnection.startTunnel();
        }
        else
        {
            LOG.warn("Unexpected connection type {}", connection);
            throw new IllegalStateException();
        }

        upgradeHandler.init(new JettyWebConnection(in, out));
    }

    private void securityCheckAndDispatch() throws Exception
    {
        reopen();
        ServletContextHandler servletContextHandler = getServletContextHandler();
        ServletContextRequest servletContextRequest = getServletContextRequest();
        HttpServletRequest httpServletRequest = servletContextRequest.getHttpServletRequest();
        try
        {
            // The request listeners run before the check, so an Authenticator sees the same request scope a servlet does.
            servletContextHandler.requestInitialized(servletContextRequest, httpServletRequest);
            if (!securityCheck())
                return;
            // An error delayed from before the servlet layer is answered now the check has run, rather than dispatched.
            if (_state.sendPendingError())
                return;
            try (IdentityService.Association ignored = associateIdentity())
            {
                dispatchServlet();
            }
        }
        finally
        {
            servletContextHandler.requestDestroyed(servletContextRequest, httpServletRequest);
        }
    }

    /**
     * <p>Associate the identity this request authenticated as with the current thread, as the
     * {@link SecurityHandler} does for a request it authenticates itself.</p>
     *
     * @return the association to close when the dispatch returns, or null if there is none.
     */
    private IdentityService.Association associateIdentity()
    {
        if (!(AuthenticationState.getAuthenticationState(_servletContextRequest) instanceof AuthenticationState.Succeeded succeeded))
            return null;
        SecurityHandler securityHandler = getServletContextHandler().getSecurityHandler();
        IdentityService identityService = securityHandler == null ? null : securityHandler.getIdentityService();
        return identityService == null ? null : identityService.associate(succeeded.getUserIdentity(), null);
    }

    /**
     * <p>Take the decision a {@link SecurityHandler} left for the servlet layer, which it passes in
     * request attributes, before the request is handled.</p>
     * <p>The attributes are taken whether or not the check is then made, so that nothing the
     * request goes on to reach, such as an error page, can see them.</p>
     *
     * @return true if the request must have its security checked before it is dispatched.
     */
    boolean takeSecurityCheck()
    {
        if (!getServletContextHandler().validatesRequests())
            return false;

        _constraint = (Constraint)_servletContextRequest.removeAttribute(ServletAuthenticator.CONSTRAINT_KEY);
        _mustValidate = Boolean.TRUE.equals(_servletContextRequest.removeAttribute(ServletAuthenticator.MUST_VALIDATE_KEY));
        return _constraint != null;
    }

    /**
     * <p>Authenticate and authorize the request on behalf of the {@link SecurityHandler}, which runs
     * before this channel is handling the request and so cannot call a {@link ServletAuthenticator}
     * itself.</p>
     *
     * @return true if the request should be dispatched to the servlet.
     */
    private boolean securityCheck() throws ServerAuthException
    {
        SecurityHandler securityHandler = getServletContextHandler().getSecurityHandler();
        Authenticator authenticator = securityHandler == null ? null : securityHandler.getAuthenticator();
        // The check is only scheduled for a context whose own SecurityHandler asked for it as it started, so this is an Authenticator replaced after that.
        if (!(authenticator instanceof ServletAuthenticator servletAuthenticator))
            throw new IllegalStateException("No ServletAuthenticator on the SecurityHandler of " + getServletContextHandler());

        _secureResponseAuthenticator = servletAuthenticator;

        AuthenticationState state = servletAuthenticator
            .validateServletRequest(_servletContextRequest, getServletContextResponse(), _mustValidate);

        if (LOG.isDebugEnabled())
            LOG.debug("securityCheck mustValidate={} state={} {}", _mustValidate, state, this);

        if (state instanceof AuthenticationState.ResponseSent)
            return false;

        // A SecurityHandler serves a request as another URI by wrapping it, which cannot be done once the servlet layer has built the request it will dispatch.
        if (state instanceof AuthenticationState.ServeAs)
            throw new ServerAuthException("ServeAs is not supported by " + servletAuthenticator);

        // Not collapsed into isAuthorized(_constraint, state): the SecurityHandler passes the raw constraint but derives mustValidate from the authorization
        // it normalised, so a raw ALLOWED or INHERIT can arrive with mustValidate set, where isAuthorized would allow it; the difference only ever fails closed.
        if (state != null)
        {
            // The authentication results must be established before authorization is decided, so a forbidden request still reports the caller it authenticated as.
            AuthenticationState.setAuthenticationState(_servletContextRequest, state);

            if (_mustValidate && !securityHandler.isAuthorized(_constraint, state))
            {
                sendSecurityError(HttpStatus.FORBIDDEN_403);
                return false;
            }

            return true;
        }

        // Not authenticated, so an optional request proceeds with the deferred state already set.
        if (_mustValidate)
        {
            sendSecurityError(HttpStatus.FORBIDDEN_403);
            return false;
        }

        return true;
    }

    /**
     * <p>Let the {@link ServletAuthenticator} that validated this request act on the response, at
     * most once, before it is sent, whether the request was handled synchronously or
     * asynchronously.</p>
     * <p>A response that cannot be secured is aborted, which replaces one not yet sent with an
     * error and fails one already sent.</p>
     *
     * @return true if the response was secured, false if the request was aborted instead
     */
    boolean secureResponseOrAbort()
    {
        try
        {
            if (_secureResponseAuthenticator != null)
            {
                // Taken before the call, so that a module that throws or a second attempt cannot secure the response twice.
                ServletAuthenticator authenticator = _secureResponseAuthenticator;
                _secureResponseAuthenticator = null;
                authenticator.secureResponse(_servletContextRequest, getServletContextResponse());
            }
            return true;
        }
        catch (Throwable x)
        {
            // A committed response can only be aborted, so this is the only report that what the client received was not secured.
            if (getServletContextResponse().isCommitted())
                LOG.warn("Could not secure the committed response of {}", _servletContextRequest.getServletApiRequest().getRequestURI(), x);
            abort(x);
            return false;
        }
    }

    /**
     * Send an error for a failed security check, unless the {@link Authenticator} has already dealt
     * with the response itself.
     */
    private void sendSecurityError(int status)
    {
        if (_state.isSendError() || getServletContextResponse().isCommitted())
            return;
        _state.sendError(status, null);
    }

    private void reopen()
    {
        _servletContextRequest.getServletContextResponse().getHttpOutput().reopen();
        getHttpOutput().reopen();
    }

    /**
     * <p>Sends an error 500, performing a special logic to detect whether the request is suspended,
     * to avoid concurrent writes from the application.</p>
     * <p>It may happen that the application suspends, and then throws an exception, while an application
     * spawned thread writes the response content; in such case, we attempt to commit the error directly
     * bypassing the {@link ErrorHandler} mechanisms and the response OutputStream.</p>
     *
     * @param failure the Throwable that caused the problem
     */
    protected void handleException(Throwable failure)
    {
        // Where the resource throws to the container, a418 says the runtime should complete the request without calling secureResponse, and this follows that SHOULD.
        _secureResponseAuthenticator = null;

        // Unwrap wrapping Jetty and Servlet exceptions.
        Throwable quiet = unwrap(failure, QuietException.class);
        Throwable noStack = unwrap(failure, HttpException.class, IOException.class, TimeoutException.class);

        if (quiet != null || !getServer().isRunning())
        {
            if (LOG.isDebugEnabled())
                LOG.debug(_servletContextRequest.getServletApiRequest().getRequestURI(), failure);
        }
        else if (noStack != null)
        {
            // No stack trace unless there is debug turned on
            if (LOG.isDebugEnabled())
                LOG.warn("handleException {}", _servletContextRequest.getServletApiRequest().getRequestURI(), failure);
            else
                LOG.warn("handleException {} {}", _servletContextRequest.getServletApiRequest().getRequestURI(), noStack.toString());
        }
        else
        {
            ServletContextRequest request = _servletContextRequest;
            LOG.warn(request == null ? "unknown request" : request.getServletApiRequest().getRequestURI(), failure);
        }

        try
        {
            boolean abort = _state.onError(failure);
            if (abort || _completeAttempted)
                abort(failure);
        }
        catch (Throwable x)
        {
            abort(failure);
        }
    }

    /**
     * Unwrap failure causes to find target class
     *
     * @param failure The throwable to have its causes unwrapped
     * @param targets Exception classes that we should not unwrap
     * @return A target throwable or null
     */
    protected Throwable unwrap(Throwable failure, Class<?>... targets)
    {
        while (failure != null)
        {
            for (Class<?> x : targets)
            {
                if (x.isInstance(failure))
                    return failure;
            }
            failure = failure.getCause();
        }
        return null;
    }

    public void sendErrorResponseAndComplete()
    {
        try
        {
            if (!secureResponseOrAbort())
            {
                _state.completed(null);
                return;
            }
            _state.completing();
            // _state::completed may invoke async listeners, but assume non-blocking.
            Callback callback = Callback.from(NON_BLOCKING, () -> _state.completed(null), _state::completed);
            getServletContextResponse().write(true, getServletContextResponse().getHttpOutput().getByteBuffer(), callback);
        }
        catch (Throwable x)
        {
            abort(x);
            _state.completed(x);
        }
    }

    @Override
    public String toString()
    {
        if (_servletContextRequest == null)
        {
            return String.format("%s@%x{null}",
                TypeUtil.toShortName(getClass()),
                hashCode());
        }

        long timeStamp = Request.getTimeStamp(_servletContextRequest);
        return String.format("%s@%x{s=%s,r=%s,c=%b/%b,a=%s,uri=%s,age=%d}",
            TypeUtil.toShortName(getClass()),
            hashCode(),
            _state,
            _requests,
            isRequestCompleted(),
            isResponseCompleted(),
            _state.getState(),
            _servletContextRequest.getHttpURI(),
            timeStamp == 0 ? 0 : System.currentTimeMillis() - timeStamp);
    }

    void onTrailers(HttpFields trailers)
    {
        _servletContextRequest.setTrailers(trailers);
    }

    /**
     * @see #abort(Throwable)
     */
    public void onCompleted()
    {
        ServletApiRequest apiRequest = _servletContextRequest.getServletApiRequest();
        if (LOG.isDebugEnabled())
            LOG.debug("onCompleted for {} written app={} net={}", apiRequest.getRequestURI(), getHttpOutput().getWritten(), getBytesWritten());

        // Notify the async listeners if completed() did not, i.e. when the request was aborted.
        _state.completeEventIfNeeded();

        if (CustomRequestLog.isLogDetailRequired(getServer()))
        {
            CustomRequestLog.LogDetail logDetail = new CustomRequestLog.LogDetail(
                _servletContextRequest.getServletName(),
                apiRequest.getServletContext().getRealPath(Request.getPathInContext(_servletContextRequest)));
            _servletContextRequest.setAttribute(CustomRequestLog.LOG_DETAIL, logDetail);
        }

        // Callback is completed only here.
        Callback callback = _callback;
        Throwable failure = _state.completeResponse();
        if (failure == null)
            callback.succeeded();
        else
            callback.failed(failure);
    }

    public boolean isCommitted()
    {
        return _state.isResponseCommitted();
    }

    /**
     * @return True if the request lifecycle is completed
     */
    public boolean isRequestCompleted()
    {
        return _state.isCompleted();
    }

    /**
     * @return True if the response is completely written.
     */
    public boolean isResponseCompleted()
    {
        return _state.isResponseCompleted();
    }

    protected void execute(Runnable task)
    {
        _context.execute(task);
    }

    protected void execute(Runnable task, Request request)
    {
        _context.execute(task, request);
    }

    /**
     * If a write or similar operation to this channel fails,
     * then this method should be called.
     *
     * @param failure the failure that caused the abort.
     * @see #onCompleted()
     */
    public void abort(Throwable failure)
    {
        // Callback will be failed in onCompleted().
        _state.abort(failure);
    }

    private void dispatch() throws Exception
    {
        ServletContextHandler servletContextHandler = getServletContextHandler();
        ServletContextRequest servletContextRequest = getServletContextRequest();
        HttpServletRequest httpServletRequest = servletContextRequest.getHttpServletRequest();
        try
        {
            servletContextHandler.requestInitialized(servletContextRequest, httpServletRequest);
            dispatchServlet();
        }
        finally
        {
            servletContextHandler.requestDestroyed(servletContextRequest, httpServletRequest);
        }
    }

    private void dispatchServlet() throws Exception
    {
        ServletContextRequest servletContextRequest = getServletContextRequest();
        HttpServletRequest httpServletRequest = servletContextRequest.getHttpServletRequest();
        HttpServletResponse httpServletResponse = servletContextRequest.getHttpServletResponse();
        ServletHandler servletHandler = getServletContextHandler().getServletHandler();
        ServletHandler.MappedServlet mappedServlet = servletContextRequest.getMatchedResource().getResource();
        mappedServlet.handle(servletHandler, Request.getPathInContext(servletContextRequest), httpServletRequest, httpServletResponse);
    }

    /**
     * An AsyncContext dispatch method was called. We may need to dispatch to
     * a different context.
     * @throws Exception
     */
    public void dispatchAsync() throws Exception
    {
        ServletContextHandler targetContextHandler = getServletContextHandler();
        ServletContextRequest servletContextRequest = getServletContextRequest();
        HttpServletRequest httpServletRequest = servletContextRequest.getHttpServletRequest();
        try
        {
            AsyncContextEvent asyncContextEvent = _state.getAsyncContextEvent();
            String dispatchString = asyncContextEvent.getDispatchPath();

            if (asyncContextEvent.getDispatchContext() instanceof CrossContextServletContext crossContextServletContext)
            {
                dispatchCrossContextAsync(crossContextServletContext);
            }
            else if (asyncContextEvent.getDispatchContext() == null)
            {
                //the user dispatched to the current context
                targetContextHandler.requestInitialized(servletContextRequest, httpServletRequest);

                String pathInContext;
                HttpURI uri;

                if (dispatchString != null)
                {
                    //dispatch to different path in current context
                    String contextPath = _context.getContextPath();
                    HttpURI.Immutable dispatchUri = HttpURI.from(dispatchString);
                    pathInContext = URIUtil.canonicalPath(dispatchUri.getPath());
                    uri = HttpURI.build(servletContextRequest.getHttpURI())
                        .path(URIUtil.addPaths(contextPath, pathInContext))
                        .query(dispatchUri.getQuery());
                }
                else
                {
                    //dispatch to original path of event's request in current context
                    uri = asyncContextEvent.getBaseURI();
                    if (uri == null)
                    {
                        uri = servletContextRequest.getHttpURI();
                        pathInContext = Request.getPathInContext(servletContextRequest);
                    }
                    else
                    {
                        pathInContext = uri.getCanonicalPath();
                        int length = _context.getContextPath().length();
                        if (length > 1)
                            pathInContext = pathInContext.substring(length);
                    }
                }

                // We first worked with the core pathInContext above, but now need to convert to servlet style
                String decodedPathInContext = URIUtil.decodePath(pathInContext);
                Dispatcher dispatcher = new Dispatcher(targetContextHandler, uri, decodedPathInContext);
                dispatcher.async(asyncContextEvent.getSuppliedRequest(), asyncContextEvent.getSuppliedResponse());
            }
            else
            {
                //the container has dispatched to a different context
                ServletContext targetContext = getServletContextHandler().getServletContext().getContext(asyncContextEvent.getDispatchContext().getContextPath());
                if (targetContext instanceof CrossContextServletContext crossContextServletContext)
                    dispatchCrossContextAsync(crossContextServletContext);
            }
        }
        finally
        {
            targetContextHandler.requestDestroyed(servletContextRequest, httpServletRequest);
        }
    }

    /**
     * Async has been started, but dispatched to a different context. This can happen
     * either via application code calling {@link jakarta.servlet.AsyncContext#dispatch(ServletContext, String)}
     * or the container dispatching after application code returns without having performed a dispatch or otherwise
     * completed async.
     * @param crossContextServletContext the special context containing both the origin context and the destination context
     * @throws ServletException
     * @throws IOException
     */
    private void dispatchCrossContextAsync(CrossContextServletContext crossContextServletContext) throws ServletException, IOException
    {
        HttpURI uri;
        ServletContextHandler targetContextHandler = crossContextServletContext.getTargetContext().getContextHandler();
        AsyncContextEvent asyncContextEvent = _state.getAsyncContextEvent();
        String dispatchPathInContext = asyncContextEvent.getDispatchPath();

        if (dispatchPathInContext != null)
        {
            //dispatch is to a specific path
            String encodedPathQuery = URIUtil.normalizePath(URIUtil.addEncodedPaths(targetContextHandler.getContextPath(), dispatchPathInContext));
            if (encodedPathQuery == null)
                throw new HttpException.IllegalStateException(500, "Bad dispatch path");

            //Add in any query params
            if (asyncContextEvent.getBaseURI() != null)
            {
                HttpURI.Mutable builder = HttpURI.build(asyncContextEvent.getBaseURI(), encodedPathQuery);
                if (StringUtil.isEmpty(builder.getParam()))
                    builder.param(asyncContextEvent.getBaseURI().getParam());
                if (StringUtil.isEmpty(builder.getQuery()))
                    builder.query(asyncContextEvent.getBaseURI().getQuery());

                uri = builder.asImmutable();
                dispatchPathInContext = uri.getPathQuery();
            }
            else
            {
                //no base request URI, do our best with the context and dispatch path
                HttpURI.Mutable mutableHttpURI = HttpURI.build(dispatchPathInContext);

                String targetContextPath = targetContextHandler.getContextPath();
                if (!StringUtil.isEmpty(targetContextPath) && !targetContextPath.equals("/"))
                {
                    mutableHttpURI.path(URIUtil.addPaths(targetContextPath, mutableHttpURI.getPath()));
                }
                uri = mutableHttpURI.asImmutable();
            }
        }
        else
        {
            //no dispatch path, assume path as at time of start async
            uri = asyncContextEvent.getBaseURI();
            String contextPath;
            if (uri == null)
            {
                //use the current request's uri and the current context path to extract just the servlet path
                uri = getServletContextRequest().getHttpURI();
                contextPath = getContext().getContextPath();
            }
            else
            {
                //use the context path at the time of start async to extract just the servlet path
                contextPath = asyncContextEvent.getContext().getContextPath();
            }
            dispatchPathInContext = uri.getCanonicalPath();
            int length = contextPath.length();
            if (length > 1)
                dispatchPathInContext = dispatchPathInContext.substring(length);
            HttpURI.Mutable mutableHttpURI = HttpURI.build(dispatchPathInContext);
            mutableHttpURI.path(URIUtil.addPaths(targetContextHandler.getContextPath(), dispatchPathInContext));
            uri = mutableHttpURI.asImmutable();
        }

        CrossContextDispatcher dispatcher = new CrossContextDispatcher(crossContextServletContext, uri, dispatchPathInContext);
        dispatcher.async(asyncContextEvent.getSuppliedRequest(), asyncContextEvent.getSuppliedResponse());
    }
}
