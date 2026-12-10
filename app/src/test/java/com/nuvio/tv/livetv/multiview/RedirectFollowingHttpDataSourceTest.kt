package com.nuvio.tv.livetv.multiview

import android.net.Uri
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class, manifest = Config.NONE)
class RedirectFollowingHttpDataSourceTest {

    private class FakeSource(
        private val behavior: (DataSpec) -> ByteArray
    ) : HttpDataSource {
        var openedSpec: DataSpec? = null
        val properties = mutableMapOf<String, String>()
        private var data = ByteArray(0)
        private var pos = 0

        override fun open(dataSpec: DataSpec): Long {
            openedSpec = dataSpec
            data = behavior(dataSpec)
            pos = 0
            return data.size.toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (pos >= data.size) return -1
            val count = minOf(length, data.size - pos)
            data.copyInto(buffer, offset, pos, pos + count)
            pos += count
            return count
        }

        override fun close() {}
        override fun getUri(): Uri? = openedSpec?.uri
        override fun addTransferListener(transferListener: TransferListener) {}
        override fun setRequestProperty(name: String, value: String) {
            properties[name] = value
        }
        override fun clearRequestProperty(name: String) {
            properties.remove(name)
        }
        override fun clearAllRequestProperties() {
            properties.clear()
        }
        override fun getResponseCode(): Int = if (openedSpec == null) 0 else 200
        override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()
    }

    private class FakeFactory(
        private val behaviors: List<(DataSpec) -> ByteArray>
    ) : HttpDataSource.Factory {
        val sources = mutableListOf<FakeSource>()
        private var index = 0

        override fun createDataSource(): HttpDataSource {
            val source = FakeSource(behaviors[minOf(index, behaviors.lastIndex)])
            index++
            sources += source
            return source
        }

        override fun setDefaultRequestProperties(
            defaultRequestProperties: Map<String, String>
        ): HttpDataSource.Factory = this
    }

    private fun redirect(code: Int, location: String): (DataSpec) -> ByteArray = { spec ->
        throw HttpDataSource.InvalidResponseCodeException(
            code, "redirect", null, mapOf("Location" to listOf(location)), spec, ByteArray(0)
        )
    }

    private fun licenseSpec() = DataSpec.Builder()
        .setUri("https://c.mjh.nz/tvnz-1-wv")
        .setHttpMethod(DataSpec.HTTP_METHOD_POST)
        .setHttpBody(byteArrayOf(1, 2, 3))
        .build()

    @Test
    fun `307 license redirect is followed with method and body preserved`() {
        val factory = FakeFactory(
            listOf(
                redirect(307, "https://fvnz-capi-prod.switch.tv/license?token=abc"),
                { "license-ok".encodeToByteArray() }
            )
        )
        val source = RedirectFollowingHttpDataSource(factory)
        source.setRequestProperty("User-Agent", "test-agent")

        val length = source.open(licenseSpec())
        assertEquals(10L, length)
        val buffer = ByteArray(64)
        val read = source.read(buffer, 0, buffer.size)
        assertEquals("license-ok", String(buffer, 0, read, Charsets.UTF_8))

        assertEquals(2, factory.sources.size)
        val second = factory.sources[1].openedSpec!!
        assertEquals("https://fvnz-capi-prod.switch.tv/license?token=abc", second.uri.toString())
        assertEquals(DataSpec.HTTP_METHOD_POST, second.httpMethod)
        assertArrayEquals(byteArrayOf(1, 2, 3), second.httpBody)
        assertEquals("test-agent", factory.sources[1].properties["User-Agent"])
        source.close()
    }

    @Test
    fun `relative redirect location resolves against the request uri`() {
        val factory = FakeFactory(
            listOf(
                redirect(308, "/switch/license"),
                { byteArrayOf(9) }
            )
        )
        val source = RedirectFollowingHttpDataSource(factory)
        source.open(licenseSpec())

        assertEquals(
            "https://c.mjh.nz/switch/license",
            factory.sources[1].openedSpec!!.uri.toString()
        )
    }

    @Test
    fun `non-redirect errors are not followed`() {
        val factory = FakeFactory(listOf(redirect(403, "https://fvnz-capi-prod.switch.tv/license")))
        val source = RedirectFollowingHttpDataSource(factory)
        try {
            source.open(licenseSpec())
            fail("Expected the 403 to propagate")
        } catch (expected: HttpDataSource.InvalidResponseCodeException) {
            assertEquals(403, expected.responseCode)
        }
        assertEquals(1, factory.sources.size)
    }

    @Test
    fun `redirect loop stops after five follows`() {
        val factory = FakeFactory(listOf(redirect(307, "https://switch.example/loop")))
        val source = RedirectFollowingHttpDataSource(factory)
        try {
            source.open(licenseSpec())
            fail("Expected the redirect loop to give up")
        } catch (expected: HttpDataSource.InvalidResponseCodeException) {
            assertEquals(307, expected.responseCode)
        }
        assertEquals(6, factory.sources.size) // first try plus five follows
    }
}
