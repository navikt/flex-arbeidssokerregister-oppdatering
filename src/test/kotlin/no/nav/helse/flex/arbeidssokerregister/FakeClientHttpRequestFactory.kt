package no.nav.helse.flex.arbeidssokerregister

import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.client.ClientHttpRequest
import org.springframework.http.client.ClientHttpRequestFactory
import org.springframework.http.client.ClientHttpResponse
import org.springframework.web.client.RestClient
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URI

/**
 * In-memory HTTP transport for client unit tests. A real [RestClient] keeps JSON conversion and status handling,
 * but no request leaves the JVM.
 */
class FakeClientHttpRequestFactory(
    private val status: HttpStatusCode = HttpStatus.OK,
    private val responseBody: String = "",
    private val contentType: MediaType = MediaType.APPLICATION_JSON,
) : ClientHttpRequestFactory {
    private val mottatteRequests = mutableListOf<MottattRequest>()

    val requests: List<MottattRequest>
        get() = mottatteRequests.toList()

    fun lagRestClient(): RestClient =
        RestClient
            .builder()
            .baseUrl("http://localhost")
            .requestFactory(this)
            .build()

    override fun createRequest(
        uri: URI,
        httpMethod: HttpMethod,
    ): ClientHttpRequest = FakeClientHttpRequest(uri, httpMethod)

    data class MottattRequest(
        val method: HttpMethod,
        val uri: URI,
        val headers: HttpHeaders,
        val body: String,
    ) {
        val target: String
            get() = if (uri.rawQuery == null) uri.rawPath else "${uri.rawPath}?${uri.rawQuery}"
    }

    private inner class FakeClientHttpRequest(
        private val uri: URI,
        private val method: HttpMethod,
    ) : ClientHttpRequest {
        private val headers = HttpHeaders()
        private val requestBody = ByteArrayOutputStream()
        private val attributes = mutableMapOf<String, Any>()

        override fun getMethod(): HttpMethod = method

        override fun getURI(): URI = uri

        override fun getHeaders(): HttpHeaders = headers

        override fun getAttributes(): MutableMap<String, Any> = attributes

        override fun getBody(): OutputStream = requestBody

        override fun execute(): ClientHttpResponse {
            mottatteRequests.add(
                MottattRequest(method, uri, HttpHeaders.readOnlyHttpHeaders(headers), requestBody.toString(Charsets.UTF_8)),
            )
            return FakeClientHttpResponse()
        }
    }

    private inner class FakeClientHttpResponse : ClientHttpResponse {
        private val headers = HttpHeaders().apply { contentType = this@FakeClientHttpRequestFactory.contentType }

        override fun getStatusCode(): HttpStatusCode = status

        override fun getStatusText(): String = (status as? HttpStatus)?.reasonPhrase ?: ""

        override fun getHeaders(): HttpHeaders = headers

        override fun getBody(): InputStream = ByteArrayInputStream(responseBody.toByteArray(Charsets.UTF_8))

        override fun close() {}
    }
}
