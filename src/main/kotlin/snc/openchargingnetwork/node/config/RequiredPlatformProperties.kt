package snc.openchargingnetwork.node.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/**
 * The party that must be connected for this node to be useful: the hub backend that stores the
 * LOCATIONS, TARIFFS and TOKENS pushes addressed to the hub (see NodeObjectRoutingService), so a
 * node without that platform silently drops what it should keep.
 *
 * Deliberately separate from `ocn.node.countryCode`/`partyId`, which are this node's *own* OCPI
 * identity and answer a different question.
 */
@ConfigurationProperties("ocn.required-platform")
@Component
class RequiredPlatformProperties {

    var enabled: Boolean = true

    var countryCode: String = "DE"

    var partyId: String = "BAN"

    /** Base URL of transit-dashboard, used to point the operator at the pages that fix things. */
    var dashboardUrl: String = "http://localhost:3094"
}
