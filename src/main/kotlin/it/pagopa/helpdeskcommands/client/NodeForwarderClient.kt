package it.pagopa.helpdeskcommands.client

import com.fasterxml.jackson.databind.ObjectMapper
import it.pagopa.ecommerce.commons.client.NodeForwarderClient as CommonsNodeForwarderClient
import it.pagopa.ecommerce.commons.client.NodeForwarderClient.NodeForwarderResponse
import it.pagopa.ecommerce.commons.exceptions.NodeForwarderClientException as CommonsNodeForwarderClientException
import it.pagopa.ecommerce.commons.mdcutilities.LogTracingUtils
import it.pagopa.helpdeskcommands.exceptions.NodeForwarderClientException
import it.pagopa.helpdeskcommands.utils.ErrorResponseUtils
import java.io.IOException
import java.net.URI
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.web.reactive.function.client.WebClientResponseException
import reactor.core.publisher.Mono

/** Adapts the commons Node Forwarder client to Helpdesk's error and tracing contract. */
class NodeForwarderClient<T, R>(private val delegate: CommonsNodeForwarderClient<T, R>) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val errorMapper = ObjectMapper()

    fun proxyRequest(
        request: T,
        proxyTo: URI,
        requestId: String?,
        responseClass: Class<R>
    ): Mono<NodeForwarderResponse<R>> {
        return delegate
            .proxyRequest(request, proxyTo, requestId, responseClass)
            .doOnSuccess {
                LogTracingUtils.loggerTracingUtils()
                    .dependency("node_forwarder")
                    .details(
                        mapOf(
                            "path" to proxyTo.path,
                            "host_name" to proxyTo.host,
                            "port" to (if (proxyTo.port == -1) 443 else proxyTo.port).toString(),
                            "request_id" to requestId.toString()
                        )
                    )
                    .success()
                    .logInfo(logger, "Sent request to node forwarder")
            }
            .onErrorMap(CommonsNodeForwarderClientException::class.java) { it.cause ?: it }
            .doOnError(WebClientResponseException::class.java) {
                LogTracingUtils.loggerTracingUtils()
                    .dependency("node_forwarder")
                    .details(
                        mapOf(
                            "response_code" to it.statusCode.value().toString(),
                            "response_body" to it.responseBodyAsString
                        )
                    )
                    .failure()
                    .logError(logger, it, "Error communicating with Node forwarder")
            }
            .onErrorMap { error -> exceptionToNodeForwarderClientException(error) }
    }

    /**
     * Map exceptions to NodeForwarderClientException with appropriate logging
     *
     * @param err the Throwable to map
     * @return a NodeForwarderClientException with detailed error information
     */
    private fun exceptionToNodeForwarderClientException(
        err: Throwable
    ): NodeForwarderClientException {
        if (err is WebClientResponseException) {
            try {
                var responseErrors = ErrorResponseUtils.parseResponseErrors(err, errorMapper)
                if (responseErrors.isEmpty()) responseErrors = listOf(err.responseBodyAsString)
                return mapNodeForwarderException(err.statusCode, responseErrors)
            } catch (ex: IOException) {
                return NodeForwarderClientException(
                    description =
                        "Invalid error response from forwarder with status code ${err.statusCode}",
                    httpStatusCode = HttpStatus.BAD_GATEWAY,
                    errors = emptyList()
                )
            }
        }
        return NodeForwarderClientException(
            description = "Unexpected error while invoking proxyRequest: ${err.message}",
            httpStatusCode = HttpStatus.INTERNAL_SERVER_ERROR,
            errors = emptyList()
        )
    }

    /**
     * Map HTTP status codes to NodeForwarderClientException with appropriate descriptions
     *
     * @param statusCode the HTTP status code returned by the Node Forwarder
     * @param errors the list of error messages
     * @return a NodeForwarderClientException with the mapped error details
     */
    private fun mapNodeForwarderException(
        statusCode: HttpStatusCode,
        errors: List<String>
    ): NodeForwarderClientException =
        when (statusCode) {
            HttpStatus.BAD_REQUEST ->
                NodeForwarderClientException(
                    description = "Bad request to Node Forwarder",
                    httpStatusCode = HttpStatus.INTERNAL_SERVER_ERROR,
                    errors = errors
                )
            HttpStatus.UNAUTHORIZED ->
                NodeForwarderClientException(
                    description = "Misconfigured Node Forwarder API key",
                    httpStatusCode = HttpStatus.INTERNAL_SERVER_ERROR,
                    errors = errors
                )
            HttpStatus.INTERNAL_SERVER_ERROR ->
                NodeForwarderClientException(
                    description = "Node Forwarder internal server error",
                    httpStatusCode = HttpStatus.BAD_GATEWAY,
                    errors = errors
                )
            HttpStatus.NOT_FOUND ->
                NodeForwarderClientException(
                    description = "Node Forwarder resource not found",
                    httpStatusCode = HttpStatus.BAD_GATEWAY,
                    errors = errors
                )
            else ->
                NodeForwarderClientException(
                    description = "Node Forwarder server error: $statusCode",
                    httpStatusCode = HttpStatus.BAD_GATEWAY,
                    errors = errors
                )
        }
}
