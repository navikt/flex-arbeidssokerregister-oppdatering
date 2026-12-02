package no.nav.helse.flex.sykepengesoknad

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import io.opentelemetry.instrumentation.annotations.WithSpan
import no.nav.helse.flex.logger
import no.nav.helse.flex.objectMapper
import no.nav.helse.flex.serialisertTilString
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.KafkaException
import org.springframework.stereotype.Component
import tools.jackson.module.kotlin.readValue
import java.time.Instant
import java.util.*
import java.util.concurrent.ExecutionException

@Component
class ArbeidssokerperiodeStartStoppProducer(
    private val kafkaProducer: Producer<String, String>,
) {
    private val log = logger()

    @WithSpan
    fun send(startStoppMelding: StartStoppMelding) {
        Span.current().addEvent(
            "StartStoppMelding",
            Attributes.of(
                AttributeKey.stringKey("operation"),
                startStoppMelding.operation.toString(),
                AttributeKey.stringKey("vedtaksperiodeId"),
                startStoppMelding.vedtaksperiodeId,
                AttributeKey.stringKey("tidspunkt"),
                startStoppMelding.tidspunkt.toString(),
            ),
        )

        try {
            kafkaProducer
                .send(
                    ProducerRecord(
                        ARBEIDSSOKERPERIODE_START_STOPP_TOPIC,
                        startStoppMelding.fnr.asProducerRecordKey(),
                        startStoppMelding.serialisertTilString(),
                    ),
                ).get()
            // Kast RuntimeException for å sikret rollback av transaksjon.
        } catch (e: ExecutionException) {
            throw KafkaException(
                "Feilet ved publisering av StartStoppMelding for vedtaksperiode: ${startStoppMelding.vedtaksperiodeId}.",
                e,
            )
        }

        log.info(
            "Publisert StartStoppMelding med operation: ${startStoppMelding.operation} for " +
                "vedtaksperiode: ${startStoppMelding.vedtaksperiodeId}.",
        )
    }
}

data class StartStoppMelding(
    val operation: StartStop,
    val vedtaksperiodeId: String,
    val fnr: String,
    val tidspunkt: Instant,
)

enum class StartStop {
    START,
    STOPP,
}

internal fun String.asProducerRecordKey(): String = UUID.nameUUIDFromBytes(this.toByteArray()).toString()

internal fun String.tilArbeidssokerperiodeStartStoppMelding(): StartStoppMelding = objectMapper.readValue(this)

const val ARBEIDSSOKERPERIODE_START_STOPP_TOPIC = "flex.arbeidssokerregister-start-stopp-topic"
