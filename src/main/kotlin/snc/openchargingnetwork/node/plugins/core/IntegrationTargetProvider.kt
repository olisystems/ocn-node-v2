/*
    Copyright 2026 OLI Systems GmbH

    Licensed under the Apache License, Version 2.0 (the "License");
    you may not use this file except in compliance with the License.
    You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

    Unless required by applicable law or agreed to in writing, software
    distributed under the License is distributed on an "AS IS" BASIS,
    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
    See the License for the specific language governing permissions and
    limitations under the License.
*/

package snc.openchargingnetwork.node.plugins.core

import org.springframework.http.HttpMethod
import snc.openchargingnetwork.node.models.ocpi.BasicRole
import snc.openchargingnetwork.node.models.ocpi.InterfaceRole
import snc.openchargingnetwork.node.models.ocpi.ModuleID

/**
 * Decides where the node sends integration copies: extra copies of an OCPI request, stored in the
 * outbox and delivered at least once, after the main forward was accepted. The node has no
 * targets of its own; without a provider bean no copy is sent.
 *
 * Called on the request thread for every request of a module that offers copies, so
 * [targets] must not block on the network.
 */
interface IntegrationTargetProvider {

    fun targets(request: IntegrationCopyRequest): List<IntegrationTarget>

    /**
     * Where to send copies stored for an [IntegrationTarget.Endpoint], looked up on every send so
     * a changed URL or key applies to copies already waiting. Null when this provider does not
     * own [endpointId] or it no longer exists; the copy is then parked.
     */
    fun endpoint(endpointId: String): IntegrationEndpoint? = null
}

/** The request a copy would be made of. */
data class IntegrationCopyRequest(
        val module: ModuleID,
        val interfaceRole: InterfaceRole,
        val method: HttpMethod,
        val sender: BasicRole,
        val receiver: BasicRole
)

sealed interface IntegrationTarget {

    /**
     * A party reached over OCN: the copy is addressed to it (OCPI-to) and, for requests to the
     * receiver interface, signed again. The node never sends a copy to the party that is the
     * receiver of a push, or the sender of a pull, itself.
     */
    data class Party(val party: BasicRole) : IntegrationTarget

    /**
     * A plain HTTP endpoint outside OCN. The outbox stores only [endpointId]; the URL and headers
     * come from [IntegrationTargetProvider.endpoint] when the copy is sent, so secrets are not
     * copied into the outbox. At most 255 characters.
     */
    data class Endpoint(val endpointId: String) : IntegrationTarget
}

/**
 * A copy is sent with the request's method, body and query to `{baseUrl}/{module}/{url path}`,
 * with the OCPI routing headers of the original request (OCPI-from/to, X-Correlation-ID, a new
 * X-Request-ID) and [headers] on top. The sender's Authorization and the OCN signature are not
 * sent; set an Authorization header here if the endpoint needs one.
 */
data class IntegrationEndpoint(val baseUrl: String, val headers: Map<String, String> = emptyMap())
