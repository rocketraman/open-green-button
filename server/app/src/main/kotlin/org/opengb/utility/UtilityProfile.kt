package org.opengb.utility

import com.sksamuel.hoplite.Masked
import org.opengb.config.ClientAuthConfig

/**
 * Static, per-utility configuration. One profile per data custodian we integrate with.
 *
 * All URLs and credentials are global (shared across every Home Assistant instance using this
 * proxy for the given utility), which is consistent with the stateless invariant: the only state
 * that lives on the server is what all users share, not what any individual user owns.
 */
data class UtilityProfile(
  val id: String,
  val displayName: String,
  /**
   * Customer-facing brands served by this one registration — e.g. Fortis Ontario operates Algoma
   * Power, Canadian Niagara Power, etc. under a single Data Custodian and app registration. Each
   * brand is listed separately (in `/utilities` and on the landing page) under its own id, and that
   * id resolves to this profile everywhere. All OAuth and notification traffic still uses [id],
   * since that's what the custodian registered our redirect and notify URIs under.
   */
  val brands: List<UtilityBrand> = emptyList(),
  val authorizeUrl: String,
  val tokenUrl: String,
  val clientId: String,
  val clientSecret: Masked,
  /**
   * Scope string sent verbatim as the `scope` param on the authorization request, or `null` to
   * omit `scope` entirely — in which case (RFC 6749 §3.3) the utility applies the scope fixed at
   * registration time. Set to `null` for custodians (e.g. Kentucky Utilities) that reject an
   * explicit `scope` with `invalid_scope`; record what they registered in [registeredScope].
   */
  val defaultScope: String? = null,
  /**
   * The scope of record shown to the customer on the consent screen (plain-English bullets +
   * verbatim string) and persisted when the utility doesn't echo a granted scope. It's what
   * actually applies whether we send it or the utility falls back to its registration default, so
   * it's the display/persistence source of truth. Defaults to [defaultScope] (DRY — utilities that
   * send a scope never repeat it); set explicitly only when [defaultScope] is `null`. Empty only
   * when a profile configures neither, a misconfiguration that renders as nothing.
   */
  val registeredScope: String = defaultScope ?: "",
  /**
   * How the `scope` param on the refresh_token grant is populated, decoupled from [defaultScope]
   * (the authorize scope). Defaults to [RefreshScope.Granted] — replay whatever the utility granted.
   * See [RefreshScope] for the modes and their HOCON syntax.
   */
  val refreshScope: RefreshScope = RefreshScope.Granted,
  /**
   * How far back the client backfills usage on the *initial* authorization, expressed as a
   * human-friendly window (`2y`, `6m`, `90d`). Surfaced to the Home Assistant client in the claim
   * response (as seconds); the client uses it to compute `published-min` on the first fetch.
   *
   * Per-utility because retention and the volume a utility will serve on a first pull vary — some
   * may not support 2 years. This is the single source of truth for the backfill window; the
   * client only falls back to its own default when an entry predates this field. Distinct from the
   * OAuth-scope `HistoryLength` preference (which asks the *utility* how much to authorize) — see
   * utilities.conf; for the test-lab harness the scope value isn't accepted, so this is the
   * effective control.
   */
  val initialHistory: String = "2y",
  /**
   * How often the Home Assistant client polls `/proxy/usage` for freshly-published data, as a
   * human-friendly window (`1d`, `12h`, `6h`). Surfaced to the client in the claim response (as
   * seconds); it drives the coordinator's `update_interval`.
   *
   * Per-utility because publish cadence and how aggressively a custodian tolerates polling vary.
   * Default `1d` — utilities publish interval data on a multi-hour-to-multi-day lag, so a daily
   * poll captures everything without hammering the resource server. The client falls back to its
   * own default only when an entry predates this field.
   */
  val pollInterval: String = "1d",
  /** Where the utility POSTs notifications. The proxy registers this URL at app submission time. */
  val notificationPath: String = "/notify/$id",
  val tokenAuthStyle: TokenAuthStyle = TokenAuthStyle.HTTP_BASIC,
  /**
   * Per-utility TLS client-authentication (mTLS) override. Present ⇒ connections to this utility
   * present *this* keystore instead of the default [org.opengb.config.AppConfig.clientAuth]. Use it
   * for custodians whose cert requirements differ (e.g. a cert they issue rather than our
   * self-signed default). Absent / no keystore ⇒ fall back to the default block.
   */
  val clientAuth: ClientAuthConfig? = null,
  /**
   * Set for a utility whose Green Button service is hosted by UtilityAPI: the registration's API
   * token, used to keep its meters enrolled in ongoing monitoring. See [UtilityApiConfig].
   */
  val utilityApi: UtilityApiConfig? = null,
  val quirks: UtilityQuirks = UtilityQuirks(),
) {
  /** [initialHistory] parsed to seconds. Throws if the configured spec is malformed. */
  val initialHistorySeconds: Long
    get() = parseHistoryWindowSeconds(initialHistory)

  /** [pollInterval] parsed to seconds. Throws if the configured spec is malformed. */
  val pollIntervalSeconds: Long
    get() = parseHistoryWindowSeconds(pollInterval)
}

