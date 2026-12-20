package com.rever.reader

import android.app.Activity
import android.widget.Toast
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.util.UUID

internal object PronunciationDialog {
    fun show(activity: Activity, ui: AppUi, library: File, book: File?, changed: () -> Unit) {
        if (book == null) {
            Toast.makeText(activity, "Abra um PDF para configurar suas pronúncias.", Toast.LENGTH_LONG).show()
            return
        }
        val store = Pronunciations(library)
        val lists = store.read().optJSONObject("lists") ?: JSONObject()
        val categories = CategoryStore(activity.filesDir, library)
        val membership = categories.membership(book)
        val inherited = categories.all().filter { it.id in membership }.map { it.name.lowercase(java.util.Locale.ROOT) }.toSet()
        fun values(array: JSONArray?): List<String> = (0 until (array?.length() ?: 0)).map { array!!.getString(it) }
        val ids = lists.keys().asSequence().filter {
            val value = lists.getJSONObject(it)
            !value.optBoolean("deleted") && (book.name in values(value.optJSONArray("books")) ||
                values(value.optJSONArray("categories")).any { name -> name.lowercase(java.util.Locale.ROOT) in inherited })
        }.sorted().toList()
        if (ids.isEmpty()) {
            edit(activity, ui, library, book, null, changed)
            return
        }
        val options = ui.column()
        lateinit var dialog: android.app.Dialog
        ui.append(options, ui.option("Nova lista para este PDF", R.drawable.ic_reader_add) {
            dialog.dismiss()
            edit(activity, ui, library, book, null, changed)
        }, gap = 0)
        for (id in ids) {
            ui.append(options, ui.option(lists.getJSONObject(id).getString("name"), R.drawable.ic_app_pronunciation) {
                dialog.dismiss()
                edit(activity, ui, library, book, id, changed)
            }, gap = 4)
        }
        dialog = ui.prompt("Pronúncias deste PDF", bookTitle(book), content = options)
    }

    private fun bookTitle(book: File): String = try {
        JSONObject(File(book, "book.json").readText()).optString("title", "PDF")
    } catch (_: Exception) { "PDF" }

    private fun edit(activity: Activity, ui: AppUi, library: File, book: File, id: String?, changed: () -> Unit) {
        val store = Pronunciations(library)
        val old = store.read().optJSONObject("lists")?.optJSONObject(id ?: "") ?: JSONObject()
        val form = ui.column()
        val title = bookTitle(book)
        val name = ui.field(value = old.optString("name", "Pronúncias de $title"))
        form.addView(ui.labeledField("Nome da lista", name))
        fun values(array: JSONArray?): Set<String> = (0 until (array?.length() ?: 0)).map { array!!.getString(it) }.toSet()
        val categories = CategoryStore(activity.filesDir, library).all()
        val assignedCategories = values(old.optJSONArray("categories"))
        val checks = categories.map { category -> category.name to ui.check(category.name, category.name in assignedCategories) }
        val entries = old.optJSONArray("rules") ?: JSONArray()
        val rules = ui.field(hint = "hardware = rád uér", value = (0 until entries.length()).joinToString("\n") {
            val rule = entries.getJSONObject(it)
            rule.getString("word") + " = " + rule.getString("say")
        }, multiline = true)
        ui.append(form, ui.labeledField("Regras de pronúncia", rules))
        ui.append(form, ui.label("Uma regra por linha no formato palavra = pronúncia.", 13f, ui.muted), gap = 5)
        if (checks.isNotEmpty()) {
            ui.append(form, ui.heading("Aplicar também às categorias"))
            checks.forEach { ui.append(form, it.second, gap = 4) }
            ui.append(form, ui.label("Futuras edições afetam todos os PDFs das categorias selecionadas.", 13f, ui.muted))
        }
        fun save(dialog: android.app.Dialog, deleted: Boolean) {
            if (name.text.toString().trim().isEmpty()) { name.error = "Informe um nome"; return }
            val parsed = JSONArray()
            for (line in rules.text.toString().lines().filter { it.isNotBlank() }) {
                val parts = line.split("=", limit = 2)
                if (parts.size != 2 || parts.any { it.isBlank() }) { rules.error = "Use palavra = pronúncia"; return }
                parsed.put(JSONObject().put("word", parts[0].trim()).put("say", parts[1].trim()))
            }
            val assigned = values(old.optJSONArray("categories")).toMutableSet()
            assigned.removeAll(checks.map { it.first }.toSet())
            assigned.addAll(checks.filter { it.second.isChecked }.map { it.first })
            val books = values(old.optJSONArray("books")).toMutableSet()
            books.add(book.name)
            val record = JSONObject().put("name", name.text.toString().trim())
                .put("categories", JSONArray(assigned.sorted())).put("books", JSONArray(books.sorted()))
                .put("rules", parsed).put("deleted", deleted)
                .put("updated_at", maxOf(System.currentTimeMillis(), old.optLong("updated_at") + 1))
            store.merge(JSONObject().put("lists", JSONObject().put(id ?: UUID.randomUUID().toString(), record)))
            changed(); dialog.dismiss()
        }
        val actions = buildList {
            if (id != null) add(AppUi.Action("Excluir lista", danger = true) { save(it, true) })
            add(AppUi.Action("Cancelar"))
            add(AppUi.Action("Salvar", primary = true) { save(it, false) })
        }
        ui.prompt(if (id == null) "Nova lista de pronúncia" else "Editar pronúncia", title,
            content = form, actions = actions)
    }
}
