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
import darpan.audit.FeedbackAgentSupport
import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder
import groovy.json.JsonOutput
import org.moqui.context.ArtifactAuthorizationException
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.time.Duration

/**
 * DAR-BE-467. Reads one note sent from a finding's feedback bubble (agent.AgentWriterServices.triage#Feedback, async after the
 * send or from the hourly sweep) and leaves its read on the note for Darpan staff: a sort, the existing cause it names, a
 * one-line summary and a draft answer to the sender. A note that asks for a brain or product change also becomes one
 * BrainChangeTicket (NEW_OR_WIDER_CAUSE, PRODUCT_BUG or DISPLAY), which staff take to /darpan-brain-intake.
 *
 * <p>One structured request (role FEEDBACK_TRIAGE, prompt feedback-triage) and no tools: server code reads every fact first
 * (the note, masked by PasteScrubber; the finding; the causes its run can name) and writes after the answer, checked. The
 * agent never answers the sender (`darpan-admin feedback reply` does, with staff's words), never applies a change and never
 * acknowledges the finding.</p>
 *
 * <p>It works in the note's tenant: as the system tenant with no one signed in (the sweep), as the sender's tenant (membership
 * checked) when the send's worker logs them in. Off with the agent (deployment or tenant switch): the note is not touched.
 * The note is claimed first (FeedbackAgentSupport.claim, a locked read), so the send's hand-off and the sweep never read it
 * twice at once. The request's worst case is reserved on the tenant's day before it is sent and settled after, like the run
 * triage. A try that stops before the model (unpriced, the day spent, no key) gives the claim back for the sweep an hour on;
 * one that reached the model is stamped whatever came back, since it was billed. Every skip is logged. Never throws.</p>
 */
class FeedbackTriageWriter {
    private static final Logger logger = LoggerFactory.getLogger(FeedbackTriageWriter.class)

    static final List<String> SORTS = FeedbackAgentSupport.SORTS
    /** The sorts that ask Darpan to change something, and the ticket category each becomes. */
    static final Map<String, String> TICKET_CATEGORY = [EXISTING_CAUSE: "NEW_OR_WIDER_CAUSE", NEW_CAUSE: "NEW_OR_WIDER_CAUSE",
                                                        PRODUCT_BUG: "PRODUCT_BUG", DISPLAY: "DISPLAY"].asImmutable()
    static final int DRAFT_MAX_CHARS = 1200
    static final int MAX_CAUSES = 200
    /** Words a draft never says to the sender: the workings behind it. */
    static final java.util.regex.Pattern UNSAID = ~/(?i)\b(ticket|agent|model|claude|ai)\b|https?:|www\./

    static final Map SCHEMA = [
            type                : "object",
            properties          : [sort   : [type: "string", enum: SORTS], causeId: [type: "string"],
                                   summary: [type: "string"], draft: [type: "string"]],
            required            : ["sort", "causeId", "summary", "draft"],
            additionalProperties: false].asImmutable()

