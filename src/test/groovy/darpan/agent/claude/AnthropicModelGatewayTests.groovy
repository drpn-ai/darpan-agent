package darpan.agent.claude

import com.anthropic.core.http.StreamResponse
import com.anthropic.models.messages.Message
import com.anthropic.models.messages.RawMessageStreamEvent
import com.anthropic.models.messages.StopReason
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

import java.util.stream.Stream

import static org.junit.jupiter.api.Assertions.*

class AnthropicModelGatewayTests {
    @AfterEach
    void tearDown() { AnthropicModelGateway.resetForTests() }

    static com.anthropic.errors.UnauthorizedException unauthorized() {
        return com.anthropic.errors.UnauthorizedException.builder()
                .headers(com.anthropic.core.http.Headers.builder().build())
                .body(com.anthropic.core.JsonValue.from([type: "error", error: [type: "authentication_error", message: "Authentication failed"]]))
                .build()
    }

    static com.anthropic.models.messages.MessageCreateParams hi() {
        return com.anthropic.models.messages.MessageCreateParams.builder().model("claude-haiku-5-5").maxTokens(16L).addUserMessage("hi").build()
    }

    @Test
    void "a 401 under federation re-mints the identity token, waits, and is tried once more"() {
        // 2026-12-11: every prod 401 was the token exchange refusing the AWS identity token; nothing reached the model.
        int lookups = 0, remints = 0
        List<Long> waits = []
        AnthropicModelGateway.federationRemint = { -> remints++; true }
        AnthropicModelGateway.sleeper = { long ms -> waits << ms }
        def gateway = AnthropicModelGateway.supplying { lookups++; if (lookups == 1) throw unauthorized(); null }
        assertThrows(ModelUnavailableException) { gateway.send(hi()) }   // the second attempt ran (and found no client)
        assertEquals(2, lookups)
        assertEquals(1, remints)
        assertEquals([AnthropicModelGateway.FEDERATION_RETRY_WAIT_MS], waits)
    }

    @Test
    void "a 401 with a key, or a second 401, is rethrown as it came"() {
        int lookups = 0
        AnthropicModelGateway.federationRemint = { -> false }
        AnthropicModelGateway.sleeper = { long ms -> fail("no wait without federation") }
        def keyed = AnthropicModelGateway.supplying { lookups++; throw unauthorized() }
        assertThrows(com.anthropic.errors.UnauthorizedException) { keyed.send(hi()) }
        assertEquals(1, lookups, "a key's 401 is a bad key: no retry")

        lookups = 0
        AnthropicModelGateway.federationRemint = { -> true }
        AnthropicModelGateway.sleeper = { long ms -> }
        def twice = AnthropicModelGateway.supplying { lookups++; throw unauthorized() }
        assertThrows(com.anthropic.errors.UnauthorizedException) { twice.send(hi()) }
        assertEquals(2, lookups, "once more, never a loop")
    }

    static class FakeStream implements StreamResponse<RawMessageStreamEvent> {
        List<RawMessageStreamEvent> events
        Throwable failAfterEvents
        int closed = 0
        FakeStream(List<RawMessageStreamEvent> events, Throwable failAfterEvents = null) { this.events = events; this.failAfterEvents = failAfterEvents }
        Stream<RawMessageStreamEvent> stream() {
            Iterator<RawMessageStreamEvent> iter = events.iterator()
            return Stream.generate {
                if (iter.hasNext()) return iter.next()
                throw failAfterEvents
            }.limit(failAfterEvents ? events.size() + 1 : events.size())
        }
        void close() { closed++ }
    }

    /** Wire-format stream events, read with the SDK's own mapper so required fields stay the SDK's business. */
    static List<RawMessageStreamEvent> helloEvents() {
        def mapper = com.anthropic.core.ObjectMappers.jsonMapper()
        return [
                '{"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant","model":"claude-sonnet-4-5","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":1,"output_tokens":1}}}',
                '{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}',
                '{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hello, "}}',
                '{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"world"}}',
                '{"type":"content_block_stop","index":0}',
                '{"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":5}}',
                '{"type":"message_stop"}',
        ].collect { String json -> (RawMessageStreamEvent) mapper.readValue(json, RawMessageStreamEvent) }
    }

