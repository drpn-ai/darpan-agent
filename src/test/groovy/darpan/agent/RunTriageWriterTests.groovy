package darpan.agent

import com.anthropic.core.ObjectMappers
import com.anthropic.models.messages.Message
import com.anthropic.models.messages.MessageCreateParams
import darpan.agent.claude.ModelGateway
import darpan.agent.config.AgentConfig
import darpan.agent.config.AgentConfigTestSupport
import darpan.agent.config.AgentLimits
import darpan.agent.loop.AgentToolExecutor
import darpan.agent.loop.AgentUsageLedger
import darpan.agent.pipeline.TreeFoldGate
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import java.time.Duration

import static org.junit.jupiter.api.Assertions.*

/**
 * DAR-OPS-034 (A7). The in-run triage after NOTIFY: off with the agent, a seen row skipped, a sort turned into a proposal
 * (origin AGENT, evidence runTriage) by server code, and a fold drafted only past 3 borrows and handed to apply#TreeFold.
 * Every read and write is a seam; the model is a fake.
 */
class RunTriageWriterTests {
    private static final def MAPPER = ObjectMappers.jsonMapper()
    private static final String TENANT = "TEST_TENANT"
    private static final String RUN = "RS_100714"
    private static final String RESULT = "RR_104570"
    private static final TreeFoldGate.Settings FOLDS_ON = new TreeFoldGate.Settings(true, 1, 5, 7)

    /** RS_100714's tree before node 40, as get#RunConclusions reads it (trimmed to what the fold reads). */
    private static final List<Map> TREE = [
            [key: "10", parent: null, conclusion: "PAY_EXPIRED", bucket: "MISSING_FROM_FILE_2", outcome: "HIDE", conditions: []],
            [key: "20", parent: null, conclusion: "CONC_100969", bucket: "MISSING_FROM_FILE_2", outcome: null, fix: "Sync it.",
             conditions: [[subject: "FILE_1", presence: "KEPT", keyScope: "FULL", quantifier: "ALL", field: "sourceName", operator: "IN",
                           values: ["pos"], checkLabel: "Sold in store"]]]]

    List<Map> stored = []
    List<Map> proposed = []
    List<Map> folds = []
    List<MessageCreateParams> asked = []
    Map run
    Set<String> seenPairs = [] as Set
    int borrowCount = 0
    TreeFoldGate.Settings foldSettings = FOLDS_ON
    String answer = JsonOutput.toJson([sorts: [], folds: []])

    @BeforeEach
    void seams() {
        run = [savedRunId: RUN, runResultId: RESULT, borrowCounts: [:],
               rows: [[recordKey: "1001", dataHash: "h1", bucket: "MISSING_FROM_FILE_2"],
                      [recordKey: "1002", dataHash: "h2", bucket: "MISSING_FROM_FILE_2"],
                      [recordKey: "1003", dataHash: "h3", bucket: "MISSING_FROM_FILE_2"]]]
        RunTriageWriter.enabled = { def ec, String t -> true }
        RunTriageWriter.activeTenant = { def ec -> TENANT }
        RunTriageWriter.read = { def ec, String t, String r -> run }
        RunTriageWriter.seen = { def ec, String t, String s, Collection<String> keys -> seenPairs }
        RunTriageWriter.detail = { def ec, String t, Map r, Collection<String> keys, Collection<String> foldCodes ->
            [views     : keys.collectEntries { [(it): [primaryId: it, bucket: "MISSING_FROM_FILE_2", data: [totalPrice: "0.00", sourceName: "web"]]] },
             lookalikes: [CONC_100969: [[primaryId: "900", data: [sourceName: "pos"]]]],
             borrowed  : foldCodes.collectEntries { [(it): [[key: "977", view: [primaryId: "977", data: [totalPrice: "0.00"]]]]] },
             borrowedBuckets: foldCodes.collectEntries { [(it): ["MISSING_FROM_FILE_2"]] },
             tree      : TREE,
             codes     : [[code: "CONC_100969", label: "Store order", kind: "CAUSE", fix: "Sync it."],
                          [code: "CONC_100572", label: "Order total 0", kind: "CAUSE", fix: "Send it."]],
             fixes     : foldCodes.collectEntries { [(it): ["Send it."]] }]
        }
        RunTriageWriter.foldFacts = { def ec, String t, String s, String code -> [borrowCount: borrowCount, foldsTodayRun: 0, foldsTodayTenant: 0] }
        RunTriageWriter.foldSettings = { -> foldSettings }
        RunTriageWriter.applyFold = { def ec, String t, String s, String code, List tree ->
            folds << [code: code, tree: tree]; [status: "APPLIED", proposalId: "P_FOLD_1", prediction: [folded: 2, cap: 7]] }
        RunTriageWriter.propose = { def ec, String t, Map r, String key, Map row, String reason, Map evidence ->
            proposed << [key: key, row: row, reason: reason, evidence: evidence]; [proposalId: "P${proposed.size()}".toString(), status: "DRAFT"] }
        RunTriageWriter.store = { def ec, String t, Map fields -> stored << fields; "T${stored.size()}".toString() }
        RunTriageWriter.spentToday = { def ec, String t -> 0L }
        RunTriageWriter.gatewayFor = { def ec -> gateway { MessageCreateParams p -> asked << p; message("end_turn", answer) } }
        AgentUsageLedger.writerRecorder = { def ec, String t, String role, def usage, String model, def cfg -> 1L }
    }

