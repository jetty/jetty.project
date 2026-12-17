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

import java.io.Externalizable;
import java.io.IOException;
import java.io.Reader;
import java.lang.reflect.Array;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.eclipse.jetty.util.Loader;
import org.eclipse.jetty.util.TypeUtil;

/**
 * <p>JSON parser and generator.</p>
 * <p>This class provides methods to convert POJOs to and from JSON notation.</p>
 * <p>The mapping from JSON to Java is:</p>
 *
 * <pre>{@code
 *   object --> Map<String, Object>
 *   array  --> Object[]
 *   number --> Double or Long
 *   string --> String
 *   null   --> null
 *   bool   --> Boolean
 * }</pre>
 *
 * <p>The Java to JSON mapping is:</p>
 *
 * <pre>{@code
 *   String --> string
 *   Number --> number
 *   Map    --> object
 *   List   --> array
 *   Array  --> array
 *   null   --> null
 *   Boolean--> boolean
 *   Object --> string (dubious!)
 * }</pre>
 *
 * <p>The interface {@link JSON.Convertible} may be implemented by classes that
 * wish to externalize and initialize specific fields to and from JSON objects.
 * Only directed acyclic graphs of objects are supported.</p>
 * <p>The interface {@link JSON.Generator} may be implemented by classes that
 * know how to render themselves as JSON and the {@link #toJSON(Object)} method
 * will use {@link JSON.Generator#addJSON(Appendable)} to generate the JSON.</p>
 * <p>The class {@link JSON.Literal} may be used to hold pre-generated JSON object.</p>
 * <p>The interface {@link JSON.Convertor} may be implemented to provide
 * converters for objects that may be registered with
 * {@link #addConvertor(Class, Convertor)}.
 * These converters are looked up by class, interface and super class by
 * {@link #getConvertor(Class)}.</p>
 * <p>If a JSON object has a {@code class} field, then a Java class for that
 * name is loaded and the method {@link #convertTo(Class, Map)} is used to find
 * a {@link JSON.Convertor} for that class.</p>
 * <p>The conversion of JSON objects with a {@code class} or {@code x-class} field
 * can be disabled via {@link #setConvertCustomObjects(boolean)}.</p>
 */
public class JSON
{
    // The nesting depth is tracked per thread, since JSON instances are
    // shared, and contextFor() may return a different JSON instance.
    private static final ThreadLocal<int[]> NESTING_DEPTH = ThreadLocal.withInitial(() -> new int[1]);

    private final Map<String, Convertor> _convertors = new ConcurrentHashMap<>();
    private int _stringBufferSize = 1024;
    private Function<List<?>, Object> _arrayConverter = this::defaultArrayConverter;
    private int _nestingMaxDepth = 256;
    private boolean _convertCustomObjects = true;
    private boolean _lenient;

    /**
     * @return the initial stringBuffer size to use when creating JSON strings
     * (default 1024)
     */
    public int getStringBufferSize()
    {
        return _stringBufferSize;
    }

    /**
     * @param stringBufferSize the initial stringBuffer size to use when creating JSON
     * strings (default 1024)
     */
    public void setStringBufferSize(int stringBufferSize)
    {
        _stringBufferSize = stringBufferSize;
    }

    /**
     * @return the nesting maximum depth of JSON objects and arrays when parsing (default 256)
     * @see #setNestingMaxDepth(int)
     */
    public int getNestingMaxDepth()
    {
        return _nestingMaxDepth;
    }

    /**
     * <p>Sets the nesting maximum depth of JSON objects and arrays when parsing.</p>
     *
     * @param nestingMaxDepth the nesting maximum depth of JSON objects and arrays when parsing
     */
    public void setNestingMaxDepth(int nestingMaxDepth)
    {
        if (nestingMaxDepth <= 0)
            throw new IllegalArgumentException("Invalid nestingMaxDepth");
        _nestingMaxDepth = nestingMaxDepth;
    }

    /**
     * @return whether parsing is lenient (default {@code false})
     * @see #setLenient(boolean)
     */
    public boolean isLenient()
    {
        return _lenient;
    }

    /**
     * <p>Sets whether parsing is lenient.</p>
     * <p>By default, parsing is strict and only accepts JSON as defined by
     * <a href="https://www.rfc-editor.org/rfc/rfc8259">RFC 8259</a>.
     * Lenient parsing also accepts the following non-standard JSON:</p>
     * <ul>
     * <li>{@code //} and {@code /* *}{@code /} comments before a value</li>
     * <li>trailing commas in arrays and objects, such as {@code [1,]}</li>
     * <li>the {@code undefined} literal, parsed as {@code null}</li>
     * <li>for {@link #fromJSON(CharSequence)} and {@link #fromJSON(Reader)},
     * content after the JSON value, which is ignored, and an empty or blank
     * input, parsed as {@code null}</li>
     * </ul>
     *
     * @param lenient whether parsing is lenient
     */
    public void setLenient(boolean lenient)
    {
        _lenient = lenient;
    }

    /**
     * @return whether JSON objects with a {@code class} or {@code x-class} field
     * are converted to custom objects when parsing (default {@code true})
     * @see #setConvertCustomObjects(boolean)
     */
    public boolean isConvertCustomObjects()
    {
        return _convertCustomObjects;
    }

    /**
     * <p>Sets whether JSON objects with a {@code class} or {@code x-class} field
     * are converted to custom objects when parsing.</p>
     * <p>When {@code true}, the class named by the {@code class} or {@code x-class}
     * field is loaded, and the JSON object is converted using either the class
     * {@link Convertible} implementation, or a {@link Convertor} registered for
     * that class, or the record canonical constructor.</p>
     * <p>When {@code false}, no class is loaded, and the JSON object is always
     * returned as a {@code Map}, including the {@code class} or {@code x-class}
     * field, that is treated as any other field.
     * This is recommended when parsing JSON from untrusted sources.</p>
     *
     * @param convertCustomObjects whether to convert JSON objects to custom objects when parsing
     */
    public void setConvertCustomObjects(boolean convertCustomObjects)
    {
        _convertCustomObjects = convertCustomObjects;
    }

