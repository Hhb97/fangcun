package com.example.npuchat

import com.example.npuchat.ChatEngine.End
import com.example.npuchat.ChatEngine.Question
import com.example.npuchat.ChatEngine.Turn
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 用电脑上的模拟服务器测试，不连真正的百炼。 */
class CloudClientTest {
    private val requests = mutableListOf<Pair<String?, JSONObject>>()
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val paths = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val text = StringBuffer()
    private var used = 0

    @After
    fun stop() = server.close()

    /** 一次请求。只实现测试要用的那点 HTTP。 */
    private class Exchange(private val socket: Socket) {
        private val input = socket.getInputStream()
        val path: String
        val headers: Map<String, String>
        val body: String
        private var started = false

        init {
            path = line().split(" ")[1]
            headers = generateSequence(::line).takeWhile { it.isNotEmpty() }.associate { it.substringBefore(":").lowercase() to it.substringAfter(":").trim() }
            body = String(ByteArray(headers["content-length"]?.toInt() ?: 0).also { java.io.DataInputStream(input).readFully(it) })
        }

        private fun line(): String {
            val bytes = java.io.ByteArrayOutputStream()
            while (true) when (val byte = input.read()) {
                -1, '\n'.code -> return bytes.toString().trimEnd('\r')
                else -> bytes.write(byte)
            }
        }

        private fun write(text: String) = socket.getOutputStream().run { write(text.toByteArray()); flush() }

        fun stream(vararg lines: String) {
            if (!started) write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n")
            started = true
            lines.forEach { write("$it\n\n") }
        }

        fun fail(status: Int, body: String, header: String = "X-Test: 1") =
            write("HTTP/1.1 $status Error\r\n$header\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body")
    }

    private fun serve(handle: (Exchange) -> Unit) = thread(isDaemon = true) {
        while (!server.isClosed) {
            val socket = runCatching { server.accept() }.getOrNull() ?: break
            thread(isDaemon = true) {
                runCatching {
                    socket.use {
                        val exchange = Exchange(it)
                        paths += exchange.path
                        synchronized(requests) { requests += exchange.headers["authorization"] to JSONObject(exchange.body.ifEmpty { "{}" }) }
                        handle(exchange)
                    }
                }
            }
        }
    }

    private fun delta(content: String) = """data: {"choices":[{"delta":{"content":${JSONObject.quote(content)}},"finish_reason":null}]}"""

    private fun ask(messages: JSONArray = CloudClient.messages("", emptyList(), Question("你好"), 16384)): End {
        val end = arrayOfNulls<End>(1)
        val call = CloudClient.Call({ text.append(it) }, { end[0] = it })
        call.run { CloudClient("http://127.0.0.1:${server.localPort}/v1", "test-key").chat("qwen4-max", messages, call) { used = it } }
        return end[0]!!
    }

    @Test
    fun streamsTheAnswer() {
        serve {
            it.stream(
                ": keep-alive",
                """data: {"choices":[{"delta":{"role":"assistant","content":null,"reasoning_content":"想一想"},"finish_reason":null}]}""",
                delta("你好"), delta("，世界🙂"),
                """data: {"choices":[{"delta":{"content":""},"finish_reason":"stop"}]}""",
                """data: {"choices":[],"usage":{"prompt_tokens":20,"completion_tokens":10,"completion_tokens_details":{"reasoning_tokens":4}}}""",
                "data: [DONE]",
            )
        }
        val end = ask()
        assertEquals("你好，世界🙂", text.toString())
        assertEquals(26, (end as End.Done).usedTokens)
        assertEquals("想的内容也算额度", 30, used)
        val (key, body) = requests.single()
        assertEquals("Bearer test-key", key)
        assertEquals("qwen4-max", body.getString("model"))
        assertTrue(body.getBoolean("stream"))
        assertFalse(body.getBoolean("enable_thinking"))
        assertTrue(body.getJSONObject("stream_options").getBoolean("include_usage"))
    }

    @Test
    fun retriesWhenThinkingCannotBeTurnedOff() {
        serve {
            if (requests.size == 1) it.fail(400, """{"error":{"code":"invalid_parameter_error","message":"The parameter enable_thinking is not supported"}}""")
            else it.stream(delta("好"), "data: [DONE]")
        }
        assertTrue(ask() is End.Done)
        assertEquals(2, requests.size)
        assertFalse(requests[1].second.has("enable_thinking"))
    }

    @Test
    fun reportsLengthLimitAndBrokenStreams() {
        serve {
            if (requests.size == 1) it.stream(delta("半"), """data: {"choices":[{"delta":{},"finish_reason":"length"}]}""", """data: {"choices":[],"usage":{"prompt_tokens":5,"completion_tokens":7}}""", "data: [DONE]")
            else it.stream(delta("断"))
        }
        assertEquals(End.Truncated(12), ask())
        assertEquals("网络中断，请重试", (ask() as End.Failed).error.message)
    }