    @AfterEach
    void restore() {
        RunTriageWriter.resetForTests()
        AgentUsageLedger.resetForTests()
        AgentConfigTestSupport.clearSettings()
    }

    private Map triage(AgentLimits lim = AgentLimits.read()) {
        return RunTriageWriter.triage(null, TENANT, RESULT, AgentConfig.defaults(), lim)
    }

    @Test
    void offWhenAgentOff() {
        RunTriageWriter.enabled = { def ec, String t -> false }
        Closure never = { Object... args -> fail("nothing runs with the agent off") }
        RunTriageWriter.read = never
        RunTriageWriter.seen = never
        RunTriageWriter.detail = never
        RunTriageWriter.foldFacts = never
        RunTriageWriter.applyFold = never
        RunTriageWriter.propose = never
        RunTriageWriter.store = never
        RunTriageWriter.gatewayFor = never
        assertEquals("AGENT_OFF", triage().skipped)
        // A tenant that is not the active one (a signed-in person's other tenant) is not triaged either.
        RunTriageWriter.enabled = { def ec, String t -> true }
        RunTriageWriter.activeTenant = { def ec -> "OTHER" }
        assertEquals("NOT_ACTIVE_TENANT", triage().skipped)
    }

    @Test
    void seenRowSkipped() {
        seenPairs = ["1001\u0000h1", "1002\u0000h_before"] as Set
        answer = JsonOutput.toJson([sorts: [[row: "r1", sort: "UNKNOWN", code: "", conditions: [], evidence: "No field tells it apart."],
                                            [row: "r2", sort: "NEW_CAUSE", code: "", conditions: [], evidence: "A gift card order."]], folds: []])
        Map out = triage()
        String sent = factsSent(asked[0])
        assertFalse(sent.contains('"1001"'), "a row triaged with the same data is not sent again")
        assertTrue(sent.contains('"1002"'), "the same record with changed data is: ${sent}")
        assertTrue(sent.contains('"1003"'))
        assertEquals(["1002", "1003"], stored*.recordKey)
        assertEquals(["h2", "h3"], stored*.dataHash)
        assertEquals(["UNKNOWN", "NEW_CAUSE"], stored*.sort)
        assertEquals([RUN, RUN], stored*.savedRunId)
        assertEquals("A gift card order.", new JsonSlurper().parseText(stored[1].evidence as String).found)
        assertEquals(2, out.sorted)

        // Past the cap, a row stays for the next run: not sent and not marked seen.
        stored.clear(); asked.clear(); seenPairs = [] as Set
        AgentConfigTestSupport.settings(["darpan.agent.runTriageMaxRows": "2"])
        answer = JsonOutput.toJson([sorts: [[row: "r1", sort: "UNKNOWN", code: "", conditions: [], evidence: "x"]], folds: []])
        out = triage()
        assertEquals(1, out.left, "1003 waits for the next run")
        assertFalse(factsSent(asked[0]).contains('"1003"'))
        assertEquals(["1001"], stored*.recordKey, "a row the model did not sort is not marked seen either")
    }