/** A brand listed under a parent [UtilityProfile]. See [UtilityProfile.brands]. */
data class UtilityBrand(val id: String, val displayName: String)

enum class TokenAuthStyle {
  /** HTTP Basic header carrying client_id:client_secret. */
  HTTP_BASIC,

  /** client_id and client_secret as form params in the body. */
  FORM_BODY,
}

/**
 * Per-utility flags that escape-hatch around spec deviations. Add booleans here as we encounter
 * non-conforming behaviour in the wild; do NOT add behaviour-changing logic to the registry itself.
 */
data class UtilityQuirks(
  val sendsRefreshTokenOnRefresh: Boolean = true,
  val requiresClientCredentialsForMetadata: Boolean = false,
  /**
   * Override the ESPI date-range query-parameter base name this utility's resource server
   * actually honors for incremental retrieval, e.g. `"updated"` to send `updated-min`/
   * `updated-max` instead of the spec-default `published-min`/`published-max`.
   *
   * Escape hatch for a utility whose interval resources genuinely carry a stale `<published>`
   * timestamp (e.g. resource-creation time) rather than data-availability time, which would make
   * `published-min` filter out every interval on an incremental (recent-window) poll. Before
   * setting this for a utility, confirm with a DIRECT probe (bypassing our own client — an
   * HA-side cursor bug can produce the same 0-reading symptom) that `updated-min` genuinely
   * scopes to the requested window and doesn't just return the full history regardless of it —
   * see the Burlington Hydro investigation (2026-07-08, docs/utilities/burlington-incremental-
   * issue.md) for a case where it looked like the fix but turned out not to be: a properly
   * scoped `updated-min` probe returned an IDENTICAL reading count/date-range whether the window
   * was 4 days or 2 years wide, meaning it wasn't filtering at all — using it for periodic
   * polling would have pulled the entire history on every poll. Null (default) ⇒ spec-default
   * `published`.
   */
  val dateFilterParam: String? = null,
  /**
   * Wire format for the ESPI date-filter *values* this utility's resource server keys its prepared
   * batches on. Default [DateFilterFormat.INSTANT] is the spec form and what every synchronous
   * custodian gets.
   *
   * Exists for custodians that answer the batch request with **202 Accepted** (ESPI asynchronous
   * batch delivery) and then name the prepared dataset under a URL of their OWN choosing — one
   * they canonicalize from what we asked for. This asks in the custodian's canonical form. See
   * [sendsPublishedMax], which travels with this.
   *
   * THIS DOES NOT RESOLVE THE 202. It was introduced on the theory that a request only matches
   * the prepared batch if it is spelled the custodian's way, and that asking in ours enqueued a
   * fresh job on every poll. That was refuted on Alectra (open-green-button-homeassistant
   * issues/10): 252 byte-identical requests over 33 hours all returned 202. The subscription-level
   * batch URL is an enqueue endpoint that never serves the dataset; the prepared data is collected
   * from the per-UsagePoint resources beneath it — see `resourcePath` in
   * [org.opengb.routes.ProxyUsage]. Do not set this on a utility as a remedy for a 202 loop.
   *
   * What remains is a single observation: Alectra (Savage Data) POSTed a BatchList to
   * /notify/alectra on 2026-08-06T20:31:01Z naming
   * `…/Batch/Subscription/{id}?published-min=2024-08-07` in answer to a request whose actual
   * published-min was `2024-08-06T20:19Z` and which also carried a published-max: date only, no
   * `-max`, and rounded UP to the next whole day. The date filter also rides on the
   * per-UsagePoint fetches, and whether the custodian keys THOSE on the canonical form — or
   * whether the rounding is a ceiling at all rather than an off-by-one we've misread — is
   * untested. Alectra keeps the setting only for that reason.
   *
   * KNOWN COST of the ceiling: it moves `-min` FORWARD by up to a day, which eats into the one-day
   * overlap the client leaves on an incremental poll to catch late-published corrections — in the
   * worst case reducing that margin to nothing. With no demonstrated benefit to set against it,
   * drop the setting once a per-UsagePoint fetch is shown to work in the spec
   * [DateFilterFormat.INSTANT] form; if the custodian turns out to floor rather than ceiling,
   * prefer flooring, which spends margin in the safe direction.
   */
  val dateFilterFormat: DateFilterFormat = DateFilterFormat.INSTANT,
  /**
   * Whether to send the `-max` half of the ESPI date-range filter at all. Default `true` (spec
   * behaviour). Set `false` for a custodian that drops it when canonicalizing an asynchronous
   * batch request — sending a half the custodian discards guarantees our URL never matches the
   * batch it prepared. Companion to [dateFilterFormat]; the two were observed together and only
   * make sense together.
   *
   * Safe to turn off: the `-max` bound only ever excluded future-dated readings, which no
   * custodian publishes (see the clamp in [org.opengb.proxy.UsageClient]), so omitting it widens
   * the window to "everything published since `-min`" — which is what an incremental poll wants.
   */
  val sendsPublishedMax: Boolean = true,
  /**
   * The custodian sends the ReadingType `powerOfTenMultiplier` with the wrong sign: the raw
   * reading is scaled UP by 10^n, so the real quantity is value ÷ 10^n rather than the spec's
   * value × 10^n. Enbridge Gas reports a 538 m³ month as `538000` at multiplier `3`.
   *
   * A positive multiplier is read as negative; zero and negative ones are left alone. So this
   * keeps reading the feed right if the custodian fixes it (sending `-3`) before the quirk is
   * switched off — a window in which a plain sign flip would break it. The cost of that: a
   * custodian with this quirk can't also send a genuinely positive multiplier, and none does.
   *
   * The proxy never parses ESPI, so this does nothing here. Like every client quirk (see
   * [clientQuirks]) it's forwarded to the Home Assistant client as an `OpenGB-Quirks` token on
   * every `/proxy/usage` response, and the client applies it as it parses. It lives here rather
   * than in the client so it can be switched off without waiting on users to update.
   */
  val invertUsageIfPositiveMultiplier: Boolean = false,
  /**
   * [invertUsageIfPositiveMultiplier] for the UsageSummary cost line items instead: each line's
   * `<measurement><powerOfTenMultiplier>` is read as negative when positive. Enbridge Gas reports
   * a $35.03 bill as `35030` at `3`. Separate because a custodian can get one right and not the
   * other.
   */
  val invertCostIfPositiveMultiplier: Boolean = false,
  /**
   * The custodian sends IntervalReading `<cost>` in 1/1,000 of the currency unit instead of
   * ESPI's 1/100,000, so read literally every interval cost is 100× too small. Alectra reports
   * 13¢ of energy as `<cost>130</cost>` (open-green-button-homeassistant issues/33). Nothing in the
   * feed says which scale is in use, so this has to be named per utility.
   */
  val intervalCostInThousandths: Boolean = false,
  /**
   * The custodian's UsageSummary detail lines carry the meter's register — "Previous Meter Read",
   * "Current Meter Read", the two read dates, and the atmospheric adjustment factor — and those are
   * a better usage source than its IntervalReadings. Enbridge Gas reads most meters by hand every
   * other month: its IntervalReadings stop months before its bills do and are never revised when an
   * actual read corrects an estimate, while the bills' register chains without gaps.
   *
   * The lines are Enbridge's own notes, not ESPI: their wording, unit codes, epoch-date values and
   * correction-bill layout are Enbridge's, so the quirk is named for it. Another utility with
   * register lines of its own gets its own quirk and parser. The client only parses them under this
   * quirk; matching the note text alone would let a cosmetic rename at any utility change how its
   * usage is read.
   */
  val enbridgeMeterReads: Boolean = false,
  /**
   * A UsageSummary's `billLastPeriod` (and its "New Charges This Period" / "Total Amount Due"
   * lines) is the whole bill, including charges for services that aren't this usage point's, so
   * the client prices each bill from its itemized charge lines instead. Burlington Hydro bills
   * Halton Region water every other month on the same bill: a $187.73 electricity bill arrives
   * with `billLastPeriod` = $502.29 and no line item for the $314.56 of water. Nothing in the feed
   * marks those months; only the H.S.T. line, 13% of the electricity charges alone, gives it away.
   */
  val summaryCostFromItemizedCharges: Boolean = false,
  /**
   * The custodian publishes one meter's consumption as two series of different interval length,
   * 15-minute and hourly, so adding the series of a flow direction together doubles its usage. LG&E
   * does this (open-green-button-homeassistant issues/47). The client uses one length per hour: the
   * finest that covers the hour. Nothing in the feed marks the second series as a repeat, and two
   * channels metered at different lengths would look the same, so this has to be named per utility.
   */
  val duplicateIntervalLengths: Boolean = false,
) {
  /** Quirks the HA client has to apply itself (it parses the ESPI), as `OpenGB-Quirks` tokens. */
  val clientQuirks: List<String>
    get() =
      listOfNotNull(
        CLIENT_QUIRK_INVERT_USAGE_IF_POSITIVE_MULTIPLIER.takeIf { invertUsageIfPositiveMultiplier },
        CLIENT_QUIRK_INVERT_COST_IF_POSITIVE_MULTIPLIER.takeIf { invertCostIfPositiveMultiplier },
        CLIENT_QUIRK_INTERVAL_COST_IN_THOUSANDTHS.takeIf { intervalCostInThousandths },
        CLIENT_QUIRK_ENBRIDGE_METER_READS.takeIf { enbridgeMeterReads },
        CLIENT_QUIRK_SUMMARY_COST_FROM_ITEMIZED_CHARGES.takeIf { summaryCostFromItemizedCharges },
        CLIENT_QUIRK_DUPLICATE_INTERVAL_LENGTHS.takeIf { duplicateIntervalLengths },
      )
}

