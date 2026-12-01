package no.nav.helse.flex.arbeidssokerregister

import io.kotest.matchers.shouldBe
import no.nav.helse.flex.FNR
import no.nav.helse.flex.serialisertTilString
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.HttpServerErrorException

class KafkaKeyGeneratorClientTest {
    @Test
    fun `Hent Kafka Record Key`() {
        val requestFactory = FakeClientHttpRequestFactory(responseBody = KafkaKeyGeneratorResponse(1000L).serialisertTilString())
        val client = KafkaKeyGeneratorClient(requestFactory.lagRestClient())

        client.hentKafkaKey(KafkaKeyGeneratorRequest(FNR))!!.key shouldBe 1000

        requestFactory.requests.single().also {
            it.method shouldBe HttpMethod.POST
            it.target shouldBe "/api/v1/record-key"
        }
    }

    @Test
    fun `Kaster HttpClientErrorException når ressurs ikke finnes`() {
        val client = KafkaKeyGeneratorClient(FakeClientHttpRequestFactory(status = HttpStatus.NOT_FOUND).lagRestClient())

        assertThrows<HttpClientErrorException> {
            client.hentKafkaKey(KafkaKeyGeneratorRequest(FNR))
        }
    }

    @Test
    fun `Kaster HttpServerErrorException ved server feil`() {
        val client = KafkaKeyGeneratorClient(FakeClientHttpRequestFactory(status = HttpStatus.INTERNAL_SERVER_ERROR).lagRestClient())

        assertThrows<HttpServerErrorException> {
            client.hentKafkaKey(KafkaKeyGeneratorRequest(FNR))
        }
    }
}
