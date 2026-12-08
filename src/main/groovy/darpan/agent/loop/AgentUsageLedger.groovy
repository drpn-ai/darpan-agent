package darpan.agent.loop

import com.anthropic.models.messages.Usage
import darpan.agent.config.AgentConfig
import darpan.agent.config.ModelPrice
import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder
import org.moqui.entity.EntityCondition
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.math.RoundingMode
import java.sql.Timestamp
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * DAR-BE-159. What each role run costs, on its AgentTurn row: requests, tokens and micro-dollars, written as the signed-in
 * user to the turn of the tenant pinned at turn start. The row is found by id through TenantScopedFinder and its owner
 * compared in code, so a tenant switched in another tab neither hides the row nor lets a request go uncounted. Each write
 * commits on its own, so a turn that fails later keeps what its requests already cost, and the daily cap counts it.
 */
class AgentUsageLedger {
    private static final Logger logger = LoggerFactory.getLogger(AgentUsageLedger.class)
    private static final String TURN = "darpan.agent.AgentTurn"
    private static final String CONVERSATION = "darpan.agent.AgentConversation"
    /** The turn is the pinned tenant's, compared on the row: the active tenant may have changed in another tab. */
    private static final String WHY = "agent usage: pinned tenant compared on the row"

    /**
     * A new AgentTurn for one role run of the pinned tenant, naming the person and the AI access grant it spends against
     * (DAR-BE-194); answers its turnId. The pinned tenant must still be the active one and own the conversation.
     */
    static String startTurn(def ec, String pinnedTenantId, String conversationId, String role, String model, String userId, String grantId) {
        if (!pinnedTenantId || TenantAccessSupport.currentActiveTenantUserGroupId(ec) != pinnedTenantId)
            throw new TenantChangedException()
        if (TenantScopedFinder.findOneOwnedByTenant(ec, CONVERSATION, "conversationId", conversationId, pinnedTenantId, WHY) == null)
            throw new IllegalArgumentException("Conversation ${conversationId} is not the tenant's".toString())
        String turnId = null
        ec.transaction.runRequireNew(null, "Could not start the agent turn") {
            def row = ec.entity.makeValue(TURN).setAll([conversationId: conversationId, companyUserGroupId: pinnedTenantId, role: role, model: model,
                    requestCount: 0L, inputTokens: 0L, outputTokens: 0L, cacheReadTokens: 0L, cacheWriteTokens: 0L, costMicros: 0L, startedDate: ec.user.nowTimestamp,
                    userId: userId, grantId: grantId])
            row.setSequencedIdPrimary()
            row.create()
            turnId = row.turnId
        }
        return turnId
    }

    /** The conversation and role of the pinned tenant's turn, or null when the turn is not that tenant's. */
    static Map turnOf(def ec, String turnId, String pinnedTenantId) {
        def row = TenantScopedFinder.findOneOwnedByTenant(ec, TURN, "turnId", turnId, pinnedTenantId, WHY)
        return row == null ? null : [conversationId: row.conversationId, companyUserGroupId: row.companyUserGroupId, role: row.role,
                                     userId: row.userId, grantId: row.grantId]
    }

    /**
     * Adds one request's usage to the pinned tenant's turn and answers its cost in micro-dollars. Recorded even when the
     * active tenant changed during the request (the money is spent either way), so a tab switch cannot dodge the daily cap.
     */
    /** Pauses a grant that reached its limit (AgentAccess.pauseIfOverLimit); tests replace it to make the pause fail. */
    static Closure<Boolean> pauser = { def e, String grantId -> darpan.agent.AgentAccess.pauseIfOverLimit(e, grantId) }

    static long record(def ec, String pinnedTenantId, String turnId, Usage usage, String model, AgentConfig cfg) {
        long cost = costMicros(model, usage, cfg)
        String grantId = null
        ec.transaction.runRequireNew(null, "Could not record agent usage") {
            def row = owned(ec, turnId, pinnedTenantId)
            row.requestCount = ((row.requestCount ?: 0L) as long) + 1L
            row.inputTokens = ((row.inputTokens ?: 0L) as long) + usage.inputTokens()
            row.outputTokens = ((row.outputTokens ?: 0L) as long) + usage.outputTokens()
            row.cacheReadTokens = ((row.cacheReadTokens ?: 0L) as long) + usage.cacheReadInputTokens().orElse(0L)
            row.cacheWriteTokens = ((row.cacheWriteTokens ?: 0L) as long) + usage.cacheCreationInputTokens().orElse(0L)
            row.costMicros = ((row.costMicros ?: 0L) as long) + cost
            row.model = model
            row.update()
            grantId = row.grantId as String
        }
        // DAR-BE-194: a grant this request took to its limit pauses in its own transaction, after the cost is committed, so a
        // failed pause never takes the cost off the ledger (the caps would under-count). Enforcement does not wait on the
        // write: AgentAccess.access reads a grant at its limit as PAUSED from spend alone.
        if (grantId) {
            try {
                ec.transaction.runRequireNew(null, "Could not pause the AI access grant") { pauser.call(ec, grantId) }
            } catch (Exception e) {
                logger.warn("Could not pause AI access grant ${grantId} at its limit; access still reads it as paused from spend".toString(), e)
            }
        }
        return cost
    }

