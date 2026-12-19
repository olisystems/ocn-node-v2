package snc.openchargingnetwork.node.services

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.http.Headers
import io.ktor.http.HttpStatusCode
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpMethod
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.support.TransactionTemplate
import snc.openchargingnetwork.node.Application
import snc.openchargingnetwork.node.components.HttpClientComponent
import snc.openchargingnetwork.node.config.IntegrationsProperties
import snc.openchargingnetwork.node.config.NodeProperties
import snc.openchargingnetwork.node.models.OcnHeaders
import snc.openchargingnetwork.node.models.Receiver
import snc.openchargingnetwork.node.models.SyncedHttpResponse
import snc.openchargingnetwork.node.models.entities.IntegrationCopyOutboxEntity
import snc.openchargingnetwork.node.models.entities.IntegrationCopyStatus
import snc.openchargingnetwork.node.models.ocpi.BasicRole
import snc.openchargingnetwork.node.models.ocpi.InterfaceRole
import snc.openchargingnetwork.node.models.ocpi.ModuleID
import snc.openchargingnetwork.node.models.ocpi.OcpiRequestVariables
import snc.openchargingnetwork.node.plugins.core.IntegrationCopyRequest
import snc.openchargingnetwork.node.plugins.core.IntegrationEndpoint
import snc.openchargingnetwork.node.plugins.core.IntegrationTarget
import snc.openchargingnetwork.node.plugins.core.IntegrationTargetProvider
import snc.openchargingnetwork.node.repositories.IntegrationCopyOutboxRepository

