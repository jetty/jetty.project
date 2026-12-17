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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TimeZone;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.function.Supplier;

import org.eclipse.jetty.util.DateCache;
import org.eclipse.jetty.util.ajax.JSON.Output;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class JSONTest
{
    // @checkstyle-disable-check : AvoidEscapedUnicodeCharactersCheck

    private static final String JSON_STRING = """
        
        \t\t    \
        // ignore this ,a [ "\s
        /* and this\s
        /* and * // this\s
        */\
        {
        "onehundred" : 100  ,
        "small":-0.2,
        "name" : "fred"  ,
        "empty" : {}  ,
        "map" : {"a":-1.0e2}  ,
        "array" : ["a",-1.0e2,[],null,true,false]  ,
        "w0":{"class":"org.eclipse.jetty.util.ajax.JSONTest$Woggle","name":"woggle0","nested":{"class":"org.eclipse.jetty.util.ajax.JSONTest$Woggle","name":"woggle1","nested":null,"number":-101},"number":100},
        "undefined": undefined,
        }
        """;

    private JSON json;

    @BeforeEach
    public void resetJSON()
    {
        json = new JSON();
    }

    @Test
    public void testToString()
    {
        json.addConvertor(Gadget.class, new JSONObjectConvertor(false));
        Map<String, Object> map = new HashMap<>();
        Map<String, Object> obj6 = new HashMap<>();
        Map<String, Object> obj7 = new HashMap<>();

        Woggle w0 = new Woggle();
        Woggle w1 = new Woggle();

        w0.name = "woggle0";
        w0.nested = w1;
        w0.number = 100;
        w1.name = "woggle1";
        w1.nested = null;
        w1.number = -101;

        map.put("n1", null);
        map.put("n2", 2);
        map.put("n3", -0.00000000003);
        map.put("n4", "4\n\r\t\"4");
        map.put("n5", new Object[]{"a", 'b', 3, new String[]{}, null, Boolean.TRUE, Boolean.FALSE});
        map.put("n6", obj6);
        map.put("n7", obj7);
        map.put("n8", new int[]{1, 2, 3, 4});
        map.put("n9", new JSON.Literal("[{},  [],  {}]"));
        map.put("w0", w0);

        obj7.put("x", "value");

        String s = json.toJSON(map);
        assertTrue(s.contains("\"n1\":null"));
        assertTrue(s.contains("\"n2\":2"));
        assertTrue(s.contains("\"n3\":-3.0E-11"));
        assertTrue(s.contains("\"n4\":\"4\\n"));
        assertTrue(s.contains("\"n5\":[\"a\",\"b\","));
        assertTrue(s.contains("\"n6\":{}"));
        assertTrue(s.contains("\"n7\":{\"x\":\"value\"}"));
        assertTrue(s.contains("\"n8\":[1,2,3,4]"));
        assertTrue(s.contains("\"n9\":[{},  [],  {}]"));
        assertTrue(s.contains("\"w0\":{\"class\":\"org.eclipse.jetty.util.ajax.JSONTest$Woggle\",\"name\":\"woggle0\",\"nested\":{\"class\":\"org.eclipse.jetty.util.ajax.JSONTest$Woggle\",\"name\":\"woggle1\",\"nested\":null,\"number\":-101},\"number\":100}"));

        Gadget gadget = new Gadget();
        gadget.setModulated(true);
        gadget.setShields(42);
        gadget.setWoggles(new Woggle[]{w0, w1});

        s = json.toJSON(new Gadget[]{gadget});
        assertThat(s, startsWith("["));
        assertThat(s, containsString("\"modulated\":" + gadget.isModulated()));
        assertThat(s, containsString("\"shields\":" + gadget.getShields()));
        assertThat(s, containsString("\"name\":\"woggle0\""));
        assertThat(s, containsString("\"name\":\"woggle1\""));
    }

    @Test
    public void testParse()
    {
        // JSON_STRING has comments, trailing commas and undefined.
        json.setLenient(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>)json.fromJSON(JSON_STRING);
        assertEquals((long)100, map.get("onehundred"));
        assertEquals("fred", map.get("name"));
        assertEquals(-0.2, map.get("small"));
        assertTrue(map.get("array").getClass().isArray());
        assertInstanceOf(Woggle.class, map.get("w0"));
        assertInstanceOf(Woggle.class, ((Woggle)map.get("w0")).nested);
        assertEquals(-101, ((Woggle)map.get("w0")).nested.number);
        assertTrue(map.containsKey("undefined"));
        assertNull(map.get("undefined"));
    }

    @Test
    public void testToStringLineFeed()
    {
        Map<String, String> map = new HashMap<>();
        map.put("str", "line\nfeed");
        String jsonStr = json.toJSON(map);
        assertThat(jsonStr, is("{\"str\":\"line\\nfeed\"}"));
    }

    @Test
    public void testToStringTab()
    {
        Map<String, String> map = new HashMap<>();
        map.put("str", "tab\tchar");
        String jsonStr = json.toJSON(map);
        assertThat(jsonStr, is("{\"str\":\"tab\\tchar\"}"));
    }

    @Test
    public void testToStringBel()
    {
        Map<String, String> map = new HashMap<>();
        map.put("str", "ascii\u0007bel");
        String jsonStr = json.toJSON(map);
        assertThat(jsonStr, is("{\"str\":\"ascii\\u0007bel\"}"));
    }

    @Test
    public void testToStringUtf8()
    {
        Map<String, String> map = new HashMap<>();
        map.put("str", "japanese: 桟橋");
        String jsonStr = json.toJSON(map);
        assertThat(jsonStr, is("{\"str\":\"japanese: 桟橋\"}"));
    }

    @Test
    public void testToJsonUtf8Encoded()
    {
        JSON jsonUnicode = new JSON()
        {
            @Override
            protected void escapeUnicode(Appendable buffer, char c) throws IOException
            {
                buffer.append(String.format("\\u%04x", (int)c));
            }
        };

        Map<String, String> map = new HashMap<>();
        map.put("str", "japanese: 桟橋");
        String jsonStr = jsonUnicode.toJSON(map);
        assertThat(jsonStr, is("{\"str\":\"japanese: \\u685f\\u6a4b\"}"));
    }

    @Test
    public void testParseUtf8JsonEncoded()
    {
        String jsonStr = "{\"str\": \"japanese: \\u685f\\u6a4b\"}";
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>)json.fromJSON(jsonStr);
        assertThat(map.get("str"), is("japanese: 桟橋"));
    }

    @Test
    public void testParseUtf8JavaEncoded()
    {
        String jsonStr = "{\"str\": \"japanese: \u685f\u6a4b\"}";
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>)json.fromJSON(jsonStr);
        assertThat(map.get("str"), is("japanese: 桟橋"));
    }

    @Test
    public void testParseUtf8Raw()
    {
        String jsonStr = "{\"str\": \"japanese: 桟橋\"}";
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>)json.fromJSON(jsonStr);
        assertThat(map.get("str"), is("japanese: 桟橋"));
    }

    @Test
    public void testParseReader()
    {
        // JSON_STRING has comments, trailing commas and undefined.
        json.setLenient(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>)json.fromJSON(JSON_STRING);

        assertEquals((long)100, map.get("onehundred"));
        assertEquals("fred", map.get("name"));
        assertTrue(map.get("array").getClass().isArray());
        assertInstanceOf(Woggle.class, map.get("w0"));
        assertInstanceOf(Woggle.class, ((Woggle)map.get("w0")).nested);
    }

    @Test
    public void testStripComment()
    {
        String test = """
            
            \t\t    \
            // ignore this ,a [ "\s
            /* \
            { \
            "onehundred" : 100  ,\
            "name" : "fred"  ,\
            "empty" : {}  ,\
            "map" : {"a":-1.0e2}  ,\
            "array" : ["a",-1.0e2,[],null,true,false]  ,\
            } */
            """;

        // Comments and trailing commas are only allowed when lenient.
        assertThrows(IllegalStateException.class, () -> json.fromJSON(test));
        json.setLenient(true);
        Object o = json.fromJSON(test);
        assertNull(o);
        o = json.parse(new JSON.StringSource(test), true);
        assertInstanceOf(Map.class, o);
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>)o;
        assertEquals("fred", map.get("name"));
    }

    @Test
    public void testQuote()
    {
        String test = "\"abc123|\\\"|\\\\|\\/|\\b|\\f|\\n|\\r|\\t|\\uaaaa|\"";
        String result = (String)json.fromJSON(test);
        assertEquals("abc123|\"|\\|/|\b|\f|\n|\r|\t|\uaaaa|", result);
    }

    @Test
    public void testBigDecimal()
    {
        Object obj = json.fromJSON("1.0E7");
        assertInstanceOf(Double.class, obj);
        BigDecimal bd = BigDecimal.valueOf(10000000d);
        String string = json.toJSON(new Object[]{bd});
        obj = Array.get(json.fromJSON(string), 0);
        assertInstanceOf(Double.class, obj);
    }

    @ParameterizedTest
    @ValueSource(doubles = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY})
    public void testGenerateNonFiniteDoubleIsRejected(double value)
    {
        assertThrows(IllegalArgumentException.class, () -> json.toJSON(value));
        assertThrows(IllegalArgumentException.class, () -> json.toJSON((float)value));
        assertThrows(IllegalArgumentException.class, () -> json.toJSON(Map.of("value", value)));
        assertThrows(IllegalArgumentException.class, () -> json.toJSON(new Object[]{value}));
        assertThrows(IllegalArgumentException.class, () -> json.toJSON(new double[]{value}));
        JSON.Convertible convertible = new JSON.Convertible()
        {
            @Override
            public void toJSON(Output out)
            {
                out.add("value", value);
            }

            @Override
            public void fromJSON(Map<String, Object> object)
            {
            }
        };
        assertThrows(IllegalArgumentException.class, () -> json.toJSON(convertible));
        HashMap<String, Object> map = new HashMap<>();
        map.put("value", value);
        assertThrows(IllegalArgumentException.class, () -> json.toJSON(map, "  "));
        map.put("value", (float)value);
        assertThrows(IllegalArgumentException.class, () -> json.toJSON(map, "  "));

        // Other Number types.
        DoubleAdder adder = new DoubleAdder();
        adder.add(value);
        assertThrows(IllegalArgumentException.class, () -> json.toJSON(adder));
        assertThrows(IllegalArgumentException.class, () -> json.toJSON(new Object[]{adder}));
        map.put("value", adder);
        assertThrows(IllegalArgumentException.class, () -> json.toJSON(map, "  "));
    }

    @Test
    public void testGenerateLargeNumbers()
    {
        // Their doubleValue() is infinite, but they are valid JSON numbers.
        BigDecimal bigDecimal = new BigDecimal("1E+400");
        BigInteger bigInteger = new BigInteger("9".repeat(400));
        assertEquals("[1E+400," + bigInteger + "]", json.toJSON(new Object[]{bigDecimal, bigInteger}));
        HashMap<String, Object> map = new HashMap<>();
        map.put("value", bigInteger);
        assertThat(json.toJSON(map, "  "), containsString("\"value\": " + bigInteger));
    }

    @ParameterizedTest
    @ValueSource(strings = {"-", "[-]", "{\"a\":-}", "-.5", "-e5", "-E5", "[-.5]", "{\"a\":-e5}"})
    public void testParseSignWithoutDigitsIsRejected(String input)
    {
        assertThrows(IllegalStateException.class, () -> json.fromJSON(input));
        assertThrows(IllegalStateException.class, () -> json.fromJSON(new StringReader(input)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"+5", "0-5", "0+5", "-+5", "-0-", "0+", "[0-5]", "[0+5]", "[-+5]", "[-0-]", "[0+]", "{\"a\":0+5}"})
    public void testParseMisplacedSignIsRejected(String input)
    {
        assertThrows(IllegalStateException.class, () -> json.fromJSON(input));
        assertThrows(IllegalStateException.class, () -> json.fromJSON(new StringReader(input)));
    }

    @Test
    public void testParseValidSigns()
    {
        assertEquals(-5L, json.fromJSON("-5"));
        assertEquals(0L, json.fromJSON("-0"));
        assertEquals(1e5, json.fromJSON("1e+5"));
        assertEquals(1e-5, json.fromJSON("1E-5"));
        assertEquals(-1.5e3, json.fromJSON("-1.5e+3"));
        assertEquals(-0.5e-3, json.fromJSON("-0.5E-3"));
        assertArrayEquals(new Object[]{-5L, 1e5, -1e-5}, (Object[])json.fromJSON("[-5,1e+5,-1E-5]"));
    }

    public static List<Object[]> leniencies()
    {
        List<Object[]> result = new ArrayList<>();
        result.add(new Object[]{"/* comment */ 1", 1L});
        result.add(new Object[]{"// comment\n1", 1L});
        result.add(new Object[]{"[/* comment */ 1]", new Object[]{1L}});
        result.add(new Object[]{"[1,]", new Object[]{1L}});
        result.add(new Object[]{"{\"a\":1,}", Map.of("a", 1L)});
        result.add(new Object[]{"undefined", null});
        result.add(new Object[]{"[undefined]", new Object[]{null}});
        result.add(new Object[]{"1 x", 1L});
        result.add(new Object[]{"[1]]", new Object[]{1L}});
        result.add(new Object[]{"", null});
        result.add(new Object[]{" \n", null});
        return result;
    }

    @ParameterizedTest
    @MethodSource("leniencies")
    public void testLeniency(String input, Object expected)
    {
        assertFalse(json.isLenient());
        assertThrows(IllegalStateException.class, () -> json.fromJSON(input));
        assertThrows(IllegalStateException.class, () -> json.fromJSON(new StringReader(input)));

        json.setLenient(true);
        Object result = json.fromJSON(input);
        if (expected instanceof Object[] array)
            assertArrayEquals(array, (Object[])result);
        else
            assertEquals(expected, result);
        result = json.fromJSON(new StringReader(input));
        if (expected instanceof Object[] array)
            assertArrayEquals(array, (Object[])result);
        else
            assertEquals(expected, result);
    }

    @ParameterizedTest
    @ValueSource(strings = {"[1 2]", "{\"a\":1 \"b\":2}", "01", "1.", "[\"a\nb\"]", "[\"\\x\"]", "\"abc", "\f1", "[1\u2028]"})
    public void testLenientRejectsInvalidJSON(String input)
    {
        // Lenient parsing only allows a few documented extensions, not any invalid JSON.
        json.setLenient(true);
        assertThrows(IllegalStateException.class, () -> json.fromJSON(input));
        assertThrows(IllegalStateException.class, () -> json.fromJSON(new StringReader(input)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1e999", "-1e999", "1.0E400", "[1e999]", "{\"value\": 1e999}"})
    public void testParseOverflowingNumberIsRejected(String input)
    {
        assertThrows(IllegalStateException.class, () -> json.fromJSON(input));
        assertThrows(IllegalStateException.class, () -> json.fromJSON(new StringReader(input)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"NaN", "-NaN", "Infinity", "-Infinity", "[NaN]", "{\"value\": NaN}", "{\"value\": Infinity}"})
    public void testParseNonFiniteLiteralIsRejected(String input)
    {
        assertThrows(IllegalStateException.class, () -> json.fromJSON(input));
        assertThrows(IllegalStateException.class, () -> json.fromJSON(new StringReader(input)));
    }

    public static List<Object[]> integerBoundaries()
    {
        List<Object[]> result = new ArrayList<>();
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

    @ParameterizedTest(name = "[{index}] {0} -> {1}")
    @MethodSource("integerBoundaries")
    public void testParseIntegerBoundaries(String input, Number expected)
    {
        assertEquals(expected, json.fromJSON(input));
        assertEquals(expected, json.fromJSON(new StringReader(input)));
        assertArrayEquals(new Object[]{expected, 1L}, (Object[])json.fromJSON("[" + input + ",1]"));
    }

    @Test
    public void testLongRoundTrip()
    {
        Map<String, Object> data = Map.of("max", Long.MAX_VALUE, "min", Long.MIN_VALUE);
        assertEquals(data, json.fromJSON(json.toJSON(data)));
    }

    @Test
    public void testFiniteDoubleRoundTrip()
    {
        Map<String, Object> data = Map.of("max", Double.MAX_VALUE, "min", -Double.MAX_VALUE, "tiny", Double.MIN_VALUE);
        assertEquals(data, json.fromJSON(json.toJSON(data)));
    }

    @Test
    public void testZeroByte()
    {
        String withzero = "\u0000";
        assertEquals("\"\\u0000\"", json.toJSON(withzero));
    }

    public static class Gadget
    {
        private boolean modulated;
        private long shields;
        private Woggle[] woggles;

        // Getters and setters required by the POJO convertor.

        /**
         * @return the modulated
         */
        public boolean isModulated()
        {
            return modulated;
        }

        /**
         * @param modulated the modulated to set
         */
        public void setModulated(boolean modulated)
        {
            this.modulated = modulated;
        }

        /**
         * @return the shields
         */
        public long getShields()
        {
            return shields;
        }

        /**
         * @param shields the shields to set
         */
        public void setShields(long shields)
        {
            this.shields = shields;
        }

        /**
         * @return the woggles
         */
        public Woggle[] getWoggles()
        {
            return woggles;
        }

        /**
         * @param woggles the woggles to set
         */
        public void setWoggles(Woggle[] woggles)
        {
            this.woggles = woggles;
        }
    }

    @Test
    public void testConvertor()
    {
        // test case#1 - force timezone to GMT
        JSON json = new JSON();
        json.addConvertor(Date.class, new JSONDateConvertor("MM/dd/yyyy HH:mm:ss zzz", TimeZone.getTimeZone("GMT"), false));
        json.addConvertor(Object.class, new JSONObjectConvertor());

        Woggle w0 = new Woggle();
        Gizmo g0 = new Gizmo();

        w0.setName("woggle0");
        w0.setNested(g0);
        w0.setNumber(100);
        g0.setName("woggle1");
        g0.setNested(null);
        g0.setNumber(-101);
        g0.setTested(true);

        Map<String, Object> map = new HashMap<>();
        Date dummyDate = new Date(1);
        map.put("date", dummyDate);
        map.put("w0", w0);

        StringBuffer buf = new StringBuffer();
        json.append(buf, map);
        String js = buf.toString();

        assertTrue(js.contains("\"date\":\"01/01/1970 00:00:00 GMT\""));
        assertTrue(js.contains("org.eclipse.jetty.util.ajax.JSONTest$Woggle"));
        assertFalse(js.contains("org.eclipse.jetty.util.ajax.JSONTest$Gizmo"));
        assertTrue(js.contains("\"tested\":true"));

        // test case#3
        TimeZone tzone = TimeZone.getTimeZone("JST");
        String format = "EEE MMMMM dd HH:mm:ss zzz yyyy";

        Locale l = new Locale("ja", "JP");
        json.addConvertor(Date.class, new JSONDateConvertor(format, tzone, false, l));
        buf = new StringBuffer();
        json.append(buf, map);
        js = buf.toString();
        assertTrue(js.contains(" 01 09:00:00 JST 1970\""));
        assertTrue(js.contains("org.eclipse.jetty.util.ajax.JSONTest$Woggle"));
        assertFalse(js.contains("org.eclipse.jetty.util.ajax.JSONTest$Gizmo"));
        assertTrue(js.contains("\"tested\":true"));

        // test case#4
        json.addConvertor(Date.class, new JSONDateConvertor(true));
        w0.nested = null;
        buf = new StringBuffer();
        json.append(buf, map);
        js = buf.toString();
        assertFalse(js.contains("\"date\":\"Thu Jan 01 00:00:00 GMT 1970\""));
        assertTrue(js.contains("org.eclipse.jetty.util.ajax.JSONTest$Woggle"));
        assertFalse(js.contains("org.eclipse.jetty.util.ajax.JSONTest$Gizmo"));

        @SuppressWarnings("unchecked")
        Map<String, Object> map1 = (Map<String, Object>)json.fromJSON(js);

        assertInstanceOf(Date.class, map1.get("date"));
        assertInstanceOf(Woggle.class, map1.get("w0"));
    }

    @Test
    public void testEnumConvertor()
    {
        JSON json = new JSON();
        Locale l = new Locale("en", "US");
        json.addConvertor(Date.class, new JSONDateConvertor(DateCache.DEFAULT_FORMAT, TimeZone.getTimeZone("GMT"), false, l));
        json.addConvertor(Enum.class, new JSONEnumConvertor(false));
        json.addConvertor(Object.class, new JSONObjectConvertor());

        Woggle w0 = new Woggle();
        Gizmo g0 = new Gizmo();

        w0.setName("woggle0");
        w0.setNested(g0);
        w0.setNumber(100);
        w0.setOther(Color.Blue);
        g0.setName("woggle1");
        g0.setNested(null);
        g0.setNumber(-101);
        g0.setTested(true);
        g0.setOther(Color.Green);

        Map<String, Object> map = new HashMap<>();
        map.put("date", new Date(1));
        map.put("w0", w0);
        map.put("g0", g0);

        StringBuffer buf = new StringBuffer();
        json.append(buf, map);
        String js = buf.toString();

        assertTrue(js.contains("\"date\":\"Thu Jan 01 00:00:00 GMT 1970\""));
        assertTrue(js.contains("org.eclipse.jetty.util.ajax.JSONTest$Woggle"));
        assertFalse(js.contains("org.eclipse.jetty.util.ajax.JSONTest$Gizmo"));
        assertTrue(js.contains("\"tested\":true"));
        assertTrue(js.contains("\"Green\""));
        assertFalse(js.contains("\"Blue\""));

        json.addConvertor(Date.class, new JSONDateConvertor(DateCache.DEFAULT_FORMAT, TimeZone.getTimeZone("GMT"), true, l));
        json.addConvertor(Enum.class, new JSONEnumConvertor(false));
        w0.nested = null;
        buf = new StringBuffer();
        json.append(buf, map);
        js = buf.toString();
        assertFalse(js.contains("\"date\":\"Thu Jan 01 00:00:00 GMT 1970\""));
        assertTrue(js.contains("org.eclipse.jetty.util.ajax.JSONTest$Woggle"));
        assertFalse(js.contains("org.eclipse.jetty.util.ajax.JSONTest$Gizmo"));

        @SuppressWarnings("unchecked")
        Map<String, Object> map2 = (Map<String, Object>)json.fromJSON(js);

        assertInstanceOf(Date.class, map2.get("date"));
        assertInstanceOf(Woggle.class, map2.get("w0"));
        assertNull(((Woggle)map2.get("w0")).other);
        @SuppressWarnings("unchecked")
        Map<String, Object> map3 = (Map<String, Object>)map2.get("g0");
        assertEquals(Color.Green.toString(), map3.get("other"));

        json.addConvertor(Date.class, new JSONDateConvertor(DateCache.DEFAULT_FORMAT, TimeZone.getTimeZone("GMT"), true, l));
        json.addConvertor(Enum.class, new JSONEnumConvertor(true));
        buf = new StringBuffer();
        json.append(buf, map);
        js = buf.toString();
        @SuppressWarnings("unchecked")
        Map<String, Object> map4 = (Map<String, Object>)json.fromJSON(js);

        assertInstanceOf(Date.class, map4.get("date"));
        assertInstanceOf(Woggle.class, map4.get("w0"));
        assertNull(((Woggle)map4.get("w0")).other);
        @SuppressWarnings("unchecked")
        Map<String, Object> map5 = (Map<String, Object>)map4.get("g0");
        Object o = map5.get("other");
        assertEquals(Color.Green, o);
    }

    @Test
    public void testGenerateParseRecord()
    {
        // No configuration necessary for records.
        JSON json = new JSON();
        Person original = new Person("Jetty", 30);
        String jsonString = json.toJSON(original);

        Object object = json.parse(new JSON.StringSource(jsonString));
        assertInstanceOf(Person.class, object);
        Person person = (Person)object;
        assertThat(person, is(original));

        // Test null values.
        original = new Person(null, 30);
        jsonString = json.toJSON(original);

        object = json.parse(new JSON.StringSource(jsonString));
        assertInstanceOf(Person.class, object);
        person = (Person)object;
        assertThat(person, is(original));
    }

    @Test
    public void testConvertCustomObjects()
    {
        assertTrue(json.isConvertCustomObjects());
        json.addConvertor(AsyncJSONTest.CustomConvertor.Custom.class, new AsyncJSONTest.CustomConvertor());

        String jsonString = """
            {
              "convertible": {"class": "%s", "name": "woggle", "nested": null, "number": 1},
              "convertor": {"x-class": "%s"},
              "record": {"class": "%s", "name": "Jetty", "age": 30}
            }
            """.formatted(Woggle.class.getName(), AsyncJSONTest.CustomConvertor.Custom.class.getName(), Person.class.getName());

        @SuppressWarnings("unchecked")
        Map<String, Object> converted = (Map<String, Object>)json.fromJSON(jsonString);
        assertInstanceOf(Woggle.class, converted.get("convertible"));
        assertInstanceOf(AsyncJSONTest.CustomConvertor.Custom.class, converted.get("convertor"));
        assertInstanceOf(Person.class, converted.get("record"));

        json.setConvertCustomObjects(false);
        assertFalse(json.isConvertCustomObjects());

        RecordingClassLoader classLoader = new RecordingClassLoader();
        @SuppressWarnings("unchecked")
        Map<String, Object> parsed = (Map<String, Object>)classLoader.run(() -> json.fromJSON(jsonString));

        // No class has been looked up.
        assertThat(classLoader.getLoadedClassNames().toString(), classLoader.getLoadedClassNames().isEmpty());

        // The objects are not converted, and the class fields are retained.
        assertEquals(Map.of("class", Woggle.class.getName(), "name", "woggle", "number", 1L), withoutNulls(parsed.get("convertible")));
        assertEquals(Map.of("x-class", AsyncJSONTest.CustomConvertor.Custom.class.getName()), parsed.get("convertor"));
        assertEquals(Map.of("class", Person.class.getName(), "name", "Jetty", "age", 30L), parsed.get("record"));
    }

    private static Map<?, ?> withoutNulls(Object object)
    {
        Map<?, ?> map = assertInstanceOf(Map.class, object);
        HashMap<Object, Object> result = new HashMap<>(map);
        result.values().removeIf(Objects::isNull);
        return result;
    }

    /**
     * <p>A context {@link ClassLoader} that records the names of the classes it is asked to load.</p>
     */
    public static class RecordingClassLoader extends ClassLoader
    {
        private final List<String> loadedClassNames = new CopyOnWriteArrayList<>();

        public RecordingClassLoader()
        {
            super(Thread.currentThread().getContextClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException
        {
            loadedClassNames.add(name);
            return super.loadClass(name, resolve);
        }

        public List<String> getLoadedClassNames()
        {
            return loadedClassNames;
        }

        public <T> T run(Supplier<T> task)
        {
            Thread thread = Thread.currentThread();
            ClassLoader oldClassLoader = thread.getContextClassLoader();
            thread.setContextClassLoader(this);
            try
            {
                return task.get();
            }
            finally
            {
                thread.setContextClassLoader(oldClassLoader);
            }
        }
    }

    @Test
    public void testPrettyOutput()
    {
        JSON j = new JSON();
        // JSON_STRING has comments, trailing commas and undefined.
        j.setLenient(true);
        Object jData = j.parse(new JSON.StringSource(JSON_STRING));
        System.out.println(j.toJSON(jData, "\t"));
        try (BufferedReader reader = new BufferedReader(new StringReader(j.toJSON(jData, "  ")));)
        {
            assertEquals("{", reader.readLine());
            assertEquals("  \"small\": -0.2, ", reader.readLine());
            assertEquals("  \"array\": [\"a\", -100.0, [], null, true, false], ", reader.readLine());
            assertEquals("  \"name\": \"fred\", ", reader.readLine());
            assertEquals("  \"w0\": woggle0<<woggle1<<null>>-101>>100, ", reader.readLine());
            assertEquals("  \"onehundred\": 100, ", reader.readLine());
            assertEquals("  \"map\": {", reader.readLine());
            assertEquals("    \"a\": -100.0", reader.readLine());
            assertEquals("  }, ", reader.readLine());
            assertEquals("  \"empty\": {}, ", reader.readLine());
            assertEquals("  \"undefined\": null", reader.readLine());
            
        }
        catch (IOException e)
        {
            e.printStackTrace();
        }
    }
    
    @ParameterizedTest
    @ValueSource(strings = {"[", "{\"a\":", "[{\"a\":"})
    public void testDeeplyNestedJSONIsRejected(String open)
    {
        String deep = open.repeat(300_000);

        assertThrows(IllegalStateException.class, () -> json.fromJSON(deep));
        assertThrows(IllegalStateException.class, () -> json.fromJSON(new StringReader(deep)));

        // The parser is still usable after the failure.
        assertEquals(Map.of("a", 1L), json.fromJSON("{\"a\":1}"));
    }

    @Test
    public void testDefaultNestingMaxDepth()
    {
        int max = json.getNestingMaxDepth();
        String objects = "{\"a\":".repeat(max) + "1" + "}".repeat(max);
        assertInstanceOf(Map.class, json.fromJSON(objects));
        String arrays = "[".repeat(max) + "]".repeat(max);
        assertInstanceOf(Object[].class, json.fromJSON(arrays));

        assertThrows(IllegalStateException.class, () -> json.fromJSON("[" + objects + "]"));
        assertThrows(IllegalStateException.class, () -> json.fromJSON("{\"a\":" + arrays + "}"));
    }

    @Test
    public void testNestingMaxDepth()
    {
        assertEquals(256, json.getNestingMaxDepth());

        json.setNestingMaxDepth(3);

        Object result = json.fromJSON("[{\"a\":[1]}]");
        Object[] array = assertInstanceOf(Object[].class, result);
        Map<?, ?> map = assertInstanceOf(Map.class, array[0]);
        assertArrayEquals(new Object[]{1L}, (Object[])map.get("a"));

        // Sibling containers do not accumulate depth.
        assertInstanceOf(Object[].class, json.fromJSON("[[[]],[[]],{\"a\":{\"b\":1},\"c\":[2]},{\"d\":[1]}]"));

        assertThrows(IllegalStateException.class, () -> json.fromJSON("[{\"a\":[[1]]}]"));
        assertThrows(IllegalStateException.class, () -> json.fromJSON("{\"a\":{\"b\":{\"c\":{}}}}"));
        assertThrows(IllegalStateException.class, () -> json.fromJSON("[[[["));

        // After the failures, the depth is back to zero.
        assertInstanceOf(Object[].class, json.fromJSON("[[[]]]"));
    }

    @Test
    public void testNestingMaxDepthWithContextFor()
    {
        JSON inner = new JSON();
        inner.setNestingMaxDepth(2);
        JSON outer = new JSON()
        {
            @Override
            protected JSON contextFor(String field)
            {
                return inner;
            }
        };

        // The depth is counted across JSON instances,
        // so the inner instance sees a depth of 2 for {"a":{}}.
        assertInstanceOf(Map.class, outer.fromJSON("{\"a\":{}}"));
        assertThrows(IllegalStateException.class, () -> outer.fromJSON("{\"a\":{\"b\":{}}}"));
    }

    public static class Gizmo
    {
        String name;
        Gizmo nested;
        long number;
        boolean tested;
        Object other;

        // Getters and setters required by the POJO convertor.

        public String getName()
        {
            return name;
        }

        public void setName(String name)
        {
            this.name = name;
        }

        public Gizmo getNested()
        {
            return nested;
        }

        public void setNested(Gizmo nested)
        {
            this.nested = nested;
        }

        public long getNumber()
        {
            return number;
        }

        public void setNumber(long number)
        {
            this.number = number;
        }

        public boolean isTested()
        {
            return tested;
        }

        public void setTested(boolean tested)
        {
            this.tested = tested;
        }

        public Object getOther()
        {
            return other;
        }

        public void setOther(Object other)
        {
            this.other = other;
        }
    }

    public static class Woggle extends Gizmo implements JSON.Convertible
    {
        public Woggle()
        {
        }

        @Override
        public void fromJSON(Map<String, Object> object)
        {
            name = (String)object.get("name");
            nested = (Gizmo)object.get("nested");
            number = ((Number)object.get("number")).intValue();
        }

        @Override
        public void toJSON(Output out)
        {
            out.addClass(Woggle.class);
            out.add("name", name);
            out.add("nested", nested);
            out.add("number", number);
        }

        @Override
        public String toString()
        {
            return name + "<<" + nested + ">>" + number;
        }
    }
}
