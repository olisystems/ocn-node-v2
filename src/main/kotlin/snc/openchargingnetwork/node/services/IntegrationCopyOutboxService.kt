package snc.openchargingnetwork.node.services

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.slf4j.LoggerFactory
import org.springframework.data.domain.PageRequest
import org.springframework.http.HttpMethod
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import snc.openchargingnetwork.node.components.HttpClientComponent
import snc.openchargingnetwork.node.components.logIntegrationCopy
import snc.openchargingnetwork.node.components.logIntegrationCopyError
import snc.openchargingnetwork.node.config.IntegrationsProperties
import snc.openchargingnetwork.node.models.OcpiHttpResponse
import snc.openchargingnetwork.node.models.Receiver
import snc.openchargingnetwork.node.models.entities.IntegrationCopyOutboxEntity
import snc.openchargingnetwork.node.models.entities.IntegrationCopyStatus
import snc.openchargingnetwork.node.models.ocpi.OcpiRequestVariables
import snc.openchargingnetwork.node.plugins.core.IntegrationEndpoint
import snc.openchargingnetwork.node.repositories.IntegrationCopyOutboxRepository
import snc.openchargingnetwork.node.tools.TraceKeys
import snc.openchargingnetwork.node.tools.generateUUIDv4Token
import snc.openchargingnetwork.node.tools.urlJoin
import snc.openchargingnetwork.node.tools.withMdc

/**
 * One integration copy before it is stored: [request] is addressed to the target party, or, for
 * a copy to a plugin endpoint ([endpointId] set), left as the original request.
 */
data class IntegrationCopy(val request: OcpiRequestVariables, val endpointId: String? = null) {
    fun targetLabel(): String =
            endpointId?.let { "endpoint $it" } ?: "${request.headers.receiver.country}/${request.headers.receiver.id}"
}

/**
 * Database outbox for integration copies. A copy is stored once the main forward was accepted,
 * then sent until the integration party accepts it or the attempts are used up, so it survives a
 * failed send and a restart of the node.
 *
 * Delivery is at least once: a send whose answer was lost is repeated, with a new X-Request-ID
 * and the original X-Correlation-ID.
 */
