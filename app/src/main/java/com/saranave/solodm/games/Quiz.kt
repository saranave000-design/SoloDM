package com.saranave.solodm.games

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import com.saranave.solodm.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Quiz d'esame: materia → capitoli (uno, più di uno o tutti) → domande mescolate.
 * - niente ripetizioni troppo presto: una domanda torna solo dopo aver visto tutte le altre dei capitoli scelti;
 * - le domande sbagliate tornano circa 10 domande dopo, finché non le azzecchi;
 * - "Analisi dei dati" comprende tutto R (teoria + esercizi di codice), divisa per moduli.
 */
object QuizData {
    class Item(val m: Int, val arg: String, val q: String, val opts: List<String>, val why: String)
    class Materia(val id: String, val nome: String, val moduli: List<Pair<Int, String>>, val ids: List<Pair<String, Int>>, val exam: List<Item>)

    @Volatile private var cache: List<Materia>? = null

    fun load(c: Context): List<Materia> {
        cache?.let { return it }
        val txt = c.assets.open("quiz_esami.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val arr = JSONObject(txt).getJSONArray("materie")
        val out = ArrayList<Materia>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val mods = o.getJSONArray("moduli").let { a -> List(a.length()) { a.getJSONObject(it).let { m -> m.getInt("n") to m.getString("t") } } }
            val qa = o.getJSONArray("q")
            val items = List(qa.length()) {
                val q = qa.getJSONArray(it)
                val op = q.getJSONArray(3)
                Item(q.getInt(0), q.getString(1), q.getString(2), List(op.length()) { j -> op.getString(j) }, q.getString(4))
            }
            val ids = items.mapIndexed { idx, it -> "q|$idx" to it.m }
            out += Materia(o.getString("id"), o.getString("nome"), mods, ids, items)
        }
        // Analisi dei dati = tutto R, diviso per moduli
        val r = GameR.items(c)
        val rMods = r.map { it.second }.distinct().sorted().map { it to "Modulo $it" }
        out += Materia("r", "Analisi dei dati", rMods, r, emptyList())
        cache = out
        return out
    }
}

/** Stato salvato di una materia: domande viste, da ripassare, punteggio, domanda in corso. */
private class QuizState(val file: File) {
    val seen = HashSet<String>()
    val review = ArrayList<Pair<String, Int>>()   // (domanda, da riproporre dopo la risposta n°)
    var n = 0
    var ok = 0
    var cur: String? = null

    init {
        try {
            if (file.exists()) {
                val o = JSONObject(file.readText())
                o.optJSONArray("seen")?.let { a -> for (i in 0 until a.length()) seen += a.getString(i) }
                o.optJSONArray("rev")?.let { a -> for (i in 0 until a.length()) a.getJSONArray(i).let { review += it.getString(0) to it.getInt(1) } }
                n = o.optInt("n"); ok = o.optInt("ok")
                cur = if (o.isNull("cur")) null else o.optString("cur", "").ifEmpty { null }
            }
        } catch (_: Throwable) {}
    }

    fun save() {
        try {
            val o = JSONObject()
            o.put("seen", JSONArray(seen.toList()))
            o.put("rev", JSONArray(review.map { JSONArray(listOf(it.first, it.second)) }))
            o.put("n", n); o.put("ok", ok); o.put("cur", cur ?: JSONObject.NULL)
            file.parentFile?.mkdirs()
            file.writeText(o.toString())
        } catch (_: Throwable) {}
    }

    /** Sceglie la prossima domanda tra quelle dei capitoli scelti. */
    fun pick(pool: List<String>): String? {
        if (pool.isEmpty()) return null
        val inPool = pool.toHashSet()
        val last = cur
        // 1) un errore da ripassare, se è il suo momento
        review.firstOrNull { it.second <= n && it.first in inPool && it.first != last }?.let { return it.first }
        // 2) una domanda mai vista in questo giro
        val revIds = review.map { it.first }.toHashSet()
        var fresh = pool.filter { it !in seen && it != last && it !in revIds }
        if (fresh.isEmpty()) {
            // giro finito: si ricomincia (le domande appena fatte restano in fondo)
            seen.removeAll(inPool)
            fresh = pool.filter { it != last && it !in revIds }
        }
        if (fresh.isEmpty()) fresh = pool
        return fresh.random().also { seen += it }
    }

    fun answered(id: String, good: Boolean) {
        n++
        if (good) ok++
        review.removeAll { it.first == id }
        if (!good) review += id to (n + 10)
    }
}

