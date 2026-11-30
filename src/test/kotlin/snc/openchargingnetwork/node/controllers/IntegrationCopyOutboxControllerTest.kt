package snc.openchargingnetwork.node.controllers

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.http.HttpStatus
import snc.openchargingnetwork.node.config.NodeProperties
import snc.openchargingnetwork.node.controllers.admin.IntegrationCopyOutboxController
import snc.openchargingnetwork.node.services.AdminAuthorizationService
import snc.openchargingnetwork.node.services.IntegrationCopyOutboxService

class IntegrationCopyOutboxControllerTest {

    private val outbox = Mockito.mock(IntegrationCopyOutboxService::class.java)
    private val controller =
        IntegrationCopyOutboxController(
            outbox,
            AdminAuthorizationService(NodeProperties().apply { apikey = "admin-key" })
        )

    @Test
    fun `requeues parked copies for the admin key and reports how many`() {
        whenever(outbox.requeueParked()).thenReturn(3)

        val response = controller.requeueParked("Token admin-key")

        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(response.body).containsEntry("requeued", 3)
    }

    @Test
    fun `requeues nothing without the admin key`() {
        val response = controller.requeueParked("Token someone-else")

        assertThat(response.statusCode).isEqualTo(HttpStatus.UNAUTHORIZED)
        verify(outbox, never()).requeueParked()
    }
}
