# Restart PaaVegneAv from new applications

## Problem

After a `BRUKER` stop, `sykepengesoknad-backend` deletes the later søknader in the vedtaksperiode.
It makes them again after a korrigerende søknad changes the answer, or after an administrator processes the
vedtaksperiode again (`documentation/application-architecture.md`, section 2.9).
`SykepengesoknadService.behandleBekreftelse` ignores korrigerende søknader, and `behandleVedtaksperiode` ignores
FREMTIDIG søknader for a known vedtaksperiode. Thus no PaaVegneAv `Start` is sent, and an administrator must use Flow F.
A korrigerende søknad that changes the answer to "No" is also ignored, so the responsibility is not stopped.
In Flow F, `oppdater-arbeidssokerperiode-id` and `oppdater-tom` have the issues I4, I5 and I6.

## Goal

- A korrigerende SENDT søknad that changes `fortsattArbeidssoker` from `false` to `true` after a `BRUKER` stop must send
  PaaVegneAv `Start`, and then a `Bekreftelse` for the korrigerende søknad.
- A korrigerende SENDT søknad that changes `fortsattArbeidssoker` from `true` to `false` must give the same result as a
  first "No" answer: `AvsluttetAarsak.BRUKER` and PaaVegneAv `Stopp`.
- Each processed korrigerende søknad must have a `periodebekreftelse` row, also when it sends no message.
- A FREMTIDIG søknad for a known vedtaksperiode must send PaaVegneAv `Start` when the row has a `BRUKER` stop and
  `SykepengesoknadDTO.opprettet` is after `sendtAvsluttet`. In all other cases it must do nothing.
- A restart from a søknad must only occur when the registry period is live: `avsluttetMottatt` is null, and
  `ArbeidssokerregisterClient` returns exactly one active period with the stored id.
- A successful restart must set `sendtPaaVegneAv` and clear `sendtAvsluttet` and `avsluttetAarsak`.
- Flow D must keep its guards, its PaaVegneAv `Start`, its grace and its `StartStoppMelding`.
- Each PaaVegneAv `Start` from a restart must use the full grace:
  `beregnGraceMS(vedtaksperiodeTom, SOKNAD_DEAKTIVERES_ETTER_MAANEDER)`, as in Flow A.
- `AvsluttetAarsak.AVSLUTTET_PERIODE` and `AvsluttetAarsak.UTGAATT` must stay terminal. No søknad restarts them.
- First-time starts in Flow A, and SENDT handling of søknader that are not korrigerende, must keep their current
  behavior.
- I4: `oppdater-arbeidssokerperiode-id` must save the registry id and send PaaVegneAv `Start` in one database
  transaction. A failed send, also for an id that is not a UUID, must leave the row unchanged.
- I4: A successful `oppdater-arbeidssokerperiode-id` call must set `sendtPaaVegneAv`, and clear `avsluttetMottatt`,
  `avsluttetTidspunkt`, `sendtAvsluttet` and `avsluttetAarsak`. The grace must be the full grace from `beregnGraceMS`.
- I5: `oppdater-tom` must send PaaVegneAv `Start` with the full grace from `beregnGraceMS` and the new `tom` when the
  responsibility is active. The save and the send must run in one database transaction.
- I5: `oppdater-tom` must send no PaaVegneAv `Start` when the responsibility is not active.
- I6: Each Flow F transaction must take `ArbeidssokerperiodeRepository.lockForFnr` before it reads the row for update.

## Scope

- In scope: `SykepengesoknadService.behandleVedtaksperiode`, `behandleBekreftelse` and a new restart method that they
  share.
- In scope: `FlexInternalController.updateArbeidssokerperiodeId`, `FlexInternalController.updateVedtaksperiodeTom` and
  new `@Transactional` service methods for them.
- In scope: affected tests and `documentation/application-architecture.md`.
- Out of scope: database migrations and new tables. `sendtAvsluttet`, `avsluttetAarsak`, `avsluttetMottatt` and
  `SykepengesoknadDTO.opprettet` give the necessary state.
- Out of scope: tracking of processed FREMTIDIG søknad ids. The `opprettet` condition ignores søknader from before the
  stop, also when they are delivered again.
- Out of scope: changes to Flow D, including the latest-row and four-month guards and the grace.
- Out of scope: a remaining-grace calculation. All restarts use the full grace (see Notes).
- Out of scope: a restart after a `BRUKER` stop when the registry period has also ended. Flow D does not restart a row
  with `sendtAvsluttet`, and a søknad finds no live period. An administrator uses Flow F.
- Out of scope: korrigerende søknader without a `periodebekreftelse` for `korrigerer`. They are logged and ignored, as
  today.
- Out of scope: a new `Bekreftelse` when a korrigerende søknad keeps the answer "Yes". The original `Bekreftelse` is
  already sent.
- Out of scope: `oppdater-fom`. `fom` does not affect the grace period.
- Out of scope: validation of the registry id with HTTP 400. The rollback is sufficient for an internal tool.
- Out of scope: Kafka topics, keys, message formats, HTTP contracts, dependencies and NAIS configuration.

## Approach

Use the stop fields that the database already has as the restart state. A row has active responsibility when
`sendtAvsluttet` and `avsluttetMottatt` are both null.
The korrigerende søknad is the first and most exact signal of a changed answer, because it comes before the new
FREMTIDIG søknader. Compare it with the `periodebekreftelse` of the søknad that it corrects.
A new FREMTIDIG søknad after a `BRUKER` stop is the fallback signal. It covers the administrator reprocessing and the
cases where the korrigerende søknad could not restart.
Flow D keeps its `Start`, because a registry restart sometimes makes no new FREMTIDIG søknad.
All restarts use the full grace from `beregnGraceMS`, so no restart needs a new grace calculation.
All paths run inside the existing transaction and lock, so a send failure rolls back the state change.

