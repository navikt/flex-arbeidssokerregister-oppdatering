package no.nav.helse.flex.api

import io.kotest.matchers.shouldBe
import no.nav.helse.flex.FNR
import no.nav.helse.flex.FellesTestOppsett
import no.nav.helse.flex.arbeidssokerperiode.Arbeidssokerperiode
import no.nav.helse.flex.arbeidssokerperiode.AvsluttetAarsak
import no.nav.helse.flex.objectMapper
import no.nav.helse.flex.serialisertTilString
import no.nav.helse.flex.sykepengesoknad.Periodebekreftelse
import no.nav.security.mock.oauth2.MockOAuth2Server
import no.nav.security.mock.oauth2.token.DefaultOAuth2TokenCallback
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.result.MockMvcResultMatchers
import tools.jackson.module.kotlin.readValue
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.*

class FlexInternalControllerIntegrationTest : FellesTestOppsett() {
    private val vedtaksperiodeId = UUID.randomUUID().toString()
    private val kafkaRecordKey = -1111L

    @Autowired
    private lateinit var mockMvc: MockMvc

    @AfterEach
    fun nullstillDatabaseEtterHverTest() {
        slettFraDatabase()
    }

    @Test
    fun `Returnerer arbeidssokerperiode med periodebekreftelser`() {
        val lagretArbeidssokerperiode =
            arbeidssokerperiodeRepository.save(
                Arbeidssokerperiode(
                    fnr = FNR,
                    kafkaRecordKey = kafkaRecordKey,
                    vedtaksperiodeId = vedtaksperiodeId,
                    vedtaksperiodeFom = LocalDate.now().minusMonths(1),
                    vedtaksperiodeTom = LocalDate.now().plusMonths(2),
                    opprettet = Instant.now(),
                ),
            )

        repeat(2) {
            periodebekreftelseRepository.save(
                Periodebekreftelse(
                    arbeidssokerperiodeId = lagretArbeidssokerperiode.id!!,
                    sykepengesoknadId = UUID.randomUUID().toString(),
                    fortsattArbeidssoker = true,
                    inntektUnderveis = false,
                    opprettet = Instant.now(),
                ),
            )
        }

        objectMapper.readValue<FlexInternalResponse>(hentArbeidssokerperioder()).also { flexInternalResponse ->
            flexInternalResponse.arbeidssokerperioder.single().also { arbeidssokerperiodeResponse ->
                arbeidssokerperiodeResponse.vedtaksperiodeId shouldBe vedtaksperiodeId
                arbeidssokerperiodeResponse.periodebekreftelser.forEach {
                    it.arbeidssokerperiodeId shouldBe lagretArbeidssokerperiode.id!!
                }
            }
        }
    }

    @Test
    fun `Returnerer arbeidssokerperiode uten periodebekreftelser`() {
        val arbeidssokerregisterperiodeId = UUID.randomUUID().toString()
        arbeidssokerperiodeRepository.save(
            Arbeidssokerperiode(
                fnr = FNR,
                vedtaksperiodeId = vedtaksperiodeId,
                vedtaksperiodeFom = LocalDate.now().minusMonths(1),
                vedtaksperiodeTom = LocalDate.now().plusMonths(2),
                opprettet = Instant.now(),
                arbeidssokerregisterperiodeId = arbeidssokerregisterperiodeId,
            ),
        )

        val response = hentArbeidssokerperioder()
        objectMapper.readTree(response)["arbeidssokerperioder"][0].also {
            it["arbeidssokerregisterperiodeId"].asString() shouldBe arbeidssokerregisterperiodeId
            it.has("arbeidssokerperiodeId") shouldBe false
        }

        objectMapper.readValue<FlexInternalResponse>(response).also { flexInternalResponse ->
            flexInternalResponse.arbeidssokerperioder.single().also {
                it.vedtaksperiodeId shouldBe vedtaksperiodeId
                it.periodebekreftelser.size shouldBe 0
            }
        }
    }

