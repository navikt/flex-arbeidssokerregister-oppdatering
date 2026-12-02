package no.nav.helse.flex.arbeidssokerperiode

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import no.nav.helse.flex.FNR
import no.nav.helse.flex.FellesTestOppsett
import no.nav.helse.flex.`should be within seconds of`
import no.nav.helse.flex.sykepengesoknad.ARBEIDSSOKERPERIODE_START_STOPP_TOPIC
import no.nav.helse.flex.sykepengesoknad.SOKNAD_DEAKTIVERES_ETTER_MAANEDER
import no.nav.helse.flex.sykepengesoknad.StartStop
import no.nav.helse.flex.sykepengesoknad.asProducerRecordKey
import no.nav.helse.flex.sykepengesoknad.beregnGraceMS
import no.nav.helse.flex.sykepengesoknad.tilArbeidssokerperiodeStartStoppMelding
import no.nav.helse.flex.sykepengesoknad.toInstantAtStartOfDay
import no.nav.paw.arbeidssokerregisteret.api.v1.Bruker
import no.nav.paw.arbeidssokerregisteret.api.v1.BrukerType
import no.nav.paw.arbeidssokerregisteret.api.v1.Metadata
import no.nav.paw.arbeidssokerregisteret.api.v1.Periode
import no.nav.paw.bekreftelse.paavegneav.v1.vo.Start
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AlterConfigOp
import org.apache.kafka.clients.admin.ConfigEntry
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.config.ConfigResource
import org.apache.kafka.common.config.TopicConfig
import org.apache.kafka.common.errors.RecordTooLargeException
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Instant
import java.time.LocalDate
import java.util.*
import java.util.concurrent.ExecutionException

class ArbeidssokerperiodeServiceIntegrationTest : FellesTestOppsett() {
    @BeforeEach
    fun setup() {
        arbeidssokerperiodeRepository.deleteAll()
    }

    private val startetTidspunkt = LocalDate.of(2025, 1, 2).toInstantAtStartOfDay()
    private val avsluttetTidspunkt = LocalDate.of(2025, 1, 31).toInstantAtStartOfDay()
    private val vedtaksperiodeId = UUID.randomUUID().toString()
    private val arbeidssokerregisterperiodeId = UUID.randomUUID().toString()
    private val vedtaksperiodeFom = LocalDate.now().minusMonths(1)
    private val vedtaksperiodeTom = LocalDate.now().plusMonths(2)
    private val kafkaRecordKey = -3771L

    @ParameterizedTest
    @EnumSource(StartStop::class)
    fun `Ruller tilbake databaseendring når StartStoppMelding avvises av Kafka`(operation: StartStop) {
        val arbeidssokerperiode =
            when (operation) {
                StartStop.START -> lagreAvsluttetArbeidssokerperiode()
                StartStop.STOPP -> lagreArbeidssokerperiode()
            }
        val opprinneligArbeidssokerperiode = hentArbeidssokerperiode(arbeidssokerperiode.id!!)
        val periodeId =
            when (operation) {
                StartStop.START -> UUID.randomUUID().toString()
                StartStop.STOPP -> arbeidssokerregisterperiodeId
            }

        // Sikrer at vi kan teste rollback av databaseendringer ved å tvinge frem en exception.
        medAvvistStartStoppMelding {
            assertThrows<KafkaException> {
                arbeidssokerperiodeService.behandlePeriode(
                    lagKafkaPeriode(periodeId, erAvsluttet = operation == StartStop.STOPP),
                )
            }.cause.shouldBeInstanceOf<ExecutionException>().cause.shouldBeInstanceOf<RecordTooLargeException>()
        }

        hentArbeidssokerperiode(arbeidssokerperiode.id) shouldBe opprinneligArbeidssokerperiode
        arbeidssokerperiodeStartStoppConsumer.waitForRecords(0)

        // PaaVegneAvMelding sendes før StartStoppMelding kan feile.
        if (operation == StartStop.START) {
            verifiserPaaVegneAvStartMelding(periodeId)
        }
    }

