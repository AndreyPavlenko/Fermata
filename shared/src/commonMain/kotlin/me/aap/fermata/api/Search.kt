package me.aap.fermata.api

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer

/** Arguments of a search tool. */
interface SearchArgs {
	val limit: Int
}

@Serializable
class SearchResult<H>(
	val items: List<H>,
	/** False if cut by the limit or the timeout. */
	val complete: Boolean
)

/** A searcher contributed to the assistant as the tool `search_<id>`; [description] tells what is searched and what a hit contains. Cut at `limit` (1-100) hits or 10 s. */
inline fun <reified A : SearchArgs, reified H> searchTool(
	id: String,
	description: String,
	noinline search: suspend (A) -> Flow<H>
): Tool<A, SearchResult<H>> = searchTool(id, description, serializer<A>(), serializer<H>(), search)

fun <A : SearchArgs, H> searchTool(
	id: String,
	description: String,
	args: KSerializer<A>,
	hit: KSerializer<H>,
	search: suspend (A) -> Flow<H>
): Tool<A, SearchResult<H>> =
	Tool("search_$id", description, args, SearchResult.serializer(hit), readOnly = true) { a ->
		// Not presized: the limit comes from the model and is validated by collectCapped.
		val hits = mutableListOf<H>()
		val done = search(a).collectCapped(a.limit) { hits += it }
		SearchResult(hits, done && hits.size < a.limit)
	}

/** Collects at most [limit] (1-100) items within 10 s; false on the timeout. */
suspend fun <H> Flow<H>.collectCapped(limit: Int, action: suspend (H) -> Unit): Boolean {
	require(limit in 1..100) { "limit must be 1..100" }
	return withTimeoutOrNull(10.seconds) {
		take(limit).collect(action)
		true
	} == true
}
