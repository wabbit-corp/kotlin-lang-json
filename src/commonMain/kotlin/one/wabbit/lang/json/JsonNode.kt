package one.wabbit.lang.json

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import one.wabbit.parsing.CharInput
import one.wabbit.parsing.EmptySpan
import one.wabbit.parsing.PosOnlySpan
import one.wabbit.parsing.TextAndPosSpan
import one.wabbit.parsing.TextOnlySpan

/** Explicit parser policy controlling RFC 8259 strictness and nesting bounds. */
data class JsonParseOptions(
    val allowSingleQuotedStrings: Boolean = true,
    val allowPythonLiterals: Boolean = true,
    val allowHexEscapes: Boolean = true,
    val allowLeadingPlus: Boolean = true,
    val allowOptionalCommas: Boolean = true,
    val allowTrailingCommas: Boolean = true,
    val allowUnescapedControlChars: Boolean = true,
    val allowUnicodeWhitespace: Boolean = true,
    val maxDepth: Int = 512,
) {
    init {
        require(maxDepth > 0) { "maxDepth must be > 0, got $maxDepth" }
    }

    companion object {
        /** Lenient JSON dialect supporting legacy extensions (default for backward compatibility). */
        val Lenient: JsonParseOptions = JsonParseOptions()

        /** Strict RFC 8259 JSON dialect with explicit nesting bound. */
        val Strict: JsonParseOptions = JsonParseOptions(
            allowSingleQuotedStrings = false,
            allowPythonLiterals = false,
            allowHexEscapes = false,
            allowLeadingPlus = false,
            allowOptionalCommas = false,
            allowTrailingCommas = false,
            allowUnescapedControlChars = false,
            allowUnicodeWhitespace = false,
        )
    }
}

@Serializable
sealed interface JsonNode<Span> {
    val span: Span

    @Serializable data class Null<Span>(override val span: Span) : JsonNode<Span>

    @Serializable
    data class Boolean<Span>(val value: kotlin.Boolean, override val span: Span) : JsonNode<Span>

    @Serializable
    sealed interface StringLike<Span> : JsonNode<Span> {
        val value: kotlin.String
    }

    // Note: Numbers are represented as strings to avoid precision loss. JSON spec allows for
    // arbitrary precision and
    //       arbitrary range, so we can't represent them as Kotlin numbers easily.
    @Serializable
    data class Number<Span>(override val value: kotlin.String, override val span: Span) :
        StringLike<Span>

    @Serializable
    data class String<Span>(override val value: kotlin.String, override val span: Span) :
        StringLike<Span>

    @Serializable data class Field<Span>(val key: String<Span>, val value: JsonNode<Span>)

    @Serializable
    data class Object<Span>(val fields: List<Field<Span>>, override val span: Span) :
        JsonNode<Span> {
        operator fun get(key: kotlin.String): JsonNode<Span>? =
            fields.find { it.key.value == key }?.value
    }

    @Serializable
    data class Array<Span>(val elements: List<JsonNode<Span>>, override val span: Span) :
        JsonNode<Span> {
        operator fun get(index: Int): JsonNode<Span>? = elements.getOrNull(index)
    }

    fun toJsonElement(): JsonElement =
        when (this) {
            is Null -> JsonNull
            is Boolean -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is String -> JsonPrimitive(value)
            is Object -> JsonObject(fields.associate { it.key.value to it.value.toJsonElement() })
            is Array -> JsonArray(elements.map { it.toJsonElement() })
        }

    enum class Type(val jsonName: kotlin.String) {
        Null("null"),
        Boolean("boolean"),
        Number("number"),
        String("string"),
        Array("array"),
        Object("object"),
    }

    val type: Type
        get() =
            when (this) {
                is Null -> Type.Null
                is Boolean -> Type.Boolean
                is Number -> Type.Number
                is String -> Type.String
                is Array -> Type.Array
                is Object -> Type.Object
            }