    @Test
    void existingCauseBecomesAnAgentProposal() {
        Map cond = [subject: "FILE_1", field: "sourceName", operator: "IN", values: ["web", "pos"]]
        answer = JsonOutput.toJson([sorts: [
                [row: "r1", sort: "EXISTING_CAUSE", code: "CONC_100969", conditions: [cond], evidence: "Store orders like 900."],
                [row: "r2", sort: "EXISTING_CAUSE", code: "CONC_100969", conditions: [cond], evidence: "Same as 1001."],
                [row: "r3", sort: "EXISTING_CAUSE", code: "MADE_UP", conditions: [cond], evidence: "x"],
                [row: "r9", sort: "UNKNOWN", code: "", conditions: [], evidence: "no such row"]], folds: []])
        Map out = triage()
        assertEquals(1, proposed.size(), "two rows, one cause and one change: one proposal")
        assertEquals("1001", proposed[0].key)
        assertEquals([conclusionCode: "CONC_100969", parentConclusionCode: null, bucket: null, fixActionTemplate: null,
                      conditions: [[fieldExpression: "sourceName", operator: "IN", checkValue: "web,pos"]]], proposed[0].row,
                "the run's own node of the code is widened; its fix and bucket stay")
        assertEquals("AGENT", proposed[0].evidence.origin)
        assertEquals(true, proposed[0].evidence.runTriage)
        assertEquals(["1001", "1002"], proposed[0].evidence.recordKeys)
        assertEquals([RESULT, RUN], [proposed[0].evidence.runResultId, proposed[0].evidence.savedRunId])
        assertEquals(["1001", "1002"], stored*.recordKey, "a cause the tenant does not use is not kept; the row waits")
        assertEquals(["P1", "P1"], stored*.proposalId)
        assertEquals(["P1"], out.proposals)

        // A code with no node in this run is a new node: the row's bucket and the code's own fix.
        proposed.clear(); stored.clear()
        answer = JsonOutput.toJson([sorts: [[row: "r1", sort: "EXISTING_CAUSE", code: "CONC_100572",
                                             conditions: [[subject: "FILE_1", field: "totalPrice", operator: "LT", values: ["0.01"]]], evidence: "Zero total."]], folds: []])
        triage()
        assertEquals([conclusionCode: "CONC_100572", parentConclusionCode: null, bucket: "MISSING_FROM_FILE_2", fixActionTemplate: "Send it.",
                      conditions: [[fieldExpression: "totalPrice", operator: "LT", checkValue: "0.01"]]], proposed[0].row)

        // A sort whose conditions read the other side (a row lever reads the first) is kept, with no proposal.
        proposed.clear(); stored.clear()
        answer = JsonOutput.toJson([sorts: [[row: "r1", sort: "EXISTING_CAUSE", code: "CONC_100969",
                                             conditions: [[subject: "FILE_2", field: "status", operator: "IN", values: ["x"]]], evidence: "y"]], folds: []])
        triage()
        assertEquals([], proposed)
        assertEquals([null], stored*.proposalId)
    }

    @Test
    void foldDraftedAfterMoreThanThreeBorrows() {
        run.rows = []
        run.borrowCounts = [CONC_100572: 1]
        answer = JsonOutput.toJson([sorts: [], folds: [[code: "CONC_100572",
                conditions: [[subject: "FILE_1", field: "totalPrice", operator: "LT", values: ["0.01"]]]]]])

        borrowCount = 3
        triage()
        assertEquals([], folds, "3 borrows: nothing is drafted")
        assertEquals([], asked, "and nothing is asked")

        borrowCount = 4
        Map out = triage()
        assertEquals(1, folds.size(), "the 4th borrow: apply#TreeFold is called")
        assertEquals("CONC_100572", folds[0].code)
        List<Map> tree = (List<Map>) folds[0].tree
        assertEquals(TREE, tree.take(2), "the run's own nodes stay as they are")
        assertEquals([key: "30", parent: null, conclusion: "CONC_100572", bucket: "MISSING_FROM_FILE_2", fix: "Send it.", outcome: null,
                      engine: null, suggestedFilterJson: null, owner: null, question: null],
                tree[2].subMap(["key", "parent", "conclusion", "bucket", "fix", "outcome", "engine", "suggestedFilterJson", "owner", "question"]))
        assertEquals("totalPrice LT 0.01", tree[2].conditions[0].checkLabel)
        assertTrue(factsSent(asked[0]).contains('"977"'), "the model reads the rows that borrowed the code")
        Map row = stored.find { it.sort == "FOLD" }
        assertEquals("FOLD:CONC_100572", row.recordKey)
        assertEquals("P_FOLD_1", row.proposalId)
        assertEquals("APPLIED", new JsonSlurper().parseText(row.evidence as String).status)
        assertEquals([[code: "CONC_100572", status: "APPLIED", refusal: null]], out.folds)

        // A refusal is recorded and the triage moves on; it is not an error.
        folds.clear(); stored.clear()
        RunTriageWriter.applyFold = { def ec, String t, String s, String code, List tree2 ->
            folds << [code: code]; [status: "REFUSED", refusal: "RECAUSED", why: "1 row(s) would take another cause", proposalId: "P_FOLD_2"] }
        out = triage()
        assertEquals("RECAUSED", new JsonSlurper().parseText(stored.find { it.sort == "FOLD" }.evidence as String).refusal)
        assertEquals("REFUSED", out.folds[0].status)
    }