    private void quotedEscape(Appendable buffer, String input)
    {
        try
        {
            buffer.append('"');
            if (input != null && !input.isEmpty())
                escapeString(buffer, input);
            buffer.append('"');
        }
        catch (IOException e)
        {
            throw new RuntimeException(e);
        }
    }

    /**
     * <p>Escapes the characters of the given {@code input} string into the given buffer.</p>
     *
     * @param buffer the buffer to escape the string into
     * @param input the string to escape
     * @throws IOException if appending to the buffer fails
     * @see #escapeUnicode(Appendable, char)
     */
    public void escapeString(Appendable buffer, String input) throws IOException
    {
        // Default escaping algorithm.
        for (int i = 0; i < input.length(); ++i)
        {
            char c = input.charAt(i);

            // ASCII printable range
            if ((c >= 0x20) && (c <= 0x7E))
            {
                // Special cases for quotation-mark, reverse-solidus, and solidus.
                if ((c == '"') || (c == '\\')
                /* solidus is optional - per Carsten Bormann (IETF)
                   || (c == '/') */)
                {
                    buffer.append('\\').append(c);
                }
                else
                {
                    // ASCII printable (that isn't escaped above).
                    buffer.append(c);
                }
            }
            else
            {
                // All other characters are escaped (in some way).
                // First we deal with the special short-form escaping.
                if (c == '\b') // backspace
                    buffer.append("\\b");
                else if (c == '\f') // form-feed
                    buffer.append("\\f");
                else if (c == '\n') // line feed
                    buffer.append("\\n");
                else if (c == '\r') // carriage return
                    buffer.append("\\r");
                else if (c == '\t') // tab
                    buffer.append("\\t");
                else if (c < 0x20 || c == 0x7F) // all control characters
                {
                    // Default behavior is to encode.
                    buffer.append(String.format("\\u%04x", (int)c));
                }
                else
                {
                    // Optional behavior in JSON spec.
                    escapeUnicode(buffer, c);
                }
            }
        }
    }

    /**
     * <p>Per JSON specification, unicode characters are by default NOT escaped.</p>
     * <p>Overriding this method allows for alternate behavior to escape those
     * with your choice of encoding.</p>
     *
     * <pre>
     * protected void escapeUnicode(Appendable buffer, char c) throws IOException
     * {
     *     // Unicode is backslash-u escaped
     *     buffer.append(String.format("\\u%04x", (int)c));
     * }
     * </pre>
     */
    protected void escapeUnicode(Appendable buffer, char c) throws IOException
    {
        buffer.append(c);
    }

    /**
     * <p>Converts any object to JSON.</p>
     *
     * @param object the object to convert
     * @return the JSON string representation of the object
     * @see #append(Appendable, Object)
     */
    public String toJSON(Object object)
    {
        StringBuilder buffer = new StringBuilder(getStringBufferSize());
        append(buffer, object);
        return buffer.toString();
    }

    /**
     * <p>Appends the given object as JSON to string buffer.</p>
     * <p>This method tests the given object type and calls other
     * appends methods for each object type, see for example
     * {@link #appendMap(Appendable, Map)}.</p>
     *
     * @param buffer the buffer to append to
     * @param object the object to convert to JSON
     */
    public void append(Appendable buffer, Object object)
    {
        try
        {
            if (object == null)
            {
                buffer.append("null");
            }
            // Most likely first
            else if (object instanceof Map<?, ?> map)
            {
                appendMap(buffer, map);
            }
            else if (object instanceof String string)
            {
                appendString(buffer, string);
            }
            else if (object instanceof Number number)
            {
                appendNumber(buffer, number);
            }
            else if (object instanceof Boolean bool)
            {
                appendBoolean(buffer, bool);
            }
            else if (object.getClass().isArray())
            {
                appendArray(buffer, object);
            }
            else if (object instanceof Character)
            {
                appendString(buffer, object.toString());
            }
            else if (object instanceof Convertible convertible)
            {
                appendJSON(buffer, convertible);
            }
            else if (object instanceof Generator generator)
            {
                appendJSON(buffer, generator);
            }
            else
            {
                // Check Convertor before Collection to support JSONCollectionConvertor.
                Convertor convertor = getConvertor(object.getClass());
                if (convertor != null)
                {
                    appendJSON(buffer, convertor, object);
                }
                else if (object instanceof Collection<?> collection)
                {
                    appendArray(buffer, collection);
                }
                else if (object.getClass().isRecord())
                {
                    appendRecord(buffer, object);
                }
                else
                {
                    appendString(buffer, object.toString());
                }
            }
        }
        catch (IOException e)
        {
            throw new RuntimeException(e);
        }
    }

    public void appendNull(Appendable buffer)
    {
        try
        {
            buffer.append("null");
        }
        catch (IOException e)
        {
            throw new RuntimeException(e);
        }
    }

    public void appendJSON(Appendable buffer, Convertor convertor, Object object)
    {
        appendJSON(buffer, new Convertible()
        {
            @Override
            public void fromJSON(Map<String, Object> object)
            {
            }

            @Override
            public void toJSON(Output out)
            {
                convertor.toJSON(object, out);
            }
        });
    }

    public void appendJSON(Appendable buffer, Convertible converter)
    {
        ConvertableOutput out = new ConvertableOutput(buffer);
        converter.toJSON(out);
        out.complete();
    }

    public void appendJSON(Appendable buffer, Generator generator)
    {
        generator.addJSON(buffer);
    }