    @Test
    fun `Map til ArbeidssokerperiodeResponse`() {
        val arbeidssokerperiodeId = UUID.randomUUID().toString()
        val sykepengesoknadId = UUID.randomUUID().toString()
        val periodebekreftelseId = UUID.randomUUID().toString()
        val arbeidssokerregisterPeriodeId = UUID.randomUUID().toString()
        val periodeBekreftelseOpprettet = LocalDate.of(2020, 4, 1).atStartOfDay().toInstant(ZoneOffset.UTC)
        val arbeidssokerperiodeOpprettet = LocalDate.of(2020, 4, 2).atStartOfDay().toInstant(ZoneOffset.UTC)
        val sendtPaaVegneAv = LocalDate.of(2020, 4, 3).atStartOfDay().toInstant(ZoneOffset.UTC)
        val avsluttetMottatt = LocalDate.of(2020, 4, 4).atStartOfDay().toInstant(ZoneOffset.UTC)
        val avsluttetTidspunkt = LocalDate.of(2020, 4, 5).atStartOfDay().toInstant(ZoneOffset.UTC)
        val sendtAvsluttet = LocalDate.of(2020, 4, 6).atStartOfDay().toInstant(ZoneOffset.UTC)

        val periodebekreftelseResponse =
            Periodebekreftelse(
                id = periodebekreftelseId,
                arbeidssokerperiodeId = arbeidssokerperiodeId,
                sykepengesoknadId = sykepengesoknadId,
                fortsattArbeidssoker = true,
                inntektUnderveis = true,
                opprettet = periodeBekreftelseOpprettet,
                avsluttendeSoknad = true,
            ).tilPeriodebekreftelseResponse().also {
                it.arbeidssokerperiodeId shouldBe arbeidssokerperiodeId
                it.sykepengesoknadId shouldBe sykepengesoknadId
                it.fortsattArbeidssoker shouldBe true
                it.inntektUnderveis shouldBe true
                it.opprettet shouldBe periodeBekreftelseOpprettet
                it.avsluttendeSoknad shouldBe true
            }

        Arbeidssokerperiode(
            id = arbeidssokerperiodeId,
            fnr = FNR,
            vedtaksperiodeId = vedtaksperiodeId,
            vedtaksperiodeFom = LocalDate.now().minusMonths(1),
            vedtaksperiodeTom = LocalDate.now().plusMonths(2),
            opprettet = arbeidssokerperiodeOpprettet,
            kafkaRecordKey = 1L,
            arbeidssokerregisterperiodeId = arbeidssokerregisterPeriodeId,
            sendtPaaVegneAv = sendtPaaVegneAv,
            avsluttetMottatt = avsluttetMottatt,
            avsluttetTidspunkt = avsluttetTidspunkt,
            sendtAvsluttet = sendtAvsluttet,
            avsluttetAarsak = AvsluttetAarsak.AVSLUTTET_PERIODE,
        ).tilArbeidssokerperiodeResponse(listOf(periodebekreftelseResponse)).also {
            it.id shouldBe arbeidssokerperiodeId
            it.fnr shouldBe FNR
            it.vedtaksperiodeId shouldBe vedtaksperiodeId
            it.vedtaksperiodeFom shouldBe LocalDate.now().minusMonths(1)
            it.vedtaksperiodeTom shouldBe LocalDate.now().plusMonths(2)
            it.opprettet shouldBe arbeidssokerperiodeOpprettet
            it.arbeidssokerregisterperiodeId shouldBe arbeidssokerregisterPeriodeId
            it.sendtPaaVegneAv shouldBe sendtPaaVegneAv
            it.avsluttetMottatt shouldBe avsluttetMottatt
            it.avsluttetTidspunkt shouldBe avsluttetTidspunkt
            it.sendtAvsluttet shouldBe sendtAvsluttet
            it.avsluttetAarsak shouldBe AvsluttetAarsak.AVSLUTTET_PERIODE
            it.periodebekreftelser.single() shouldBe periodebekreftelseResponse
        }
    }

    @Test
    fun `Oppdaterer vedtaksperiodeTom for en arbeidssokerperiode`() {
        val initialTomDate = LocalDate.now().plusMonths(2)
        val newTomDate = LocalDate.now().plusMonths(3)

        val lagretArbeidssokerperiode =
            arbeidssokerperiodeRepository.save(
                Arbeidssokerperiode(
                    fnr = FNR,
                    vedtaksperiodeId = vedtaksperiodeId,
                    vedtaksperiodeFom = LocalDate.now().minusMonths(1),
                    vedtaksperiodeTom = initialTomDate,
                    opprettet = Instant.now(),
                ),
            )

        oppdaterArbeidssokerperiodeTom(
            OppdatertVedtaksperiodeTomRequest(
                id = lagretArbeidssokerperiode.id!!,
                vedtaksperiodeTom = newTomDate,
            ),
        )

        arbeidssokerperiodeRepository.findById(lagretArbeidssokerperiode.id).get().also {
            it.vedtaksperiodeTom shouldBe newTomDate
        }
    }

