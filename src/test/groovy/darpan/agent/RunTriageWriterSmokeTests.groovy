package darpan.agent

import com.anthropic.core.ObjectMappers
import com.anthropic.models.messages.Usage
import darpan.agent.config.AgentConfig
import darpan.agent.loop.AgentUsageLedger
import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import groovy.json.JsonOutput
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.Moqui
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp
import java.util.concurrent.CountDownLatch

import static darpan.reconciliation.support.TestHelpers.asSystem
import static darpan.reconciliation.support.TestHelpers.upsert
import static org.junit.jupiter.api.Assertions.*

/**
 * DAR-OPS-034 (A7 fix round 1). The triage's entry on real workers: the Run button's worker (logged in as the person who
 * clicked, their saved tenant another one) works in the run's tenant, a person who is no member of it is skipped, and no one
 * signed in works in it too; the tenant's day is reserved under its lock so two triages cannot pass the cap together; and
 * writer spend is written with no one signed in. Workers have authz off, as Moqui's async runner has it. Synthetic tenants.
 */
@SharedMoqui
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RunTriageWriterSmokeTests {

    private static final String SAVED = "RTW_A"
    private static final String RUNS = "RTW_B"
    private static final String STRANGER = "RTW_C"
    private static final String USERNAME = "test.customer"
    private static final String USER = "TEST_CUSTOMER_USER"
    private static final Timestamp FROM = Timestamp.valueOf("2026-04-21 00:00:00")

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "run-triage-writer")
        ec.entity.makeDataLoader().location("component://darpan/data/SecuritySeedData.xml").dummyFks(true).load()
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        asSystem(ec) {
            upsert(ec, "moqui.security.UserGroupMember", [userGroupId: "DARPAN_USER", userId: USER, fromDate: FROM])
            [SAVED, RUNS, STRANGER].each { String t ->
                upsert(ec, "moqui.security.UserGroup", [userGroupId: t, description: "${t} Co".toString(),
                        groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID])
            }
            [SAVED, RUNS].each { String t ->
                upsert(ec, "moqui.security.UserGroupMember", [userGroupId: t, userId: USER, fromDate: FROM])
                upsert(ec, TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME, [tenantUserGroupId: t, userId: USER,
                        permissionUserGroupId: TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID, fromDate: FROM])
            }
        }
    }

    @AfterAll
    void cleanup() {
        RunTriageWriter.resetForTests()
        AgentUsageLedger.resetForTests()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void reset() {
        asSystem(ec) { ec.entity.find("darpan.agent.AgentTurn").condition("companyUserGroupId", "in", [SAVED, RUNS, STRANGER]).deleteAll() }
    }

    @AfterEach
    void restore() {
        RunTriageWriter.resetForTests()
        AgentUsageLedger.resetForTests()
    }

    /** Spec gap 1: the person's saved tenant is SAVED, the run is RUNS: the triage works in RUNS, not skipped. */
    @Test
    void runButtonRunTriagesInTheRunsTenant() {
        List<String> workedIn = Collections.synchronizedList([])
        RunTriageWriter.enabled = { def e, String t -> true }
        RunTriageWriter.read = { def e, String t, String r -> workedIn << TenantAccessSupport.currentActiveTenantUserGroupId(e); null }

        Map clicked = onWorker(USERNAME) { ExecutionContext tec ->
            tec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, SAVED)
            assertEquals(SAVED, TenantAccessSupport.currentActiveTenantUserGroupId(tec), "the person's saved tenant is the other one")
            RunTriageWriter.run(tec, RUNS, "RTW_RR1")
        }
        assertEquals("NO_RESULT", clicked.skipped, "it got as far as reading the run: ${clicked}")
        assertEquals([RUNS], workedIn)

        // Not a member of the run's tenant: skipped, nothing read.
        Map stranger = onWorker(USERNAME) { ExecutionContext tec -> RunTriageWriter.run(tec, STRANGER, "RTW_RR2") }
        assertEquals("NOT_MEMBER", stranger.skipped)
        assertEquals([RUNS], workedIn)

        // A scheduled run: no one signed in, the run's tenant all the same.
        Map scheduled = onWorker(null) { ExecutionContext tec -> RunTriageWriter.run(tec, RUNS, "RTW_RR3") }
        assertEquals("NO_RESULT", scheduled.skipped)
        assertEquals([RUNS, RUNS], workedIn)
    }

    /** Item 4: two triages reserve their worst case on one tenant's day at once; only one fits under the cap. */
    @Test
    void concurrentTriagesCannotPassTheCap() {
        CountDownLatch go = new CountDownLatch(1)
        List<String> reservations = Collections.synchronizedList([])
        List<Throwable> failures = Collections.synchronizedList([])
        List<Thread> threads = (1..2).collect {
            Thread.start {
                ExecutionContext tec = Moqui.getExecutionContextFactory().getExecutionContext()
                try {
                    tec.artifactExecution.disableAuthz()
                    go.await()
                    reservations << AgentUsageLedger.reserveWriter(tec, RUNS, "RUN_TRIAGE", "claude-sonnet-5-5", 600_000L, 1_000_000L)
                } catch (Throwable t) { failures << t } finally { tec.destroy() }
            }
        }
        go.countDown()
        threads*.join()
        assertEquals([], failures)
        List<String> held = reservations.findAll { it != null }
        assertEquals(1, held.size(), "only one worst case fits: ${reservations}")
        assertEquals(600_000L, AgentUsageLedger.todayCostMicros(ec, RUNS), "the reservation counts toward the day")

        // Settled to the real cost, the day has room again; released, it costs nothing.
        AgentUsageLedger.settleWriter(ec, RUNS, held[0], usage(900, 120), "claude-sonnet-5-5", AgentConfig.defaults())
        long settled = AgentUsageLedger.todayCostMicros(ec, RUNS)
        assertTrue(settled > 0L && settled < 600_000L, "settled to what it cost: ${settled}")
        String next = AgentUsageLedger.reserveWriter(ec, RUNS, "RUN_TRIAGE", "claude-sonnet-5-5", 600_000L, 1_000_000L)
        assertNotNull(next)
        AgentUsageLedger.releaseWriter(ec, RUNS, next)
        assertEquals(settled, AgentUsageLedger.todayCostMicros(ec, RUNS))
    }

    /** Item 9: the real writer-spend write (no recorder stub) with no one signed in, on a worker as the triage runs. */
    @Test
    void writerSpendRecordedWithNoUser() {
        Map out = onWorker(null) { ExecutionContext tec ->
            assertNull(tec.user.userId)
            long cost = AgentUsageLedger.recordWriter(tec, RUNS, "RUN_TRIAGE", usage(900, 120), "claude-sonnet-5-5", AgentConfig.defaults())
            String reserved = AgentUsageLedger.reserveWriter(tec, RUNS, "RUN_TRIAGE", "claude-sonnet-5-5", 10_000L, 25_000_000L)
            long settled = AgentUsageLedger.settleWriter(tec, RUNS, reserved, usage(100, 10), "claude-sonnet-5-5", AgentConfig.defaults())
            [cost: cost, settled: settled]
        }
        assertTrue((out.cost as long) > 0L)
        List rows = asSystem(ec) { ec.entity.find("darpan.agent.AgentTurn").condition("companyUserGroupId", RUNS).condition("role", "RUN_TRIAGE")
                .useCache(false).list() }
        assertEquals(2, rows.size(), rows.toString())
        assertEquals(["WRITER", "WRITER"], rows*.outcome)
        assertEquals([out.cost, out.settled] as Set, rows*.costMicros.collect { it as long } as Set)
        assertTrue(rows.every { it.userId == null && it.conversationId == null })
        assertEquals((out.cost as long) + (out.settled as long), AgentUsageLedger.todayCostMicros(ec, RUNS))
    }

    private static Usage usage(long input, long output) {
        return ObjectMappers.jsonMapper().readValue(JsonOutput.toJson([input_tokens: input, output_tokens: output]), Usage)
    }

    /** A worker as Moqui's async runner makes one: logged in as username (none: anonymous), authz off. */
    private static Map onWorker(String username, Closure<Map> work) {
        Map holder = [:]
        Thread worker = Thread.start {
            ExecutionContext tec = Moqui.getExecutionContextFactory().getExecutionContext()
            try {
                if (username) assertTrue(tec.user.internalLoginUser(username)) else tec.user.loginAnonymousIfNoUser()
                tec.artifactExecution.disableAuthz()
                holder.result = work.call(tec)
            } catch (Throwable t) { holder.failure = t } finally { tec.destroy() }
        }
        worker.join()
        if (holder.failure) throw (Throwable) holder.failure
        return (Map) holder.result
    }
}
