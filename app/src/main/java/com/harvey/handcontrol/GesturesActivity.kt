package com.harvey.handcontrol

import android.os.Bundle
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Bind each hand-sign template to an action, for all apps or one specific app. */
class GesturesActivity : BaseActivity() {

    private lateinit var list: LinearLayout
    private lateinit var txtScope: TextView
    private var scope = Bindings.ALL
    private var apps: List<Pair<String, String>> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_gestures)
        list = findViewById(R.id.listGestures)
        txtScope = findViewById(R.id.txtScope)
        findViewById<TextView>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<android.view.View>(R.id.cardScope).setOnClickListener { pickScope() }
        render()
    }

    private fun loadApps(): List<Pair<String, String>> {
        if (apps.isEmpty()) apps = Actions.launchableApps(this)
        return apps
    }

    private fun render() {
        txtScope.text = if (scope == Bindings.ALL) "All apps" else Actions.appLabel(this, scope)
        list.removeAllViews()
        val inf = LayoutInflater.from(this)
        for (t in Poses.allTemplates) {
            val row = inf.inflate(R.layout.item_gesture, list, false)
            row.findViewById<TextView>(R.id.emoji).text = t.emoji
            row.findViewById<TextView>(R.id.title).text = t.title
            val own = if (scope == Bindings.ALL) null else Bindings.get(this, scope, t.id)
            val shown = own ?: Bindings.global(this, t.id)
            val label = Actions.label(this, shown)
            row.findViewById<TextView>(R.id.action).text =
                if (scope != Bindings.ALL && own == null) "$label  ·  same as all apps" else label
            row.setOnClickListener { pickAction(t) }
            list.addView(row)
        }
    }

    private fun pickScope() {
        val all = loadApps()
        val names = arrayOf("All apps") + all.map { it.second }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Apply gestures to")
            .setItems(names) { _, which ->
                scope = if (which == 0) Bindings.ALL else all[which - 1].first
                render()
            }
            .show()
    }

    private fun pickAction(t: PoseTemplate) {
        val options = ArrayList<Pair<String?, String>>()
        if (scope != Bindings.ALL) options += (null as String?) to "Same as all apps"
        options += "open_app:" to "Open an app…"
        for ((id, name) in Actions.list) options += id to name
        MaterialAlertDialogBuilder(this)
            .setTitle("${t.emoji}  ${t.title}")
            .setItems(options.map { it.second }.toTypedArray()) { _, which ->
                val id = options[which].first
                when {
                    id == null -> { Bindings.set(this, scope, t.id, null); render() }
                    id == "open_app:" -> pickApp(t)
                    else -> { Bindings.set(this, scope, t.id, id); render() }
                }
            }
            .show()
    }

    private fun pickApp(t: PoseTemplate) {
        val all = loadApps()
        MaterialAlertDialogBuilder(this)
            .setTitle("${t.emoji} opens…")
            .setItems(all.map { it.second }.toTypedArray()) { _, which ->
                Bindings.set(this, scope, t.id, "open_app:" + all[which].first)
                render()
            }
            .show()
    }
}