    /** Tests replace it; production asks for the client on each call. */
    static Closure<ModelGateway> gatewayFor = { def ec -> AnthropicModelGateway.perRequest(ec) }
    /** The agent switch: the deployment's, then the tenant's. */
    static Closure<Boolean> enabled = { def ec, String tenantId -> AuditRunWriter.enabledFor(ec, tenantId) }
    /** The tenant this thread works in. */
    static Closure<String> activeTenant = { def ec -> TenantAccessSupport.currentActiveTenantUserGroupId(ec) }
    static Closure<Map> claim = { def ec, String tenantId, String feedbackId -> FeedbackAgentSupport.claim(ec, tenantId, feedbackId) }
    static Closure release = { def ec, String tenantId, String feedbackId, String why -> FeedbackAgentSupport.release(ec, tenantId, feedbackId, why) }
    static Closure record = { def ec, String tenantId, String feedbackId, Map read -> FeedbackAgentSupport.record(ec, tenantId, feedbackId, read) }
    /** The causes the finding's run can name ([id, label]); the tenant's whole catalog when the finding is gone. */
    static Closure<List<Map>> causes = { def ec, String findingId ->
        Map c = AgentReadSupport.brainCatalog(ec, findingId ?: null) ?: (findingId ? AgentReadSupport.brainCatalog(ec, null) : null)
        ec.message.clearErrors()
        return ((List<Map>) (c?.conclusions ?: [])).collect { [id: it.id, label: it.label] as Map }
    }
    static Closure<String> insertTicket = { def ec, Map fields ->
        BrainTicketSupport.insertOnce(ec, [ticketId: TenantScopedFinder.mintId(ec, "darpan.agent.BrainChangeTicket", "ticketId"),
                                           createdDate: ec.user.nowTimestamp] + fields)
    }
    /** The ticket already raised for this note (tenant, no conversation, the note's hash), or null. */
    static Closure<String> existingTicket = { def ec, String tenantId, String hash -> BrainTicketSupport.existingId(ec, tenantId, null, hash) }
    static Closure<Long> spentToday = { def ec, String tenantId -> AgentUsageLedger.todayCostMicros(ec, tenantId) }
    /** The worst case held on the tenant's day: a reservation id, or null when the day cannot take it. */
    static Closure<String> reserve = { def ec, String tenantId, String model, long worstMicros, long capMicros ->
        AgentUsageLedger.reserveWriter(ec, tenantId, AgentConfigDefaults.FEEDBACK_TRIAGE, model, worstMicros, capMicros)
    }
    static Closure<Long> settle = { def ec, String tenantId, String reservation, def usage, String model, AgentConfig cfg ->
        AgentUsageLedger.settleWriter(ec, tenantId, reservation, usage, model, cfg)
    }
    static Closure unreserve = { def ec, String tenantId, String reservation -> AgentUsageLedger.releaseWriter(ec, tenantId, reservation) }
    private static final Map<String, Closure> DEFAULTS = [gatewayFor: gatewayFor, enabled: enabled, activeTenant: activeTenant,
            claim: claim, release: release, record: record, causes: causes, insertTicket: insertTicket, existingTicket: existingTicket,
            spentToday: spentToday, reserve: reserve, settle: settle, unreserve: unreserve].asImmutable()

    /** Tests: every seam back to the one production uses. */
    static void resetForTests() {
        gatewayFor = DEFAULTS.gatewayFor; enabled = DEFAULTS.enabled; activeTenant = DEFAULTS.activeTenant; claim = DEFAULTS.claim
        release = DEFAULTS.release; record = DEFAULTS.record; causes = DEFAULTS.causes; insertTicket = DEFAULTS.insertTicket
        existingTicket = DEFAULTS.existingTicket; spentToday = DEFAULTS.spentToday; reserve = DEFAULTS.reserve
        settle = DEFAULTS.settle; unreserve = DEFAULTS.unreserve
    }

    /**
     * The service's entry: the triage in the note's tenant. No one signed in: as the system tenant. Someone signed in: that
     * tenant requested, membership checked; not a member, skipped (NOT_MEMBER). Never throws. Answers {sort, ticketId, skipped}.
     */
    static Map run(def ec, String tenantId, String feedbackId) {
        String userId = null
        Map out
        try {
            userId = ec?.user?.userId
            out = userId ? (Map) TenantAccessSupport.withCallerTenant(ec, tenantId) { -> triage(ec, tenantId, feedbackId) }
                    : (Map) TenantAccessSupport.withSystemTenant(tenantId) { -> triage(ec, tenantId, feedbackId) }
        } catch (ArtifactAuthorizationException e) {
            out = skip(feedbackId, "NOT_MEMBER", "the signed-in user ${userId} is not a member of ${tenantId}")
        } catch (Exception e) {
            out = skip(feedbackId, "TENANT_UNREADABLE", "the note's tenant ${tenantId} could not be entered: ${e.class.simpleName}")
        }
        logger.info("Feedback triage of {}: sort {}, ticket {}{}", feedbackId, out.sort, out.ticketId, out.skipped ? ", skipped ${out.skipped}".toString() : "")
        return out
    }

    private static Map skip(String feedbackId, String reason, String detail) {
        logger.info("Feedback triage of {} skipped: {} ({})", feedbackId, reason, detail)
        return [sort: null, ticketId: null, skipped: reason]
    }