    companion object {
        // Follows RFC 8259 when using JsonParseOptions.Strict; supports lenient extensions under JsonParseOptions.Lenient.
        fun <Span> parse(
            input: CharInput<Span>,
            options: JsonParseOptions = JsonParseOptions.Lenient,
        ): JsonNode<Span> = parseJson(input, options)

        fun parseWithTextAndPosSpans(
            input: kotlin.String,
            options: JsonParseOptions = JsonParseOptions.Lenient,
        ): JsonNode<TextAndPosSpan> =
            parseJson(CharInput.withTextAndPosSpans(input), options)

        fun parseWithPosSpans(
            input: kotlin.String,
            options: JsonParseOptions = JsonParseOptions.Lenient,
        ): JsonNode<PosOnlySpan> =
            parseJson(CharInput.withPosOnlySpans(input), options)

        fun parseWithEmptySpans(
            input: kotlin.String,
            options: JsonParseOptions = JsonParseOptions.Lenient,
        ): JsonNode<EmptySpan> =
            parseJson(CharInput.withEmptySpans(input), options)

        fun parseWithTextSpans(
            input: kotlin.String,
            options: JsonParseOptions = JsonParseOptions.Lenient,
        ): JsonNode<TextOnlySpan> =
            parseJson(CharInput.withTextOnlySpans(input), options)

        private fun <Span> CharInput<Span>.fail(message: kotlin.String): Nothing =
            throw Exception("$message at $this")

        private fun <Span> skipSpaces(input: CharInput<Span>, options: JsonParseOptions): Span {
            val start: CharInput.Mark = input.mark()
            while (true) {
                val char = input.current
                val isSpace = when {
                    char == CharInput.EOB -> false
                    options.allowUnicodeWhitespace -> char.isWhitespace()
                    else -> char == ' ' || char == '\t' || char == '\n' || char == '\r'
                }
                if (isSpace) {
                    input.advance()
                } else {
                    return input.capture(start)
                }
            }
        }

        private fun <Span> parseJson(
            input: CharInput<Span>,
            options: JsonParseOptions,
        ): JsonNode<Span> {
            skipSpaces(input, options)
            val node = parseValue(input, options, depth = 0)
            skipSpaces(input, options)
            if (input.current != CharInput.EOB) {
                input.fail("Unexpected character: ${input.current}")
            }
            return node
        }

        private fun <Span> parseValue(
            input: CharInput<Span>,
            options: JsonParseOptions,
            depth: Int,
        ): JsonNode<Span> {
            skipSpaces(input, options)
            return when (input.current) {
                '[' -> parseArray(input, options, depth)
                '{' -> parseObject(input, options, depth)
                '"' -> parseString(input, StringType.DOUBLE, options)
                '\'' -> {
                    if (!options.allowSingleQuotedStrings) {
                        input.fail("Single-quoted strings are not allowed in strict JSON")
                    }
                    parseString(input, StringType.SINGLE, options)
                }
                't',
                'f' -> parseBoolean(input, options)
                'T',
                'F' -> {
                    if (!options.allowPythonLiterals) {
                        input.fail("Unexpected character: ${input.current}")
                    }
                    parseBoolean(input, options)
                }
                'n' -> parseNull(input, options)
                'N' -> {
                    if (!options.allowPythonLiterals) {
                        input.fail("Unexpected character: ${input.current}")
                    }
                    parseNull(input, options)
                }
                in '0'..'9',
                '-' -> parseNumber(input, options)
                '+' -> {
                    if (!options.allowLeadingPlus) {
                        input.fail("Leading '+' sign is not allowed in strict JSON numbers")
                    }
                    parseNumber(input, options)
                }
                else -> input.fail("Unexpected character: ${input.current}")
            }
        }

        private fun <Span> CharInput<Span>.expect(c: kotlin.Char) {
            val ch = current
            if (ch != c) {
                this.fail("Expected '$c', got '$ch'")
            }
            advance()
        }

        private fun <Span> CharInput<Span>.expect(c: kotlin.String) {
            for (cc in c) {
                expect(cc)
            }
        }

        private fun <Span> parseNull(
            input: CharInput<Span>,
            options: JsonParseOptions,
        ): JsonNode.Null<Span> {
            val start = input.mark()
            when (input.current) {
                'n' -> input.expect("null")
                'N' -> input.expect("None")
                else -> input.fail("Expected 'n' or 'N', got '${input.current}'")
            }
            val span = input.capture(start)
            skipSpaces(input, options)
            return JsonNode.Null(span)
        }

        private fun <Span> parseBoolean(
            input: CharInput<Span>,
            options: JsonParseOptions,
        ): JsonNode.Boolean<Span> {
            val start = input.mark()
            val value =
                when (input.current) {
                    't' -> {
                        input.expect("true")
                        true
                    }
                    'f' -> {
                        input.expect("false")
                        false
                    }
                    'T' -> {
                        input.expect("True")
                        true
                    }
                    'F' -> {
                        input.expect("False")
                        false
                    }
                    else -> input.fail("Expected 't' or 'f', got '${input.current}'")
                }

            val span = input.capture(start)
            skipSpaces(input, options)
            return JsonNode.Boolean(value, span)
        }

        private enum class StringType {
            SINGLE,
            DOUBLE,
        }

        private fun <Span> parseString(
            input: CharInput<Span>,
            type: StringType,
            options: JsonParseOptions,
        ): JsonNode.String<Span> {
            val start = input.mark()
            val sb = StringBuilder()

            val quoteChar =
                when (type) {
                    StringType.SINGLE -> '\''
                    StringType.DOUBLE -> '"'
                }

            input.expect(quoteChar)

            while (input.current != quoteChar) {
                if (input.current == CharInput.EOB) {
                    input.fail("Unterminated string literal")
                }
                if (input.current != '\\') {
                    if (!options.allowUnescapedControlChars && input.current.code in 0x00..0x1F) {
                        input.fail("Unescaped control character U+${input.current.code.toString(16).padStart(4, '0')} in string")
                    }
                    sb.append(input.current)
                    input.advance()
                    continue
                }
                input.advance()

                val escaped = input.current
                if (escaped == CharInput.EOB) {
                    input.fail("Unterminated escape sequence in string literal")
                }

                when (escaped) {
                    quoteChar,
                    '\\',
                    '/' -> {
                        sb.append(input.current)
                        input.advance()
                    }

                    'b' -> {
                        sb.append('\b')
                        input.advance()
                    }

                    'f' -> {
                        sb.append('\u000C')
                        input.advance()
                    }

                    'n' -> {
                        sb.append('\n')
                        input.advance()
                    }

                    'r' -> {
                        sb.append('\r')
                        input.advance()
                    }

                    't' -> {
                        sb.append('\t')
                        input.advance()
                    }

                    'u' -> {
                        input.advance()
                        val hex = input.take(4) ?: input.fail("Invalid escape: $escaped")
                        if (
                            hex.length != 4 ||
                                !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
                        ) {
                            input.fail("Invalid escape: $escaped")
                        }
                        sb.append(hex.toInt(16).toChar())
                    }

                    // NOTE: This is a non-standard extension to the JSON spec.
                    'x' -> {
                        if (!options.allowHexEscapes) {
                            input.fail("Hex escape \\x is not allowed in strict JSON")
                        }
                        input.advance()
                        val hex = input.take(2) ?: input.fail("Invalid escape: $escaped")
                        if (
                            hex.length != 2 ||
                                !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
                        ) {
                            input.fail("Invalid escape: $escaped")
                        }
                        sb.append(hex.toInt(16).toChar())
                    }

                    else -> input.fail("Invalid escape: $escaped")
                }
            }
            input.expect(quoteChar)
            val span = input.capture(start)
            skipSpaces(input, options)
            return JsonNode.String(sb.toString(), span)
        }

        private fun <Span> parseArray(
            input: CharInput<Span>,
            options: JsonParseOptions,
            depth: Int,
        ): JsonNode.Array<Span> {
            if (depth >= options.maxDepth) {
                input.fail("Maximum JSON nesting depth (${options.maxDepth}) exceeded")
            }
            val start = input.mark()
            input.expect('[')

            val elements = mutableListOf<JsonNode<Span>>()
            skipSpaces(input, options)
            while (input.current != ']') {
                if (input.current == CharInput.EOB) {
                    input.fail("Unterminated array")
                }

                elements.add(parseValue(input, options, depth + 1))

                if (input.current == ',') {
                    input.advance()
                    skipSpaces(input, options)
                    if (input.current == ']' && !options.allowTrailingCommas) {
                        input.fail("Trailing comma is not allowed in strict JSON array")
                    }
                } else if (input.current != ']') {
                    if (!options.allowOptionalCommas) {
                        input.fail("Expected ',' or ']', got '${input.current}'")
                    }
                    skipSpaces(input, options)
                }
            }

            input.expect(']')
            val span = input.capture(start)
            skipSpaces(input, options)
            return JsonNode.Array(elements, span)
        }

        private fun <Span> parseObject(
            input: CharInput<Span>,
            options: JsonParseOptions,
            depth: Int,
        ): JsonNode.Object<Span> {
            if (depth >= options.maxDepth) {
                input.fail("Maximum JSON nesting depth (${options.maxDepth}) exceeded")
            }
            val start = input.mark()
            input.expect('{')
            val fields = mutableListOf<JsonNode.Field<Span>>()
            skipSpaces(input, options)
            while (input.current != '}') {
                if (input.current == CharInput.EOB) {
                    input.fail("Unterminated object")
                }

                val key =
                    when (input.current) {
                        '"' -> parseString(input, StringType.DOUBLE, options)
                        '\'' -> {
                            if (!options.allowSingleQuotedStrings) {
                                input.fail("Single-quoted object keys are not allowed in strict JSON")
                            }
                            parseString(input, StringType.SINGLE, options)
                        }
                        else -> input.fail("Expected '\"' or '\'', got '${input.current}'")
                    }

                input.expect(':')

                val value = parseValue(input, options, depth + 1)
                fields.add(JsonNode.Field(key, value))

                if (input.current == ',') {
                    input.advance()
                    skipSpaces(input, options)
                    if (input.current == '}' && !options.allowTrailingCommas) {
                        input.fail("Trailing comma is not allowed in strict JSON object")
                    }
                } else if (input.current != '}') {
                    if (!options.allowOptionalCommas) {
                        input.fail("Expected ',' or '}', got '${input.current}'")
                    }
                    skipSpaces(input, options)
                }
            }
            input.expect('}')
            val span = input.capture(start)
            skipSpaces(input, options)
            return JsonNode.Object(fields, span)
        }

        private fun <Span> parseNumber(
            input: CharInput<Span>,
            options: JsonParseOptions,
        ): JsonNode.Number<Span> {
            val start = input.mark()
            val sb = StringBuilder()

            // NOTE: This is a non-standard extension to the JSON spec: leading '+' sign.
            if (input.current == '-' || input.current == '+') {
                if (input.current == '+' && !options.allowLeadingPlus) {
                    input.fail("Leading '+' sign is not allowed in strict JSON numbers")
                }
                if (input.current == '-') sb.append(input.current)
                input.advance()
            }

            // Whole part
            if (input.current == '0') {
                sb.append('0')
                input.advance()
                if (!options.allowOptionalCommas && input.current in '0'..'9') {
                    input.fail("Leading zeros are not allowed in strict JSON numbers")
                }
            } else {
                if (input.current !in '1'..'9') {
                    input.fail("Invalid number: ${input.current}")
                }
                while (input.current in '0'..'9') {
                    sb.append(input.current)
                    input.advance()
                }
            }

            // Fractional part
            if (input.current == '.') {
                sb.append('.')
                input.advance()
                if (input.current !in '0'..'9') {
                    input.fail("Invalid number: ${input.current}")
                }
                while (input.current in '0'..'9') {
                    sb.append(input.current)
                    input.advance()
                }
            }

            // Exponent part
            if (input.current == 'e' || input.current == 'E') {
                sb.append('e')
                input.advance()

                if (input.current == '+' || input.current == '-') {
                    sb.append(input.current)
                    input.advance()
                }

                if (input.current !in '0'..'9') {
                    input.fail("Invalid number: ${input.current}")
                }
                while (input.current in '0'..'9') {
                    sb.append(input.current)
                    input.advance()
                }
            }

            val span = input.capture(start)
            skipSpaces(input, options)
            return JsonNode.Number(sb.toString(), span)
        }
    }
}