    /** OC186 test seam: (ec, tenantId, role, usage, model, cfg) -> cost; null writes the row ({@link #writeWriterRow}). */
    static Closure<Long> writerRecorder = null

    /** Test-only: restores the writer recorder and the grant pauser. */
    static void resetForTests() {
        writerRecorder = null
        pauser = { def e, String grantId -> darpan.agent.AgentAccess.pauseIfOverLimit(e, grantId) }
    }

    /**
     * DAR-OPS-029 OC186 (Aditi 2026-11-28: "Record it"). One request of a one-shot writer (audit run words, audit read review, a
     * tenant's email line) is spend: an AgentTurn row of the tenant it served, with no conversation, person or grant
     * (conversationId is nullable for this), so todayCostMicros, and with it the tenant's daily cap and the spend views,
     * count it. A grant is a person's, so writer spend never counts toward one. Answers the cost; never throws (the
     * writer's words never wait on the ledger), and a failed write is logged.
     */
    static long recordWriter(def ec, String tenantId, String role, Usage usage, String model, AgentConfig cfg) {
        long cost = costMicros(model, usage, cfg)
        if (!tenantId) return cost
        try {
            Closure<Long> recorder = writerRecorder
            if (recorder != null) return (recorder.call(ec, tenantId, role, usage, model, cfg) ?: cost) as long
            writeWriterRow(ec, tenantId, role, usage, model, cost)
        } catch (Exception e) {
            logger.warn("Agent writer spend for {} ({}) was not recorded: {}", tenantId, role, e.class.simpleName)
        }
        return cost
    }

    /** The writer's AgentTurn row, written whole in its own transaction: one request, its tokens and cost, started and ended now. */
    private static void writeWriterRow(def ec, String tenantId, String role, Usage usage, String model, long cost) {
        ec.transaction.runRequireNew(null, "Could not record agent writer spend") {
            Timestamp now = ec.user.nowTimestamp
            def row = ec.entity.makeValue(TURN).setAll([companyUserGroupId: tenantId, role: role, model: model, requestCount: 1L,
                    inputTokens: usage.inputTokens(), outputTokens: usage.outputTokens(),
                    cacheReadTokens: usage.cacheReadInputTokens().orElse(0L), cacheWriteTokens: usage.cacheCreationInputTokens().orElse(0L),
                    costMicros: cost, outcome: "WRITER", startedDate: now, endedDate: now])
            row.setSequencedIdPrimary()
            row.create()
        }
    }

    static final String RESERVED = "RESERVED"
    static final String RELEASED = "RELEASED"

    /**
     * DAR-OPS-034 (A7 fix round 1). A one-shot writer's worst case, held on the tenant's day before its request is sent: under
     * the tenant's row lock (TreeFold's lock), today's spend, reservations included, is read and, when worstMicros still fits
     * under capMicros, an AgentTurn of outcome RESERVED costing worstMicros is written. Two writers of one tenant therefore
     * cannot both pass the cap on the same spend. Same thread, its own short transaction; the lock is gone when it answers.
     * Answers the reservation's turnId, or null when the day cannot take it.
     */
    static String reserveWriter(def ec, String tenantId, String role, String model, long worstMicros, long capMicros) {
        if (!tenantId) return null
        String turnId = null
        ec.transaction.runUseOrBegin(60, "Could not reserve agent writer spend") {
            ec.entity.find("moqui.security.UserGroup").condition("userGroupId", tenantId).forUpdate(true).useCache(false).one()
            if (todayCostMicros(ec, tenantId) + worstMicros > capMicros) return
            Timestamp now = ec.user.nowTimestamp
            def row = ec.entity.makeValue(TURN).setAll([companyUserGroupId: tenantId, role: role, model: model, requestCount: 0L,
                    inputTokens: 0L, outputTokens: 0L, cacheReadTokens: 0L, cacheWriteTokens: 0L, costMicros: worstMicros,
                    outcome: RESERVED, startedDate: now])
            row.setSequencedIdPrimary()
            row.create()
            turnId = row.turnId
        }
        return turnId
    }

