# Support edits of the vedtaksperiode from `sykepengesoknad-backend`

## Problem

`sykepengesoknad-backend` will be able to change the `fom` and `tom` of an FTA vedtaksperiode. This service has no
endpoint that `sykepengesoknad-backend` can call. `oppdater-fom` and `oppdater-tom` in `FlexInternalController` accept
only `flex-internal-frontend`, change one date for each call and find the row by the internal `arbeidssokerperiode.id`.
`SykepengesoknadService.behandleBekreftelse` stops the responsibility only when `soknad.tom == vedtaksperiodeTom`, and
it fixes this decision when the søknad is processed. Thus a changed `tom` or `fom`, and new søknader before or after
the existing søknader, give wrong or missing PaaVegneAv messages.

## Goal

- `sykepengesoknad-backend` must be able to set `vedtaksperiodeFom` and `vedtaksperiodeTom` for a vedtaksperiode id
  in one HTTP call. No other machine client must have access to the endpoint.
- The endpoint must save the dates and send the PaaVegneAv messages in one database transaction, under
  `ArbeidssokerperiodeRepository.lockForFnr`. A failed send must leave the row unchanged.
- A call with the dates that the row already has must change nothing and send no message.
- The responsibility must end with `AvsluttetAarsak.AVSLUTTET_PERIODE` and PaaVegneAv `Stopp` when the SENDT søknader
  cover each day from `vedtaksperiodeFom` to `vedtaksperiodeTom`. The order in which the søknader arrive must not
  change the result.
- An edit that leaves days without coverage must restart a row with a `BRUKER` or `AVSLUTTET_PERIODE` stop, when the
  registry period is live. The restart must use the method and the full grace from `restart-paa-vegne-av`.
- An edit that makes the period covered must stop an active responsibility with `AVSLUTTET_PERIODE` and PaaVegneAv
  `Stopp`.
- An edit that changes `tom` on a row with active responsibility, and leaves days without coverage, must send PaaVegneAv
  `Start` with the full grace from `beregnGraceMS` and the new `tom`.
- `AvsluttetAarsak.UTGAATT` must stay terminal. The endpoint only saves the dates for such a row.
- Flow B must send a `Bekreftelse` or a PaaVegneAv `Stopp` only when `sendtAvsluttet` is null. It must save the
  `periodebekreftelse` row in all cases.
- `oppdater-fom` and `oppdater-tom` in `FlexInternalController` must follow the same rules as the new endpoint.
- Rows with `periodebekreftelse` rows from before this task must keep the current `soknad.tom == vedtaksperiodeTom`
  rule.

## Scope

- In scope: a Flyway migration that adds `soknad_fom` and `soknad_tom` to `periodebekreftelse`, and the fields in
  `Periodebekreftelse`.
- In scope: a coverage function, `SykepengesoknadService.behandleBekreftelse` and a new `@Transactional` service method
  for date edits.
- In scope: a new controller for `sykepengesoknad-backend`, and `FlexInternalController.updateVedtaksperiodeFom` and
  `updateVedtaksperiodeTom`.
- In scope: the inbound `accessPolicy` rule for `sykepengesoknad-backend` in `nais/app/naiserator.yaml`.
- In scope: affected tests and `documentation/application-architecture.md`.
- Out of scope: the changes in `sykepengesoknad-backend`. The Flex team makes them in that repository.
- Out of scope: a backfill of `soknad_fom` and `soknad_tom` for old rows. This service has no source for the dates.
- Out of scope: new fields in `PeriodebekreftelseResponse`. `flex-internal-frontend` does not need the søknad dates for
  this task.
- Out of scope: a tracking table of the søknad ids in a vedtaksperiode. Upstream does not tell this service when it
  deletes a søknad, so a list of ids can contain søknader that never become SENDT.
