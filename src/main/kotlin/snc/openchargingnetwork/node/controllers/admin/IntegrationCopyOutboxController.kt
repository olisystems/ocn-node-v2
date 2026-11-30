package snc.openchargingnetwork.node.controllers.admin

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import snc.openchargingnetwork.node.services.AdminAuthorizationService
import snc.openchargingnetwork.node.services.IntegrationCopyOutboxService

/** Operator actions on the integration copy outbox (see IntegrationCopyOutboxService). */
@RestController
@RequestMapping("\${ocn.node.apiPrefix}\${ocn.node.apiPrefixPublic}/admin/integration-copies")
class IntegrationCopyOutboxController(
        private val integrationCopyOutboxService: IntegrationCopyOutboxService,
        private val adminAuthorizationService: AdminAuthorizationService
) {

    /**
     * Puts every parked copy back in line with a full new set of attempts, for use once the
     * party that was unreachable is back. The scheduled worker sends them.
     */
    @PostMapping("/requeue-parked")
    fun requeueParked(@RequestHeader("Authorization") authorization: String): ResponseEntity<Map<String, Any>> {
        if (!adminAuthorizationService.isAuthorized(authorization)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(mapOf("error" to "Invalid Authorization"))
        }

        return ResponseEntity.ok(mapOf("status" to "success", "requeued" to integrationCopyOutboxService.requeueParked()))
    }
}
