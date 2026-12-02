package no.nav.helse.flex

import io.kotest.matchers.shouldBe
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.QueueDispatcher
import mockwebserver3.RecordedRequest
import no.nav.helse.flex.arbeidssokerperiode.ArbeidssokerperiodeRepository
import no.nav.helse.flex.arbeidssokerperiode.ArbeidssokerperiodeService
import no.nav.helse.flex.arbeidssokerregister.ARBEIDSSOKERPERIODE_BEKREFTELSE_TOPIC
import no.nav.helse.flex.arbeidssokerregister.ARBEIDSSOKERPERIODE_PAA_VEGNE_AV_TOPIC
import no.nav.helse.flex.arbeidssokerregister.ArbeidssokerperiodeBekreftelseProducer
import no.nav.helse.flex.arbeidssokerregister.ArbeidssokerperiodePaaVegneAvProducer
import no.nav.helse.flex.arbeidssokerregister.ArbeidssokerregisterClient
import no.nav.helse.flex.arbeidssokerregister.KafkaKeyGeneratorClient
import no.nav.helse.flex.kafka.KafkaConfig
import no.nav.helse.flex.kafka.KafkaErrorHandler
import no.nav.helse.flex.sykepengesoknad.ARBEIDSSOKERPERIODE_START_STOPP_TOPIC
import no.nav.helse.flex.sykepengesoknad.ArbeidssokerperiodeStartStoppProducer
import no.nav.helse.flex.sykepengesoknad.Periode
import no.nav.helse.flex.sykepengesoknad.PeriodebekreftelseRepository
import no.nav.helse.flex.sykepengesoknad.SykepengesoknadService
import no.nav.helse.flex.sykepengesoknad.kafka.SoknadsstatusDTO
import no.nav.helse.flex.sykepengesoknad.kafka.SoknadstypeDTO
import no.nav.helse.flex.sykepengesoknad.kafka.SykepengesoknadDTO
import no.nav.helse.flex.testdata.TESTDATA_RESET_TOPIC
import no.nav.paw.bekreftelse.melding.v1.Bekreftelse
import no.nav.paw.bekreftelse.paavegneav.v1.PaaVegneAv
import no.nav.security.mock.oauth2.MockOAuth2Server
import no.nav.security.token.support.spring.test.EnableMockOAuth2Server
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.producer.Producer
import org.awaitility.Awaitility
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.config.KafkaListenerEndpointRegistry
import org.testcontainers.kafka.KafkaContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.*
import kotlin.math.abs

const val FNR = "11111111111"
const val VEDTAKSPERIODE_ID = "52198b00-c980-4a68-832f-42b2c21316a2"

@SpringBootTest(classes = [Application::class])
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE, printOnlyOnFailure = false)
@AutoConfigureMetrics
@AutoConfigureTracing
@EnableMockOAuth2Server
abstract class FellesTestOppsett {
    @Autowired
    lateinit var kafkaKeyGeneratorClient: KafkaKeyGeneratorClient

    @Autowired
    lateinit var arbeidssokerregisterClient: ArbeidssokerregisterClient

    @Autowired
    lateinit var arbeidssokerperiodeStartStoppConsumer: Consumer<String, String>

    @Autowired
    lateinit var testdataResetConsumer: Consumer<String, String>

    @Autowired
    lateinit var bekreftelseConsumer: Consumer<Long, Bekreftelse>

    @Autowired
    lateinit var paaVegneAvConsumer: Consumer<Long, PaaVegneAv>

    @Autowired
    lateinit var kafkaProducer: Producer<String, String>

    @Autowired
    lateinit var avroKafkaProducer: Producer<Long, no.nav.paw.arbeidssokerregisteret.api.v1.Periode>

    @Autowired
    lateinit var kafkaConfig: KafkaConfig

    @Autowired
    lateinit var kafkaErrorHandler: KafkaErrorHandler

    @Autowired
    lateinit var kafkaListenerEndpointRegistry: KafkaListenerEndpointRegistry

    @Autowired
    lateinit var arbeidssokerperiodeStartStoppProducer: ArbeidssokerperiodeStartStoppProducer

    @Autowired
    lateinit var bekreftelseProducer: ArbeidssokerperiodeBekreftelseProducer

    @Autowired
    lateinit var paaVegneAvProducer: ArbeidssokerperiodePaaVegneAvProducer

    @Autowired
    lateinit var arbeidssokerperiodeRepository: ArbeidssokerperiodeRepository

    @Autowired
    lateinit var periodebekreftelseRepository: PeriodebekreftelseRepository

    @Autowired
    lateinit var arbeidssokerperiodeService: ArbeidssokerperiodeService

    @Autowired
    lateinit var sykepengesoknadService: SykepengesoknadService

    @Autowired
    lateinit var server: MockOAuth2Server

    @Autowired
    lateinit var jdbcTemplate: JdbcTemplate