    @Test
    fun `Oppdaterer vedtaksperiodeFom for en arbeidssokerperiode`() {
        val initialFomDate = LocalDate.now().minusMonths(2)
        val newFomDate = LocalDate.now().minusMonths(3)

        val lagretArbeidssokerperiode =
            arbeidssokerperiodeRepository.save(
                Arbeidssokerperiode(
                    fnr = FNR,
                    vedtaksperiodeId = vedtaksperiodeId,
                    vedtaksperiodeFom = initialFomDate,
                    vedtaksperiodeTom = LocalDate.now().plusMonths(1),
                    opprettet = Instant.now(),
                ),
            )

        oppdaterArbeidssokerperiodeFom(
            OppdatertVedtaksperiodeFomRequest(
                id = lagretArbeidssokerperiode.id!!,
                vedtaksperiodeFom = newFomDate,
            ),
        )

        arbeidssokerperiodeRepository.findById(lagretArbeidssokerperiode.id).get().also {
            it.vedtaksperiodeFom shouldBe newFomDate
        }
    }

    @Test
    fun `Returnerer 404 når arbeidssokerperiode ikke finnes`() {
        val nonExistentId = UUID.randomUUID().toString()
        val updateRequest =
            OppdatertVedtaksperiodeTomRequest(
                id = nonExistentId,
                vedtaksperiodeTom = LocalDate.now().plusMonths(3),
            )

        mockMvc
            .perform(
                MockMvcRequestBuilders
                    .put("/api/v1/flex/arbeidssokerperioder/oppdater-tom")
                    .header(
                        "Authorization",
                        "Bearer ${skapAzureJwt("flex-internal-frontend-client-id", "99999999999")}",
                    ).contentType(MediaType.APPLICATION_JSON)
                    .content(updateRequest.serialisertTilString()),
            ).andExpect(MockMvcResultMatchers.status().isNotFound)
    }

    @Test
    fun `Returnerer 404 når arbeidssokerperiode ikke finnes ved oppdatering av vedtaksperiodeFom`() {
        val nonExistentId = UUID.randomUUID().toString()
        val updateRequest =
            OppdatertVedtaksperiodeFomRequest(
                id = nonExistentId,
                vedtaksperiodeFom = LocalDate.now().minusMonths(3),
            )

        mockMvc
            .perform(
                MockMvcRequestBuilders
                    .put("/api/v1/flex/arbeidssokerperioder/oppdater-fom")
                    .header(
                        "Authorization",
                        "Bearer ${skapAzureJwt("flex-internal-frontend-client-id", "99999999999")}",
                    ).contentType(MediaType.APPLICATION_JSON)
                    .content(updateRequest.serialisertTilString()),
            ).andExpect(MockMvcResultMatchers.status().isNotFound)
    }

    @Test
    fun `Oppdaterer arbeidssokerperiodeId for en arbeidssokerperiode`() {
        val initialArbeidssokerperiodeId = UUID.randomUUID().toString()
        val newArbeidssokerperiodeId = UUID.randomUUID().toString()

        val lagretArbeidssokerperiode =
            arbeidssokerperiodeRepository.save(
                Arbeidssokerperiode(
                    fnr = FNR,
                    kafkaRecordKey = kafkaRecordKey,
                    vedtaksperiodeId = vedtaksperiodeId,
                    vedtaksperiodeFom = LocalDate.now().minusMonths(1),
                    vedtaksperiodeTom = LocalDate.now().plusMonths(2),
                    opprettet = Instant.now(),
                    arbeidssokerregisterperiodeId = initialArbeidssokerperiodeId,
                ),
            )

        jdbcTemplate.update(
            "UPDATE arbeidssokerperiode SET arbeidssokerperiode_id = ? WHERE id = ?",
            initialArbeidssokerperiodeId,
            lagretArbeidssokerperiode.id,
        )

        oppdaterArbeidssokerperiodeId(
            OppdaterArbeidssokerperiodeIdRequest(
                id = lagretArbeidssokerperiode.id!!,
                arbeidssokerperiodeId = newArbeidssokerperiodeId,
            ),
        )

        arbeidssokerperiodeRepository.findById(lagretArbeidssokerperiode.id).get().also {
            it.arbeidssokerregisterperiodeId shouldBe newArbeidssokerperiodeId
        }

        jdbcTemplate.queryForObject(
            "SELECT arbeidssokerperiode_id FROM arbeidssokerperiode WHERE id = ?",
            String::class.java,
            lagretArbeidssokerperiode.id,
        ) shouldBe initialArbeidssokerperiodeId

        paaVegneAvConsumer.waitForRecords(1).single().also {
            it.key() shouldBe kafkaRecordKey
            it.value().also { paaVegneAv ->
                paaVegneAv.periodeId shouldBe UUID.fromString(newArbeidssokerperiodeId)
            }
        }
    }

