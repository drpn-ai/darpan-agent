package darpan.agent

import com.anthropic.models.messages.Message
import com.anthropic.models.messages.MessageCreateParams
import darpan.agent.claude.AnthropicModelGateway
import darpan.agent.claude.ModelGateway
import darpan.agent.claude.ModelUnavailableException
import darpan.agent.config.AgentConfig
import darpan.agent.config.AgentConfigDefaults
import darpan.agent.config.AgentLimits
import darpan.agent.config.ModelPrice
import darpan.agent.loop.AgentRoleLoop
import darpan.agent.loop.AgentUsageLedger
import darpan.agent.pipeline.TreeFold
import darpan.agent.pipeline.TreeFoldGate
import darpan.facade.common.TenantAccessSupport
import groovy.json.JsonOutput
import org.moqui.context.ArtifactAuthorizationException
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.time.Duration

/**
 * DAR-OPS-034 (A7, spec section 6a step 2). After a run's NOTIFY (RunTriageSupport.afterNotify, async), the run's Unexplained
 * rows are sorted: EXISTING_CAUSE (one of the tenant's causes, with the conditions this run's tree lacks), NEW_CAUSE,
 * NEEDS_CODE or UNKNOWN; and a code this run borrowed more than 3 times gets a fold drafted for it.
 *
 * <p>One structured request (role RUN_TRIAGE, prompt run-triage) and no tools: server code reads every fact first (the rows,
 * the tree, the tenant's causes, look-alikes, the rows that borrowed) and does every write after the answer, checked. A sort
 * becomes a RunTriage row; an EXISTING_CAUSE sort with conditions also becomes a CONCLUSION_ROWS proposal through the
 * agent's own create path (origin AGENT, evidence runTriage: true), never applied here. A fold is drafted from the run's own
 * tree (conditions the model drafted, fix and labels copied) and handed to apply#TreeFold, whose gate decides; what it
 * answers is recorded and the triage moves on. Nothing is sent, and no result row, notice or run's words changes.</p>
 *
 * <p>It works in the run's tenant: with no one signed in (a scheduled run) as the system tenant, and with the person whose
 * Run button started it (Moqui's async worker logs them in) as that tenant requested, their membership checked; not a
 * member, it skips. Its proposals stay DRAFT whoever is signed in (AuditChangePlanner.createDraft).</p>
 *
 * <p>Off with the agent (deployment or tenant switch): nothing runs. Folds off (darpan.fold.enabled N): no fold is drafted.
 * A row is sent once per data, and once at a time: a triage claims its rows (RunTriageSupport.claim, a unique index) before
 * it asks, so two triages of one run never send the same row; a row triaged with the same key and data before is skipped.
 * Rows never tried go first, then rows asked about and not sorted, the longest-waiting first. At most runTriageMaxRows rows
 * a run; the rest wait, unclaimed, for the next run. The request's worst case is reserved on the tenant's day under its
 * lock (AgentUsageLedger.reserveWriter) before it is sent and settled to the real cost after, so concurrent triages cannot
 * pass the daily cap together. Every skip is logged with its reason. Never throws.</p>
 */
class RunTriageWriter {
    private static final Logger logger = LoggerFactory.getLogger(RunTriageWriter.class)

    /** The role's tools: none. The model reads only the facts it is given; it can neither look up nor write. */
    static final List<String> TOOLS = [].asImmutable()
    static final List<String> SORTS = ["EXISTING_CAUSE", "NEW_CAUSE", "NEEDS_CODE", "UNKNOWN"].asImmutable()
    static final List<String> SUBJECTS = ["FILE_1", "FILE_2"].asImmutable()
    static final List<String> OPERATORS = ["IN", "STARTS_WITH_ANY", "GT", "LT", "WITHIN_HOURS", "NOT_BLANK", "BLANK"].asImmutable()
    static final List<String> NUMBER_OPERATORS = ["GT", "LT", "WITHIN_HOURS"].asImmutable()
    /** "Is set" and "is blank" take no value (DAR-OPS-034): a cancelled order is cancelledAt NOT_BLANK, never its day. */
    static final List<String> PRESENCE_OPERATORS = ["NOT_BLANK", "BLANK"].asImmutable()
    /** A value that starts with a date: one record's moment, which no rule generalises and no provenance can vouch for. */
    static final java.util.regex.Pattern DATED = ~/^\d{4}-\d{2}(-\d{2})?([T ].*)?$/
    /** A condition's field: a name or a dotted path, as the tree's own conditions name them. */
    static final String FIELD_PATTERN = /[A-Za-z][A-Za-z0-9_.]*/
    static final int MAX_CONDITIONS = 5
    static final int MAX_VALUES = 20
    static final int REASON_MAX_CHARS = 4000
    /** Words the editors never read (Aditi 2026-12-08, "the user does not care that it is borrowed"): a sort saying one is refused. */
    static final java.util.regex.Pattern UNSAID = ~/(?i)borrow/
    /** A rough input estimate for the budget check: characters per token, kept low so the estimate errs high. */
    private static final int CHARS_PER_TOKEN = 3

