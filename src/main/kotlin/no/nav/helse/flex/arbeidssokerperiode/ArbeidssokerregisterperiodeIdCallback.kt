package no.nav.helse.flex.arbeidssokerperiode

import org.springframework.data.relational.core.mapping.event.BeforeConvertCallback
import org.springframework.stereotype.Component

// Skriver samme verdi til arbeidssokerperiode_id og arbeidssokerregisterperiode_id ved hver insert og update, mens
// kolonnen migreres. Slettes når feltet arbeidssokerperiodeId fjernes.
@Component
class ArbeidssokerregisterperiodeIdCallback : BeforeConvertCallback<Arbeidssokerperiode> {
    override fun onBeforeConvert(aggregate: Arbeidssokerperiode): Arbeidssokerperiode =
        aggregate.copy(arbeidssokerregisterperiodeId = aggregate.arbeidssokerperiodeId)
}
