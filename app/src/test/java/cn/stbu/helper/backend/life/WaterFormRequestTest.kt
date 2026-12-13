package cn.stbu.helper.backend.life

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

class WaterFormRequestTest {
    @Test fun expirationRequiresAnExplicitOfficialRejection() {
        val response = JSONObject().put("success", false).put("errorMessage", "登录失效，请重新登录")
        assertTrue(officialSessionExpired(response))
        assertFalse(officialSessionExpired(response.put("success", true)))
        assertFalse(officialSessionExpired(response.put("success", false).put("errorMessage", "请求超时")))
    }

    private fun connection(openStream: () -> OutputStream) = object : HttpURLConnection(URL("https://example.invalid")) {
        override fun getOutputStream(): OutputStream = openStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
    }

    @Test fun offlineBeforeSendingLeavesTheSameOrderEligibleForRetry() {
        val body = "order=test".toByteArray()
        var attempts = 0
        assertThrows(IOException::class.java) {
            connection { throw IOException("offline") }.writeFormBody(body) { attempts++ }
        }
        assertEquals(0, attempts)
        val sent = ByteArrayOutputStream()
        connection { sent }.writeFormBody(body) { attempts++ }
        assertEquals(1, attempts)
        assertArrayEquals(body, sent.toByteArray())
    }

    @Test fun interruptedWriteIsAlreadyMarkedForBillReconciliation() {
        var marked = false
        val stream = object : OutputStream() {
            override fun write(value: Int) {
                assertTrue(marked)
                throw IOException("interrupted")
            }
        }
        assertThrows(IOException::class.java) {
            connection {
                assertFalse(marked)
                stream
            }.writeFormBody(byteArrayOf(1)) { marked = true }
        }
        assertTrue(marked)
    }

    @Test fun billArrivingBeforeTheWriteCanPreventSendingTheForm() {
        val sent = ByteArrayOutputStream()
        assertThrows(IllegalStateException::class.java) {
            connection { sent }.writeFormBody(byteArrayOf(1)) { error("order already recorded") }
        }
        assertEquals(0, sent.size())
    }
}
