# HANDOFF — Finance App (Finance Manager)

## Goal and current direction
Android/Kotlin app that books bank SMS alerts into an offline ledger. Current direction
(2026-12-26): cover more ways of paying, run everything from payday to payday, and answer
"what did I spend today, where does it go, what is safe to spend". **The app is for anyone,
not only its owner**: personal facts are settings with sensible defaults, never fixed rules.

## Status now
- **New code under the old version number, 2.7.1 (17): built and unit-tested, not yet seen
  on a phone.** Auto pays, payday setting, safe
  to spend, monthly saving, new widget, category fix from the list. Uncommitted.
- **Power-saving catch-up: built, unit-tested, APK built (v2.8.0). Not yet verified on a
  device in saver mode** — owner to test.
- **ML dataset + CRF (`ml/`): done for round one.** The set has 1,183 real scrubbed
  messages, 476 of them testable gold, plus 21,090 synthetic, over 57 bank groups. The
  CRF is trained, and the report is at `ml/reports/report.md`. On held-out banks it gets
  AMOUNT 98% and PAYEE 71% anchored recall, with rules at 24% for PAYEE.
  Transaction-vs-not is 91% accurate, and 28 of 476 non-transactions were called
  transactions. No app integration.

## Decisions that still hold
- Keep version 2.7.1 / code 17 until the owner says otherwise (2026-12-26): they do not want
  a version change. The database still moves v9 -> v10 on first open; checked with a filled v9
  copy, every row kept. An older APK cannot open the data after that.
- Cycles start on payday by one rule, `CycleBackfill.derive`, used by screens, budgets, alerts
  and widget. A salary up to 4 days early starts the cycle; a late one does not move it.
  Payday is `cycle_state.paydayDay`: 0 = last weekday, 1-31 = that date. Rejected: starting
  on the first message after payday (it was often days late).
- A cycle is called after the month most of it falls in: start day 16 or later = next month.
- Auto pays: noticed at set-up, then followed. No warning before a payment, by the owner's
  choice. List is a trial with an off switch in Settings.
- First message of a new kind still needs one tap in the Inbox, then books itself.
- Safe to spend: ordinary days keep their usual (median week) cost, big days share the rest.
  Savings: transfers in count as saved; other money received there covers payments first.
- Owner's own set-up, to be entered in Settings: last weekday, 4,000 a month into Union,
  weekends. ICICI is daily spending. The account always comes from the bank's message.
- Catch-up reads the inbox with READ_SMS (reverses the old "RECEIVE_SMS only" choice).
  Reason: OEM power-saving modes drop SMS_RECEIVED broadcasts; the inbox is the only place
  the message survives. No INTERNET, so data still cannot leave the phone.
- Dedupe via a `seen_messages` table (schema v9): SHA-256 of sender+body, plus the
  network sent-time in seconds. Both live receiver and scan claim through `MessageGate`.
  Rejected: timestamp watermark only (out-of-order messages slip or double).
- Scan triggers: app comes to foreground, power saver switched off (runtime receiver),
  and right after READ_SMS is granted. Rejected for now: boot, periodic WorkManager.
- First scan: from newest processed SMS txn/tray item minus 1 day, capped at 30 days.
  Later scans: from the last scan minus 10 minutes. Messages already on the ledger or in
  the tray by exact text are skipped (covers pre-v9 history).
- Recovered messages: one summary notification, not one per payment.
- ML: CRF first (sklearn-crfsuite), real public samples + ~30 synthetic variants per
  template, PII scrubbed to fakes, labels AMOUNT/ACCOUNT/PAYEE/DATE/TIME/BALANCE/
  AVAIL_LIMIT/REF_NO + message type, scored on held-out banks using real messages only.
  Coverage: ~30 banks, wallets/UPI apps, negatives (OTP, promo, loan offers, mandates).
  Card issuers (SBI Card, Amex as separate issuers) were not selected.
  The model will never book unattended; it would propose, the user confirms.

## Change log (newest first)
- 2026-12-26 · still 2.7.1 (first built as 2.9.0), schema v10 · auto pays (`parser/AutoPayNotice.kt`, `domain/AutoPays.kt`,
  `AutoPayAlert.kt`), ICICI/Union/SBI patterns, one cycle rule (`CycleBackfill`,
  `CycleCalculator`), `domain/SafeToSpend.kt`, widget rebuilt, day totals and category menu in
  `RecordsScreen`, settings for payday, saving and big days. Tests: `AutoPayTest`,
  `PaydayCycleTest`, `SafeToSpendTest`, `MigrationV10Test`. Corpus check: 15 of 1,183 messages
  read differently, all intended.
- 2026-11-24 · Widget now reads figures via `widget/WidgetFigures.kt` (same periods,
  rows, totals and budget lookup as the app, incl. future-dated rows); every widget redraw
  also requests an inbox catch-up. Scan treats same sender+text within a day as already
  seen (guards against phones whose date_sent differs from the radio timestamp). README
  privacy section updated for READ_SMS. Tests: `WidgetFiguresTest`, new CatchUpTest case.
- 2026-11-24 · `ml/` dataset, CRF baseline and report · `ml/smsml/*.py`, `ml/data/real.jsonl`,
  `ml/reports/`. Synthetic data and models are regenerated and gitignored.
- 2026-11-24 · Power-saving catch-up, schema v9, v2.8.0 · `domain/CatchUp.kt`,
  `domain/CatchUpAlert.kt`, `sms/InboxReader.kt`, `data/SchemaV9.kt`, `FinanceApplication.kt`,
  `MainActivity.kt`, `sms/SmsReceiver.kt`, `ui/Permissions.kt`, tests `CatchUpTest`,
  `MigrationV9Test`.
- Earlier history: see git log (v2.7.1 and before).

## Key files and docs
- Coverage and proposal doc: https://claude.ai/artifact/1D2JmCK68aNfNR8pnHpTJA
- Parser: `app/src/main/java/com/yk/finance/parser/` (RuleBasedParser, BankPatterns)
- Researched SMS evidence: `docs/bank-sms-formats.md`, test fixtures `BankFixtures.kt`
- Build: `gradle :app:testDebugUnitTest`, `gradle :app:assembleDebug` (no wrapper; system gradle)

## Open questions for the owner
- Real ICICI/Union messages for an auto pay being set up, and a Union one being taken: none
  found, so those are read loosely and marked as a guess.
- Which phone/mode showed the problem (Samsung / Xiaomi / other)? Not answered; the fix is
  OEM-independent but on-device verification is needed.

## Next steps
0. Owner: install FinanceManager-v2.7.1-new-code.apk (not the 2.9.0 one), set payday, saving and account in Settings,
   re-add the widget, and pick from the proposal for a better version.
1. Then grant SMS (incl. read), enable saver
   mode, receive a bank SMS, disable saver / open app, confirm one summary notification
   and one ledger row.
2. ML options for the owner to pick: fix label noise and add "will be debited" negatives,
   gather more banks (KVB, Ujjivan, Airtel/Paytm PB), try DistilBERT/MobileBERT on the
   same data, or wire the CRF as a propose-only fourth parser tier.