    private static final Map CONDITION = [type: "object",
            properties: [subject: [type: "string", enum: SUBJECTS], field: [type: "string"], operator: [type: "string", enum: OPERATORS],
                         values: [type: "array", items: [type: "string"]]],
            required: ["subject", "field", "operator", "values"], additionalProperties: false].asImmutable()
    static final Map SCHEMA = [
            type: "object",
            properties: [
                    sorts: [type: "array", items: [type: "object",
                            properties: [row: [type: "string"], sort: [type: "string", enum: SORTS], code: [type: "string"],
                                         conditions: [type: "array", items: CONDITION], evidence: [type: "string"]],
                            required: ["row", "sort", "code", "conditions", "evidence"], additionalProperties: false]],
                    folds: [type: "array", items: [type: "object",
                            properties: [code: [type: "string"], conditions: [type: "array", items: CONDITION]],
                            required: ["code", "conditions"], additionalProperties: false]]],
            required: ["sorts", "folds"],
            additionalProperties: false].asImmutable()

    /** Tests replace it; production asks for the client on each call. */
    static Closure<ModelGateway> gatewayFor = { def ec -> AnthropicModelGateway.perRequest(ec) }
    /** The agent switch: the deployment's, then the tenant's. */
    static Closure<Boolean> enabled = { def ec, String tenantId -> AuditRunWriter.enabledFor(ec, tenantId) }
    /** The tenant this thread runs as (the service wraps the call in withSystemTenant). */
    static Closure<String> activeTenant = { def ec -> TenantAccessSupport.currentActiveTenantUserGroupId(ec) }
    static Closure<Map> read = { def ec, String tenantId, String runResultId -> RunTriageSupport.unexplained(ec, tenantId, runResultId) }
    /** pair (recordKey NUL dataHash) to [sort, at] for this run's triage rows of these keys. */
    static Closure<Map<String, Map>> triaged = { def ec, String tenantId, String savedRunId, Collection<String> keys ->
        RunTriageSupport.triaged(ec, tenantId, savedRunId, keys)
    }
    static Closure<List<Map>> claim = { def ec, String tenantId, Map run, List<Map> rows, int max -> RunTriageSupport.claim(ec, tenantId, run, rows, max) }
    static Closure release = { def ec, String tenantId, String savedRunId, List<Map> rows, boolean asked ->
        RunTriageSupport.release(ec, tenantId, savedRunId, rows, asked)
    }
    static Closure<String> openProposal = { def ec, String tenantId, String savedRunId, Map row -> RunTriageSupport.openProposal(ec, tenantId, savedRunId, row) }
    static Closure<Map> detail = { def ec, String tenantId, Map run, Collection<String> keys, Collection<String> foldCodes ->
        RunTriageSupport.detail(ec, tenantId, run, keys, foldCodes)
    }
    static Closure<Map> foldFacts = { def ec, String tenantId, String savedRunId, String code ->
        TreeFold.counts(ec, tenantId, savedRunId, code, TreeFoldGate.current())
    }
    static Closure<TreeFoldGate.Settings> foldSettings = { -> TreeFoldGate.current() }
    static Closure<Map> applyFold = { def ec, String tenantId, String savedRunId, String code, List tree ->
        RunTriageSupport.applyFold(ec, tenantId, savedRunId, code, tree)
    }
    static Closure<Map> propose = { def ec, String tenantId, Map run, String recordKey, Map row, String reason, Map evidence ->
        RunTriageSupport.propose(ec, tenantId, run, recordKey, row, reason, evidence)
    }
    static Closure<String> store = { def ec, String tenantId, Map fields -> RunTriageSupport.store(ec, tenantId, fields) }
    static Closure<Long> spentToday = { def ec, String tenantId -> AgentUsageLedger.todayCostMicros(ec, tenantId) }
    /** The worst case held on the tenant's day: a reservation id, or null when the day cannot take it. */
    static Closure<String> reserve = { def ec, String tenantId, String model, long worstMicros, long capMicros ->
        AgentUsageLedger.reserveWriter(ec, tenantId, AgentConfigDefaults.RUN_TRIAGE, model, worstMicros, capMicros)
    }
    static Closure<Long> settle = { def ec, String tenantId, String reservation, def usage, String model, AgentConfig cfg ->
        AgentUsageLedger.settleWriter(ec, tenantId, reservation, usage, model, cfg)
    }
    static Closure unreserve = { def ec, String tenantId, String reservation -> AgentUsageLedger.releaseWriter(ec, tenantId, reservation) }
    private static final Map<String, Closure> DEFAULTS = [gatewayFor: gatewayFor, enabled: enabled, activeTenant: activeTenant, read: read,
            triaged: triaged, claim: claim, release: release, openProposal: openProposal, detail: detail, foldFacts: foldFacts,
            foldSettings: foldSettings, applyFold: applyFold, propose: propose, store: store, spentToday: spentToday, reserve: reserve,
            settle: settle, unreserve: unreserve].asImmutable()

