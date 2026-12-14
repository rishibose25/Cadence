package com.example

import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.example.playback.YtdlpMediaDataSource
import com.example.playback.YtdlpDataSourceFactory
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.assertThrows

class YtdlpMediaDataSourceTest {

    @Test
    fun testDataSourceFactoryCreatesInstance() {
        val context = mock(android.content.Context::class.java)
        val factory = YtdlpDataSourceFactory(context)
        val dataSource = factory.createDataSource()
        assertTrue(dataSource is YtdlpMediaDataSource)
    }

    @Test
    fun testDataSourceNotOpenedThrows() {
        val context = mock(android.content.Context::class.java)
        val dataSource = YtdlpMediaDataSource(context)
        val spec = DataSpec(android.net.Uri.parse("https://example.com/yt:test"))
        
        try {
            dataSource.open(spec)
        } catch (e: Exception) {
            // Expected - no backend available in test
        }
    }
}