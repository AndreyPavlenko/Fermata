package me.aap.fermata.addons.search.ui

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.aap.fermata.addon.SearchProvider
import me.aap.fermata.media.ExternalMedia
import me.aap.fermata.media.Media

@OptIn(ExperimentalCoroutinesApi::class)
class SearchModelTest {
	@BeforeTest
	fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

	@AfterTest
	fun tearDown() = Dispatchers.resetMain()

	private fun media(n: Int): Media = ExternalMedia("/m$n.mp4")

	private fun provider(vararg items: Media, error: Throwable? = null) = object : SearchProvider {
		override val id = "p"
		override val title = "P"

		override fun search(text: String): Flow<Media> = flow {
			items.forEach { emit(it) }
			error?.let { throw it }
		}
	}

	@Test
	fun collectsResultsViewModelTest() = runTest {
		val vm = SearchModel()
		vm.search(provider(media(1), media(2)))
		assertEquals(2, vm.results.size)
		assertFalse(vm.running)
	}

	@Test
	fun providerFailureKeepsPartialResultsViewModelTest() = runTest {
		val vm = SearchModel()
		vm.search(provider(media(1), error = IllegalStateException("boom")))
		assertEquals(1, vm.results.size)
		assertTrue(vm.searched)
		assertFalse(vm.running)
	}

	@Test
	fun providerFailureWithoutResultsViewModelTest() = runTest {
		val vm = SearchModel()
		vm.search(provider(error = IllegalStateException("boom")))
		assertTrue(vm.results.isEmpty())
		assertFalse(vm.running)
	}

	@Test
	fun resultsCappedViewModelTest() = runTest {
		val vm = SearchModel()
		vm.search(provider(*Array(150) { media(it) }))
		assertEquals(100, vm.results.size)
	}

	@Test
	fun stopInterruptsSearchViewModelTest() = runTest {
		val vm = SearchModel()
		vm.search(
			object : SearchProvider {
				override val id = "p"
				override val title = "P"

				override fun search(text: String): Flow<Media> = flow {
					emit(media(1))
					awaitCancellation()
				}
			}
		)
		assertTrue(vm.running)
		vm.stop()
		assertFalse(vm.running)
		assertTrue(vm.results.isEmpty())
	}
}
