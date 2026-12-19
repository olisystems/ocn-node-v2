package snc.openchargingnetwork.node.services

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.HttpMethod
import snc.openchargingnetwork.node.models.OcnHeaders
import snc.openchargingnetwork.node.models.ocpi.BasicRole
import snc.openchargingnetwork.node.models.ocpi.InterfaceRole
import snc.openchargingnetwork.node.models.ocpi.ModuleID
import snc.openchargingnetwork.node.models.ocpi.OcpiRequestVariables
import snc.openchargingnetwork.node.plugins.core.IntegrationCopyRequest
import snc.openchargingnetwork.node.plugins.core.IntegrationEndpoint
import snc.openchargingnetwork.node.plugins.core.IntegrationTarget
import snc.openchargingnetwork.node.plugins.core.IntegrationTargetProvider

class IntegrationsRoutingServiceTest {

    private val sender = BasicRole("ABC", "DE")
    private val receiver = BasicRole("MSP", "DE")

    private fun request(module: ModuleID = ModuleID.SESSIONS, role: InterfaceRole = InterfaceRole.RECEIVER) =
        OcpiRequestVariables(
            module = module,
            interfaceRole = role,
            method = HttpMethod.PUT,
            headers = OcnHeaders("Token t", null, "rid", "cid", sender, receiver)
        )

    private class Provider(
        private val answer: (IntegrationCopyRequest) -> List<IntegrationTarget>,
        private val endpoints: Map<String, IntegrationEndpoint> = emptyMap()
    ) : IntegrationTargetProvider {
        override fun targets(request: IntegrationCopyRequest) = answer(request)
        override fun endpoint(endpointId: String) = endpoints[endpointId]
    }

    private fun party(id: String, country: String = "DE") = IntegrationTarget.Party(BasicRole(id, country))

    @Test
    fun `without a provider there is no target`() {
        val service = IntegrationsRoutingService(emptyList())

        assertThat(service.receiverTargets(ModuleID.CDRS, request(ModuleID.CDRS))).isEmpty()
        assertThat(service.endpoint("anything")).isNull()
    }

    @Test
    fun `targets of every provider are combined without duplicates`() {
        val service =
            IntegrationsRoutingService(
                listOf(
                    Provider({ listOf(party("OLI"), IntegrationTarget.Endpoint("e1")) }),
                    Provider({ listOf(party("oli", "de"), party("XYZ", "NL"), IntegrationTarget.Endpoint("e1")) })
                )
            )

        assertThat(service.receiverTargets(ModuleID.SESSIONS, request()))
            .containsExactly(party("OLI"), IntegrationTarget.Endpoint("e1"), party("XYZ", "NL"))
    }

    @Test
    fun `a push is never copied to its receiver and a pull never to its sender`() {
        val service = IntegrationsRoutingService(listOf(Provider({ listOf(party("MSP"), party("ABC"), party("OLI")) })))

        assertThat(service.receiverTargets(ModuleID.SESSIONS, request())).containsExactly(party("ABC"), party("OLI"))
        assertThat(service.senderTargets(ModuleID.CDRS, request(ModuleID.CDRS, InterfaceRole.SENDER)))
            .containsExactly(party("MSP"), party("OLI"))
    }

    @Test
    fun `the provider learns the module, interface, method and parties of the request`() {
        var asked: IntegrationCopyRequest? = null
        val service = IntegrationsRoutingService(listOf(Provider({ asked = it; emptyList() })))

        service.senderTargets(ModuleID.TOKENS, request(ModuleID.TOKENS, InterfaceRole.SENDER))

        assertThat(asked).isEqualTo(
            IntegrationCopyRequest(ModuleID.TOKENS, InterfaceRole.SENDER, HttpMethod.PUT, sender, receiver)
        )
    }

    @Test
    fun `an endpoint is resolved by the provider that knows it`() {
        val endpoint = IntegrationEndpoint("http://cdr-adapter.test/ocpi", mapOf("x-api-key" to "k"))
        val service =
            IntegrationsRoutingService(
                listOf(Provider({ emptyList() }), Provider({ emptyList() }, mapOf("e1" to endpoint)))
            )

        assertThat(service.endpoint("e1")).isEqualTo(endpoint)
        assertThat(service.endpoint("e2")).isNull()
    }
}
