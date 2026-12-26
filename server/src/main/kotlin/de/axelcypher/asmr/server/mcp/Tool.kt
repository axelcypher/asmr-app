package de.axelcypher.asmr.server.mcp

import de.axelcypher.asmr.api.SkipDto
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Fehler, den das Modell lesen und beheben kann. */
class ToolException(message: String) : Exception(message)

/** Was ein Tool darf; wird zu den MCP-Annotationen, nach denen Clients und Gateways Rechte vergeben. */
enum class Effect { READ, WRITE, DESTRUCTIVE }

/** Wer ein Tool aufruft: sein Token und die Adresse, unter der er den Server erreicht. */
class Caller(val token: String, val scheme: String, val host: String)

class Param(val name: String, val required: Boolean, val schema: JsonObject)

class Tool(
    val name: String,
    private val description: String,
    private val effect: Effect,
    private val params: List<Param>,
    private val meta: JsonObject? = null,
    val run: suspend (Arguments, Caller) -> List<JsonObject>,
) {
    fun describe(): JsonObject = buildJsonObject {
        put("name", name)
        put("description", description)
        putJsonObject("inputSchema") {
            put("type", "object")
            putJsonObject("properties") { params.forEach { put(it.name, it.schema) } }
            putJsonArray("required") { params.filter { it.required }.forEach { add(it.name) } }
            put("additionalProperties", false)
        }
        putJsonObject("annotations") {
            put("readOnlyHint", effect == Effect.READ)
            put("destructiveHint", effect == Effect.DESTRUCTIVE)
        }
        meta?.let { put("_meta", it) }
    }

    /** Vertippte Namen melden, statt sie still zu übergehen. */
    fun checkNames(arguments: JsonObject) {
        val unknown = arguments.keys - params.map { it.name }.toSet()
        if (unknown.isNotEmpty()) {
            throw ToolException("Unbekannte Parameter: ${unknown.joinToString()}. Möglich sind: ${params.joinToString { it.name }}")
        }
        val missing = params.filter { it.required && (arguments[it.name] ?: JsonNull) is JsonNull }
        if (missing.isNotEmpty()) throw ToolException("Es fehlt: ${missing.joinToString { it.name }}")
        params.forEach { param ->
            val allowed = param.schema["enum"] as? JsonArray ?: return@forEach
            val value = arguments[param.name]?.takeUnless { it is JsonNull } ?: return@forEach
            if (value !in allowed) throw ToolException("${param.name} muss einer dieser Werte sein: ${allowed.joinToString { (it as JsonPrimitive).content }}")
        }
    }
}

/** Typisierter Zugriff auf die Argumente eines Aufrufs; null heißt "nicht angegeben". */
class Arguments(private val values: JsonObject) {

    fun raw(name: String): JsonElement? = values[name]?.takeUnless { it is JsonNull }

    fun string(name: String): String? = typed(name, "Text") { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull }
    fun long(name: String): Long? = typed(name, "eine ganze Zahl") { it.asLong() }
    fun double(name: String): Double? = typed(name, "eine Zahl") { (it as? JsonPrimitive)?.doubleOrNull }
    fun boolean(name: String): Boolean? = typed(name, "true oder false") { (it as? JsonPrimitive)?.booleanOrNull }

    fun strings(name: String): List<String>? = list(name, "eine Liste von Texten") {
        (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull
    }

    fun longs(name: String): List<Long>? = list(name, "eine Liste ganzer Zahlen") { it.asLong() }
    fun doubles(name: String): List<Double>? = list(name, "eine Liste von Zahlen") { (it as? JsonPrimitive)?.doubleOrNull }

    fun levels(name: String): Map<String, Int>? = typed(name, "ein Objekt aus Trigger und Stärke 0 bis 10") { element ->
        (element as? JsonObject)?.mapValues { (_, level) ->
            level.asLong()?.takeIf { it in 0..10 }?.toInt() ?: return@typed null
        }
    }

    fun skips(name: String): List<SkipDto>? = list(name, "eine Liste von Objekten mit startSeconds und endSeconds") { element ->
        val skip = element as? JsonObject ?: return@list null
        SkipDto(
            (skip["startSeconds"] as? JsonPrimitive)?.doubleOrNull ?: return@list null,
            (skip["endSeconds"] as? JsonPrimitive)?.doubleOrNull ?: return@list null,
        )
    }

    fun requireString(name: String) = string(name)!!
    fun requireLong(name: String) = long(name)!!
    fun requireBoolean(name: String) = boolean(name)!!

    private fun JsonElement.asLong(): Long? =
        (this as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.takeIf { d -> d % 1.0 == 0.0 }?.toLong() }

    private fun <T : Any> list(name: String, expected: String, convert: (JsonElement) -> T?): List<T>? =
        typed(name, expected) { element -> (element as? JsonArray)?.map { convert(it) ?: return@typed null } }

    private inline fun <T : Any> typed(name: String, expected: String, convert: (JsonElement) -> T?): T? {
        val element = raw(name) ?: return null
        return convert(element) ?: throw ToolException("$name muss $expected sein")
    }
}

fun text(name: String, description: String, required: Boolean = false, values: List<String>? = null) =
    param(name, "string", description, required) { values?.let { putJsonArray("enum") { it.forEach { v -> add(v) } } } }

fun integer(name: String, description: String, required: Boolean = false) = param(name, "integer", description, required)
fun number(name: String, description: String, required: Boolean = false) = param(name, "number", description, required)
fun flag(name: String, description: String, required: Boolean = false) = param(name, "boolean", description, required)

fun textList(name: String, description: String, required: Boolean = false) = list(name, "string", description, required)
fun integerList(name: String, description: String, required: Boolean = false) = list(name, "integer", description, required)
fun numberList(name: String, description: String, required: Boolean = false) = list(name, "number", description, required)

fun levelMap(name: String, description: String, required: Boolean = false) = param(name, "object", description, required) {
    putJsonObject("additionalProperties") {
        put("type", "integer")
        put("minimum", 0)
        put("maximum", 10)
    }
}

fun skipList(name: String, description: String, required: Boolean = false) = param(name, "array", description, required) {
    putJsonObject("items") {
        put("type", "object")
        putJsonObject("properties") {
            listOf("startSeconds", "endSeconds").forEach { putJsonObject(it) { put("type", "number"); put("minimum", 0) } }
        }
        putJsonArray("required") { add("startSeconds"); add("endSeconds") }
        put("additionalProperties", false)
    }
}

/** Datei, die ein Client wie ChatGPT aus dem Chat übergibt (siehe `openai/fileParams`). */
fun chatFile(name: String, description: String) = param(name, "object", description, required = false) {
    putJsonObject("properties") {
        listOf("download_url", "file_id", "mime_type", "file_name").forEach { putJsonObject(it) { put("type", "string") } }
    }
    putJsonArray("required") { add("download_url"); add("file_id") }
}

private fun list(name: String, type: String, description: String, required: Boolean) =
    param(name, "array", description, required) { putJsonObject("items") { put("type", type) } }

private fun param(
    name: String,
    type: String,
    description: String,
    required: Boolean,
    extra: JsonObjectBuilder.() -> Unit = {},
) = Param(name, required, buildJsonObject {
    put("type", type)
    put("description", description)
    extra()
})

fun textContent(text: String) = buildJsonObject {
    put("type", "text")
    put("text", text)
}

/** [type] ist `audio` oder `image`. */
fun mediaContent(type: String, base64: String, mimeType: String) = buildJsonObject {
    put("type", type)
    put("data", base64)
    put("mimeType", mimeType)
}