    /**
     * Reads one note in the tenant the thread already works in. skipped: NO_NOTE, NOT_ACTIVE_TENANT, NOT_CLAIMED (read already,
     * another try holds it, or not the tenant's), AGENT_OFF, UNPRICED, OVER_BUDGET (each giving the claim back), NO_ANSWER or
     * FAILED (after the model: stamped).
     */
    static Map triage(def ec, String tenantId, String feedbackId, AgentConfig cfg = null, AgentLimits lim = null) {
        if (!tenantId || !feedbackId) return skip(feedbackId, "NO_NOTE", "no tenant or note named")
        Map facts = null
        String reservation = null
        boolean asked = false
        try {
            String working = activeTenant.call(ec)
            if (working != tenantId) return skip(feedbackId, "NOT_ACTIVE_TENANT", "the thread works in ${working}, not ${tenantId}")
            // Before the claim: a tenant with the agent off leaves its notes untouched (the sweep passes them by).
            if (!enabled.call(ec, tenantId)) return skip(feedbackId, "AGENT_OFF", "the agent is off for ${tenantId}")
            facts = claim.call(ec, tenantId, feedbackId)
            if (facts == null) return skip(feedbackId, "NOT_CLAIMED", "read already, held by another try, or not ${tenantId}'s")
            cfg = cfg ?: AgentConfig.current(ec)
            lim = lim ?: AgentLimits.read()
            String model = cfg.model(AgentConfigDefaults.FEEDBACK_TRIAGE)
            ModelPrice price = cfg.price(model)
            if (price == null) return given(ec, tenantId, feedbackId, "UNPRICED", "the model '${model}' has no price")
            long capMicros = ((cfg.tenantCap(tenantId) ?: lim.dailyUsdCapPerTenant) * 1_000_000G).longValue()
            if (((spentToday.call(ec, tenantId) ?: 0L) as long) >= capMicros) return given(ec, tenantId, feedbackId, "OVER_BUDGET", "the tenant's day is spent")

            Map sheet = sheet(facts, causes.call(ec, facts.findingId as String) ?: [])
            MessageCreateParams request = params(sheet, cfg, lim)
            // The worst case is held on the tenant's day under its lock before the request, so a sweep's notes cannot pass the
            // cap together; settled to the real cost after. Never sent: given back. Sent and unanswered: it may be billed, so it stands.
            reservation = reserve.call(ec, tenantId, model, AgentRoleLoop.worstCaseCostMicros(price, request, (long) lim.runTriageMaxTokens), capMicros)
            if (!reservation) return given(ec, tenantId, feedbackId, "OVER_BUDGET", "the request's worst case would pass the tenant's day")
            // A gateway that cannot be had, or one that refuses before any request leaves (no key, a base URL outside the
            // allow-list: ModelUnavailableException), spent nothing: the claim goes back for the sweep.
            ModelGateway gateway = gatewayFor.call(ec)
            Message message
            try {
                asked = true
                message = gateway.send(request, Duration.ofMillis(lim.runTriageTimeoutMs), lim)
            } catch (ModelUnavailableException e) {
                asked = false
                throw e
            }
            long cost = (settle.call(ec, tenantId, reservation, message.usage(), message.model()?.asString() ?: model, cfg) ?: 0L) as long
            reservation = null
            logger.info("Feedback triage of {}: {} micro-USD", feedbackId, cost)
            Map read = checked(sheet, OneShotSupport.answer(message), lim)
            if (read == null) {
                record.call(ec, tenantId, feedbackId, [skipped: "NO_ANSWER"])
                return skip(feedbackId, "NO_ANSWER", "the answer was missing or did not hold")
            }
            read.ticketId = raise(ec, tenantId, facts, read)
            record.call(ec, tenantId, feedbackId, read)
            return [sort: read.sort, ticketId: read.ticketId, skipped: null]
        } catch (Exception e) {
            try {
                if (reservation && !asked) unreserve.call(ec, tenantId, reservation)
                if (facts != null) {
                    if (asked) record.call(ec, tenantId, feedbackId, [skipped: "FAILED"])
                    else release.call(ec, tenantId, feedbackId, "FAILED")
                }
            } catch (Throwable failed) {
                logger.warn("Feedback triage of {}: the failure was not recorded ({})", feedbackId, failed.class.simpleName)
            }
            return skip(feedbackId, "FAILED", e.message ?: e.class.simpleName)
        }
    }

    /** Gives the claim back (the sweep tries again) and answers the skip. */
    private static Map given(def ec, String tenantId, String feedbackId, String reason, String detail) {
        release.call(ec, tenantId, feedbackId, reason)
        return skip(feedbackId, reason, detail)
    }