    public void appendMap(Appendable buffer, Map<?, ?> map)
    {
        try
        {
            buffer.append('{');
            Iterator<? extends Map.Entry<?, ?>> iter = map.entrySet().iterator();
            while (iter.hasNext())
            {
                Map.Entry<?, ?> entry = iter.next();
                quotedEscape(buffer, entry.getKey().toString());
                buffer.append(':');
                append(buffer, entry.getValue());
                if (iter.hasNext())
                    buffer.append(',');
            }
            buffer.append('}');
        }
        catch (IOException e)
        {
            throw new RuntimeException(e);
        }
    }

    public void appendArray(Appendable buffer, Collection<?> collection)
    {
        try
        {
            if (collection == null)
            {
                appendNull(buffer);
                return;
            }

            buffer.append('[');
            Iterator<?> iter = collection.iterator();
            while (iter.hasNext())
            {
                append(buffer, iter.next());
                if (iter.hasNext())
                    buffer.append(',');
            }
            buffer.append(']');
        }
        catch (IOException e)
        {
            throw new RuntimeException(e);
        }
    }

    public void appendArray(Appendable buffer, Object array)
    {
        try
        {
            if (array == null)
            {
                appendNull(buffer);
                return;
            }

            buffer.append('[');
            int length = Array.getLength(array);
            for (int i = 0; i < length; i++)
            {
                if (i != 0)
                    buffer.append(',');
                append(buffer, Array.get(array, i));
            }
            buffer.append(']');
        }
        catch (IOException e)
        {
            throw new RuntimeException(e);
        }
    }

    public void appendBoolean(Appendable buffer, Boolean b)
    {
        try
        {
            if (b == null)
            {
                appendNull(buffer);
                return;
            }
            buffer.append(b ? "true" : "false");
        }
        catch (IOException e)
        {
            throw new RuntimeException(e);
        }
    }

    public void appendNumber(Appendable buffer, Number number)
    {
        try
        {
            if (number == null)
            {
                appendNull(buffer);
                return;
            }
            buffer.append(toJSONNumber(number));
        }
        catch (IOException e)
        {
            throw new RuntimeException(e);
        }
    }

    /**
     * <p>RFC 8259 does not allow non-finite numbers ({@code NaN} and {@code Infinity}),
     * so they cannot be generated.</p>
     * <p>The string form is checked, rather than {@link Number#doubleValue()},
     * so that any {@code Number} type (e.g. {@code DoubleAdder}) is covered,
     * while large {@code BigInteger} or {@code BigDecimal} values, whose
     * {@code doubleValue()} is infinite but that are valid JSON, are allowed.</p>
     *
     * @param number the number to convert
     * @return the JSON representation of the number
     * @throws IllegalArgumentException if the number is non-finite
     */
    private static String toJSONNumber(Number number)
    {
        String string = String.valueOf(number);
        if ("NaN".equals(string) || "Infinity".equals(string) || "-Infinity".equals(string))
            throw new IllegalArgumentException("Non-finite number not allowed in JSON: " + string);
        return string;
    }

    public void appendString(Appendable buffer, String string)
    {
        if (string == null)
        {
            appendNull(buffer);
            return;
        }
        quotedEscape(buffer, string);
    }

    public void appendRecord(Appendable buffer, Object object)
    {
        try
        {
            Class<?> klass = object.getClass();
            buffer.append('{');
            buffer.append("\"class\":\"").append(klass.getName()).append("\"");
            for (RecordComponent component : klass.getRecordComponents())
            {
                buffer.append(',');
                buffer.append("\"").append(component.getName()).append("\":");
                Object value = klass.getMethod(component.getName()).invoke(object);
                append(buffer, value);
            }
            buffer.append('}');
        }
        catch (RuntimeException | Error x)
        {
            throw x;
        }
        catch (Throwable x)
        {
            throw new RuntimeException(x);
        }
    }

    /**
     * <p>Factory method that creates a Map when a JSON representation of {@code {...}} is parsed.</p>
     *
     * @return a new Map representing the JSON object
     */
    protected Map<String, Object> newMap()
    {
        return new HashMap<>();
    }

    /**
     * <p>Every time a JSON array representation {@code [...]} is parsed, this method is called
     * to (possibly) return a different JSON instance (for example configured with different
     * converters) to parse the array items.</p>
     *
     * @return a JSON instance to parse array items
     */
    protected JSON contextForArray()
    {
        return this;
    }

    /**
     * <p>Every time a JSON object field representation {@code {"name": value}} is parsed,
     * this method is called to (possibly) return a different JSON instance (for example
     * configured with different converters) to parse the object field.</p>
     *
     * @param field the field name
     * @return a JSON instance to parse the object field
     */
    protected JSON contextFor(String field)
    {
        return this;
    }

    protected Object convertTo(Class<?> type, Map<String, Object> map)
    {
        Convertible convertible = toConvertible(type);
        if (convertible != null)
        {
            convertible.fromJSON(map);
            return convertible;
        }

        Convertor convertor = getConvertor(type);
        if (convertor != null)
            return convertor.fromJSON(map);

        if (type.isRecord())
            return AsyncJSON.toRecord(type, map);

        return map;
    }

    private Convertible toConvertible(Class<?> klass)
    {
        try
        {
            if (Convertible.class.isAssignableFrom(klass))
                return (Convertible)klass.getConstructor().newInstance();
            return null;
        }
        catch (Throwable x)
        {
            return null;
        }
    }

    /**
     * <p>Registers a {@link Convertor} for the given class.</p>
     *
     * @param forClass the class the convertor applies to
     * @param convertor the convertor for the class
     */
    public void addConvertor(Class<?> forClass, Convertor convertor)
    {
        addConvertorFor(forClass.getName(), convertor);
    }

    /**
     * <p>Registers a {@link JSON.Convertor} for a named class.</p>
     *
     * @param name the name of the class the convertor applies to
     * @param convertor the convertor for the class
     */
    public void addConvertorFor(String name, Convertor convertor)
    {
        _convertors.put(name, convertor);
    }

