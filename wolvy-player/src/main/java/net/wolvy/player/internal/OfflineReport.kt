package net.wolvy.player.internal

import net.wolvy.player.WolvyError
import org.json.JSONArray
import org.json.JSONObject

/**
 * The offline report: ended plays and deletions of downloads, sent to `app_offline_sync` per
 * account, each download's entry signed with its report key. Built and sent here; the caller
 * gives the sending and what to do with each answer.
 *
 * A request carries at most [OfflineRules.SYNC_MAX_DOWNLOADS] downloads and
 * [OfflineRules.SYNC_MAX_PLAYS] plays per download, and its body stays under [MAX_BODY_BYTES]
 * (Wolvy refuses a larger one). Plays are sent with their start on Wolvy's clock: the phone's
 * clock plus the app key's offset, so a phone whose clock is wrong does not have them skipped.
 */
internal object OfflineReport {
    /** Every body sent is smaller than this, in bytes: under the 256 KiB Wolvy takes, with room to spare. */
    const val MAX_BODY_BYTES: Int = 240_000

    /** One request: its account, its exact body, and the plays it carries for each download. */
    class Request(val accountId: Long, val body: String, val sent: List<Pair<OfflineRecord, List<OfflinePlay>>>)

    /** What goes in a report: every download except a revoked one with no ended play left. */
    fun due(records: List<OfflineRecord>): List<OfflineRecord> =
        records.filter { r -> r.status != OfflineRecord.STATUS_REVOKED || r.plays.any { !it.open } }

    /** The plays of [r] a report carries: ended ones with watched seconds, the oldest first. */
    fun playsToSend(r: OfflineRecord): List<OfflinePlay> =
        r.plays.filter { !it.open && it.seconds > 0 }.take(OfflineRules.SYNC_MAX_PLAYS)

    /**
     * One download's entry. [clockOffset] (Wolvy's clock minus the phone's, in seconds) moves each
     * play's start to Wolvy's clock; the signature covers the values as sent.
     */
    fun entry(r: OfflineRecord, plays: List<OfflinePlay>, clockOffset: Long): JSONObject {
        val deleted = r.status == OfflineRecord.STATUS_DELETED
        val onWolvysClock = plays.map { OfflinePlay(it.id, it.startedAt + clockOffset, it.seconds, it.position, open = false) }
        return JSONObject()
            .put("download_id", r.downloadId)
            .put("deleted", deleted)
            .put("plays", JSONArray().apply {
                onWolvysClock.forEach { p ->
                    put(JSONObject().put("id", p.id).put("started_at", p.startedAt).put("seconds", p.seconds).put("position", p.position))
                }
            })
            .put("sig", OfflineRules.signature(r.reportKey, OfflineRules.syncMessage(r.downloadId, deleted, onWolvysClock)))
    }

    private fun body(accountId: Long, entries: List<JSONObject>): String =
        JSONObject().put("user_id", accountId).put("downloads", JSONArray().apply { entries.forEach { put(it) } }).toString()

    private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8).size

    /** The requests of one account's [records], cut by count and by size (under [maxBytes]), in the records' order. */
    fun requests(accountId: Long, records: List<OfflineRecord>, clockOffset: Long, maxBytes: Int = MAX_BODY_BYTES): List<Request> {
        val out = ArrayList<Request>()
        val empty = bytes(body(accountId, emptyList()))
        var sent = ArrayList<Pair<OfflineRecord, List<OfflinePlay>>>()
        var entries = ArrayList<JSONObject>()
        var size = empty
        fun flush() {
            if (entries.isEmpty()) return
            out += Request(accountId, body(accountId, entries), sent)
            sent = ArrayList()
            entries = ArrayList()
            size = empty
        }
        for (r in records) {
            val plays = playsToSend(r)
            val e = entry(r, plays, clockOffset)
            val n = bytes(e.toString())
            // An entry is far under the limit on its own (at most SYNC_MAX_PLAYS short plays).
            if (entries.isNotEmpty() && (entries.size >= OfflineRules.SYNC_MAX_DOWNLOADS || size + 1 + n >= maxBytes)) flush()
            size += if (entries.isEmpty()) n else n + 1
            entries += e
            sent += r to plays
        }
        flush()
        return out
    }

    /**
     * Sends the report of every account in [due]. [clockOffset] gives an account's offset, or
     * null when the app is not proven for it (then that account waits for the next report).
     * [post] sends one body and answers Wolvy's reply; [settle] gets each download's result.
     * A failed or refused request ends its account's report for now; the other accounts go on.
     */
    fun send(
        due: List<OfflineRecord>,
        clockOffset: (Long) -> Long?,
        post: (Long, String) -> WolvyHttp.Answer,
        settle: (OfflineRecord, List<OfflinePlay>, JSONObject?) -> Unit,
        log: (String) -> Unit,
    ) {
        for ((account, records) in due.groupBy { it.accountId }) {
            val offset = clockOffset(account)
            if (offset == null) {
                log("downloads: report not sent now (app not proven)")
                continue
            }
            for (request in requests(account, records, offset)) {
                val answer = try {
                    post(account, request.body)
                } catch (e: WolvyError) {
                    log("downloads: report not sent now (${e.reason})")
                    break
                }
                if (answer.json.optString("status") != "success") {
                    log("downloads: report refused (${answer.json.optString("code")}, HTTP ${answer.status})")
                    break
                }
                val results = answer.json.optJSONArray("downloads") ?: JSONArray()
                request.sent.forEachIndexed { i, (r, plays) -> settle(r, plays, results.optJSONObject(i)) }
            }
        }
    }
}
