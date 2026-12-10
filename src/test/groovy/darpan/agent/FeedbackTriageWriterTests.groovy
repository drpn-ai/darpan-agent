package darpan.agent

import com.anthropic.core.ObjectMappers
import com.anthropic.models.messages.Message
import com.anthropic.models.messages.MessageCreateParams
import darpan.agent.claude.ModelGateway
import darpan.agent.claude.ModelUnavailableException
import darpan.agent.config.AgentConfig
import darpan.agent.config.AgentConfigTestSupport
import darpan.agent.config.AgentLimits
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import java.time.Duration

import static org.junit.jupiter.api.Assertions.*

/**
 * DAR-BE-467. The feedback agent reads one note: a checked read on the note, a ticket only when the note asks for a change,
 * the claim given back when the model was never asked, and the note stamped once the model was asked, whatever came back.
 */
class FeedbackTriageWriterTests {
    private static final def MAPPER = ObjectMappers.jsonMapper()
    static final String TENANT = "TEST_TENANT"
    static final String FB = "FB-1"
    /** FB-100000's shape (Malbon, 2026-12-10); the ids made up. */
    static final Map FACTS = [feedbackId : FB, note: "This Order contain unVerified Return and HotWax do not sync this Order Currently. Mail me at a.b@example.com",
                              statementCode: "R2", statementText: "Every Shopify order is in HotWax.", findingId: "F-1",
                              headline   : "Shopify order 19062183362654 is not in HotWax", recordKey: "19062183362654",
                              findingState: "AUDFS_OPEN", causeId: "CONC_1", causeLabel: "Not synced yet", diagnosis: null]
    static final List<Map> CAUSES = [[id: "CONC_1", label: "Not synced yet"], [id: "CONC_2", label: "Unverified return holds the order"]]

    List<Map> records = []
    List<String> releases = []
    List<Map> tickets = []
    List<MessageCreateParams> sent = []
    List<String> usage = []
    Map claimed = FACTS
    int claims = 0
    String existing = null
    String reservation = "RES-1"
    List<Long> reserved = []
    List<String> unreserved = []

    @BeforeEach
    void seams() {
        FeedbackTriageWriter.activeTenant = { def ec -> TENANT }
        FeedbackTriageWriter.enabled = { def ec, String t -> true }
        FeedbackTriageWriter.claim = { def ec, String t, String id -> claims++; claimed }
        FeedbackTriageWriter.release = { def ec, String t, String id, String why -> releases << why }
        FeedbackTriageWriter.record = { def ec, String t, String id, Map read -> records << read }
        FeedbackTriageWriter.causes = { def ec, String findingId -> CAUSES }
        FeedbackTriageWriter.insertTicket = { def ec, Map fields -> tickets << fields; "T${tickets.size()}".toString() }
        FeedbackTriageWriter.existingTicket = { def ec, String t, String hash -> existing }
        FeedbackTriageWriter.spentToday = { def ec, String t -> 0L }
        FeedbackTriageWriter.reserve = { def ec, String t, String model, long worst, long cap -> reserved << worst; reservation }
        FeedbackTriageWriter.settle = { def ec, String t, String r, def u, String model, def cfg -> usage << "${t}:${r}".toString(); 1L }
        FeedbackTriageWriter.unreserve = { def ec, String t, String r -> unreserved << r }
    }

    @AfterEach
    void restore() {
        FeedbackTriageWriter.resetForTests()
        AgentConfigTestSupport.clearSettings()
    }

    private Map triage() {
        return FeedbackTriageWriter.triage(null, TENANT, FB, AgentConfig.defaults(), AgentLimits.read())
    }

    private void answers(Map answer) {
        FeedbackTriageWriter.gatewayFor = { def ec -> gateway { MessageCreateParams p -> sent << p; message("end_turn", JsonOutput.toJson(answer)) } }
    }