    /** Tests: every seam back to the one production uses. */
    static void resetForTests() {
        gatewayFor = DEFAULTS.gatewayFor; enabled = DEFAULTS.enabled; activeTenant = DEFAULTS.activeTenant; read = DEFAULTS.read
        triaged = DEFAULTS.triaged; claim = DEFAULTS.claim; release = DEFAULTS.release; openProposal = DEFAULTS.openProposal
        detail = DEFAULTS.detail; foldFacts = DEFAULTS.foldFacts; foldSettings = DEFAULTS.foldSettings; applyFold = DEFAULTS.applyFold
        propose = DEFAULTS.propose; store = DEFAULTS.store; spentToday = DEFAULTS.spentToday; reserve = DEFAULTS.reserve
        settle = DEFAULTS.settle; unreserve = DEFAULTS.unreserve
    }

    /**
     * The service's entry (triage#RunUnexplained, async after NOTIFY): the triage in the run's tenant. No one signed in: as the
     * system tenant. A person signed in (the Run button's worker): that tenant requested, membership checked; not a member,
     * skipped (NOT_MEMBER); the membership read or the switch failing, skipped (TENANT_UNREADABLE). The result is logged.
     * Never throws.
     */
    static Map run(def ec, String tenantId, String runResultId) {
        String userId = null
        Map out
        try {
            userId = ec?.user?.userId
            if (!userId) {
                out = (Map) TenantAccessSupport.withSystemTenant(tenantId) { -> triage(ec, tenantId, runResultId) }
            } else {
                out = (Map) TenantAccessSupport.withCallerTenant(ec, tenantId) { -> triage(ec, tenantId, runResultId) }
            }
        } catch (ArtifactAuthorizationException e) {
            out = skip(empty(), runResultId, "NOT_MEMBER", "the signed-in user ${userId} is not a member of the run's tenant ${tenantId}")
        } catch (Exception e) {
            // triage itself never throws: this is the tenant's membership read or the switch into it.
            out = skip(empty(), runResultId, "TENANT_UNREADABLE", "the run's tenant ${tenantId} could not be entered: ${e.class.simpleName}")
        }
        logger.info("Run triage of {}: {} sorted, proposals {}, folds {}, {} left{}", runResultId, out.sorted, out.proposals, out.folds, out.left,
                out.skipped ? ", skipped ${out.skipped}".toString() : "")
        return out
    }

    private static Map empty() { return [sorted: 0, proposals: [], reused: [], folds: [], left: 0, skipped: null] }

    /** Every skip is logged with its reason at info, and answered. */
    private static Map skip(Map out, String runResultId, String reason, String detail, Map more = [:]) {
        logger.info("Run triage of {} skipped: {} ({})", runResultId, reason, detail)
        return out + more + [skipped: reason]
    }