@Service
class IntegrationCopyOutboxService(
        private val outboxRepo: IntegrationCopyOutboxRepository,
        private val routingService: RoutingService,
        private val integrationsRoutingService: IntegrationsRoutingService,
        private val httpClientComponent: HttpClientComponent,
        properties: IntegrationsProperties,
        private val clock: Clock,
        private val transactions: TransactionTemplate
) {

    companion object {
        private val logger = LoggerFactory.getLogger(IntegrationCopyOutboxService::class.java)
        private const val LOG_TAG = "IntegrationCopyOutbox"

        // Only these change an object addressed by the URL path, where a later request must not
        // overtake an earlier one. A GET changes nothing and a POST creates a new object (a CDR),
        // so neither should wait behind another request that keeps failing.
        private val ORDERED_METHODS = setOf(HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE)

        private const val LEASE_LOST = "lease lost before the send"

        private const val NEVER_REPORTED = "the last attempt never reported its result"

        // A copy whose endpoint no plugin knows any more can never be sent, so it is parked at once.
        private const val ENDPOINT_GONE = "no plugin knows the endpoint any more"

        private const val MAX_ENDPOINT_ID_LENGTH = 255
    }

    private val settings = properties.outbox

    private val dispatchingDue = AtomicBoolean(false)

    /**
     * @param copy the request to send and where to
     * @param verificationStatus signature verification result of the original request
     * @return the outbox id of the stored copy
     */
    fun enqueue(copy: IntegrationCopy, verificationStatus: String?): Long {
        val now = clock.instant()
        val endpointId = copy.endpointId
        require(endpointId == null || endpointId.length <= MAX_ENDPOINT_ID_LENGTH) {
            "Integration endpoint id is longer than $MAX_ENDPOINT_ID_LENGTH characters"
        }
        val request = copy.request
        // The sender's token is not needed to resend: the target's own token (or the endpoint's
        // headers) is looked up for each attempt.
        val stored = request.copy(headers = request.headers.copy(authorization = ""))
        return outboxRepo.save(
                IntegrationCopyOutboxEntity(
                        targetCountry = if (endpointId == null) request.headers.receiver.country else "",
                        targetParty = if (endpointId == null) request.headers.receiver.id else "",
                        targetEndpoint = endpointId,
                        module = request.resolveModuleId(),
                        method = request.method.name(),
                        objectKey = request.urlPath?.trim('/')?.takeIf { request.method in ORDERED_METHODS && it.isNotEmpty() },
                        payload = httpClientComponent.mapper.writeValueAsString(stored),
                        verificationStatus = verificationStatus,
                        correlationId = request.headers.correlationID.take(255),
                        createdAt = now,
                        nextAttemptAt = now
                )
        ).id!!
    }

    /**
     * First attempt of copies that were just stored. A copy that has to wait for an earlier write
     * to the same object, or that another replica already took, is left to [dispatchDue].
     */
    fun dispatch(ids: List<Long>) {
        ids.forEach { attempt(it) }
    }

    /** Sends every copy that is due, until none is left that this replica can take. */
    fun dispatchDue() {
        // One run already works through everything that is due. A second one at the same time
        // would only tie up another thread, for minutes when a party is unreachable.
        if (!dispatchingDue.compareAndSet(false, true)) return
        try {
            do {
                val sent =
                        outboxRepo
                                .findDueIds(clock.instant(), PageRequest.of(0, settings.batchSize))
                                .count { attempt(it) }
            } while (sent > 0)
        } finally {
            dispatchingDue.set(false)
        }
    }

    /**
     * Gives every parked copy that is still within its retention a full new set of attempts. A
     * requeued write that a newer delivered write to the same object has overtaken is not sent:
     * it is dropped when its turn comes.
     *
     * @return the number of copies requeued
     */
    fun requeueParked(): Int {
        val now = clock.instant()
        return outboxRepo.requeueParked(now, parkedCutoff(now))
    }

    /** Deletes delivered and parked copies that are past their retention. */
    fun purgeExpired(): Int {
        val now = clock.instant()
        return outboxRepo.deleteDeliveredBefore(now.minus(Duration.ofHours(settings.deliveredRetentionHours))) +
                outboxRepo.deleteUndeliveredBefore(parkedCutoff(now))
    }

    private fun parkedCutoff(now: Instant): Instant = now.minus(Duration.ofHours(settings.parkedRetentionHours))

    /** @return true when the copy was handled, so the caller looks for more work */
    private fun attempt(id: Long): Boolean {
        val claimedAt = clock.instant()
        // Whole milliseconds, so the value read back from the database equals the one written:
        // the lease is what identifies this replica's claim when the result is stored.
        val lease = claimedAt.plusMillis(settings.leaseMillis).truncatedTo(ChronoUnit.MILLIS)
        val claimed =
                transactions.execute {
                    outboxRepo.lockOlderUnsent(id)
                    outboxRepo.claim(id, claimedAt, lease)
                }
        if (claimed != 1) return false
        val row = outboxRepo.findById(id).orElse(null) ?: return false

        // Only a requeued copy is dropped for a newer delivered write: until it was parked, the
        // newer one waited for it, and sending it now would put stale data back at the receiver.
        // Any other copy that finds one was stored at the same time as the newer write and
        // became visible later, so nothing has overtaken it and it still has to be sent.
        if (row.requeuedAt != null && row.objectKey != null && outboxRepo.countNewerDelivered(id) > 0) {
            val dropped = outboxRepo.deleteHeld(id, lease) > 0
            if (dropped) {
                logger.info(
                        "[{}] integration copy {} was dropped unsent: a newer write to the same object was already delivered | {} {} to {} | correlation_id: {}",
                        LOG_TAG, row.id, row.method, row.module, row.targetLabel(),
                        row.correlationId
                )
            }
            return dropped
        }
        val failure =
                // The claim counted an attempt beyond the limit, so the replica that made the
                // last allowed one died or stalled before storing its result. Without this a
                // copy that takes its sender down every time would be sent forever.
                if (row.attempts > settings.maxAttempts) NEVER_REPORTED
                else
                        withMdc(TraceKeys.CORRELATION_ID, row.correlationId) {
                            send(row) { lease.isAfter(clock.instant()) && outboxRepo.countHeldUnder(id, lease) == 1L }
                        }
        if (failure == LEASE_LOST) {
            logger.warn(
                    "[{}] integration copy {} was not sent: this replica's lease ran out before the request | correlation_id: {}",
                    LOG_TAG, row.id, row.correlationId
            )
            return false
        }

        val now = clock.instant()
        when {
            failure == null -> {
                row.status = IntegrationCopyStatus.DELIVERED
                row.deliveredAt = now
                row.payload = null
            }
            row.attempts >= settings.maxAttempts || failure == ENDPOINT_GONE -> row.status = IntegrationCopyStatus.PARKED
            else -> row.nextAttemptAt = now.plusMillis(backoffMillis(row.attempts))
        }
        val stored =
                outboxRepo.release(id, lease, row.status, row.deliveredAt, row.payload, row.nextAttemptAt, failure)
        if (stored == 0) {
            logger.warn(
                    "[{}] integration copy {} was taken over by another replica while it was being sent; this result is dropped | outcome: {} | correlation_id: {}",
                    LOG_TAG, row.id, failure ?: "accepted", row.correlationId
            )
        } else if (row.status == IntegrationCopyStatus.PARKED) {
            logger.error(
                    "INTEGRATION_COPY_PARKED — integration copy gave up | outbox id: {} | {} {} to {} | attempts: {} | last error: {} | correlation_id: {}",
                    row.id, row.method, row.module, row.targetLabel(), row.attempts,
                    failure, row.correlationId
            )
        }
        return true
    }

    /**
     * @param stillHeld asked right before the request leaves: a replica that stalled past its
     * lease must not send, because another replica may already have delivered this copy and a
     * later write to the same object, which this older one would then undo at the receiver
     * @return null when the party accepted the copy, [LEASE_LOST] when nothing was sent, otherwise
     * a short reason holding no payload
     */
    private fun send(row: IntegrationCopyOutboxEntity, stillHeld: () -> Boolean): String? {
        var request: OcpiRequestVariables? = null
        var outRequestId: String? = null
        return try {
            request = httpClientComponent.convertToRequestVariables(row.payload!!)
            val endpointId = row.targetEndpoint
            if (endpointId != null) {
                val endpoint = integrationsRoutingService.endpoint(endpointId)
                if (endpoint == null) {
                    logger.error(
                            "[{}] FAILED — integration copy {} of {} {} cannot be sent: no plugin knows endpoint {} any more | correlation_id: {}",
                            LOG_TAG, row.id, row.method, row.module, endpointId, row.correlationId
                    )
                    return ENDPOINT_GONE
                }
                outRequestId = generateUUIDv4Token()
                if (!stillHeld()) return LEASE_LOST
                val response = sendToEndpoint(request, endpoint, outRequestId)
                logger.logIntegrationCopy(LOG_TAG, request, row.targetLabel(), outRequestId, response)
                return if (response.isOcpiSuccess()) null
                else "HTTP ${response.statusCode}, OCPI ${response.body?.statusCode}"
            }
            val response: OcpiHttpResponse<Any> =
                    when (routingService.getReceiverType(request.headers.receiver)) {
                        Receiver.LOCAL -> {
                            val (url, headers) = routingService.prepareLocalPlatformRequest(request, false)
                            outRequestId = headers.requestID
                            val localHeaders =
                                    headers.copy(
                                            verificationStatus = row.verificationStatus ?: headers.verificationStatus
                                    )
                            if (!stillHeld()) return LEASE_LOST
                            httpClientComponent.makeOcpiRequest(url, localHeaders, request)
                        }
                        Receiver.REMOTE -> {
                            val (url, headers, body) = routingService.prepareRemotePlatformRequest(request, false)
                            outRequestId = headers.requestID
                            if (!stillHeld()) return LEASE_LOST
                            httpClientComponent.postOcnMessage(url, headers, body)
                        }
                    }
            logger.logIntegrationCopy(LOG_TAG, request, row.targetLabel(), outRequestId, response)
            if (response.isOcpiSuccess()) null
            else "HTTP ${response.statusCode}, OCPI ${response.body?.statusCode}"
        } catch (e: Exception) {
            val reason = e::class.simpleName ?: "Exception"
            if (request == null) {
                // The exception text of a parse failure can quote the payload, so only its type is logged.
                logger.error("[{}] FAILED — integration copy {} could not be read from the outbox | error: {}", LOG_TAG, row.id, reason)
            } else {
                logger.logIntegrationCopyError(LOG_TAG, request, row.targetLabel(), outRequestId, e)
            }
            reason
        }
    }

    /**
     * Sends a copy to a plugin endpoint: `{baseUrl}/{module}/{url path}` with the request's
     * method, query and body, its routing and trace headers, and the endpoint's own headers. The
     * sender's Authorization and the OCN signature are for the original receiver and stay here.
     */
    private fun sendToEndpoint(
            request: OcpiRequestVariables,
            endpoint: IntegrationEndpoint,
            outRequestId: String
    ): OcpiHttpResponse<Any> {
        val url = urlJoin(endpoint.baseUrl, request.resolveModuleId(), request.urlPath)
        val headers: MutableMap<String, String?> =
                request.headers.copy(requestID = outRequestId).toMap(routingHeaders = true)
        headers.remove("Authorization")
        headers.remove("OCN-Signature")
        endpoint.headers.forEach { (name, value) ->
            headers.keys.filter { it.equals(name, ignoreCase = true) }.forEach(headers::remove)
            headers[name] = value
        }
        val body =
                request.body?.let { it as? String ?: httpClientComponent.mapper.writeValueAsString(it) }
        if (body != null) {
            headers["content-type"] = "application/json"
        }
        return httpClientComponent.makeOcpiRequest(
                method = request.method,
                url = url,
                headers = headers,
                queryParams = request.queryParams,
                body = body
        )
    }

    private fun backoffMillis(attempts: Int): Long {
        val doublings = (attempts - 1).coerceIn(0, 30)
        return (settings.backoffInitialMillis shl doublings).coerceAtMost(settings.backoffMaxMillis)
    }
}