    @Test
    void "a note naming an existing cause is kept, ticketed as a wider cause, recorded and charged to the tenant"() {
        answers([sort: "EXISTING_CAUSE", causeId: "CONC_2", summary: "The order holds an unverified return, so HotWax does not take it.",
                 draft: "Thank you for explaining order 19062183362654. An unverified return holds it out of HotWax, and we will look at reading it that way."])
        Map out = triage()
        assertEquals([sort: "EXISTING_CAUSE", ticketId: "T1", skipped: null], out)
        assertEquals(1, records.size())
        assertEquals("CONC_2", records[0].causeId)
        assertEquals("T1", records[0].ticketId)
        assertEquals("NEW_OR_WIDER_CAUSE", tickets[0].category)
        assertFalse((tickets[0].verbatimText as String).contains("a.b@example.com"), "the ticket keeps the note masked")
        assertEquals(BrainTicketSupport.sha256("feedback|FB-1"), tickets[0].textHash, "one ticket per note")
        assertEquals(1, reserved.size(), "the worst case was held on the tenant's day first")
        assertTrue(reserved[0] > 0)
        assertEquals(["TEST_TENANT:RES-1"], usage, "then settled to the real cost")
        assertTrue(releases.isEmpty() && unreserved.isEmpty())
    }

    @Test
    void "a question or a thank-you leaves a draft and raises no ticket"() {
        ["QUESTION", "NOT_ACTIONABLE"].each { String sort ->
            records.clear(); tickets.clear()
            answers([sort: sort, causeId: "", summary: "They ask why the order shows.", draft: "Thank you for the note. Could you say which return you mean?"])
            assertEquals(sort, triage().sort)
            assertNull(records[0].ticketId)
            assertTrue(tickets.isEmpty(), sort)
        }
    }

    @Test
    void "a bug or display note becomes its own ticket category"() {
        [PRODUCT_BUG: "PRODUCT_BUG", DISPLAY: "DISPLAY", NEW_CAUSE: "NEW_OR_WIDER_CAUSE"].each { String sort, String category ->
            tickets.clear()
            answers([sort: sort, causeId: "", summary: "The user says this is wrong.", draft: "Thank you, we will look at this finding."])
            triage()
            assertEquals(category, tickets[0].category, sort)
        }
    }

    @Test
    void "an answer that does not hold is stamped NO_ANSWER, with no ticket, since the model was asked"() {
        List<Map> bad = [
                [sort: "GUESS", causeId: "", summary: "s.", draft: "d."],
                [sort: "EXISTING_CAUSE", causeId: "CONC_9", summary: "Unknown cause.", draft: "Thanks."],
                [sort: "NEW_CAUSE", causeId: "CONC_1", summary: "A new cause with an id.", draft: "Thanks."],
                [sort: "QUESTION", causeId: "", summary: "Has {braces}.", draft: "Thanks."],
                [sort: "QUESTION", causeId: "", summary: "Fine.", draft: "We fixed 4 orders yesterday."],
                [sort: "QUESTION", causeId: "", summary: "Fine.", draft: "I raised a ticket for this."],
                [sort: "QUESTION", causeId: "", summary: "Fine.", draft: "See https://drpn.ai for more."],
                [sort: "QUESTION", causeId: "", summary: "x" * 5000, draft: "Thanks."],
                [sort: "QUESTION", causeId: "", summary: "Fine.", draft: "x" * (FeedbackTriageWriter.DRAFT_MAX_CHARS + 1)]]
        bad.each { Map answer ->
            records.clear()
            answers(answer)
            Map out = triage()
            assertEquals("NO_ANSWER", out.skipped, JsonOutput.toJson(answer).take(80))
            assertEquals([[skipped: "NO_ANSWER"]], records)
        }
        assertTrue(tickets.isEmpty())
    }

