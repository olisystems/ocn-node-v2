package snc.openchargingnetwork.node.models.entities

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table
import java.time.Instant

enum class IntegrationCopyStatus {
    PENDING,
    DELIVERED,
    /**
     * Attempts used up. An operator can requeue it (see IntegrationCopyOutboxService.requeueParked)
     * until the cleanup deletes it.
     */
    PARKED
}

/**
 * One integration copy waiting to be sent (see IntegrationCopyOutboxService).
 *
 * [payload] is the request to resend and can hold personal data, so it must never be logged. It
 * is stored without the sender's Authorization token, is cleared once the copy is delivered, and
 * goes with the row when the cleanup deletes a parked copy.
 */
@Entity
@Table(
        name = "integration_copy_outbox",
        indexes =
                [
                        Index(name = "idx_integration_copy_outbox_due", columnList = "status, nextAttemptAt"),
                        // For the lookups of other writes to the same object, made on every claim.
                        Index(
                                name = "idx_integration_copy_outbox_object",
                                columnList = "targetCountry, targetParty, targetEndpoint, module, objectKey, status"
                        )]
)
class IntegrationCopyOutboxEntity(
        /** The party a copy goes to over OCN; both empty for a copy to [targetEndpoint]. */
        val targetCountry: String,
        val targetParty: String,
        val module: String,
        val method: String,
        /**
         * The object the request writes to, or null for requests that are not ordered. Rows with
         * the same target, module and object key are sent in id order.
         */
        @Column(length = 1024) val objectKey: String?,
        @Column(columnDefinition = "text") var payload: String?,
        val verificationStatus: String?,
        val correlationId: String,
        val createdAt: Instant,
        var nextAttemptAt: Instant,
        /** Set while one replica is sending the row; an expired value means that replica died. */
        var lockedUntil: Instant? = null,
        @Enumerated(EnumType.STRING) var status: IntegrationCopyStatus = IntegrationCopyStatus.PENDING,
        var attempts: Int = 0,
        var lastError: String? = null,
        var deliveredAt: Instant? = null,
        /**
         * Set when an operator requeues the row. Only such a row can have been overtaken by a
         * newer write to the same object, so only such a row may be dropped unsent.
         */
        var requeuedAt: Instant? = null,
        // IDENTITY, not the default pooled sequence: each replica would take its own block of
        // ids, and id order would no longer be creation order.
        @Id @GeneratedValue(strategy = GenerationType.IDENTITY) var id: Long? = null,
        /**
         * The plugin endpoint a copy goes to over plain HTTP (see IntegrationTarget.Endpoint), or
         * null for a copy to a party. Its URL and headers are looked up on every send.
         */
        val targetEndpoint: String? = null
) {
    /** Who the copy goes to, for log lines. */
    fun targetLabel(): String = targetEndpoint?.let { "endpoint $it" } ?: "$targetCountry/$targetParty"
}