/** The outbox against a real database; only the routing lookup and the HTTP call are replaced. */
@SpringBootTest(classes = [Application::class])
@ActiveProfiles("test")
class IntegrationCopyOutboxServiceTest(
    @Autowired private val outboxRepo: IntegrationCopyOutboxRepository,
    @Autowired private val transactions: TransactionTemplate
) {

    private val target = BasicRole("OLI", "DE")
    private val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
    private val http = ScriptedHttpClient()
    private val routingService = Mockito.mock(RoutingService::class.java)
    private val endpoints = mutableMapOf<String, IntegrationEndpoint>()
    private val integrationsRoutingService =
        IntegrationsRoutingService(
            listOf(
                object : IntegrationTargetProvider {
                    override fun targets(request: IntegrationCopyRequest) = emptyList<IntegrationTarget>()
                    override fun endpoint(endpointId: String) = endpoints[endpointId]
                }
            )
        )
    private val properties = IntegrationsProperties().apply { outbox.maxAttempts = 3 }
    private val service = serviceWith(properties)

    private val serviceLogger = LoggerFactory.getLogger(IntegrationCopyOutboxService::class.java) as Logger
    private val logAppender = ListAppender<ILoggingEvent>().apply { start() }

    @BeforeEach
    fun setUp() {
        outboxRepo.deleteAll()
        http.reset()
        endpoints.clear()
        logAppender.list.clear()
        serviceLogger.addAppender(logAppender)
        whenever(routingService.getReceiverType(target)).thenReturn(Receiver.LOCAL)
        doAnswer { invocation ->
            val request = invocation.getArgument<OcpiRequestVariables>(0)
            Pair(
                "http://oli.test/sessions${request.urlPath}",
                request.headers.copy(authorization = "Token target-token", requestID = "out-${http.sent.size + 1}")
            )
        }.whenever(routingService).prepareLocalPlatformRequest(any(), eq(false))
    }

    @AfterEach
    fun tearDown() {
        serviceLogger.detachAppender(logAppender)
        outboxRepo.deleteAll()
    }

    @Test
    fun `a copy whose first attempt fails is kept and delivered on a later attempt`() {
        service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "first"), "VERIFIED")
        http.script(Outcome.Unreachable, Outcome.Accepted)

        service.dispatchDue()

        var row = outboxRepo.findAll().single()
        assertThat(row.status).isEqualTo(IntegrationCopyStatus.PENDING)
        assertThat(row.attempts).isEqualTo(1)
        assertThat(row.lastError).isEqualTo("IOException")
        assertThat(row.nextAttemptAt).isEqualTo(clock.now.plusMillis(properties.outbox.backoffInitialMillis))
        assertThat(row.lockedUntil).isNull()

        service.dispatchDue()
        assertThat(http.sent).describedAs("not retried before the backoff has passed").hasSize(1)

        clock.advance(properties.outbox.backoffInitialMillis)
        service.dispatchDue()

        row = outboxRepo.findAll().single()
        assertThat(http.sent).hasSize(2)
        assertThat(http.sent.last().headers["Authorization"]).isEqualTo("Token target-token")
        assertThat(http.sent.last().headers["OCN-Verification-Status"]).isEqualTo("VERIFIED")
        assertThat(row.status).isEqualTo(IntegrationCopyStatus.DELIVERED)
        assertThat(row.attempts).isEqualTo(2)
        assertThat(row.payload).describedAs("payload is dropped once delivered").isNull()
    }

    @Test
    fun `a copy the party rejects is retried like one that could not be sent`() {
        service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "first"), null)
        http.script(Outcome.Rejected)

        service.dispatchDue()

        val row = outboxRepo.findAll().single()
        assertThat(row.status).isEqualTo(IntegrationCopyStatus.PENDING)
        assertThat(row.lastError).isEqualTo("HTTP 200, OCPI 3000")
    }

    @Test
    fun `writes to one object are sent in creation order and wait for an earlier one`() {
        service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "s1-put"), null)
        service.enqueue(sessionCopy(HttpMethod.PATCH, "/DE/ABC/s1", "s1-patch"), null)
        service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s2", "s2-put"), null)
        http.script(Outcome.Unreachable)

        service.dispatchDue()

        assertThat(http.sent.map { it.marker })
            .describedAs("the patch waits for the put it follows; the other session is not held back")
            .containsExactly("s1-put", "s2-put")

        clock.advance(properties.outbox.backoffInitialMillis)
        service.dispatchDue()

        assertThat(http.sent.map { it.marker }).containsExactly("s1-put", "s2-put", "s1-put", "s1-patch")
        assertThat(outboxRepo.findAll().map { it.status }).containsOnly(IntegrationCopyStatus.DELIVERED)
    }

    @Test
    fun `requests that create or read are not held back by an earlier failure`() {
        service.enqueue(sessionCopy(HttpMethod.POST, null, "cdr-1"), null)
        service.enqueue(sessionCopy(HttpMethod.POST, null, "cdr-2"), null)
        http.script(Outcome.Unreachable)

        service.dispatchDue()

        assertThat(http.sent.map { it.marker }).containsExactly("cdr-1", "cdr-2")
    }

    @Test
    fun `a copy is parked after the last attempt and logged without its payload`() {
        service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "PAYLOAD-SECRET"), null)
        service.enqueue(sessionCopy(HttpMethod.PATCH, "/DE/ABC/s1", "follow-up"), null)
        http.script(Outcome.Unreachable, Outcome.Rejected, Outcome.Unreachable)

        repeat(properties.outbox.maxAttempts) {
            service.dispatchDue()
            clock.advance(properties.outbox.backoffMaxMillis)
        }

        val parked = outboxRepo.findAll().minByOrNull { it.id!! }!!
        assertThat(parked.status).isEqualTo(IntegrationCopyStatus.PARKED)
        assertThat(parked.attempts).isEqualTo(3)
        assertThat(parked.payload).describedAs("kept so an operator can requeue it").contains("PAYLOAD-SECRET")

        val parkedLogs = logAppender.list.filter { it.formattedMessage.contains("INTEGRATION_COPY_PARKED") }
        assertThat(parkedLogs).hasSize(1)
        assertThat(parkedLogs.single().level).isEqualTo(Level.ERROR)
        assertThat(parkedLogs.single().formattedMessage)
            .contains("outbox id: ${parked.id}", "PUT sessions to DE/OLI", "attempts: 3", "correlation_id: cid-1")
        assertThat(logAppender.list.map { it.formattedMessage })
            .noneMatch { it.contains("PAYLOAD-SECRET") || it.contains("sender-token") || it.contains("target-token") }

        service.dispatchDue()

        assertThat(http.sent.map { it.marker })
            .describedAs("a parked copy is not sent again and no longer holds back later ones")
            .containsExactly("PAYLOAD-SECRET", "PAYLOAD-SECRET", "PAYLOAD-SECRET", "follow-up")
    }

    @Test
    fun `the attempt right after a request sends the copies of that request only`() {
        service.enqueue(sessionCopy(HttpMethod.POST, null, "due-retry"), null)
        val stored = service.enqueue(sessionCopy(HttpMethod.POST, null, "just-stored"), null)

        service.dispatch(listOf(stored))

        assertThat(http.sent.map { it.marker }).containsExactly("just-stored")
        assertThat(outboxRepo.findById(stored).get().status).isEqualTo(IntegrationCopyStatus.DELIVERED)
    }

    @Test
    fun `the attempt right after a request does not jump ahead of an earlier write to the same object`() {
        service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "s1-put"), null)
        http.script(Outcome.Unreachable)
        service.dispatchDue()
        val patch = service.enqueue(sessionCopy(HttpMethod.PATCH, "/DE/ABC/s1", "s1-patch"), null)

        service.dispatch(listOf(patch))

        assertThat(http.sent.map { it.marker }).containsExactly("s1-put")
        assertThat(outboxRepo.findById(patch).get().attempts).isEqualTo(0)
    }

    @Test
    fun `the attempt right after a request leaves a copy another replica already took`() {
        val stored = service.enqueue(sessionCopy(HttpMethod.POST, null, "cdr-1"), null)
        assertThat(outboxRepo.claim(stored, clock.now, clock.now.plusSeconds(300))).isEqualTo(1)

        service.dispatch(listOf(stored))

        assertThat(http.sent).isEmpty()
    }

    @Test
    fun `a dispatch of everything due does not start while one is running`() {
        service.enqueue(sessionCopy(HttpMethod.POST, null, "cdr-1"), null)
        service.enqueue(sessionCopy(HttpMethod.POST, null, "cdr-2"), null)
        var sentBySecondRun = -1
        http.duringNextSend = {
            service.dispatchDue()
            sentBySecondRun = http.sent.size - 1
        }

        service.dispatchDue()

        assertThat(sentBySecondRun).isEqualTo(0)
        assertThat(http.sent.map { it.marker }).containsExactly("cdr-1", "cdr-2")

        service.enqueue(sessionCopy(HttpMethod.POST, null, "cdr-3"), null)
        service.dispatchDue()
        assertThat(http.sent.map { it.marker }).describedAs("a later run is not locked out").contains("cdr-3")
    }

    @Test
    fun `the default settings keep retrying for about a day`() {
        val defaults = IntegrationsProperties().outbox
        val defaultService = serviceWith(IntegrationsProperties())
        val id = defaultService.enqueue(sessionCopy(HttpMethod.POST, null, "cdr-1"), null)
        val storedAt = clock.now
        http.script(*Array(defaults.maxAttempts) { Outcome.Unreachable })

        for (attempt in 1 until defaults.maxAttempts) {
            defaultService.dispatchDue()
            val row = outboxRepo.findById(id).get()
            assertThat(row.status).isEqualTo(IntegrationCopyStatus.PENDING)
            assertThat(row.attempts).isEqualTo(attempt)
            assertThat(row.nextAttemptAt).isAfter(clock.now)
            clock.now = row.nextAttemptAt
        }
        defaultService.dispatchDue()

        val row = outboxRepo.findById(id).get()
        assertThat(row.status).isEqualTo(IntegrationCopyStatus.PARKED)
        assertThat(row.attempts).isEqualTo(defaults.maxAttempts)
        assertThat(Duration.between(storedAt, clock.now)).isBetween(Duration.ofHours(24), Duration.ofHours(25))
    }

    @Test
    fun `a copy whose last allowed attempt never reported back is parked, not sent again`() {
        val put = service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "s1-put"), null)
        service.enqueue(sessionCopy(HttpMethod.PATCH, "/DE/ABC/s1", "s1-patch"), null)
        http.script(*Array(properties.outbox.maxAttempts - 1) { Outcome.Unreachable })
        repeat(properties.outbox.maxAttempts - 1) {
            service.dispatchDue()
            clock.advance(properties.outbox.backoffMaxMillis)
        }
        assertThat(outboxRepo.claim(put, clock.now, clock.now.plusMillis(properties.outbox.leaseMillis)))
            .describedAs("the last allowed attempt, by a replica that dies before it stores the result")
            .isEqualTo(1)
        http.reset()

        service.dispatchDue()
        assertThat(http.sent).describedAs("left alone while the lease runs").isEmpty()

        clock.advance(properties.outbox.leaseMillis + 1)
        service.dispatchDue()

        assertThat(outboxRepo.findById(put).get().status).isEqualTo(IntegrationCopyStatus.PARKED)
        assertThat(outboxRepo.findById(put).get().lockedUntil).isNull()
        assertThat(http.sent.map { it.marker })
            .describedAs("the parked copy is not sent again and no longer holds back the later write")
            .containsExactly("s1-patch")
        val parkedLog = logAppender.list.single { it.formattedMessage.contains("INTEGRATION_COPY_PARKED") }
        assertThat(parkedLog.level).isEqualTo(Level.ERROR)
        assertThat(parkedLog.formattedMessage).contains("outbox id: $put", "never reported its result")
    }

    @Test
    fun `a requeued copy gets a full new set of attempts`() {
        val id = service.enqueue(sessionCopy(HttpMethod.POST, null, "cdr-1"), null)
        http.script(*Array(properties.outbox.maxAttempts + 1) { Outcome.Unreachable })
        park()
        service.enqueue(sessionCopy(HttpMethod.POST, null, "cdr-2"), null)

        assertThat(service.requeueParked()).describedAs("only the parked copy is requeued").isEqualTo(1)

        var row = outboxRepo.findById(id).get()
        assertThat(row.status).isEqualTo(IntegrationCopyStatus.PENDING)
        assertThat(row.attempts).isEqualTo(0)
        assertThat(row.nextAttemptAt).isEqualTo(clock.now)

        service.dispatchDue()
        row = outboxRepo.findById(id).get()
        assertThat(row.status).describedAs("one more failure does not park it again").isEqualTo(IntegrationCopyStatus.PENDING)
        assertThat(row.attempts).isEqualTo(1)

        clock.advance(properties.outbox.backoffInitialMillis)
        service.dispatchDue()
        assertThat(outboxRepo.findById(id).get().status).isEqualTo(IntegrationCopyStatus.DELIVERED)
    }

    @Test
    fun `a parked copy past its retention is not requeued`() {
        val retention = Duration.ofHours(properties.outbox.parkedRetentionHours)
        val expired =
            outboxRepo.save(row(IntegrationCopyStatus.PARKED, createdAt = clock.now.minus(retention).minusSeconds(1), payload = "{}"))
        val kept = outboxRepo.save(row(IntegrationCopyStatus.PARKED, createdAt = clock.now.minus(retention), payload = "{}"))

        assertThat(service.requeueParked()).isEqualTo(1)

        assertThat(outboxRepo.findById(expired.id!!).get().status).isEqualTo(IntegrationCopyStatus.PARKED)
        assertThat(outboxRepo.findById(kept.id!!).get().status).isEqualTo(IntegrationCopyStatus.PENDING)
        assertThat(service.purgeExpired()).describedAs("the cleanup still deletes the one left parked").isEqualTo(1)
        assertThat(outboxRepo.findAll().map { it.id }).containsExactly(kept.id)
    }

    @Test
    fun `a write that was never requeued is sent although a newer write to the same object was delivered`() {
        val put = service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "late-put"), null)
        outboxRepo.save(row(IntegrationCopyStatus.DELIVERED, deliveredAt = clock.now, createdAt = clock.now))

        service.dispatchDue()

        assertThat(http.sent.map { it.marker })
            .describedAs("stored at the same time as the newer write, so nothing overtook it")
            .containsExactly("late-put")
        assertThat(outboxRepo.findById(put).get().status).isEqualTo(IntegrationCopyStatus.DELIVERED)
    }

    @Test
    fun `a page of requeued writes that are all dropped does not end the run`() {
        val smallPages = serviceWith(IntegrationsProperties().apply { outbox.batchSize = 2 })
        val sessions = listOf("DE/ABC/s1", "DE/ABC/s2")
        val stale = sessions.map {
            outboxRepo.save(row(IntegrationCopyStatus.PENDING, createdAt = clock.now, objectKey = it, payload = "{}", requeuedAt = clock.now))
        }
        sessions.forEach {
            outboxRepo.save(row(IntegrationCopyStatus.DELIVERED, deliveredAt = clock.now, createdAt = clock.now, objectKey = it))
        }
        smallPages.enqueue(sessionCopy(HttpMethod.POST, null, "cdr-1"), null)

        smallPages.dispatchDue()

        assertThat(outboxRepo.findAllById(stale.map { it.id!! })).isEmpty()
        assertThat(http.sent.map { it.marker }).containsExactly("cdr-1")
    }

    @Test
    fun `a requeued write is not sent after a newer write to the same object was delivered`() {
        val put = service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "stale-put"), null)
        http.script(*Array(properties.outbox.maxAttempts) { Outcome.Unreachable })
        park()
        val patch = service.enqueue(sessionCopy(HttpMethod.PATCH, "/DE/ABC/s1", "newer-patch"), null)
        val otherSession = service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s2", "s2-put"), null)
        service.dispatch(listOf(patch))
        assertThat(outboxRepo.findById(patch).get().status).isEqualTo(IntegrationCopyStatus.DELIVERED)
        http.reset()

        service.requeueParked()
        service.dispatchDue()

        assertThat(http.sent.map { it.marker }).containsExactly("s2-put")
        assertThat(outboxRepo.findById(put)).isEmpty()
        assertThat(outboxRepo.findById(otherSession).get().status).isEqualTo(IntegrationCopyStatus.DELIVERED)
        assertThat(logAppender.list.map { it.formattedMessage }).noneMatch { it.contains("stale-put") }
    }

    @Test
    fun `a requeued write waits for a newer write to the same object that is being sent`() {
        val put = service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "older-put"), null)
        http.script(*Array(properties.outbox.maxAttempts) { Outcome.Unreachable })
        park()
        val patch = service.enqueue(sessionCopy(HttpMethod.PATCH, "/DE/ABC/s1", "newer-patch"), null)
        val otherLease = clock.now.plusMillis(properties.outbox.leaseMillis)
        assertThat(outboxRepo.claim(patch, clock.now, otherLease)).isEqualTo(1)
        http.reset()

        service.requeueParked()
        service.dispatchDue()

        assertThat(http.sent).describedAs("the outcome of the newer write is not known yet").isEmpty()
        assertThat(outboxRepo.findById(put).get().attempts).isEqualTo(0)

        val patchPayload = outboxRepo.findById(patch).get().payload
        outboxRepo.release(patch, otherLease, IntegrationCopyStatus.PENDING, null, patchPayload, clock.now, "IOException")
        service.dispatchDue()

        assertThat(http.sent.map { it.marker })
            .describedAs("the newer write failed, so the older one goes first again")
            .containsExactly("older-put", "newer-patch")
    }

    @Test
    fun `a requeued write waits for a newer write whose lease ran out without a result`() {
        val put = service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "older-put"), null)
        http.script(*Array(properties.outbox.maxAttempts) { Outcome.Unreachable })
        park()
        val patch = service.enqueue(sessionCopy(HttpMethod.PATCH, "/DE/ABC/s1", "newer-patch"), null)
        assertThat(outboxRepo.claim(patch, clock.now, clock.now.plusMillis(properties.outbox.leaseMillis))).isEqualTo(1)
        http.reset()
        service.requeueParked()
        clock.advance(properties.outbox.leaseMillis + 1)

        service.dispatchDue()

        assertThat(http.sent.map { it.marker })
            .describedAs("the newer write may have reached the party, so it is settled first and the older one dropped")
            .containsExactly("newer-patch")
        assertThat(outboxRepo.findById(patch).get().status).isEqualTo(IntegrationCopyStatus.DELIVERED)
        assertThat(outboxRepo.findById(put)).isEmpty()
    }

    @Test
    fun `a requeued write goes first again once the newer write with a run out lease has failed`() {
        service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "older-put"), null)
        http.script(*Array(properties.outbox.maxAttempts) { Outcome.Unreachable })
        park()
        val patch = service.enqueue(sessionCopy(HttpMethod.PATCH, "/DE/ABC/s1", "newer-patch"), null)
        assertThat(outboxRepo.claim(patch, clock.now, clock.now.plusMillis(properties.outbox.leaseMillis))).isEqualTo(1)
        http.reset()
        service.requeueParked()
        clock.advance(properties.outbox.leaseMillis + 1)
        http.script(Outcome.Unreachable)

        service.dispatchDue()
        clock.advance(properties.outbox.backoffMaxMillis)
        service.dispatchDue()

        assertThat(http.sent.map { it.marker }).containsExactly("newer-patch", "older-put", "newer-patch")
        assertThat(outboxRepo.findAll().map { it.status }).containsOnly(IntegrationCopyStatus.DELIVERED)
    }

    @Test
    fun `a requeue waits for a claim of a newer write to the same object that is under way`() {
        val put = service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "older-put"), null)
        http.script(*Array(properties.outbox.maxAttempts) { Outcome.Unreachable })
        park()
        val patch = service.enqueue(sessionCopy(HttpMethod.PATCH, "/DE/ABC/s1", "newer-patch"), null)
        http.reset()
        val pool = Executors.newSingleThreadExecutor()
        var requeuedDuringClaim = true
        val claimThenRequeue =
            object : IntegrationCopyOutboxRepository by outboxRepo {
                override fun claim(id: Long, now: Instant, lockedUntil: Instant): Int {
                    val claimed = outboxRepo.claim(id, now, lockedUntil)
                    val requeueStarted = CountDownLatch(1)
                    val requeue =
                        pool.submit<Int> {
                            requeueStarted.countDown()
                            service.requeueParked()
                        }
                    // Without this a slow start of the task would look like a requeue that waits.
                    assertThat(requeueStarted.await(5, TimeUnit.SECONDS)).isTrue()
                    requeuedDuringClaim =
                        try {
                            requeue.get(300, TimeUnit.MILLISECONDS)
                            true
                        } catch (e: TimeoutException) {
                            false
                        }
                    return claimed
                }
            }
        val claiming = IntegrationCopyOutboxService(claimThenRequeue, routingService, integrationsRoutingService, http, properties, clock, transactions)

        claiming.dispatch(listOf(patch))
        pool.shutdown()
        assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue()

        assertThat(requeuedDuringClaim)
            .describedAs("a requeue that commits before the claim does would not see its lease")
            .isFalse()
        assertThat(http.sent.map { it.marker }).containsExactly("newer-patch")
        assertThat(outboxRepo.findById(put).get().status)
            .describedAs("requeued once the claim was committed")
            .isEqualTo(IntegrationCopyStatus.PENDING)
    }

    @Test
    fun `the stored request does not hold the sender's token`() {
        service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "first"), null)

        assertThat(outboxRepo.findAll().single().payload).contains("first").doesNotContain("sender-token")
    }

    @Test
    fun `only one replica can take a copy until its lease runs out`() {
        service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "first"), null)
        val id = outboxRepo.findAll().single().id!!
        val lease = Duration.ofMinutes(5)

        assertThat(outboxRepo.claim(id, clock.now, clock.now.plus(lease))).isEqualTo(1)
        assertThat(outboxRepo.claim(id, clock.now, clock.now.plus(lease))).isEqualTo(0)

        service.dispatchDue()
        assertThat(http.sent).describedAs("a copy another replica is sending is left alone").isEmpty()

        clock.advance(lease.toMillis() + 1)
        service.dispatchDue()
        assertThat(http.sent).describedAs("taken over once the other replica's lease has run out").hasSize(1)
    }

    @Test
    fun `a replica that picked a copy before another one failed it waits for the backoff`() {
        service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "first"), null)
        val id = outboxRepo.findAll().single().id!!
        val pickedAt = clock.now
        http.script(Outcome.Unreachable)

        service.dispatchDue()

        assertThat(outboxRepo.claim(id, pickedAt, pickedAt.plusSeconds(300)))
            .describedAs("the row is no longer due, although it was when this replica listed it")
            .isEqualTo(0)
        assertThat(outboxRepo.findAll().single().attempts).isEqualTo(1)
    }

    @Test
    fun `a send that outlasts its lease does not overwrite the replica that took the copy over`() {
        service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "first"), null)
        val id = outboxRepo.findAll().single().id!!
        val due = clock.now
        var otherLease: Instant? = null
        http.duringNextSend = {
            clock.advance(properties.outbox.leaseMillis + 1)
            otherLease = clock.now.plusMillis(properties.outbox.leaseMillis)
            assertThat(outboxRepo.claim(id, clock.now, otherLease!!)).isEqualTo(1)
        }
        http.script(Outcome.Unreachable)

        service.dispatchDue()

        val row = outboxRepo.findAll().single()
        assertThat(row.lockedUntil).describedAs("the other replica still holds the copy").isEqualTo(otherLease)
        assertThat(row.nextAttemptAt).isEqualTo(due)
        assertThat(row.lastError).isNull()
        assertThat(row.attempts).isEqualTo(2)
        assertThat(http.sent).describedAs("the stale replica does not send the copy again").hasSize(1)
    }

    @Test
    fun `a replica that stalls past its lease before the request does not send`() {
        service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "first"), null)
        val id = outboxRepo.findAll().single().id!!
        var otherLease: Instant? = null
        doAnswer { invocation ->
            val request = invocation.getArgument<OcpiRequestVariables>(0)
            if (otherLease == null) {
                clock.advance(properties.outbox.leaseMillis + 1)
                otherLease = clock.now.plusMillis(properties.outbox.leaseMillis)
                assertThat(outboxRepo.claim(id, clock.now, otherLease!!)).isEqualTo(1)
            }
            Pair("http://oli.test/sessions${request.urlPath}", request.headers.copy(authorization = "Token target-token"))
        }.whenever(routingService).prepareLocalPlatformRequest(any(), eq(false))

        service.dispatchDue()

        assertThat(http.sent).describedAs("the copy now belongs to the replica that took it over").isEmpty()
        val row = outboxRepo.findAll().single()
        assertThat(row.lockedUntil).isEqualTo(otherLease)
        assertThat(row.status).isEqualTo(IntegrationCopyStatus.PENDING)
        assertThat(row.lastError).isNull()
    }

    @Test
    fun `a later write is not taken while an earlier one to the same object is pending again`() {
        service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "first"), null)
        service.enqueue(sessionCopy(HttpMethod.PATCH, "/DE/ABC/s1", "second"), null)
        val (first, second) = outboxRepo.findAll().sortedBy { it.id }.map { it.id!! }

        assertThat(outboxRepo.claim(second, clock.now, clock.now.plusSeconds(300)))
            .describedAs("listed as due by a replica before the earlier write failed and went back to pending")
            .isEqualTo(0)
        assertThat(outboxRepo.claim(first, clock.now, clock.now.plusSeconds(300))).isEqualTo(1)
    }

    @Test
    fun `replicas claiming at the same time never both get a copy`() {
        repeat(20) { service.enqueue(sessionCopy(HttpMethod.POST, null, "cdr-$it"), null) }
        val ids = outboxRepo.findAll().map { it.id!! }
        val replicas = 4
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(replicas)

        val claims =
            (1..replicas)
                .map {
                    pool.submit<Int> {
                        start.await()
                        ids.sumOf { id -> outboxRepo.claim(id, clock.now, clock.now.plusSeconds(300)) }
                    }
                }
                .also { start.countDown() }
                .sumOf { it.get() }
        pool.shutdown()

        assertThat(claims).isEqualTo(ids.size)
    }

    @Test
    fun `cleanup deletes delivered copies past the retention and nothing else`() {
        val retention = Duration.ofHours(properties.outbox.deliveredRetentionHours)
        val old = clock.now.minus(retention).minusSeconds(1)
        val oldDelivered = outboxRepo.save(row(IntegrationCopyStatus.DELIVERED, deliveredAt = old))
        val recentDelivered = outboxRepo.save(row(IntegrationCopyStatus.DELIVERED, deliveredAt = clock.now))
        val pending = outboxRepo.save(row(IntegrationCopyStatus.PENDING, objectKey = "DE/ABC/s2", payload = "{}"))

        assertThat(service.purgeExpired()).isEqualTo(1)

        assertThat(outboxRepo.findAll().map { it.id })
            .containsExactlyInAnyOrder(recentDelivered.id, pending.id)
            .doesNotContain(oldDelivered.id)
    }

    @Test
    fun `cleanup deletes parked copies past their own retention, payload included`() {
        val retention = Duration.ofHours(properties.outbox.parkedRetentionHours)
        val old = clock.now.minus(retention).minusSeconds(1)
        val recent = clock.now.minus(retention).plusSeconds(1)
        outboxRepo.save(row(IntegrationCopyStatus.PARKED, createdAt = old, payload = "PAYLOAD-SECRET"))
        val recentParked = outboxRepo.save(row(IntegrationCopyStatus.PARKED, createdAt = recent, payload = "{}"))
        val oldPending = outboxRepo.save(row(IntegrationCopyStatus.PENDING, createdAt = old, payload = "{}"))

        assertThat(service.purgeExpired()).isEqualTo(1)

        assertThat(outboxRepo.findAll().map { it.id }).containsExactlyInAnyOrder(recentParked.id, oldPending.id)
    }

    @Test
    fun `cleanup keeps a delivered write while an older write to the same object can still be requeued`() {
        val old = clock.now.minus(Duration.ofHours(properties.outbox.deliveredRetentionHours)).minusSeconds(1)
        val parked = outboxRepo.save(row(IntegrationCopyStatus.PARKED, createdAt = old, payload = "{}"))
        val delivered = outboxRepo.save(row(IntegrationCopyStatus.DELIVERED, deliveredAt = old))

        assertThat(service.purgeExpired()).isEqualTo(0)

        outboxRepo.delete(parked)
        assertThat(service.purgeExpired()).isEqualTo(1)
        assertThat(outboxRepo.findById(delivered.id!!)).isEmpty()
    }

    @Test
    fun `a copy to an endpoint is sent over plain HTTP with the endpoint's headers and not the sender's token`() {
        endpoints["forward-rule:r1"] =
            IntegrationEndpoint("http://cdr-adapter.test/api/v1/internal/ocpi/2.2.1/", mapOf("x-api-key" to "secret-key"))
        service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "s1-put", endpointId = "forward-rule:r1"), "VERIFIED")

        service.dispatchDue()

        val sent = http.sent.single()
        assertThat(sent.url).isEqualTo("http://cdr-adapter.test/api/v1/internal/ocpi/2.2.1/sessions/DE/ABC/s1")
        assertThat(sent.method).isEqualTo(HttpMethod.PUT)
        assertThat(sent.marker).isEqualTo("s1-put")
        assertThat(sent.headers["x-api-key"]).isEqualTo("secret-key")
        assertThat(sent.headers).doesNotContainKeys("Authorization", "OCN-Signature")
        assertThat(sent.headers["OCPI-from-party-id"]).isEqualTo("ABC")
        assertThat(sent.headers["OCPI-to-party-id"]).isEqualTo("OLI")
        assertThat(sent.headers["X-Correlation-ID"]).isEqualTo("cid-1")
        assertThat(sent.headers["X-Request-ID"]).isNotEqualTo("rid-1")
        val row = outboxRepo.findAll().single()
        assertThat(row.status).isEqualTo(IntegrationCopyStatus.DELIVERED)
        assertThat(row.targetEndpoint).isEqualTo("forward-rule:r1")
        assertThat(row.targetCountry).isEmpty()
    }

    @Test
    fun `a copy to an endpoint no plugin knows any more is parked at once`() {
        service.enqueue(sessionCopy(HttpMethod.POST, null, "cdr-1", endpointId = "forward-rule:gone"), null)

        service.dispatchDue()

        assertThat(http.sent).isEmpty()
        val row = outboxRepo.findAll().single()
        assertThat(row.status).isEqualTo(IntegrationCopyStatus.PARKED)
        assertThat(row.attempts).isEqualTo(1)
    }

    @Test
    fun `writes to one object wait per target, so a failing endpoint does not hold back the party`() {
        endpoints["forward-rule:r1"] = IntegrationEndpoint("http://cdr-adapter.test")
        service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "endpoint-put", endpointId = "forward-rule:r1"), null)
        service.enqueue(sessionCopy(HttpMethod.PUT, "/DE/ABC/s1", "party-put"), null)
        service.enqueue(sessionCopy(HttpMethod.PATCH, "/DE/ABC/s1", "endpoint-patch", endpointId = "forward-rule:r1"), null)
        http.script(Outcome.Unreachable)

        service.dispatchDue()

        assertThat(http.sent.map { it.marker })
            .describedAs("the endpoint's patch waits for its put; the party's copy does not")
            .containsExactly("endpoint-put", "party-put")
    }

    private fun serviceWith(properties: IntegrationsProperties) =
        IntegrationCopyOutboxService(outboxRepo, routingService, integrationsRoutingService, http, properties, clock, transactions)

    /** Runs the copies stored so far out of attempts. */
    private fun park() {
        repeat(properties.outbox.maxAttempts) {
            service.dispatchDue()
            clock.advance(properties.outbox.backoffMaxMillis)
        }
        assertThat(outboxRepo.findAll().map { it.status }).containsOnly(IntegrationCopyStatus.PARKED)
    }

    private fun row(
        status: IntegrationCopyStatus,
        deliveredAt: Instant? = null,
        createdAt: Instant = clock.now.minus(Duration.ofDays(30)),
        objectKey: String = "DE/ABC/s1",
        payload: String? = null,
        requeuedAt: Instant? = null
    ) =
        IntegrationCopyOutboxEntity(
            targetCountry = "DE",
            targetParty = "OLI",
            module = "sessions",
            method = "PUT",
            objectKey = objectKey,
            payload = payload,
            verificationStatus = null,
            correlationId = "cid-1",
            createdAt = createdAt,
            nextAttemptAt = createdAt,
            status = status,
            deliveredAt = deliveredAt,
            requeuedAt = requeuedAt
        )

    private fun sessionCopy(method: HttpMethod, urlPath: String?, marker: String, endpointId: String? = null) =
        IntegrationCopy(sessionRequest(method, urlPath, marker), endpointId)

    private fun sessionRequest(method: HttpMethod, urlPath: String?, marker: String) =
        OcpiRequestVariables(
            module = ModuleID.SESSIONS,
            interfaceRole = InterfaceRole.RECEIVER,
            method = method,
            urlPath = urlPath,
            headers =
                OcnHeaders(
                    authorization = "Token sender-token",
                    requestID = "rid-1",
                    correlationID = "cid-1",
                    sender = BasicRole("ABC", "DE"),
                    receiver = target
                ),
            body = mapOf("id" to marker)
        )

    private class MutableClock(var now: Instant) : Clock() {
        override fun instant(): Instant = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        fun advance(millis: Long) {
            now = now.plusMillis(millis)
        }
    }

    private enum class Outcome { Accepted, Rejected, Unreachable }

    private class SentRequest(val url: String, val method: HttpMethod, val headers: Map<String, String>, body: Any?) {
        val marker: String = Regex("\"id\":\"([^\"]+)\"").find(body.toString())!!.groupValues[1]
    }

    /** Answers with the scripted outcomes in order, then accepts everything. */
    private class ScriptedHttpClient : HttpClientComponent(NodeProperties()) {
        val sent = mutableListOf<SentRequest>()
        private val outcomes = ArrayDeque<Outcome>()
        var duringNextSend: (() -> Unit)? = null

        fun script(vararg next: Outcome) {
            outcomes.addAll(next)
        }

        fun reset() {
            sent.clear()
            outcomes.clear()
            duringNextSend = null
        }

        override fun sendHttpRequest(
            endpoint: String,
            method: HttpMethod,
            body: Any?,
            headers: Map<String, String>,
            queryParams: Map<String, String>
        ): SyncedHttpResponse {
            sent += SentRequest(endpoint, method, headers, body)
            duringNextSend?.also { duringNextSend = null }?.invoke()
            return when (outcomes.removeFirstOrNull() ?: Outcome.Accepted) {
                Outcome.Accepted -> ocpiResponse(1000)
                Outcome.Rejected -> ocpiResponse(3000)
                Outcome.Unreachable -> throw IOException("Connection refused")
            }
        }

        private fun ocpiResponse(statusCode: Int) =
            SyncedHttpResponse(
                statusCode = HttpStatusCode.OK,
                headers = Headers.Empty,
                contentType = null,
                contentLength = null,
                body = """{"status_code":$statusCode,"timestamp":"2026-01-01T00:00:00Z"}"""
            )
    }
}
