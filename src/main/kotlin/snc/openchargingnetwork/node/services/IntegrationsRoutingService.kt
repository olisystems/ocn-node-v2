package snc.openchargingnetwork.node.services

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import snc.openchargingnetwork.node.models.ocpi.BasicRole
import snc.openchargingnetwork.node.models.ocpi.ModuleID
import snc.openchargingnetwork.node.models.ocpi.OcpiRequestVariables
import snc.openchargingnetwork.node.plugins.core.IntegrationCopyRequest
import snc.openchargingnetwork.node.plugins.core.IntegrationEndpoint
import snc.openchargingnetwork.node.plugins.core.IntegrationTarget
import snc.openchargingnetwork.node.plugins.core.IntegrationTargetProvider

/**
 * Asks the [IntegrationTargetProvider] plugins where integration copies of a request go. The node
 * itself has no targets: with no provider loaded, no copy is made.
 */
@Service
class IntegrationsRoutingService(private val providers: List<IntegrationTargetProvider>) {

    companion object {
        private val logger = LoggerFactory.getLogger(IntegrationsRoutingService::class.java)
    }

    init {
        if (providers.isEmpty()) {
            logger.warn(
                    "No integration target provider is loaded: the node sends no integration copies " +
                            "(the marketplace plugin provides them)"
            )
        } else {
            logger.info("Integration target providers: {}", providers.joinToString { it::class.java.name })
        }
    }

    /** Targets for a request to the receiver interface; never the receiver itself. */
    fun receiverTargets(module: ModuleID, request: OcpiRequestVariables): List<IntegrationTarget> =
            targets(module, request, exclude = request.headers.receiver)

    /** Targets for a request to the sender interface; never the sender itself. */
    fun senderTargets(module: ModuleID, request: OcpiRequestVariables): List<IntegrationTarget> =
            targets(module, request, exclude = request.headers.sender)

    /** The endpoint behind an [IntegrationTarget.Endpoint], or null when no provider knows it. */
    fun endpoint(endpointId: String): IntegrationEndpoint? =
            providers.firstNotNullOfOrNull { it.endpoint(endpointId) }

    private fun targets(module: ModuleID, request: OcpiRequestVariables, exclude: BasicRole): List<IntegrationTarget> {
        if (providers.isEmpty()) return emptyList()
        val copyRequest =
                IntegrationCopyRequest(
                        module = module,
                        interfaceRole = request.interfaceRole,
                        method = request.method,
                        sender = request.headers.sender,
                        receiver = request.headers.receiver
                )
        val excluded = exclude.uppercase()
        // Two rules for the same target must not send it the same copy twice.
        return providers
                .flatMap { it.targets(copyRequest) }
                .map { if (it is IntegrationTarget.Party) IntegrationTarget.Party(it.party.uppercase()) else it }
                .filterNot { it is IntegrationTarget.Party && it.party == excluded }
                .distinct()
    }
}