- Out of scope: Flow D, Flow C and Flow E. They read the stored `vedtaksperiodeTom` and need no change.
- Out of scope: Kafka topics, keys and message formats, and dependencies.

## Approach

Replace the "last søknad" rule with a coverage rule. A vedtaksperiode is covered when the union of
`[soknad_fom, soknad_tom]` for its `periodebekreftelse` rows includes each day from `vedtaksperiodeFom` to
`vedtaksperiodeTom`.
The rule uses only dates, so it gives the correct result after each date edit and for søknader that arrive out of
order.
One service method decides the PaaVegneAv state after an edit, so that edits from `sykepengesoknad-backend` and from an
administrator give the same result.
Flow B can use the stored dates, because `sykepengesoknad-backend` gets a success response before it publishes the
changed søknader.

## Steps

1. Add a Flyway migration with the nullable `DATE` columns `soknad_fom` and `soknad_tom` on `periodebekreftelse`. Add
   `soknadFom` and `soknadTom` to `Periodebekreftelse`.
2. Add a coverage function for an `Arbeidssokerperiode` and its `periodebekreftelse` rows. If one or more rows have no
   `soknadFom` or `soknadTom`, the function must use the legacy rule for the full vedtaksperiode. The legacy rule: the
   period is covered when a row has `avsluttendeSoknad == true`, or a row with dates has
   `soknadTom == vedtaksperiodeTom`. Reason: a vedtaksperiode with rows from before and after the migration has no
   complete date ranges.
3. In `SykepengesoknadService.behandleBekreftelse`, save `soknad.fom` and `soknad.tom` in each new
   `periodebekreftelse` row, also for korrigerende søknader. Set `avsluttendeSoknad` to `true` only when the new row
   makes the period covered.
4. Change the decision in `SykepengesoknadService.behandleBekreftelse` for søknader that are not korrigerende:
   1. If `sendtAvsluttet` is not null, send no message.
   2. If the period is covered, save `AVSLUTTET_PERIODE` with `lagreAvsluttetAarsak` and send PaaVegneAv `Stopp`.
   3. If `fortsattArbeidssoker == false`, save `BRUKER` and send PaaVegneAv `Stopp`.
   4. In all other cases, send a `Bekreftelse`.

   On the korrigerende path from `restart-paa-vegne-av`, replace the avsluttende check with the coverage function.
   Keep its other rules.
5. Add a `@Transactional` service method that takes a row, a new `fom` and a new `tom`. It takes `lockForFnr`, reads
   the row again, and stops when the dates are unchanged. Then it saves the dates and acts on the new state:
   - `UTGAATT`: no message.
   - Covered and `sendtAvsluttet` is null: save `AVSLUTTET_PERIODE` and send PaaVegneAv `Stopp`.
   - Covered and `sendtAvsluttet` is set: no message.
   - Not covered, with a `BRUKER` or `AVSLUTTET_PERIODE` stop: call the restart method from `restart-paa-vegne-av`.
   - Not covered, active responsibility and a changed `tom`: send PaaVegneAv `Start` with the full grace.
   - All other cases: no message.
6. Add a controller for `sykepengesoknad-backend` in `api/`. It uses `@ProtectedWithClaims(issuer = AZUREATOR)` and
   `ClientValidation.validateClientId` for `flex:sykepengesoknad-backend`. The request holds `vedtaksperiodeId`,
   `fom` and `tom`. It returns 204 on success, 400 when `fom` is after `tom`, and 404 when no row exists.
7. Change `FlexInternalController.updateVedtaksperiodeFom` and `updateVedtaksperiodeTom` to call the service method
   from step 5 with the stored value for the date that does not change. This replaces the `oppdater-tom` method from
   `restart-paa-vegne-av`.