/** `OpenGB-Quirks` token for [UtilityQuirks.invertUsageIfPositiveMultiplier]. */
const val CLIENT_QUIRK_INVERT_USAGE_IF_POSITIVE_MULTIPLIER: String = "invertUsageIfPositiveMultiplier"

/** `OpenGB-Quirks` token for [UtilityQuirks.invertCostIfPositiveMultiplier]. */
const val CLIENT_QUIRK_INVERT_COST_IF_POSITIVE_MULTIPLIER: String = "invertCostIfPositiveMultiplier"

/** `OpenGB-Quirks` token for [UtilityQuirks.intervalCostInThousandths]. */
const val CLIENT_QUIRK_INTERVAL_COST_IN_THOUSANDTHS: String = "intervalCostInThousandths"

/** `OpenGB-Quirks` token for [UtilityQuirks.enbridgeMeterReads]. */
const val CLIENT_QUIRK_ENBRIDGE_METER_READS: String = "enbridgeMeterReads"

/** `OpenGB-Quirks` token for [UtilityQuirks.summaryCostFromItemizedCharges]. */
const val CLIENT_QUIRK_SUMMARY_COST_FROM_ITEMIZED_CHARGES: String = "summaryCostFromItemizedCharges"

/** `OpenGB-Quirks` token for [UtilityQuirks.duplicateIntervalLengths]. */
const val CLIENT_QUIRK_DUPLICATE_INTERVAL_LENGTHS: String = "duplicateIntervalLengths"

/** Wire format for ESPI date-filter values. See [UtilityQuirks.dateFilterFormat]. */
enum class DateFilterFormat {
  /** ISO 8601 instant, e.g. `2024-08-06T20:19:33Z` — the ESPI spec form. */
  INSTANT,

  /** Date only, rounded UP to the next whole UTC day, e.g. `2024-08-07`. */
  DATE_CEILING,
}

data class UtilitiesConfig(val utilities: List<UtilityProfile> = emptyList())