    /**
     * Triages one run result, in the tenant the thread already works in. Answers {sorted, proposals, reused, folds [{code,
     * status, refusal}], left, skipped}: sorted counts the rows recorded, reused the open proposals rows were linked to
     * instead, left the fresh rows not claimed this time (over the cap, or another triage's), skipped why nothing ran
     * (NO_RESULT, NOT_ACTIVE_TENANT, AGENT_OFF, NOTHING_FRESH, UNPRICED, OVER_BUDGET, FAILED) or null.
     */
    static Map triage(def ec, String tenantId, String runResultId, AgentConfig cfg = null, AgentLimits lim = null) {
        Map out = empty()
        if (!tenantId || !runResultId) return skip(out, runResultId, "NO_RESULT", "no tenant or run result named")
        try {
            String working = activeTenant.call(ec)
            if (working != tenantId) return skip(out, runResultId, "NOT_ACTIVE_TENANT", "the thread works in ${working}, not the run's ${tenantId}")
            if (!enabled.call(ec, tenantId)) return skip(out, runResultId, "AGENT_OFF", "the agent is off for ${tenantId}")
            cfg = cfg ?: AgentConfig.current(ec)
            lim = lim ?: AgentLimits.read()
            Map run = read.call(ec, tenantId, runResultId)
            if (run == null) return skip(out, runResultId, "NO_RESULT", "the result is not the tenant's, has no saved run or no document")
            String savedRunId = run.savedRunId as String

            List<Map> ordered = due(ec, tenantId, savedRunId, (List<Map>) (run.rows ?: []))
            List<Map> candidates = foldCandidates(ec, tenantId, savedRunId, (Map) run.borrowCounts, runResultId)
            if (!ordered && !candidates) return skip(out, runResultId, "NOTHING_FRESH", "no Unexplained row is new or due again and no code is due a fold")

            String model = cfg.model(AgentConfigDefaults.RUN_TRIAGE)
            ModelPrice price = cfg.price(model)
            if (price == null) return skip(out, runResultId, "UNPRICED", "the model '${model}' has no price", [left: ordered.size()])
            long capMicros = ((cfg.tenantCap(tenantId) ?: lim.dailyUsdCapPerTenant) * 1_000_000G).longValue()
            if (((spentToday.call(ec, tenantId) ?: 0L) as long) >= capMicros) {
                return skip(out, runResultId, "OVER_BUDGET", "the tenant's day is spent", [left: ordered.size()])
            }

            List<Map> picked = claim.call(ec, tenantId, run, ordered, Math.max(0, lim.runTriageMaxRows)) ?: []
            out.left = ordered.size() - picked.size()
            if (!picked && !candidates) return skip(out, runResultId, "NOTHING_FRESH", "every due row is another triage's")
            return ask(ec, tenantId, run, picked, candidates, model, price, capMicros, cfg, lim, out)
        } catch (Exception e) {
            return skip(out, runResultId, "FAILED", e.message ?: e.class.simpleName)
        }
    }

    /**
     * The rows due: none triaged with this key and data, and none another triage has in flight. Never tried first (in the
     * document's order), then the ones asked and not sorted (and abandoned claims), the longest-waiting first, so a row past
     * the cap is reached on a later run. A key twice with different data is two rows; the same pair twice is one.
     */
    private static List<Map> due(def ec, String tenantId, String savedRunId, List<Map> rows) {
        List<Map> pairs = rows.unique(false) { "${it.recordKey}\u0000${it.dataHash}".toString() }
        Map<String, Map> states = triaged.call(ec, tenantId, savedRunId, pairs.collect { it.recordKey as String }.unique()) ?: [:]
        long staleBefore = System.currentTimeMillis() - RunTriageSupport.CLAIM_STALE_MS
        List<Map> never = [], retry = []
        pairs.each { Map r ->
            Map st = states["${r.recordKey}\u0000${r.dataHash}".toString()]
            if (st == null) never << r
            else if (st.sort == RunTriageSupport.TRIED || (st.sort == RunTriageSupport.CLAIMED && ((st.at ?: 0L) as long) < staleBefore)) retry << r
        }
        return never + retry.sort { ((states["${it.recordKey}\u0000${it.dataHash}".toString()].at ?: 0L) as long) }
    }

