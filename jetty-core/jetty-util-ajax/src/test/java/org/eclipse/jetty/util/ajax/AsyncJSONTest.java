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

package org.eclipse.jetty.util.ajax;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class AsyncJSONTest
{
    private static AsyncJSON newAsyncJSON()
    {
        AsyncJSON.Factory factory = new AsyncJSON.Factory();
        factory.setDetailedParseException(true);
        return factory.newAsyncJSON();
    }

    @ParameterizedTest
    @ValueSource(strings = {"|", "}", "]", "{]", "[}", "+", ".", "{} []", "NaN", "-NaN", "Infinity", "-Infinity", "[NaN]", "{\"a\":NaN}", "[-]", "{\"a\":-}"})
    public void testParseInvalidJSON(String json)
    {
        byte[] bytes = json.getBytes(UTF_8);
        AsyncJSON parser = newAsyncJSON();

        // Parse the whole input.
        assertThrows(IllegalArgumentException.class, () -> parser.parse(bytes));
        assertTrue(parser.isEmpty());

        // Parse byte by byte.
        assertThrows(IllegalArgumentException.class, () ->
        {
            for (byte b : bytes)
            {
                parser.parse(new byte[]{b});
            }
        });
        assertTrue(parser.isEmpty());
    }

    @ParameterizedTest
    @MethodSource("invalidJSONMessages")
    public void testInvalidJSONMessage(boolean detailed, List<String> chunks, String expectedMessage, String expectedJSON)
    {
        AsyncJSON.Factory factory = new AsyncJSON.Factory();
        factory.setDetailedParseException(detailed);
        factory.setNestingMaxDepth(4);
        AsyncJSON parser = factory.newAsyncJSON();

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () ->
        {
            for (String chunk : chunks)
            {
                parser.parse(chunk.getBytes(UTF_8));
            }
            parser.complete();
        });
        assertTrue(parser.isEmpty());

        assertEquals(expectedMessage + System.lineSeparator() + expectedJSON, failure.getMessage());
    }

    public static List<Object[]> invalidJSONMessages()
    {
        // The error is at index 101.
        String longJSON = "[" + "1,".repeat(50) + "x" + ",1".repeat(50) + "]";

        List<Object[]> result = new ArrayList<>();

        // Less than 32 bytes before and after the error.
        result.add(new Object[]{false, List.of("[1,x]"), "unrecognized JSON value", "[1,<x>]"});
        result.add(new Object[]{true, List.of("[1,x]"), "unrecognized JSON value", "[1,<x>]"});
        result.add(new Object[]{false, List.of("x"), "unrecognized JSON value", "<x>"});
        result.add(new Object[]{false, List.of("{}      x  "), "invalid character after JSON data", "{}      <x>  "});
        result.add(new Object[]{false, List.of("{\"a\":1   x}"), "invalid object field", "{\"a\":1   <x>}"});
        // More than 32 bytes before and after the error.
        result.add(new Object[]{false, List.of(longJSON), "unrecognized JSON value",
            longJSON.substring(0, 32) + "..." + longJSON.substring(69, 101) +
            "<x>" +
            longJSON.substring(102, 134) + "..." + longJSON.substring(171)});
        // 37 bytes before the error: 32 near the error, 3 replaced by the ellipsis, 2 far from the error.
        String before37 = "[" + "1,".repeat(18) + "x]";
        result.add(new Object[]{false, List.of(before37), "unrecognized JSON value",
            before37.substring(0, 2) + "..." + before37.substring(5, 37) + "<x>]"});
        // 36 bytes before the error: 32 near the error, 3 replaced by the ellipsis, 1 far from the error.
        String before36 = "[" + "1,".repeat(17) + "1x]";
        result.add(new Object[]{false, List.of(before36), "unrecognized JSON value",
            before36.substring(0, 1) + "..." + before36.substring(4, 36) + "<x>]"});
        // 35 bytes before the error: the ellipsis would not save anything.
        String before35 = "[" + "1,".repeat(17) + "x]";
        result.add(new Object[]{false, List.of(before35), "unrecognized JSON value",
            before35.substring(0, 35) + "<x>]"});
        // 37 bytes after the error: 32 near the error, 3 replaced by the ellipsis, 2 far from the error.
        String after37 = "[x" + ",1".repeat(18) + "]";
        result.add(new Object[]{false, List.of(after37), "unrecognized JSON value",
            "[<x>" + after37.substring(2, 34) + "..." + after37.substring(37)});
        // 36 bytes after the error: 32 near the error, 3 replaced by the ellipsis, 1 far from the error.
        String after36 = "[x" + ",1".repeat(17) + "]]";
        result.add(new Object[]{false, List.of(after36), "unrecognized JSON value",
            "[<x>" + after36.substring(2, 34) + "..." + after36.substring(37)});
        // 35 bytes after the error: the ellipsis would not save anything.
        String after35 = "[x" + ",1".repeat(17) + "]";
        result.add(new Object[]{false, List.of(after35), "unrecognized JSON value",
            "[<x>" + after35.substring(2)});
        // Detailed does not elide.
        result.add(new Object[]{true, List.of(longJSON), "unrecognized JSON value",
            longJSON.substring(0, 101) + "<x>" + longJSON.substring(102)});
        // Multiple chunks: detailed reports all chunks, non-detailed only the last.
        result.add(new Object[]{true, List.of("[1,", "2,x]"), "unrecognized JSON value", "[1,2,<x>]"});
        result.add(new Object[]{false, List.of("[1,", "2,x]"), "unrecognized JSON value", "2,<x>]"});
        result.add(new Object[]{true, List.of("[[", "[[", "["), "max nesting depth 4 exceeded", "[[[[<[>"});
        result.add(new Object[]{true, List.of("[1,", "2, ", "3,", "4,", "x]"), "unrecognized JSON value", "[1,2, 3,4,<x>]"});
        // Incomplete JSON, the error is at the end.
        result.add(new Object[]{true, List.of("[1,", "2,3456"), "incomplete JSON", "[1,2,345<6>"});
        result.add(new Object[]{false, List.of("[1,", "2,3456"), "incomplete JSON", "<>"});

        return result;
    }

    @ParameterizedTest
    @ValueSource(strings = {"1e999", "-1e999", "1.0E400", "[1e999]", "{\"value\": 1e999}"})
    public void testParseOverflowingNumberIsRejected(String json)
    {
        byte[] bytes = json.getBytes(UTF_8);
        AsyncJSON parser = newAsyncJSON();

        // Parse the whole input.
        assertThrows(IllegalArgumentException.class, () ->
        {
            parser.parse(bytes);
            parser.complete();
        });
        assertTrue(parser.isEmpty());

        // Parse byte by byte.
        assertThrows(IllegalArgumentException.class, () ->
        {
            for (byte b : bytes)
            {
                parser.parse(new byte[]{b});
            }
            parser.complete();
        });
        assertTrue(parser.isEmpty());

        // The parser is still usable after the failure.
        assertTrue(parser.parse("{\"a\":1.5}".getBytes(UTF_8)));
        assertEquals(Map.of("a", 1.5D), parser.complete());
    }

    @ParameterizedTest
    @ValueSource(strings = {"[", "{\"a\":", "[{\"a\":", "{\"a\":["})
    public void testDeeplyNestedJSONIsRejected(String open)
    {
        byte[] bytes = open.repeat(300_000).getBytes(UTF_8);
        AsyncJSON parser = newAsyncJSON();

        assertThrows(IllegalArgumentException.class, () -> parser.parse(ByteBuffer.wrap(bytes)));
        assertTrue(parser.isEmpty());

        // The parser is still usable after the failure.
        assertTrue(parser.parse("{\"a\":1}".getBytes(UTF_8)));
        assertEquals(Map.of("a", 1L), parser.complete());
    }

    @Test
    public void testDefaultNestingMaxDepth()
    {
        AsyncJSON parser = newAsyncJSON();
        int max = new AsyncJSON.Factory().getNestingMaxDepth();
        String objects = "{\"a\":".repeat(max) + "1" + "}".repeat(max);
        assertTrue(parser.parse(objects.getBytes(UTF_8)));
        assertInstanceOf(Map.class, parser.complete());
        String arrays = "[".repeat(max) + "]".repeat(max);
        assertTrue(parser.parse(arrays.getBytes(UTF_8)));
        assertInstanceOf(List.class, parser.complete());

        assertThrows(IllegalArgumentException.class, () -> parser.parse(("[" + objects + "]").getBytes(UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> parser.parse(("{\"a\":" + arrays + "}").getBytes(UTF_8)));
    }

    @Test
    public void testNestingMaxDepth()
    {
        AsyncJSON.Factory factory = new AsyncJSON.Factory();
        assertEquals(256, factory.getNestingMaxDepth());
        factory.setNestingMaxDepth(3);
        AsyncJSON parser = factory.newAsyncJSON();

        assertTrue(parser.parse("[{\"a\":[1]}]".getBytes(UTF_8)));
        assertEquals(List.of(Map.of("a", List.of(1L))), parser.complete());

        // Sibling containers do not accumulate depth.
        assertTrue(parser.parse("[[[]],[[]],{\"a\":{\"b\":1},\"c\":[2]},{\"d\":[1]}]".getBytes(UTF_8)));
        assertInstanceOf(List.class, parser.complete());

        assertThrows(IllegalArgumentException.class, () -> parser.parse("[{\"a\":[[1]]}]".getBytes(UTF_8)));
        assertTrue(parser.isEmpty());
        assertThrows(IllegalArgumentException.class, () -> parser.parse("{\"a\":{\"b\":{\"c\":{}}}}".getBytes(UTF_8)));
        assertTrue(parser.isEmpty());

        // Parse byte by byte, the depth is tracked across chunks.
        byte[] bytes = "[[[[".getBytes(UTF_8);
        assertThrows(IllegalArgumentException.class, () ->
        {
            for (byte b : bytes)
            {
                parser.parse(new byte[]{b});
            }
        });
        assertTrue(parser.isEmpty());

        // After the failures, the depth is back to zero.
        for (byte b : "[[[]]]".getBytes(UTF_8))
        {
            parser.parse(new byte[]{b});
        }
        assertEquals(List.of(List.of(List.of())), parser.complete());
    }

    @ParameterizedTest(name = "[{index}] ''{0}'' -> ''{1}''")
    @MethodSource("validStrings")
    public void testParseString(String string, String expected)
    {
        String json = "\"${value}\"".replace("${value}", string);
        byte[] bytes = json.getBytes(UTF_8);
        AsyncJSON parser = newAsyncJSON();

        // Parse the whole input.
        assertTrue(parser.parse(bytes));
        assertEquals(expected, parser.complete());
        assertTrue(parser.isEmpty());

        // Parse byte by byte.
        for (int i = 0; i < bytes.length; ++i)
        {
            byte b = bytes[i];
            if (i == bytes.length - 1)
                assertTrue(parser.parse(new byte[]{b}));
            else
                assertFalse(parser.parse(new byte[]{b}));
        }
        assertEquals(expected, parser.complete());
        assertTrue(parser.isEmpty());
    }

    public static List<Object[]> validStrings()
    {
        List<Object[]> result = new ArrayList<>();
        result.add(new Object[]{"", ""});
        result.add(new Object[]{" \t\r\n", " \t\r\n"});
        result.add(new Object[]{"\u20AC", "\u20AC"}); // euro symbol
        result.add(new Object[]{"\\u20AC", "\u20AC"}); // euro symbol
        result.add(new Object[]{"/foo", "/foo"});
        result.add(new Object[]{"123E+01", "123E+01"});
        result.add(new Object[]{"A\\u20AC/foo\\t\\n", "A\u20AC/foo\t\n"});  // euro symbol
        result.add(new Object[]{" ABC ", " ABC "});
        return result;
    }

    @ParameterizedTest
    @ValueSource(strings = {"\\u", "\\u0", "\\x"})
    public void testParseInvalidString(String value)
    {
        String json = "\"${value}\"".replace("${value}", value);
        byte[] bytes = json.getBytes(UTF_8);
        AsyncJSON parser = newAsyncJSON();

        // Parse the whole input.
        assertThrows(IllegalArgumentException.class, () -> parser.parse(bytes));
        assertTrue(parser.isEmpty());

        // Parse byte by byte.
        assertThrows(IllegalArgumentException.class, () ->
        {
            for (byte b : bytes)
            {
                parser.parse(new byte[]{b});
            }
        });
        assertTrue(parser.isEmpty());
    }

    @ParameterizedTest(name = "[{index}] {0} -> {1}")
    @MethodSource("validArrays")
    public void testParseArray(String json, List<?> expected)
    {
        byte[] bytes = json.getBytes(UTF_8);
        AsyncJSON parser = newAsyncJSON();

        // Parse the whole input.
        assertTrue(parser.parse(bytes));
        assertEquals(expected, parser.complete());
        assertTrue(parser.isEmpty());
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        assertTrue(parser.parse(buffer));
        assertFalse(buffer.hasRemaining());
        assertEquals(expected, parser.complete());
        assertTrue(parser.isEmpty());

        // Parse byte by byte.
        for (byte b : bytes)
        {
            parser.parse(new byte[]{b});
        }
        assertEquals(expected, parser.complete());
        assertTrue(parser.isEmpty());
    }

    public static List<Object[]> validArrays()
    {
        List<Object[]> result = new ArrayList<>();

        List<Object> expected = Collections.emptyList();
        result.add(new Object[]{"[]", expected});
        result.add(new Object[]{"[] \n", expected});

        expected = new ArrayList<>();
        expected.add(Collections.emptyList());
        result.add(new Object[]{"[[]]", expected});

        expected = new ArrayList<>();
        expected.add("first");
        expected.add(5D);
        expected.add(null);
        expected.add(true);
        expected.add(false);
        expected.add(new HashMap<>());
        HashMap<String, Object> last = new HashMap<>();
        last.put("a", new ArrayList<>());
        expected.add(last);
        result.add(new Object[]{"[\"first\", 5E+0, null, true, false, {}, {\"a\":[]}]", expected});

        return result;
    }

    @ParameterizedTest
    @ValueSource(strings = {"[", "]", "[[,]", " [ 1,2,[ "})
    public void testParseInvalidArray(String json)
    {
        byte[] bytes = json.getBytes(UTF_8);
        AsyncJSON parser = newAsyncJSON();

        // Parse the whole input.
        assertThrows(IllegalArgumentException.class, () ->
        {
            parser.parse(bytes);
            parser.complete();
        });
        assertTrue(parser.isEmpty());

        // Parse byte by byte.
        assertThrows(IllegalArgumentException.class, () ->
        {
            for (byte b : bytes)
            {
                parser.parse(new byte[]{b});
            }
            parser.complete();
        });
        assertTrue(parser.isEmpty());
    }

    @ParameterizedTest(name = "[{index}] {0} -> {1}")
    @MethodSource("validObjects")
    public void testParseObject(String json, Object expected)
    {
        byte[] bytes = json.getBytes(UTF_8);
        AsyncJSON parser = newAsyncJSON();

        // Parse the whole input.
        assertTrue(parser.parse(bytes));
        assertEquals(expected, parser.complete());
        assertTrue(parser.isEmpty());

        // Parse byte by byte.
        for (int i = 0; i < bytes.length; ++i)
        {
            byte b = bytes[i];
            if (i == bytes.length - 1)
            {
                assertTrue(parser.parse(new byte[]{b}));
            }
            else
            {
                assertFalse(parser.parse(new byte[]{b}));
            }
        }
        assertEquals(expected, parser.complete());
        assertTrue(parser.isEmpty());
    }

    public static List<Object[]> validObjects()
    {
        List<Object[]> result = new ArrayList<>();

        HashMap<String, Object> expected = new HashMap<>();
        result.add(new Object[]{"{}", expected});

        expected = new HashMap<>();
        expected.put("", 0L);
        result.add(new Object[]{"{\"\":0}", expected});

        expected = new HashMap<>();
        expected.put("name", "value");
        result.add(new Object[]{"{ \"name\": \"value\" }", expected});

        expected = new HashMap<>();
        expected.put("name", null);
        expected.put("valid", true);
        expected.put("secure", false);
        expected.put("value", 42L);
        result.add(new Object[]{
            "{, \"name\": null, \"valid\": true\n , \"secure\": false\r\n,\n \"value\":42, }", expected
        });

        return result;
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "}", "{{,}", "{:\"s\"}", "{[]:0}", "{1:0}", " {\": 0} ", "{\"a: \"b\"}"})
    public void testParseInvalidObject(String json)
    {
        byte[] bytes = json.getBytes(UTF_8);
        AsyncJSON parser = newAsyncJSON();

        // Parse the whole input.
        assertThrows(IllegalArgumentException.class, () ->
        {
            parser.parse(bytes);
            parser.complete();
        });
        assertTrue(parser.isEmpty());

        // Parse byte by byte.
        assertThrows(IllegalArgumentException.class, () ->
        {
            for (byte b : bytes)
            {
                parser.parse(new byte[]{b});
            }
            parser.complete();
        });
        assertTrue(parser.isEmpty());
    }

    @ParameterizedTest(name = "[{index}] {0} -> {1}")
    @MethodSource("validNumbers")
    public void testParseNumber(String json, Number expected)
    {
        byte[] bytes = json.getBytes(UTF_8);
        AsyncJSON parser = newAsyncJSON();

        // Parse the whole input.
        parser.parse(bytes);
        assertEquals(expected, parser.complete());
        assertTrue(parser.isEmpty());
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        parser.parse(buffer);
        assertEquals(expected, parser.complete());
        assertFalse(buffer.hasRemaining());
        assertTrue(parser.isEmpty());

        // Parse byte by byte.
        for (byte b : bytes)
        {
            parser.parse(new byte[]{b});
        }
        assertEquals(expected, parser.complete());
        assertTrue(parser.isEmpty());
    }

    public static List<Object[]> validNumbers()
    {
        List<Object[]> result = new ArrayList<>();

        result.add(new Object[]{"0", 0L});
        result.add(new Object[]{"-0", -0L});
        result.add(new Object[]{"13\n", 13L});
        result.add(new Object[]{"-42", -42L});
        result.add(new Object[]{"123.456", 123.456D});
        result.add(new Object[]{"-234.567", -234.567D});
        result.add(new Object[]{"9e0", 9D});
        result.add(new Object[]{"8E+1\t", 80D});
        result.add(new Object[]{"-7E-2 ", -0.07D});
        result.add(new Object[]{"70.5E-1", 7.05D});
        result.add(new Object[]{"0e0", 0D});
        result.add(new Object[]{"1e007", 1e7D});
        result.add(new Object[]{"0.5", 0.5D});
        // Integers at the edges of the long range, and beyond.
        result.add(new Object[]{"9223372036854775807", Long.MAX_VALUE});
        result.add(new Object[]{"-9223372036854775808", Long.MIN_VALUE});
        result.add(new Object[]{"9223372036854775808", 9223372036854775808D});
        result.add(new Object[]{"-9223372036854775809", -9223372036854775809D});
        result.add(new Object[]{"18446744073709551616", 18446744073709551616D});
        result.add(new Object[]{"99999999999999999999", 99999999999999999999D});
        result.add(new Object[]{"-99999999999999999999", -99999999999999999999D});
        result.add(new Object[]{"99999999999999999999.5", 99999999999999999999.5D});
        result.add(new Object[]{"99999999999999999999e2", 99999999999999999999e2D});

        return result;
    }

    @ParameterizedTest
    @ValueSource(strings = {"--", "--1", ".5", "e0", "1a1", "3-7", "1+2", "1e0e1", "1.2.3", "-", "-.5", "-e5", "-E5", "+5", "0-5", "0+5", "-+5", "-0-", "0+", "[0-5]", "[0+5]", "[-+5]", "[-0-]", "[0+]",
        "01", "-01", "00", "[01]", "1.", "-1.", "[1.]", "1.e5", "[1.e5]", "1e", "1e+", "1E-", "[1e]", "1e5.5", "1e+-5", "1e5-"})
    public void testParseInvalidNumber(String json)
    {
        byte[] bytes = json.getBytes(UTF_8);
        AsyncJSON parser = newAsyncJSON();

        // Parse the whole input.
        assertThrows(IllegalArgumentException.class, () ->
        {
            parser.parse(bytes);
            parser.complete();
        });
        assertTrue(parser.isEmpty());

        // Parse byte by byte.
        assertThrows(IllegalArgumentException.class, () ->
        {
            for (byte b : bytes)
            {
                parser.parse(new byte[]{b});
            }
            parser.complete();
        });
        assertTrue(parser.isEmpty());

        // No state from the invalid number leaks into the next one.
        parser.parse("7".getBytes(UTF_8));
        assertEquals(Long.valueOf(7), parser.complete());
    }

    @Test
    public void testParseObjectWithConvertor()
    {
        AsyncJSON.Factory factory = new AsyncJSON.Factory();
        CustomConvertor convertor = new CustomConvertor();
        factory.putConvertor(CustomConvertor.class.getName(), convertor);

        String json = "{" +
            "\"f1\": {\"class\":\"" + CustomConvertible.class.getName() + "\", \"field\": \"value\"}," +
            "\"f2\": {\"class\":\"" + CustomConvertor.class.getName() + "\"}" +
            "}";

        AsyncJSON parser = factory.newAsyncJSON();
        assertTrue(parser.parse(UTF_8.encode(json)));
        Map<String, Object> result = parser.complete();

        Object value1 = result.get("f1");
        assertInstanceOf(CustomConvertible.class, value1);
        assertEquals("value", ((CustomConvertible)value1).field);
        Object value2 = result.get("f2");
        assertInstanceOf(CustomConvertor.Custom.class, value2);

        assertSame(convertor, factory.removeConvertor(CustomConvertor.class.getName()));
        assertTrue(parser.parse(UTF_8.encode(json)));
        result = parser.complete();

        value1 = result.get("f1");
        assertInstanceOf(CustomConvertible.class, value1);
        assertEquals("value", ((CustomConvertible)value1).field);
        value2 = result.get("f2");
        assertInstanceOf(Map.class, value2);
        @SuppressWarnings("unchecked")
        Map<String, Object> map2 = (Map<String, Object>)value2;
        assertEquals(CustomConvertor.class.getName(), map2.get("class"));
    }

    @Test
    public void testConvertCustomObjects()
    {
        AsyncJSON.Factory factory = new AsyncJSON.Factory();
        assertTrue(factory.isConvertCustomObjects());
        factory.putConvertor(CustomConvertor.class.getName(), new CustomConvertor());

        String json = """
            {
              "convertible": {"class": "%s", "field": "value"},
              "convertor": {"x-class": "%s"},
              "record": {"class": "%s", "name": "Jetty", "age": 30}
            }
            """.formatted(CustomConvertible.class.getName(), CustomConvertor.class.getName(), Person.class.getName());

        AsyncJSON parser = factory.newAsyncJSON();
        assertTrue(parser.parse(UTF_8.encode(json)));
        Map<String, Object> converted = parser.complete();
        assertInstanceOf(CustomConvertible.class, converted.get("convertible"));
        assertInstanceOf(CustomConvertor.Custom.class, converted.get("convertor"));
        assertInstanceOf(Person.class, converted.get("record"));

        factory.setConvertCustomObjects(false);
        assertFalse(factory.isConvertCustomObjects());

        JSONTest.RecordingClassLoader classLoader = new JSONTest.RecordingClassLoader();
        Map<String, Object> parsed = classLoader.run(() ->
        {
            AsyncJSON asyncJSON = factory.newAsyncJSON();
            assertTrue(asyncJSON.parse(UTF_8.encode(json)));
            return asyncJSON.complete();
        });

        // No class has been looked up.
        assertThat(classLoader.getLoadedClassNames().toString(), classLoader.getLoadedClassNames().isEmpty());

        // The objects are not converted, and the class fields are retained.
        assertEquals(Map.of("class", CustomConvertible.class.getName(), "field", "value"), parsed.get("convertible"));
        assertEquals(Map.of("x-class", CustomConvertor.class.getName()), parsed.get("convertor"));
        assertEquals(Map.of("class", Person.class.getName(), "name", "Jetty", "age", 30L), parsed.get("record"));
    }

    public static class CustomConvertible implements JSON.Convertible
    {
        private Object field;

        @Override
        public void toJSON(JSON.Output out)
        {
        }

        @Override
        public void fromJSON(Map<String, Object> map)
        {
            this.field = map.get("field");
        }
    }

    public static class CustomConvertor implements JSON.Convertor
    {
        @Override
        public void toJSON(Object obj, JSON.Output out)
        {
        }

        @Override
        public Object fromJSON(Map<String, Object> map)
        {
            return new Custom();
        }

        public static class Custom
        {
        }
    }

    @Test
    public void testContext()
    {
        AsyncJSON.Factory factory = new AsyncJSON.Factory()
        {
            @Override
            public AsyncJSON newAsyncJSON()
            {
                return new AsyncJSON(this)
                {
                    @Override
                    protected Map<String, Object> newObject(Context context)
                    {
                        if (context.depth() == 1)
                        {
                            return new CustomMap();
                        }
                        return super.newObject(context);
                    }
                };
            }
        };
        AsyncJSON parser = factory.newAsyncJSON();

        String json = "[{" +
            "\"channel\": \"/meta/handshake\"," +
            "\"version\": \"1.0\"," +
            "\"supportedConnectionTypes\": [\"long-polling\"]," +
            "\"advice\": {\"timeout\": 0}" +
            "}]";

        assertTrue(parser.parse(UTF_8.encode(json)));
        List<CustomMap> messages = parser.complete();

        for (CustomMap message : messages)
        {
            @SuppressWarnings("unchecked")
            Map<String, Object> advice = (Map<String, Object>)message.get("advice");
            assertFalse(advice instanceof CustomMap);
        }
    }

    public static class CustomMap extends HashMap<String, Object>
    {
    }

    @Test
    public void testCaching()
    {
        AsyncJSON.Factory factory = new AsyncJSON.Factory();
        String foo = "foo";
        factory.cache(foo);
        AsyncJSON parser = factory.newAsyncJSON();

        String json = "{\"foo\": [\"foo\", \"foo\"]}";
        parser.parse(UTF_8.encode(json));
        Map<String, Object> object = parser.complete();

        Map.Entry<String, Object> entry = object.entrySet().iterator().next();
        assertSame(foo, entry.getKey());
        @SuppressWarnings("unchecked")
        List<String> array = (List<String>)entry.getValue();
        for (String item : array)
        {
            assertSame(foo, item);
        }
    }

    @Test
    public void testEncodedCaching()
    {
        AsyncJSON.Factory factory = new AsyncJSON.Factory();
        assertFalse(factory.cache("yèck"));
        String foo = "foo\\yuck";
        assertTrue(factory.cache(foo));
        AsyncJSON parser = factory.newAsyncJSON();

        String json = "{\"foo\\\\yuck\": [\"foo\\\\yuck\", \"foo\\\\yuck\"]}";
        parser.parse(UTF_8.encode(json));
        Map<String, Object> object = parser.complete();

        Map.Entry<String, Object> entry = object.entrySet().iterator().next();
        assertSame(foo, entry.getKey());
        @SuppressWarnings("unchecked")
        List<String> array = (List<String>)entry.getValue();
        for (String item : array)
        {
            assertSame(foo, item);
        }
    }

    @Test
    public void testArrayConverter()
    {
        // Test root arrays.
        testArrayConverter("[1]", Function.identity());

        // Test non-root arrays.
        testArrayConverter("{\"array\": [1]}", object ->
        {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>)object;
            return map.get("array");
        });
    }

    private void testArrayConverter(String json, Function<Object, Object> extractor)
    {
        AsyncJSON.Factory factory = new AsyncJSON.Factory();
        AsyncJSON async = factory.newAsyncJSON();
        JSON sync = new JSON();

        async.parse(UTF_8.encode(json));
        Object result = extractor.apply(async.complete());
        // AsyncJSON historically defaults to list.
        assertThat(result, Matchers.instanceOf(List.class));
        // JSON historically defaults to array.
        result = extractor.apply(sync.parse(new JSON.StringSource(json)));
        assertNotNull(result);
        assertTrue(result.getClass().isArray(), json + " -> " + result);

        // Configure AsyncJSON to return arrays.
        factory.setArrayConverter(List::toArray);
        async.parse(UTF_8.encode(json));
        result = extractor.apply(async.complete());
        assertNotNull(result);
        assertTrue(result.getClass().isArray(), json + " -> " + result);

        // Configure JSON to return lists.
        sync.setArrayConverter(list -> list);
        result = extractor.apply(sync.parse(new JSON.StringSource(json)));
        assertThat(result, Matchers.instanceOf(List.class));
    }

    @Test
    public void testParseRecord()
    {
        // No configuration necessary for records.
        AsyncJSON parser = newAsyncJSON();
        String name = "Jetty";
        int age = 30;
        ByteBuffer byteBuffer = UTF_8.encode("""
            {
              "class": "%s",
              "name": "%s",
              "age": %d
            }
            """.formatted(Person.class.getName(), name, age));

        assertTrue(parser.parse(byteBuffer));
        Object object = parser.complete();
        assertInstanceOf(Person.class, object);
        Person person = (Person)object;
        assertThat(person.name(), is(name));
        assertThat(person.age(), is(age));

        // Test null values.
        byteBuffer = UTF_8.encode("""
            {
              "class": "%s",
              "name": null,
              "age": %d
            }
            """.formatted(Person.class.getName(), age));

        assertTrue(parser.parse(byteBuffer));
        object = parser.complete();
        assertInstanceOf(Person.class, object);
        person = (Person)object;
        assertNull(person.name());
        assertThat(person.age(), is(age));
    }
}