    /** The reservation settled to what the request really cost (its tokens, outcome WRITER). Answers the cost; never throws. */
    static long settleWriter(def ec, String tenantId, String turnId, Usage usage, String model, AgentConfig cfg) {
        long cost = costMicros(model, usage, cfg)
        try {
            ec.transaction.runUseOrBegin(60, "Could not settle agent writer spend") {
                def row = owned(ec, turnId, tenantId)
                row.setAll([requestCount: 1L, inputTokens: usage.inputTokens(), outputTokens: usage.outputTokens(),
                        cacheReadTokens: usage.cacheReadInputTokens().orElse(0L), cacheWriteTokens: usage.cacheCreationInputTokens().orElse(0L),
                        costMicros: cost, model: model, outcome: "WRITER", endedDate: ec.user.nowTimestamp])
                row.update()
            }
        } catch (Exception e) {
            logger.warn("Agent writer spend for {} was not settled (the reservation stands): {}", tenantId, e.class.simpleName)
        }
        return cost
    }

    /** A reservation whose request was never answered: it costs nothing (outcome RELEASED). Never throws. */
    static void releaseWriter(def ec, String tenantId, String turnId) {
        if (!turnId) return
        try {
            ec.transaction.runUseOrBegin(60, "Could not release agent writer spend") {
                def row = owned(ec, turnId, tenantId)
                row.setAll([costMicros: 0L, outcome: RELEASED, endedDate: ec.user.nowTimestamp])
                row.update()
            }
        } catch (Exception e) {
            logger.warn("Agent writer reservation {} was not released: {}", turnId, e.class.simpleName)
        }
    }

    /** Closes the pinned tenant's turn with how the role ended. */
    static void finish(def ec, String pinnedTenantId, String turnId, String stopReason, String outcome) {
        ec.transaction.runRequireNew(null, "Could not close the agent turn") {
            def row = owned(ec, turnId, pinnedTenantId)
            row.stopReason = stopReason
            row.outcome = outcome
            row.endedDate = ec.user.nowTimestamp
            row.update()
        }
    }

    /**
     * Micro-dollars one request cost: uncached input, cache writes, output and cache reads at the model's prices (cfg: the turn's
     * snapshot). A model with no price (a server-side fallback answered) is charged at the dearest price in cfg, never zero, so
     * the daily cap cannot under-count; that is logged.
     */
    static long costMicros(String model, Usage usage, AgentConfig cfg = AgentConfig.current(null)) {
        ModelPrice p = cfg.price(model)
        if (p == null) {
            logger.warn("Model {} has no price; charged at the dearest", model)
            p = cfg.dearest()
        }
        BigDecimal total = (p.input * usage.inputTokens()) +
                (p.cacheWrite * usage.cacheCreationInputTokens().orElse(0L)) +
                (p.output * usage.outputTokens()) +
                (p.cacheRead * usage.cacheReadInputTokens().orElse(0L))
        return total.setScale(0, RoundingMode.HALF_UP).longValueExact()
    }

    /** What the pinned tenant's turns started today (UTC) cost so far, in micro-dollars, whichever tenant is active. */
    static long todayCostMicros(def ec, String pinnedTenantId) {
        if (!pinnedTenantId) return 0L
        Timestamp dayStart = Timestamp.from(LocalDate.now(ZoneOffset.UTC).atStartOfDay(ZoneOffset.UTC).toInstant())
        def rows = TenantScopedFinder.findGlobalUnscoped(ec, TURN, WHY).condition("companyUserGroupId", pinnedTenantId)
                .condition("startedDate", EntityCondition.GREATER_THAN_EQUAL_TO, dayStart)
                .selectField("costMicros").useCache(false).list()
        return rows.sum(0L) { ((it.costMicros ?: 0L) as long) } as long
    }

    // The pinned tenant's turn, read by id and owner-checked in code (TenantScopedFinder; never find-one with a tenant
    // condition beside the full PK). Missing means a caller bug, not a tab switch: it is thrown, never skipped.
    private static def owned(def ec, String turnId, String pinnedTenantId) {
        def row = TenantScopedFinder.findOneOwnedByTenant(ec, TURN, "turnId", turnId, pinnedTenantId, WHY)
        if (row == null) throw new IllegalStateException("Agent turn ${turnId} is not the pinned tenant's".toString())
        return row
    }
}