    /** The request, its reservation and every write after it. Claimed rows not sorted are given back; a failure gives all back. */
    private static Map ask(def ec, String tenantId, Map run, List<Map> picked, List<Map> candidates, String model, ModelPrice price,
                           long capMicros, AgentConfig cfg, AgentLimits lim, Map out) {
        String runResultId = run.runResultId as String
        String reservation = null
        boolean sent = false, asked = false
        try {
            Map d = detail.call(ec, tenantId, run, picked.collect { it.recordKey as String }, candidates.collect { it.code as String })
            Map facts = facts(picked, candidates, d)
            MessageCreateParams params = params(facts, cfg, lim)
            long worst = AgentRoleLoop.worstCaseCostMicros(price, params, (long) lim.runTriageMaxTokens)
            reservation = reserve.call(ec, tenantId, model, worst, capMicros)
            if (!reservation) {
                release.call(ec, tenantId, run.savedRunId as String, picked, false)
                return skip(out, runResultId, "OVER_BUDGET", "${worst} micro-USD would pass the tenant's day", [left: (out.left as int) + picked.size()])
            }
            // A gateway that cannot be had, or one that refuses before any request leaves (no key, a base URL outside the
            // allow-list: ModelUnavailableException), spent nothing: its reservation is given back below.
            ModelGateway gateway = gatewayFor.call(ec)
            Message message
            try {
                sent = true
                message = gateway.send(params, Duration.ofMillis(lim.runTriageTimeoutMs), lim)
            } catch (ModelUnavailableException e) {
                sent = false
                throw e
            }
            asked = true
            long cost = (settle.call(ec, tenantId, reservation, message.usage(), message.model()?.asString() ?: model, cfg) ?: 0L) as long
            reservation = null
            logger.info("Run triage of {}: {} row(s), {} fold candidate(s), {} micro-USD", runResultId, picked.size(), candidates.size(), cost)
            Map kept = checked(facts, OneShotSupport.answer(message), lim)
            ((Map) kept.refused).each { Object row, Object why -> logger.info("Run triage of {}: sort of {} refused: {}", runResultId, row, why) }

            Map<String, Map> byId = new LinkedHashMap<>()
            picked.eachWithIndex { Map r, int i -> byId.put("r${i + 1}".toString(), r) }
            writeSorts(ec, tenantId, run, byId, (Map<String, Map>) kept.sorts, d, out)
            List<Map> unsorted = byId.findAll { !((Map) kept.sorts).containsKey(it.key) }.values().toList()
            if (unsorted) release.call(ec, tenantId, run.savedRunId as String, unsorted, true)
            writeFolds(ec, tenantId, run, candidates, (Map<String, List<Map>>) kept.folds, d, out)
            return out
        } catch (Exception e) {
            // Never sent: the reservation is given back. Sent and unanswered: it may have been billed, so it stands.
            if (reservation && !sent) unreserve.call(ec, tenantId, reservation)
            // Only rows still CLAIMED are given back (a row already recorded stays).
            try {
                release.call(ec, tenantId, run.savedRunId as String, picked, asked)
            } catch (Throwable failed) {
                // Logged, never thrown: the request's own failure is the one the caller sees (final review item 8).
                logger.warn("Run triage of {}: claims not given back after {}: {}", runResultId, e.class.simpleName, failed.class.simpleName)
            }
            throw e
        }
    }

    /** The codes this run borrowed whose borrows on the run pass BORROWS_BEFORE_FOLD and that the gate does not hold. */
    private static List<Map> foldCandidates(def ec, String tenantId, String savedRunId, Map borrowCounts, String runResultId) {
        if (!borrowCounts) return []
        TreeFoldGate.Settings settings = foldSettings.call()
        if (settings == null || !settings.enabled) {
            logger.info("Run triage of {}: no fold drafted (folds are off, darpan.fold.enabled)", runResultId)
            return []
        }
        long now = System.currentTimeMillis()
        List<Map> out = []
        borrowCounts.each { Object code, Object n ->
            if (!(n instanceof Number) || ((Number) n).intValue() <= 0) return
            Map counts = foldFacts.call(ec, tenantId, savedRunId, code as String) ?: [:]
            if (TreeFoldGate.held(counts + [code: code, now: now], settings) == null) out << [code: code as String, borrowCount: counts.borrowCount]
        }
        return out
    }