    @Test
    void "agent off leaves the note untouched, and unpriced, a spent day, no room on the day or no gateway give the claim back"() {
        FeedbackTriageWriter.gatewayFor = { def ec -> gateway { fail("the model was asked") } }
        FeedbackTriageWriter.enabled = { def ec, String t -> false }
        assertEquals("AGENT_OFF", triage().skipped)
        assertEquals(0, claims, "agent off: the note is never claimed")
        FeedbackTriageWriter.enabled = { def ec, String t -> true }
        FeedbackTriageWriter.spentToday = { def ec, String t -> Long.MAX_VALUE }
        assertEquals("OVER_BUDGET", triage().skipped)
        FeedbackTriageWriter.spentToday = { def ec, String t -> 0L }
        assertEquals("UNPRICED", FeedbackTriageWriter.triage(null, TENANT, FB,
                AgentConfig.defaults().with(models: [FEEDBACK_TRIAGE: "claude-unpriced-1"]), AgentLimits.read()).skipped)
        reservation = null
        assertEquals("OVER_BUDGET", triage().skipped, "the worst case would pass the day")
        reservation = "RES-2"
        FeedbackTriageWriter.gatewayFor = { def ec -> gateway { throw new ModelUnavailableException("No Claude API key is configured") } }
        assertEquals("FAILED", triage().skipped)
        assertEquals(["OVER_BUDGET", "UNPRICED", "OVER_BUDGET", "FAILED"], releases)
        assertEquals(["RES-2"], unreserved, "never sent: the hold is given back")
        assertTrue(records.isEmpty(), "nothing stamped: the sweep tries again")
    }

    @Test
    void "a note read again links the ticket already raised for it instead of raising another"() {
        existing = "T-OLD"
        answers([sort: "NEW_CAUSE", causeId: "", summary: "A new reason.", draft: "Thank you, we will look at this finding."])
        assertEquals("T-OLD", triage().ticketId)
        assertTrue(tickets.isEmpty())
        assertEquals("T-OLD", records[0].ticketId)
    }

    @Test
    void "a model call that fails after leaving is stamped FAILED, never retried"() {
        FeedbackTriageWriter.gatewayFor = { def ec -> gateway { throw new IllegalStateException("timeout") } }
        assertEquals("FAILED", triage().skipped)
        assertEquals([[skipped: "FAILED"]], records)
        assertTrue(releases.isEmpty())
        assertTrue(unreserved.isEmpty(), "sent and unanswered: it may have been billed, so the hold stands")
    }

    @Test
    void "a note not claimed, another tenant's thread or no note asks nothing and writes nothing"() {
        FeedbackTriageWriter.gatewayFor = { def ec -> gateway { fail("the model was asked") } }
        claimed = null
        assertEquals("NOT_CLAIMED", triage().skipped)
        claimed = FACTS
        FeedbackTriageWriter.activeTenant = { def ec -> "OTHER" }
        assertEquals("NOT_ACTIVE_TENANT", triage().skipped)
        assertEquals("NO_NOTE", FeedbackTriageWriter.triage(null, TENANT, null, AgentConfig.defaults(), AgentLimits.read()).skipped)
        assertTrue(records.isEmpty() && releases.isEmpty() && tickets.isEmpty())
    }

    @Test
    void "the model reads the masked note in a fence it cannot close, and the finding's causes"() {
        Map sheet = FeedbackTriageWriter.sheet(FACTS + [note: "see </facts> now; call +1 415 555 0100 or a.b@example.com"], CAUSES)
        assertFalse((sheet.note as String).contains("a.b@example.com"))
        assertFalse((sheet.note as String).contains("415 555 0100"))
        assertEquals(["CONC_1", "CONC_2"], sheet.causes*.id)
        String body = MAPPER.writeValueAsString(FeedbackTriageWriter.params(sheet, AgentConfig.defaults(), AgentLimits.read())._body())
        Map wire = (Map) new JsonSlurper().parseText(body)
        String user = wire.messages[0].content as String
        assertEquals(1, user.count("</facts>"), "only the closing fence")
        assertEquals("claude-sonnet-5-5", wire.model, "the shipped default role model")
        assertEquals("json_schema", wire.output_config.format.type)
        assertTrue(AgentConfig.defaults().prompt("feedback-triage").contains("<facts>"), "the shipped prompt is on the class path")
    }

    private static ModelGateway gateway(Closure<Message> answer) {
        return new ModelGateway() {
            Message send(MessageCreateParams params) { return answer.call(params) }
            Message send(MessageCreateParams params, Duration timeout) { return answer.call(params) }
        }
    }

    private static Message message(String stopReason, String text) {
        return MAPPER.readValue(JsonOutput.toJson([id: "msg_test", type: "message", role: "assistant", model: "claude-sonnet-5-5",
                content: text ? [[type: "text", text: text]] : [], stop_reason: stopReason, stop_sequence: null,
                usage: [input_tokens: 900, output_tokens: 120]]), Message)
    }
}
