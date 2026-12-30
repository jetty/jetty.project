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

package org.eclipse.jetty.http3.tests;

import java.security.KeyStore;
import java.security.cert.CRL;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import org.eclipse.jetty.client.ContentResponse;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.http3.api.Session;
import org.eclipse.jetty.http3.frames.SettingsFrame;
import org.eclipse.jetty.quic.util.ErrorCode;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>Tests that the {@link TrustManager}s of {@link SslContextFactory} are used by HTTP/3
 * when {@link SslContextFactory#setValidatePeerCerts(boolean)} is {@code true}.</p>
 */
public class ValidatePeerCertsTest extends AbstractClientServerTest
{
    private final TestTrustManager serverTrustManager = new TestTrustManager();
    private final TestTrustManager clientTrustManager = new TestTrustManager();

    @Override
    protected SslContextFactory.Server newServerSslContextFactory()
    {
        SslContextFactory.Server result = new SslContextFactory.Server()
        {
            @Override
            protected TrustManager[] getTrustManagers(KeyStore trustStore, Collection<? extends CRL> crls)
            {
                return new TrustManager[]{serverTrustManager};
            }
        };
        result.setNeedClientAuth(true);
        result.setValidatePeerCerts(true);
        return result;
    }

    @Override
    protected SslContextFactory.Client newClientSslContextFactory()
    {
        SslContextFactory.Client result = new SslContextFactory.Client()
        {
            @Override
            protected TrustManager[] getTrustManagers(KeyStore trustStore, Collection<? extends CRL> crls)
            {
                return new TrustManager[]{clientTrustManager};
            }
        };
        result.setKeyStorePath("src/test/resources/keystore.p12");
        result.setKeyStorePassword("storepwd");
        result.setCertAlias("mykey");
        result.setValidatePeerCerts(true);
        return result;
    }

    @ParameterizedTest
    @MethodSource("transports")
    public void testValidCertificates(TransportType transportType) throws Exception
    {
        start(transportType, new OKHandler());
        // The request arrives before the validation is complete.
        serverTrustManager.delay = 500;

        assertEquals(HttpStatus.OK_200, send().getStatus());
        assertEquals(1, clientTrustManager.serverChecks);
        assertEquals(1, serverTrustManager.clientChecks);

        // The certificates are only validated once for a connection.
        assertEquals(HttpStatus.OK_200, send().getStatus());
        assertEquals(1, clientTrustManager.serverChecks);
        assertEquals(1, serverTrustManager.clientChecks);
    }

    @ParameterizedTest
    @MethodSource("transports")
    public void testInvalidServerCertificate(TransportType transportType) throws Exception
    {
        start(transportType, new OKHandler());
        clientTrustManager.failure = new CertificateException("revoked");

        ExecutionException x = assertThrows(ExecutionException.class, this::send);
        assertThat(x.getCause(), instanceOf(SSLHandshakeException.class));
        assertThat(x.getCause().getCause(), is(clientTrustManager.failure));
    }

    @ParameterizedTest
    @MethodSource("transports")
    public void testInvalidClientCertificate(TransportType transportType) throws Exception
    {
        CountDownLatch settingsLatch = new CountDownLatch(1);
        start(transportType, new Session.Server.Listener()
        {
            @Override
            public void onSettings(Session session, SettingsFrame frame)
            {
                settingsLatch.countDown();
            }
        });
        serverTrustManager.failure = new CertificateException("revoked");

        CountDownLatch disconnectLatch = new CountDownLatch(1);
        newSession(new Session.Client.Listener()
        {
            @Override
            public void onDisconnect(Session session, long error, String reason)
            {
                assertEquals(ErrorCode.CONNECTION_REFUSED_ERROR.code(), error);
                assertEquals("invalid_peer_certificates", reason);
                disconnectLatch.countDown();
            }
        });
        assertTrue(disconnectLatch.await(5, TimeUnit.SECONDS));
        assertEquals(1, settingsLatch.getCount());
    }

    private ContentResponse send() throws Exception
    {
        return httpClient.newRequest("https://localhost:" + connector.getLocalPort())
            .timeout(5, TimeUnit.SECONDS)
            .send();
    }

    private static class OKHandler extends Handler.Abstract
    {
        @Override
        public boolean handle(Request request, Response response, Callback callback)
        {
            callback.succeeded();
            return true;
        }
    }

    private static class TestTrustManager implements X509TrustManager
    {
        private volatile CertificateException failure;
        private volatile long delay;
        private volatile int clientChecks;
        private volatile int serverChecks;

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException
        {
            ++clientChecks;
            check(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException
        {
            ++serverChecks;
            check(chain);
        }

        private void check(X509Certificate[] chain) throws CertificateException
        {
            assertEquals("localhost", chain[0].getSubjectX500Principal().getName().replaceAll("CN=([^,]+),.*", "$1"));
            try
            {
                Thread.sleep(delay);
            }
            catch (InterruptedException x)
            {
                throw new CertificateException(x);
            }
            if (failure != null)
                throw failure;
        }

        @Override
        public X509Certificate[] getAcceptedIssuers()
        {
            return new X509Certificate[0];
        }
    }
}
