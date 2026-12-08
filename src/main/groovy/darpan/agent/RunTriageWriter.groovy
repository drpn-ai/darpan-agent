package darpan.agent

import com.anthropic.models.messages.Message
import com.anthropic.models.messages.MessageCreateParams
import darpan.agent.claude.AnthropicModelGateway
import darpan.agent.claude.ModelGateway
import darpan.agent.config.AgentConfig
import darpan.agent.config.AgentConfigDefaults
import darpan.agent.config.AgentLimits
import darpan.agent.config.ModelPrice
import darpan.agent.loop.AgentUsageLedger
import darpan.agent.pipeline.TreeFold
import darpan.agent.pipeline.TreeFoldGate
import darpan.facade.common.TenantAccessSupport
import groovy.json.JsonOutput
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
 * <p>Off with the agent (deployment or tenant switch): nothing runs. Folds off (darpan.fold.enabled N): no fold is drafted.
 * A row is sent once per data: one whose key and data hash were triaged on the run before is skipped. At most
 * runTriageMaxRows rows a run; the rest are not marked and wait for the next run. Over the tenant's daily cap nothing is
 * asked and nothing marked. Never throws.</p>
 */
class RunTriageWriter {
    private static final Logger logger = LoggerFactory.getLogger(RunTriageWriter.class)

    /** The role's tools: none. The model reads only the facts it is given; it can neither look up nor write. */
    static final List<String> TOOLS = [].asImmutable()
    static final List<String> SORTS = ["EXISTING_CAUSE", "NEW_CAUSE", "NEEDS_CODE", "UNKNOWN"].asImmutable()
    static final List<String> SUBJECTS = ["FILE_1", "FILE_2"].asImmutable()
    static final List<String> OPERATORS = ["IN", "STARTS_WITH_ANY", "GT", "LT", "WITHIN_HOURS"].asImmutable()
    static final List<String> NUMBER_OPERATORS = ["GT", "LT", "WITHIN_HOURS"].asImmutable()
    /** A condition's field: a name or a dotted path, as the tree's own conditions name them. */
    static final String FIELD_PATTERN = /[A-Za-z][A-Za-z0-9_.]*/
    static final int MAX_CONDITIONS = 5
    static final int MAX_VALUES = 20
    static final int REASON_MAX_CHARS = 4000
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
    static Closure<Set<String>> seen = { def ec, String tenantId, String savedRunId, Collection<String> keys ->
        RunTriageSupport.seenPairs(ec, tenantId, savedRunId, keys)
    }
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
    private static final Map<String, Closure> DEFAULTS = [gatewayFor: gatewayFor, enabled: enabled, activeTenant: activeTenant, read: read,
            seen: seen, detail: detail, foldFacts: foldFacts, foldSettings: foldSettings, applyFold: applyFold, propose: propose,
            store: store, spentToday: spentToday].asImmutable()

    /** Tests: every seam back to the one production uses. */
    static void resetForTests() {
        gatewayFor = DEFAULTS.gatewayFor; enabled = DEFAULTS.enabled; activeTenant = DEFAULTS.activeTenant; read = DEFAULTS.read
        seen = DEFAULTS.seen; detail = DEFAULTS.detail; foldFacts = DEFAULTS.foldFacts; foldSettings = DEFAULTS.foldSettings
        applyFold = DEFAULTS.applyFold; propose = DEFAULTS.propose; store = DEFAULTS.store; spentToday = DEFAULTS.spentToday
    }

    /**
     * Triages one run result. Answers {sorted, proposals, folds [{code, status, refusal}], left, skipped}: sorted counts the
     * rows recorded, left the rows over the cap (unmarked, for the next run; so is a row the model did not sort), skipped why nothing
     * ran (NO_RESULT, NOT_ACTIVE_TENANT, AGENT_OFF, UNPRICED, OVER_BUDGET, FAILED) or null.
     */
    static Map triage(def ec, String tenantId, String runResultId, AgentConfig cfg = null, AgentLimits lim = null) {
        Map out = [sorted: 0, proposals: [], folds: [], left: 0, skipped: null]
        if (!tenantId || !runResultId) return out + [skipped: "NO_RESULT"]
        try {
            if (activeTenant.call(ec) != tenantId) return out + [skipped: "NOT_ACTIVE_TENANT"]
            if (!enabled.call(ec, tenantId)) return out + [skipped: "AGENT_OFF"]
            cfg = cfg ?: AgentConfig.current(ec)
            lim = lim ?: AgentLimits.read()
            Map run = read.call(ec, tenantId, runResultId)
            if (run == null) return out + [skipped: "NO_RESULT"]
            String savedRunId = run.savedRunId as String

            // The rows not triaged with this data before (a key once), at most the cap; the rest wait unmarked.
            List<Map> rows = ((List<Map>) (run.rows ?: [])).unique(false) { it.recordKey }
            Set<String> done = seen.call(ec, tenantId, savedRunId, rows.collect { it.recordKey as String }) ?: ([] as Set<String>)
            List<Map> fresh = rows.findAll { !done.contains("${it.recordKey}\u0000${it.dataHash}".toString()) }
            List<Map> picked = fresh.take(Math.max(0, lim.runTriageMaxRows))
            out.left = fresh.size() - picked.size()

            List<Map> candidates = foldCandidates(ec, tenantId, savedRunId, (Map) run.borrowCounts)
            if (!picked && !candidates) return out

            String model = cfg.model(AgentConfigDefaults.RUN_TRIAGE)
            ModelPrice price = cfg.price(model)
            if (price == null) {
                logger.warn("Run triage of {}: the model '{}' has no price; nothing asked", runResultId, model)
                return out + [skipped: "UNPRICED", left: fresh.size()]
            }
            long capMicros = ((cfg.tenantCap(tenantId) ?: lim.dailyUsdCapPerTenant) * 1_000_000G).longValue()
            long spent = (spentToday.call(ec, tenantId) ?: 0L) as long
            if (spent >= capMicros) return out + [skipped: "OVER_BUDGET", left: fresh.size()]

            Map d = detail.call(ec, tenantId, run, picked.collect { it.recordKey as String }, candidates.collect { it.code as String })
            Map facts = facts(picked, candidates, d)
            MessageCreateParams params = params(facts, cfg, lim)
            long promptChars = (cfg.prompt("run-triage") ?: "").length() + JsonOutput.toJson(facts).length()
            long worst = ((price.input * (promptChars.intdiv(CHARS_PER_TOKEN) + 1)) + (price.output * lim.runTriageMaxTokens)).longValue()
            if (spent + worst > capMicros) return out + [skipped: "OVER_BUDGET", left: fresh.size()]

            Message message = gatewayFor.call(ec).send(params, Duration.ofMillis(lim.runTriageTimeoutMs), lim)
            // OC186: an answer is spend on the tenant's ledger, refused or cut too (it was billed)
            long cost = AgentUsageLedger.recordWriter(ec, tenantId, AgentConfigDefaults.RUN_TRIAGE, message.usage(),
                    message.model()?.asString() ?: model, cfg)
            logger.info("Run triage of {}: {} row(s), {} fold candidate(s), {} micro-USD", runResultId, picked.size(), candidates.size(), cost)
            Map kept = checked(facts, OneShotSupport.answer(message), lim)

            Map<String, Map> byId = new LinkedHashMap<>()
            picked.eachWithIndex { Map r, int i -> byId.put("r${i + 1}".toString(), r) }
            writeSorts(ec, tenantId, run, byId, (Map<String, Map>) kept.sorts, d, out)
            writeFolds(ec, tenantId, run, candidates, (Map<String, List<Map>>) kept.folds, d, out)
            return out
        } catch (Exception e) {
            logger.warn("Run triage of {} failed ({}); its rows wait for the next run", runResultId, e.message ?: e.class.simpleName)
            return out + [skipped: "FAILED"]
        }
    }

