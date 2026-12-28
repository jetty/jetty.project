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

package org.eclipse.jetty.quic.quiche.foreign;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

public class NativeHelperTest
{
    private static final String RESOURCE = "keystore.p12";

    @Test
    public void testExtractIntoNewDirectory() throws Exception
    {
        ClassLoader classLoader = getClass().getClassLoader();
        Path first = NativeHelper.extractFromResourcePath(RESOURCE, classLoader);
        Path second = NativeHelper.extractFromResourcePath(RESOURCE, classLoader);

        assertThat(first.getParent(), not(is(second.getParent())));
        try (InputStream is = classLoader.getResourceAsStream(RESOURCE))
        {
            assertThat(Files.readAllBytes(first), is(is.readAllBytes()));
        }
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "No POSIX permissions on Windows")
    public void testExtractedLibraryIsNotAccessibleToOtherUsers() throws Exception
    {
        Path lib = NativeHelper.extractFromResourcePath(RESOURCE, getClass().getClassLoader());

        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(lib.getParent())), is("rwx------"));
    }
}