    @Nested
    inner class AvsluttetArbeidssokerregisterPeriode {
        @Test
        fun `Avslutter arbeidssøkerperiode med samme periode`() {
            lagreArbeidssokerperiode()

            behandleAvsluttetPeriode(arbeidssokerregisterperiodeId)

            hentArbeidssokerperiodeMedPeriodeId(arbeidssokerregisterperiodeId).also {
                it.avsluttetMottatt!! `should be within seconds of` (1 to Instant.now())
                it.avsluttetTidspunkt shouldBe avsluttetTidspunkt
                it.vedtaksperiodeFom shouldBe vedtaksperiodeFom
                it.vedtaksperiodeTom shouldBe vedtaksperiodeTom
            }

            verifiserStartStoppMelding(StartStop.STOPP, avsluttetTidspunkt)
        }

        @Test
        fun `Avslutter ikke arbeidssøkerperiode to ganger når samme periode mottas på nytt`() {
            lagreArbeidssokerperiode()

            repeat(2) { behandleAvsluttetPeriode(arbeidssokerregisterperiodeId) }

            hentArbeidssokerperiodeMedPeriodeId(arbeidssokerregisterperiodeId).also {
                it.avsluttetMottatt!! `should be within seconds of` (1 to Instant.now())
                it.avsluttetTidspunkt shouldBe avsluttetTidspunkt
            }

            verifiserStartStoppMelding(StartStop.STOPP, avsluttetTidspunkt)
        }

        @Test
        fun `Avslutter ikke når arbeidssøkerperiode med samme periode ikke finnes`() {
            behandleAvsluttetPeriode(UUID.randomUUID().toString())

            arbeidssokerperiodeRepository.findByArbeidssokerregisterperiodeId(arbeidssokerregisterperiodeId).shouldBeEmpty()
        }

        @Test
        fun `Avslutter alle arbeidssøkerperioder med samme periode`() {
            lagreArbeidssokerperiode()
            val vedtaksperiodeId2 = UUID.randomUUID().toString()
            lagreArbeidssokerperiode(vedtaksperiodeId = vedtaksperiodeId2)

            behandleAvsluttetPeriode(arbeidssokerregisterperiodeId)

            arbeidssokerperiodeRepository.findByArbeidssokerregisterperiodeId(arbeidssokerregisterperiodeId).also {
                it shouldHaveSize 2
                it.forEach { arbeidssokerperiode ->
                    arbeidssokerperiode.avsluttetMottatt!! `should be within seconds of` (1 to Instant.now())
                    arbeidssokerperiode.avsluttetTidspunkt shouldBe avsluttetTidspunkt
                }
            }

            arbeidssokerperiodeStartStoppConsumer.waitForRecords(2).also { consumerRecords ->
                consumerRecords shouldHaveSize 2
                consumerRecords.map { it.value().tilArbeidssokerperiodeStartStoppMelding().vedtaksperiodeId } shouldContainAll
                    listOf(vedtaksperiodeId, vedtaksperiodeId2)
            }
        }
    }

