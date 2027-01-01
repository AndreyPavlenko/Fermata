package me.aap.fermata.ui.component

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** [count] items loaded by [PAGE]-sized pages through [load]; at most [PAGES] pages are kept in memory. */
class PagedList<T>(val count: Int, private val load: suspend (offset: Int, limit: Int) -> List<T>) {
	private val mutex = Mutex()
	private val pages =
		object : LinkedHashMap<Int, List<T>>(PAGES, 0.75f, true) {
			override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, List<T>>) = size > PAGES
		}

	fun peek(i: Int): T? {
		if (!mutex.tryLock()) return null
		return try {
			pages[i / PAGE]?.getOrNull(i % PAGE)
		} finally {
			mutex.unlock()
		}
	}

	suspend fun get(i: Int): T? = mutex.withLock {
		val p = i / PAGE
		(pages[p] ?: load(p * PAGE, PAGE).also { pages[p] = it }).getOrNull(i % PAGE)
	}

	companion object {
		const val PAGE = 100
		const val PAGES = 5
	}
}
