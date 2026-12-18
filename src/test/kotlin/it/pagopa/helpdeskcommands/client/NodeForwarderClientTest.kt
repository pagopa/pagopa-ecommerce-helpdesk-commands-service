package it.pagopa.helpdeskcommands.client

import com.fasterxml.jackson.databind.ObjectMapper
import it.pagopa.ecommerce.commons.client.NodeForwarderClient as CommonsNodeForwarderClient
import it.pagopa.generated.ecommerce.redirect.v1.dto.RefundOutcomeDto
import it.pagopa.generated.ecommerce.redirect.v1.dto.RefundRequestDto
import it.pagopa.generated.ecommerce.redirect.v1.dto.RefundResponseDto
import it.pagopa.helpdeskcommands.exceptions.NodeForwarderClientException
import java.net.URI
import java.time.Duration
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.http.HttpStatus
import reactor.test.StepVerifier

class NodeForwarderClientTest {
    private val server = MockWebServer()
    private lateinit var client: NodeForwarderClient<RefundRequestDto, RefundResponseDto>

    @BeforeEach
    fun setUp() {
        server.start()
        client =
            NodeForwarderClient(
                CommonsNodeForwarderClient("apiKey", server.url("/api/v1").toString(), 1000, 1000)
            )
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    @ParameterizedTest
    @CsvSource("https://psp.example.test, 443", "https://psp.example.test:8443, 8443")
    fun `should forward Redirect refund using commons`(destination: String, expectedPort: String) {
        server.enqueue(
            MockResponse()
                .addHeader("X-Request-Id", "response-id")
                .setBody("""{"idTransaction":"transaction-id","outcome":"OK"}""")
        )

        StepVerifier.create(refund("$destination/refunds"))
            .assertNext {
                assertEquals("transaction-id", it.body().idTransaction)
                assertEquals(RefundOutcomeDto.OK, it.body().outcome)
                assertEquals("response-id", it.requestId().orElseThrow())
            }
            .expectComplete()
            .verify(Duration.ofSeconds(5))

        val request = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
        assertEquals("POST", request.method)
        assertEquals("/api/v1/forward", request.path)
        assertEquals("request-id", request.getHeader("X-Request-Id"))
        assertEquals("psp.example.test", request.getHeader("X-Host-Url"))
        assertEquals(expectedPort, request.getHeader("X-Host-Port"))
        assertEquals("/refunds", request.getHeader("X-Host-Path"))
        assertEquals("apiKey", request.getHeader("Ocp-Apim-Subscription-Key"))
        val mapper = ObjectMapper()
        assertEquals(
            mapper.readTree(
                """{"idTransaction":"transaction-id","idPSPTransaction":"psp-transaction-id","action":"refund"}"""
            ),
            mapper.readTree(request.body.readUtf8())
        )
    }

    @ParameterizedTest
    @CsvSource(
        "400, 500, Bad request to Node Forwarder, true",
        "401, 500, Misconfigured Node Forwarder API key, false",
        "404, 502, Node Forwarder resource not found, false",
        "500, 502, Node Forwarder internal server error, true",
        "503, 502, Node Forwarder server error: 503 SERVICE_UNAVAILABLE, false"
    )
    fun `should preserve Helpdesk HTTP errors`(
        upstreamStatus: Int,
        expectedStatus: Int,
        expectedTitle: String,
        structuredErrors: Boolean
    ) {
        val body = """{"errors":[{"code":"ERROR_CODE","description":"Error description"}]}"""
        server.enqueue(MockResponse().setResponseCode(upstreamStatus).setBody(body))

        StepVerifier.create(refund())
            .expectErrorSatisfies {
                val error = (it as NodeForwarderClientException).toRestException()
                assertEquals(expectedStatus, error.httpStatus.value())
                assertEquals("Forwarder Invocation exception - $expectedTitle", error.title)
                assertEquals(
                    if (structuredErrors) "[ERROR_CODE] Error description" else body,
                    error.description
                )
            }
            .verify(Duration.ofSeconds(5))
    }

    @Test
    fun `should accept a response without a request id header`() {
        server.enqueue(
            MockResponse().setBody("""{"idTransaction":"transaction-id","outcome":"OK"}""")
        )

        StepVerifier.create(refund())
            .assertNext { assertTrue(it.requestId().isEmpty) }
            .expectComplete()
            .verify(Duration.ofSeconds(5))
    }

    @Test
    fun `should return bad gateway when a structured error body is invalid`() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("invalid error body"))

        StepVerifier.create(refund())
            .expectErrorSatisfies {
                val error = it as NodeForwarderClientException
                assertEquals(HttpStatus.BAD_GATEWAY, error.httpStatusCode)
                assertEquals(
                    "Invalid error response from forwarder with status code 400 BAD_REQUEST",
                    error.description
                )
                assertEquals("Not available", error.toRestException().description)
            }
            .verify(Duration.ofSeconds(5))
    }

    @Test
    fun `should map an invalid Redirect refund response to internal server error`() {
        server.enqueue(MockResponse().setBody("""{"unexpectedField":"value"}"""))

        StepVerifier.create(refund())
            .expectErrorSatisfies {
                val error = it as NodeForwarderClientException
                assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, error.httpStatusCode)
                assertTrue(
                    error.description.startsWith("Unexpected error while invoking proxyRequest")
                )
                assertEquals("Not available", error.toRestException().description)
            }
            .verify(Duration.ofSeconds(5))
    }

    private fun refund(destination: String = "https://psp.example.test/refunds") =
        client.proxyRequest(
            RefundRequestDto()
                .idTransaction("transaction-id")
                .idPSPTransaction("psp-transaction-id")
                .action("refund"),
            URI.create(destination),
            "request-id",
            RefundResponseDto::class.java
        )
}