    /** What the model reads: the rows by id, the run's tree, the tenant's causes, look-alikes and the fold candidates. Pure. */
    static Map facts(List<Map> picked, List<Map> candidates, Map d) {
        Map views = (Map) (d.views ?: [:])
        Map borrowed = (Map) (d.borrowed ?: [:])
        Map<String, Map> codes = ((List<Map>) (d.codes ?: [])).collectEntries { [(it.code): it] }
        List<Map> rows = []
        picked.eachWithIndex { Map r, int i -> rows << [id: "r${i + 1}".toString(), bucket: r.bucket, row: views[r.recordKey]] }
        return [rows      : rows,
                tree      : ((List<Map>) (d.tree ?: [])).collect { Map n ->
                    [key: n.key, parent: n.parent, code: n.conclusion, label: n.label, bucket: n.bucket, outcome: n.outcome,
                     conditions: ((List<Map>) (n.conditions ?: [])).collect { Map c ->
                         [subject: c.subject, presence: c.presence, field: c.field, operator: c.operator, values: c.values] }]
                },
                codes     : codes.values().collect { Map c -> c.subMap(["code", "label", "kind", "fix", "conditions"]).findAll { it.value != null } },
                lookalikes: d.lookalikes ?: [:],
                folds     : candidates.collect { Map c ->
                    [code: c.code, label: codes[c.code]?.label, times: c.borrowCount, rows: ((List<Map>) (borrowed[c.code] ?: [])).collect { it.view }]
                }]
    }

    static MessageCreateParams params(Map facts, AgentConfig cfg, AgentLimits lim) {
        return OneShotSupport.params(cfg.model(AgentConfigDefaults.RUN_TRIAGE), (long) lim.runTriageMaxTokens,
                cfg.prompt("run-triage"), "<facts>\n" + fenced(JsonOutput.toJson(facts)) + "\n</facts>",
                [effort: "medium", format: [type: "json_schema", schema: SCHEMA]])
    }

    /**
     * JSON that cannot close the facts fence: every "</" is written "<\\/" (the same string to a JSON reader). Keys and values
     * from a system's data are already strict tokens or "<populated>" (RunTriageSupport.view); this also covers the tenant's
     * own labels and fixes. Pure.
     */
    static String fenced(String json) {
        return json.replace("</", "<\\/")
    }

    /**
     * {sorts: rowId -> [sort, code, conditions, evidence], folds: code -> conditions, refused: rowId -> why}. A sort is kept
     * when its row is one of the facts' rows, its sort known, its evidence one short line with no braces and no word the
     * editors never read (UNSAID: the evidence becomes a proposal's reason), every condition well formed, and (for
     * EXISTING_CAUSE) its code one of the tenant's causes; the first kept per row wins. A fold is kept for a candidate code
     * with at least one condition, every one well formed. Pure.
     */
    static Map checked(Map facts, Object answer, AgentLimits lim) {
        Map<String, Map> sorts = new LinkedHashMap<>()
        Map<String, List<Map>> folds = new LinkedHashMap<>()
        Map<String, String> refused = new LinkedHashMap<>()
        Map out = [sorts: sorts, folds: folds, refused: refused]
        if (!(answer instanceof Map)) return out
        Set<String> rowIds = ((List<Map>) (facts.rows ?: [])).collect { it.id as String } as Set<String>
        Set<String> causes = ((List<Map>) (facts.codes ?: [])).findAll { (it.kind ?: "CAUSE") == "CAUSE" }.collect { it.code as String } as Set<String>
        Set<String> foldCodes = ((List<Map>) (facts.folds ?: [])).collect { it.code as String } as Set<String>
        Object answeredSorts = ((Map) answer).get("sorts")
        (answeredSorts instanceof List ? (List) answeredSorts : []).each { Object s ->
            if (!(s instanceof Map)) return
            Map m = (Map) s
            String row = m.row as String
            if (!rowIds.contains(row) || sorts.containsKey(row) || !SORTS.contains(m.sort)) return
            String evidence = OneShotSupport.oneLine(m.evidence)
            if (!evidence || evidence.length() > lim.runTriageTextMaxChars || evidence.contains("{") || evidence.contains("}")) return
            if (UNSAID.matcher(evidence).find()) {
                // Refused, not stripped: an editor reads it as written, and a word cut out leaves a sentence nobody wrote.
                refused.putIfAbsent(row, "its evidence names where the cause came from (borrow), which editors never read")
                return
            }
            List<Map> conditions = conditionsOf(m.conditions)
            if (conditions == null) return
            String code = m.sort == "EXISTING_CAUSE" ? (m.code as String)?.trim() : null
            if (m.sort == "EXISTING_CAUSE" && !causes.contains(code)) return
            sorts.put(row, [sort: m.sort, code: code, conditions: conditions, evidence: evidence])
        }
        Object answeredFolds = ((Map) answer).get("folds")
        (answeredFolds instanceof List ? (List) answeredFolds : []).each { Object f ->
            if (!(f instanceof Map)) return
            String code = ((Map) f).code as String
            if (!foldCodes.contains(code) || folds.containsKey(code)) return
            List<Map> conditions = conditionsOf(((Map) f).conditions)
            if (conditions) folds.put(code, conditions)
        }
        return out
    }

