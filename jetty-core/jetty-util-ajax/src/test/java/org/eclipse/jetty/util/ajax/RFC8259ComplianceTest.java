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

import java.io.StringReader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>Checks the {@link JSON} and {@link AsyncJSON} parsers, and the {@link JSON}
 * generator, against the grammar of <a href="https://www.rfc-editor.org/rfc/rfc8259">RFC 8259</a>.</p>
 * <p>Every valid document must be parsed to the expected value, every invalid document
 * must be rejected, and every generated document must be valid and parse back to the
 * expected value.</p>
 * <p>The test data is cross-checked against a strict validator written from the RFC grammar,
 * see {@link #testValidatorAgreesWithTestData(Case)}.</p>
 */
@Timeout(10)
public class RFC8259ComplianceTest
{
    // @checkstyle-disable-check : AvoidEscapedUnicodeCharactersCheck

    private static final List<Parser> PARSERS = List.of(
        new Parser("JSON(String)", json -> new JSON().fromJSON(json)),
        new Parser("JSON(Reader)", json -> new JSON().fromJSON(new StringReader(json))),
        new Parser("AsyncJSON", json ->
        {
            AsyncJSON parser = new AsyncJSON.Factory().newAsyncJSON();
            parser.parse(json.getBytes(UTF_8));
            return parser.complete();
        }),
        new Parser("AsyncJSON(byte by byte)", json ->
        {
            AsyncJSON parser = new AsyncJSON.Factory().newAsyncJSON();
            for (byte b : json.getBytes(UTF_8))
            {
                parser.parse(new byte[]{b});
            }
            return parser.complete();
        })
    );

    public static List<Case> validDocuments()
    {
        List<Case> cases = new ArrayList<>();

        // Section 3: literal names.
        cases.add(valid("true", true));
        cases.add(valid("false", false));
        cases.add(valid("null", null));

        // Section 6: numbers.
        cases.add(valid("0", 0L));
        cases.add(valid("-0", 0L));
        cases.add(valid("7", 7L));
        cases.add(valid("10", 10L));
        cases.add(valid("-123", -123L));
        cases.add(valid("9223372036854775807", Long.MAX_VALUE));
        cases.add(valid("-9223372036854775808", Long.MIN_VALUE));
        cases.add(valid("0.5", 0.5D));
        cases.add(valid("-0.5", -0.5D));
        cases.add(valid("1.25", 1.25D));
        cases.add(valid("10.0", 10.0D));
        cases.add(valid("0e0", 0.0D));
        cases.add(valid("1e5", 1e5D));
        cases.add(valid("1E5", 1e5D));
        cases.add(valid("1e+5", 1e5D));
        cases.add(valid("1e-5", 1e-5D));
        cases.add(valid("-1.5E+3", -1.5e3D));
        cases.add(valid("0.5e-3", 0.5e-3D));
        cases.add(valid("1e007", 1e7D));

        // Section 7: strings.
        cases.add(valid("\"\"", ""));
        cases.add(valid("\"abc\"", "abc"));
        cases.add(valid("\"\\\" \\\\ \\/ \\b \\f \\n \\r \\t\"", "\" \\ / \b \f \n \r \t"));
        cases.add(valid("\"\\u0041\\u00e9\\u00E9\"", "Aéé"));
        cases.add(valid("\"\\u0000\\u001f\"", "\u0000\u001f"));
        cases.add(valid("\"\\uD83D\\uDE00\"", "\uD83D\uDE00"));
        cases.add(valid("\"é\uD83D\uDE00\u2028\"", "é\uD83D\uDE00\u2028"));
        cases.add(valid("\"\u007f\"", "\u007f"));
        cases.add(valid("\"/*not a comment*/\"", "/*not a comment*/"));

        // Section 5: arrays.
        cases.add(valid("[]", List.of()));
        cases.add(valid("[1]", List.of(1L)));
        cases.add(valid("[1,2]", List.of(1L, 2L)));
        cases.add(valid("[[]]", List.of(List.of())));
        cases.add(valid("[1,\"a\",true,false,null,{},[]]", Arrays.asList(1L, "a", true, false, null, Map.of(), List.of())));

        // Section 4: objects.
        cases.add(valid("{}", Map.of()));
        cases.add(valid("{\"a\":1}", Map.of("a", 1L)));
        cases.add(valid("{\"\":0}", Map.of("", 0L)));
        cases.add(valid("{\"a\":{\"b\":[1,{\"c\":null}]}}", Map.of("a", Map.of("b", Arrays.asList(1L, mapOf("c", null))))));
        cases.add(valid("{\"a\\\"b\":\"c\"}", Map.of("a\"b", "c")));
        cases.add(valid("{\"a\":[[],{}],\"b\":[[1],[2,[3]]],\"c\":0}",
            Map.of("a", List.of(List.of(), Map.of()), "b", List.of(List.of(1L), List.of(2L, List.of(3L))), "c", 0L)));

        // Section 2: insignificant whitespace, only space, tab, LF and CR.
        cases.add(valid(" \t\n\r[ \t\n\r1 \t\n\r, \t\n\r2 \t\n\r] \t\n\r", List.of(1L, 2L)));
        cases.add(valid(" { \"a\" : 1 , \"b\" : [ ] } ", Map.of("a", 1L, "b", List.of())));
        cases.add(valid("\n0\n", 0L));

        return cases;
    }

    public static List<Case> invalidDocuments()
    {
        List<Case> cases = new ArrayList<>();

        // Section 6: numbers.
        cases.add(invalid("01", "leading zero"));
        cases.add(invalid("-01", "leading zero"));
        cases.add(invalid("00", "leading zero"));
        cases.add(invalid("[01]", "leading zero"));
        cases.add(invalid("1.", "no digit after the decimal point"));
        cases.add(invalid("-1.", "no digit after the decimal point"));
        cases.add(invalid("[1.]", "no digit after the decimal point"));
        cases.add(invalid("1.e5", "no digit after the decimal point"));
        cases.add(invalid("[1.e5]", "no digit after the decimal point"));
        cases.add(invalid("1e", "no digit in the exponent"));
        cases.add(invalid("1e+", "no digit in the exponent"));
        cases.add(invalid("1E-", "no digit in the exponent"));
        cases.add(invalid("[1e]", "no digit in the exponent"));
        cases.add(invalid(".5", "no integer part"));
        cases.add(invalid("-.5", "no integer part"));
        cases.add(invalid("-e5", "no integer part"));
        cases.add(invalid("-", "sign without digits"));
        cases.add(invalid("[-]", "sign without digits"));
        cases.add(invalid("+1", "plus sign"));
        cases.add(invalid("[+1]", "plus sign"));
        cases.add(invalid("--1", "repeated sign"));
        cases.add(invalid("-+1", "repeated sign"));
        cases.add(invalid("[0-5]", "sign after digits"));
        cases.add(invalid("[0+5]", "sign after digits"));
        cases.add(invalid("[1.2.3]", "two decimal points"));
        cases.add(invalid("[1e5e5]", "two exponents"));
        cases.add(invalid("[1e5.5]", "fraction in the exponent"));
        cases.add(invalid("[1e+-5]", "two exponent signs"));
        cases.add(invalid("[1e5-]", "sign after the exponent"));
        cases.add(invalid("0x10", "hexadecimal"));
        cases.add(invalid("[1_000]", "digit separator"));
        cases.add(invalid("NaN", "NaN"));
        cases.add(invalid("[NaN]", "NaN"));
        cases.add(invalid("-NaN", "NaN"));
        cases.add(invalid("Infinity", "Infinity"));
        cases.add(invalid("-Infinity", "Infinity"));
        cases.add(invalid("[Infinity]", "Infinity"));
        cases.add(invalid("\u0661", "non-ASCII digit"));
        cases.add(invalid("[\u0661]", "non-ASCII digit"));
        cases.add(invalid("[1\u0661]", "non-ASCII digit"));
        cases.add(invalid("[1e999]", "out of range (implementation limit, section 6)"));

        // Section 3: literal names.
        cases.add(invalid("True", "literal names are lowercase"));
        cases.add(invalid("NULL", "literal names are lowercase"));
        cases.add(invalid("[tru]", "truncated literal"));
        cases.add(invalid("[nul]", "truncated literal"));
        cases.add(invalid("[nulll]", "garbage after literal"));
        cases.add(invalid("undefined", "not a literal name"));
        cases.add(invalid("[undefined]", "not a literal name"));

        // Section 7: strings.
        cases.add(invalid("'a'", "single quotes"));
        cases.add(invalid("[\"abc]", "unterminated string"));
        cases.add(invalid("\"abc", "unterminated string"));
        cases.add(invalid("[\"\\x41\"]", "invalid escape"));
        cases.add(invalid("[\"\\'\"]", "invalid escape"));
        cases.add(invalid("[\"\\a\"]", "invalid escape"));
        cases.add(invalid("[\"\\U0041\"]", "invalid escape"));
        cases.add(invalid("[\"\\u12\"]", "short unicode escape"));
        cases.add(invalid("[\"\\u12G4\"]", "non-hex unicode escape"));
        cases.add(invalid("[\"\\\"]", "escaped closing quote"));
        cases.add(invalid("[\"\u0000\"]", "unescaped control character"));
        cases.add(invalid("[\"\u001f\"]", "unescaped control character"));
        cases.add(invalid("[\"a\nb\"]", "unescaped control character"));
        cases.add(invalid("[\"a\tb\"]", "unescaped control character"));

        // Section 5: arrays.
        cases.add(invalid("[", "unterminated array"));
        cases.add(invalid("[1", "unterminated array"));
        cases.add(invalid("[1,", "unterminated array"));
        cases.add(invalid("]", "unbalanced bracket"));
        cases.add(invalid("[1]]", "unbalanced bracket"));
        cases.add(invalid("[1,]", "trailing comma"));
        cases.add(invalid("[,1]", "leading comma"));
        cases.add(invalid("[,]", "lone comma"));
        cases.add(invalid("[1,,2]", "missing value"));
        cases.add(invalid("[1 2]", "missing comma"));
        cases.add(invalid("[1}", "mismatched bracket"));

        // Section 4: objects.
        cases.add(invalid("{", "unterminated object"));
        cases.add(invalid("{\"a\":1", "unterminated object"));
        cases.add(invalid("{\"a\"}", "missing colon and value"));
        cases.add(invalid("{\"a\":}", "missing value"));
        cases.add(invalid("{\"a\" 1}", "missing colon"));
        cases.add(invalid("{\"a\"::1}", "double colon"));
        cases.add(invalid("{a:1}", "unquoted name"));
        cases.add(invalid("{'a':1}", "single-quoted name"));
        cases.add(invalid("{1:1}", "number as name"));
        cases.add(invalid("{null:1}", "literal as name"));
        cases.add(invalid("{\"a\":1,}", "trailing comma"));
        cases.add(invalid("{,\"a\":1}", "leading comma"));
        cases.add(invalid("{\"a\":1 \"b\":2}", "missing comma"));
        cases.add(invalid("{\"a\":1]", "mismatched bracket"));

        // Section 2: JSON text.
        cases.add(invalid("", "empty document"));
        cases.add(invalid(" \t\n\r", "whitespace only"));
        cases.add(invalid("1 2", "trailing content"));
        cases.add(invalid("[] []", "trailing content"));
        cases.add(invalid("{} x", "trailing content"));
        cases.add(invalid("\"a\" \"b\"", "trailing content"));
        cases.add(invalid("/* c */ 1", "comment"));
        cases.add(invalid("// c\n1", "comment"));
        cases.add(invalid("[1 /* c */]", "comment"));
        cases.add(invalid("{\"a\":1 // c\n}", "comment"));
        cases.add(invalid("\f1", "form feed is not whitespace"));
        cases.add(invalid("\u000b1", "vertical tab is not whitespace"));
        cases.add(invalid("[\u00a01]", "no-break space is not whitespace"));
        cases.add(invalid("[1\u2028]", "line separator is not whitespace"));

        return cases;
    }

    public static List<Generated> generatedDocuments()
    {
        List<Generated> cases = new ArrayList<>();

        // Strings: all control characters must be escaped.
        for (char c = 0; c < 0x20; ++c)
        {
            String string = "a" + c + "b";
            cases.add(new Generated("string with U+%04X".formatted((int)c), string, string));
        }
        cases.add(new Generated("string with quote and backslash", "\"\\", "\"\\"));
        cases.add(new Generated("string with slash and DEL", "/\u007f", "/\u007f"));
        cases.add(new Generated("string with non-ASCII", "é\uD83D\uDE00\u2028\u2029", "é\uD83D\uDE00\u2028\u2029"));
        cases.add(new Generated("char", 'x', "x"));
        cases.add(new Generated("control char", '\n', "\n"));

        // Numbers.
        cases.add(new Generated("int", 42, 42L));
        cases.add(new Generated("short", (short)-7, -7L));
        cases.add(new Generated("long max", Long.MAX_VALUE, Long.MAX_VALUE));
        cases.add(new Generated("long min", Long.MIN_VALUE, Long.MIN_VALUE));
        cases.add(new Generated("double", 1.5D, 1.5D));
        cases.add(new Generated("double zero", 0.0D, 0.0D));
        cases.add(new Generated("double negative zero", -0.0D, -0.0D));
        cases.add(new Generated("double large", 1e21D, 1e21D));
        cases.add(new Generated("double max", Double.MAX_VALUE, Double.MAX_VALUE));
        cases.add(new Generated("double min", Double.MIN_VALUE, Double.MIN_VALUE));
        cases.add(new Generated("float", 1.5F, 1.5D));
        cases.add(new Generated("BigInteger", new BigInteger("123456789012345678901234567890"), 123456789012345678901234567890D));
        cases.add(new Generated("BigDecimal", new BigDecimal("0.1"), 0.1D));
        cases.add(new Generated("BigDecimal exponent", new BigDecimal("1E+10"), 1e10D));
        cases.add(new Generated("BigDecimal negative exponent", new BigDecimal("-5E-7"), -5e-7D));

        // Literals and structures.
        cases.add(new Generated("true", true, true));
        cases.add(new Generated("null", null, null));
        cases.add(new Generated("empty array", new Object[0], List.of()));
        cases.add(new Generated("empty object", Map.of(), Map.of()));
        cases.add(new Generated("mixed array", new Object[]{1, "a\"b", null, true, 1.5D, new Object[]{}, Map.of()},
            Arrays.asList(1L, "a\"b", null, true, 1.5D, List.of(), Map.of())));
        cases.add(new Generated("primitive array", new int[]{1, 2}, List.of(1L, 2L)));
        cases.add(new Generated("list", List.of(1, "a"), List.of(1L, "a")));
        cases.add(new Generated("object with escaped name", Map.of("a\"\n", 1), Map.of("a\"\n", 1L)));
        cases.add(new Generated("nested object", Map.of("a", Map.of("b", new Object[]{1, null})), Map.of("a", Map.of("b", Arrays.asList(1L, null)))));

        return cases;
    }

    public static List<Generated> prettyGeneratedDocuments()
    {
        List<Generated> cases = new ArrayList<>();

        cases.add(new Generated("string with control characters", hashMapOf("a", "x\n\u0001\"\\"), Map.of("a", "x\n\u0001\"\\")));
        cases.add(new Generated("name with control characters", hashMapOf("a\n\"", 1), Map.of("a\n\"", 1L)));
        cases.add(new Generated("numbers", hashMapOf("long", 1L, "double", 1.5D, "int", 2, "big", new BigDecimal("0.1")),
            Map.of("long", 1L, "double", 1.5D, "int", 2L, "big", 0.1D)));
        cases.add(new Generated("literals", hashMapOf("t", true, "f", false, "n", null), mapOf("t", true, "f", false, "n", null)));
        cases.add(new Generated("nested object", hashMapOf("a", hashMapOf("b", 1L)), Map.of("a", Map.of("b", 1L))));
        cases.add(new Generated("empty object", hashMapOf("a", new HashMap<>()), Map.of("a", Map.of())));
        cases.add(new Generated("array of strings", hashMapOf("a", new Object[]{"x\"y"}), Map.of("a", List.of("x\"y"))));
        cases.add(new Generated("array of mixed values", hashMapOf("a", new Object[]{1L, 1.5D, null, true, new Object[]{}, new HashMap<>()}),
            Map.of("a", Arrays.asList(1L, 1.5D, null, true, List.of(), Map.of()))));

        return cases;
    }

    public static Stream<Arguments> validDocumentsByParser()
    {
        return PARSERS.stream().flatMap(parser -> validDocuments().stream().map(c -> Arguments.of(parser, c)));
    }

    public static Stream<Arguments> invalidDocumentsByParser()
    {
        return PARSERS.stream().flatMap(parser -> invalidDocuments().stream().map(c -> Arguments.of(parser, c)));
    }

    public static Stream<Case> allDocuments()
    {
        return Stream.concat(validDocuments().stream(), invalidDocuments().stream());
    }

    @ParameterizedTest(name = "{0} accepts {1}")
    @MethodSource("validDocumentsByParser")
    public void testParseValid(Parser parser, Case c)
    {
        assertEquals(c.expected(), normalize(parser.parse(c.json())));
    }

    @ParameterizedTest(name = "{0} rejects {1}")
    @MethodSource("invalidDocumentsByParser")
    public void testParseInvalid(Parser parser, Case c)
    {
        // Either of IllegalArgumentException or IllegalStateException is expected.
        assertThrows(RuntimeException.class, () -> parser.parse(c.json()));
    }

    @ParameterizedTest(name = "toJSON({0})")
    @MethodSource("generatedDocuments")
    public void testGenerate(Generated g)
    {
        String json = new JSON().toJSON(g.value());
        assertTrue(Validator.isValid(json), () -> "invalid JSON generated: " + printable(json));
        for (Parser parser : PARSERS)
        {
            assertEquals(g.expected(), normalize(parser.parse(json)), () -> parser + " parsing " + printable(json));
        }
    }

    @ParameterizedTest(name = "toJSON({0}, indent)")
    @MethodSource("prettyGeneratedDocuments")
    public void testGeneratePretty(Generated g)
    {
        String json = new JSON().toJSON(g.value(), "  ");
        assertTrue(Validator.isValid(json), () -> "invalid JSON generated: " + printable(json));
        for (Parser parser : PARSERS)
        {
            assertEquals(g.expected(), normalize(parser.parse(json)), () -> parser + " parsing " + printable(json));
        }
    }

    /**
     * <p>Checks the test data itself: the validator, written from the RFC grammar,
     * must accept every valid document and reject every invalid one.</p>
     */
    @ParameterizedTest(name = "validator on {0}")
    @MethodSource("allDocuments")
    public void testValidatorAgreesWithTestData(Case c)
    {
        // The range limit is an implementation choice, not a grammar rule.
        boolean grammaticallyValid = c.valid() || c.reason().startsWith("out of range");
        if (grammaticallyValid)
            assertTrue(Validator.isValid(c.json()), c::toString);
        else
            assertFalse(Validator.isValid(c.json()), c::toString);
    }

    private static Case valid(String json, Object expected)
    {
        return new Case(json, true, null, expected);
    }

    private static Case invalid(String json, String reason)
    {
        return new Case(json, false, reason, null);
    }

    private static Map<String, Object> mapOf(Object... namesAndValues)
    {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < namesAndValues.length; i += 2)
        {
            map.put((String)namesAndValues[i], namesAndValues[i + 1]);
        }
        return map;
    }

    private static HashMap<String, Object> hashMapOf(Object... namesAndValues)
    {
        return new HashMap<>(mapOf(namesAndValues));
    }

    /**
     * <p>Converts arrays to lists, recursively, so that the results
     * of the two parsers can be compared with the same expected value.</p>
     */
    private static Object normalize(Object value)
    {
        if (value instanceof Object[] array)
            value = Arrays.asList(array);
        if (value instanceof List<?> list)
        {
            List<Object> result = new ArrayList<>(list.size());
            for (Object element : list)
            {
                result.add(normalize(element));
            }
            return result;
        }
        if (value instanceof Map<?, ?> map)
        {
            Map<Object, Object> result = new LinkedHashMap<>();
            map.forEach((k, v) -> result.put(k, normalize(v)));
            return result;
        }
        return value;
    }

    private static String printable(String string)
    {
        StringBuilder builder = new StringBuilder();
        for (char c : string.toCharArray())
        {
            if (c < 0x20 || c > 0x7E)
                builder.append("\\u%04X".formatted((int)c));
            else
                builder.append(c);
        }
        return builder.toString();
    }

    public record Parser(String name, Function<String, Object> function)
    {
        public Object parse(String json)
        {
            return function.apply(json);
        }

        @Override
        public String toString()
        {
            return name;
        }
    }

    public record Case(String json, boolean valid, String reason, Object expected)
    {
        @Override
        public String toString()
        {
            return valid ? printable(json) : printable(json) + " (" + reason + ")";
        }
    }

    public record Generated(String name, Object value, Object expected)
    {
        @Override
        public String toString()
        {
            return name;
        }
    }

    /**
     * <p>A strict validator for the RFC 8259 grammar.</p>
     */
    private static class Validator
    {
        private static final Pattern NUMBER = Pattern.compile("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][-+]?[0-9]+)?");

        private final String json;
        private int index;

        private Validator(String json)
        {
            this.json = json;
        }

        private static boolean isValid(String json)
        {
            try
            {
                Validator validator = new Validator(json);
                validator.whitespace();
                validator.value();
                validator.whitespace();
                return validator.index == json.length();
            }
            catch (IllegalArgumentException x)
            {
                return false;
            }
        }

        private void whitespace()
        {
            while (index < json.length())
            {
                char c = json.charAt(index);
                if (c != ' ' && c != '\t' && c != '\n' && c != '\r')
                    return;
                ++index;
            }
        }

        private char peek()
        {
            if (index >= json.length())
                throw new IllegalArgumentException("unexpected end");
            return json.charAt(index);
        }

        private void expect(char c)
        {
            if (peek() != c)
                throw new IllegalArgumentException("expected " + c);
            ++index;
        }

        private void value()
        {
            switch (peek())
            {
                case '{' -> object();
                case '[' -> array();
                case '"' -> string();
                case 't' -> literal("true");
                case 'f' -> literal("false");
                case 'n' -> literal("null");
                default -> number();
            }
        }

        private void literal(String literal)
        {
            if (!json.startsWith(literal, index))
                throw new IllegalArgumentException("expected " + literal);
            index += literal.length();
        }

        private void object()
        {
            expect('{');
            whitespace();
            if (peek() == '}')
            {
                ++index;
                return;
            }
            while (true)
            {
                whitespace();
                string();
                whitespace();
                expect(':');
                whitespace();
                value();
                whitespace();
                if (peek() == ',')
                {
                    ++index;
                    continue;
                }
                expect('}');
                return;
            }
        }

        private void array()
        {
            expect('[');
            whitespace();
            if (peek() == ']')
            {
                ++index;
                return;
            }
            while (true)
            {
                whitespace();
                value();
                whitespace();
                if (peek() == ',')
                {
                    ++index;
                    continue;
                }
                expect(']');
                return;
            }
        }

        private void string()
        {
            expect('"');
            while (true)
            {
                char c = peek();
                ++index;
                if (c == '"')
                    return;
                if (c < 0x20)
                    throw new IllegalArgumentException("unescaped control character");
                if (c == '\\')
                {
                    char e = peek();
                    ++index;
                    if (e == 'u')
                    {
                        for (int i = 0; i < 4; ++i)
                        {
                            if (Character.digit(peek(), 16) < 0 || peek() > 'f')
                                throw new IllegalArgumentException("invalid unicode escape");
                            ++index;
                        }
                    }
                    else if ("\"\\/bfnrt".indexOf(e) < 0)
                    {
                        throw new IllegalArgumentException("invalid escape");
                    }
                }
            }
        }

        private void number()
        {
            Matcher matcher = NUMBER.matcher(json).region(index, json.length());
            if (!matcher.lookingAt())
                throw new IllegalArgumentException("invalid number");
            index = matcher.end();
        }
    }
}