/** Schermata dei quiz, dentro il pannello della maschera. */
class QuizPanel(
    private val k: Kit,
    private val showList: (anchor: View, labels: List<String>, checked: (Int) -> Boolean, multi: Boolean, onTap: (Int) -> Unit, onClose: () -> Unit) -> Unit
) {
    private val ctx = k.ctx
    private val sp = Prefs.sp(ctx)
    private val main = Handler(Looper.getMainLooper())
    val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val bar = k.row()
    private val stats = k.text("", 13f, color = k.t.dim).apply { gravity = Gravity.START }
    private val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    private var materie: List<QuizData.Materia> = emptyList()
    private var mat: QuizData.Materia? = null
    private var mods: MutableSet<Int> = HashSet()   // vuoto = tutti i capitoli
    private var state: QuizState? = null
    private var card: GameR.QuizCard? = null
    private var curId: String? = null
    private var answered = false

    init {
        root.addView(bar, k.lp(ViewGroup.LayoutParams.MATCH_PARENT, margin = 2))
        root.addView(stats, k.lp(ViewGroup.LayoutParams.MATCH_PARENT, margin = 4))
        root.addView(body, k.lp(ViewGroup.LayoutParams.MATCH_PARENT))
        body.addView(k.text("…", 22f, color = k.t.dim), k.lp(ViewGroup.LayoutParams.MATCH_PARENT))
        worker.execute {
            val m = try { QuizData.load(ctx) } catch (t: Throwable) { com.saranave.solodm.CrashGuard.record(ctx, "quiz", t); emptyList() }
            main.post {
                materie = m
                if (m.isEmpty()) { body.removeAllViews(); body.addView(k.text("Quiz non disponibili", 14f, color = k.t.dim)); return@post }
                val id = sp.getString("quiz_materia", null)
                select(m.firstOrNull { it.id == id } ?: m[0])
            }
        }
    }

    private fun stateFile(id: String) = File(File(ctx.filesDir, "quiz"), "$id.json")

    private fun select(m: QuizData.Materia) {
        mat = m
        sp.edit().putString("quiz_materia", m.id).apply()
        mods = (sp.getString("quiz_mods_${m.id}", "") ?: "").split(",").mapNotNull { it.toIntOrNull() }.toMutableSet()
        state = QuizState(stateFile(m.id))
        card = if (m.id == "r") GameR.card(k, ::onResult, ::next) else GameR.examCard(k, ::onResult, ::next)
        renderBar()
        // riprende la domanda lasciata a metà, se è ancora tra i capitoli scelti
        val cur = state?.cur
        if (cur != null && cur in pool()) show(cur) else next()
    }

    private fun pool(): List<String> {
        val m = mat ?: return emptyList()
        return m.ids.filter { mods.isEmpty() || it.second in mods }.map { it.first }
    }

    private fun renderBar() {
        val m = mat ?: return
        bar.removeAllViews()
        lateinit var pickM: View
        pickM = k.button("▾ ${m.nome}", 14f) {
            showList(pickM, materie.map { it.nome }, { materie[it] === mat }, false, { i -> if (materie[i] !== mat) select(materie[i]) }, {})
        }
        bar.addView(pickM, k.lp(0, weight = 3f, margin = 2))
        val label = if (mods.isEmpty()) "Tutti i capitoli" else "Capitoli: " + mods.sorted().joinToString(", ")
        lateinit var pickC: View
        pickC = k.button("▾ $label", 14f) {
            val before = mods.toSet()
            val labels = listOf("Tutti") + m.moduli.map { "${it.first}. ${it.second}" }
            showList(pickC, labels, { i -> if (i == 0) mods.isEmpty() else m.moduli[i - 1].first in mods }, true, { i ->
                if (i == 0) mods.clear()
                else {
                    val n = m.moduli[i - 1].first
                    if (n in mods) mods.remove(n) else mods.add(n)
                    if (mods.size == m.moduli.size) mods.clear()
                }
            }, {
                sp.edit().putString("quiz_mods_${m.id}", mods.sorted().joinToString(",")).apply()
                renderBar()
                if (mods != before && curId !in pool()) next()
            })
        }
        bar.addView(pickC, k.lp(0, weight = 4f, margin = 2))
        renderStats()
    }

    private fun renderStats() {
        val s = state ?: return
        val p = pool().toHashSet()
        val toSee = p.count { it !in s.seen }
        val rev = s.review.count { it.first in p }
        stats.text = "✓ ${s.ok}/${s.n} · da ripassare $rev · nuove in questo giro $toSee/${p.size}"
    }

    private fun show(id: String) {
        val m = mat ?: return
        val c = card ?: return
        curId = id; answered = false
        state?.let { it.cur = id; it.save() }
        try {
            if (m.id == "r") c.showR(id)
            else {
                val it = m.exam[id.removePrefix("q|").toInt()]
                val titolo = m.moduli.firstOrNull { mm -> mm.first == it.m }?.second ?: ""
                val tag = "Cap. ${it.m}" + (if (it.arg.isNotBlank()) " · ${it.arg}" else if (titolo.isNotBlank()) " · $titolo" else "")
                c.showExam(GameR.ExamQ(tag, it.q, it.opts, it.why))
            }
        } catch (t: Throwable) {
            com.saranave.solodm.CrashGuard.record(ctx, "quiz", t)
        }
        body.removeAllViews()
        body.addView(c.root, k.lp(ViewGroup.LayoutParams.MATCH_PARENT))
        renderStats()
        var p = root.parent
        while (p != null && p !is ScrollView) p = p.parent
        (p as? ScrollView)?.scrollTo(0, 0)
    }

    private fun onResult(good: Boolean) {
        val id = curId ?: return
        if (answered) return
        answered = true
        state?.let { it.answered(id, good); it.save() }
        renderStats()
    }

    private fun next() {
        val s = state ?: return
        val id = s.pick(pool())
        if (id == null) {
            body.removeAllViews(); body.addView(k.text("Nessuna domanda in questi capitoli", 14f, color = k.t.dim))
            return
        }
        show(id)
    }

    companion object {
        private val worker = Executors.newSingleThreadExecutor()
    }
}
