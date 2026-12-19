/*
    Copyright 2019-2020 eMobility GmbH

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

package snc.openchargingnetwork.node.components

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.slf4j.MDCContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import snc.openchargingnetwork.node.config.HaasProperties
import snc.openchargingnetwork.node.config.NodeProperties
import snc.openchargingnetwork.node.models.OcpiHttpResponse
import snc.openchargingnetwork.node.models.Receiver
import snc.openchargingnetwork.node.models.exceptions.OcpiHubUnknownReceiverException
import snc.openchargingnetwork.node.models.ocpi.BasicRole
import snc.openchargingnetwork.node.models.ocpi.ModuleID
import org.springframework.context.ApplicationEventPublisher
import snc.openchargingnetwork.node.plugins.core.IntegrationTarget
import snc.openchargingnetwork.node.plugins.core.OcpiObjectEvent
import snc.openchargingnetwork.node.plugins.core.OcpiObjectEventPhase
import snc.openchargingnetwork.node.models.ocpi.OcpiRequestVariables
import snc.openchargingnetwork.node.models.ocpi.OcpiResponse
import snc.openchargingnetwork.node.models.ocpi.OcpiStatus
import snc.openchargingnetwork.node.services.*
import snc.openchargingnetwork.node.tools.generateUUIDv4Token
import snc.openchargingnetwork.node.tools.tagOcpiRoute
import snc.openchargingnetwork.node.tools.withMaskedAuthorization
import snc.openchargingnetwork.node.tools.urlJoin

/** Spring boot component that instantiates RequestHandler objects. */
@Component
class OcpiRequestHandlerBuilder(
        private val routingService: RoutingService,
        private val registryService: RegistryService,
        private val httpClientComponent: HttpClientComponent,
        private val walletService: WalletService,
        private val hubClientInfoService: HubClientInfoService,
        private val asyncTaskService: AsyncTaskService,
        private val responseHandlerBuilder: OcpiResponseHandlerBuilder,
        private val integrationsRoutingService: IntegrationsRoutingService,
        private val integrationCopyOutboxService: IntegrationCopyOutboxService,
        private val protocolTransformService: OcpiProtocolTransformService,
        private val properties: NodeProperties,
        private val haasProperties: HaasProperties,
        private val eventPublisher: ApplicationEventPublisher,
        private val coroutineScope: CoroutineScope
) {

    /** Build a RequestHandler object from an OcpiRequestVariables object. */
    fun <T : Any> build(requestVariables: OcpiRequestVariables): OcpiRequestHandler<T> {
        return OcpiRequestHandler(
                requestVariables,
                routingService,
                registryService,
                httpClientComponent,
                hubClientInfoService,
                walletService,
                asyncTaskService,
                responseHandlerBuilder,
                integrationsRoutingService,
                integrationCopyOutboxService,
                protocolTransformService,
                properties,
                haasProperties,
                eventPublisher,
                coroutineScope
        )
    }

    /**
     * Build a RequestHandler object from a JSON-serialized string of an OcpiRequestVariables
     * object.
     */
    fun <T : Any> build(requestVariablesString: String): OcpiRequestHandler<T> {
        val requestVariables = httpClientComponent.convertToRequestVariables(requestVariablesString)
        return OcpiRequestHandler(
                requestVariables,
                routingService,
                registryService,
                httpClientComponent,
                hubClientInfoService,
                walletService,
                asyncTaskService,
                responseHandlerBuilder,
                integrationsRoutingService,
                integrationCopyOutboxService,
                protocolTransformService,
                properties,
                haasProperties,
                eventPublisher,
                coroutineScope
        )
    }
}

/**
 * Handle an individual OCPI HTTP request, instantiated with OcpiRequestVariables. The
 * RequestHandler supports method chaining to cleanly handle incoming messages.
 *
 * Generally speaking, all incoming peer-to-peer OCPI requests follow a very similar trajectory:
 * ```
 *      1. validate the message:
 *          - sender is registered on this node
 *          - [optional] sender's signature is valid
 *
 *      2. find location of sender on network
 *
 *      3. [optional] modify request (i.e. if containing a response_url which the recipient will be unable to read)
 *
 *      4. forward the request
 * ```
 * On a successful forwarding of the request, the handler will return an OcpiResponseHandler which
 * can be used to validate and extract the response.
 */