    @Test
    fun `Returnerer 404 når arbeidssokerperiode ikke finnes ved oppdatering av arbeidssokerperiodeId`() {
        val nonExistentId = UUID.randomUUID().toString()
        val updateRequest =
            OppdaterArbeidssokerperiodeIdRequest(
                id = nonExistentId,
                arbeidssokerperiodeId = UUID.randomUUID().toString(),
            )

        mockMvc
            .perform(
                MockMvcRequestBuilders
                    .put("/api/v1/flex/arbeidssokerperioder/oppdater-arbeidssokerperiode-id")
                    .header(
                        "Authorization",
                        "Bearer ${skapAzureJwt("flex-internal-frontend-client-id", "99999999999")}",
                    ).contentType(MediaType.APPLICATION_JSON)
                    .content(updateRequest.serialisertTilString()),
            ).andExpect(MockMvcResultMatchers.status().isNotFound)
    }

    private fun hentArbeidssokerperioder(): String =
        mockMvc
            .perform(lagMockMvcRequest())
            .andExpect(MockMvcResultMatchers.status().isOk)
            .andReturn()
            .response.contentAsString

    private fun oppdaterArbeidssokerperiodeTom(request: OppdatertVedtaksperiodeTomRequest) {
        mockMvc
            .perform(
                MockMvcRequestBuilders
                    .put("/api/v1/flex/arbeidssokerperioder/oppdater-tom")
                    .header(
                        "Authorization",
                        "Bearer ${skapAzureJwt("flex-internal-frontend-client-id", "99999999999")}",
                    ).contentType(MediaType.APPLICATION_JSON)
                    .content(request.serialisertTilString()),
            ).andExpect(MockMvcResultMatchers.status().isNoContent)
    }

    private fun oppdaterArbeidssokerperiodeFom(request: OppdatertVedtaksperiodeFomRequest) {
        mockMvc
            .perform(
                MockMvcRequestBuilders
                    .put("/api/v1/flex/arbeidssokerperioder/oppdater-fom")
                    .header(
                        "Authorization",
                        "Bearer ${skapAzureJwt("flex-internal-frontend-client-id", "99999999999")}",
                    ).contentType(MediaType.APPLICATION_JSON)
                    .content(request.serialisertTilString()),
            ).andExpect(MockMvcResultMatchers.status().isNoContent)
    }

    private fun oppdaterArbeidssokerperiodeId(request: OppdaterArbeidssokerperiodeIdRequest) {
        mockMvc
            .perform(
                MockMvcRequestBuilders
                    .put("/api/v1/flex/arbeidssokerperioder/oppdater-arbeidssokerperiode-id")
                    .header(
                        "Authorization",
                        "Bearer ${skapAzureJwt("flex-internal-frontend-client-id", "99999999999")}",
                    ).contentType(MediaType.APPLICATION_JSON)
                    .content(request.serialisertTilString()),
            ).andExpect(MockMvcResultMatchers.status().isNoContent)
    }

    private fun lagMockMvcRequest(): MockHttpServletRequestBuilder =
        MockMvcRequestBuilders
            .post("/api/v1/flex/arbeidssokerperioder")
            .header("Authorization", "Bearer ${skapAzureJwt("flex-internal-frontend-client-id", "99999999999")}")
            .contentType(MediaType.APPLICATION_JSON)
            .content(FlexInternalRequest(FNR).serialisertTilString())
}

fun FellesTestOppsett.skapAzureJwt(
    subject: String,
    navIdent: String,
) = buildAzureClaimSet(
    subject = subject,
    claims = hashMapOf("NAVident" to navIdent),
)

fun FellesTestOppsett.buildAzureClaimSet(
    subject: String,
    issuer: String = "azureator",
    audience: String = "flex-arbeidssokerregister-oppdatering-client-id",
    claims: HashMap<String, String> = hashMapOf(),
): String =
    server.token(
        subject = "Test",
        issuerId = issuer,
        clientId = subject,
        audience = audience,
        claims = claims,
    )

fun MockOAuth2Server.token(
    subject: String,
    issuerId: String = "selvbetjening",
    clientId: String = UUID.randomUUID().toString(),
    audience: String = "loginservice-client-id",
    claims: Map<String, Any> = mapOf("acr" to "Level4"),
): String =
    this
        .issueToken(
            issuerId,
            clientId,
            DefaultOAuth2TokenCallback(
                issuerId = issuerId,
                subject = subject,
                audience = listOf(audience),
                claims = claims,
                expiry = 3600,
            ),
        ).serialize()