## Steps

1. Add a restart method to `SykepengesoknadService`. It checks that the registry period is live, sends PaaVegneAv
   `Start` with the full grace, and saves the row with `sendtPaaVegneAv` set and the `BRUKER` stop fields cleared.
   If the registry period is not live, it logs a warning and changes nothing.
2. Change `SykepengesoknadService.behandleVedtaksperiode`. For a known vedtaksperiode, call the restart method only
   when `avsluttetAarsak == BRUKER` and `opprettet` (Europe/Oslo) is after `sendtAvsluttet`.
3. Change `SykepengesoknadService.behandleBekreftelse` for korrigerende søknader:
   1. Read the `arbeidssokerperiode` row and skip a søknad id that has a `periodebekreftelse` row, as for other
      søknader.
   2. Read the `periodebekreftelse` for `korrigerer`. If it does not exist, log and stop.
   3. Save a `periodebekreftelse` for the korrigerende søknad.
   4. If the søknad is avsluttende, stop.
   5. If the answer changes from `false` to not `false` and `avsluttetAarsak == BRUKER`, call the restart method. If
      the restart succeeds, send a `Bekreftelse` for the korrigerende søknad.
   6. If the answer changes from not `false` to `false` and the responsibility is active, save `BRUKER` with
      `lagreAvsluttetAarsak` and send PaaVegneAv `Stopp`.
4. Move the Flow F changes into `@Transactional` service methods (I4, I5, I6). Each method takes `lockForFnr` for the
   `fnr` of the row, and then reads the row again. Both methods use `beregnGraceMS` with the stored or new
   `vedtaksperiodeTom`.
5. Add focused regression cases:
   - `PeriodebekreftelseIntegrationTest`: "No" to "Yes" after `BRUKER`, "Yes" to "No", unchanged answer, avsluttende
     korrigerende søknad, missing original `periodebekreftelse`, a correction of a correction, a registry period that
     is not live, and rollback after a failed send. The restart case must assert the full grace.
   - `VedtaksperiodeIntegrationTest`: a new FREMTIDIG søknad after `BRUKER`, a søknad from before the stop, an active
     row, `AVSLUTTET_PERIODE`, `UTGAATT`, a registry end, and a FREMTIDIG søknad after a correction restart.
   - `FlexInternalControllerIntegrationTest` and `ArbeidssokerperiodeLockIntegrationTest`: I4, I5 and I6.
6. Update `documentation/application-architecture.md`. Change Flows A, B and F, sections 2.8, 2.9 and 5,
   invariants 16, 24 and 31, and the glossary.
   Invariant 16 must say that a korrigerende søknad sends a message only when it changes the answer on a søknad that
   is not avsluttende.
   Invariant 24 must say that each restart sets `sendt_paavegneav` and clears the stop fields that apply.
7. Run the affected tests and `./gradlew ktlintCheck`. Follow `.github/instructions/tests.instructions.md`.
   Expected result: all cases from step 5 pass, and the existing tests pass without changes to their expected
   results.
8. Deploy the application through the existing deployment process. Expected result: korrigerende søknader and new
   FREMTIDIG søknader after a `BRUKER` stop send PaaVegneAv `Start`, and Flow D continues to forward `START`.

## Notes

- Use the glossary in `documentation/application-architecture.md` for project terms.
- `SykepengesoknadDTO.opprettet` is a `LocalDateTime` in Europe/Oslo time (confirmed). Convert it with the
  `Europe/Oslo` zone before the comparison with `sendtAvsluttet`.
- PAW uses a `Bekreftelse` only when this service has sent PaaVegneAv `Start` for the registry period (confirmed).
  Step 3 must therefore send the `Bekreftelse` only after a successful restart. If the restart sends no `Start`, step 3
  must send no `Bekreftelse`.
- The user approved the changes to invariants 16 and 24.
- A `BRUKER` stop is recorded only for the row of the vedtaksperiode. A new vedtaksperiode makes a new row through
  Flow A, as today.
- All restarts use the full grace from `beregnGraceMS`, as Flow A does (user decision). Reasons: PAW gives little
  attention to `graceMs`, and a new søknad is valid for 4 months before it expires. A fixed grace also removes the
  need for a remaining-grace calculation.
- A late restart, for example from a late korrigerende søknad, gives a grace that ends after the original 4-month
  limit for the vedtaksperiode. This is accepted, because PAW gives little attention to `graceMs`.
- PAW matches on the registry period id. A new PaaVegneAv `Start` from the same `loesning` replaces the old one.
- A manual id update starts responsibility also after `AVSLUTTET_PERIODE` or `UTGAATT`, as it does today. An
  administrator uses it deliberately.
- Kafka sends and database commits are not atomic. Keep the existing send-before-commit boundary.
- Issues I4, I5 and the Flow F part of I6 come from `tasks/fix-architecture-review-issues.md`.

## Progress

Replace ⬜ with ✅ when a step is done.

| Step | Task                                         | Status |
|------|----------------------------------------------|--------|
| 1    | Add shared restart method                    | ⬜      |
| 2    | Restart from new FREMTIDIG søknader          | ⬜      |
| 3    | Handle korrigerende søknader                 | ⬜      |
| 4    | Make Flow F transactional and locked         | ⬜      |
| 5    | Add focused regression cases                 | ⬜      |
| 6    | Update application architecture              | ⬜      |
| 7    | Verify affected behavior                     | ⬜      |
| 8    | Deploy the application                       | ⬜      |