    @Test
    void "accumulates text and stop reason and closes the stream"() {
        def fake = new FakeStream(helloEvents())
        Message m = AnthropicModelGateway.accumulate(fake)
        assertEquals("Hello, world", m.content().find { it.isText() }.asText().text())
        assertEquals(StopReason.END_TURN, m.stopReason().get())
        assertEquals(1, fake.closed)
    }

    @Test
    void "a stream that fails mid-way closes and carries the usage it reported"() {
        def fake = new FakeStream(helloEvents().take(3), new IllegalArgumentException("boom"))
        def e = assertThrows(StreamInterruptedException) { AnthropicModelGateway.accumulate(fake) }
        assertEquals("boom", e.cause.message)
        assertEquals(1L, e.usage.inputTokens())
        assertEquals(1L, e.usage.outputTokens(), "message_start's count")
        assertEquals("claude-sonnet-4-5", e.model)
        assertEquals(1, fake.closed)

        // After a message_delta its cumulative counts are the ones billed.
        def later = new FakeStream(helloEvents().take(6), new IllegalStateException("reset"))
        assertEquals(5L, assertThrows(StreamInterruptedException) { AnthropicModelGateway.accumulate(later) }.usage.outputTokens())
    }

    @Test
    void "a failure before the first event is rethrown as it came, so it may be retried"() {
        def io = new com.anthropic.errors.AnthropicIoException("connection reset")
        def fake = new FakeStream([], io)
        assertSame(io, assertThrows(com.anthropic.errors.AnthropicIoException) { AnthropicModelGateway.accumulate(fake) })
        assertEquals(1, fake.closed)
    }

    @Test
    void "an attempt connects in 10 s, reads with a 30 s idle limit and ends by the deadline it is given"() {
        def t = AnthropicModelGateway.attemptTimeout(java.time.Duration.ofSeconds(117))
        assertEquals(java.time.Duration.ofSeconds(10), t.connect())
        assertEquals(java.time.Duration.ofSeconds(30), t.read())
        assertEquals(java.time.Duration.ofSeconds(117), t.request())
        assertEquals(0, AgentClientFactory.SDK_MAX_RETRIES, "the SDK never retries; AgentRoleLoop does, before streaming only")
    }

    @Test
    void "connect and read-idle timeouts come from the settings"() {
        try {
            darpan.agent.config.AgentConfigTestSupport.settings(["darpan.agent.gatewayConnectTimeoutMs": "3000", "darpan.agent.gatewayReadIdleTimeoutMs": "45000"])
            def t = AnthropicModelGateway.attemptTimeout(java.time.Duration.ofSeconds(9))
            assertEquals(java.time.Duration.ofMillis(3000), t.connect())
            assertEquals(java.time.Duration.ofMillis(45000), t.read())
        } finally {
            darpan.agent.config.AgentConfigTestSupport.clearSettings()
        }
    }

    @Test
    void "a limits snapshot given to attemptTimeout means no settings read"() {
        int reads = 0
        try {
            darpan.config.DarpanSettings.rowLoader = { -> reads++; [:] as Map<String, Map> }
            darpan.config.DarpanSettings.expire()
            def lim = new darpan.agent.config.AgentLimits(gatewayConnectTimeoutMs: 4000, gatewayReadIdleTimeoutMs: 20000)
            def t = AnthropicModelGateway.attemptTimeout(java.time.Duration.ofSeconds(9), lim)
            assertEquals([java.time.Duration.ofMillis(4000), java.time.Duration.ofMillis(20000)], [t.connect(), t.read()])
            assertEquals(0, reads, "the turn's snapshot is used; the settings are not read")
        } finally {
            darpan.config.DarpanSettings.resetForTest()
        }
    }

    @Test
    void "the client is looked up on every request and a missing one is unavailable"() {
        int lookups = 0
        def gateway = AnthropicModelGateway.supplying { lookups++; null }
        def params = com.anthropic.models.messages.MessageCreateParams.builder().model("claude-haiku-5-5").maxTokens(16L).addUserMessage("hi").build()
        assertThrows(ModelUnavailableException) { gateway.send(params) }
        assertThrows(ModelUnavailableException) { gateway.send(params) }
        assertEquals(2, lookups)
        def refused = AnthropicModelGateway.supplying { throw new IllegalStateException("Claude base URL refused: host") }
        assertEquals("Claude base URL refused: host", assertThrows(ModelUnavailableException) { refused.send(params) }.message)
    }
}
