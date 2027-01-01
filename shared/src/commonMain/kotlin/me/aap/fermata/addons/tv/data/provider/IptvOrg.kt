package me.aap.fermata.addons.tv.data.provider

import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.tv_category
import fermata.shared.generated.resources.tv_country
import fermata.shared.generated.resources.tv_language
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.aap.fermata.core.util.http
import org.jetbrains.compose.resources.StringResource

/** [iptv-org](https://github.com/iptv-org/iptv) playlist catalog. */
object IptvOrg {
	enum class Kind(val path: String, val key: String, val title: StringResource) {
		Country("countries", "code", Res.string.tv_country),
		Language("languages", "code", Res.string.tv_language),
		Category("categories", "id", Res.string.tv_category)
	}

	data class Item(val kind: Kind, val code: String, val name: String) {
		val url get() = "https://iptv-org.github.io/iptv/${kind.path}/${code.lowercase()}.m3u"
	}

	private val cache = HashMap<Kind, List<Item>>()

	// shortcut: languages.json lists all ISO 639-3 languages, most have no playlist (404 on open).
	// Upgrade: intersect with streams/channels API if it becomes a problem.
	suspend fun list(kind: Kind): List<Item> = cache[kind] ?: withContext(Dispatchers.IO) {
		Json
			.parseToJsonElement(http.get("https://iptv-org.github.io/api/${kind.path}.json").bodyAsText())
			.jsonArray
			.map {
				val o = it.jsonObject
				Item(kind, o.getValue(kind.key).jsonPrimitive.content, o.getValue("name").jsonPrimitive.content)
			}.sortedBy(Item::name)
	}.also { cache[kind] = it }
}
