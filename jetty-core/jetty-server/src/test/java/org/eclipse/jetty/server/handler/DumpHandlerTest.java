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

import java.nio.charset.StandardCharsets;

import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.http.HttpTester;
import org.eclipse.jetty.server.LocalConnector;
import org.eclipse.jetty.server.Server;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.containsStringIgnoringCase;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class DumpHandlerTest
{
    private Server server;
    private LocalConnector connector;

    private void start(DumpHandler handler) throws Exception
    {
        server = new Server();
        connector = new LocalConnector(server);
        server.addConnector(connector);
        server.setHandler(handler);
        server.start();
    }

    @AfterEach
    public void stop() throws Exception
    {
        if (server != null)
            server.stop();
    }

    @Test
    public void testResponseEncodingAdvertisedAndApplied() throws Exception
    {
        // A non-ASCII label survives only if the body is written, and decoded, with the configured
        // charset; DumpHandler advertises that charset in the Content-Type header so it does.
        DumpHandler handler = new DumpHandler("café-€");
        handler.setResponseEncoding(StandardCharsets.UTF_8);
        start(handler);

        HttpTester.Response response =
            HttpTester.parseResponse(connector.getResponse("GET /dump HTTP/1.0\r\n\r\n"));

        assertEquals(HttpStatus.OK_200, response.getStatus());
        assertThat(response.get(HttpHeader.CONTENT_TYPE), containsStringIgnoringCase("charset=utf-8"));
        String body = new String(response.getContentBytes(), StandardCharsets.UTF_8);
        assertThat(body, containsString("café-€"));
    }

    @Test
    public void testSetResponseEncodingRejectsNull()
    {
        assertThrows(NullPointerException.class, () -> new DumpHandler().setResponseEncoding(null));
    }
}
