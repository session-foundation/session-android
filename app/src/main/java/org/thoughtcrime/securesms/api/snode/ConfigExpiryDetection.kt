package org.thoughtcrime.securesms.api.snode

import kotlinx.serialization.Serializable

/**
 * Interpretation of an `expire` response: which of the requested message hashes the swarm no longer
 * holds.
 *
 * The `expire` RPC is recursive: one snode fans the request out to the whole swarm and returns a
 * `swarm` dict keyed by snode pubkey, where each entry is that snode's own answer. An entry reports
 * `updated` (hashes whose expiry row it actually modified) and `unchanged` (hashes it still holds
 * but didn't modify), so a hash in *neither* array means that snode's database has no such message.
 *
 * @see detectMissingConfigHashes for the rules, which are subtle enough to be worth reading.
 */
sealed interface ConfigExpiryReport {
    /**
     * The response can't tell us anything, and no hash may be treated as missing. Every consumer
     * treats these identically — the distinction is not a behavioural one, it exists so that a test can
     * name *which* condition it is exercising.
     *
     * That is not cosmetic. When several conditions share one value, a fixture set up for one of them
     * usually satisfies another as well, and the test then passes without touching the guard it names:
     * two tests here did exactly that, and both went green with their guard deleted. Distinct values make
     * every fixture self-isolating, because asserting the cause *is* asserting the guard ran.
     */
    sealed interface Inconclusive : ConfigExpiryReport {
        /**
         * No extension was requested, so the server omits `unchanged` by definition and the response says
         * nothing about absence whatever else it contains.
         */
        data object ExtendNotRequested : Inconclusive

        /** We asked about no hashes, so there is nothing the answer could be about. */
        data object NothingAsked : Inconclusive

        /**
         * Every sub-response was unusable — each one either `failed` or omitted `unchanged`. Distinct from
         * [ExtendNotRequested] because here we *did* ask and the swarm still told us nothing.
         */
        data object NoUsableSubResponse : Inconclusive

        /**
         * The response body couldn't be decoded at all, so detection never ran. Deliberately *not* folded
         * into [NoUsableSubResponse]: that one means the swarm answered and told us nothing, this one means
         * we failed to read what it said. Collapsing the two would reintroduce, in the type meant to
         * prevent it, exactly the ambiguity this split exists to remove.
         */
        data object ResponseUnreadable : Inconclusive
    }

    /** At least one snode gave a usable answer. [missingHashes] may be empty, meaning all healthy. */
    data class Checked(val missingHashes: Set<String>) : ConfigExpiryReport
}

/**
 * One snode's answer within a recursive `expire` response.
 *
 * [unchanged] is nullable *and that matters*: the server only includes the key at all when the
 * request set `extend` or `shorten`, so an absent key means "this response can't be used for
 * detection", whereas a present-but-empty one means "I modified everything I hold".
 */
@Serializable
class SnodeExpiryState(
    val failed: Boolean = false,
    val updated: List<String> = emptyList(),
    val unchanged: Map<String, Long>? = null,
)

/**
 * Whether an expiry check is authoritative about a group having expired, and if so what it says.
 *
 * The group keys config decides this on its own — info or members going missing drives a re-store, never
 * the banner.
 *
 * The rule is not "every keys hash is missing". It is *every keys hash is missing and this device
 * cannot put them back*, and those are one rule rather than a rule plus an override. libsession retains the
 * raw bytes of the keys messages it has loaded, and re-storing those bytes lands on the same hash without
 * being re-signed — so a device holding them, admin or member, is looking at a group it can repair rather
 * than an expired one. Flagging it would raise a banner that is false at the moment it appears.
 *
 * Which is why [canRepairKeys] is an input here and not a check the caller applies to the answer. Returning
 * "expired" for a group this device can repair, and leaving a second site to know better, would make the
 * value mean something other than its name — and no single test could pin the rule, because half of it would
 * live somewhere else.
 *
 * The result is deliberately three-valued, because this check does not supersede the existing "we
 * merged config messages and ended up with no keys at all" one — they answer different questions:
 *
 * - `true` / `false` — the group is beyond this device's reach, or it is not. Detection wins.
 * - `null` — no verdict, for one of two reasons that [groupExpiredAfterPoll] tells apart. Either
 *   detection has nothing to say, so the existing check decides: no eligible snode answered, or the device
 *   held no keys hashes to ask about, in which case no request was even sent. Silence here is *not*
 *   "nothing is missing". Or every keys hash is gone and this device holds the bytes, so the re-store
 *   round decides.
 *
 * @param keysHashes the group keys hashes that were requested — kept separate from the info and
 *  members hashes on purpose, since a flat union of the three can't be attributed back.
 * @param canRepairKeys whether this device holds the bytes of the keys messages it asked about, so it could
 *  re-store them. A fact rather than a collaborator: the caller does the asking, this rule does the deciding,
 *  and detection gains no dependency on recovery machinery.
 *
 *  A lambda so it is only consulted once the guards above have passed — answering it means taking the config
 *  lock, and on the overwhelmingly common inconclusive or all-present poll the answer cannot change the
 *  outcome. Keeping the ordering inside the rule is what stops the caller re-deriving "is this conclusive"
 *  in order to avoid the cost, which would put half the rule back at the call site.
 */
