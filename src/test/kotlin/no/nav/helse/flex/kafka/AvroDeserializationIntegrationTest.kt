package no.nav.helse.flex.kafka

import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import no.nav.helse.flex.FNR
import no.nav.helse.flex.FellesTestOppsett
import no.nav.helse.flex.arbeidssokerregister.ARBEIDSSOKERPERIODE_TOPIC
import no.nav.paw.arbeidssokerregisteret.api.v1.Bruker
import no.nav.paw.arbeidssokerregisteret.api.v1.BrukerType
import no.nav.paw.arbeidssokerregisteret.api.v1.Metadata
import no.nav.paw.arbeidssokerregisteret.api.v1.Periode
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.kafka.support.serializer.DeserializationException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

class AvroDeserializationIntegrationTest : FellesTestOppsett() {
    @AfterEach
    fun setUp() {
        slettFraDatabase()
    }

    @Test
    fun `Prøver Avro som feiler prøves på nytt`() {
        val groupId = "flex-arbeidssokerregister-oppdatering-periode-v3"
        val topicPartition = TopicPartition(ARBEIDSSOKERPERIODE_TOPIC, 0)
        val container = checkNotNull(kafkaListenerEndpointRegistry.getListenerContainer(groupId))
        // Feilhåndtering kjører på consumer-tråden. Køen lar testen observere forsøkene trådsikkert.
        val failures = ConcurrentLinkedQueue<Pair<Long, Exception?>>()

        kafkaErrorHandler.setRetryListeners(
            { record, e, _ ->
                if (record.topic() == topicPartition.topic() && record.partition() == topicPartition.partition()) {
                    failures.add(record.offset() to e)
                }
            },
        )

        Admin.create(kafkaConfig.brokerConfig).use { admin ->
            try {
                // Verifiserer at en gylig melding konsumerers og offset commites..
                val gyldigRecord =
                    avroKafkaProducer
                        .send(ProducerRecord(ARBEIDSSOKERPERIODE_TOPIC, 0, null, lagPeriode()))
                        .get()
                await().atMost(Duration.ofSeconds(15)).untilAsserted {
                    admin.committedOffset(groupId, topicPartition) shouldBe gyldigRecord.offset() + 1
                }

                // Sender melding som gjør at Avro-deserialisering feiler.
                val ugyldigRecord =
                    kafkaProducer
                        .send(ProducerRecord(ARBEIDSSOKERPERIODE_TOPIC, 0, null, "ikke-avro"))
                        .get()
                // Sender gyldig melding etter feilen. Hvis consumeren hopper over den ugyldige meldingen, vil offset commites til denne.
                avroKafkaProducer.send(ProducerRecord(ARBEIDSSOKERPERIODE_TOPIC, 0, null, lagPeriode())).get()

                // Flere forsøk på samme offset viser at feilen når ErrorHandler og blir retryet.
                await().atMost(Duration.ofSeconds(15)).untilAsserted {
                    failures.count { it.first == ugyldigRecord.offset() } shouldBeGreaterThanOrEqual 3
                }
                failures.forEach { (_, exception) ->
                    generateSequence<Throwable>(exception) { it.cause }.any { it is DeserializationException } shouldBe true
                }
                // Sjekk over tid at committed offset peker på den ugyldige meldingen.
                await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(5)).untilAsserted {
                    admin.committedOffset(groupId, topicPartition) shouldBe ugyldigRecord.offset()
                    container.isRunning shouldBe true
                }
            } finally {
                // Listener er delt mellom flere tester, så stopp den før nytt offset skrives for rydde bort testmeldingene.
                container.stop()
                kafkaErrorHandler.setRetryListeners()
                // Hopp over testmeldingene bare under opprydding, også hvis en assertion feiler.
                val endOffset =
                    admin
                        .listOffsets(
                            mapOf(topicPartition to OffsetSpec.latest()),
                        ).all()
                        .get()
                        .getValue(topicPartition)
                        .offset()
                // Skriver offset til nyeste (gyldige) meldingen.
                admin.alterConsumerGroupOffsets(groupId, mapOf(topicPartition to OffsetAndMetadata(endOffset))).all().get()
                container.start()
            }
        }
    }

    private fun Admin.committedOffset(
        groupId: String,
        topicPartition: TopicPartition,
    ): Long? = listConsumerGroupOffsets(groupId).partitionsToOffsetAndMetadata().get()[topicPartition]?.offset()

    private fun lagPeriode(): Periode =
        Periode(
            UUID.randomUUID(),
            FNR,
            Metadata(
                Instant.now(),
                Bruker(BrukerType.SLUTTBRUKER, FNR, null),
                "paw-arbeidssokerregisteret-api-inngang",
                "Test",
                null,
            ),
            null,
        )
}