    @Nested
    inner class StartetArbeidssokerregisterPeriode {
        @Test
        fun `Restarter avsluttet arbeidssøkerperiode med ny periode`() {
            val avsluttetArbeidssokerperiode = lagreAvsluttetArbeidssokerperiode()
            val nyArbeidssokerregisterperiodeId = UUID.randomUUID().toString()

            behandleStartetPeriode(nyArbeidssokerregisterperiodeId)

            hentArbeidssokerperiode(avsluttetArbeidssokerperiode.id!!).also {
                it.arbeidssokerregisterperiodeId shouldBe nyArbeidssokerregisterperiodeId
                it.avsluttetMottatt.shouldBeNull()
                it.avsluttetTidspunkt.shouldBeNull()
                it.sendtAvsluttet.shouldBeNull()
                it.avsluttetAarsak.shouldBeNull()
                it.sendtPaaVegneAv!! `should be within seconds of` (1 to Instant.now())
                it.vedtaksperiodeId shouldBe vedtaksperiodeId
                it.vedtaksperiodeFom shouldBe vedtaksperiodeFom
                it.vedtaksperiodeTom shouldBe vedtaksperiodeTom
                it.kafkaRecordKey shouldBe kafkaRecordKey
            }

            verifiserPaaVegneAvStartMelding(nyArbeidssokerregisterperiodeId)
            verifiserStartStoppMelding(StartStop.START, startetTidspunkt)
        }

        @Test
        fun `Restarter ikke arbeidssøkerperiode to ganger når samme periode mottas på nytt`() {
            lagreAvsluttetArbeidssokerperiode()
            val nyArbeidssokerregisterperiodeId = UUID.randomUUID().toString()

            repeat(2) { behandleStartetPeriode(nyArbeidssokerregisterperiodeId) }

            hentArbeidssokerperiodeMedPeriodeId(nyArbeidssokerregisterperiodeId).avsluttetMottatt.shouldBeNull()

            verifiserPaaVegneAvStartMelding(nyArbeidssokerregisterperiodeId)
            verifiserStartStoppMelding(StartStop.START, startetTidspunkt)
            verifiserIngenMeldingerSendt()
        }

        @Test
        fun `Avslutter restartet arbeidssøkerperiode når ny periode avsluttes`() {
            val avsluttetArbeidssokerperiode = lagreAvsluttetArbeidssokerperiode()
            val nyArbeidssokerregisterperiodeId = UUID.randomUUID().toString()

            behandleStartetPeriode(nyArbeidssokerregisterperiodeId)
            verifiserPaaVegneAvStartMelding(nyArbeidssokerregisterperiodeId)
            verifiserStartStoppMelding(StartStop.START, startetTidspunkt)

            behandleAvsluttetPeriode(nyArbeidssokerregisterperiodeId)

            hentArbeidssokerperiode(avsluttetArbeidssokerperiode.id!!).also {
                it.arbeidssokerregisterperiodeId shouldBe nyArbeidssokerregisterperiodeId
                it.avsluttetMottatt!! `should be within seconds of` (1 to Instant.now())
                it.avsluttetTidspunkt shouldBe avsluttetTidspunkt
            }
            verifiserStartStoppMelding(StartStop.STOPP, avsluttetTidspunkt)
        }

        @Test
        fun `Restarter ikke når periode er den samme som avsluttet arbeidssøkerperiode har`() {
            lagreAvsluttetArbeidssokerperiode()

            behandleStartetPeriode(arbeidssokerregisterperiodeId)

            hentArbeidssokerperiodeMedPeriodeId(arbeidssokerregisterperiodeId).also {
                it.avsluttetMottatt.shouldNotBeNull()
                it.avsluttetTidspunkt shouldBe avsluttetTidspunkt
            }
            verifiserIngenMeldingerSendt()
        }

        @Test
        fun `Restarter ikke når periode er den samme som aktiv arbeidssøkerperiode har`() {
            lagreArbeidssokerperiode()

            behandleStartetPeriode(arbeidssokerregisterperiodeId)

            hentArbeidssokerperiodeMedPeriodeId(arbeidssokerregisterperiodeId).also {
                it.avsluttetMottatt.shouldBeNull()
                it.avsluttetTidspunkt.shouldBeNull()
            }
            verifiserIngenMeldingerSendt()
        }

        @Test
        fun `Restarter ikke når bruker ikke har arbeidssøkerperioder`() {
            val annenBrukersArbeidssokerperiode = lagreAvsluttetArbeidssokerperiode(fnr = "22222222222")

            behandleStartetPeriode(UUID.randomUUID().toString())

            hentArbeidssokerperiode(annenBrukersArbeidssokerperiode.id!!).also {
                it.arbeidssokerregisterperiodeId shouldBe arbeidssokerregisterperiodeId
                it.avsluttetMottatt.shouldNotBeNull()
            }
            verifiserIngenMeldingerSendt()
        }

        @Test
        fun `Restarter ikke når siste arbeidssøkerperiode ikke er avsluttet`() {
            lagreArbeidssokerperiode()

            behandleStartetPeriode(UUID.randomUUID().toString())

            hentArbeidssokerperiodeMedPeriodeId(arbeidssokerregisterperiodeId).avsluttetMottatt.shouldBeNull()
            verifiserIngenMeldingerSendt()
        }

        @ParameterizedTest
        @EnumSource(AvsluttetAarsak::class)
        fun `Restarter ikke når siste arbeidssøkerperiode er avsluttet av oss`(avsluttetAarsak: AvsluttetAarsak) {
            lagreAvsluttetArbeidssokerperiode(
                sendtAvsluttet = Instant.now(),
                avsluttetAarsak = avsluttetAarsak,
            )

            behandleStartetPeriode(UUID.randomUUID().toString())

            hentArbeidssokerperiodeMedPeriodeId(arbeidssokerregisterperiodeId).avsluttetMottatt.shouldNotBeNull()
            verifiserIngenMeldingerSendt()
        }

        @Test
        fun `Restarter ikke når vedtaksperiodeTom er eldre enn fire måneder`() {
            lagreAvsluttetArbeidssokerperiode(
                vedtaksperiodeTom = LocalDate.now().minusMonths(PERIODE_TOM_MAX_ALDER_MAANEDER.toLong()).minusDays(1),
            )

            behandleStartetPeriode(UUID.randomUUID().toString())

            hentArbeidssokerperiodeMedPeriodeId(arbeidssokerregisterperiodeId).avsluttetMottatt.shouldNotBeNull()
            verifiserIngenMeldingerSendt()
        }

        @Test
        fun `Restarter når vedtaksperiodeTom er nøyaktig fire måneder siden`() {
            val tom = LocalDate.now().minusMonths(PERIODE_TOM_MAX_ALDER_MAANEDER.toLong())
            val avsluttetArbeidssokerperiode = lagreAvsluttetArbeidssokerperiode(vedtaksperiodeTom = tom)
            val nyArbeidssokerregisterperiodeId = UUID.randomUUID().toString()

            behandleStartetPeriode(nyArbeidssokerregisterperiodeId)

            hentArbeidssokerperiode(avsluttetArbeidssokerperiode.id!!).also {
                it.arbeidssokerregisterperiodeId shouldBe nyArbeidssokerregisterperiodeId
                it.avsluttetMottatt.shouldBeNull()
            }

            verifiserPaaVegneAvStartMelding(nyArbeidssokerregisterperiodeId, tom)
            verifiserStartStoppMelding(StartStop.START, startetTidspunkt)
        }

        @Test
        fun `Restarter kun siste arbeidssøkerperiode hvis bruker har fler`() {
            val eldreArbeidssokerperiode =
                lagreAvsluttetArbeidssokerperiode(
                    vedtaksperiodeId = UUID.randomUUID().toString(),
                    vedtaksperiodeTom = vedtaksperiodeTom.minusMonths(1),
                )
            val sisteArbeidssokerperiode = lagreAvsluttetArbeidssokerperiode()
            val nyArbeidssokerregisterperiodeId = UUID.randomUUID().toString()

            behandleStartetPeriode(nyArbeidssokerregisterperiodeId)

            hentArbeidssokerperiode(sisteArbeidssokerperiode.id!!).also {
                it.arbeidssokerregisterperiodeId shouldBe nyArbeidssokerregisterperiodeId
                it.avsluttetMottatt.shouldBeNull()
            }

            hentArbeidssokerperiode(eldreArbeidssokerperiode.id!!).also {
                it.arbeidssokerregisterperiodeId shouldBe arbeidssokerregisterperiodeId
                it.avsluttetMottatt.shouldNotBeNull()
            }

            verifiserPaaVegneAvStartMelding(nyArbeidssokerregisterperiodeId)
            verifiserStartStoppMelding(StartStop.START, startetTidspunkt)
        }

        @Test
        fun `Restarter ikke eldre eldre arbeidssøkerperiode selv om siste periode ikke kan restartes`() {
            val eldreArbeidssokerperiode =
                lagreAvsluttetArbeidssokerperiode(
                    vedtaksperiodeId = UUID.randomUUID().toString(),
                    vedtaksperiodeTom = vedtaksperiodeTom.minusMonths(1),
                )
            val sisteArbeidssokerperiode =
                lagreAvsluttetArbeidssokerperiode(
                    sendtAvsluttet = Instant.now(),
                    avsluttetAarsak = AvsluttetAarsak.BRUKER,
                )

            behandleStartetPeriode(UUID.randomUUID().toString())

            listOf(eldreArbeidssokerperiode, sisteArbeidssokerperiode).forEach { lagret ->
                hentArbeidssokerperiode(lagret.id!!).also {
                    it.arbeidssokerregisterperiodeId shouldBe arbeidssokerregisterperiodeId
                    it.avsluttetMottatt.shouldNotBeNull()
                }
            }
            verifiserIngenMeldingerSendt()
        }
    }