fun groupExpiredFromExpiryCheck(
    report: ConfigExpiryReport?,
    keysHashes: Set<String>,
    canRepairKeys: () -> Boolean,
): Boolean? {
    if (report !is ConfigExpiryReport.Checked || keysHashes.isEmpty()) {
        return null
    }

    if (!everyKeysHashMissing(report, keysHashes)) {
        return false
    }

    // Every keys hash is gone from the swarm. Whether that makes the group EXPIRED is a separate
    // question, and detection cannot answer it alone: expired means nobody can put them back, and
    // whether this device can is settled by the re-store attempt, not by holding the bytes.
    //
    // So when the bytes are held this DEFERS — null, no verdict — rather than answering `false`.
    // Answering false clears the flag before the repair has been tried, and if the repair then fails
    // nothing raises it again: the next expiry check, about an hour later, sees the same missing hashes,
    // the same retained bytes, and defers again. A device whose re-store permanently fails would never show
    // the banner. The verdict for this case is applied after the round instead, from its actual outcome.
    return if (canRepairKeys()) null else true
}

/**
 * Whether [report] says every one of [keysHashes] is gone from the swarm. False when it cannot say: an
 * inconclusive report, or no keys hashes asked about.
 */
fun everyKeysHashMissing(report: ConfigExpiryReport?, keysHashes: Set<String>): Boolean =
    report is ConfigExpiryReport.Checked && keysHashes.isNotEmpty() && keysHashes.all { it in report.missingHashes }

/**
 * The expired flag a group poll reports, from the three things that can answer it: the expiry check, the
 * re-store round that follows it, and the older "we merged and ended up with no keys at all" check.
 *
 * @param noKeysAfterMerge the older check, which decides only when the expiry check has nothing to say.
 * @param runRecoveryRound the re-store round, run whenever there is a report because it also puts back
 *  info and members. Returns the keys verdict it settled: true repaired, false a keys re-store failed,
 *  null none was attempted.
 * @return null to leave the flag as it stands.
 *
 * The round's verdict counts only when the expiry check deferred to it, which is when every keys hash is
 * gone and this device holds the bytes to put them back. In every other case the check has already
 * answered, or has nothing to say:
 *
 * - A keys hash survives on the swarm, so the group is not expired. A re-store of the lost ones that fails
 *   does not change that: existing members still read the group.
 * - The check deferred, and the round made no attempt because it was backing off, in the background, or
 *   not yet level with the swarm. There is still no verdict, so the flag stays as it is. Falling back to
 *   the older check here would clear a flag that a failed re-store had raised, on the next poll, because
 *   that check is false for any device that holds keys.
 */
suspend fun groupExpiredAfterPoll(
    noKeysAfterMerge: Boolean,
    report: ConfigExpiryReport?,
    keysHashes: Set<String>,
    canRepairKeys: () -> Boolean,
    runRecoveryRound: suspend (ConfigExpiryReport) -> Boolean?,
): Boolean? {
    var deferredToTheRound = false
    val checked = groupExpiredFromExpiryCheck(report, keysHashes) {
        canRepairKeys().also { deferredToTheRound = it }
    }

    val keysRepaired = report?.let { runRecoveryRound(it) }

    return when {
        checked != null -> checked
        deferredToTheRound -> keysRepaired?.not()
        else -> noKeysAfterMerge
    }
}

/**
 * Works out which of [requestedHashes] the swarm has lost, given the per-snode answers in
 * [swarm].
 *
 * The rules, in the order they bite:
 *
 * 1. Detection only works on a request that asked to extend. Without `extend` (or `shorten`) the
 *    server omits `unchanged` entirely, so every hash it didn't touch would look absent — which for
 *    a healthy config is *all of them*. A group member is the dangerous case: their subaccount
 *    lacks delete access, so the server forces extend-only semantics on the update while still
 *    omitting `unchanged`.
 * 2. A sub-response carrying `failed` contributes nothing at all — not evidence of presence, not of
 *    absence. Reading a timeout as "that snode doesn't have it" would turn every network blip into
 *    a re-push storm. If nothing is left to read, the answer is
 *    [ConfigExpiryReport.Inconclusive.NoUsableSubResponse].
 * 3. One usable snode reporting a hash as absent is enough to call it missing; agreement is not
 *    required. Re-storing is idempotent so a false positive costs a request, whereas waiting for
 *    consensus would lean on the swarm replication that is itself the unreliable part.
 *
 * Multipart configs need no special handling here — each part is a separate message with its own
 * hash, so they are simply requested and judged individually. Requiring *all* parts to be present
 * before calling a config healthy is the caller's job.
 */
fun detectMissingConfigHashes(
    requestedHashes: Collection<String>,
    extendRequested: Boolean,
    swarm: Map<String, SnodeExpiryState>,
): ConfigExpiryReport {
    if (!extendRequested) {
        return ConfigExpiryReport.Inconclusive.ExtendNotRequested
    }

    // Asking about nothing tells us nothing. The tempting short-circuit here is
    // `Checked(emptySet())` — "no hashes requested, so none are missing" — which is locally reasonable
    // and wrong: a *conclusive* report outranks the caller's own fallback checks, so this would make
    // detection the authority for precisely the case it is supposed to defer on, and the fallback
    // unreachable. All three Session clients wrote that short-circuit independently.
    if (requestedHashes.isEmpty()) {
        return ConfigExpiryReport.Inconclusive.NothingAsked
    }

    val usable = swarm.values.filter { !it.failed && it.unchanged != null }
    if (usable.isEmpty()) {
        return ConfigExpiryReport.Inconclusive.NoUsableSubResponse
    }

    return ConfigExpiryReport.Checked(
        requestedHashes.filterTo(mutableSetOf()) { hash ->
            usable.any { state -> hash !in state.updated && hash !in state.unchanged!! }
        }
    )
}
