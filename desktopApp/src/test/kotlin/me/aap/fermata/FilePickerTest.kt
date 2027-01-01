package me.aap.fermata

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FilePickerTest {
	@Test
	fun cancelledYieldsNull() = assertNull(selectedFile("/home/u/", null))

	@Test
	fun joinsDirectoryAndFile() = assertEquals(File("/home/u/a.m3u").path, selectedFile("/home/u/", "a.m3u").toString())

	@Test
	fun nullDirectoryKeepsFileName() = assertEquals("a.m3u", selectedFile(null, "a.m3u").toString())
}