    private fun behandleStartetPeriode(arbeidssokerregisterperiodeId: String) =
        arbeidssokerperiodeService.behandlePeriode(lagKafkaPeriode(arbeidssokerregisterperiodeId, erAvsluttet = false))

    private fun behandleAvsluttetPeriode(arbeidssokerregisterperiodeId: String) =
        arbeidssokerperiodeService.behandlePeriode(lagKafkaPeriode(arbeidssokerregisterperiodeId, erAvsluttet = true))

    private fun hentArbeidssokerperiode(id: String): Arbeidssokerperiode = arbeidssokerperiodeRepository.findById(id).get()

    // Senker max.message.bytes for å simulere at Kafka avviser meldingen og kaster exception.
    private fun medAvvistStartStoppMelding(test: () -> Unit) {
        Admin.create(kafkaConfig.brokerConfig).use { admin ->
            val topic = ConfigResource(ConfigResource.Type.TOPIC, ARBEIDSSOKERPERIODE_START_STOPP_TOPIC)
            val opprinneligGrense =
                admin
                    .describeConfigs(listOf(topic))
                    .all()
                    .get()
                    .getValue(topic)
                    .get(TopicConfig.MAX_MESSAGE_BYTES_CONFIG)
            try {
                admin.endreTopicMaxMessageBytes(topic, "1")
                test()
            } finally {
                admin.endreTopicMaxMessageBytes(
                    topic,
                    if (opprinneligGrense.isDefault) null else opprinneligGrense.value(),
                )
            }
        }
    }