    /** The codes this run borrowed whose borrows on the run pass BORROWS_BEFORE_FOLD and that the gate does not hold. */
    private static List<Map> foldCandidates(def ec, String tenantId, String savedRunId, Map borrowCounts) {
        TreeFoldGate.Settings settings = foldSettings.call()
        if (settings == null || !settings.enabled || !borrowCounts) return []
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
                    [code: c.code, label: codes[c.code]?.label, borrowCount: c.borrowCount, rows: ((List<Map>) (borrowed[c.code] ?: [])).collect { it.view }]
                }]
    }

    static MessageCreateParams params(Map facts, AgentConfig cfg, AgentLimits lim) {
        return OneShotSupport.params(cfg.model(AgentConfigDefaults.RUN_TRIAGE), (long) lim.runTriageMaxTokens,
                cfg.prompt("run-triage"), "<facts>\n" + JsonOutput.toJson(facts) + "\n</facts>",
                [effort: "medium", format: [type: "json_schema", schema: SCHEMA]])
    }

    /**
     * {sorts: rowId -> [sort, code, conditions, evidence], folds: code -> conditions}. A sort is kept when its row is one of
     * the facts' rows, its sort known, its evidence one short line with no braces, every condition well formed, and (for
     * EXISTING_CAUSE) its code one of the tenant's causes; the first kept per row wins. A fold is kept for a candidate code
     * with at least one condition, every one well formed. Pure.
     */
    static Map checked(Map facts, Object answer, AgentLimits lim) {
        Map<String, Map> sorts = new LinkedHashMap<>()
        Map<String, List<Map>> folds = new LinkedHashMap<>()
        Map out = [sorts: sorts, folds: folds]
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
            if (!values || values.size() > MAX_VALUES) return null
            if (values.any { String v -> !usableValue(v) }) return null
            if (operator in NUMBER_OPERATORS && (values.size() != 1 || !values[0].isBigDecimal())) return null
            out << [subject: subject, field: field, operator: operator, values: values]
        }
        return out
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
        byId.each { String id, Map r ->
            Map s = sorts[id]
            if (s?.sort != "EXISTING_CAUSE" || !s.conditions || ((List<Map>) s.conditions).any { it.subject != "FILE_1" }) return
            groups.computeIfAbsent(JsonOutput.toJson([s.code, s.conditions])) { [] } << id
        }
        Map<String, String> proposalOf = [:]
        groups.each { String group, List<String> ids ->
            Map first = sorts[ids[0]]
            String code = first.code as String
            List<String> keys = ids.collect { byId[it].recordKey as String }
            boolean widened = inTree.contains(code)
            Map row = [conclusionCode: code, parentConclusionCode: null,
                       bucket: widened ? null : byId[ids[0]].bucket, fixActionTemplate: widened ? null : (codes[code]?.fix ?: null),
                       conditions: ((List<Map>) first.conditions).collect { Map c ->
                           [fieldExpression: c.field, operator: c.operator, checkValue: ((List) c.values).join(",")] }]
            String reason = "The run triage read ${keys.size()} Unexplained row(s) (${keys.take(5).join(', ')}${keys.size() > 5 ? ', ...' : ''}) as ${code}: ${first.evidence}".toString()
            Map evidence = [origin: "AGENT", runTriage: true, runResultId: run.runResultId, savedRunId: run.savedRunId, sort: "EXISTING_CAUSE",
                            recordKeys: keys, found: ids.collect { sorts[it].evidence }]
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