class OcpiRequestHandler<T : Any>(
        request: OcpiRequestVariables,
        routingService: RoutingService,
        registryService: RegistryService,
        private val httpClientComponent: HttpClientComponent,
        private val hubClientInfoService: HubClientInfoService,
        private val walletService: WalletService,
        private val asyncTaskService: AsyncTaskService,
        private val responseHandlerBuilder: OcpiResponseHandlerBuilder,
        private val integrationsRoutingService: IntegrationsRoutingService,
        private val integrationCopyOutboxService: IntegrationCopyOutboxService,
        private val protocolTransformService: OcpiProtocolTransformService,
        properties: NodeProperties,
        haasProperties: HaasProperties,
        private val eventPublisher: ApplicationEventPublisher,
        private val coroutineScope: CoroutineScope
) : OcpiMessageHandler(request, properties, haasProperties, routingService, registryService) {

    companion object {
        private var logger: Logger = LoggerFactory.getLogger(OcpiRequestHandler::class.java)
    }

    init {
        tagOcpiRoute(request.resolveModuleId(), request.interfaceRole.id)
    }

    private val integrationCopies = mutableListOf<() -> List<IntegrationCopy>>()

    /** Validate a request that the node will broadcast instead of forwarding to one receiver. */
    fun validateIncomingForBroadcast(): OcpiRequestHandler<T> {
        logFullHeaders()
        assertSenderValid()
        assertValidSignature(knownReceiver = false)
        return this
    }

    /** Validate an inter-node request that this node will broadcast locally. */
    fun validateIncomingFromOcnForBroadcast(
        sendingNodeSignature: String
    ): OcpiRequestHandler<T> {
        logFullHeaders()
        validateOcnMessage(sendingNodeSignature, requireLocalReceiver = false)
        assertValidSignature(knownReceiver = false)
        return this
    }

    /**
     * Validate sender auth, whitelist (local receivers), and OCN signature without forwarding.
     * Used when a plugin handles a custom OCPI module locally.
     */
    fun validateIncoming(fromLocalPlatform: Boolean = true): OcpiRequestHandler<T> {
        if (fromLocalPlatform) {
            assertSenderValid()
        }
        when (routingService.getReceiverType(request.headers.receiver)) {
            Receiver.LOCAL -> {
                assertWhitelisted()
                assertValidSignature()
            }
            Receiver.REMOTE -> {
                assertValidSignature(false)
            }
        }
        return this
    }

    /**
     * Forward an incoming request to the specified receiver.
     * @param proxied tells the RequestHandler that this request requires a proxied resource that
     * was previously saved by the OCN Node (e.g. a paginated "Link" response header).
     */
    fun forwardDefault(
            proxied: Boolean = false,
            fromLocalPlatform: Boolean = true
    ): OcpiResponseHandler<T> {
        logFullHeaders()
        if (fromLocalPlatform) {
            assertSenderValid()
        }

        val receiver = request.headers.receiver
        val receiverLabel = "${receiver.country}/${receiver.id}"
        val routeType = routingService.getReceiverType(receiver)

        logger.info(
            "[Forward] {} {} to {} via {} route",
            request.method, request.module, receiverLabel, routeType
        )

        var forwardUrl: String? = null
        val response: OcpiHttpResponse<T> =
                when (routeType) {
                    Receiver.LOCAL -> {
                        assertWhitelisted()
                        assertValidSignature()
                        val (url, headers) =
                                routingService.prepareLocalPlatformRequest(request, proxied)
                        forwardUrl = url
                        logger.info(
                            "[Forward] Sending directly to local platform: {} | request_id: {} -> out_request_id: {}",
                            url, request.headers.requestID, headers.requestID
                        )
                        val statusName = this.verificationStatus?.name
                        val localHeaders =
                                headers.copy(
                                        verificationStatus =
                                                if (statusName == null) headers.verificationStatus
                                                else statusName
                                )
                        try {
                            val outboundRequest =
                                    protocolTransformService.adaptOutboundRequest(request)
                            val localResponse: OcpiHttpResponse<T> =
                                    httpClientComponent.makeOcpiRequest(
                                            url,
                                            localHeaders,
                                            outboundRequest
                                    )
                            protocolTransformService.adaptInboundResponse(request, localResponse)
                        } catch (e: Exception) {
                            logger.error(
                                "[Forward] FAILED — {} {} to {} | endpoint: {} | error: {}",
                                request.method, request.module, receiverLabel, url, e.message
                            )
                            throw e
                        }
                    }
                    Receiver.REMOTE -> {
                        assertValidSignature(false)
                        val (url, headers, body) =
                                routingService.prepareRemotePlatformRequest(request, proxied)
                        forwardUrl = url
                        logger.info(
                            "[Forward] Sending via remote OCN node: {}/ocn/message | request_id: {} -> out_request_id: {}",
                            url, request.headers.requestID, headers.requestID
                        )
                        try {
                            httpClientComponent.postOcnMessage(url, headers, body)
                        } catch (e: Exception) {
                            logger.error(
                                "[Forward] FAILED — {} {} to {} | endpoint: {} | error: {}",
                                request.method, request.module, receiverLabel, "$url/ocn/message", e.message
                            )
                            throw e
                        }
                    }
                }

        if (response.isOcpiSuccess()) {
            logger.info("[Forward] SUCCESS — {} {} to {} | HTTP {}", request.method, request.module, receiverLabel, response.statusCode)
        } else {
            logger.error(
                "[Forward] UPSTREAM ERROR — {} {} to {} | HTTP {} | body: {}",
                request.method, request.module, receiverLabel, response.statusCode, response.body
            )
        }

        publishRequestBodyEvent(response)
        val responseHandler: OcpiResponseHandler<T> =
                responseHandlerBuilder.build(
                        request,
                        response,
                        knownSender = fromLocalPlatform,
                        requestVerificationStatus = verificationStatus
                )
        // After the response handler: it throws when the response fails validation, and the
        // sender is then told the request failed.
        if (response.isOcpiSuccess()) {
            enqueueIntegrationCopies()
        }
        return responseHandler
    }

    fun forwardHaasAsync(): OcpiRequestHandler<T> {
        coroutineScope.launch(MDCContext()) {
            try {
                if (haasProperties.enabled) {
                    val uri = request.urlPath?.removePrefix("/")
                    val haasUrl =
                            if (uri.isNullOrEmpty()) {
                                haasProperties.url +
                                        "/ocpi/2.2.1/" +
                                        request.module.toString().lowercase()
                            } else {
                                haasProperties.url +
                                        "/ocpi/2.2.1/" +
                                        request.module.toString().lowercase() +
                                        "/" +
                                        uri
                            }
                    val headers = request.headers

                    logger.info(
                            "Forwarding request to Haas: $haasUrl | module: ${request.module} | sender: ${request.headers.sender} | receiver: ${request.headers.receiver}"
                    )
                    val response: OcpiHttpResponse<T> =
                            httpClientComponent.makeOcpiRequest(haasUrl, headers, request)
                    logger.info(
                            "Successfully forwarded request to Haas:  http status code: ${response.statusCode} | ocpi status: ${response.body?.statusCode} | ocpi status message: ${response.body?.statusMessage}"
                    )
                }
            } catch (e: Exception) {
                logger.error("Error forwarding request to Haas: ${e.message}")
            }
        }

        return this
    }

    /**
     * Registers a copy of this request for the integration targets of the receiver interface. The
     * copies are stored in the outbox only once the main forward was accepted: by [forwardDefault]
     * of this handler, or by [enqueueIntegrationCopiesIfAccepted] when the main forward runs
     * elsewhere.
     *
     * @param validate false when the main forward validates the request itself before the copies
     * are stored (the hub broadcast of [NodeObjectRoutingService] has its own validation, which
     * this one must not replace)
     */
    fun forwardIntegrationsAsync(module: ModuleID, validate: Boolean = true): OcpiRequestHandler<T> {
        if (validate) {
            validateIncoming()
        }
        integrationCopies += {
            integrationsRoutingService.receiverTargets(module, request).map { target ->
                when (target) {
                    is IntegrationTarget.Party -> {
                        val party = target.party
                        val copy = request.copy(headers = request.headers.copy(receiver = party))
                        val rewriteFields = mapOf(
                                "$['headers']['ocpi-to-country-code']" to party.country,
                                "$['headers']['ocpi-to-party-id']" to party.id
                        )
                        copy.headers.signature = rewriteAndSign(copy.toSignedValues(), rewriteFields)
                        IntegrationCopy(copy)
                    }
                    is IntegrationTarget.Endpoint -> IntegrationCopy(request, target.endpointId)
                }
            }
        }
        return this
    }

    /** Same as [forwardIntegrationsAsync], for the integration targets of the sender interface. */
    fun forwardSenderIntegrationsAsync(module: ModuleID): OcpiRequestHandler<T> {
        integrationCopies += {
            integrationsRoutingService.senderTargets(module, request).map { target ->
                when (target) {
                    is IntegrationTarget.Party ->
                            IntegrationCopy(request.copy(headers = request.headers.copy(receiver = target.party)))
                    is IntegrationTarget.Endpoint -> IntegrationCopy(request, target.endpointId)
                }
            }
        }
        return this
    }

    /** For a main forward that did not go through [forwardDefault] of this handler. */
    fun enqueueIntegrationCopiesIfAccepted(mainResponse: ResponseEntity<OcpiResponse<T>>) {
        val accepted =
                OcpiHttpResponse(mainResponse.statusCode.value(), emptyMap(), mainResponse.body).isOcpiSuccess()
        if (accepted) {
            enqueueIntegrationCopies()
        }
    }

    private fun enqueueIntegrationCopies() {
        // A copy must never change the answer of the main request, so nothing may escape here.
        val copies = try {
            integrationCopies.flatMap { it() }.also { integrationCopies.clear() }
        } catch (e: Exception) {
            logIntegrationCopyNotStored("any target", e)
            return
        }
        // Each target on its own: one that cannot be stored must not cost the others their copy.
        val stored = copies.mapNotNull { copy ->
            try {
                integrationCopyOutboxService.enqueue(copy, verificationStatus?.name)
            } catch (e: Exception) {
                logIntegrationCopyNotStored(copy.targetLabel(), e)
                null
            }
        }
        if (stored.isEmpty()) return
        // First attempt right away, off the request thread, and of these copies only: retries
        // of other copies belong to the scheduled worker, or every request to the node would
        // spend a thread on a party that is unreachable.
        coroutineScope.launch {
            try {
                integrationCopyOutboxService.dispatch(stored)
            } catch (e: Exception) {
                logger.error("[IntegrationCopyOutbox] Dispatch after enqueue failed: {}", e::class.simpleName)
            }
        }
    }

    private fun logIntegrationCopyNotStored(party: String, e: Exception) {
        logger.error(
            "INTEGRATION_COPY_ENQUEUE_FAILED — integration copy of {} {} to {} was not stored and will not be sent | error: {}",
            request.method, request.module, party, e::class.simpleName
        )
    }

    /**
     * Forward requests from module interfaces which require the modifying of a "response_url" (i.e.
     * commands, charging profiles).
     * @param responseUrl the original response_url as defined by the sender
     * @param modifyRequest callback which allows the request (OcpiRequestVariables) used by this
     * RequestHandler to be modified with the new response_url which will be sent to the receiver.
     */
    fun forwardAsync(
            responseUrl: String,
            modifyRequest: (newResponseUrl: String) -> OcpiRequestVariables
    ): OcpiResponseHandler<T> {
        logFullHeaders()
        assertSenderValid()

        val proxyPath = "/ocpi/sender/2.2.1/${request.module.id}/${request.urlPath}"
        val rewriteFields = mapOf("$['body']['response_url']" to responseUrl)

        var forwardUrl: String? = null
        val response: OcpiHttpResponse<T> =
                try {
                    when (routingService.getReceiverType(request.headers.receiver)) {
                        Receiver.LOCAL -> {
                            assertWhitelisted()
                            assertValidSignature()

                            // save the original resource (response_url), returning a uid pointing to
                            // its location
                            val resourceID =
                                    routingService.setProxyResource(
                                            responseUrl,
                                            request.headers.receiver,
                                            request.headers.sender
                                    )
                            // use the callback to modify the original request with the new response_url
                            val modifiedRequest =
                                    modifyRequest(
                                            urlJoin(
                                                    properties.url,
                                                    properties.apiPrefix,
                                                    properties.apiPrefixPublic,
                                                    proxyPath,
                                                    resourceID
                                            )
                                    )
                            // use the notary to securely modify the request signature
                            modifiedRequest.headers.signature =
                                    rewriteAndSign(modifiedRequest.toSignedValues(), rewriteFields)
                            // send the request with the modified body
                            val (url, headers) = routingService.prepareLocalPlatformRequest(request)
                            forwardUrl = url
                            val statusName = this.verificationStatus?.name
                            val localHeaders =
                                    headers.copy(
                                            verificationStatus =
                                                    if (statusName == null) headers.verificationStatus
                                                    else statusName
                                    )

                            asyncTaskService.forwardOcpiRequestToLinkedServices(this)
                            httpClientComponent.makeOcpiRequest(url, localHeaders, modifiedRequest)
                        }
                        Receiver.REMOTE -> {
                            assertValidSignature(false)

                            val (url, headers, body) =
                                    routingService.prepareRemotePlatformRequest(request) {
                                        // create a uid that will point to the original response_url
                                        val proxyUID = generateUUIDv4Token()
                                        // use the callback to modify the original request with the new
                                        // response_url
                                        val modifiedRequest =
                                                modifyRequest(urlJoin(it, proxyPath, proxyUID))
                                        // use the notary to securely modify the request signature
                                        modifiedRequest.headers.signature =
                                                rewriteAndSign(
                                                        modifiedRequest.toSignedValues(),
                                                        rewriteFields
                                                )
                                        // add the proxy uid and resource to the outgoing body (read by
                                        // the recipient's OCN node)
                                        modifiedRequest.copy(
                                                proxyUID = proxyUID,
                                                proxyResource = responseUrl
                                        )
                                    }
                            forwardUrl = url

                            asyncTaskService.forwardOcpiRequestToLinkedServices(this)
                            httpClientComponent.postOcnMessage(url, headers, body)
                        }
                    }
                } catch (e: Exception) {
                    logger.error(
                            "Forward result: ERROR - Failed to forward async request to ${request.headers.receiver.country} ${request.headers.receiver.id} | url: $forwardUrl | module: ${request.module} | method: ${request.method} | error: ${e.message}"
                    )
                    throw e
                }

        publishRequestBodyEvent(response)
        return responseHandlerBuilder.build(
                request,
                response,
                requestVerificationStatus = verificationStatus
        )
    }

    /**
     * Forwards a message received over the network (containing an "OCN-Signature" from the sending
     * node)
     * @param sendingNodeSignature the OCN-Signature header received from the sending node
     */
    fun forwardFromOcn(sendingNodeSignature: String): OcpiResponseHandler<T> {
        logFullHeaders()
        validateOcnMessage(sendingNodeSignature)
        return forwardDefault(fromLocalPlatform = false)
    }

    /**
     * Forwards a message to another recipient (i.e. a Service with the appropriate permissions).
     * @param newRecipient country_code and party_id of the Service
     */
    fun forwardAgain(newRecipient: BasicRole): OcpiResponseHandler<T> {
        val modifiedRequest = request.copy(headers = request.headers.copy(receiver = newRecipient))
        val rewriteFields =
                mapOf(
                        "$['headers']['ocpi-to-country-code']" to request.headers.receiver.country,
                        "$['headers']['ocpi-to-party-id']" to request.headers.receiver.id
                )

        modifiedRequest.headers.signature =
                rewriteAndSign(modifiedRequest.toSignedValues(), rewriteFields)

        val response: OcpiHttpResponse<T> =
                when (routingService.getReceiverType(newRecipient)) {
                    Receiver.LOCAL -> {
                        val (url, headers) =
                                routingService.prepareLocalPlatformRequest(modifiedRequest)
                        val statusName = this.verificationStatus?.name
                        val localHeaders =
                                headers.copy(
                                        verificationStatus =
                                                if (statusName == null) headers.verificationStatus
                                                else statusName
                                )
                        httpClientComponent.makeOcpiRequest(url, localHeaders, modifiedRequest)
                    }
                    Receiver.REMOTE -> {
                        val (url, headers, body) =
                                routingService.prepareRemotePlatformRequest(modifiedRequest)
                        httpClientComponent.postOcnMessage(url, headers, body)
                    }
                }

        return responseHandlerBuilder.build(modifiedRequest, response)
    }

    private fun publishRequestBodyEvent(response: OcpiHttpResponse<T>) {
        try {
            val body = request.body ?: return
            publishObjectEvents(body, response, OcpiObjectEventPhase.REQUEST_BODY)
        } catch (e: Exception) {
            logger.warn("Failed to publish request body OcpiObjectEvent: ${e.message}")
        }
    }

    private fun publishObjectEvents(
            payload: Any,
            response: OcpiHttpResponse<T>,
            phase: OcpiObjectEventPhase
    ) {
        objectEventPayloads(payload).forEach { (index, item) ->
            eventPublisher.publishEvent(
                    OcpiObjectEvent(
                            phase = phase,
                            module = request.module,
                            interfaceRole = request.interfaceRole,
                            method = request.method,
                            urlPath = request.urlPath,
                            customModuleId = request.customModuleId,
                            queryParams = request.queryParams ?: emptyMap(),
                            payload = item,
                            payloadIndex = index,
                            fromPartyId = request.headers.sender.id,
                            fromCountryCode = request.headers.sender.country,
                            toPartyId = request.headers.receiver.id,
                            toCountryCode = request.headers.receiver.country,
                            headers = request.headers.toPluginEventHeaders(),
                            responseStatusCode = response.statusCode,
                            ocpiStatusCode = response.body?.statusCode
                    )
            )
        }
    }

    private fun objectEventPayloads(payload: Any): List<Pair<Int?, Any>> =
            when (payload) {
                is Array<*> -> payload.mapIndexedNotNull { index, item -> item?.let { index to it } }
                is Iterable<*> ->
                        payload.mapIndexedNotNull { index, item -> item?.let { index to it } }
                else -> listOf(null to payload)
            }

    /** Log full headers of the received request when logFullHeaders is enabled. */
    private fun logFullHeaders() {
        if (properties.logFullHeaders) {
            logger.info(
                    "Full headers on received request | method: ${request.method} | module: ${request.module} | interfaceRole: ${request.interfaceRole} | urlPath: ${request.urlPath} | headers: ${request.headers.toMap().withMaskedAuthorization()}"
            )
        }
    }

    /** Assert the sender is allowed to send OCPI requests to this OCN Node. */
    private fun assertSenderValid() {
        routingService.checkSenderKnown(request.headers.authorization, request.headers.sender)
        hubClientInfoService.renewClientConnection(request.headers.sender)
    }

    /**
     * Wrapper around RoutingService.checkSenderWhitelisted (asserts sender is allowed to send
     * messages to receiver)
     */
    private fun assertWhitelisted() {
        routingService.checkSenderWhitelisted(
                sender = request.headers.sender,
                receiver = request.headers.receiver,
                moduleID = request.resolveModuleId()
        )
    }

    /**
     * Wrapper around OcpiMessageHandler.validateOcnSignature (asserts signature is valid)
     * @param knownReceiver set to true if the request is to a local platform - this will also check
     * if the receiver platform requires a signature too.
     */
    private fun assertValidSignature(knownReceiver: Boolean = true) {
        val receiver =
                if (knownReceiver) {
                    request.headers.receiver
                } else {
                    null
                }
        validateOcnSignature(
                signature = request.headers.signature,
                signedValues = request.toSignedValues(),
                signer = request.headers.sender,
                receiver = receiver
        )
    }

    /**
     * Asserts the sender exists in the Registry and is connected to the OCN Node which has sent the
     * request. Asserts the receiver is connected to this OCN Node.
     */
    private fun validateOcnMessage(
        signature: String,
        requireLocalReceiver: Boolean = true
    ): OcpiRequestHandler<T> {
        if (!registryService.isRoleKnown(request.headers.sender, belongsToMe = false)) {
            throw OcpiHubUnknownReceiverException(
                    "Sending party not registered on Open Charging Network",
                    HttpStatus.OK,
                    OcpiStatus.HUB_UNKNOWN_RECEIVER
            )
        }

        if (requireLocalReceiver && !routingService.isRoleKnown(request.headers.receiver)) {
            throw OcpiHubUnknownReceiverException(
                    "Recipient unknown to OCN Node entered in Registry",
                    HttpStatus.OK,
                    OcpiStatus.HUB_UNKNOWN_RECEIVER
            )
        }

        val requestString = httpClientComponent.mapper.writeValueAsString(request)
        walletService.verify(requestString, signature, request.headers.sender)
        return this
    }
}