    private fun Admin.endreTopicMaxMessageBytes(
        topic: ConfigResource,
        grense: String?,
    ) {
        incrementalAlterConfigs(
            mapOf(
                topic to
                    listOf(
                        AlterConfigOp(
                            ConfigEntry(TopicConfig.MAX_MESSAGE_BYTES_CONFIG, grense),
                            if (grense == null) AlterConfigOp.OpType.DELETE else AlterConfigOp.OpType.SET,
                        ),
                    ),
            ),
        ).all().get()
    }

    private fun hentArbeidssokerperiodeMedPeriodeId(arbeidssokerregisterperiodeId: String): Arbeidssokerperiode =
        arbeidssokerperiodeRepository.findByArbeidssokerregisterperiodeId(arbeidssokerregisterperiodeId).single()

    private fun verifiserStartStoppMelding(
        operation: StartStop,
        tidspunkt: Instant,
    ) {
        arbeidssokerperiodeStartStoppConsumer.waitForRecords(1).single().also { consumerRecord ->
            consumerRecord.key() shouldBe FNR.asProducerRecordKey()

            consumerRecord.value().tilArbeidssokerperiodeStartStoppMelding().also {
                it.operation shouldBe operation
                it.vedtaksperiodeId shouldBe vedtaksperiodeId
                it.fnr shouldBe FNR
                it.tidspunkt shouldBe tidspunkt
            }
        }
    }

