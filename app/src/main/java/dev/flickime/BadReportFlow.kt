package dev.flickime

import android.content.Context
import android.view.inputmethod.InputConnection
import org.json.JSONObject
import java.util.concurrent.Executor

/**
 * 👎 while converting: no candidate is right. The keyboard then records what the user ends up writing in
 * its place, however they get there (a lower candidate, re-splitting, single kanji one by one, kana,
 * pasting…), until they press ✓. That text is logged as the answer and added to the user dictionary
 * under the reading, so it is offered next time.
 */
class BadReportFlow(private val host: Host) {
    /** What the report needs from the keyboard service. */
    interface Host {
        val context: Context
        /** File I/O thread. */
        val io: Executor
        val inputConnection: InputConnection?
        /** A password field or one that asked for no learning: nothing is logged. */
        val isPrivate: Boolean
        val appPackage: String
        fun log(ev: JSONObject)
        fun notice(text: String)
        /** The ⚙ key turns into ✓ while a report is open. */
        fun updateBarButtons()
        /** Commits what is still being composed (the selected candidate, else the kana). */
        fun commitComposition()
    }

    private class Report(val reading: String, val context: String, val shown: List<String>, val engine: String, val start: Int) {
        val committed = StringBuilder()   // fallback when the editor cannot show its text
    }
    private var report: Report? = null

    /** A report is open (waiting for ✓). */
    val active get() = report != null

    /**
     * Opens a report for [reading] (typed after [context]); [shown] are the candidates [engine] offered, [start] is
     * the absolute position where the composition starts (-1: unknown).
     */
    fun start(reading: String, context: String, shown: List<String>, engine: String, start: Int) {
        report = Report(reading, context, shown, engine, start)
    }

    /** [text] was committed while the report is open (the answer when the editor cannot show its text). */
    fun committed(text: String) { report?.committed?.append(text) }

    /** ✓ (or leaving the field): log what is now written where the composition was. */
    fun finish(confirmed: Boolean) {
        val br = report ?: return
        report = null
        host.updateBarButtons()
        if (host.isPrivate) return
        var answer: String? = null
        if (confirmed) {
            host.commitComposition()
            val ic = host.inputConnection
            val et = ic?.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)
            if (et != null && br.start >= 0 && et.selectionStart >= 0) {
                val end = et.startOffset + et.selectionStart
                val text = et.text?.toString()
                val a = br.start - et.startOffset; val b = end - et.startOffset
                if (text != null && a in 0..b && b <= text.length && b - a in 1..64) answer = text.substring(a, b)
            }
            if (answer == null && br.committed.isNotEmpty()) answer = br.committed.toString()
        }
        host.log(JSONObject()
            .put("type", "bad")
            .put("ts", System.currentTimeMillis())
            .put("version", BuildConfig.VERSION_NAME)
            .put("engine", br.engine)
            .put("reading", br.reading)
            .put("context_before", br.context)
            .put("shown", org.json.JSONArray(br.shown))
            .put("answer", answer ?: JSONObject.NULL)
            .put("app", host.appPackage))
        val conv = Engine.converter
        val a = answer?.trim()
        if (conv != null && a != null && a.isNotEmpty() && a != br.reading && br.reading.length <= 16 && a.length <= 32 && '\n' !in a) {
            if (conv.userDict.add(br.reading, a)) {
                val text = conv.userDict.serialize()
                val ctx = host.context
                host.io.execute { UserDictStore.save(ctx, text) }
            }
            host.notice("「${br.reading}」→「$a」を記録して辞書に登録しました")
        } else if (confirmed) host.notice(if (a.isNullOrEmpty()) "入力が見つからなかったので、候補だけ記録しました" else "記録しました")
    }
}