    @Test
    void noFoldDraftedWhenAgentOff() {
        run.rows = []
        run.borrowCounts = [CONC_100572: 9]
        borrowCount = 40
        answer = JsonOutput.toJson([sorts: [], folds: [[code: "CONC_100572",
                conditions: [[subject: "FILE_1", field: "totalPrice", operator: "LT", values: ["0.01"]]]]]])
        RunTriageWriter.enabled = { def ec, String t -> false }
        triage()
        assertEquals([], folds)
        assertEquals([], asked)

        // darpan.fold.enabled N: no fold is drafted either, and no model is asked for one.
        RunTriageWriter.enabled = { def ec, String t -> true }
        foldSettings = new TreeFoldGate.Settings(false, 1, 5, 7)
        triage()
        assertEquals([], folds)
        assertEquals([], asked)
    }

    @Test
    void readToolsOnly() {
        assertTrue(RunTriageWriter.TOOLS.every { AgentToolExecutor.isReadTool(it) }, "the role offers read tools only: ${RunTriageWriter.TOOLS}")
        assertFalse(RunTriageWriter.TOOLS.any { AgentToolExecutor.isProposalTool(it) || it.startsWith("propose_") || it == "raise_ticket" })
        answer = JsonOutput.toJson([sorts: [[row: "r1", sort: "UNKNOWN", code: "", conditions: [], evidence: "x"]], folds: []])
        triage()
        Map wire = (Map) new JsonSlurper().parseText(MAPPER.writeValueAsString(asked[0]._body()))
        assertFalse(wire.containsKey("tools") && wire.tools, "the request offers the model no tool: ${wire.tools}")
        assertEquals("claude-sonnet-5-5", wire.model, "the shipped role model")
        assertEquals("json_schema", wire.output_config.format.type)
        assertTrue(AgentConfig.defaults().prompt("run-triage").contains("<facts>"), "the shipped prompt is on the class path")
    }

    @Test
    void overTheTenantsDailyCapNothingIsAskedOrMarked() {
        RunTriageWriter.spentToday = { def ec, String t -> 25_000_000L }
        Map out = triage()
        assertEquals("OVER_BUDGET", out.skipped)
        assertEquals([], asked)
        assertEquals([], stored, "every row waits for a day with budget")
    }

    @Test
    void anAnswerThatDoesNotHoldIsDropped() {
        Map facts = [rows: [[id: "r1"]], codes: [[code: "CONC_100969", kind: "CAUSE"]], folds: [[code: "CONC_100572"]]]
        Map kept = RunTriageWriter.checked(facts, [sorts: [
                [row: "r1", sort: "MAYBE", code: "", conditions: [], evidence: "x"],
                [row: "r1", sort: "EXISTING_CAUSE", code: "CONC_100969", conditions: [], evidence: "Has {placeholder}."],
                [row: "r1", sort: "UNKNOWN", code: "", conditions: [], evidence: "z" * 601],
                [row: "r1", sort: "EXISTING_CAUSE", code: "CONC_100969",
                 conditions: [[subject: "FILE_1", field: "a b", operator: "IN", values: ["x"]]], evidence: "bad field"],
                [row: "r1", sort: "NEW_CAUSE", code: "", conditions: [], evidence: "Kept."],
                [row: "r1", sort: "UNKNOWN", code: "", conditions: [], evidence: "A second answer."]],
                folds: [[code: "CONC_OTHER", conditions: [[subject: "FILE_1", field: "x", operator: "LT", values: ["1"]]]],
                        [code: "CONC_100572", conditions: []],
                        [code: "CONC_100572", conditions: [[subject: "FILE_1", field: "totalPrice", operator: "NOT_IN", values: ["1"]]]]]],
                AgentLimits.read())
        assertEquals([r1: [sort: "NEW_CAUSE", code: null, conditions: [], evidence: "Kept."]], kept.sorts)
        assertEquals([:], kept.folds, "a fold for a code not past 3 borrows, with no condition, or a negated list is dropped")
        assertEquals([sorts: [:], folds: [:]], RunTriageWriter.checked(facts, null, AgentLimits.read()))
    }

    private static String factsSent(MessageCreateParams p) {
        return ((Map) new JsonSlurper().parseText(MAPPER.writeValueAsString(p._body()))).messages[0].content as String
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