    @BeforeAll
    fun subscribeToTopics() {
        bekreftelseConsumer.subscribeToTopics(ARBEIDSSOKERPERIODE_BEKREFTELSE_TOPIC)
        paaVegneAvConsumer.subscribeToTopics(ARBEIDSSOKERPERIODE_PAA_VEGNE_AV_TOPIC)
        testdataResetConsumer.subscribeToTopics(TESTDATA_RESET_TOPIC)
        arbeidssokerperiodeStartStoppConsumer.subscribeToTopics(ARBEIDSSOKERPERIODE_START_STOPP_TOPIC)
    }

    @BeforeAll
    @AfterAll
    fun slettFraDatabase() {
        periodebekreftelseRepository.deleteAll()
        arbeidssokerperiodeRepository.deleteAll()
    }

    companion object {
        init {
            PostgreSQLContainer18().apply {
                withCommand("postgres", "-c", "wal_level=logical")
                start()
                System.setProperty("spring.datasource.url", "$jdbcUrl&reWriteBatchedInserts=true")
                System.setProperty("spring.datasource.username", username)
                System.setProperty("spring.datasource.password", password)
            }

            KafkaContainer(DockerImageName.parse("apache/kafka-native:4.4.0")).apply {
                start()
                System.setProperty("KAFKA_BROKERS", bootstrapServers)
            }
        }

        val kafkaKeyGeneratorMockWebServer =
            MockWebServer().apply {
                start()
                System.setProperty("KAFKA_KEY_GENERATOR_URL", "http://localhost:$port")
                dispatcher = KafkaKeyGeneratorMockDispatcher
            }

        val arbeidssokerperiodeMockWebServer =
            MockWebServer().apply {
                start()
                System.setProperty("ARBEIDSSOEKERREGISTERET_API_URL", "http://localhost:$port")
                dispatcher = ArbeidssokerperiodeMockDispatcher
            }
    }

    private fun <K, V> Consumer<K, V>.subscribeToTopics(vararg topics: String) {
        if (this.subscription().isEmpty()) {
            this.subscribe(listOf(*topics))
        }
    }

    fun <K, V> Consumer<K, V>.waitForRecords(
        waitForNumberOfRecords: Int,
        duration: Duration = Duration.ofSeconds(1),
    ): List<ConsumerRecord<K, V>> {
        val fetchedRecords = mutableListOf<ConsumerRecord<K, V>>()
        if (waitForNumberOfRecords == 0) {
            Awaitility.await().during(duration)
        } else {
            Awaitility.await().atMost(duration)
        }.until {
            fetchedRecords.addAll(this.fetchRecords())
            fetchedRecords.size == waitForNumberOfRecords
        }
        return fetchedRecords
    }

    fun <K, V> Consumer<K, V>.fetchRecords(duration: Duration = Duration.ofMillis(500)): List<ConsumerRecord<K, V>> =
        this
            .poll(duration)
            .also {
                this.commitSync()
            }.iterator()
            .asSequence()
            .toList()
}

private class PostgreSQLContainer18 : PostgreSQLContainer("postgres:18-alpine")

private fun withContentTypeApplicationJson(createMockResponse: () -> MockResponse): MockResponse =
    createMockResponse().newBuilder().addHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE).build()

object KafkaKeyGeneratorMockDispatcher : QueueDispatcher() {
    override fun dispatch(request: RecordedRequest): MockResponse {
        if (responseQueue.peek() != null) {
            return withContentTypeApplicationJson { responseQueue.take() }
        }

        return MockResponse.Builder().code(404).build()
    }
}

object ArbeidssokerperiodeMockDispatcher : QueueDispatcher() {
    override fun dispatch(request: RecordedRequest): MockResponse {
        if (responseQueue.peek() != null) {
            return withContentTypeApplicationJson { responseQueue.take() }
        }

        return MockResponse.Builder().code(404).build()
    }
}

fun lagSoknad(
    status: SoknadsstatusDTO = SoknadsstatusDTO.FREMTIDIG,
    fortsattArbeidssoker: Boolean? = null,
    inntektUnderveis: Boolean? = null,
    soknadFomTom: Periode = Periode(fom = LocalDate.of(2025, 1, 1), tom = LocalDate.of(2025, 1, 14)),
    periodeFomTom: Periode = Periode(fom = LocalDate.of(2025, 1, 1), tom = LocalDate.of(2025, 1, 31)),
): SykepengesoknadDTO =
    SykepengesoknadDTO(
        fnr = FNR,
        id = UUID.randomUUID().toString(),
        type = SoknadstypeDTO.FRISKMELDT_TIL_ARBEIDSFORMIDLING,
        status = status,
        fom = soknadFomTom.fom,
        tom = soknadFomTom.tom,
        friskTilArbeidVedtakPeriode =
            periodeFomTom.serialisertTilString(),
        friskTilArbeidVedtakId = VEDTAKSPERIODE_ID,
        fortsattArbeidssoker = fortsattArbeidssoker,
        inntektUnderveis = inntektUnderveis,
    )

infix fun Instant.`should be within seconds of`(pair: Pair<Int, Instant>) = this.shouldBeWithinSecondsOf(pair.first to pair.second)

infix fun Instant.shouldBeWithinSecondsOf(pair: Pair<Int, Instant>) {
    val (seconds, other) = pair
    val difference = abs(this.epochSecond - other.epochSecond)
    (difference <= seconds) shouldBe true
}