    @Test
    fun explainsErrors() {
        for ((status, body, expected) in listOf(
            Triple(401, """{"error":{"code":"invalid_api_key","message":"Incorrect API key provided."}}""", "API Key 不对"),
            Triple(403, """{"error":{"code":"AllocationQuota.FreeTierOnly","message":"The free tier of the model has been exhausted."}}""", "免费额度用完了"),
            Triple(403, """{"code":"AllocationQuota.FreeTierOnly","message":"x"}""", "免费额度用完了"),
            Triple(429, """{"error":{"code":"Throttling.RateQuota","message":"Requests rate limit exceeded"}}""", "太频繁"),
            Triple(404, """{"error":{"code":"model_not_found","message":"x"}}""", "找不到这个模型"),
            Triple(400, """{"error":{"code":"data_inspection_failed","message":"x"}}""", "安全检查"),
            Triple(400, """{"error":{"code":"context_length_exceeded","message":"x"}}""", "太长"),
            Triple(502, "<html>", "阿里云服务出错"),
            Triple(400, """{"error":{"code":"strange","message":"why"}}""", "strange，why"),
        )) assertTrue("$status $body", expected in CloudClient.failure(status, body).message!!)
        serve { it.fail(401, """{"error":{"code":"invalid_api_key","message":"x"}}""") }
        assertTrue("API Key" in (ask() as End.Failed).error.message!!)
    }

    /** 不能把 API Key 带到别的地址。 */
    @Test
    fun doesNotFollowRedirects() {
        serve { it.fail(302, "", "Location: http://127.0.0.1:${server.localPort}/other") }
        assertTrue(ask() is End.Failed)
        assertEquals(listOf("/v1/chat/completions"), paths.toList())
    }

    @Test
    fun cancelsAtOnce() {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        serve {
            it.stream(delta("开头"))
            release.await(10, TimeUnit.SECONDS)
            it.stream(delta("不该出现"))
        }
        val ends = java.util.Collections.synchronizedList(mutableListOf<End>())
        val call = CloudClient.Call({ text.append(it); started.countDown() }, { ends += it })
        val worker = Thread { call.run { CloudClient("http://127.0.0.1:${server.localPort}/v1", "k").chat("m", JSONArray(), call) {} } }.apply { start() }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        call.cancel()
        assertEquals(listOf<End>(End.Stopped), ends.toList())
        release.countDown()
        worker.join(5000)
        assertFalse(worker.isAlive)
        assertEquals("开头", text.toString())
        assertEquals("只结束一次", 1, ends.size)
    }

    @Test
    fun buildsMessages() {
        val image = File.createTempFile("photo", ".jpg").apply { writeBytes(byteArrayOf(1, 2, 3)); deleteOnExit() }
        val history = listOf(Turn(Question("这是什么？", image = image), "一只猫"))
        val messages = CloudClient.messages("用户叫小刚", history, Question("那这张呢？", image = image), 16384)
        val all = messages.toString()
        assertEquals("旧图片不重发", 1, all.split("base64,").size - 1)
        assertTrue("[图片] 这是什么？" in all && "用户叫小刚" in all)
        val roles = (0 until messages.length()).map { messages.getJSONObject(it).getString("role") }
        assertEquals(listOf("user", "assistant", "user", "assistant", "user", "assistant", "user"), roles)
        val parts = messages.getJSONObject(6).getJSONArray("content")
        assertEquals("data:image/jpeg;base64,AQID", parts.getJSONObject(0).getJSONObject("image_url").getString("url"))
        assertEquals("那这张呢？", parts.getJSONObject(1).getString("text"))
    }

    @Test
    fun keepsOnlyRecentTurnsWhenTooLong() {
        val history = (1..50).map { Turn(Question("问$it"), "答".repeat(1000)) }
        val messages = CloudClient.messages("", history, Question("最后"), 16384)
        assertTrue(messages.length() in 11..31)
        assertEquals("问50", messages.getJSONObject(messages.length() - 3).getString("content"))
    }

    @Test
    fun acceptsOnlyBailianAddresses() {
        val normal = CloudClient.DEFAULT_ADDRESS
        for (text in listOf("", " $normal/ ", "$normal/chat/completions", "dashscope.aliyuncs.com")) assertEquals(normal, CloudClient.normalizeAddress(text))
        assertEquals(
            "https://ws-1a.cn-beijing.maas.aliyuncs.com/compatible-mode/v1",
            CloudClient.normalizeAddress("https://ws-1a.cn-beijing.maas.aliyuncs.com/compatible-mode/v1/"),
        )
        for (text in listOf(
            "http://dashscope.aliyuncs.com/compatible-mode/v1", "https://example.com/v1", "https://dashscope.aliyuncs.com.example.com/v1",
            "https://bucket.oss-cn-beijing.aliyuncs.com/v1", "https://dashscope.aliyuncs.com@example.com/v1", "http://127.0.0.1:8080/v1", "随便写",
        )) assertNull(text, CloudClient.normalizeAddress(text))
        assertEquals("http://127.0.0.1:8080/v1", CloudClient.normalizeAddress("http://127.0.0.1:8080/v1", allowLocal = true))
    }
}