    /** What the model reads: the masked note, the finding, the causes it may name. Pure. */
    static Map sheet(Map facts, List<Map> causes) {
        Map scrubbed = PasteScrubber.scrub((facts.note ?: "") as String)
        return [note   : scrubbed.text,
                finding: [statement: [code: facts.statementCode, text: facts.statementText], headline: facts.headline,
                          record   : facts.recordKey, state: facts.findingState,
                          cause    : facts.causeId ? [id: facts.causeId, label: facts.causeLabel] : null, diagnosis: facts.diagnosis],
                causes : causes.take(MAX_CAUSES).collect { [id: it.id, label: it.label] }]
    }

    static MessageCreateParams params(Map sheet, AgentConfig cfg, AgentLimits lim) {
        return OneShotSupport.params(cfg.model(AgentConfigDefaults.FEEDBACK_TRIAGE), (long) lim.runTriageMaxTokens,
                cfg.prompt("feedback-triage"), "<facts>\n" + RunTriageWriter.fenced(JsonOutput.toJson(sheet)) + "\n</facts>",
                [effort: "low", format: [type: "json_schema", schema: SCHEMA]])
    }

    /**
     * The read kept, or null: the sort known; causeId one of the sheet's causes for EXISTING_CAUSE and empty otherwise; the
     * summary one line within runTriageTextMaxChars; the draft within DRAFT_MAX_CHARS; neither with braces or a number the
     * facts do not have; the draft naming none of the workings (UNSAID). Pure.
     */
    static Map checked(Map sheet, Object answer, AgentLimits lim) {
        if (!(answer instanceof Map)) return null
        Map a = (Map) answer
        String sort = a.sort as String
        if (!SORTS.contains(sort)) return null
        String causeId = (a.causeId as String)?.trim() ?: null
        Set<String> causeIds = ((List<Map>) (sheet.causes ?: [])).collect { it.id as String } as Set<String>
        if (sort == "EXISTING_CAUSE" ? !causeIds.contains(causeId) : causeId != null) return null
        String summary = OneShotSupport.oneLine(a.summary)
        String draft = a.draft instanceof String ? ((String) a.draft).trim().replaceAll(/[ \t]+/, " ") : null
        Set<String> numbers = AuditRunWriter.numbersIn(JsonOutput.toJson(sheet))
        if (!usable(summary, lim.runTriageTextMaxChars, numbers) || !usable(draft, DRAFT_MAX_CHARS, numbers)) return null
        if (UNSAID.matcher(draft).find()) return null
        return [sort: sort, causeId: causeId, summary: summary, draft: draft]
    }

    private static boolean usable(String text, int max, Set<String> numbers) {
        return text && text.length() <= max && !text.contains("{") && !text.contains("}") &&
                numbers.containsAll(AuditRunWriter.numbersIn(text, true))
    }

    /** The ticket for a read that asks for a change, or null (none asked, or it could not be written: logged). */
    private static String raise(def ec, String tenantId, Map facts, Map read) {
        String category = TICKET_CATEGORY[read.sort as String]
        if (!category) return null
        try {
            String hash = BrainTicketSupport.sha256("feedback|${facts.feedbackId}".toString())
            // One ticket per note: a note read again (its read was not recorded, so the sweep came back) links the first.
            String existing = existingTicket.call(ec, tenantId, hash)
            if (existing) return existing
            String text = (facts.note ?: "") as String
            return insertTicket.call(ec, [
                    companyUserGroupId: tenantId, conversationId: null, category: category,
                    verbatimText      : PasteScrubber.scrub(text).text, textHash: hash,
                    refsJson          : JsonOutput.toJson([feedbackId: facts.feedbackId, findingId: facts.findingId, statement: facts.statementCode,
                                                           record    : facts.recordKey, cause: facts.causeId]),
                    evidenceJson      : JsonOutput.toJson([feedbackTriage: true, sort: read.sort, causeId: read.causeId, summary: read.summary]),
                    status            : "RECEIVED"])
        } catch (Exception e) {
            logger.warn("Feedback triage of {}: the {} ticket was not raised ({})", facts.feedbackId, category, e.class.simpleName)
            return null
        }
    }
}