    /** The conditions in canonical form, or null when any is malformed (an unknown operator, a bad field, a blank value). */
    private static List<Map> conditionsOf(Object raw) {
        if (raw == null) return []
        if (!(raw instanceof List) || ((List) raw).size() > MAX_CONDITIONS) return null
        List<Map> out = []
        for (Object c : (List) raw) {
            if (!(c instanceof Map)) return null
            Map m = (Map) c
            String subject = m.subject as String, field = m.field as String, operator = m.operator as String
            if (!SUBJECTS.contains(subject) || !OPERATORS.contains(operator) || field == null || !(field ==~ FIELD_PATTERN)) return null
            if (!(m.values instanceof List)) return null
            List<String> values = ((List) m.values).collect { it as String }
            if (operator in PRESENCE_OPERATORS) {
                if (values) return null
                out << [subject: subject, field: field, operator: operator, values: values]
                continue
            }
            if (!values || values.size() > MAX_VALUES) return null
            if (values.any { String v -> v ==~ DATED }) return null
            if (values.any { String v -> !usableValue(v) }) return null
            if (operator in NUMBER_OPERATORS && (values.size() != 1 || !values[0].isBigDecimal())) return null
            out << [subject: subject, field: field, operator: operator, values: values]
        }
        return out
    }

    /**
     * A condition whose every value is a key of the rows being sorted names those records, not what they share: it pins them
     * under the cause and catches nothing new, so it is no rule.
     */
    static boolean pins(Map condition, Set<String> ownKeys) {
        List values = (List) (condition?.values ?: [])
        return values && values.every { ownKeys.contains(darpan.common.ValueSupport.normalize(it)) }
    }

    /** A value a lever stores as written: not blank, already normalized, no list separator, no braces. */
    private static boolean usableValue(String v) {
        return v != null && v.trim() && v == AgentRedaction.normalize(v).trim() && !v.contains(",") && !v.contains("{") && !v.contains("}")
    }