    /**
     * <p>Unregisters a {@link Convertor} for a class.</p>
     *
     * @param forClass the class the convertor applies to
     * @return the convertor for the class
     */
    public Convertor removeConvertor(Class<?> forClass)
    {
        return removeConvertorFor(forClass.getName());
    }

    /**
     * <p>Unregisters a {@link Convertor} for a named class.</p>
     *
     * @param name the name of the class the convertor applies to
     * @return the convertor for the class
     */
    public Convertor removeConvertorFor(String name)
    {
        return _convertors.remove(name);
    }

    /**
     * <p>Looks up a convertor for a class.</p>
     * <p>If no match is found for the class, then the interfaces
     * for the class are tried.
     * If still no match is found, then the super class and its
     * interfaces are tried iteratively.</p>
     *
     * @param forClass the class to look up the convertor
     * @return a {@link JSON.Convertor} or null if none was found for the class
     */
    protected Convertor getConvertor(Class<?> forClass)
    {
        Class<?> cls = forClass;
        while (cls != null)
        {
            Convertor convertor = _convertors.get(cls.getName());
            if (convertor != null)
                return convertor;
            Class<?>[] intfs = cls.getInterfaces();
            for (Class<?> intf : intfs)
            {
                convertor = _convertors.get(intf.getName());
                if (convertor != null)
                    return convertor;
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    /**
     * <p>Looks up a convertor for a class name.</p>
     *
     * @param name name of the class to look up the convertor
     * @return a {@link JSON.Convertor} or null if none were found.
     */
    public Convertor getConvertorFor(String name)
    {
        return _convertors.get(name);
    }

    /**
     * @return the function to customize the Java representation of JSON arrays
     * @see #setArrayConverter(Function)
     */
    public Function<List<?>, Object> getArrayConverter()
    {
        return _arrayConverter;
    }

    /**
     * <p>Sets the function to convert JSON arrays from their default Java
     * representation, a {@code List<Object>}, to another Java data structure
     * such as an {@code Object[]}.</p>
     *
     * @param arrayConverter the function to customize the Java representation of JSON arrays
     * @see #getArrayConverter()
     */
    public void setArrayConverter(Function<List<?>, Object> arrayConverter)
    {
        _arrayConverter = Objects.requireNonNull(arrayConverter);
    }

    /**
     * <p>Parses the given JSON source into an object.</p>
     * <p>Although the JSON specification does not allow comments (of any kind)
     * this method optionally strips out outer comments of this form:</p>
     * <pre>
     * // An outer comment line.
     * /&#42; Another outer comment, multiline.
     * // Yet another comment line.
     * {
     *     "name": "the real JSON"
     * }
     * &#42;/ End of outer comment, multiline.
     * </pre>
     *
     * @param source the JSON source to parse
     * @param stripOuterComment whether to strip outer comments
     * @return the object constructed from the JSON string representation
     */
    public Object parse(Source source, boolean stripOuterComment)
    {
        int commentState = 0; // 0=no comment, 1="/", 2="/*", 3="/* *" -1="//"
        if (!stripOuterComment)
            return parse(source);

        int stripState = 1; // 0=no strip, 1=wait for /*, 2= wait for */

        Object o = null;
        while (source.hasNext())
        {
            char c = source.peek();

            // Handle // or /* comment.
            if (commentState == 1)
            {
                switch (c)
                {
                    case '/':
                        commentState = -1;
                        break;
                    case '*':
                        commentState = 2;
                        if (stripState == 1)
                        {
                            commentState = 0;
                            stripState = 2;
                        }
                        break;
                    default:
                        break;
                }
            }
            // Handle /* C style */ comment.
            else if (commentState > 1)
            {
                switch (c)
                {
                    case '*':
                        commentState = 3;
                        break;
                    case '/':
                        if (commentState == 3)
                        {
                            commentState = 0;
                            if (stripState == 2)
                                return o;
                        }
                        break;
                    default:
                        commentState = 2;
                        break;
                }
            }
            // Handle // comment.
            else if (commentState < 0)
            {
                switch (c)
                {
                    case '\r':
                    case '\n':
                        commentState = 0;
                        break;
                    default:
                        break;
                }
            }
            // Handle unknown.
            else
            {
                if (!Character.isWhitespace(c))
                {
                    if (c == '/')
                        commentState = 1;
                    else if (c == '*')
                        commentState = 3;
                    else if (o == null)
                    {
                        o = parse(source);
                        continue;
                    }
                }
            }

            source.next();
        }

        return o;
    }

    /**
     * <p>Parses the given JSON string into an object.</p>
     *
     * @param string the JSON string to parse
     * @return the object constructed from the JSON string representation
     */
    public Object fromJSON(CharSequence string)
    {
        return parseDocument(new StringSource(string));
    }

    /**
     * <p>Parses the JSON from the given Reader into an object.</p>
     *
     * @param reader the Reader to read the JSON from
     * @return the object constructed from the JSON string representation
     */
    public Object fromJSON(Reader reader)
    {
        return parseDocument(new ReaderSource(reader));
    }

    private Object parseDocument(Source source)
    {
        if (isLenient())
            return parse(source);
        // RFC 8259 section 2: a JSON text is exactly one value,
        // optionally surrounded by whitespace.
        skipWhitespace(source);
        if (!source.hasNext())
            throw new IllegalStateException("no JSON value in " + source);
        Object result = parse(source);
        skipWhitespace(source);
        if (source.hasNext())
            throw new IllegalStateException("unexpected '" + source.peek() + "' after JSON value in " + source);
        return result;
    }

    private static void skipWhitespace(Source source)
    {
        while (source.hasNext() && isWhitespace(source.peek()))
        {
            source.next();
        }
    }

    /**
     * @param c the character to test
     * @return whether the character is whitespace as defined by RFC 8259
     */
    private static boolean isWhitespace(char c)
    {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r';
    }

    /**
     * <p>Parses the given JSON source into an object.</p>
     * <p>Although the JSON specification does not allow comments (of any kind)
     * this method strips out initial comments of this form,
     * if {@link #isLenient() lenient}:</p>
     * <pre>
     * // An initial comment line.
     * /&#42; An initial
     *    multiline comment &#42;/
     * {
     *     "name": "foo"
     * }
     * </pre>
     * <p>This method detects the object type and calls other
     * parse methods for each object type, see for example
     * {@link #parseArray(Source)}.</p>
     *
     * @param source the JSON source to parse
     * @return the object constructed from the JSON string representation
     */
    public Object parse(Source source)
    {
        int commentState = 0; // 0=no comment, 1="/", 2="/*", 3="/* *" -1="//"

        while (source.hasNext())
        {
            char c = source.peek();

            // Handle // or /* comment.
            if (commentState == 1)
            {
                switch (c)
                {
                    case '/':
                        commentState = -1;
                        break;
                    case '*':
                        commentState = 2;
                        break;
                    default:
                        break;
                }
            }
            // Handle /* C Style */ comment.
            else if (commentState > 1)
            {
                switch (c)
                {
                    case '*':
                        commentState = 3;
                        break;
                    case '/':
                        if (commentState == 3)
                            commentState = 0;
                        break;
                    default:
                        commentState = 2;
                        break;
                }
            }
            // Handle // comment.
            else if (commentState < 0)
            {
                switch (c)
                {
                    case '\r':
                    case '\n':
                        commentState = 0;
                        break;
                    default:
                        break;
                }
            }
            // Handle unknown.
            else
            {
                switch (c)
                {
                    case '{':
                    case '[':
                        return parseNested(source, c);
                    case '"':
                        return parseString(source);
                    case '-':
                        return parseNumber(source);
                    case 'n':
                        complete("null", source);
                        return null;
                    case 't':
                        complete("true", source);
                        return Boolean.TRUE;
                    case 'f':
                        complete("false", source);
                        return Boolean.FALSE;
                    case 'u':
                        if (!isLenient())
                            return handleUnknown(source, c);
                        complete("undefined", source);
                        return null;
                    case '/':
                        if (!isLenient())
                            return handleUnknown(source, c);
                        commentState = 1;
                        break;
                    default:
                        if (c >= '0' && c <= '9')
                            return parseNumber(source);
                        else if (isWhitespace(c))
                            break;
                        return handleUnknown(source, c);
                }
            }
            source.next();
        }

        return null;
    }

    private Object parseNested(Source source, char c)
    {
        int[] depth = NESTING_DEPTH.get();
        int nestingMaxDepth = getNestingMaxDepth();
        if (depth[0] >= nestingMaxDepth)
            throw new IllegalStateException("max nesting depth " + nestingMaxDepth + " exceeded in " + source);
        ++depth[0];
        try
        {
            return c == '{' ? parseObject(source) : parseArray(source);
        }
        finally
        {
            --depth[0];
        }
    }

    protected Object handleUnknown(Source source, char c)
    {
        throw new IllegalStateException("unknown char '" + c + "'(" + (int)c + ") in " + source);
    }

    protected Object parseObject(Source source)
    {
        if (source.next() != '{')
            throw new IllegalStateException();

        Map<String, Object> map = newMap();
        char next = seekTo("\"}", source);
        while (source.hasNext())
        {
            if (next == '}')
            {
                source.next();
                break;
            }

            String name = parseString(source);
            seekTo(':', source);
            source.next();

            Object value = contextFor(name).parse(source);
            map.put(name, value);

            seekTo(",}", source);
            next = source.next();
            if (next == '}')
                break;
            // After a comma, only lenient parsing allows a closing brace.
            next = seekTo(isLenient() ? "\"}" : "\"", source);
        }

        if (!isConvertCustomObjects())
            return map;

        String className = (String)map.get("x-class");
        if (className == null)
            className = (String)map.get("class");
        if (className != null)
        {
            try
            {
                Class<?> klass = Loader.loadClass(className);
                return convertTo(klass, map);
            }
            catch (ClassNotFoundException ignored)
            {
            }
        }

        return map;
    }

    private Object defaultArrayConverter(List<?> list)
    {
        return list.toArray();
    }

    protected Object parseArray(Source source)
    {
        if (source.next() != '[')
            throw new IllegalStateException();

        int size = 0;
        List<Object> list = null;
        Object item = null;
        boolean comma = true;
        while (source.hasNext())
        {
            char c = source.peek();
            switch (c)
            {
                case ']':
                    // After a comma, only lenient parsing allows a closing bracket.
                    if (comma && size > 0 && !isLenient())
                        throw new IllegalStateException("unexpected ']' after ',' in " + source);
                    source.next();
                    switch (size)
                    {
                        case 0:
                            list = Collections.emptyList();
                            break;
                        case 1:
                            list = Collections.singletonList(item);
                            break;
                        default:
                            break;
                    }
                    return getArrayConverter().apply(list);

                case ',':
                    if (comma)
                        throw new IllegalStateException();
                    comma = true;
                    source.next();
                    break;

                default:
                    if (isWhitespace(c))
                    {
                        source.next();
                    }
                    else
                    {
                        if (!comma)
                            throw new IllegalStateException("missing ',' before '" + c + "' in " + source);
                        comma = false;
                        if (size++ == 0)
                        {
                            item = contextForArray().parse(source);
                        }
                        else if (list == null)
                        {
                            list = new ArrayList<>();
                            list.add(item);
                            item = contextForArray().parse(source);
                            list.add(item);
                            item = null;
                        }
                        else
                        {
                            item = contextForArray().parse(source);
                            list.add(item);
                            item = null;
                        }
                    }
                    break;
            }
        }

        throw new IllegalStateException("unexpected end of array");
    }

    protected String parseString(Source source)
    {
        if (source.next() != '"')
            throw new IllegalStateException();

        StringBuilder b = null;
        char[] scratch = source.scratchBuffer();
        if (scratch != null)
        {
            int i = 0;
            while (source.hasNext())
            {
                if (i >= scratch.length)
                {
                    // We have filled the scratch buffer, so we must
                    // use the StringBuffer for a large string.
                    b = new StringBuilder(scratch.length * 2);
                    b.append(scratch, 0, i);
                    break;
                }

                char c = source.next();
                if (c == '"')
                {
                    // Return string that fits within scratch buffer
                    return new String(scratch, 0, i);
                }
                scratch[i++] = c == '\\' ? parseEscape(source) : checkStringChar(c, source);
            }

            if (b == null)
                throw new IllegalStateException("unterminated string in " + source);
        }
        else
        {
            b = new StringBuilder(getStringBufferSize());
        }

        // parse large string into string buffer
        StringBuilder builder = b;
        while (source.hasNext())
        {
            char c = source.next();
            if (c == '"')
                return builder.toString();
            builder.append(c == '\\' ? parseEscape(source) : checkStringChar(c, source));
        }
        throw new IllegalStateException("unterminated string in " + source);
    }

    private static char checkStringChar(char c, Source source)
    {
        // RFC 8259 section 7: control characters must be escaped.
        if (c < 0x20)
            throw new IllegalStateException("unescaped control character " + (int)c + " in " + source);
        return c;
    }

    private static char parseEscape(Source source)
    {
        if (!source.hasNext())
            throw new IllegalStateException("unterminated string in " + source);
        char c = source.next();
        return switch (c)
        {
            case '"', '\\', '/' -> c;
            case 'b' -> '\b';
            case 'f' -> '\f';
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            case 'u' -> (char)((parseHexDigit(source) << 12) + (parseHexDigit(source) << 8) + (parseHexDigit(source) << 4) + parseHexDigit(source));
            default -> throw new IllegalStateException("invalid escape '\\" + c + "' in " + source);
        };
    }

    private static int parseHexDigit(Source source)
    {
        if (!source.hasNext())
            throw new IllegalStateException("unterminated string in " + source);
        char c = source.next();
        if (c >= '0' && c <= '9')
            return c - '0';
        if (c >= 'a' && c <= 'f')
            return c - 'a' + 10;
        if (c >= 'A' && c <= 'F')
            return c - 'A' + 10;
        throw new IllegalStateException("invalid hex digit '" + c + "' in " + source);
    }

    protected Number parseNumber(Source source)
    {
        boolean minus = false;
        boolean digits = false;
        long number = 0;
        StringBuilder buffer = null;
        NumberState state = null;

        longLoop:
        while (source.hasNext())
        {
            char c = source.peek();
            switch (c)
            {
                case '0':
                case '1':
                case '2':
                case '3':
                case '4':
                case '5':
                case '6':
                case '7':
                case '8':
                case '9':
                    // A zero integer part cannot be followed by other digits, for example 01.
                    if (digits && number == 0)
                        throw new IllegalStateException("bad number in " + source);
                    int digit = c - '0';
                    // The magnitude is accumulated as an unsigned long,
                    // so that it can reach 2^63 for Long.MIN_VALUE.
                    long limit = minus ? Long.MIN_VALUE : Long.MAX_VALUE;
                    if (Long.compareUnsigned(number, Long.divideUnsigned(limit - digit, 10)) > 0)
                    {
                        // Too large for a long, parse it as a double.
                        buffer = newDoubleBuffer(minus, number);
                        buffer.append(c);
                        source.next();
                        state = NumberState.INTEGER;
                        break longLoop;
                    }
                    number = number * 10 + digit;
                    digits = true;
                    source.next();
                    break;
                case '-':
                    // Only one leading minus sign, for example not 0-5 or --5.
                    if (digits || minus)
                        throw new IllegalStateException("bad number in " + source);
                    minus = true;
                    source.next();
                    break;
                case '+':
                    // A plus sign is only allowed in the exponent.
                    throw new IllegalStateException("bad number in " + source);
                case '.':
                case 'e':
                case 'E':
                    // A sign without integer digits, for example -.5 or -e5.
                    if (!digits)
                        throw new IllegalStateException("bad number in " + source);
                    buffer = newDoubleBuffer(minus, number);
                    buffer.append(c);
                    source.next();
                    state = c == '.' ? NumberState.FRACTION_START : NumberState.EXPONENT_START;
                    break longLoop;
                default:
                    break longLoop;
            }
        }

        if (buffer == null)
        {
            // A sign without digits, for example -NaN or -Infinity.
            if (!digits)
                throw new IllegalStateException("bad number in " + source);
            return minus ? -1 * number : number;
        }

        // RFC 8259 section 6: [ "." 1*DIGIT ] [ ( "e" / "E" ) [ "-" / "+" ] 1*DIGIT ]
        doubleLoop:
        while (source.hasNext())
        {
            char c = source.peek();
            switch (c)
            {
                case '0':
                case '1':
                case '2':
                case '3':
                case '4':
                case '5':
                case '6':
                case '7':
                case '8':
                case '9':
                    state = switch (state)
                    {
                        case FRACTION_START -> NumberState.FRACTION;
                        case EXPONENT_START, EXPONENT_SIGN -> NumberState.EXPONENT;
                        default -> state;
                    };
                    break;
                case '.':
                    if (state != NumberState.INTEGER)
                        throw new IllegalStateException("bad number in " + source);
                    state = NumberState.FRACTION_START;
                    break;
                case 'e':
                case 'E':
                    if (state != NumberState.INTEGER && state != NumberState.FRACTION)
                        throw new IllegalStateException("bad number in " + source);
                    state = NumberState.EXPONENT_START;
                    break;
                case '-':
                case '+':
                    if (state != NumberState.EXPONENT_START)
                        throw new IllegalStateException("bad number in " + source);
                    state = NumberState.EXPONENT_SIGN;
                    break;
                default:
                    break doubleLoop;
            }
            buffer.append(c);
            source.next();
        }
        // A fraction or an exponent must have at least one digit, for example not 1. or 1e.
        if (state != NumberState.INTEGER && state != NumberState.FRACTION && state != NumberState.EXPONENT)
            throw new IllegalStateException("bad number in " + source);
        // A syntactically valid number may still overflow a double (e.g. "1e999"),
        // but RFC 8259 does not allow non-finite numbers.
        double result = Double.parseDouble(buffer.toString());
        if (!Double.isFinite(result))
            throw new IllegalStateException("number out of range in " + source);
        return result;
    }

    private enum NumberState
    {
        INTEGER, FRACTION_START, FRACTION, EXPONENT_START, EXPONENT_SIGN, EXPONENT
    }

    private static StringBuilder newDoubleBuffer(boolean minus, long magnitude)
    {
        StringBuilder buffer = new StringBuilder(32);
        if (minus)
            buffer.append('-');
        buffer.append(Long.toUnsignedString(magnitude));
        return buffer;
    }

    protected void seekTo(char seek, Source source)
    {
        while (source.hasNext())
        {
            char c = source.peek();
            if (c == seek)
                return;

            if (!isWhitespace(c))
                throw new IllegalStateException("Unexpected '" + c + " while seeking '" + seek + "'");
            source.next();
        }

        throw new IllegalStateException("Expected '" + seek + "'");
    }

    protected char seekTo(String seek, Source source)
    {
        while (source.hasNext())
        {
            char c = source.peek();
            if (seek.indexOf(c) >= 0)
                return c;

            if (!isWhitespace(c))
                throw new IllegalStateException("Unexpected '" + c + "' while seeking one of '" + seek + "'");
            source.next();
        }

        throw new IllegalStateException("Expected one of '" + seek + "'");
    }

    protected static void complete(String seek, Source source)
    {
        int i = 0;
        while (source.hasNext() && i < seek.length())
        {
            char c = source.next();
            if (c != seek.charAt(i++))
                throw new IllegalStateException("Unexpected '" + c + " while seeking  \"" + seek + "\"");
        }

        if (i < seek.length())
            throw new IllegalStateException("Expected \"" + seek + "\"");
    }

    private final class ConvertableOutput implements Output
    {
        private final Appendable _buffer;
        private char c = '{';

        private ConvertableOutput(Appendable buffer)
        {
            _buffer = buffer;
        }

        public void complete()
        {
            try
            {
                if (c == '{')
                    _buffer.append("{}");
                else if (c != 0)
                    _buffer.append("}");
            }
            catch (IOException e)
            {
                throw new RuntimeException(e);
            }
        }

        @Override
        public void add(Object obj)
        {
            if (c == 0)
                throw new IllegalStateException();
            append(_buffer, obj);
            c = 0;
        }

        @Override
        public void add(String name, Object value)
        {
            try
            {
                if (c == 0)
                    throw new IllegalStateException();
                _buffer.append(c);
                quotedEscape(_buffer, name);
                _buffer.append(':');
                append(_buffer, value);
                c = ',';
            }
            catch (IOException e)
            {
                throw new RuntimeException(e);
            }
        }

        @Override
        public void add(String name, double value)
        {
            try
            {
                if (c == 0)
                    throw new IllegalStateException();
                _buffer.append(c);
                quotedEscape(_buffer, name);
                _buffer.append(':');
                appendNumber(_buffer, value);
                c = ',';
            }
            catch (IOException e)
            {
                throw new RuntimeException(e);
            }
        }

        @Override
        public void add(String name, long value)
        {
            try
            {
                if (c == 0)
                    throw new IllegalStateException();
                _buffer.append(c);
                quotedEscape(_buffer, name);
                _buffer.append(':');
                appendNumber(_buffer, value);
                c = ',';
            }
            catch (IOException e)
            {
                throw new RuntimeException(e);
            }
        }

        @Override
        public void add(String name, boolean value)
        {
            try
            {
                if (c == 0)
                    throw new IllegalStateException();
                _buffer.append(c);
                quotedEscape(_buffer, name);
                _buffer.append(':');
                appendBoolean(_buffer, value ? Boolean.TRUE : Boolean.FALSE);
                c = ',';
            }
            catch (IOException e)
            {
                throw new RuntimeException(e);
            }
        }

        @Override
        public void addClass(Class<?> type)
        {
            try
            {
                if (c == 0)
                    throw new IllegalStateException();
                _buffer.append(c);
                _buffer.append("\"class\":");
                append(_buffer, type.getName());
                c = ',';
            }
            catch (IOException e)
            {
                throw new RuntimeException(e);
            }
        }
    }

    /**
     * <p>A generic source for a JSON representation.</p>
     */
    public interface Source
    {
        boolean hasNext();

        char next();

        char peek();

        char[] scratchBuffer();
    }

    /**
     * <p>An in-memory source for a JSON string.</p>
     */
    public static class StringSource implements Source
    {
        private final CharSequence string;
        private int index;
        private char[] scratch;

        public StringSource(CharSequence s)
        {
            string = s;
        }

        @Override
        public boolean hasNext()
        {
            if (index < string.length())
                return true;
            scratch = null;
            return false;
        }

        @Override
        public char next()
        {
            return string.charAt(index++);
        }

        @Override
        public char peek()
        {
            return string.charAt(index);
        }

        @Override
        public char[] scratchBuffer()
        {
            if (scratch == null)
                scratch = new char[string.length()];
            return scratch;
        }

        @Override
        public String toString()
        {
            return "%s@%x[index=%d,length=%d]".formatted(TypeUtil.toShortName(getClass()), hashCode(), index, string.length());
        }
    }

    /**
     * <p>A Reader source for a JSON string.</p>
     */
    public static class ReaderSource implements Source
    {
        private Reader _reader;
        private int _next = -1;
        private char[] scratch;

        public ReaderSource(Reader r)
        {
            _reader = r;
        }

        public void setReader(Reader reader)
        {
            _reader = reader;
            _next = -1;
        }

        @Override
        public boolean hasNext()
        {
            getNext();
            if (_next < 0)
            {
                scratch = null;
                return false;
            }
            return true;
        }

        @Override
        public char next()
        {
            getNext();
            char c = (char)_next;
            _next = -1;
            return c;
        }

        @Override
        public char peek()
        {
            getNext();
            return (char)_next;
        }

        private void getNext()
        {
            if (_next < 0)
            {
                try
                {
                    _next = _reader.read();
                }
                catch (IOException e)
                {
                    throw new RuntimeException(e);
                }
            }
        }

        @Override
        public char[] scratchBuffer()
        {
            if (scratch == null)
                scratch = new char[1024];
            return scratch;
        }
    }

    /**
     * JSON Output class for use by {@link Convertible}.
     */
    public interface Output
    {
        public void addClass(Class<?> c);

        public void add(Object obj);

        public void add(String name, Object value);

        public void add(String name, double value);

        public void add(String name, long value);

        public void add(String name, boolean value);
    }

    /**
     * <p>JSON Convertible object.</p>
     * <p>Classes can implement this interface in a similar way to the
     * {@link Externalizable} interface is used to allow classes to
     * provide their own serialization mechanism.</p>
     * <p>A JSON.Convertible object may be written to a JSONObject or
     * initialized from a Map of field names to values.</p>
     * <p>If the JSON is to be convertible back to an Object, then the method
     * {@link Output#addClass(Class)} must be called from within
     * {@link #toJSON(Output)}.</p>
     */
    public interface Convertible
    {
        public void toJSON(Output out);

        public void fromJSON(Map<String, Object> object);
    }

    /**
     * <p>JSON Convertor.</p>
     * <p>Implementations provide convertors for objects that may be
     * registered with {@link #addConvertor(Class, Convertor)}.
     * These convertors are looked up by class, interfaces and super class
     * by {@link JSON#getConvertor(Class)}.
     * Convertors should be used when the classes to be converted cannot
     * implement {@link Convertible} or {@link Generator}.</p>
     */
    public interface Convertor
    {
        public void toJSON(Object obj, Output out);

        public Object fromJSON(Map<String, Object> object);
    }

    /**
     * <p>JSON Generator.</p>
     * <p>Implemented by classes that can add their own JSON representation
     * directly to a StringBuffer.
     * This is useful for object instances that are frequently
     * converted and wish to avoid multiple conversions, as the result of
     * the generation may be cached.</p>
     */
    public interface Generator
    {
        public void addJSON(Appendable buffer);
    }

    /**
     * <p>A Literal JSON generator.</p>
     * <p>A utility instance of {@link JSON.Generator}
     * that holds a pre-generated string on JSON text.</p>
     */
    public static class Literal implements Generator
    {
        private final String _json;

        /**
         * Constructs a literal JSON instance.
         *
         * @param json a literal JSON string
         */
        public Literal(String json)
        {
            _json = json;
        }

        @Override
        public String toString()
        {
            return _json;
        }

        @Override
        public void addJSON(Appendable buffer)
        {
            try
            {
                buffer.append(_json);
            }
            catch (IOException e)
            {
                throw new RuntimeException(e);
            }
        }
    }

    public String toJSON(final Object o, String ident)
    {
        return toString(o, ident, 0);
    }

    private String toString(final Object o, String ident, int nest)
    {
        StringBuilder sb = new StringBuilder();
        sb.ensureCapacity(9);
        HashMap<String, ?> hm;

        try
        {
            hm = (HashMap<String, ?>)o;
        }
        catch (ClassCastException e)
        {
            throw new ClassCastException("The given object is instance of " + o.getClass());
        }
        sb.append('{');
        boolean isCommaNeede = false;
        for (Entry<String, ?> entry : hm.entrySet())
        {
            if (isCommaNeede)
            {
                sb.append(", ");
            }

            sb.append('\n');
            putIndent(sb, ident, nest + 1);
            quotedEscape(sb, entry.getKey());
            sb.append(": ");
            putIndent(sb, ident, 0);

            Object value = entry.getValue();
            if (value == null)
            {
                sb.append(value);
                isCommaNeede = true;
                continue;
            }
            if (value instanceof Boolean b)
            {
                sb.append(b);
                isCommaNeede = true;
                continue;
            }
            if (value instanceof Number n)
            {
                sb.append(toJSONNumber(n));
                isCommaNeede = true;
                continue;
            }
            if (value instanceof String s)
            {
                quotedEscape(sb, s);
                isCommaNeede = true;
                continue;
            }
            if (value instanceof HashMap<?, ?> valueMap)
            {
                if (valueMap.isEmpty())
                {
                    sb.append("{}");
                    isCommaNeede = true;
                    continue;
                }
                else
                {
                    String v = toString(value, ident, nest + 1);
                    sb.append(v);
                    putIndent(sb, ident, nest + 1);
                }
                sb.append('}');
                isCommaNeede = true;
                continue;
            }

            if (value instanceof Object[] a)
            {
                sb.append(parseArray(a));
                isCommaNeede = true;
                continue;
            }

            sb.append(value);
            isCommaNeede = true;
        }

        sb.append('\n');
        // Zero value means it is the most outermost nest
        if (nest == 0)
        {
            sb.append('}');
        }
        return sb.toString();
    }

    private String parseArray(Object[] o)
    {
        StringBuilder builder = new StringBuilder();
        builder.append('[');
        for (int i = 0; i < o.length; i++)
        {
            if (i > 0)
                builder.append(", ");
            append(builder, o[i]);
        }
        builder.append(']');
        return builder.toString();
    }

    private void putIndent(StringBuilder sb, String ident, int indentFactor)
    {
        for (; indentFactor > 0; indentFactor--)
        {
            sb.append(ident);
        }
    }
}