    private fun verifiserPaaVegneAvStartMelding(
        arbeidssokerregisterperiodeId: String,
        vedtaksperiodeTom: LocalDate = this.vedtaksperiodeTom,
    ) {
        paaVegneAvConsumer.waitForRecords(1).single().also {
            it.key() shouldBe kafkaRecordKey
            it.value().periodeId shouldBe UUID.fromString(arbeidssokerregisterperiodeId)
            (it.value().handling as Start).graceMS shouldBe
                beregnGraceMS(vedtaksperiodeTom, SOKNAD_DEAKTIVERES_ETTER_MAANEDER)
        }
    }

    private fun verifiserIngenMeldingerSendt() {
        paaVegneAvConsumer.fetchRecords().shouldBeEmpty()
        arbeidssokerperiodeStartStoppConsumer.fetchRecords().shouldBeEmpty()
    }

    private fun lagreArbeidssokerperiode(
        fnr: String = FNR,
        vedtaksperiodeId: String = this.vedtaksperiodeId,
        vedtaksperiodeTom: LocalDate = this.vedtaksperiodeTom,
        avsluttetMottatt: Instant? = null,
        avsluttetTidspunkt: Instant? = null,
        sendtAvsluttet: Instant? = null,
        avsluttetAarsak: AvsluttetAarsak? = null,
    ): Arbeidssokerperiode =
        Arbeidssokerperiode(
            fnr = fnr,
            vedtaksperiodeId = vedtaksperiodeId,
            vedtaksperiodeFom = vedtaksperiodeFom,
            vedtaksperiodeTom = vedtaksperiodeTom,
            opprettet = Instant.now(),
            kafkaRecordKey = kafkaRecordKey,
            arbeidssokerregisterperiodeId = arbeidssokerregisterperiodeId,
            sendtPaaVegneAv = Instant.now(),
            avsluttetMottatt = avsluttetMottatt,
            avsluttetTidspunkt = avsluttetTidspunkt,
            sendtAvsluttet = sendtAvsluttet,
            avsluttetAarsak = avsluttetAarsak,
        ).let(arbeidssokerperiodeRepository::save)

    private fun lagreAvsluttetArbeidssokerperiode(
        fnr: String = FNR,
        vedtaksperiodeId: String = this.vedtaksperiodeId,
        vedtaksperiodeTom: LocalDate = this.vedtaksperiodeTom,
        sendtAvsluttet: Instant? = null,
        avsluttetAarsak: AvsluttetAarsak? = null,
    ): Arbeidssokerperiode =
        lagreArbeidssokerperiode(
            fnr = fnr,
            vedtaksperiodeId = vedtaksperiodeId,
            vedtaksperiodeTom = vedtaksperiodeTom,
            avsluttetMottatt = Instant.now(),
            avsluttetTidspunkt = avsluttetTidspunkt,
            sendtAvsluttet = sendtAvsluttet,
            avsluttetAarsak = avsluttetAarsak,
        )

    private fun lagKafkaPeriode(
        arbeidssokerregisterperiodeId: String,
        erAvsluttet: Boolean = false,
    ): Periode {
        val avsluttet =
            Metadata(
                avsluttetTidspunkt,
                // Sender sikkerhetsnivaa siden meldingen er basert på melding på Kafka.
                Bruker(BrukerType.SLUTTBRUKER, FNR, null),
                "paw-arbeidssokerregisteret-api-utgang",
                "Test",
                null,
            )
        return Periode(
            UUID.fromString(arbeidssokerregisterperiodeId),
            FNR,
            Metadata(
                startetTidspunkt,
                Bruker(BrukerType.SLUTTBRUKER, FNR, null),
                "paw-arbeidssokerregisteret-api-inngang",
                "Test",
                null,
            ),
            if (erAvsluttet) avsluttet else null,
        )
    }
}