    /**
     * One RunTriage row per kept sort. EXISTING_CAUSE sorts with conditions, all on FILE_1 (a row lever reads the first
     * side), are grouped by code and conditions into one proposal: the run's node of the code widened (its fix and bucket
     * kept), or a new node with the row's bucket and the fix the tenant wrote for the code.
     */
    private static void writeSorts(def ec, String tenantId, Map run, Map<String, Map> byId, Map<String, Map> sorts, Map d, Map out) {
        Set<String> inTree = ((List<Map>) (d.tree ?: [])).collect { it.conclusion as String } as Set<String>
        Map<String, Map> codes = ((List<Map>) (d.codes ?: [])).collectEntries { [(it.code): it] }
        Map<String, List<String>> groups = new LinkedHashMap<>()
        Set<String> ownKeys = byId.values().collect { darpan.common.ValueSupport.normalize(it.recordKey) }.findAll { it } as Set<String>
        Map<String, List<Map>> ruleOf = [:]
        byId.each { String id, Map r ->
            Map s = sorts[id]
            if (s?.sort != "EXISTING_CAUSE" || !s.conditions || ((List<Map>) s.conditions).any { it.subject != "FILE_1" }) return
            List<Map> rule = ((List<Map>) s.conditions).findAll { !pins(it, ownKeys) }
            if (!rule) return   // only the rows' own keys: a re-filing under the cause, no rule (RAILS 2026-12-11, 49 drafts)
            ruleOf[id] = rule
            groups.computeIfAbsent(JsonOutput.toJson([s.code, rule])) { [] } << id
        }
        Map<String, String> proposalOf = [:]
        groups.each { String group, List<String> ids ->
            Map first = sorts[ids[0]] + [conditions: ruleOf[ids[0]]]
            String code = first.code as String
            List<String> keys = ids.collect { byId[it].recordKey as String }
            boolean widened = inTree.contains(code)
            Map row = [conclusionCode: code, parentConclusionCode: null,
                       bucket: widened ? null : byId[ids[0]].bucket, fixActionTemplate: widened ? null : (codes[code]?.fix ?: null),
                       conditions: ((List<Map>) first.conditions).collect { Map c ->
                           [fieldExpression: c.field, operator: c.operator, checkValue: c.values ? ((List) c.values).join(",") : null] }]
            String reason = "The run triage read ${keys.size()} Unexplained row(s) (${keys.take(5).join(', ')}${keys.size() > 5 ? ', ...' : ''}) as ${code}: ${first.evidence}".toString()
            Map evidence = [origin: "AGENT", runTriage: true, runResultId: run.runResultId, savedRunId: run.savedRunId, sort: "EXISTING_CAUSE",
                            recordKeys: keys, found: ids.collect { sorts[it].evidence }]
            String open = openProposal.call(ec, tenantId, run.savedRunId as String, row)
            if (open) {
                ids.each { proposalOf[it] = open }
                ((List) out.reused) << open
                return
            }
            Map made = propose.call(ec, tenantId, run, keys[0], row, reason.take(REASON_MAX_CHARS), evidence)
            if (made?.proposalId) {
                ids.each { proposalOf[it] = made.proposalId as String }
                ((List) out.proposals) << made.proposalId
            } else {
                logger.info("Run triage of {}: the {} proposal was not made ({})", run.runResultId, code, made?.error)
            }
        }
        byId.each { String id, Map r ->
            Map s = sorts[id]
            if (s == null) return
            store.call(ec, tenantId, [savedRunId: run.savedRunId, runResultId: run.runResultId, recordKey: r.recordKey, dataHash: r.dataHash,
                                      sort: s.sort, proposalId: proposalOf[id],
                                      evidence: JsonOutput.toJson([found: s.evidence, code: s.code, conditions: s.conditions])])
            out.sorted = (out.sorted as int) + 1
        }
    }

    /** Each kept fold drafted on the run's tree and handed to apply#TreeFold; whatever it answers is recorded, a refusal too. */
    private static void writeFolds(def ec, String tenantId, Map run, List<Map> candidates, Map<String, List<Map>> folds, Map d, Map out) {
        Map<String, Map> codes = ((List<Map>) (d.codes ?: [])).collectEntries { [(it.code): it] }
        Map buckets = (Map) (d.borrowedBuckets ?: [:])
        Map fixes = (Map) (d.fixes ?: [:])
        candidates.each { Map c ->
            String code = c.code as String
            List<Map> conditions = folds[code]
            if (!conditions) return
            List<Map> tree = RunTriageSupport.foldTree((List<Map>) (d.tree ?: []), code, conditions, (List<String>) (buckets[code] ?: []),
                    (List<String>) (fixes[code] ?: []), codes[code]?.label as String)
            Map done = applyFold.call(ec, tenantId, run.savedRunId as String, code, tree) ?: [status: "ERROR"]
            store.call(ec, tenantId, [savedRunId: run.savedRunId, runResultId: run.runResultId, recordKey: RunTriageSupport.FOLD_KEY_PREFIX + code,
                                      sort: RunTriageSupport.FOLD, proposalId: done.proposalId,
                                      evidence: JsonOutput.toJson([code: code, status: done.status, refusal: done.refusal, why: done.why,
                                                                   borrowCount: c.borrowCount, conditions: conditions, prediction: done.prediction])])
            ((List) out.folds) << [code: code, status: done.status, refusal: done.refusal]
        }
    }
}
