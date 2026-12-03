package no.nav.helse.flex.arbeidssokerperiode

import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import mockwebserver3.MockResponse
import no.nav.helse.flex.FNR
import no.nav.helse.flex.FellesTestOppsett
import no.nav.helse.flex.VEDTAKSPERIODE_ID
import no.nav.helse.flex.arbeidssokerregister.ArbeidssokerperiodeResponse
import no.nav.helse.flex.arbeidssokerregister.BrukerResponse
import no.nav.helse.flex.arbeidssokerregister.KafkaKeyGeneratorResponse
import no.nav.helse.flex.arbeidssokerregister.MetadataResponse
import no.nav.helse.flex.lagSoknad
import no.nav.helse.flex.serialisertTilString
import no.nav.paw.arbeidssokerregisteret.api.v1.Bruker
import no.nav.paw.arbeidssokerregisteret.api.v1.BrukerType
import no.nav.paw.arbeidssokerregisteret.api.v1.Metadata
import no.nav.paw.arbeidssokerregisteret.api.v1.Periode
import org.awaitility.Awaitility
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class ArbeidssokerperiodeLockIntegrationTest : FellesTestOppsett() {
    @BeforeEach
    @AfterEach
    fun setUp() {
        slettFraDatabase()
    }

    @Autowired
    lateinit var transactionTemplate: TransactionTemplate

    private val arbeidssokerregisterperiodeId = UUID.randomUUID().toString()
    private val avsluttetTidspunkt = Instant.parse("2025-02-01T00:00:00Z")

    @Test
    fun `Avsluttet periode fra arbeidssøkerregisteret venter på lås for samme fnr`() {
        val arbeidssokerperiode = lagreArbeidssokerperiode()

        val avsluttPeriode =
            transactionTemplate.execute {
                // Låser på fnr holder den til transaksjonen commites.
                arbeidssokerperiodeRepository.lockForFnr(FNR)

                // Behandler avsluttet periode i en annen tråd. Den skal blokkeres av låsen.
                val avsluttPeriode =
                    CompletableFuture.runAsync {
                        arbeidssokerperiodeService.behandlePeriode(lagKafkaPeriode(erAvsluttet = true))
                    }

                verifiserAtIkkeFullfort(avsluttPeriode)

                // Simulerer en samtidig skriving til samme periode mens låsen holdes. Behandlingen av avsluttet periode
                // må se denne når den slippes til, ellers overskrives den.
                arbeidssokerperiodeRepository.save(
                    arbeidssokerperiode.copy(sendtAvsluttet = Instant.now(), avsluttetAarsak = AvsluttetAarsak.BRUKER),
                )
                avsluttPeriode
            }!!

        // Transaksjonen er committet og låsen sluppet, så behandlingen kan fullføre.
        avsluttPeriode.get(5, TimeUnit.SECONDS)

        // Raden har både data fra Kafka-behandlingen og fra den samtidige skrivingen, så ingen oppdatering gikk tapt.
        arbeidssokerperiodeRepository.findAll().single().also {
            it.avsluttetMottatt.shouldNotBeNull()
            it.avsluttetTidspunkt shouldBe avsluttetTidspunkt
            it.sendtAvsluttet.shouldNotBeNull()
            it.avsluttetAarsak shouldBe AvsluttetAarsak.BRUKER
        }

        arbeidssokerperiodeStartStoppConsumer.waitForRecords(1)
    }

    @Test
    fun `Lås for et annet fnr blokkerer ikke behandling av periode`() {
        lagreArbeidssokerperiode()

        transactionTemplate.execute {
            // Tar låsen for et annet fnr og holder den mens behandlingen kjører.
            arbeidssokerperiodeRepository.lockForFnr("22222222222")

            // Behandlingen gjelder FNR og skal fullføre selv om låsen holdes. Timeout her betyr at låsen blokkerer feil fnr.
            CompletableFuture
                .runAsync { arbeidssokerperiodeService.behandlePeriode(lagKafkaPeriode(erAvsluttet = true)) }
                .get(5, TimeUnit.SECONDS)
        }

        // Perioden er behandlet og avslutningen er sendt videre.
        arbeidssokerperiodeRepository
            .findAll()
            .single()
            .avsluttetMottatt
            .shouldNotBeNull()

        arbeidssokerperiodeStartStoppConsumer.waitForRecords(1)
    }

    @Test
    fun `Avsluttet periode som kommer mens ny vedtaksperiode behandles finner den nye arbeidssøkerperioden`() {
        kafkaKeyGeneratorMockWebServer.enqueue(
            MockResponse.Builder().body(KafkaKeyGeneratorResponse(1000L).serialisertTilString()).build(),
        )
        // Forsinker svaret, slik at den avsluttede perioden kommer mens den nye vedtaksperioden behandles.
        arbeidssokerperiodeMockWebServer.enqueue(
            MockResponse
                .Builder()
                .body(lagArbeidssokerperiodeResponse().serialisertTilString())
                .headersDelay(2, TimeUnit.SECONDS)
                .build(),
        )

        // Starter behandling av ny vedtaksperiode i en annen tråd.
        val behandleSoknad = CompletableFuture.runAsync { sykepengesoknadService.behandleSoknad(lagSoknad()) }

        // Venter til begge kallene er mottatt, så vi vet at behandlingen er i gang men er låst av det forsinkede svaret.
        kafkaKeyGeneratorMockWebServer.takeRequest()
        arbeidssokerperiodeMockWebServer.takeRequest()

        // Avsluttet periode kommer mens vedtaksperioden fortsatt behandles og må vente på låsen for fnr.
        val avsluttPeriode =
            CompletableFuture.runAsync {
                arbeidssokerperiodeService.behandlePeriode(lagKafkaPeriode(erAvsluttet = true))
            }

        behandleSoknad.get(10, TimeUnit.SECONDS)
        avsluttPeriode.get(10, TimeUnit.SECONDS)

        // Det finnes én rad. Avslutningen fant den nye perioden etter at den var lagret, og oppdaterte den.
        arbeidssokerperiodeRepository.findAll().single().also {
            it.vedtaksperiodeId shouldBe VEDTAKSPERIODE_ID
            it.arbeidssokerregisterperiodeId shouldBe arbeidssokerregisterperiodeId
            it.avsluttetMottatt.shouldNotBeNull()
            it.avsluttetTidspunkt shouldBe avsluttetTidspunkt
        }

        paaVegneAvConsumer.waitForRecords(1)
        arbeidssokerperiodeStartStoppConsumer.waitForRecords(1)
    }

    private fun verifiserAtIkkeFullfort(future: CompletableFuture<Void>) {
        Awaitility
            .await()
            .during(Duration.ofSeconds(1))
            .atMost(Duration.ofSeconds(2))
            .until { !future.isDone }
    }

    private fun lagreArbeidssokerperiode(): Arbeidssokerperiode =
        arbeidssokerperiodeRepository.save(
            Arbeidssokerperiode(
                fnr = FNR,
                vedtaksperiodeId = VEDTAKSPERIODE_ID,
                vedtaksperiodeFom = LocalDate.of(2025, 1, 1),
                vedtaksperiodeTom = LocalDate.of(2025, 1, 31),
                opprettet = Instant.now(),
                kafkaRecordKey = 1000L,
                arbeidssokerregisterperiodeId = arbeidssokerregisterperiodeId,
                sendtPaaVegneAv = Instant.now(),
            ),
        )

    private fun lagArbeidssokerperiodeResponse(): List<ArbeidssokerperiodeResponse> =
        listOf(
            ArbeidssokerperiodeResponse(
                periodeId = arbeidssokerregisterperiodeId,
                startet =
                    MetadataResponse(
                        tidspunkt = Instant.parse("2025-01-01T00:00:00Z"),
                        utfoertAv = BrukerResponse(type = "SLUTTBRUKER", id = FNR),
                        kilde = "paw-arbeidssokerregisteret-api-inngang",
                        aarsak = "Test",
                        tidspunktFraKilde = null,
                    ),
                avsluttet = null,
            ),
        )

    private fun lagKafkaPeriode(erAvsluttet: Boolean): Periode =
        Periode(
            UUID.fromString(arbeidssokerregisterperiodeId),
            FNR,
            Metadata(
                Instant.parse("2025-01-01T00:00:00Z"),
                Bruker(BrukerType.SLUTTBRUKER, FNR, null),
                "paw-arbeidssokerregisteret-api-inngang",
                "Test",
                null,
            ),
            if (erAvsluttet) {
                Metadata(
                    avsluttetTidspunkt,
                    Bruker(BrukerType.SLUTTBRUKER, FNR, null),
                    "paw-arbeidssokerregisteret-api-utgang",
                    "Test",
                    null,
                )
            } else {
                null
            },
        )
}