8. Add `sykepengesoknad-backend` in namespace `flex` to `accessPolicy.inbound` in `nais/app/naiserator.yaml`.
9. Add focused regression cases:
   - A unit test for the coverage function: full coverage, a gap, søknader out of order, overlap from a korrigerende
     søknad, and rows without dates.
   - `PeriodebekreftelseIntegrationTest`: the last søknad arrives before an earlier søknad, a "Yes" after a stop sends
     no `Bekreftelse`, and a "No" after `AVSLUTTET_PERIODE` keeps the reason.
   - A new integration test for the controller: each case in step 5, an unchanged call, 400, 404, a caller that is not
     `sykepengesoknad-backend`, and rollback after a failed send.
   - `FlexInternalControllerIntegrationTest`: `oppdater-fom` and `oppdater-tom` follow step 5.
10. Update `documentation/application-architecture.md`. Change Flows B and F, sections 2.8, 2.9, 3, 4 and 5, the
    invariants about the avsluttende søknad, the Bekreftelse, the restart and the inbound callers, and the glossary.
    Add the new endpoint and the coverage rule.
11. Run the affected tests and `./gradlew ktlintCheck`. Follow `.github/instructions/tests.instructions.md`.
    Expected result: all cases from step 9 pass, and the existing tests pass without changes to their expected
    results, except for the cases that step 4 changes on purpose.
12. Deploy the application through the existing deployment process. Expected result: the migration runs, and
    `sykepengesoknad-backend` can call the endpoint in dev with HTTP 204.

## Notes

- Do this task after `tasks/restart-paa-vegne-av.md`. Steps 4, 5 and 7 use its restart method, its korrigerende path
  and its transactional Flow F methods.
- The user approved the Flyway migration, the new HTTP contract and the `accessPolicy` change.
- Precondition: `sykepengesoknad-backend` calls the endpoint and gets HTTP 204 before it publishes the changed or new
  søknader (user decision). If the call fails, `sykepengesoknad-backend` must retry it.
- Precondition: the søknader in a vedtaksperiode cover each day from `fom` to `tom` without gaps. Section 2.9 of the
  architecture document supports this.
- A date edit wins over the answer of the user (user decision). An edit that leaves days without coverage restarts the
  responsibility also after a `BRUKER` stop.
- Step 4.1 checks `sendtAvsluttet`, not `avsluttetMottatt`. Reason: after a registry end, Flow B must still record the
  stop, so that Flow D does not restart a finished vedtaksperiode.
- Step 4.2 comes before step 4.3, as today. A covered period ends with `AVSLUTTET_PERIODE`, also when the answer is
  "No".
- `sykepengesoknad-backend` needs an outbound `accessPolicy` rule and an Azure AD client credentials token for this
  service. The Flex team adds them in that repository.
- The legacy rule in step 2 applies only to vedtaksperioder with `periodebekreftelse` rows from before the migration.
  These vedtaksperioder end within a few months.
- A legacy vedtaksperiode with `avsluttendeSoknad == true` stays covered after an edit that extends `tom`. Thus the edit
  sends no restart. This is accepted, because legacy vedtaksperioder end within a few months.
- Testing will probably find more corner cases. Add them to this task or to a new task.

## Progress

Replace ⬜ with ✅ when a step is done.

| Step | Task                                       | Status |
|------|--------------------------------------------|--------|
| 1    | Add søknad dates to periodebekreftelse     | ⬜      |
| 2    | Add coverage function                      | ⬜      |
| 3    | Save søknad dates in Flow B                | ⬜      |
| 4    | Use coverage in Flow B                     | ⬜      |
| 5    | Add service method for date edits          | ⬜      |
| 6    | Add controller for sykepengesoknad-backend | ⬜      |
| 7    | Route Flow F date edits to service         | ⬜      |
| 8    | Allow sykepengesoknad-backend in NAIS      | ⬜      |
| 9    | Add focused regression cases               | ⬜      |
| 10   | Update application architecture            | ⬜      |
| 11   | Verify affected behavior                   | ⬜      |
| 12   | Deploy the application                     | ⬜      |
